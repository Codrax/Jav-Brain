package jav.brain

/**
 * The time in another place (owner: "a timezone feature (separate of the clock app) telling you what time it is in other
 * places"): this Jav's own `time.in {place}`, offline from the time-zone database (cities, countries, US states, "PST", "UTC+3").
 */
class PlaceTime(
    /** As the owner named it, tidied ("Tokyo", "PST"). */
    val place: String,
    val zone: String,
    /** HH:mm there. */
    val time: String,
    /** "Tuesday 29 December". */
    val day: String,
    /** -1 = yesterday there, +1 = tomorrow there, 0 = the same day. */
    val dayShift: Int,
    /** Minutes ahead of here (negative = behind). */
    val aheadMin: Int,
) {
    /** "7 hours ahead of you", "5 hours 30 minutes behind you", "the same time as here". */
    fun diffText(): String {
        if (aheadMin == 0) return "the same time as here"
        val a = kotlin.math.abs(aheadMin); val h = a / 60; val m = a % 60
        val n = listOfNotNull(h.takeIf { it > 0 }?.let { "$it hour" + if (it == 1) "" else "s" }, m.takeIf { it > 0 }?.let { "$it minutes" }).joinToString(" ")
        return "$n " + if (aheadMin > 0) "ahead of you" else "behind you"
    }
}

internal expect fun placeTime(place: String, epochMs: Long): PlaceTime?
