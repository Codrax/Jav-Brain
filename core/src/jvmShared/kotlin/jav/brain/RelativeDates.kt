package jav.brain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * Facts are kept for months: "next Tuesday" must become "on Tuesday 29 December 2026" before it's saved
 * (the model doesn't do it reliably). Handles today / tonight / tomorrow / the day after tomorrow,
 * (next|this|on) <weekday>, next week / next month.
 */
object RelativeDates {
    private val fmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Locale.ENGLISH)
    private val days = DayOfWeek.entries.associateBy { it.name.lowercase() }

    fun resolve(text: String, today: LocalDate = LocalDate.now()): String {
        var t = text
        fun on(d: LocalDate) = "on ${d.format(fmt)}"
        t = Regex("""\bthe day after tomorrow\b""", RegexOption.IGNORE_CASE).replace(t) { on(today.plusDays(2)) }
        t = Regex("""\btomorrow\b""", RegexOption.IGNORE_CASE).replace(t) { on(today.plusDays(1)) }
        t = Regex("""\b(today|tonight)\b""", RegexOption.IGNORE_CASE).replace(t) { m -> (if (m.value.lowercase() == "tonight") "on the evening of " else "on ") + today.format(fmt) }
        t = Regex("""\b(?:on |next |this |coming )?(monday|tuesday|wednesday|thursday|friday|saturday|sunday)\b""", RegexOption.IGNORE_CASE).replace(t) { m ->
            // Already a full date ("Tuesday 29 December"): leave it.
            val after = t.substring(m.range.last + 1).trimStart()
            if (after.firstOrNull()?.isDigit() == true) m.value
            else on(today.with(TemporalAdjusters.next(days.getValue(m.groupValues[1].lowercase()))))
        }
        t = Regex("""\bnext week\b""", RegexOption.IGNORE_CASE).replace(t) {
            "in the week of ${today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)).format(fmt)}"
        }
        t = Regex("""\bnext month\b""", RegexOption.IGNORE_CASE).replace(t) {
            "in ${today.plusMonths(1).format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH))}"
        }
        return t.replace(Regex("\\bon on\\b"), "on")
    }
}
