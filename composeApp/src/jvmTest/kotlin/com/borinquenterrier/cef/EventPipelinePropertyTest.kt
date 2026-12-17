package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.checkAll
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.serialization.json.Json

/** Invariants of the pure steps an extracted event passes through: batch, dedup, class fill, time repair, expand. */
class EventPipelinePropertyTest : FunSpec({

    val config = PropertyTestSupport.config
    // A narrow date range and the small title vocabulary make same-date and near-date folds common.
    val crowded = Arb.list(arbEvent(date = arbDate(days = 10)), 0..12)

    test("batching presents every fragment exactly once as non-context, in order") {
        checkAll(config, Arb.int(0..40)) { count ->
            val fragments = List(count) { SourceFragment(text = "fragment $it") }
            val batches = SourceFragmentBatcher.batch(fragments)
            batches.flatten().filter { it.metadata["contextOnly"] != "true" } shouldContainExactly fragments
            batches.forEach { it.size shouldBeLessThanOrEqualTo SourceFragmentBatcher.BATCH_SIZE }
        }
    }

    test("dedup only ever removes events, and never removes all of them") {
        checkAll(config, crowded) { events ->
            val result = EventDeduplicator.dedup(events)
            events shouldContainAll result
            if (events.isNotEmpty()) result.shouldNotBeEmpty()
        }
    }

    test("dedup is idempotent, so re-running it as sources are added drops nothing new") {
        checkAll(config, crowded) { events ->
            val once = EventDeduplicator.dedup(events)
            EventDeduplicator.dedup(once) shouldContainExactly once
        }
    }

    test("dedup keeps every meeting date of a class and every day of a holiday") {
        val category = Arb.of(AcademicCategory.CLASS, AcademicCategory.HOLIDAY)
        checkAll(config, Arb.list(arbEvent(date = arbDate(days = 10), category = category), 0..12)) { events ->
            EventDeduplicator.dedup(events).map { it.date }.toSet() shouldBe events.map { it.date }.toSet()
        }
    }

    test("class fill keeps every input event and adds at most two warned sessions inside the observed range") {
        val classes = Arb.list(arbEvent(date = arbDate(days = 35), category = Arb.constant(AcademicCategory.CLASS)), 0..20)
        checkAll(config, classes, crowded) { meetings, others ->
            val events = meetings + others
            val result = ClassMeetingReconciler.fillMissedMeetings(events)
            result.take(events.size) shouldContainExactly events

            val added = result.drop(events.size)
            added.size shouldBeLessThanOrEqualTo 2
            val observed = events.filter { it.category == AcademicCategory.CLASS }.map { it.date }
            added.forEach {
                (it.date > observed.min() && it.date < observed.max() && it.date !in observed) shouldBe true
                (it.warning != null) shouldBe true
            }
        }
    }

    test("time repair always yields a valid event and is idempotent") {
        checkAll(config, arbTimeEvent(ordered = false)) { event ->
            val repaired = EventTimeRepairer.repair(event)
            repaired.validate()
            EventTimeRepairer.repair(repaired) shouldBe repaired
        }
    }

    test("time repair changes only the time: identity, provenance and completion survive") {
        checkAll(config, arbTimeEvent(ordered = false)) { event ->
            val repaired = EventTimeRepairer.repair(event)
            fun Event.untimed() = listOf(
                id, title, source, category, syncStatus, updatedAt, warning, studyPlanStart, gradeWeight,
                completionStatus, sourceId, date,
                when (this) { is TimeEvent -> recurrence; is DayEvent -> recurrence }
            )
            repaired.untimed() shouldBe event.untimed()
        }
    }

    test("expanding a recurrence yields exactly the matching weekdays in both windows") {
        checkAll(
            config, arbDate(), Arb.int(0..60), arbDate(), Arb.int(0..60), arbWeekdays, Arb.boolean()
        ) { recurStart, recurDays, viewStart, viewDays, weekdays, timed ->
            fun plus(date: LocalDate, days: Int) =
                LocalDate.fromEpochDays(date.toEpochDays() + days)
            val recurrence = Recurrence(weekdays.toList(), recurStart, plus(recurStart, recurDays))
            val event: Event =
                if (timed) TimeEvent(
                    title = "Lecture", source = EventSource.ROUTINE, date = recurStart, recurrence = recurrence,
                    startTime = LocalTime(9, 0), endTime = LocalTime(10, 0)
                ) else DayEvent(title = "Lecture", source = EventSource.ROUTINE, date = recurStart, recurrence = recurrence)

            val dates = EventGenerator.expandEvents(listOf(event), viewStart, plus(viewStart, viewDays)).map { it.date }

            dates shouldContainExactly (0..recurDays).map { plus(recurStart, it) }
                .filter { it.dayOfWeek in weekdays && it >= viewStart && it <= plus(viewStart, viewDays) }
        }
    }

    test("any event survives a JSON round trip") {
        checkAll(config, arbEvent(title = arbMessyText)) { event ->
            Json.decodeFromString<Event>(Json.encodeToString<Event>(event)) shouldBe event
        }
    }
})
