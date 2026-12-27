package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class DateFixTest {
    @Test fun rollsOver() {
        assertEquals("2027-01-02", DateFix.text("2026-12-33"))
        assertEquals("2027-01-03T10:00", DateFix.text("2026-12-34T10:00"))
        assertEquals("2027-03-01", DateFix.text("2027-02-29"))
        assertEquals("2028-02-29", DateFix.text("2028-02-29"))
        assertEquals("2027-01-05", DateFix.text("2026-13-05"))
        assertEquals("2026-12-27", DateFix.text("2026-12-27"))
        assertEquals("call 0040-72-123 now", DateFix.text("call 0040-72-123 now"))
    }

    @Test fun args() {
        val o = buildJsonObject { put("from", "2026-12-27"); put("to", "2026-12-33"); put("limit", 5) }
        val f = DateFix.args(o)
        assertEquals(JsonPrimitive("2027-01-02"), f["to"]); assertEquals(o["from"], f["from"]); assertEquals(o["limit"], f["limit"])
    }
}
