package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.daysUntil

/** Whatever the calendar looks like, a study block the app places must respect the student's hours and commitments. */
class SchedulingPropertyTest : FunSpec({

    val config = PropertyTestSupport.config
    val calendar = Arb.list(arbEvent(date = arbDate(days = 5)), 0..15)

    val studyBlock = arbitrary {
        val start = Arb.int(0..43).bind() * 30
        val minutes = Arb.int(1..6).bind() * 30
        TimeEvent(
            id = "block", title = "Study", source = EventSource.AI_GENERATED, category = AcademicCategory.STUDY_BLOCK,
            date = arbDate(days = 5).bind(),
            startTime = LocalTime(start / 60, start % 60),
            endTime = LocalTime.fromSecondOfDay(minOf(start + minutes, 24 * 60 - 1) * 60)
        )
    }

    val preferences = arbitrary {
        val start = Arb.int(6..11).bind()
        val lunch = Arb.int(11..14).bind()
        val dinner = Arb.int(16..19).bind()
        StudyPreferences(
            studyStartHour = start, studyEndHour = Arb.int(start + 1..23).bind(),
            lunchStartHour = lunch, lunchEndHour = lunch + 1,
            dinnerStartHour = dinner, dinnerEndHour = dinner + Arb.int(1..2).bind()
        )
    }

    fun TimeEvent.seconds() = endTime.toSecondOfDay() - startTime.toSecondOfDay()

    fun TimeEvent.touches(fromHour: Int, toHour: Int) =
        startTime < LocalTime(toHour, 0) && endTime > LocalTime(fromHour, 0)

    test("a placed study block is inside study hours, off meals, off commitments, and the same length") {
        checkAll(config, studyBlock, calendar, preferences) { block, existing, prefs ->
            val result = CollisionResolver(preferences = prefs).resolve(block, existing)
            if (result is ResolutionResult.Success) {
                val placed = result.resolvedEvents.single() as TimeEvent
                (placed.startTime >= LocalTime(prefs.studyStartHour, 0)) shouldBe true
                (placed.endTime <= LocalTime(prefs.studyEndHour, 0)) shouldBe true
                placed.touches(prefs.lunchStartHour, prefs.lunchEndHour) shouldBe false
                placed.touches(prefs.dinnerStartHour, prefs.dinnerEndHour) shouldBe false
                existing.none { it.overlaps(placed) } shouldBe true
                placed.seconds() shouldBe block.seconds()
            }
        }
    }

    test("a study block lands on the nearest free day, earlier before later, and only a late one is flagged") {
        val searchOrder = listOf(0) + (-1 downTo -7) + (1..3)
        // OR-ing two masks books about 3 days in 4, so fully booked weeks (late moves, conflicts) are common.
        val mask = Arb.int(0 until (1 shl searchOrder.size))
        checkAll(config, studyBlock, mask, mask) { block, maskA, maskB ->
            val bookedMask = maskA or maskB
            val (booked, free) = searchOrder.withIndex().partition { (i, _) -> bookedMask shr i and 1 == 1 }
            val classes = booked.map { (_, offset) ->
                TimeEvent(
                    title = "Booked", source = EventSource.SCHOOL, category = AcademicCategory.CLASS,
                    date = LocalDate.fromEpochDays(block.date.toEpochDays() + offset),
                    startTime = LocalTime(0, 0), endTime = LocalTime(23, 59)
                )
            }
            val expectedShift = free.firstOrNull()?.value

            when (val result = CollisionResolver().resolve(block, classes)) {
                is ResolutionResult.Conflict -> expectedShift shouldBe null
                is ResolutionResult.Success -> {
                    val placed = result.resolvedEvents.single()
                    block.date.daysUntil(placed.date) shouldBe expectedShift
                    (placed.warning != null) shouldBe (expectedShift!! > 0)
                }
            }
        }
    }

    test("events with a fixed time are never moved") {
        val fixed = Arb.enum<AcademicCategory>().filter { it != AcademicCategory.STUDY_BLOCK }
        checkAll(config, arbEvent(date = arbDate(days = 5), category = fixed), calendar, preferences) { event, existing, prefs ->
            CollisionResolver(preferences = prefs).resolve(event, existing) shouldBe ResolutionResult.Success(listOf(event))
        }
    }
})
