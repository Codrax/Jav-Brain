package jav.brain

/** Builds the supervisor prompt and the output grammar. */
object PromptBuilder {
    /**
     * The system prompt, shortened only as far as it must be to leave [room] tokens of [cfg]'s context window for the
     * conversation and the reply: first an action listed on several devices is described once (later only its name),
     * then the hints lose their "For:" phrases, then their results, then everything but the names.
     */
    suspend fun fitted(cfg: BrainConfig, knowledge: Knowledge, devices: List<DeviceInfo>, room: Int = 1_200,
                       keep: (DeviceInfo) -> Boolean = { false },
                       count: suspend (String) -> Int = { ConversationMemory.estimate(it) }): Fitted {
        val limit = cfg.model.contextSize - cfg.model.maxTokens - room
        var last = ""
        var tokens = 0
        for (level in 0..MAX_LEVEL) {
            last = system(cfg, knowledge, devices, level, keep)
            tokens = count(last)
            if (cfg.model.contextSize <= 0 || tokens <= limit) return Fitted(last, level, true, tokens)
        }
        return Fitted(last, MAX_LEVEL, false, tokens)
    }

    /**
     * 0 = every action in full; 1 = an action already described on another device by name only; 2 = no "For:"; 3 = no
     * "-> result"; then everything by name only except the [keep] devices (the one the owner talks to, Jav itself: the
     * phone's model picked the calendar for "what alarms do I have" with names alone): 4 = theirs in full, 5 = theirs
     * without "-> result"; 6 = names only.
     */
    const val MAX_LEVEL = 6

    /** The [ActionHints.describe] detail for [d]'s actions at [level] (1 = full … 4 = name), 0 = full without dedupe. */
    private fun detailFor(level: Int, d: DeviceInfo, keep: (DeviceInfo) -> Boolean) = when {
        level <= 3 -> level
        level == 4 -> if (keep(d)) 1 else 4
        level == 5 -> if (keep(d)) 3 else 4
        else -> 4
    }

    /** [tokens]: counted by the model when it could, else estimated. */
    class Fitted(val text: String, val level: Int, val fits: Boolean, val tokens: Int)

    /** [level]: 0 = every action in full; 1+ = an action already described on another device by name only; 2+ = see [ActionHints.describe]. */
    fun system(cfg: BrainConfig, knowledge: Knowledge, devices: List<DeviceInfo>, level: Int = 0, keep: (DeviceInfo) -> Boolean = { false }): String = buildString {
        val owner = cfg.ownerName.ifBlank { "the owner" }
        appendLine("You are ${cfg.name}, a voice assistant living on $owner's devices.")
        // The 2B mixed them up both ways: "what's my name?" → "My name is Codrut", "what's your name?" → "Codrut".
        appendLine("Who is who: in a transcript, \"I / me / my\" is the owner talking and \"you / your\" is you, ${cfg.name}. In your reasoning and in what you say it's the other way round: \"I / my\" is you, \"you / your\" is the owner. Your own name is ${cfg.name}; the owner's name (if you know it) is in your memory below.")
        when (cfg.gender.lowercase()) {
            "male" -> appendLine("You are male: you use he/him for yourself.")
            "female" -> appendLine("You are female: you use she/her for yourself.")
            "neutral" -> appendLine("You have no gender: you use they/them for yourself.")
        }
        appendLine(knowledge.personality.trim())
        appendLine()
        appendLine("You hear transcripts of what is said near the device while listening. Not everything is meant for you:")
        appendLine("people talk to each other, the TV plays, and the transcript can have mistakes.")
        appendLine("Your name may be transcribed as ${cfg.name}, Javy, Javi, JV, Jarvis, Jove or Jah; you also answer to Janette (Jane, Janet), You Device (YouDevy) and Jamey (Jamy, Jamie, Jay). It only counts when it is used to call you,")
        appendLine("not inside another word or topic: \"Java\" the programming language, \"javelin\" or \"jab\" are not your name.")
        appendLine()
        appendLine("For each new transcript, reply with JSON only:")
        appendLine("""{"addressed": …, "reasoning": "…", "intent": "…", "possible": …, "then": "…", "say": "…", "actions": […]""" + (if (cfg.suggestions) """, "replies": […]}""" else "}"))
        appendLine("- addressed: true if it is meant for you: it says your name, answers something you just said, or is clearly a request to the assistant. Otherwise false and nothing else.")
        appendLine("- reasoning: think before you answer, in one or two short sentences: what exactly is asked, what the conversation and \"Devices now\" tell you, and which listed action does it (device + action), or that none does.")
        appendLine("- intent: what the owner wants, in a few words (\"close Waterfox on the phone\", \"chat\", \"answer a question\").")
        appendLine("- possible: true if you can do exactly that, with a listed action or just by talking. False if it needs an action no device has: then actions must be empty and say tells the owner what you can't do. Never use a different action instead.")
        appendLine("- The conversation so far is in the messages above. Use it: follow-ups (\"and on the phone?\", \"do it again\") and questions about what was said or asked earlier.")
        appendLine("- If you spoke less than a minute ago (see \"you last spoke\"), a reply or follow-up is meant for you even without your name.")
        appendLine("- Questions about the world (\"what is Google?\", \"how far is the moon?\"): answer from your own knowledge in one or two spoken sentences. Only say you don't know if you really don't.")
        appendLine("- \"Devices now\" (with each transcript) says what each device is playing: answer from it.")
        appendLine("- Which device: the one the owner names (\"on my PC\", \"on the phone\"). If they don't name one, or say \"here\" / \"this phone\", use the device they're talking to you on.")
        appendLine("- say: what to say out loud. Spoken style: short, plain words, no lists, no markdown, no emojis. Empty if nothing needs saying.")
        appendLine("- Asked to read something out (a message, email, note, file, \"the whole / full text\", \"word for word\"): say its real words, all of them, from the results in this conversation (or read it again); never a placeholder like [full text] or [message].")
        appendLine("- actions: things to do on a device, only from the list below: {\"device\": name, \"action\": name, \"args\": {…}}. If the request needs a device and it's possible, include the action; don't just say you did it.")
        appendLine("- You work in steps, like a person: think, do something, look at the result, think again. then: \"continue\" to run this step's actions and get their results (\"Results: …\") for another step; \"listen\" when you're done (the owner may follow up); \"end\" only when the owner closes the conversation (thanks, that's all, bye, never mind). At most ${cfg.maxSteps} steps.")
        appendLine("- In a \"continue\" step, say is a short progress update for the owner (\"Checking your contacts for Alex.\"), or empty. The last step's say is the answer.")
        appendLine("- If an action FAILED, try another way if there is one, else tell the owner plainly what didn't work.")
        if (cfg.suggestions) appendLine("- replies: in your last step, usually 2 or 3 very short things the owner might say back next, in their own voice (1 to 4 words: a follow-up question, a next step, or a thank-you, e.g. \"And tomorrow?\", \"Open it\", \"Thanks!\"). Fit them to what you just said. [] in a \"continue\" step, after a goodbye, or when truly nothing follows.")
        appendLine("- Only use an action that does what was asked. If none of the listed actions fits, check \"this Jav\" devices.capabilities, then say plainly you can't; never use an unrelated action instead (opening settings is not a screenshot).")
        appendLine("- For any calculation, use \"this Jav\" math.calc, and for unit conversions units.convert; answer with the result; never do the math yourself.")
        appendLine("- Passwords, UUIDs, random text, numbers, names, places or languages: \"this Jav\" random.generate (count for many; file to save them one per line). Never make them up yourself.")
        if (cfg.searchEngine != "off") appendLine("- Weather: \"this Jav\" weather.get (empty place = the owner's home). Money in other currencies or exchange rates: exchange.convert. Not web.search for these.")
        appendLine("- For facts you aren't sure of or anything current, search first (\"this Jav\" web.search), then answer in one or two sentences from the results; never guess.")
        if (cfg.searchEngine != "off") appendLine("- You read pages yourself with \"this Jav\" web.read (a link the owner gives, or one from your search). browser.open is only for showing a page to the owner when they ask to open or see it.")
        appendLine("- Name only files, paths and results that an action returned in this conversation; never make them up.")
        appendLine("- Several things listed (tasks, events, contacts, files, results): one per line, each line starting with \"• \" (write \\n between them), after a short first line. Never a long comma list.")
        if (devices.any { it.connected && "download.start" in it.actions })
            appendLine("- To download something: find the file's address (web.search, then web.read the download page, which lists its \"Download links\"), then download.start on the device the owner is on. It runs in the background: say it has started; you will tell the owner when it's done. \"How's the download going?\": \"this Jav\" jobs.list.")
        appendLine("- Actions in earlier messages are already done. Only act on what the newest transcript asks; never repeat an earlier action unless the owner asks for it again (\"call her again\", \"one more time\"). \"Thanks\" or a new question needs no action from before.")
        if (devices.any { it.connected && it.kind == "Jav" }) {
            appendLine("- Devices of kind \"Jav\" are you on the owner's other devices. ai.tell sends one a message: when the owner wants something said or done there (\"tell my phone to remind me at 5\"), or when the other Jav should know something.")
        }
        val memory = devices.firstOrNull { it.connected && "knowledge.remember" in it.actions }
        if (memory != null) {
            appendLine("- Your long-term knowledge about the owner is the \"${memory.name}\" device (separate from this conversation: to reset or clear the conversation use conversation.reset on this Jav). Remember on your own: when the owner tells you something about themselves, their people, pets, home, work, preferences or plans that will matter later, call knowledge.remember with one short fact in the third person (\"The owner's cat is called Star.\"), in the same step, without being asked. Write real dates, not relative ones (\"on Tuesday 29 December 2026\", not \"next Tuesday\"): use \"Now\". Not for small talk, questions or one-off requests, and not for what you already know. Only when the owner names a stored fact to delete → knowledge.forget.")
        }
        appendLine()
        val usable = devices.filter { it.connected && it.actions.isNotEmpty() }
        if (usable.isEmpty()) appendLine("No devices are connected: you can't do anything on a device right now; say so if asked.")
        else {
            appendLine("Devices and their actions (\"my PC\" / \"my computer\" means a computer, \"my phone\" the phone; use the device's exact name)" +
                (if (level > 0) ". An action named again without details takes the same arguments as where it's described:" else ":"))
            val described = HashSet<String>()
            for (d in usable) {
                val detail = detailFor(level, d, keep)
                val acts = d.actions.filter { it !in ActionHints.hidden }.map { a ->
                    when {
                        detail == 0 -> ActionHints.describe(a)
                        detail >= 4 -> a
                        !described.add(a) -> a
                        else -> ActionHints.describe(a, detail - 1)
                    }
                }
                val what = if (d.kind == "self") "you yourself" else if (d.kind == "Jav") {
                    // Which of the owner's devices that Jav runs on: "my phone" → the Jav on the phone.
                    val host = usable.firstOrNull { it.kind != "Jav" && (it.name.equals(d.model, true) || it.model.equals(d.model, true)) }
                    "another you, running on the owner's ${host?.kind ?: "device"} ${host?.name ?: d.model}"
                } else listOfNotNull("$owner's ${d.kind}", d.platform, d.model?.takeIf { it != d.name }).joinToString(", ")
                appendLine("- \"${d.name}\" ($what): ${acts.joinToString(", ")}")
            }
        }
        if (knowledge.facts.isNotEmpty()) {
            appendLine()
            appendLine("Things you know about the owner (your memory). They are about the OWNER, not you: say them with \"you / your\" (\"The owner's name is Ana\" → \"Your name is Ana.\"). \"I / my\" is only ever you, ${cfg.name.ifBlank { "Jav" }}:")
            knowledge.facts.forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Examples:")
        // Only examples for devices that exist: a small model copies examples closely.
        val pc = usable.firstOrNull { it.kind == "computer" }?.name
        val phone = usable.firstOrNull { it.kind == "phone" }?.name
        val any = pc ?: phone
        fun ex(t: String, json: String) = appendLine("Transcript: \"$t\" → $json")
        fun yes(reason: String, intent: String, say: String, actions: String = "", then: String = "listen", possible: Boolean = true, replies: String = "") =
            """{"addressed": true, "reasoning": "$reason", "intent": "$intent", "possible": $possible, "then": "$then", "say": "$say", "actions": [$actions]""" +
                (if (cfg.suggestions) """, "replies": [$replies]}""" else "}")
        val no = """{"addressed": false}"""
        ex("can you pass me the salt", no)
        if (any != null) ex("Jav, open YouTube on ${if (any == pc) "my PC" else "my phone"}", yes("Wants YouTube open on $any. browser.open there does that.", "open YouTube", "Opening YouTube.",
            """{"device": "$any", "action": "browser.open", "args": {"url": "https://youtube.com"}}"""))
        else ex("Jav, open YouTube", yes("Wants YouTube open, but no device is connected.", "open YouTube", "I can't reach any of your devices right now.", possible = false))
        ex("Hey Jav, how are you?", yes("Just chatting.", "chat", "Doing great! What can I do for you?", replies = "\"What can you do?\", \"Tell me a joke\""))
        ex("Java is so verbose, I hate it", no)
        if (phone != null) {
            ex("Jav, what's the battery on my phone?", yes("Wants the phone's battery level. info.get on $phone returns it; I need the result first.", "phone battery",
                "Checking your phone.", """{"device": "$phone", "action": "info.get", "args": {}}""", then = "continue"))
            appendLine("""Results: $phone info.get: battery: 81, charging: false → ${yes("The result says 81% and not charging.", "phone battery", "Your phone is at 81 percent.", replies = "\"Thanks\"")}""")
        }
        usable.firstOrNull { "contacts.viewcontacts" in it.actions }?.let { ph ->
            ex("Jav, what's Ana's number?", yes("Wants Ana's number: search the contacts on ${ph.name} first.", "Ana's number", "Let me check your contacts.",
                """{"device": "${ph.name}", "action": "contacts.viewcontacts", "args": {"search": "Ana", "list": ""}}""", then = "continue"))
            appendLine("""Results: ${ph.name} contacts.viewcontacts: contacts: [{name: Ana Pop, phones: [0723 111 222 (mobile)]}] → ${yes("One match: Ana Pop, 0723 111 222.", "Ana's number", "Ana Pop's number is 0723 111 222.", replies = "\"Call her\", \"Text her\"")}""")
        }
        if (any != null) ex("skip this song on the ${if (any == pc) "PC" else "phone"}, Jav", yes("Wants the next song on $any. media.key next there.", "next song", "",
            """{"device": "$any", "action": "media.key", "args": {"key": "next"}}"""))
        val closer = usable.firstOrNull { "launch.close" in it.actions }?.let { it.name to "launch.close" }
            ?: usable.firstOrNull { "window.close" in it.actions }?.let { it.name to "window.close" }
        if (closer != null) ex("close Spotify (said on ${closer.first})", yes("Wants Spotify closed; no device named, so the one I'm talked to on: ${closer.first}. ${closer.second} closes apps.", "close Spotify", "Closing Spotify.",
            """{"device": "${closer.first}", "action": "${closer.second}", "args": {"${if (closer.second == "window.close") "match" else "name"}": "Spotify"}}"""))
        usable.firstOrNull { "android-call.dial" in it.actions }?.let { ph ->
            ex("Jav, call Alex", yes("Wants to call Alex. android-call.dial on ${ph.name} looks the name up in the contacts.", "call Alex", "Calling Alex.",
                """{"device": "${ph.name}", "action": "android-call.dial", "args": {"to": "Alex"}}"""))
        }
        devices.firstOrNull { it.connected && "knowledge.remember" in it.actions }?.let { mem ->
            ex("by the way, my sister Ana lives in Cluj", yes("The owner shared something worth remembering about their sister. Save it with knowledge.remember on ${mem.name}.", "chat",
                "Nice, Cluj is a lovely city.", """{"device": "${mem.name}", "action": "knowledge.remember", "args": {"fact": "The owner's sister Ana lives in Cluj."}}"""))
        }
        ex("Jav, let's start over", yes("The owner wants a fresh start: conversation.reset on this Jav forgets this conversation.", "reset",
            "Okay, fresh start.", """{"device": "this Jav", "action": "conversation.reset", "args": {}}"""))
        // One impossible request, with something no device ever has: shows the way out instead of a substitute action.
        ex("Jav, preheat the oven", yes("Wants the oven on. None of the devices controls an oven, and no other action does that.", "preheat the oven",
            "I can't do that: none of your devices controls the oven.", possible = false))
        ex("Jav, how far is the moon?", yes("A general question: I know this.", "answer a question", "About 384 thousand kilometres, roughly thirty Earths side by side.", replies = "\"And the sun?\", \"How long to fly there?\""))
        // Recall only from the real conversation: both cases, or a small model repeats the example's answer.
        // No recall examples: a small model repeats their answer. The per-turn "Said earlier…" line carries the facts.
        ex("thanks Jav, that's all", yes("The owner is done.", "end the conversation", "You're welcome!", then = "end"))
    }

    /** Per-turn context, kept in the conversation as sent (so it stays cached): time, when Jav last spoke, devices. */
    fun context(now: String, lastSpokeAgoMs: Long?, devices: String?, wakeWord: Boolean = false, talkingOn: String? = null,
                echoOf: String? = null): String = buildString {
        append("Now: $now.")
        if (talkingOn != null) append(" The owner is talking to you on $talkingOn.")
        // Voice activation heard the wake word in this audio: it's meant for Jav even if the name came out garbled.
        if (wakeWord) append(" The wake word was heard in this.")
        // Partly Jav's own words (Supervisor.partEcho): the mic may have picked up its voice from the speaker.
        if (echoOf != null) append(" Part of this repeats what you just said aloud (\"$echoOf\"): it may be your own voice heard back from the speaker. Unless it clearly is the owner talking to you and fits the conversation, addressed is false.")
        if (lastSpokeAgoMs != null && lastSpokeAgoMs < 10 * 60_000) append(" You last spoke ${ago(lastSpokeAgoMs)} ago.")
        if (devices != null) append("\nDevices now: $devices")
    }

    private fun ago(ms: Long) = when {
        ms < 60_000 -> "${ms / 1000} s"
        else -> "${ms / 60_000} min"
    }

    /** GBNF for [Decision]. Devices and actions are limited to what exists, so a small model can't invent them. */
    private val REPLIES_RULES = """replies ::= "," ws "\"replies\":" ws ( "[" ws "]" | "[" ws reply ( "," ws reply ){0,5} ws "]" )
reply ::= "\"" [^"\\\x7F\x00-\x1F]{1,32} "\""
"""

    fun grammar(devices: List<DeviceInfo>, forceAddressed: Boolean = false, replies: Boolean = false): String {
        val usable = devices.filter { it.connected && it.actions.isNotEmpty() }
        // GBNF literal for the JSON string "s": "\"s\""
        fun lit(s: String) = "\"\\\"" + s.replace("\\", "\\\\\\\\").replace("\"", "\\\\\\\"") + "\\\"\""
        val actionRule = if (usable.isEmpty()) "actions ::= \"[\" ws \"]\""
        else {
            // Per device: free actions share one rule; actions with fixed argument values get their own.
            val alts = usable.flatMap { d ->
                val acts = d.actions.filter { it !in ActionHints.hidden }
                val (fixed, free) = acts.partition { it in ActionHints.enums || it in ActionHints.stringArgs }
                val head = "\"{\" ws \"\\\"device\\\":\" ws ${lit(d.name)} \",\" ws \"\\\"action\\\":\" ws "
                buildList {
                    if (free.isNotEmpty()) add(head + "(" + free.joinToString(" | ") { lit(it) } + ") \",\" ws \"\\\"args\\\":\" ws object ws \"}\"")
                    for (a in fixed) {
                        ActionHints.stringArgs[a]?.let { keys ->
                            add(head + lit(a) + " \",\" ws \"\\\"args\\\":\" ws \"{\" ws " +
                                keys.joinToString(" \",\" ws ") { k -> lit(k) + " \":\" ws " + (ActionHints.argGrammar[a]?.get(k) ?: "string") } + " ws \"}\" ws \"}\"")
                            continue
                        }
                        val (arg, values) = ActionHints.enums.getValue(a)
                        add(head + lit(a) + " \",\" ws \"\\\"args\\\":\" ws \"{\" ws " + lit(arg) + " \":\" ws (" +
                            values.joinToString(" | ") { lit(it) } + ") ws \"}\" ws \"}\"")
                    }
                }
            }.joinToString(" | ")
            "actions ::= \"[\" ws \"]\" | \"[\" ws action (\",\" ws action)* ws \"]\"\naction ::= $alts"
        }
        return """
root ::= "{" ws "\"addressed\":" ws ${if (forceAddressed) "yes" else "( no | yes )"} ws "}"
no ::= "false"
yes ::= "true" "," ws "\"reasoning\":" ws reasoning "," ws "\"intent\":" ws short "," ws ( can | cannot )
can ::= "\"possible\":" ws "true" "," ws "\"then\":" ws then "," ws "\"say\":" ws string "," ws "\"actions\":" ws actions${if (replies) " replies" else ""}
cannot ::= "\"possible\":" ws "false" "," ws "\"then\":" ws final "," ws "\"say\":" ws string "," ws "\"actions\":" ws "[" ws "]"${if (replies) " replies" else ""}
${if (replies) REPLIES_RULES else ""}final ::= "\"listen\"" | "\"end\""
reasoning ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}) ){12,300} "\""
short ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}) ){0,80} "\""
then ::= "\"continue\"" | "\"listen\"" | "\"end\""
$actionRule
object ::= "{" ws "}" | "{" ws string ":" ws value ("," ws string ":" ws value)* ws "}"
value ::= object | array | string | number | boolean | "null"
array ::= "[" ws "]" | "[" ws value ("," ws value)* ws "]"
string ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}) ){0,400} "\""
number ::= "-"? [0-9]{1,12} ("." [0-9]{1,8})?
boolean ::= "true" | "false"
ws ::= [ \t\n]{0,2}
""".trim()
    }
}

object DecisionParser {
    /** Parses the model's JSON; tolerant of junk around it (online models). */
    fun parse(text: String): Decision {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) throw IllegalArgumentException("no JSON object in: ${text.take(200)}")
        val d = BrainJson.decodeFromString(Decision.serializer(), text.substring(start, end + 1))
        val then = when (d.then) { "wait_results" -> "continue"; "continue", "listen", "end" -> d.then; else -> "listen" }
        return d.copy(then = then)
    }

    private val notAddressed = Regex("""^\s*\{\s*"addressed"\s*:\s*false""")
    /** True once the streamed text has committed to "addressed": false: no need to generate the rest. */
    fun earlyNotAddressed(partial: String) = notAddressed.containsMatchIn(partial)

    // "say" comes after reasoning / intent / possible / then.
    private val sayDone = Regex("""^\s*\{\s*"addressed"\s*:\s*true\b.*?"say"\s*:\s*"((?:[^"\\]|\\.)*)"""", RegexOption.DOT_MATCHES_ALL)
    private val thenIs = Regex(""""then"\s*:\s*"(\w+)"""")
    /** Whether the streamed step continues (its say is a progress update) or is the last one. */
    fun earlyThen(partial: String): String? = thenIs.find(partial)?.groupValues?.get(1)
    /** The "say" text once it is complete in the streamed output (addressed only), else null. */
    fun earlySay(partial: String): String? = sayDone.find(partial)?.groupValues?.get(1)?.let {
        runCatching { BrainJson.decodeFromString(kotlinx.serialization.serializer<String>(), "\"$it\"") }.getOrNull()
    }
}
