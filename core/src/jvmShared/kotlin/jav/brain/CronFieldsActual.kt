package jav.brain

internal actual fun cronFields(epochMs: Long): IntArray {
    val t = java.time.Instant.ofEpochMilli(epochMs).atZone(java.time.ZoneId.systemDefault())
    return intArrayOf(t.minute, t.hour, t.dayOfMonth, t.monthValue, t.dayOfWeek.value % 7)
}
