package jav.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Fast simple tasks (owner, 2026-12-27: "a dataset of case-insensitive questions in english … a switch for each category …
 * these work without a model loaded … template answers, maybe a few variations for each so answers are not stale. They can
 * also run actions and save the result of each action, then do something with that … super-fast question map").
 *
 * A request that is one of these phrasings (the whole request, after the name and "please": nothing else said) is answered
 * here: its actions run through the brain as usual (levels, Ask popups, jobs), the answer comes from a template filled with
 * their results. Anything else goes to the model. Off by default; on by default on phones and slow devices (the host decides).
 */
class FastTasks internal constructor(private val host: Host) {

    /** One switch in Settings. [examples] are what the owner may say (shown under the switch). */
    data class Category(val id: String, val title: String, val examples: List<String>)

    /** What the brain gives this: its devices and actions, without the model. */
    internal interface Host {
        val selfName: String
        fun clock(): Long
        /** The device to run [action] on: of [kind] ("phone" / "computer") when one was named, else the one talked on. Null = none has it. */
        fun deviceFor(action: String, kind: String?): String?
        suspend fun run(a: PlannedAction): ActionOutcome
        fun placesAsked(text: String): PlannedAction?
        suspend fun tellAsked(text: String): Decision?
    }

    /** The answer: what was said, and each action that ran with its result (the turn's steps). */
    class Answer(val category: String, val say: String, val steps: List<Step>)

    private class Match(val category: String, val go: suspend () -> Answer?)

    /** The category this request belongs to, if it's one of the phrasings (nothing runs). */
    fun category(text: String): String? = match(text, { true })?.category

    /** Answers [text] if it's one of the phrasings of an [enabled] category; null = not one (the model answers). */
    suspend fun answer(text: String, enabled: (String) -> Boolean): Answer? = match(text, enabled)?.go?.invoke()

    // ------------------------------------------------------------------ the phrasings

    private fun match(text0: String, enabled: (String) -> Boolean): Match? {
        single(text0, enabled)?.let { return it }
        // Said in several sentences (owner's log: "Your device, sleep. Your device, put computer to sleep. Your device."):
        // names and fillers dropped, the rest all asking for the same thing → the last of them.
        val parts = text0.split(Regex("""(?<=[.!?])\s+""")).map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size < 2) return null
        val found = mutableListOf<Match>()
        for (p in parts) {
            val c = clean(p, host.selfName).first.trim().trimEnd('.', '!', '?', ',')
            if (c.isBlank() || FILLER.matches(c)) continue
            found += single(p, enabled) ?: return null
        }
        return found.lastOrNull()?.takeIf { f -> found.all { it.category == f.category } }
    }

    private fun single(text0: String, enabled: (String) -> Boolean): Match? {
        val (text, kind) = clean(text0, host.selfName)
        if (text.isBlank()) return null
        // As said, then without symbols (owner: "remove symbols … so it has chances to match"); the first keeps what a
        // calculation, a link or a message's text needs.
        for (t in addressed(text).flatMap { listOf(it, plain(it)) }.distinct()) {
            if (t.isBlank()) continue
            for (r in rules) {
                if (!enabled(r.category)) continue
                val m = r.re.matchEntire(t) ?: continue
                val go = r.make(m, t, kind) ?: continue
                return Match(r.category, go)
            }
        }
        return null
    }

    private class Rule(val category: String, val re: Regex, val make: (MatchResult, String, String?) -> (suspend () -> Answer?)?)
    private fun rule(category: String, pattern: String, make: (MatchResult, String, String?) -> (suspend () -> Answer?)?) =
        Rule(category, Regex(pattern, setOf(RegexOption.IGNORE_CASE)), make)

    private val rules: List<Rule> = listOf(
        // Time and date: no action.
        rule("time", """(?:what(?:'s| is) the (?:time|current time)(?: now| right now)?|what time is it(?: now| right now)?|what time it is|tell me the time|(?:the |current )?time(?: now)?|do you know (?:what time it is|the time))""") { _, _, _ ->
            { val (h, mi) = hm(); val t = "$h:$mi"
              Answer("time", pick("It's $t.", "The time is $t.", "$t right now.", "It's $t now."), emptyList()) } },
        rule("time", """(?:what(?:'s| is) (?:the date|today'?s date|the day)(?: today)?|what day is (?:it|today)(?: today)?|what date is it(?: today)?|today'?s date|(?:the )?date(?: today)?)""") { _, _, _ ->
            { val f = cronFields(host.clock()); val d = "${DAYS[f[4]]}, ${f[2]} ${MONTHS[f[3] - 1]}"
              Answer("time", pick("Today is $d.", "It's $d.", "$d."), emptyList()) } },

        // The time elsewhere (owner: "a timezone feature … what time it is in other places"): this Jav's time.in, offline.
        rule("timezone", """(?:what(?:'s| is) the (?:current |local )?time|what time is it|what time it is|(?:the |current |local )?time|tell me the time)(?: right now| now)? in (.+)|what(?:'s| is) the time difference (?:between (?:here|me|us|my time) and|with|to) (.+)|(?:how (?:many hours|far|much)) (?:ahead|behind|ahead or behind) (?:is|are) (.+)|time difference (?:with|to) (.+)""") { m, _, _ ->
            val place = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() }?.trim()?.removeSuffix(" right now")?.removeSuffix(" now") ?: return@rule null
            if (placeTime(place, host.clock()) == null) return@rule null   // unknown place: the model may know better
            val diffAsked = !Regex("(?i)^(?:what|the|current|local|tell)").containsMatchIn(m.value) || "difference" in m.value
            val dev = host.deviceFor("time.in", null) ?: return@rule null
            ({
                val (o, st) = one("timezone", PlannedAction(dev, "time.in", obj("place" to place)))
                if (!o.ok) failed("timezone", o, st) else {
                    val p = o.str("place"); val t = o.str("time"); val d = o.str("difference").orEmpty(); val day = o.str("day").orEmpty()
                    val shift = when { "(tomorrow there)" in day -> ", already tomorrow there"; "(yesterday there)" in day -> ", still yesterday there"; else -> "" }
                    Answer("timezone", if (diffAsked) "$p is $d (it's $t there$shift)."
                        else pick("It's $t in $p$shift, $d.", "In $p it's $t$shift: $d.", "$t in $p$shift ($d)."), st)
                }
            })
        },

        // Timers and the stopwatch (owner: "start timer/stopwatch too"): the device talked on (the phone's clock app; the PC's own).
        rule("timerset", """(?:set|start|create|make|put on|begin)(?: me| up)? (?:an? |the |my )?(?:new )?(?:timer|countdown)(?: for| of)? ($LEN)(?: (?:called|named|labell?ed|for) (.+))?|(?:set|start|create|make|put on|begin)(?: me)? (?:an? )?($LEN)(?:-|\s)?(?:long )?(?:timer|countdown)(?: (?:called|named|labell?ed|for) (.+))?|(?:an? )?($LEN)(?:-|\s)timer(?: (?:called|named|for) (.+))?|timer (?:for|of) ($LEN)(?: (?:called|named|for) (.+))?""") { m, _, kind ->
            val g = m.groupValues.drop(1).chunked(2).firstOrNull { it[0].isNotEmpty() } ?: return@rule null
            val dev = host.deviceFor("timer.settimer", kind) ?: return@rule null
            ({
                val label = g[1].trim().removePrefix("the ").trim()
                val (o, st) = one("timerset", PlannedAction(dev, "timer.settimer", obj("length" to g[0].trim(), "label" to label)))
                if (!o.ok) failed("timerset", o, st)
                else Answer("timerset", (if (label.isNotEmpty()) pick("A ${o.str("length")} timer for $label, started.", "Timer for $label: ${o.str("length")}.")
                    else pick("Timer set for ${o.str("length")}.", "${o.str("length")} timer started.", "Done, ${o.str("length")} from now.")), st)
            })
        },
        rule("timerview", """how (?:much time|long) is (?:left|remaining)(?: on (?:my |the )?(?:.+ )?timers?)?|(?:check|show|list)(?: me)?(?: my| the| all(?: my)?)? timers?|(?:what|which) timers? (?:do i have|have i got|are (?:running|on|set|there))|(?:what|how)(?:'s| is| are) (?:my |the )?timers?(?: doing| at)?|(?:my |the )?timers?(?: status)?|time left(?: on (?:my |the )?timers?)?""") { _, _, kind ->
            val dev = host.deviceFor("timer.viewtimers", kind) ?: return@rule null
            ({
                val (o, st) = one("timerview", PlannedAction(dev, "timer.viewtimers", JsonObject(emptyMap())))
                val list = o.list("timers").filter { it.str("left") != "done" }
                when {
                    !o.ok -> failed("timerview", o, st)
                    list.isEmpty() -> Answer("timerview", pick("No timers running.", "There's no timer running."), st)
                    list.size == 1 -> list[0].let { t -> Answer("timerview", (t.str("label")?.let { "$it: " } ?: "") + "${t.str("left")} left (it ends at ${t.str("endsAt")}).", st) }
                    else -> Answer("timerview", "Your timers:\n" + list.joinToString("\n") { t -> "• " + (t.str("label")?.let { "$it: " } ?: "") + "${t.str("left")} left (ends ${t.str("endsAt")})" }, st)
                }
            })
        },
        rule("timerstop", """(?:stop|cancel|end|turn off|switch off|dismiss|silence|delete|remove|kill)(?: (all))?(?: of)?(?: my| the| that| this)?(?: (.+?))? (?:timers?|countdowns?)|(?:stop|cancel|end|dismiss) (?:the |my )?(?:timer|countdown) (?:called|named|for) (.+)""") { m, _, kind ->
            val v = m.groupValues
            val label = (v[2].ifEmpty { v[3] }).trim().takeUnless { Regex("(?i)^(?:running|ringing|current|last|next|active)$").matches(it) }.orEmpty()
            if (label.split(' ').size > 3) return@rule null
            val dev = host.deviceFor("timer.stoptimer", kind) ?: return@rule null
            ({
                val (o, st) = one("timerstop", PlannedAction(dev, "timer.stoptimer", obj("label" to label, "all" to if (v[1].isNotEmpty()) "true" else "")))
                when {
                    !o.ok -> failed("timerstop", o, st)
                    o.list("stillRunning").isNotEmpty() -> Answer("timerstop", "Android doesn't let me cancel a running timer, so the clock app's timers are open on your phone: cancel it there.", st)
                    else -> Answer("timerstop", pick("Timer stopped.", "Stopped.", "Done, the timer's off."), st)
                }
            })
        },
        rule("stopwatch", """(?:start|begin|run|start up)(?: a| the| my)?(?: new)? stopwatch|start timing(?: me| this)?|time (?:me|this)(?: now)?""") { _, _, kind ->
            stopwatch("stopwatch.start", kind) { o -> pick("Stopwatch started.", "Started.", "Timing now.") } },
        rule("stopwatch", """(?:stop|pause|end|halt|freeze)(?: the| my)? stopwatch|stop timing""") { _, _, kind ->
            stopwatch("stopwatch.stop", kind) { o -> pick("Stopped at ${o.str("time")}.", "${o.str("time")}.", "The stopwatch says ${o.str("time")}.") } },
        rule("stopwatch", """(?:resume|continue|unpause)(?: the| my)? stopwatch""") { _, _, kind ->
            stopwatch("stopwatch.resume", kind) { o -> "Going on from ${o.str("time")}." } },
        rule("stopwatch", """(?:reset|clear|zero)(?: the| my)? stopwatch""") { _, _, kind ->
            stopwatch("stopwatch.reset", kind) { _ -> pick("Stopwatch reset.", "Back to zero.") } },
        rule("stopwatch", """(?:take|record|mark|add)(?: a)? lap|lap(?: time)?""") { _, _, kind ->
            stopwatch("stopwatch.lap", kind) { o -> "Lap ${o.count("laps")}: ${o.str("lap")}." } },
        rule("stopwatch", """how long (?:has|is) (?:the |my )?stopwatch(?: been)?(?: running| going| on)?(?: for)?|(?:check|read)(?: me)?(?: the| my)? stopwatch|what(?:'s| is| does)(?: the| my)? stopwatch(?: at| say| show)?|(?:the |my )?stopwatch(?: time| status)?|how long has it been(?: running)?""") { _, _, kind ->
            stopwatch("stopwatch.status", kind) { o ->
                val laps = o.count("laps").takeIf { it > 0 }?.let { ", $it lap" + if (it == 1) "" else "s" }.orEmpty()
                if (o.str("running") == "true") pick("${o.str("time")} so far$laps.", "It's at ${o.str("time")}$laps.") else "The stopwatch is stopped at ${o.str("time")}$laps."
            } },

        // Alarms on the phone (owner: fast tasks for alarms; "tell me in how many hours it will ring"): Jav-DCM's alarm.*.
        rule("alarmview", """(?:what|which)(?: are)?(?: my)?(?: upcoming| next| current)? alarms?(?: (?:do i have|have i got|are (?:set|on|there)|is set|i have|i've got))?(?: set)?(?: for (?:tomorrow|today|tonight|the morning))?|(?:show|list|check|tell me|read)(?: me)?(?: my| the| all(?: my)?)?(?: upcoming| next| current)? alarms?|when(?:'s| is| does| will)? (?:my |the )?(?:next )?alarm(?: (?:ring|go off|set for|for))?|what time(?: is| does) my (?:next )?alarm(?: set for| ring| go off)?|(?:do i have|have i got|is there|are there) (?:an? |any )?(?:upcoming )?alarms?(?: set)?(?: for (?:tomorrow|today|tonight|the morning))?|(?:my )?(?:upcoming |next )alarms?|my alarms|is my alarm (?:set|on)""") { _, _, kind ->
            val dev = host.deviceFor("alarm.viewalarms", kind ?: "phone") ?: return@rule null
            ({ viewAlarms(dev) })
        },
        rule("alarmset", """(?:set|create|make|add|put|schedule)(?: me| up)? (?:an? |my |the )?(?:new )?alarm(?: clock)? (?:for |at |to |on )?(.+)|(?:wake me(?: up)?|get me up) (?:at |by |around |on |for )?(.+)|(?:an? )?alarm (?:for|at|on) (.+)""") { m, _, kind ->
            val tail = m.groupValues.drop(1).firstOrNull { it.isNotEmpty() } ?: return@rule null
            val sp = alarmSpec(tail) ?: return@rule null
            val dev = host.deviceFor("alarm.createalarm", kind ?: "phone") ?: return@rule null
            val t = alarmTime(sp.time, sp.period, dated = sp.date.isNotEmpty() && sp.date != "today") ?: return@rule null
            ({ setAlarm(dev, t, sp.date, sp.repeat, sp.label) })
        },
        rule("alarmset", """(?:set (?:an? |my )?alarm|wake me(?: up)?|alarm) (?:in|for) (\d{1,3}) (minutes?|mins?|hours?|hrs?)(?: from now)?(?:\s+(?:called|named|labell?ed)\s+(.+))?""") { m, _, kind ->
            val dev = host.deviceFor("alarm.createalarm", kind ?: "phone") ?: return@rule null
            val n = m.groupValues[1].toInt() * (if (m.groupValues[2].startsWith("h")) 60 else 1)
            if (n <= 0 || n > 24 * 60) return@rule null
            val (h, mi) = hm().let { (h0, m0) -> val t = (h0 * 60 + m0.toInt() + n) % 1440; t / 60 to t % 60 }
            ({ setAlarm(dev, h to mi, "", "", m.groupValues[3]) })
        },
        rule("alarmdelete", """(?:delete|remove|cancel|turn off|switch off|disable|clear|get rid of) (?:all|every)(?: of)?(?: my| the)? alarms?""") { _, _, kind ->
            val dev = host.deviceFor("alarm.deletealarm", kind ?: "phone") ?: return@rule null
            ({ deleteAlarm(dev, null, "", all = true) })
        },
        rule("alarmdelete", """(?:delete|remove|cancel|turn off|switch off|disable|get rid of) (?:the |my )?(?:next )?(?:$A_TIME )?alarm(?: clock)?(?: (?:at|for) $A_TIME((?: o'?clock)?(?: in the (?:morning|evening|afternoon)| tonight| at night)?))?(?: (?:called|named|labell?ed) (.+))?""") { m, _, kind ->
            val dev = host.deviceFor("alarm.deletealarm", kind ?: "phone") ?: return@rule null
            val v = m.groupValues
            val t = (v[1].ifEmpty { v[2] }).takeIf { it.isNotEmpty() }?.let { alarmTime(it, v[3]) ?: return@rule null }
            ({ deleteAlarm(dev, t, v[4].trim(), all = false) })
        },
        rule("alarmedit", """(?:change|move|push|reschedule|update|shift|switch) (?:my |the )?(?:next )?(?:$A_TIME )?alarm(?: (?:at|for|from) $A_TIME)?(?: (?:called|named) (.+?))? (?:to|until|till|for) (.+)""") { m, _, kind ->
            val v = m.groupValues
            val sp = alarmSpec(v[4]) ?: return@rule null
            if (sp.label.isNotEmpty()) return@rule null
            val dev = host.deviceFor("alarm.editalarm", kind ?: "phone") ?: return@rule null
            val old = (v[1].ifEmpty { v[2] }).takeIf { it.isNotEmpty() }?.let { alarmTime(it, "") ?: return@rule null }
            val new = alarmTime(sp.time, sp.period, like = old, dated = sp.date.isNotEmpty() && sp.date != "today") ?: return@rule null
            ({ editAlarm(dev, old, v[3].trim(), new, sp.date, sp.repeat) })
        },

        // Calculations: only when the calculator reads it ("what is the capital of France" isn't one).
        // Just the expression (owner: "it should process stuff like 9+10/2"): digits, operators and math words only.
        rule("calc", """([-+(.\d][\d\s.,+\-*/x×÷^%()=]*[\d)%])\s*=?""") { m, _, _ ->
            val expr = m.groupValues[1].trim()
            // Not a phone number (0722-123-456) or a date (27/12/2026).
            val ok = expr.any { c -> c in "+-*/x×÷^%" } && !Regex("""\+?\d[\d\s-]{7,}""").matches(expr) &&
                !Regex("""\d{1,2}[/.-]\d{1,2}[/.-]\d{2,4}""").matches(expr) && runCatching { MathEval.calc(expr) }.isSuccess
            if (!ok) null else ({
                val (o, s) = one("calc", PlannedAction(host.selfName, "math.calc", obj("expression" to expr)))
                val r = o.str("result")
                if (!o.ok || r == null) failed("calc", o, s) else Answer("calc", pick("That's $r.", "It's $r.", "$expr = $r.", "$r."), s)
            })
        },
        rule("calc", """(?:what(?:'s| is)|calculate|compute|how much is|solve|work out|calc)\s+(.+)""") { m, _, _ ->
            val expr = m.groupValues[1].trim().trimEnd('?', '=')
            val ok = runCatching { MathEval.calc(expr) }.isSuccess && expr.any { it.isDigit() }
            if (!ok) null else ({
                val (o, s) = one("calc", PlannedAction(host.selfName, "math.calc", obj("expression" to expr)))
                val r = o.str("result")
                if (!o.ok || r == null) failed("calc", o, s) else Answer("calc", pick("That's $r.", "It's $r.", "$expr is $r.", "$r."), s)
            })
        },

        // Places on the map (the brain's own search, as for the model).
        rule("places", """.*\b(?:near|nearby|nearest|closest|around (?:me|here)|address of|directions to|open now|is .+ open)\b.*|.*\b(?:places?|restaurants?|caf(?:e|é)s?|pharmac(?:y|ies)|supermarkets?|pizzerias?|hotels?|bars?|atms?|gas stations?)\b.*""") { _, text, _ ->
            val a = host.placesAsked(text) ?: return@rule null
            ({ places(a) })
        },

        // Weather (a few words only: "what's the weather like?", "how's the weather today?").
        rule("weather", """(?:what(?:'s| is) the weather(?: like)?|how(?:'s| is) the weather|weather|the weather)(?: (?:today|now|right now|outside|like))?(?: (?:in|for) (.+))?""") { m, _, _ ->
            val place = m.groupValues[1].trim()
            ({
                val (o, s) = one("weather", PlannedAction(host.selfName, "weather.get", obj("place" to place)))
                val w = (o.data?.get("weather") as? JsonObject)
                if (!o.ok || w == null) failed("weather", o, s) else {
                    val t = w.str("temp"); val sky = w.str("sky").orEmpty().lowercase(); val where = w.str("place").orEmpty()
                    val at = if (where.isNotBlank()) " in $where" else ""
                    Answer("weather", pick("It's $t °C and $sky$at.", "$t °C$at, $sky.", "Right now$at: $sky, $t °C."), s)
                }
            })
        },

        // Files: find, open.
        rule("fileopen", """open (?:the |my |that )?(?:file|document|pdf|picture|photo|image|video|spreadsheet)\s+(?:called |named )?(.+)|open (?:the |my )?([^/\s][^/]*\.(?:pdf|docx?|odt|xlsx?|ods|pptx?|txt|md|png|jpe?g|webp|gif|mp4|mkv|mov|mp3|m4a|wav|zip|csv|json))""") { m, _, kind ->
            val q = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            val dev = host.deviceFor("filesystem.search", kind) ?: return@rule null
            ({
                val (o, s) = one("fileopen", PlannedAction(dev, "filesystem.search", obj("query" to q, "limit" to "5")))
                val f = o.list("files").firstOrNull { it.str("dir") != "true" } ?: o.list("files").firstOrNull()
                val path = f?.str("path")
                when {
                    !o.ok -> failed("fileopen", o, s)
                    path == null -> Answer("fileopen", pick("I couldn't find a file called $q.", "No file called $q here."), s)
                    host.deviceFor("launch.open", kind) == null -> Answer("fileopen", "Found it: ${path.substringAfterLast('/')}, but I can't open files there.", s)
                    else -> {
                        val (o2, s2) = one("fileopen", PlannedAction(dev, "launch.open", obj("path" to path)), s.size)
                        if (!o2.ok) failed("fileopen", o2, s + s2) else Answer("fileopen", pick("Opening ${path.substringAfterLast('/')}.", "Here's ${path.substringAfterLast('/')}."), s + s2)
                    }
                }
            })
        },
        rule("filesearch", """(?:find|search for|look for|locate|where(?:'s| is| are))\s+(?:the |my |a |all )?(?:files?|documents?|pdfs?|folders?)\s+(?:called |named |with |about |for )?(.+)|(?:find|search for|look for|locate)\s+(?:the |my |a |all )?(.+?)\s+(?:files?|documents?|pdfs?|folders?)""") { m, _, kind ->
            val q = (m.groupValues[1].ifBlank { m.groupValues[2] }).trim()
            val dev = host.deviceFor("filesystem.search", kind) ?: return@rule null
            ({
                val (o, s) = one("filesearch", PlannedAction(dev, "filesystem.search", obj("query" to q, "limit" to "10")))
                val files = o.list("files").mapNotNull { it.str("path")?.substringAfterLast('/') }
                when {
                    !o.ok -> failed("filesearch", o, s)
                    files.isEmpty() -> Answer("filesearch", pick("I couldn't find anything called $q.", "Nothing called $q here."), s)
                    files.size == 1 -> Answer("filesearch", pick("Found one: ${files[0]}.", "There's ${files[0]}."), s)
                    else -> Answer("filesearch", pick("I found ${files.size}:", "Found ${files.size}:", "Here are ${files.size}:") +
                        "\n" + files.take(8).joinToString("\n") { "• $it" }, s)
                }
            })
        },

        // Email: check (each unread one read: title and text shown), send.
        rule("checkemail", """(?:check|read|show|get|open)(?: me)?(?: my| the)?(?: new| unread| latest| recent)? (?:e-?mails?|mails?|inbox)|(?:do i have|are there|is there|any|got any)(?: any)?(?: new| unread)? (?:e-?mails?|mails?)|what(?:'s| is) (?:new )?in my inbox|(?:new|unread) (?:e-?mails?|mails?)""") { _, text, _ ->
            val dev = host.deviceFor("email.viewemails", null) ?: return@rule null
            val latest = Regex("(?i)\\b(latest|recent|last)\\b").containsMatchIn(text)
            ({ checkEmail(dev, latest) })
        },
        rule("sendemail", """(?:send (?:an? )?e-?mail to|e-?mail|write (?:an? )?e-?mail to)\s+(.+?)\s+(?:saying|that says|that|about|with|telling (?:him|her|them)|:)\s+(.+)""") { m, _, _ ->
            val dev = host.deviceFor("email.send", null) ?: return@rule null
            val to = m.groupValues[1].trim(); val body = m.groupValues[2].trim()
            ({
                val subject = body.split(Regex("\\s+")).take(6).joinToString(" ").trimEnd('.', ',').replaceFirstChar { it.uppercase() }
                val (o, s) = one("sendemail", PlannedAction(dev, "email.send", obj("to" to to, "subject" to subject, "text" to sentence(body))))
                if (!o.ok) failed("sendemail", o, s) else Answer("sendemail", pick("Sent your email to $to.", "Email sent to $to.", "Done, $to has it."), s)
            })
        },

        // Chats (Matrix) and texts: send, check.
        rule("sendmessage", """(?:send (?:a )?(?:matrix |chat )?message to|message)\s+(.+?)\s+(?:on matrix\s+)?(?:saying|that says|that|telling (?:him|her|them)|:)\s+(.+)""") { m, _, kind ->
            val to = m.groupValues[1].trim(); val body = m.groupValues[2].trim()
            val chat = host.deviceFor("message.send", null)
            val sms = host.deviceFor("android-message.send", kind)
            when {
                chat != null -> ({
                    val (o, s) = one("sendmessage", PlannedAction(chat, "message.send", obj("chat" to to, "text" to sentence(body))))
                    if (!o.ok) failed("sendmessage", o, s) else Answer("sendmessage", pick("Sent to $to.", "Message sent to $to.", "Done, $to has it."), s)
                })
                sms != null -> ({ sendSms(sms, to, body) })
                else -> null
            }
        },
        rule("sendsms", """(?:send (?:an? )?(?:text|sms|text message) to|text|sms)\s+(.+?)\s+(?:saying|that says|that|telling (?:him|her|them)|:)\s+(.+)""") { m, _, kind ->
            val dev = host.deviceFor("android-message.send", kind ?: "phone") ?: return@rule null
            val to = m.groupValues[1].trim(); val body = m.groupValues[2].trim()
            ({ sendSms(dev, to, body) })
        },
        rule("checksms", """(?:check|read|show|get)(?: me)?(?: my| the)?(?: new| unread| latest| recent| last)? (?:texts|text messages|sms(?:es)?|messages)|(?:do i have|are there|any|got any)(?: any)?(?: new| unread)? (?:texts|text messages|sms(?:es)?|messages)|(?:new|unread) (?:texts|text messages|sms)""") { _, _, kind ->
            val dev = host.deviceFor("android-message.list", kind ?: "phone") ?: return@rule null
            ({
                val (o, s) = one("checksms", PlannedAction(dev, "android-message.list", obj("limit" to "5")))
                val msgs = o.list("messages")
                when {
                    !o.ok -> failed("checksms", o, s)
                    msgs.isEmpty() -> Answer("checksms", pick("No texts lately.", "Nothing new in your texts."), s)
                    else -> {
                        val lines = msgs.take(5).map { mm -> "• ${who(mm.str("from"))}, ${mm.str("ago").orEmpty()}: ${mm.str("text").orEmpty().take(160)}" }
                        Answer("checksms", pick("Your latest texts:", "Here are your latest texts:", "Latest texts:") + "\n" + lines.joinToString("\n"), s)
                    }
                }
            })
        },

        // Calls.
        rule("call", CALL.pattern) { m, _, kind ->
            val dev = host.deviceFor("android-call.dial", kind ?: "phone") ?: return@rule null
            val to = (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim()
            ({
                val (o, s) = one("call", PlannedAction(dev, "android-call.dial", obj("to" to to)))
                if (!o.ok) failed("call", o, s) else Answer("call", pick("Calling $to.", "Calling $to now.", "Dialing $to."), s)
            })
        },

        // Voice notes.
        rule("recordstart", """(?:start|begin) (?:a |the )?(?:recording|voice note|voice memo|audio note)(?: now)?|start recording(?: a voice note)?|record (?:a )?(?:voice note|voice memo|note|this)|take (?:a )?voice (?:note|memo)""") { _, _, kind ->
            val dev = host.deviceFor("voice.record", kind) ?: return@rule null
            ({
                val (o, s) = one("recordstart", PlannedAction(dev, "voice.record", JsonObject(emptyMap())))
                if (!o.ok) failed("recordstart", o, s) else Answer("recordstart", pick("Recording.", "Recording started.", "I'm recording."), s)
            })
        },
        rule("recordstatus", """(?:is it|are you|am i) (?:still )?recording|recording status|status of the recording|how long (?:have i been|has it been|is the recording|have you been) recording|how long is the recording(?: so far)?""") { _, _, kind ->
            val dev = host.deviceFor("voice.status", kind) ?: return@rule null
            ({
                val (o, s) = one("recordstatus", PlannedAction(dev, "voice.status", JsonObject(emptyMap())))
                when {
                    !o.ok -> failed("recordstatus", o, s)
                    o.str("recording") == "true" -> Answer("recordstatus", pick("Recording for ${o.str("for")}.", "Still recording: ${o.str("for")} so far."), s)
                    else -> Answer("recordstatus", pick("Not recording right now.", "Nothing's being recorded."), s)
                }
            })
        },
        rule("recordstop", """(?:stop|end|finish|save) (?:the |my |this )?(?:recording|voice note|voice memo)|stop recording""") { _, _, kind ->
            val dev = host.deviceFor("voice.stop", kind) ?: return@rule null
            ({
                val (o, s) = one("recordstop", PlannedAction(dev, "voice.stop", JsonObject(emptyMap())))
                if (!o.ok) failed("recordstop", o, s)
                else Answer("recordstop", o.str("length")?.let { pick("Saved, $it.", "Stopped and saved: $it.", "Done, $it saved.") } ?: "Saved.", s)
            })
        },
        rule("transcribe", """transcribe (?:my |the |that )?(?:latest |last |newest )?(?:voice note|recording|voice memo|note)""") { _, _, kind ->
            val dev = host.deviceFor("voice.transcribe", kind) ?: return@rule null
            ({
                val (o, s) = one("transcribe", PlannedAction(dev, "voice.transcribe", JsonObject(emptyMap())))
                when {
                    !o.ok -> failed("transcribe", o, s)
                    o.str("state") == "done" -> Answer("transcribe", pick("Done: the text is next to the recording.", "Transcribed, it's saved next to the recording."), s)
                    else -> Answer("transcribe", pick("Transcribing it now.", "On it: I'll tell you when the text is ready."), s)
                }
            })
        },

        // Another Jav ("tell the phone to …"): the brain's own direct path.
        rule("tell", """(?:tell|ask|send a message to) (?:jav|javy) on .+|(?:tell|ask) (?:my |the )?(?:computer|pc|desktop|laptop|phone|mobile|tablet) (?:to|that) .+""") { _, text, _ ->
            ({ tell(text) })
        },

        // The device itself.
        rule("lock", """lock (?:the |my |this )?(?:screen|computer|pc|laptop|phone|device)|lock it""") { _, _, kind ->
            simple("lock", "lock.screen", kind, listOf("Locked.", "Screen locked.", "Done, it's locked."))
        },
        rule("sleep", """(?:put|send) (?:the |my |this )?(?:computer|pc|laptop|desktop) to sleep|suspend (?:the |my |this )?(?:computer|pc|laptop|desktop)|(?:the |my )?(?:computer|pc|laptop) to sleep|sleep (?:the |my )?(?:computer|pc|laptop)|sleep(?: now)?""") { _, _, kind ->
            simple("sleep", "sleep.now", kind ?: "computer", listOf("Going to sleep.", "Putting it to sleep.", "Good night."))
        },
        rule("poweroff", """(?:shut down|shutdown|power off|turn off|switch off)\s+(?:the |my |this )?(?:computer|pc|laptop|desktop|phone)|shut (?:the |my )?(?:computer|pc|laptop|desktop) (?:down|off)""") { _, text, kind ->
            val k = kind ?: if (Regex("(?i)phone").containsMatchIn(text)) "phone" else "computer"
            simple("poweroff", "poweroff.now", k, listOf("Shutting down.", "Powering off.", "Turning it off."))
        },
        rule("usage", """(?:what(?:'s| is) (?:using|eating|hogging) (?:my |the )?(?:cpu|memory|ram|processor)|how (?:busy|loaded) is (?:my |the |this )?(?:computer|pc|laptop|phone|device|cpu)|(?:cpu|memory|ram|system|device|resource|gpu) (?:usage|load)|how much (?:cpu|memory|ram)(?: is| am i| are)?(?: being)? (?:used|using|free|left|in use)|check (?:my |the )?(?:cpu|memory|ram|system|device)(?: usage)?)""") { _, _, kind ->
            val dev = host.deviceFor("usage.get", kind) ?: return@rule null
            ({
                val (o, s) = one("usage", PlannedAction(dev, "usage.get", JsonObject(emptyMap())))
                if (!o.ok) failed("usage", o, s) else {
                    val parts = listOfNotNull(o.str("cpuPercent")?.let { "CPU $it %" }, o.str("memoryPercent")?.let { "memory $it % used" },
                        o.str("gpuPercent")?.let { "GPU $it %" }).joinToString(", ")
                    val busy = o.str("busiest")?.takeIf { it.isNotBlank() && it != "nothing busy" }
                    Answer("usage", (parts.ifBlank { "No numbers from it." }).replaceFirstChar { it.uppercase() } + "." + (busy?.let { " Busiest: $it." } ?: ""), s)
                }
            })
        },

        // The browser, the clipboard, music, apps, screenshots.
        rule("url", """(?:open|go to|visit|browse to|show me)\s+(?:the )?(?:website |site |page |url )?((?:https?://)?[\w-]+(?:\.[\w-]+)*\.(?:com|org|net|io|dev|ro|de|uk|eu|app|xyz|info|co|me|tv|gov|edu|fr|it|es|nl|ai|gg)(?:/\S*)?)""") { m, _, kind ->
            val dev = host.deviceFor("browser.open", kind) ?: return@rule null
            val url = m.groupValues[1].let { if (it.startsWith("http")) it else "https://$it" }
            ({
                val (o, s) = one("url", PlannedAction(dev, "browser.open", obj("url" to url)))
                val host = url.substringAfter("://").substringBefore('/')
                if (!o.ok) failed("url", o, s) else Answer("url", pick("Opening $host.", "Here's $host.", "$host is open."), s)
            })
        },
        rule("clipboard", """(?:share|send|copy|sync|move)\s+(?:my |the |this )?clipboard(?: (?:to|with) .+)?|(?:send|copy|share) what i (?:just )?copied(?: (?:to|with) .+)?""") { _, _, _ ->
            ({
                val (o, s) = one("clipboard", PlannedAction(host.selfName, "clipboard.share", obj("from" to "")))
                if (!o.ok) failed("clipboard", o, s) else Answer("clipboard", pick("Shared your clipboard.", "Your clipboard is on the other devices now.", "Done, it's copied over."), s)
            })
        },
        // Volume and what's playing (owner: "make them more easy to trigger, a lot of scenarios still go through the ai engine").
        rule("volume", """(?:turn |crank |bring |pump )?(?:the )?(?:volume|sound|music|audio|it)\s+(up|down)(?: (?:a bit|a little|a lot|some|more))?|(?:turn|crank|bring) (up|down) (?:the )?(?:volume|sound|music|audio)(?: (?:a bit|a little|a lot|more))?|(louder|quieter|softer)(?: please)?|(?:make it|a bit|a little) (louder|quieter|softer)|(increase|raise|lower|decrease|reduce) (?:the )?(?:volume|sound)(?: (?:a bit|a little|a lot))?|(?:set |put |change |turn )?(?:the )?(?:volume|sound) (?:to |at )?(\d{1,3}|max|maximum|full|half|zero)(?: ?%| percent)?|(un)?mute (?:the )?(?:sound|audio|volume|music|media|speakers?)""") { m, _, kind ->
            val w = m.value.lowercase()
            val dir = m.groupValues.drop(1).take(5).firstOrNull { it.isNotBlank() }.orEmpty()
            val set = m.groupValues[6]
            val big = Regex("a lot|crank|pump").containsMatchIn(w)
            val args = when {
                w.contains("mute") -> obj("mute" to (m.groupValues[7].isBlank()).toString())
                set.isNotBlank() -> obj("level" to when (set) { "max", "maximum", "full" -> "100"; "half" -> "50"; "zero" -> "0"; else -> set.toInt().coerceIn(0, 100).toString() })
                dir in listOf("up", "louder", "increase", "raise") -> obj("change" to if (big) "25" else "10")
                else -> obj("change" to if (big) "-25" else "-10")
            }
            val dev = host.deviceFor("media.volume", kind) ?: return@rule null
            ({
                val (o, s) = one("volume", PlannedAction(dev, "media.volume", args))
                val level = o.str("level")?.toIntOrNull()
                if (!o.ok) failed("volume", o, s) else Answer("volume", when {
                    o.str("muted") == "true" -> pick("Muted.", "Sound off.")
                    args.containsKey("mute") -> pick("Unmuted.", "Sound's back.")
                    level != null -> pick("Volume at $level %.", "Now at $level %.")
                    else -> pick("Done.", "Okay.")
                }, s)
            })
        },
        rule("nowplaying", """what(?:'s| is| song is) (?:this|that|playing|on)(?: (?:song|track|music|tune))?(?: (?:right )?now)?|what(?:'s| is) (?:this|that|the) (?:song|track|tune)(?: called)?|what am i (?:listening to|hearing)|what song (?:is )?(?:this|that|playing)|(?:which|what) song(?: is)? playing|who(?:'s| is) (?:this|singing|the artist)(?: song)?|name (?:of )?(?:this|that) song""") { _, _, kind ->
            val dev = host.deviceFor("media.info", kind) ?: return@rule null
            ({
                val (o, s) = one("nowplaying", PlannedAction(dev, "media.info", JsonObject(emptyMap())))
                val p = (o.data?.get("playing") as? JsonObject) ?: o.list("players").firstOrNull()
                val title = p?.str("title")?.takeIf { it.isNotBlank() }
                if (!o.ok) failed("nowplaying", o, s)
                else if (title == null) Answer("nowplaying", pick("Nothing's playing.", "Nothing is playing right now."), s)
                else {
                    val by = p.str("artist")?.takeIf { it.isNotBlank() }?.let { " by $it" }.orEmpty()
                    val app = p.str("app")?.takeIf { it.isNotBlank() }?.let { " on $it" }.orEmpty()
                    val paused = if (p.str("state") == "paused") " (paused)" else ""
                    Answer("nowplaying", "\"$title\"$by$app$paused.", s)
                }
            })
        },
        // Like / shuffle / repeat (owner: "like, repeat and shuffle for media playback, if available").
        rule("music", """(?:like|love|heart|thumbs? up|favou?rite)(?: (?:this|the|that|current))? (?:song|track|video|tune)|(?:like|heart|thumbs? up) (?:it|this|this one)|thumbs? up|add (?:this|the|it|that)(?: song| track)? to (?:my )?(?:liked songs|likes|library|favou?rites)|(?:save|like) (?:this|it)(?: song| track)? (?:to|in) (?:my )?(?:liked songs|likes|library|favou?rites)|i (?:really )?(?:like|love) (?:this|that) (?:song|track)""") { _, _, kind ->
            val dev = host.deviceFor("media.like", kind) ?: return@rule null
            ({
                val (o, s) = one("music", PlannedAction(dev, "media.like", JsonObject(emptyMap())))
                if (!o.ok) failed("music", o, s) else Answer("music", o.str("note") ?: pick("Liked.", "Added to your likes.", "Liked it."), s)
            })
        },
        rule("music", """(?:turn |switch |put )?(?:on|off)? ?shuffle(?: (?:on|off|mode))?(?: (?:my |the )?(?:music|songs|playlist|it))?|(?:turn|switch|put) (?:on|off) (?:the )?shuffle|shuffle (?:my |the |this )?(?:music|songs|playlist|it|play)|(?:stop|no) shuffl(?:e|ing)|play (?:in )?(?:random|shuffled?)(?: order)?""") { m, _, kind ->
            val w = " " + m.value.lowercase() + " "
            val on = when { Regex(" off | stop | no ").containsMatchIn(w) -> "false"; Regex(" on | play ").containsMatchIn(w) || "shuffle my" in w || "shuffle the" in w -> "true"; else -> "toggle" }
            val dev = host.deviceFor("media.shuffle", kind) ?: return@rule null
            ({
                val (o, s) = one("music", PlannedAction(dev, "media.shuffle", obj("on" to on)))
                if (!o.ok) failed("music", o, s) else Answer("music", when (on) { "false" -> pick("Shuffle off.", "No more shuffle."); "true" -> pick("Shuffling.", "Shuffle on."); else -> pick("Shuffle switched.", "Done.") }, s)
            })
        },
        rule("music", """(?:put |set |turn )?(?:on )?(?:repeat|loop)(?: (?:on|off|one|all|mode))?(?: (?:this|the|that|current|my))?(?: song| track| one| playlist| album| music)?(?: (?:on|off|again|forever))?|(?:turn|switch) (?:on|off) (?:the )?(?:repeat|loop)(?:ing)?|(?:stop|no) (?:repeating|looping)|(?:play|put|leave|keep) (?:this|it|that)(?: song| track)? on (?:repeat|loop)|keep playing this(?: song| track)?""") { m, _, kind ->
            val w = " " + m.value.lowercase() + " "
            val mode = when {
                Regex(" off | stop | no ").containsMatchIn(w) -> "off"
                Regex(" playlist | album | all | music ").containsMatchIn(w) -> "all"
                Regex(" this | that | it | song | track | one | current | keep ").containsMatchIn(w) -> "one"
                else -> "toggle"
            }
            val dev = host.deviceFor("media.repeat", kind) ?: return@rule null
            ({
                val (o, s) = one("music", PlannedAction(dev, "media.repeat", obj("mode" to mode)))
                if (!o.ok) failed("music", o, s) else Answer("music", when (mode) { "off" -> "Repeat off."; "one" -> pick("Repeating this one.", "On repeat."); "all" -> "Repeating all."; else -> "Repeat switched." }, s)
            })
        },
        rule("music", """(?:play )?(?:the )?next(?: song| track| one)?|skip(?: (?:this|the))?(?: song| track)?|(?:play )?(?:the )?previous(?: song| track| one)?|(?:go )?back (?:a|one) (?:song|track)|last (?:song|track)|pause(?: (?:the )?(?:music|song|video|playback|it))?|stop the music|(?:play|resume|unpause)(?: (?:the )?(?:music|song|playback|it))?|continue (?:the )?(?:music|song|playback)|play pause|play/pause""") { m, _, kind ->
            val w = m.value.lowercase()
            val key = when {
                "play pause" in w || "play/pause" in w -> "play_pause"
                "next" in w || "skip" in w -> "next"
                "previous" in w || "back" in w || "last" in w -> "previous"
                "pause" in w || "stop" in w -> "pause"
                else -> "play"
            }
            val dev = host.deviceFor("media.key", kind) ?: return@rule null
            ({
                val (o, s) = one("music", PlannedAction(dev, "media.key", obj("key" to key)))
                if (!o.ok) failed("music", o, s) else Answer("music", when (key) {
                    "next" -> pick("Next one.", "Skipped.", "Next song.")
                    "previous" -> pick("Back one.", "Previous song.", "Going back.")
                    "pause" -> pick("Paused.", "Pausing.", "Paused it.")
                    "play" -> pick("Playing.", "Resuming.", "Back on.")
                    else -> pick("Done.", "Okay.")
                }, s)
            })
        },
        rule("screenshot", """(?:take|grab|make|capture|get)\s+(?:a |the |me a )?screen ?shot(?: of (?:the|my) (?:screen|computer|phone))?|screen ?shot|capture (?:the|my) screen""") { _, _, kind ->
            val dev = host.deviceFor("screenshot.save", kind) ?: return@rule null
            ({
                val (o, s) = one("screenshot", PlannedAction(dev, "screenshot.save", JsonObject(emptyMap())))
                if (!o.ok) failed("screenshot", o, s) else Answer("screenshot", pick("Took a screenshot.", "Screenshot saved.", "Got it, it's saved."), s)
            })
        },
        rule("openapp", """(?:open|launch|start|run|fire up)\s+(?:the |my )?(?:app |application |program )?(?!(?:your|jav'?s|the) settings\b|settings\b|a |an |my |the )([\w][\w .+-]{0,38}?)(?: app| application| program)?""") { m, _, kind ->
            val name = m.groupValues[1].trim()
            if (Regex("(?i)\\b(file|folder|workflow|recording|voice note|note|website|link|email|chat|message|door|window|tab|it|that|this|timer|alarm)s?\\b").containsMatchIn(name)) return@rule null
            val dev = host.deviceFor("launch.app", kind) ?: return@rule null
            ({
                val (o, s) = one("openapp", PlannedAction(dev, "launch.app", obj("name" to name)))
                if (!o.ok) failed("openapp", o, s) else Answer("openapp", pick("Opening $name.", "Starting $name.", "$name is coming up."), s)
            })
        },
    )

    // ------------------------------------------------------------------ chains

    private suspend fun places(a: PlannedAction): Answer {
        val (o, s) = one("places", a)
        if (!o.ok) return failed("places", o, s)
        val f = (o.data?.get("places") as? JsonObject)?.let { runCatching { BrainJson.decodeFromJsonElement(Places.Found.serializer(), it) }.getOrNull() }
        val list = f?.places.orEmpty()
        if (list.isEmpty()) return Answer("places", f?.note?.takeIf { it.isNotBlank() } ?: pick("I couldn't find any.", "Nothing like that around here."), s)
        if (a.action == "places.info" || list.size == 1) {
            val p = list.first()
            val bits = listOfNotNull(p.openText.takeIf { it.isNotBlank() }, p.address.takeIf { it.isNotBlank() }?.let { "at $it" },
                Places.distanceText(p.distanceM).takeIf { it.isNotBlank() }?.let { "$it away" }).joinToString(", ")
            val extra = listOfNotNull(p.phone.takeIf { it.isNotBlank() }?.let { "Phone: $it." }, p.hours.takeIf { it.isNotBlank() }?.let { "Hours: $it." }).joinToString(" ")
            return Answer("places", "${p.name}" + (if (bits.isNotBlank()) ": $bits." else ".") + (if (extra.isNotBlank()) "\n$extra" else ""), s)
        }
        val top = list.take(3).joinToString("; ") { p -> listOfNotNull(p.name, Places.distanceText(p.distanceM).takeIf { it.isNotBlank() }, p.openText.takeIf { it.isNotBlank() }).joinToString(", ") }
        return Answer("places", pick("I found ${list.size}. ", "Here are ${list.size}. ", "${list.size} nearby. ") + "Closest: $top.", s)
    }

    /** Unread emails (or the latest), then each one read: its title and text shown, the count said (owner's example). */
    private suspend fun checkEmail(dev: String, latest: Boolean): Answer {
        val args = if (latest) obj("limit" to "5") else obj("unread" to "true", "limit" to "10")
        val (o, s) = one("checkemail", PlannedAction(dev, "email.viewemails", args))
        if (!o.ok) return failed("checkemail", o, s)
        val mails = o.list("emails")
        if (mails.isEmpty()) return Answer("checkemail", if (latest) "Your inbox is empty." else pick("No new emails.", "Nothing new in your inbox.", "You're all caught up."), s)
        val steps = s.toMutableList()
        val read = mutableListOf<String>()
        for (m in mails.take(5)) {
            val id = m.str("id") ?: continue
            val a = PlannedAction(dev, "email.read", obj("email" to id))
            val r = host.run(a)
            val e = r.data?.get("email") as? JsonObject
            val title = e?.str("subject") ?: m.str("subject").orEmpty()
            val from = who(e?.str("from") ?: m.str("from"))
            val body = e?.str("text").orEmpty().replace(Regex("\\s+"), " ").trim().take(400)
            steps += Step(steps.size + 1, "fast: read the email", "", listOf(a), listOf(r), label = "${steps.size}. $title, from $from" + if (body.isNotBlank()) ": $body" else "")
            read += "$from: $title"
        }
        val n = mails.size
        val head = if (latest) "Your latest emails:" else when (n) { 1 -> pick("You have one new email.", "One new email."); else -> pick("You have $n new emails.", "$n new emails.") }
        return Answer("checkemail", head + "\n" + read.joinToString("\n") { "• $it" }, steps)
    }

    // ------------------------------------------------------------------ alarms

    /** "7", "7:30", "7 30", "7am", "7.30 pm", "noon" + "in the evening" / "tonight" → (hour, minute); a bare 1–12 is the next one to come. */
    private fun alarmTime(t: String, period: String, like: Pair<Int, Int>? = null, dated: Boolean = false): Pair<Int, Int>? {
        val x = t.trim().lowercase()
        if (x == "noon" || x == "midday") return 12 to 0
        if (x == "midnight") return 0 to 0
        val m = Regex("""^(\d{1,2})(?:[:.\s](\d{2}))?(?:\s*([ap])\s?\.?\s?m\.?)?$""").find(x) ?: return null
        var h = m.groupValues[1].toInt(); val mi = m.groupValues[2].ifEmpty { "0" }.toInt()
        if (h > 23 || mi > 59) return null
        val ap = m.groupValues[3]; val p = period.lowercase()
        when {
            ap == "p" -> { if (h > 12) return null; if (h < 12) h += 12 }
            ap == "a" -> { if (h > 12) return null; if (h == 12) h = 0 }
            h > 12 || h == 0 -> {}
            Regex("evening|tonight|afternoon|night").containsMatchIn(p) -> if (h < 12) h += 12
            "morning" in p -> if (h == 12) h = 0
            // "move my 7 am alarm to 8": the same half of the day as the old one.
            like != null -> h = h % 12 + if (like.first >= 12) 12 else 0
            // "at 7 on Friday": the morning.
            dated -> h %= 12
            else -> {   // "7": whichever of 07:00 and 19:00 comes first from now
                val (nh, nm) = hm(); val now = nh * 60 + nm.toInt()
                val a = (h % 12) * 60 + mi; val b = a + 720
                fun ahead(v: Int) = (v - now + 1440) % 1440
                if (ahead(b) < ahead(a)) h = h % 12 + 12 else h %= 12
            }
        }
        return h to mi
    }

    /** What an alarm request says: a time, its part of the day, a day (once) or repeats, a label. */
    private class AlarmSpec(val time: String, val period: String, val date: String, val repeat: String, val label: String)

    /**
     * "7:30 tomorrow", "6 am on weekdays", "tomorrow at 7 called gym", "9 on the 3rd of January", "8 every monday and friday"
     * → its pieces, in any order; anything left over = not an alarm request (the model gets it). Owner: no repeats unless
     * asked ("every monday", "on mondays", "weekdays"); "on monday" is the next Monday, once.
     */
    private fun alarmSpec(tail: String): AlarmSpec? {
        var x = " " + tail.lowercase().trim().trimEnd('.', '!', '?') + " "
        var label = ""
        Regex("""\s(?:called|named|labell?ed|with the label)\s(.+)$""").find(x)?.let { m -> label = m.groupValues[1].trim(); x = x.substring(0, m.range.first) + " " }
        fun take(r: Regex): String? = r.find(x)?.let { m -> x = x.substring(0, m.range.first) + " " + x.substring(m.range.last + 1); m.value.trim() }
        // Days and repeats said after the label belong to the alarm ("called gym every monday").
        fun fromLabel(r: Regex): String? = Regex("""\s(${r.pattern.removePrefix("\\s")})\s*$""").find(" $label ")?.let { m -> label = (" $label ").substring(0, m.range.first).trim(); m.groupValues[1].trim() }
        val repeat = fromLabel(REPEAT_RX) ?: take(REPEAT_RX)
        var date = fromLabel(DATE_RX) ?: take(DATE_RX)
        var period = take(PERIOD_RX).orEmpty()
        if (take(DATE_RX) != null) return null   // two days
        if (date == "tonight") { date = "today"; period = "tonight" }
        val t = x.replace(Regex("""\s(?:at|for|on|by|around)\s"""), " ").replace(Regex("""\so'?clock\s"""), " ").trim()
        if (!Regex("""^(?:noon|midday|midnight|\d{1,2}(?:[:.\s]\d{2})?(?:\s*[ap]\.?\s?m\.?)?)$""").matches(t)) return null
        if (repeat != null && date != null) return null
        return AlarmSpec(t, period, date?.removePrefix("on ")?.trim().orEmpty(), repeat?.let(::alarmDays).orEmpty(), label.trim())
    }

    /** The spoken repeats → what alarm.createalarm takes ("weekdays", "mon, wed"). */
    private fun alarmDays(d: String): String {
        val x = d.lowercase()
        return when {
            Regex("every ?day|daily").containsMatchIn(x) -> "every day"
            "weekday" in x -> "weekdays"
            "weekend" in x -> "weekends"
            else -> Regex("monday|tuesday|wednesday|thursday|friday|saturday|sunday").findAll(x).map { it.value.take(3) }.distinct().joinToString(", ")
        }
    }

    private fun hhmm(t: Pair<Int, Int>) = t.first.toString().padStart(2, '0') + ":" + t.second.toString().padStart(2, '0')

    /** "rings tomorrow at 07:00, in 2 hours 20 minutes" from a result with rings + in. */
    private fun ringsText(o: JsonObject?) = o?.str("rings")?.let { r -> r + (o.str("in")?.let { ", in $it" } ?: "") }

    private suspend fun viewAlarms(dev: String): Answer {
        val (o, s) = one("alarmview", PlannedAction(dev, "alarm.viewalarms", JsonObject(emptyMap())))
        if (!o.ok) return failed("alarmview", o, s)
        val next = o.data?.get("next") as? JsonObject
        if (next == null) return Answer("alarmview", pick("You have no alarms set.", "No alarms are set.", "There's no alarm set."), s)
        val head = pick("Your next alarm rings ", "Next alarm: ", "Your next alarm is ") + ringsText(next) + "."
        val others = (o.list("setByJav") + o.list("later")).filter { it.str("rings") != next.str("rings") }
        val more = if (others.isEmpty()) "" else "\n" + pick("I also set:", "Also set by me:") + "\n" + others.joinToString("\n") { a ->
            "• " + listOfNotNull(a.str("rings") ?: a.str("time"), a.str("label"), a.str("repeats")?.takeIf { it != "once" }).joinToString(", ") + (a.str("in")?.let { ", in $it" } ?: "")
        }
        return Answer("alarmview", head + more, s)
    }

    private suspend fun setAlarm(dev: String, t: Pair<Int, Int>, date: String, repeat: String, label: String): Answer {
        val (o, s) = one("alarmset", PlannedAction(dev, "alarm.createalarm", obj("time" to hhmm(t), "date" to date, "repeat" to repeat, "label" to label.trim(), "vibrate" to "")))
        if (!o.ok) return failed("alarmset", o, s)
        val r = ringsText(o.data)
        val rep = o.str("repeats")?.takeIf { it != "once" }?.let { " ($it)" }.orEmpty()
        return Answer("alarmset", (r?.let { pick("Alarm set: it rings $it", "Done, it rings $it", "Set. It rings $it") } ?: "Alarm set for ${hhmm(t)}") + "$rep.", s)
    }

    private suspend fun deleteAlarm(dev: String, t: Pair<Int, Int>?, label: String, all: Boolean): Answer {
        var time = t?.let(::hhmm)
        val steps = mutableListOf<Step>()
        // "delete my alarm": the next one.
        if (!all && time == null && label.isBlank()) {
            val (v, s) = one("alarmdelete", PlannedAction(dev, "alarm.viewalarms", JsonObject(emptyMap())))
            steps += s
            if (!v.ok) return failed("alarmdelete", v, steps)
            time = (v.data?.get("next") as? JsonObject)?.str("time") ?: return Answer("alarmdelete", "You have no alarms set.", steps)
        }
        val args = if (all) obj("all" to "true", "time" to "", "label" to "") else obj("time" to time.orEmpty(), "label" to label, "all" to "")
        val (o, s) = one("alarmdelete", PlannedAction(dev, "alarm.deletealarm", args), steps.size)
        steps += s
        if (!o.ok) return failed("alarmdelete", o, steps)
        return Answer("alarmdelete", when {
            all -> pick("All your alarms are deleted.", "Deleted every alarm.")
            time != null -> pick("Deleted the $time alarm.", "The $time alarm is gone.")
            else -> "Deleted the alarm \"$label\"."
        }, steps)
    }

    private suspend fun editAlarm(dev: String, old: Pair<Int, Int>?, label: String, new: Pair<Int, Int>, date: String, repeat: String): Answer {
        var was = old?.let(::hhmm)
        val steps = mutableListOf<Step>()
        if (was == null && label.isBlank()) {
            val (v, s) = one("alarmedit", PlannedAction(dev, "alarm.viewalarms", JsonObject(emptyMap())))
            steps += s
            if (!v.ok) return failed("alarmedit", v, steps)
            was = (v.data?.get("next") as? JsonObject)?.str("time") ?: return Answer("alarmedit", "You have no alarms set.", steps)
        }
        val (o, s) = one("alarmedit", PlannedAction(dev, "alarm.editalarm", obj("time" to was.orEmpty(), "label" to label, "newTime" to hhmm(new),
            "newDate" to date, "newLabel" to "", "repeat" to repeat)), steps.size)
        steps += s
        if (!o.ok) return failed("alarmedit", o, steps)
        return Answer("alarmedit", (ringsText(o.data)?.let { pick("Moved: it rings $it", "Changed, it now rings $it") } ?: "Changed it to ${hhmm(new)}") + ".", steps)
    }

    private suspend fun tell(text: String): Answer? {
        val d = host.tellAsked(text) ?: return null
        val outs = d.actions.map { host.run(it) }
        val s = if (d.actions.isEmpty()) emptyList() else listOf(Step(1, "fast: tell", d.say, d.actions, outs))
        val bad = outs.firstOrNull { !it.ok }
        return if (bad != null) failed("tell", bad, s) else Answer("tell", d.say.ifBlank { "Sent." }, s)
    }

    private suspend fun sendSms(dev: String, to: String, body: String): Answer {
        val (o, s) = one("sendsms", PlannedAction(dev, "android-message.send", obj("to" to to, "text" to sentence(body))))
        return if (!o.ok) failed("sendsms", o, s) else Answer("sendsms", pick("Texted $to.", "Sent your text to $to.", "Done, $to has it."), s)
    }

    private fun stopwatch(action: String, kind: String?, say: (ActionOutcome) -> String): (suspend () -> Answer?)? {
        val dev = host.deviceFor(action, kind) ?: return null
        return {
            val (o, s) = one("stopwatch", PlannedAction(dev, action, JsonObject(emptyMap())))
            if (!o.ok) failed("stopwatch", o, s) else Answer("stopwatch", say(o), s)
        }
    }

    private fun simple(cat: String, action: String, kind: String?, says: List<String>): (suspend () -> Answer?)? {
        val dev = host.deviceFor(action, kind) ?: return null
        return {
            val (o, s) = one(cat, PlannedAction(dev, action, JsonObject(emptyMap())))
            if (!o.ok) failed(cat, o, s) else Answer(cat, says.random(), s)
        }
    }

    // ------------------------------------------------------------------ helpers

    private suspend fun one(cat: String, a: PlannedAction, n0: Int = 0): Pair<ActionOutcome, List<Step>> {
        val r = host.run(a)
        return r to listOf(Step(n0 + 1, "fast: $cat", "", listOf(a), listOf(r)))
    }

    private fun failed(cat: String, o: ActionOutcome, s: List<Step>): Answer {
        val e = o.error.orEmpty()
        return Answer(cat, when {
            e.startsWith("not done", true) || e.contains("declined", true) || e.contains("owner said no", true) -> "Okay, I didn't."
            e.isBlank() -> "Sorry, that didn't work."
            else -> "Sorry, that didn't work: ${e.trimEnd('.')}."
        }, s)
    }

    private fun hm(): Pair<Int, String> { val f = cronFields(host.clock()); return f[1] to f[0].toString().padStart(2, '0') }
    private fun pick(vararg s: String) = s.random()
    private fun sentence(t: String) = t.trim().replaceFirstChar { it.uppercase() }.let { if (it.last() in ".!?") it else "$it." }
    private fun who(s: String?) = s.orEmpty().substringBefore(" <").substringBefore(" (").trim().trim('"').ifBlank { s.orEmpty() }
    private fun obj(vararg p: Pair<String, String>) = buildJsonObject { p.forEach { (k, v) -> put(k, v) } }
    private fun ActionOutcome.str(k: String) = (data?.get(k) as? JsonPrimitive)?.contentOrNull
    private fun ActionOutcome.count(k: String) = (data?.get(k) as? JsonArray)?.size ?: 0
    private fun ActionOutcome.list(k: String) = (data?.get(k) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    private fun JsonObject.str(k: String) = (get(k) as? JsonPrimitive)?.contentOrNull

    companion object {
        /** The switches (Settings → Fast simple tasks), in that order. */
        /** On by default on every device, model or not (Supervisor.fastOn). */
        val EVERYWHERE = setOf("time", "calc", "timezone", "timerset", "timerview", "timerstop", "stopwatch", "alarmview", "alarmset",
            "music", "volume", "nowplaying", "weather", "lock")
        val CATEGORIES = listOf(
            Category("time", "Time and date", listOf("What time is it?", "What's the date today?")),
            Category("places", "Location search", listOf("Pizza places nearby", "Which pharmacies are open near me?", "Is La Pronto open?")),
            Category("calc", "Calculations", listOf("What is 15 times 23?", "Calculate 2 to the power of 10")),
            Category("weather", "Weather", listOf("What's the weather like?", "Weather in London")),
            Category("filesearch", "File search", listOf("Find the file called invoice", "Find my PDF files about taxes")),
            Category("fileopen", "File open", listOf("Open the file called invoice", "Open report.pdf")),
            Category("sendemail", "Send email", listOf("Email Ana saying I'll be late")),
            Category("checkemail", "Check email", listOf("Check my email", "Do I have new emails?")),
            Category("sendmessage", "Send message", listOf("Message Alex saying see you at 8")),
            Category("checksms", "Check SMS", listOf("Check my texts", "Any new texts?")),
            Category("sendsms", "Send SMS", listOf("Text Mom saying I'm on my way")),
            Category("call", "Call contact", listOf("Call Alex")),
            Category("recordstart", "Start record", listOf("Start recording", "Take a voice note")),
            Category("recordstatus", "Check record status", listOf("Am I still recording?", "How long have I been recording?")),
            Category("recordstop", "End record", listOf("Stop recording")),
            Category("transcribe", "Record transcribe", listOf("Transcribe my latest voice note")),
            Category("tell", "Tell device", listOf("Tell the phone to play some music")),
            Category("lock", "Lock screen", listOf("Lock the screen", "Lock the computer")),
            Category("sleep", "Sleep", listOf("Put the computer to sleep")),
            Category("poweroff", "Power off", listOf("Shut down the computer")),
            Category("usage", "Device usage", listOf("CPU usage", "What's using my memory?")),
            Category("url", "Open URL", listOf("Open youtube.com", "Go to wikipedia.org")),
            Category("clipboard", "Clipboard", listOf("Share my clipboard", "Send what I copied to the phone")),
            Category("music", "Music (next, previous, play / pause, like, shuffle, repeat)", listOf("Next song", "Pause", "Like this song", "Shuffle on", "Repeat this song")),
            Category("volume", "Volume", listOf("Turn it up", "Volume to 40 %", "Mute the sound")),
            Category("nowplaying", "What's playing", listOf("What's playing?", "What song is this?")),
            Category("openapp", "Open app", listOf("Open Firefox", "Launch Spotify")),
            Category("screenshot", "Screenshot", listOf("Take a screenshot")),
            Category("timezone", "Time in other places", listOf("What time is it in Tokyo?", "What's the time difference with New York?")),
            Category("timerset", "Set timer", listOf("Set a timer for 10 minutes", "Start a 5 minute timer for the pasta")),
            Category("timerview", "See timers", listOf("How much time is left on my timer?")),
            Category("timerstop", "Stop timer", listOf("Stop the timer", "Cancel the pasta timer")),
            Category("stopwatch", "Stopwatch", listOf("Start the stopwatch", "Lap", "How long has the stopwatch been running?", "Stop the stopwatch")),
            Category("alarmview", "See alarms", listOf("What alarms do I have?", "When is my next alarm?")),
            Category("alarmset", "Set alarm", listOf("Set an alarm for 7:30", "Wake me up at 6 am on weekdays", "Set an alarm in 20 minutes")),
            Category("alarmedit", "Change alarm", listOf("Move my 7 am alarm to 8")),
            Category("alarmdelete", "Delete alarm", listOf("Delete the 7:30 alarm", "Cancel my alarm")),
        )

        /** A timer's length: "10 minutes", "1 hour and 30 minutes", "1h30m", "half an hour", "an hour", "90 seconds". */
        private const val LEN = """(?:half an hour|an hour|a minute|(?:\d+(?:\.\d+)?|an?|one|half an?)\s*(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)(?:(?:\s*,?\s*(?:and\s+)?)\d+\s*(?:minutes?|mins?|m|seconds?|secs?|s))*)"""
        // Alarm phrasings' pieces (alarmSpec): a time ("7", "7:30", "7 30", "7 am", "noon").
        private const val A_TIME = """(noon|midday|midnight|\d{1,2}(?:[:.\s]\d{2})?(?:\s*[ap]\s?\.?\s?m\.?)?)"""
        private const val WD = "(?:monday|tuesday|wednesday|thursday|friday|saturday|sunday)"
        private const val MO = "(?:jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|sep(?:t(?:ember)?)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)"
        /** Repeats, only when said: every monday (and friday), each day, daily, weekdays, on mondays. */
        private val REPEAT_RX = Regex("""\s(?:(?:every|each)\s(?:day|weekday|weekend|$WD)s?(?:(?:\s*,\s*|\s+and\s+|\s*&\s*)$WD?s?)*|daily|every ?day|(?:on\s)?weekdays|(?:on\s)?weekends|on\s${WD}s(?:(?:\s*,\s*|\s+and\s+)${WD}s)*)(?=\s)""")
        /** A day, once: today, tonight, tomorrow, the day after tomorrow, (on / next) monday, in 3 days, 3 january, january 3rd, the 5th, 2027-01-03, on 3.1, 3/1. */
        private val DATE_RX = Regex("""\s(?:today|tonight|(?:the\s)?day after tomorrow|tomorrow|(?:on\s)?(?:next\s|this\s|coming\s)?$WD(?!s)|in\s\d{1,3}\sdays?|(?:on\s)?(?:the\s)?\d{1,2}(?:st|nd|rd|th)?(?:\sof)?\s$MO(?:\s\d{4})?|(?:on\s)?$MO\s\d{1,2}(?:st|nd|rd|th)?(?:,?\s\d{4})?|on\sthe\s\d{1,2}(?:st|nd|rd|th)|(?:on\s)?\d{4}-\d{1,2}-\d{1,2}|on\s\d{1,2}\.\d{1,2}(?:\.\d{2,4})?|(?:on\s)?\d{1,2}/\d{1,2}(?:/\d{2,4})?)(?=\s)""")
        /** The part of the day: in the morning, this evening, at night, morning (after "tomorrow"). */
        private val PERIOD_RX = Regex("""\s(?:(?:in\sthe|this|at)\s)?(?:morning|evening|afternoon|night)(?=\s)""")
        private val DAYS = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
        private val MONTHS = listOf("January", "February", "March", "April", "May", "June", "July", "August", "September", "October", "November", "December")

        /** "call Mama", "phone Alex on my phone", "give Ana a call", "dial 0722…" (not "call it a day", "call me X"). */
        internal val CALL = Regex("""(?:(?:make a )?(?:call|phone|dial|ring|calling)\s+(?:to\s+)?(?!it\b|that\b|me\b|this\b|him\b|her\b|them\b|us\b|back\b|you\b|the (?:police|ambulance|function|method|api)\b)(.{1,40}?)|give\s+(.{1,40}?)\s+a (?:call|ring))(?:\s+(?:on|from|using) (?:my |the )?phone)?(?:\s+(?:now|right now))?""", RegexOption.IGNORE_CASE)

        /** Who "call X" asks to call (the whole request, after the name and please), or null. */
        fun callTarget(text: String): String? {
            for (t in clean(text).first.let { listOf(it, plain(it)) }) {
                val m = CALL.matchEntire(t) ?: continue
                return m.groupValues[1].ifEmpty { m.groupValues[2] }.trim().takeIf { it.isNotEmpty() }
            }
            return null
        }

        /** Jav's names as Whisper writes them, the "You Device" wake word too (owner: "Your device, …", "Yo, yo device", "Hey you device"). */
        private const val NAMES = """jav jav|javy|jarvis|java|jaev|javi|jeff|jay jay|jay|jav|yo yo device|you device|your device|yo device|u device|ya device|you devices|youdevice|yudevice"""
        private val FILLER = Regex("""(?i)(?:yeah|yes|yep|okay|ok|oh|um+|uh+|hmm+|so|well|right|alright|hey|hi|hello|please|thanks|thank you|there you go|wait)""")
        private val LEAD_GREET = Regex("""^(?:hey|hi|hello|ok|okay|yo|yeah)\s*[,.!:]\s*""", RegexOption.IGNORE_CASE)
        private val LEAD = Regex("""^(?:(?:hey|hi|hello|ok|okay|yo)\s+)?(?:$NAMES)\b[\s,.!:]*""", RegexOption.IGNORE_CASE)
        // "Hey Bob, …" / "Ok Google: …": a greeting and one name before a comma or colon.
        private val LEAD_ANY = Regex("""^(?:$GREET)\s+(?:you\s+)?[\p{L}'-]+\s*[,.!:]\s*""", RegexOption.IGNORE_CASE)
        /** Ways of calling someone (owner: "Hey", "Yo", "Yo you X", "Hey you X", "Hey X", "Yo X", … "there are plenty more"). */
        private const val GREET = """hey there|hi there|hello there|yo yo|hey hey|good (?:morning|afternoon|evening|night)|excuse me|listen up|""" +
            """hey|hi|hiya|hello|helo|hallo|howdy|yo|oi|oy|ok|okay|okey|ahoy|sup|wassup|whats up|greetings|alright|all right|right|well|""" +
            """so|um|umm|uh|uhh|erm|hmm|listen|look|say|dear|attention|ping"""
        private val GREETING = Regex("""^(?:$GREET)\b[\s,.!:]*""", RegexOption.IGNORE_CASE)
        private val YOU = Regex("""^you\b[\s,.!:]*""", RegexOption.IGNORE_CASE)
        private val ONE_WORD = Regex("""^[\p{L}'-]+\b[\s,.!:]*""")
        // "…, buddy" / "… mate": a way of calling someone at the end.
        private val TAIL_ADDRESS = Regex("""[\s,]+(?:my )?(?:buddy|bud|bro|brother|dude|man|mate|pal|friend|my friend|boss|chief|sir|madam|ma'am|""" +
            """assistant|computer|robot|bot|ai|sweetie|darling|honey|babe|there|you)\s*[.!?]*$""", RegexOption.IGNORE_CASE)

        /**
         * The request with every way of being called taken off the front: greetings ("hey", "yo", "ok", "good morning"…),
         * "you", and then a name of one or two words ("Yo you device", "Hey Bob"). The whole request has to be one of
         * the phrasings, so trying "open firefox" as a name only leaves something that never matches.
         */
        internal fun addressed(t: String): List<String> {
            val out = mutableListOf(t)
            var s = t
            var greeted = false
            while (true) { val m = GREETING.find(s) ?: break; if (m.value.isEmpty()) break; s = s.substring(m.range.last + 1); greeted = true }
            YOU.find(s)?.let { s = s.substring(it.range.last + 1); greeted = true }
            if (greeted && s.isNotBlank()) out += s.trim()
            if (greeted) {   // then a name: one word, or two ("you device", "Mister Jav")
                var n = s
                repeat(2) { ONE_WORD.find(n)?.let { m -> n = n.substring(m.range.last + 1); if (n.isNotBlank()) out += n.trim() } }
            }
            // As written first; then without a "…, buddy" at the end (never in a message being sent: "saying love you").
            return out.flatMap { listOf(it, if (MESSAGE_BODY.containsMatchIn(it)) it else TAIL_ADDRESS.replace(it, "").trim()) }
                .filter { it.isNotBlank() }.distinct()
        }
        // "…, Jav" / "…, Bob" at the end: a name called (one capitalised word, or one of Jav's names).
        private val TAIL_NAME = Regex("""\s*,\s*\p{Lu}[\p{Ll}'-]*\s*[.!?]*$""")   // case-sensitive: a capital = a name
        // …but not the end of a message being sent ("text Mom saying see you, Bob").
        private val MESSAGE_BODY = Regex("""\b(saying|say|that|tell|text|message|email|e-mail|write|reply)\b""", RegexOption.IGNORE_CASE)
        private val TAIL_JAV = Regex("""\s*,?\s*\b(?:$NAMES)\s*[.!?]*$""", RegexOption.IGNORE_CASE)
        private val POLITE = Regex("""^(?:(?:please|pls|plz|kindly|can you|could you|would you|will you|i want you to|i'd like you to|i need you to|go ahead and|just)\s+)+""", RegexOption.IGNORE_CASE)
        private val TAIL = Regex("""(?:[\s,]+(?:please|pls|plz|for me|thanks|thank you|now please|real quick))+$""", RegexOption.IGNORE_CASE)
        private val PLEASE = Regex("""[\s,]*\b(?:please|pls|plz)\b[\s,]*""", RegexOption.IGNORE_CASE)
        // Contractions written without the apostrophe once symbols are gone.
        private val NO_APOSTROPHE = mapOf("whats" to "what's", "wheres" to "where's", "hows" to "how's", "thats" to "that's",
            "todays" to "today's", "dont" to "don't", "doesnt" to "doesn't", "im" to "i'm", "ive" to "i've", "id" to "i'd", "whos" to "who's")
        private val ON_DEVICE = Regex("""\s+on (?:the |my |this )?(phone|mobile|computer|pc|laptop|desktop)$""", RegexOption.IGNORE_CASE)

        /** The request without the name, "please" and "on the phone" (which picks the device): (words, "phone" / "computer" / null). */
        internal fun clean(t: String, selfName: String = ""): Pair<String, String?> {
            var s = t.trim().replace(Regex("\\s+"), " ").trimEnd('.', '?', '!', ' ')
            // Jav's own name as set by the owner counts like "Jav".
            if (selfName.isNotBlank() && selfName.lowercase() !in NAMES.split('|')) {
                val n = Regex.escape(selfName.trim())
                s = s.replace(Regex("""^(?:(?:hey|hi|hello|ok|okay|yo)\s+)?$n\b[\s,.!:]*""", RegexOption.IGNORE_CASE), "")
                    .replace(Regex("""\s*,?\s*\b$n\s*[.!?]*$""", RegexOption.IGNORE_CASE), "").trim()
            }
            // Several in a row ("Hey, hey, Jay. You device."): until none is left.
            repeat(4) { s = LEAD.replace(s, "").trim(); s = LEAD_GREET.replace(s, "").trim() }
            s = LEAD_ANY.replace(s, "").trim()
            if (!MESSAGE_BODY.containsMatchIn(s)) s = TAIL_NAME.replace(s, "").trim()
            s = TAIL_JAV.replace(s, "").trim()
            s = POLITE.replace(s, "").trim()
            s = TAIL.replace(s, "").trim().trimEnd('.', '?', '!', ',', ' ')
            var kind: String? = null
            ON_DEVICE.find(s)?.let { m -> kind = if (m.groupValues[1].lowercase() in setOf("phone", "mobile")) "phone" else "computer"; s = s.removeRange(m.range).trim() }
            return s.replace(Regex("\\s+"), " ") to kind
        }

        /** Lowercase, no symbols, no "please" anywhere, single spaces (the second try at a match). */
        internal fun plain(t: String): String {
            var s = t.lowercase().replace('’', '\'').replace(PLEASE, " ")
            s = s.replace(Regex("""[^\p{L}\p{N}\s]"""), " ").replace(Regex("\\s+"), " ").trim()
            return s.split(' ').joinToString(" ") { NO_APOSTROPHE[it] ?: it }
        }
    }
}
