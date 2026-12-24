package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime

class StatedSessionDatesTest : FunSpec({

    val tr = setOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY)
    fun d(m: Int, day: Int) = LocalDate(2026, m, day)
    fun event(title: String, date: LocalDate, cat: AcademicCategory = AcademicCategory.DEADLINE) =
        DayEvent(title = title, source = EventSource.AI_GENERATED, category = cat, date = date)
    val fall = listOf(event("Midterm", d(10, 13)))

    context("find") {
        test("a comma list shares the month, and dates off the meeting days are dropped") {
            StatedSessionDates.find("W1  8/25, 27  Intro I, II\nPhase III due 12/6", tr, fall)
                .shouldContainExactly(d(8, 25), d(8, 27))
        }
        test("a date labeled as a break or no-class day is not a session; others on the line are") {
            StatedSessionDates.find("W6  9/29, 10/1  ER Mapping  Ch. 9  No quiz; 10/8 Fall Break", tr, fall)
                .shouldContainExactly(d(9, 29), d(10, 1))
            StatedSessionDates.find("Thur 10/8 - NO CLASS; FALL BREAK", tr, fall).shouldBeEmpty()
        }
        test("dates with a year are read; scores and percentages are not dates") {
            StatedSessionDates.find("9/1/26 Lecture", tr, fall).shouldContainExactly(d(9, 1))
            StatedSessionDates.find("Quiz 9/1, 10% of grade", tr, fall).shouldContainExactly(d(9, 1))
            StatedSessionDates.find("rated 9.9/1", tr, fall).shouldBeEmpty()
        }
        test("the year is the one nearest the syllabus's own events, across New Year") {
            val winter = listOf(event("Essay", LocalDate(2026, 12, 15)))
            StatedSessionDates.find("1/5 Lecture", tr, winter).shouldContainExactly(LocalDate(2027, 1, 5))
        }
        test("no events to anchor the year, or impossible dates -> nothing") {
            StatedSessionDates.find("8/25, 27", tr, emptyList()).shouldBeEmpty()
            StatedSessionDates.find("13/45 and 2/30", tr, fall).shouldBeEmpty()
        }
    }

    test("coversTerm: weekly quiz dates in a twice-weekly course are not a session schedule") {
        val tuesdays = (0..14).map { LocalDate.fromEpochDays(d(8, 25).toEpochDays() + 7 * it) }
        StatedSessionDates.coversTerm(tuesdays, tr, d(8, 25), d(12, 10)) shouldBe false
        StatedSessionDates.coversTerm(tuesdays, setOf(DayOfWeek.TUESDAY), d(8, 25), d(12, 10)) shouldBe true
        StatedSessionDates.coversTerm(tuesdays.take(3), setOf(DayOfWeek.TUESDAY), d(8, 25), d(9, 8)) shouldBe false
    }

    context("COMP SCI 2300 when the model skips every class session (nightly stability report, 2026-12-23)") {
        val doc = GoldSet.load().first { it.id == "mst_compsci2300" }
        suspend fun text() = PdfReader().readSource(GoldSet.pdfFile(doc).absolutePath).joinToString("\n") { it.text }
        val bad = listOf(
            event("Proposal due", d(9, 15)), event("Phase I due", d(10, 6)),
            event("Fall Break", d(10, 8), AcademicCategory.HOLIDAY), event("Midterm Exam", d(10, 13)),
            event("Phase II due", d(11, 3)), event("Phase III due", d(12, 6)), event("Project Demonstrations", d(12, 8))
        ) + (23..27).map { event("Thanksgiving Break", d(11, it), AcademicCategory.HOLIDAY) }
        val expected = listOf(
            d(8, 25), d(8, 27), d(9, 1), d(9, 3), d(9, 8), d(9, 10), d(9, 15), d(9, 17), d(9, 22), d(9, 24),
            d(9, 29), d(10, 1), d(10, 6), d(10, 13), d(10, 15), d(10, 20), d(10, 22), d(10, 27), d(10, 29),
            d(11, 3), d(11, 5), d(11, 10), d(11, 12), d(11, 17), d(11, 19), d(12, 1), d(12, 3), d(12, 8), d(12, 10)
        )

        test("no semester dates and no school calendar: every listed session is restored at the class time") {
            val out = MeetingScheduleApplier.apply(bad, text(), window = null)
            val sessions = out.filter { it.category == AcademicCategory.CLASS }
            sessions.map { it.date } shouldContainExactly expected
            sessions.forEach { it.shouldBeInstanceOf<TimeEvent>().startTime shouldBe LocalTime(15, 30) }
            sessions.first().warning!! shouldContain "dates in its schedule"
            out.size shouldBe bad.size + expected.size
        }
        test("semester dates set: same sessions, none in finals week") {
            val dates = MeetingScheduleApplier.apply(bad, text(), d(8, 24) to d(12, 18))
                .filter { it.category == AcademicCategory.CLASS }.map { it.date }
            dates shouldContainExactly expected
            dates shouldNotContain d(12, 15)
        }
        test("end to end through EventGenerationService, as the nightly stability report replays it") {
            // Normalization marks the midterm as an exam, and exam days get no separate class session.
            AppPipelineReplay.run(bad, text())
                .filter { it.category == AcademicCategory.CLASS }.map { it.date }.sorted() shouldContainExactly
                expected - d(10, 13)
        }
        test("sessions the model did find are kept, not duplicated") {
            val found = event("Intro to Databases I", d(8, 25), AcademicCategory.CLASS)
            val sessions = MeetingScheduleApplier.apply(bad + found, text(), window = null)
                .filter { it.category == AcademicCategory.CLASS }
            sessions.size shouldBe expected.size
            sessions.single { it.date == d(8, 25) }.title shouldBe "Intro to Databases I"
        }
    }
})
