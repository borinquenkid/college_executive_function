package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.set
import io.kotest.property.arbitrary.string
import io.kotest.property.arbitrary.stringPattern
import io.kotest.property.checkAll
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime

/** Text parsers: print a known value the way a syllabus or API would, and the parser must recover it. */
class ParserPropertyTest : FunSpec({

    val config = PropertyTestSupport.config

    fun DayOfWeek.titled() = name.lowercase().replaceFirstChar { it.uppercase() }

    fun clock(time: LocalTime): String {
        val hour = (time.hour + 11) % 12 + 1
        return "$hour:${time.minute.toString().padStart(2, '0')} ${if (time.hour < 12) "AM" else "PM"}"
    }

    test("a stated meeting pattern is read back exactly, in any day style") {
        val styles: List<(List<DayOfWeek>) -> String> = listOf(
            { days -> days.joinToString(", ") { it.titled() } },
            { days -> days.joinToString("/") { it.titled().take(3) } },
            { days -> days.joinToString(" & ") { it.titled() + "s" } }
        )
        val slot = arbitrary {
            val start = Arb.int(0..24 * 60 - 2).bind()
            val end = Arb.int(start + 1..24 * 60 - 1).bind()
            LocalTime(start / 60, start % 60) to LocalTime(end / 60, end % 60)
        }
        checkAll(config, arbWeekdays, slot, Arb.of(styles), Arb.of("-", "–", "to")) { days, (start, end), style, join ->
            val text = "Class meets ${style(days.sorted())} ${clock(start)} $join ${clock(end)} in Room B"
            MeetingPatternParser.parse(text) shouldBe MeetingPattern(days, start, end)
        }
    }

    test("the meeting pattern parser never throws on arbitrary digits, days and punctuation") {
        val noise = Arb.stringPattern("((Mon|TuTh|MWF|office|lecture|[0-9]{1,3}|am|pm|:|-|,| ){0,20})")
        checkAll(config, noise) { MeetingPatternParser.parse(it) }
    }

    test("a source whose weekdays all match the calendar never holds an event back") {
        checkAll(config, Arb.set(arbDate(), 1..20), Arb.of("Essay", "Speech 1", "Quiz")) { dates, title ->
            val events = dates.map { DayEvent(title = title, source = EventSource.AI_GENERATED, date = it) }
            val source = "Fall 2026\n" + dates.joinToString("\n") {
                "${it.dayOfWeek.titled()}, ${it.month.name.lowercase()} ${it.day} $title"
            }
            WeekdayDateConflictDetector.partition(events, source).second.shouldBeEmpty()
        }
    }

    test("a single contradictory weekday holds exactly its own event, with the date untouched") {
        checkAll(config, Arb.set(arbDate(), 10..20), Arb.int(1..6)) { dates, skew ->
            val ordered = dates.toList()
            val events = ordered.mapIndexed { i, date ->
                DayEvent(title = "Task$i", source = EventSource.AI_GENERATED, date = date)
            }
            val source = "Fall 2026\n" + events.withIndex().joinToString("\n") { (i, event) ->
                val stated: LocalDate = if (i == 0) LocalDate.fromEpochDays(event.date.toEpochDays() + skew) else event.date
                "${stated.dayOfWeek.titled()}, ${event.date.month.name.lowercase()} ${event.date.day} ${event.title}"
            }
            val (clean, held) = WeekdayDateConflictDetector.partition(events, source)
            held.map { it.event } shouldBe listOf(events.first())
            clean shouldContainExactlyInAnyOrder events.drop(1)
        }
    }

    test("a stated retry delay is returned in milliseconds") {
        checkAll(config, Arb.int(0..86_400)) { seconds ->
            RetryAfterParser().extractRetryAfterMs("""{"message":"Please retry in $seconds s"}""") shouldBe seconds * 1000L
        }
    }

    test("the retry delay is never negative, however many digits the server sends") {
        checkAll(config, Arb.stringPattern("[0-9]{1,25}")) { digits ->
            RetryAfterParser().extractRetryAfterMs("retry after $digits") shouldBeGreaterThanOrEqual 0L
        }
    }

    test("a pasted link list yields each distinct link once, whatever the separators") {
        val url = Arb.stringPattern("https://[a-z]{1,4}\\.edu/[a-z0-9]{0,3}")
        checkAll(config, Arb.list(url, 0..8), Arb.of(",", "\n", " , ", "\r\n", "\t")) { urls, separator ->
            UrlListParser.parse(separator + urls.joinToString(separator) + separator) shouldBe urls.distinct()
        }
    }

    test("a progress fraction is always within 0..1") {
        checkAll(config, Arb.string(0..10), Arb.stringPattern("\\([0-9]{1,11}/[0-9]{1,11}\\)")) { prefix, counter ->
            val fraction = ProgressFraction.parse(prefix + counter)
            (fraction == null || fraction in 0f..1f) shouldBe true
        }
    }
})
