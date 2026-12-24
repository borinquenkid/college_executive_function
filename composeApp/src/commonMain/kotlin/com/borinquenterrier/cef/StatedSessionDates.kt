package com.borinquenterrier.cef

import kotlinx.datetime.DatePeriod
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.daysUntil
import kotlinx.datetime.plus
import kotlin.math.abs

/**
 * Reads the class-session dates a syllabus's own schedule lists as numbers ("W1  8/25, 27  Intro to
 * Databases I, II"), so [MeetingScheduleApplier] can restore them when the model skips the rows.
 *
 * Missouri S&T COMP SCI 2300 came back with every session on some runs and none on others (nightly
 * stability report, 2026-12-23): its rows name no weekday, so the model sometimes reads them as a topic
 * list. Only dates on a stated meeting day count, and [coversTerm] tells a session schedule apart from a
 * handful of due dates that happen to fall on class days.
 */
object StatedSessionDates {
    private const val MIN_SESSIONS = 6
    private const val MIN_COVERAGE = 0.6
    private const val MARKER_LOOKAHEAD = 30

    // "8/25", "8/25/26", "1/13, 14, 15" (later days share the month). Not "9.8/10", "11/23–27" as a list, or "10%".
    private val DATE_LIST = Regex(
        """(?<![\d/.])(\d{1,2})/(\d{1,2})(?:/(?:\d{4}|\d{2}))?((?:\s*,\s*\d{1,2}(?![\d/:.%]))*)(?![\d/])"""
    )
    private val NUMBER = Regex("""\d{1,2}""")
    private val NO_CLASS = Regex("""(?i)no class|holiday|(?:fall|spring|winter|thanksgiving) (?:break|vacation|recess)""")

    /** Listed dates falling on [days], sorted. Years come from [events], since the rows state none. */
    fun find(text: String, days: Set<DayOfWeek>, events: List<Event>): List<LocalDate> {
        val anchor = events.map { it.date }.sorted().let { it.getOrNull(it.size / 2) } ?: return emptyList()
        return text.lines()
            .flatMap { line -> datesIn(line, anchor) }
            .filter { it.dayOfWeek in days }
            .distinct()
            .sorted()
    }

    /** True when [dates] account for most of the meeting days from [from] to [to]: a real session schedule. */
    fun coversTerm(dates: List<LocalDate>, days: Set<DayOfWeek>, from: LocalDate, to: LocalDate): Boolean {
        val listed = dates.count { it in from..to }
        if (listed < MIN_SESSIONS) return false
        val meetings = (0..from.daysUntil(to)).count { from.plus(DatePeriod(days = it)).dayOfWeek in days }
        return listed >= meetings * MIN_COVERAGE
    }

    private fun datesIn(line: String, anchor: LocalDate): List<LocalDate> {
        val matches = DATE_LIST.findAll(line).toList()
        return matches.flatMapIndexed { i, match ->
            val nextDate = matches.getOrNull(i + 1)?.range?.first ?: line.length
            val label = line.substring(match.range.last + 1, nextDate).trimStart().take(MARKER_LOOKAHEAD)
            // "10/8 Fall Break" is a day off, not a session.
            if (NO_CLASS.containsMatchIn(label)) return@flatMapIndexed emptyList()
            val month = match.groupValues[1].toInt()
            val dayNumbers = listOf(match.groupValues[2]) + NUMBER.findAll(match.groupValues[3]).map { it.value }
            dayNumbers.mapNotNull { nearest(anchor, month, it.toInt()) }
        }
    }

    /** The occurrence of month/day closest to [anchor], so a term crossing New Year gets the right year. */
    private fun nearest(anchor: LocalDate, month: Int, day: Int): LocalDate? =
        (anchor.year - 1..anchor.year + 1)
            .mapNotNull { year -> runCatching { LocalDate(year, month, day) }.getOrNull() }
            .minByOrNull { abs(it.daysUntil(anchor)) }
}
