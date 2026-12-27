package jav.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Dates the model added up past the month's end (owner's log: "from 2026-12-27 to 2026-12-33", then 12-34) roll over
 * into the next month / year: 2026-12-33 → 2027-01-02, 2026-13-05 → 2027-01-05. Real dates are left as they are.
 */
object DateFix {
    private val DATE = Regex("""(?<!\d)(\d{4})-(\d{1,2})-(\d{1,2})(?!\d)""")

    fun text(s: String): String = DATE.replace(s) { m ->
        val (y, mo, d) = m.destructured
        val year = y.toInt(); val month = mo.toInt(); val day = d.toInt()
        if (month in 1..12 && day in 1..daysIn(year, month)) m.value
        // Only what looks like a date counted a bit too far (not a phone number or a code in a message's text).
        else if (year !in 1900..2200 || month !in 1..13 || day !in 1..62) m.value
        else {
            // months past 12 into years, then days past the month's end into months
            var yy = year + (month - 1) / 12; var mm = (month - 1) % 12 + 1; var dd = day
            while (dd > daysIn(yy, mm)) { dd -= daysIn(yy, mm); mm++; if (mm > 12) { mm = 1; yy++ } }
            "$yy-${mm.toString().padStart(2, '0')}-${dd.toString().padStart(2, '0')}"
        }
    }

    fun args(o: JsonObject): JsonObject = JsonObject(o.mapValues { (_, v) -> element(v) })

    private fun element(e: JsonElement): JsonElement = when (e) {
        is JsonPrimitive -> if (e.isString) JsonPrimitive(text(e.content)) else e
        is JsonObject -> args(e)
        is JsonArray -> JsonArray(e.map(::element))
        else -> e
    }

    fun daysIn(y: Int, m: Int): Int = when (m) {
        2 -> if (y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }
}
