package com.borinquenterrier.cef

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.alphanumeric
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.of
import io.kotest.property.arbitrary.orNull
import io.kotest.property.arbitrary.string
import kotlinx.datetime.DayOfWeek
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime

/**
 * Shared config and generators for the `*PropertyTest` classes.
 *
 * The seed is fixed by default so a PR check or release build can never fail on a counterexample unrelated to
 * the change being built. Hunt for new ones with `-PpropertySeed=random -PpropertyIterations=20000`; Kotest
 * prints the failing seed, which `-PpropertySeed=<n>` replays.
 */
internal object PropertyTestSupport {
    private const val DEFAULT_SEED = 20_261_217L
    private const val DEFAULT_ITERATIONS = 500

    private val seed: Long? = when (val raw = System.getProperty("propertySeed")) {
        null -> DEFAULT_SEED
        "random" -> null
        else -> raw.toLong()
    }
    private val iterations: Int = System.getProperty("propertyIterations")?.toInt() ?: DEFAULT_ITERATIONS

    val config: PropTestConfig get() = PropTestConfig(seed = seed, iterations = iterations)
}

private val TERM_START = LocalDate(2026, 8, 24)

/** Dates within [days] of a fixed term start; keep the range small to make same-date collisions likely. */
internal fun arbDate(days: Int = 120): Arb<LocalDate> =
    Arb.int(0 until days).map { LocalDate.fromEpochDays(TERM_START.toEpochDays() + it) }

internal fun arbTime(stepMinutes: Int = 1): Arb<LocalTime> =
    Arb.int(0 until 24 * 60 / stepMinutes).map { LocalTime.fromSecondOfDay(it * stepMinutes * 60) }

/** Titles built from a small syllabus vocabulary, so the deduplicator's folding rules actually trigger. */
internal val arbSyllabusTitle: Arb<String> = arbitrary {
    val prefix = Arb.of("", "", "Submit ", "Complete ", "DEADLINE: ", "Your ").bind()
    val core = Arb.of(
        "Final Paper", "Issue Brief 1", "Issue Brief #2", "Midterm Exam", "Lab Report", "HIS 378W", "Thanksgiving Break"
    ).bind()
    val suffix = Arb.of("", "", " Due", " Drafting", ": Hidden Systems", " (final draft)", ".").bind()
    prefix + core + suffix
}

internal fun arbEvent(
    title: Arb<String> = arbSyllabusTitle,
    date: Arb<LocalDate> = arbDate(),
    category: Arb<AcademicCategory> = Arb.enum<AcademicCategory>()
): Arb<Event> = arbitrary {
    if (Arb.boolean().bind()) arbTimeEvent(title, date, category).bind() else arbDayEvent(title, date, category).bind()
}

internal fun arbDayEvent(
    title: Arb<String> = arbSyllabusTitle,
    date: Arb<LocalDate> = arbDate(),
    category: Arb<AcademicCategory> = Arb.enum<AcademicCategory>()
): Arb<DayEvent> = arbitrary {
    DayEvent(
        id = arbId.bind(),
        title = title.bind(),
        source = Arb.enum<EventSource>().bind(),
        category = category.bind(),
        syncStatus = Arb.enum<SyncStatus>().bind(),
        updatedAt = Arb.int(0..1_000_000).bind().toLong(),
        warning = arbWarning.bind(),
        gradeWeight = arbWeight.bind(),
        completionStatus = Arb.enum<CompletionStatus>().bind(),
        sourceId = arbId.bind(),
        date = date.bind(),
        recurrence = arbRecurrence.bind()
    )
}

/** Start and end are independent unless [ordered], because the model does emit inverted and zero-length times. */
internal fun arbTimeEvent(
    title: Arb<String> = arbSyllabusTitle,
    date: Arb<LocalDate> = arbDate(),
    category: Arb<AcademicCategory> = Arb.enum<AcademicCategory>(),
    ordered: Boolean = true
): Arb<TimeEvent> = arbitrary {
    val start = Arb.int(0..24 * 60 - 2).bind()
    val end = if (ordered) Arb.int(start + 1..24 * 60 - 1).bind() else Arb.int(0..24 * 60 - 1).bind()
    val day = arbDayEvent(title, date, category).bind()
    TimeEvent(
        id = day.id,
        title = day.title,
        source = day.source,
        category = day.category,
        syncStatus = day.syncStatus,
        updatedAt = day.updatedAt,
        warning = day.warning,
        studyPlanStart = day.date.toString().takeIf { Arb.boolean().bind() },
        gradeWeight = day.gradeWeight,
        completionStatus = day.completionStatus,
        sourceId = day.sourceId,
        startTime = LocalTime(start / 60, start % 60),
        endTime = LocalTime(end / 60, end % 60),
        date = day.date,
        recurrence = day.recurrence
    )
}

/** Free text as a syllabus or a student might produce it, weighted towards characters that formats must escape. */
internal val arbMessyText: Arb<String> = arbitrary {
    val pieces = Arb.of("Essay", "Read", " ", ",", ";", ":", "\\", "\n", "\r\n", "\r", "\"", "é", "日本", "🎓", "END:VEVENT", "BEGIN:VEVENT")
    "T" + Arb.list(pieces, 0..10).bind().joinToString("") + "t"
}

/** Non-empty weekday subsets from a bitmask; Arb.set over an enum can give up before drawing all seven. */
internal val arbWeekdays: Arb<Set<DayOfWeek>> =
    Arb.int(1..127).map { mask -> DayOfWeek.entries.filter { mask shr it.ordinal and 1 == 1 }.toSet() }

private val arbRecurrence: Arb<Recurrence?> = arbitrary {
    val start = arbDate().bind()
    Recurrence(
        daysOfWeek = arbWeekdays.bind().toList(),
        startDate = start,
        endDate = LocalDate.fromEpochDays(start.toEpochDays() + Arb.int(0..60).bind())
    )
}.orNull(0.7)
private val arbId: Arb<String?> = Arb.string(8, Codepoint.alphanumeric()).orNull(0.3)
private val arbWarning: Arb<String?> = Arb.element("check date", "late, verify; please").orNull(0.6)
private val arbWeight: Arb<Float?> = Arb.int(1..100).map { it / 100f }.orNull(0.5)
