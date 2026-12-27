package jav.brain

/**
 * Workflow schedules (owner: "auto run … at times, explained naturally in words … a repeating interval with a cron-like
 * UI"): a five-field cron expression, "minute hour day-of-month month day-of-week" (day of week 0–7, 0 and 7 = Sunday,
 * names allowed). [describe] says it in words, [fromWords] reads the owner's words ("every weekday at 8",
 * "every 15 minutes", "mondays and fridays at 6 pm"), [matches] is what the brain checks every minute.
 */
object Cron {
    private val DAY_NAMES = listOf("sun", "mon", "tue", "wed", "thu", "fri", "sat")
    private val MONTH_NAMES = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
    private val DAY_WORDS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private val MONTH_WORDS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")
    private val RANGES = listOf(0..59, 0..23, 1..31, 1..12, 0..7)

    /** The values each field allows, or null when [expr] isn't a valid five-field cron expression. */
    fun parse(expr: String): List<Set<Int>>? {
        val f = expr.trim().lowercase().split(Regex("\\s+"))
        if (f.size != 5) return null
        return f.mapIndexed { i, s -> field(s, RANGES[i], if (i == 4) DAY_NAMES else if (i == 3) MONTH_NAMES else null) ?: return null }
            .let { it.toMutableList().also { l -> if (7 in l[4]) l[4] = l[4] - 7 + 0 } }
    }

    private fun field(s: String, range: IntRange, names: List<String>?): Set<Int>? {
        val out = mutableSetOf<Int>()
        for (part in s.split(',')) {
            val (body, stepS) = part.split('/').let { if (it.size > 2) return null else it[0] to it.getOrNull(1) }
            val step = stepS?.let { it.toIntOrNull()?.takeIf { n -> n > 0 } ?: return null } ?: 1
            fun num(t: String): Int? = t.toIntOrNull() ?: names?.indexOf(t.take(3))?.takeIf { it >= 0 }?.let { if (names.size == 12) it + 1 else it }
            val r = when {
                body == "*" -> range
                '-' in body -> { val (a, b) = body.split('-', limit = 2); (num(a) ?: return null)..(num(b) ?: return null) }
                else -> num(body)?.let { if (stepS != null) it..range.last else it..it } ?: return null
            }
            if (r.first < range.first || r.last > range.last || r.first > r.last) return null
            out += r.step(step)
        }
        return out
    }

    fun valid(expr: String) = parse(expr) != null

    /** [t]: minute, hour, day of month, month (1–12), day of week (0 = Sunday). Cron's rule: when both day fields are
     *  restricted, either one matching is enough. */
    fun matches(expr: String, t: IntArray): Boolean {
        val f = parse(expr) ?: return false
        if (t[0] !in f[0] || t[1] !in f[1] || t[3] !in f[3]) return false
        val domAll = f[2].size == 31; val dowAll = f[4].size == 7
        return when {
            domAll && dowAll -> true
            domAll -> t[4] in f[4]
            dowAll -> t[2] in f[2]
            else -> t[2] in f[2] || t[4] in f[4]
        }
    }

    private fun hhmm(h: Int, m: Int) = "${h.toString().padStart(2, '0')}:${m.toString().padStart(2, '0')}"
    private fun list(words: List<String>) = if (words.size <= 1) words.joinToString("") else words.dropLast(1).joinToString(", ") + " and " + words.last()
    private fun ordinal(n: Int) = "$n" + if (n % 100 in 11..13) "th" else when (n % 10) { 1 -> "st"; 2 -> "nd"; 3 -> "rd"; else -> "th" }

    /** Evenly spaced from the start of the range (a step, like "every 15"). */
    private fun stepOf(s: Set<Int>, range: IntRange): Int? {
        if (s.size < 2 || s.min() != range.first) return null
        val sorted = s.sorted(); val d = sorted[1] - sorted[0]
        return d.takeIf { d > 1 && sorted.zipWithNext().all { (a, b) -> b - a == d } && sorted.last() + d > range.last }
    }

    /** "Every weekday at 08:00", "Every 15 minutes", "On the 1st of every month at 09:00"… */
    fun describe(expr: String): String {
        val f = parse(expr) ?: return "Never (not a valid schedule: \"$expr\")"
        val (mins, hours, dom, months, dow) = f
        val days = when {
            dow.size == 7 -> ""
            dow == setOf(1, 2, 3, 4, 5) -> "every weekday"
            dow == setOf(0, 6) -> "every weekend"
            else -> list(dow.sortedBy { if (it == 0) 7 else it }.map { DAY_WORDS[it] + "s" })
        }
        val monthPart = if (months.size == 12) "" else " in " + list(months.sorted().map { MONTH_WORDS[it - 1] })
        val domPart = if (dom.size == 31) "" else "on the " + list(dom.sorted().map(::ordinal)) + (if (months.size == 12) " of every month" else "")
        val dayPart = listOf(domPart, if (days.isEmpty()) "" else (if (domPart.isEmpty()) days.replaceFirstChar { it.uppercase() } else "or $days")).filter { it.isNotEmpty() }.joinToString(" ")
        // An interval: every N minutes / every hour / every N hours.
        val minStep = stepOf(mins, 0..59); val hourStep = stepOf(hours, 0..23)
        val hourWindow = if (hours.size == 24) "" else if (hourStep == null && hours.sorted().zipWithNext().all { (a, b) -> b == a + 1 })
            " from ${hhmm(hours.min(), 0)} to ${hhmm(hours.max(), 59)}" else " at hours " + list(hours.sorted().map { hhmm(it, 0) })
        val tail = (if (dayPart.isEmpty()) "" else ", " + dayPart.replaceFirstChar { it.lowercase() }) + monthPart
        if (mins.size == 60) return "Every minute$hourWindow$tail"
        if (minStep != null) return "Every $minStep minutes$hourWindow$tail"
        if (mins.size == 1 && (hours.size == 24 || hourStep != null)) {
            val m = mins.first()
            val every = if (hourStep != null) "Every $hourStep hours" else "Every hour"
            return every + (if (m == 0) "" else " at :${m.toString().padStart(2, '0')}") + tail
        }
        // Set times.
        val times = hours.sorted().flatMap { h -> mins.sorted().map { m -> hhmm(h, m) } }
        if (times.size > 12) return "At ${times.size} times a day$tail"
        val lead = if (dayPart.isEmpty()) "Every day" else dayPart.replaceFirstChar { it.uppercase() }
        return "$lead at ${list(times)}$monthPart"
    }

    // ---- words → cron

    private val TIME = Regex("""\b(noon|midday|midnight|(\d{1,2})(?:[:.h](\d{2}))?\s*(a\.?m\.?|p\.?m\.?|in the morning|in the evening|at night|o'?clock)?)""", RegexOption.IGNORE_CASE)

    private fun times(s: String): List<Pair<Int, Int>> = TIME.findAll(s).mapNotNull { m ->
        val w = m.groupValues[1].lowercase()
        if (w == "noon" || w == "midday") return@mapNotNull 12 to 0
        if (w == "midnight") return@mapNotNull 0 to 0
        var h = m.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        val min = m.groupValues[3].toIntOrNull() ?: 0
        val suf = m.groupValues[4].lowercase()
        if (suf.isEmpty() && m.groupValues[3].isEmpty()) {
            // A bare number counts only after "at" ("at 8"), not "every 15 minutes" / "the 1st".
            val before = s.substring(0, m.range.first).trimEnd().lowercase()
            if (!before.endsWith("at") && !before.endsWith("and") && !before.endsWith(",")) return@mapNotNull null
        }
        if (suf.startsWith("p") || suf == "in the evening" || (suf == "at night" && h < 12)) { if (h < 12) h += 12 }
        if (suf.startsWith("a") && h == 12) h = 0
        if (h > 23 || min > 59) null else h to min
    }.toList()

    /** The owner's words as a cron expression ("every weekday at 8", "every 15 minutes", "daily at 7:30 pm", "off" = null).
     *  A cron expression itself passes through. Null when the words aren't understood. */
    fun fromWords(text: String): String? {
        val s = text.trim().lowercase().replace(Regex("""[!?]"""), "")
        if (s.isEmpty()) return null
        if (valid(s) && s.split(Regex("\\s+")).size == 5) return s
        // Days.
        val dayNums = DAY_WORDS.mapIndexedNotNull { i, d -> i.takeIf { Regex("""\b${d.lowercase()}s?\b|\b${d.lowercase().take(3)}\b""").containsMatchIn(s) } }
        val dow = when {
            Regex("""\b(weekdays?|work ?days?|monday to friday|mon-fri)\b""").containsMatchIn(s) -> "1-5"
            Regex("""\bweekends?\b""").containsMatchIn(s) -> "0,6"
            dayNums.isNotEmpty() -> dayNums.sorted().joinToString(",")
            else -> "*"
        }
        val dom = Regex("""\b(?:on )?the (\d{1,2})(?:st|nd|rd|th)?\b|\b(\d{1,2})(?:st|nd|rd|th) of (?:every|each|the) month\b""").find(s)
            ?.let { (it.groupValues[1].ifEmpty { it.groupValues[2] }).toIntOrNull()?.takeIf { d -> d in 1..31 }?.toString() }
            ?: if (Regex("""\b(monthly|every month)\b""").containsMatchIn(s)) "1" else "*"
        // A window: "between 9 and 5", "from 9 am to 5 pm".
        val window = Regex("""\b(?:between|from)\s+(.+?)\s+(?:and|to|until)\s+(.+?)(?=\s+(?:on|every|each)\b|$)""").find(s)?.let { m ->
            val a = times("at " + m.groupValues[1]).firstOrNull(); val b = times("at " + m.groupValues[2]).firstOrNull()
            if (a != null && b != null) { val end = if (b.second == 0 && b.first > a.first) b.first - 1 else b.first; "${a.first}-$end".takeIf { end >= a.first } } else null
        }
        val sansWindow = if (window != null) s.replace(Regex("""\b(?:between|from)\s+.+?\s+(?:and|to|until)\s+\S+(\s*(am|pm|a\.m\.|p\.m\.))?"""), " ") else s
        // Intervals.
        Regex("""\bevery\s+(\d+)\s*(minutes?|mins?|m)\b""").find(sansWindow)?.let { m ->
            val n = m.groupValues[1].toInt().coerceIn(1, 59)
            return "${if (n == 1) "*" else "*/$n"} ${window ?: "*"} $dom * $dow"
        }
        Regex("""\bevery\s+(\d+)\s*(hours?|hrs?|h)\b""").find(sansWindow)?.let { m ->
            val n = m.groupValues[1].toInt().coerceIn(1, 23)
            return "0 ${if (n == 1) (window ?: "*") else "*/$n"} $dom * $dow"
        }
        if (Regex("""\b(every|each)\s+minute\b""").containsMatchIn(sansWindow)) return "* ${window ?: "*"} $dom * $dow"
        if (Regex("""\b(every|each)\s+(half an hour|half hour|30 minutes)\b""").containsMatchIn(sansWindow)) return "*/30 ${window ?: "*"} $dom * $dow"
        if (Regex("""\b(every|each)\s+(quarter (of an )?hour)\b""").containsMatchIn(sansWindow)) return "*/15 ${window ?: "*"} $dom * $dow"
        if (Regex("""\b(hourly|every hour|each hour)\b""").containsMatchIn(sansWindow)) return "0 ${window ?: "*"} $dom * $dow"
        // Set times.
        var t = times(sansWindow)
        if (t.isEmpty() && Regex("""\bmorning\b""").containsMatchIn(s)) t = listOf(8 to 0)
        if (t.isEmpty() && Regex("""\bevening\b""").containsMatchIn(s)) t = listOf(19 to 0)
        if (t.isEmpty()) return null
        val mins = t.map { it.second }.toSet(); val hours = t.map { it.first }.toSet()
        // Different minutes for different hours can't share one expression: the first time's minute wins.
        val m = if (mins.size == 1) mins.first().toString() else t.first().second.toString()
        return "$m ${hours.sorted().joinToString(",")} $dom * $dow"
    }
}

/** The local time as cron's fields: minute, hour, day of month, month (1–12), day of week (0 = Sunday). */
internal expect fun cronFields(epochMs: Long): IntArray
