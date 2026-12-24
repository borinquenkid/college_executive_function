package com.borinquenterrier.cef

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.borinquenterrier.cef.db.AppDatabase
import com.russhwolf.settings.MapSettings
import io.kotest.core.spec.style.FunSpec
import kotlin.time.Duration.Companion.milliseconds

/**
 * REPORT-ONLY per-document stability (T5): each gold-set file is extracted [runs] times with fresh services and
 * the event sets are compared. Writes `evals/current_stability.json`; asserts nothing (thresholds come from
 * observed data, ADR 0004). `-PgoldFilter=<id>` limits it to one file and skips the write.
 */
class StabilityEvaluationIntegrationTest : FunSpec({

    val runs = System.getProperty("stabilityRuns")?.toIntOrNull() ?: 3

    test("Report per-document extraction stability on the gold set").config(
        timeout = (AI_INTEGRATION_TIMEOUT_MS * 40).milliseconds,
        invocationTimeout = (AI_INTEGRATION_TIMEOUT_MS * 40).milliseconds
    ) {
        val apiKey = resolveApiKey("STABILITY EVALUATION") ?: return@config
        val only = System.getProperty("goldFilter")
        val perDocument = mutableMapOf<String, DocumentStability>()
        val perDocumentInApp = mutableMapOf<String, DocumentStability>()
        fun List<Event>.forScoring() = map { StabilityEvent(it.date.toString(), it.title) }
        var modelUsed: String? = null

        for (doc in GoldSet.load().filter { only == null || it.id == only }) {
            val text = PdfReader().readSource(GoldSet.pdfFile(doc).absolutePath).joinToString("\n\n") { it.text }
            val fragments = SourceProcessor.process(text)
            val rawRuns = (1..runs).map { run ->
                // Fresh DB and service per run: no analysis cache, no cross-run state.
                val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
                AppDatabase.Schema.create(driver)
                val database = AppDatabase(driver)
                val settings = MapSettings().apply { putString("CEF_GEMINI_API_KEY", apiKey) }
                val aiService = RealAIService(settings, Logger(settings), database)
                try {
                    val events = skipIfQuotaExhausted("generateCalendarEvents[${doc.id}#$run]") {
                        aiService.generateCalendarEvents(fragments)
                    }
                    modelUsed = database.appDatabaseQueries.getSelectedModel("preferred_gemini_model")
                        .executeAsOneOrNull() ?: modelUsed
                    events
                } catch (e: org.opentest4j.TestAbortedException) {
                    throw e
                } catch (e: Exception) {
                    println("  ${doc.id} run $run: EXTRACTION FAILED (${e::class.simpleName}: ${e.message?.take(100)})")
                    null
                } finally {
                    driver.close()
                }
            }
            val perRun = rawRuns.map { it?.forScoring() }
            val s = StabilityScorer.score(perRun)
            val inApp = StabilityScorer.score(rawRuns.map { raw -> raw?.let { AppPipelineReplay.run(it, text).forScoring() } })
            perDocumentInApp[doc.id] = inApp
            // Diagnostic: show what each run produced on the dates that differ between runs.
            s.unstableDates.forEach { d ->
                perRun.forEachIndexed { i, run ->
                    println("    $d run ${i + 1}: " + (run?.filter { it.date == d }?.joinToString(" | ") { "'${it.title}'" }.orEmpty().ifEmpty { "(none)" }))
                }
            }
            perDocument[doc.id] = s
            println(
                "  ${doc.id}: events ${s.minEvents}-${s.maxEvents}, date sets ${s.distinctDateSets}, " +
                    "dates ${if (s.dateSetStable) "STABLE" else "UNSTABLE"}, " +
                    "events ${if (s.eventSetStable) "STABLE" else "UNSTABLE"}, failed runs ${s.failedRuns}" +
                    if (s.unstableDates.isNotEmpty()) ", unstable dates ${s.unstableDates}" else ""
            )
            println(
                "  ${doc.id} in app: events ${inApp.minEvents}-${inApp.maxEvents}, " +
                    "dates ${if (inApp.dateSetStable) "STABLE" else "UNSTABLE ${inApp.unstableDates}"}"
            )
        }

        val metrics = StabilityEvalMetrics(runs, perDocument, modelUsed, perDocumentInApp)
        println(
            "STABILITY: ${metrics.dateStableDocuments}/${metrics.comparableDocuments} documents date-stable, " +
                "${metrics.eventStableDocuments}/${metrics.comparableDocuments} event-stable over $runs runs"
        )
        if (only == null) EvalBaseline.writeCurrent("stability", StabilityEvalMetrics.serializer(), metrics)
    }
})
