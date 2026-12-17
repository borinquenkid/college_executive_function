package com.borinquenterrier.cef

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import net.fortuna.ical4j.data.CalendarBuilder
import net.fortuna.ical4j.model.Component
import net.fortuna.ical4j.model.component.VEvent
import java.io.StringReader

/**
 * Whatever text a title carries, the Android/iOS export must be a calendar that an independent parser (iCal4j)
 * reads back as the same events. Titles come from AI extraction and user edits, so they are untrusted text.
 */
class IcsPropertyTest : FunSpec({

    val config = PropertyTestSupport.config

    fun parse(ics: String): List<VEvent> =
        CalendarBuilder().build(StringReader(ics)).getComponents(Component.VEVENT)

    /** RFC 5545 has one newline escape, so CRLF, CR and LF are the same text once exported. */
    fun normalized(text: String) = text.replace("\r\n", "\n").replace('\r', '\n')

    // iCal4j 4.3.0 cannot decode a backslash directly followed by a newline: it looks for "\\n" not preceded by a
    // backslash, and the correct encoding is "\\\\\\n". IcsStringBuilderTest pins that case by exact output instead.
    val decodable = arbMessyText.filter { "\\\n" !in normalized(it) }

    test("every exported event parses back with its own title and warning") {
        checkAll(config, Arb.list(arbEvent(title = decodable), 0..4)) { events ->
            val parsed = parse(IcsStringBuilder.buildIcsString(events))
            parsed shouldHaveSize events.size
            parsed.zip(events).forEach { (vEvent, event) ->
                normalized(vEvent.summary.value) shouldBe normalized(event.title)
                val warningLine = event.warning?.let { "\nWarning: $it" }.orEmpty()
                vEvent.description.value shouldBe "Source: ${event.source}\nCategory: ${event.category}$warningLine"
            }
        }
    }

    test("every line ends in CRLF and BEGIN/END markers match the event count") {
        checkAll(config, Arb.list(arbEvent(title = arbMessyText), 0..4)) { events ->
            val ics = IcsStringBuilder.buildIcsString(events)
            val lines = ics.removeSuffix("\r\n").split("\r\n")
            lines.none { '\n' in it || '\r' in it } shouldBe true
            lines.count { it == "BEGIN:VEVENT" } shouldBe events.size
            lines.count { it == "END:VEVENT" } shouldBe events.size
        }
    }
})
