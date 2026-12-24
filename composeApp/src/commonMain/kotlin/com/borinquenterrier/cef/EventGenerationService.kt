package com.borinquenterrier.cef

import kotlin.time.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okio.ByteString.Companion.encodeUtf8

/** Extraction result: the events to use, plus how many the semester [window] dropped as out of term. */
data class ExtractionOutcome(
    val events: List<Event>,
    val outsideWindow: Int = 0,
    val window: Pair<LocalDate, LocalDate>? = null
)

/**
 * Generates candidate calendar events from a source via AI — either deliverables
 * extracted directly from the document, or a proactive study plan that schedules
 * around the student's existing calendar and preferences. Both paths normalize and
 * de-duplicate the AI's output the same way, which is why they live together.
 */
class EventGenerationService(
    private val aiService: AIService,
    private val normalizationService: NormalizationService,
    private val syllabusAuditor: SyllabusAuditor,
    private val preferencesRepository: PreferencesPort = PreferencesPort.NoOp,
    private val userPreferenceMemoryRepository: UserPreferenceMemoryRepository = UserPreferenceMemoryRepository.NoOp,
    // Optional analysis cache: skips the (expensive) LLM extraction + audit for a source whose
    // content we have already analyzed. Shared by every extractDeliverables caller. Null disables it.
    private val cacheRepository: AnalysisCacheRepository? = null,
    private val clock: Clock = Clock.System,
    // Events already stored from other sources (e.g. the school calendar's holidays and class-day
    // bounds) — lets MeetingScheduleApplier avoid generating sessions on institutional days off.
    private val knownEvents: suspend () -> List<Event> = { emptyList() }
) {
    private companion object {
        // Bump when anything between source content and the cached result changes: the AI
        // extraction prompt (EventBuilder), the post-LLM pipeline (normalize/dedup/prefix-strip),
        // etc. The cache key only hashes the source content, not the prompt or pipeline version,
        // so any of these changing without a bump means old entries — produced under the previous
        // logic — get served stale for up to CACHE_TTL_MS instead of being ignored.
        // v4: weekNumber/dayName provenance fields + WeekAnchorDateResolver date grounding.
        // v5: off-by-one year remap before year-grounding; CLASS events exempt from
        //     dedupSubmissionPairs' keep-later fold.
        // v6: citation-year-aware year grounding, dominant-year fallback, no-date-evidence drop,
        //     defaulted-to-today drop, HOLIDAY exempt from the keep-later fold. (Meeting-pattern
        //     application runs after the cache, so it needs no bump.)
        // v7: prompt reads dated schedule rows without weekday names as class sessions.
        const val GENERATION_CACHE_VERSION = 7
        const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    }
    /**
     * Extracts deliverables from [source]'s full text, auditing syllabi for ambiguities
     * first and appending any findings as warnings on the generated events.
     *
     * [onProgress] receives a human-readable status string after each batch so callers
     * can show per-page progress rather than a static spinner.
     */
    suspend fun extractDeliverables(
        source: SourceItem,
        onProgress: ((message: String) -> Unit)? = null
    ): List<Event> = extractWithOutcome(source, onProgress).events

    /**
     * Same extraction as [extractDeliverables], plus how many events the semester window dropped, so the
     * caller can tell the student (a fall syllabus added during a summer window otherwise loses its events
     * with no explanation).
     */
    suspend fun extractWithOutcome(
        source: SourceItem,
        onProgress: ((message: String) -> Unit)? = null
    ): ExtractionOutcome = AppTracer.current.span(
        "events.extract_deliverables",
        mapOf("source.title_hash" to TelemetryIdHasher.hash(source.title), "source.category" to source.category.name)
    ) {
        val prefs = preferencesRepository.getPreferences()

        // Cache hit: reuse the previously analyzed events (skips the LLM extraction + audit), but
        // re-apply the semester window since that config can change between runs.
        val cacheKey = generationCacheKey(source.fragments)
        readCachedEvents(cacheKey)?.let { cachedEvents ->
            setAttribute("events.cache_hit", "true")
            onProgress?.invoke("Using cached analysis.")
            return@span finish(cachedEvents, source, prefs)
        }
        setAttribute("events.cache_hit", "false")

        val syllabusText = source.fragments.joinToString("\n\n") { it.text }
        val auditWarnings = auditFor(source, syllabusText, onProgress)
        val batches = batchesFor(source.fragments)
        setAttribute("source.batch_count", batches.size.toLong())
        val allEvents = generateAll(batches, onProgress)
        val dated = groundEvents(allEvents, source, syllabusText)
        val normalized = normalize(reconcileMeetings(dated, source))
        val withWarnings = withAuditWarnings(normalized, auditWarnings)

        // Cache the content-deterministic result (post-normalize, incl. audit warnings) BEFORE the
        // semester filter, so a config change is reflected on the next call without a re-run.
        writeCachedEvents(cacheKey, withWarnings)

        finish(withWarnings, source, prefs).also {
            setAttribute("events.extracted_count", it.events.size.toLong())
            setAttribute("events.dropped_outside_window", it.outsideWindow.toLong())
        }
    }

    private suspend fun auditFor(source: SourceItem, syllabusText: String, onProgress: ((String) -> Unit)?): List<String> {
        if (source.category != SourceCategory.SYLLABUS) return emptyList()
        onProgress?.invoke("Auditing source for ambiguities...")
        return syllabusAuditor.audit(syllabusText)
    }

    private fun batchesFor(fragments: List<SourceFragment>): List<List<SourceFragment>> {
        val isText = fragments.firstOrNull()?.type == SourceType.TEXT
        return if (isText && fragments.size > SourceFragmentBatcher.BATCH_SIZE) SourceFragmentBatcher.batch(fragments)
        else listOf(fragments)
    }

    private suspend fun generateAll(batches: List<List<SourceFragment>>, onProgress: ((String) -> Unit)?): List<Event> =
        batches.flatMapIndexed { i, batch ->
            val pages = batch.mapNotNull { it.pageNumber }
            val label = if (pages.isNotEmpty()) "pages ${pages.min()}–${pages.max()}" else "section ${i + 1}"
            onProgress?.invoke("Extracting events from $label (${i + 1}/${batches.size})...")
            aiService.generateCalendarEvents(batch)
        }

    /**
     * Year-level confabulation checks, run once against the FULL document text, not per batch. A batch's own
     * text can easily lack the document's year (e.g. a batch holding a weekly test schedule but not the
     * syllabus header), which would false-drop real events if grounded against only that batch. See
     * GroundingGuardAIService's kdoc. Order: recover the off-by-one year, drop what stays ungrounded, keep the
     * dominant year when the source states none, drop everything for a source with nothing datable, then drop
     * undatable items that landed on today's date.
     */
    private fun SpanScope.groundEvents(allEvents: List<Event>, source: SourceItem, syllabusText: String): List<Event> {
        val years = GeminiAIService.extractSourceYears(syllabusText)
        val remapped = GeminiAIService.remapOffByOneYears(allEvents, years)
        setAttribute("events.remapped_off_by_one_years",
            remapped.zip(allEvents).count { (after, before) -> after !== before }.toLong())
        val grounded = GeminiAIService.filterToSourceYears(remapped, years)
        setAttribute("events.dropped_ungrounded_years", (remapped.size - grounded.size).toLong())
        val yearConsistent = GeminiResponseParser.keepDominantYearWhenUngrounded(grounded, years)
        // A syllabus with nothing datable in it (e.g. a phase/points handout) cannot ground any event.
        val evidenced = if (source.category == SourceCategory.SYLLABUS &&
            !SourceDateEvidence.hasDatableContent(syllabusText)
        ) emptyList() else yearConsistent
        setAttribute("events.dropped_no_date_evidence", (yearConsistent.size - evidenced.size).toLong())
        // The prompt carries "Today's Date"; undatable items tend to land on it.
        val today = clock.todayIn(TimeZone.currentSystemDefault())
        val notDefaultedToToday = SourceDateEvidence.dropUnmentionedToday(evidenced, syllabusText, today)
        setAttribute("events.dropped_defaulted_to_today", (evidenced.size - notDefaultedToToday.size).toLong())
        return notDefaultedToToday
    }

    /**
     * Syllabi state their meeting pattern outright: fill any class dates the per-date LLM tagging missed before
     * normalize(), so synthesized events get the same dedup/ID/timestamp treatment as extracted ones.
     */
    private fun SpanScope.reconcileMeetings(events: List<Event>, source: SourceItem): List<Event> {
        if (source.category != SourceCategory.SYLLABUS) return events
        val inTerm = MeetingScheduleApplier.dropClassesOutsideOwnTerm(events)
        setAttribute("events.dropped_classes_outside_term", (events.size - inTerm.size).toLong())
        val filled = ClassMeetingReconciler.fillMissedMeetings(inTerm)
        setAttribute("events.class_meetings_inferred", (filled.size - inTerm.size).toLong())
        return filled
    }

    private fun withAuditWarnings(events: List<Event>, auditWarnings: List<String>): List<Event> {
        if (auditWarnings.isEmpty()) return events
        val combined = auditWarnings.joinToString("; ")
        return events.map { event ->
            val warning = event.warning?.let { "$it; $combined" } ?: combined
            when (event) {
                is TimeEvent -> event.copy(warning = warning)
                is DayEvent -> event.copy(warning = warning)
            }
        }
    }

    /**
     * Post-cache steps shared by the fresh and cached paths: they depend on state that can change
     * without the source changing (the semester window, other loaded sources), so they must never be
     * baked into the cached result.
     */
    private suspend fun finish(events: List<Event>, source: SourceItem, prefs: StudyPreferences): ExtractionOutcome {
        val window = SemesterFilter.window(prefs)
        val text = source.fragments.joinToString("\n") { it.text }
        // Other sources are read only when there is a meeting pattern to apply.
        val withMeetings = if (source.category == SourceCategory.SYLLABUS && MeetingPatternParser.parse(text) != null) {
            val others = knownEvents().filter { it.sourceId != source.title }
            assignIdsAndTimestamps(MeetingScheduleApplier.apply(events, text, window, others))
        } else {
            events
        }
        // Constrain to the active semester window at the generation choke point so EVERY caller
        // (studio staging AND the auto-push pipeline) drops out-of-term events before they can be
        // pushed to the calendar — not just hidden in the view.
        // Tag with the originating source so deleting that source removes its events and the
        // reconciler can spot orphans (events whose source no longer exists).
        val inWindow = SemesterFilter.apply(withMeetings, window)
        return ExtractionOutcome(
            events = inWindow.map { it.withSourceId(source.title) },
            outsideWindow = withMeetings.size - inWindow.size,
            window = window
        )
    }

    private fun generationCacheKey(fragments: List<SourceFragment>): String =
        "${ContentHasher.hash(fragments)}-v$GENERATION_CACHE_VERSION"

    private suspend fun readCachedEvents(key: String): List<Event>? {
        val cached = cacheRepository?.getCached(key) ?: return null
        if (clock.now().toEpochMilliseconds() - cached.createdAt > CACHE_TTL_MS) return null
        if (cached.cachedEventsJson.isBlank()) return null
        return runCatching { Json.decodeFromString<List<Event>>(cached.cachedEventsJson) }.getOrNull()
    }

    private suspend fun writeCachedEvents(key: String, events: List<Event>) {
        val repo = cacheRepository ?: return
        repo.putCache(
            CachedAnalysis(
                sourceHash = key,
                cachedEventsJson = Json.encodeToString(events),
                cachedMetadataJson = null,
                createdAt = clock.now().toEpochMilliseconds()
            )
        )
    }

    /**
     * Generates a study plan for [source], scheduling around [existingEvents] and any
     * user preference constraints so the AI avoids proposing colliding study blocks.
     */
    suspend fun generateStudyPlan(source: SourceItem, existingEvents: List<Event>): StudyPlanResult =
        AppTracer.current.span(
            "events.generate_study_plan",
            mapOf("source.title_hash" to TelemetryIdHasher.hash(source.title), "calendar.existing_count" to existingEvents.size.toString())
        ) {
            val syllabusText = source.fragments.joinToString("\n\n") { it.text }
            val existingScheduleText = buildScheduleContext(existingEvents)

            val preferences = preferencesRepository.getPreferences()
            val planEvents = aiService.generateStudyPlan(syllabusText, existingScheduleText, preferences)

            // Catch confabulation inside the pipeline: split into push-ready events and a
            // needs-date-resolution channel (the latter is surfaced to the date-picker dialog).
            val result = StudyPlanResolver.resolve(normalize(planEvents), syllabusText)
            setAttribute("events.planned_count", result.grounded.size.toLong())
            setAttribute("events.needs_resolution_count", result.needsResolution.size.toLong())
            result.copy(grounded = result.grounded.map { it.withSourceId(source.title) })
        }

    private suspend fun buildScheduleContext(existingEvents: List<Event>): String {
        var scheduleText = existingEvents.joinToString("\n") { event ->
            when (event) {
                is TimeEvent -> "- ${event.title} on ${event.date} from ${event.startTime} to ${event.endTime}"
                is DayEvent -> "- ${event.title} on ${event.date} (All Day)"
            }
        }

        val userConstraints = userPreferenceMemoryRepository.getDerivedConstraints()
        if (userConstraints.isNotEmpty()) {
            val formatHour = { hour: Int -> "${hour.toString().padStart(2, '0')}:00" }
            val constraintsStr = userConstraints.joinToString("\n") {
                "- Restricted: DO NOT schedule any STUDY_BLOCK on ${it.dayOfWeek} from ${
                    formatHour(
                        it.startHour
                    )
                } to ${formatHour(it.endHour)}"
            }
            scheduleText += "\n\nUser Preference Constraints (strictly avoid scheduling study blocks here):\n$constraintsStr"
        }
        return scheduleText
    }

    private fun normalize(events: List<Event>): List<Event> {
        // Strip any LLM-leaked category label ("DEADLINE: …", "STUDY_BLOCK: …") from the display
        // title before dedup + id generation, so it never persists and dedup compares clean titles.
        val cleaned = events.map { event ->
            val clean = EventDeduplicator.stripLeakedCategoryPrefix(event.title)
            if (clean == event.title) event else when (event) {
                is TimeEvent -> event.copy(title = clean)
                is DayEvent -> event.copy(title = clean)
            }
        }
        val extracted = normalizationService.extract(cleaned)
        return assignIdsAndTimestamps(EventDeduplicator.dedup(extracted))
    }

    private fun assignIdsAndTimestamps(events: List<Event>): List<Event> {
        val now = clock.now().toEpochMilliseconds()
        return events.map { event ->
            val ided = if (event.id == null) {
                val idContent =
                    "${event.title}|${EventDeduplicator.dateOf(event)}|${if (event is TimeEvent) event.startTime else ""}|${event.category}"
                val deterministicId = generateDeterministicId(idContent)
                when (event) {
                    is TimeEvent -> event.copy(id = deterministicId)
                    is DayEvent -> event.copy(id = deterministicId)
                }
            } else {
                event
            }
            // Stamp a creation timestamp so sync doesn't perpetually treat freshly-generated events
            // (updatedAt=0) as older than their remote copies and overwrite them forever.
            if (ided.updatedAt == 0L) ided.withUpdatedAt(now) else ided
        }
    }

    private fun generateDeterministicId(content: String): String {
        return content.encodeUtf8().sha256().hex().take(24)
    }
}
