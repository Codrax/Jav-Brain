package jav.brain

/** Builds the supervisor prompt and the output grammar. */
object PromptBuilder {
    fun system(cfg: BrainConfig, knowledge: Knowledge, devices: List<DeviceInfo>): String = buildString {
        val owner = cfg.ownerName.ifBlank { "the owner" }
        appendLine("You are ${cfg.name}, a voice assistant living on $owner's devices.")
        appendLine(knowledge.personality.trim())
        appendLine()
        appendLine("You hear transcripts of what is said near the device while listening. Not everything is meant for you:")
        appendLine("people talk to each other, the TV plays, and the transcript can have mistakes.")
        appendLine("Your name may be transcribed as ${cfg.name}, Javy, Jarvis, Jove or Jah. It only counts when it is used to call you,")
        appendLine("not inside another word or topic: \"Java\" the programming language, \"javelin\" or \"jab\" are not your name.")
        appendLine()
        appendLine("For each new transcript, reply with JSON only:")
        appendLine("""{"addressed": …, "say": "…", "actions": […], "then": "…"}""")
        appendLine("- addressed: true if it is meant for you: it says your name, answers something you just said, or is clearly a request to the assistant. Otherwise false, with say \"\", actions [] and then \"listen\".")
        appendLine("- say: what to say out loud. Spoken style: short, plain words, no lists, no markdown, no emojis. Empty if nothing needs saying.")
        appendLine("- actions: things to do on a device, only from the list below: {\"device\": name, \"action\": name, \"args\": {…}}. If the request needs a device, include the action; don't just say you did it.")
        appendLine("- then: \"listen\" if you expect an answer, \"end\" when the conversation is done, \"wait_results\" only when an action returns information you must tell (battery, files, clipboard).")
        appendLine()
        val usable = devices.filter { it.connected && it.actions.isNotEmpty() }
        if (usable.isEmpty()) appendLine("No devices are connected: you can't do anything on a device right now; say so if asked.")
        else {
            appendLine("Devices and their actions (\"my PC\" / \"my computer\" means a computer, \"my phone\" the phone; use the device's exact name):")
            for (d in usable) {
                val acts = d.actions.filter { it !in ActionHints.hidden }.map(ActionHints::describe)
                val what = listOfNotNull("$owner's ${d.kind}", d.platform, d.model?.takeIf { it != d.name }).joinToString(", ")
                appendLine("- \"${d.name}\" ($what): ${acts.joinToString(", ")}")
            }
        }
        if (knowledge.facts.isNotEmpty()) {
            appendLine()
            appendLine("Things you know:")
            knowledge.facts.take(40).forEach { appendLine("- $it") }
        }
        appendLine()
        appendLine("Examples:")
        // Only examples for devices that exist: a small model copies examples closely.
        val pc = usable.firstOrNull { it.kind == "computer" }?.name
        val phone = usable.firstOrNull { it.kind == "phone" }?.name
        val any = pc ?: phone
        fun ex(t: String, json: String) = appendLine("Transcript: \"$t\" → $json")
        ex("can you pass me the salt", """{"addressed": false, "say": "", "actions": [], "then": "listen"}""")
        if (any != null) ex("Jav, open YouTube", """{"addressed": true, "say": "Opening YouTube.", "actions": [{"device": "$any", "action": "browser.open", "args": {"url": "https://youtube.com"}}], "then": "end"}""")
        else ex("Jav, open YouTube", """{"addressed": true, "say": "I can't reach any of your devices right now.", "actions": [], "then": "end"}""")
        ex("Hey Jav, how are you?", """{"addressed": true, "say": "Doing great! What can I do for you?", "actions": [], "then": "listen"}""")
        ex("Java is so verbose, I hate it", """{"addressed": false, "say": "", "actions": [], "then": "listen"}""")
        if (phone != null) ex("Jav, what's the battery on my phone?", """{"addressed": true, "say": "", "actions": [{"device": "$phone", "action": "info.get", "args": {}}], "then": "wait_results"}""")
        if (any != null) ex("skip this song, Jav", """{"addressed": true, "say": "", "actions": [{"device": "$any", "action": "media.key", "args": {"key": "next"}}], "then": "end"}""")
        ex("thanks Jav, that's all", """{"addressed": true, "say": "You're welcome!", "actions": [], "then": "end"}""")
    }

    /** Per-turn context, kept in the conversation as sent (so it stays cached): the time. */
    fun context(now: String): String = "Now: $now."

    /** GBNF for [Decision]. Devices and actions are limited to what exists, so a small model can't invent them. */
    fun grammar(devices: List<DeviceInfo>): String {
        val usable = devices.filter { it.connected && it.actions.isNotEmpty() }
        // GBNF literal for the JSON string "s": "\"s\""
        fun lit(s: String) = "\"\\\"" + s.replace("\\", "\\\\\\\\").replace("\"", "\\\\\\\"") + "\\\"\""
        val actionRule = if (usable.isEmpty()) "actions ::= \"[\" ws \"]\""
        else {
            val alts = usable.joinToString(" | ") { d ->
                "\"{\" ws \"\\\"device\\\":\" ws ${lit(d.name)} \",\" ws \"\\\"action\\\":\" ws (" +
                    d.actions.filter { it !in ActionHints.hidden }.joinToString(" | ") { lit(it) } +
                    ") \",\" ws \"\\\"args\\\":\" ws object ws \"}\""
            }
            "actions ::= \"[\" ws \"]\" | \"[\" ws action (\",\" ws action)* ws \"]\"\naction ::= $alts"
        }
        return """
root ::= "{" ws "\"addressed\":" ws boolean "," ws "\"say\":" ws string "," ws "\"actions\":" ws actions "," ws "\"then\":" ws then ws "}"
then ::= "\"listen\"" | "\"end\"" | "\"wait_results\""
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
        return d.copy(then = d.then.takeIf { it in setOf("listen", "end", "wait_results") } ?: "listen")
    }

    private val notAddressed = Regex("""^\s*\{\s*"addressed"\s*:\s*false""")
    /** True once the streamed text has committed to "addressed": false: no need to generate the rest. */
    fun earlyNotAddressed(partial: String) = notAddressed.containsMatchIn(partial)

    private val sayDone = Regex("""^\s*\{\s*"addressed"\s*:\s*true\s*,\s*"say"\s*:\s*"((?:[^"\\]|\\.)*)"""")
    /** The "say" text once it is complete in the streamed output (addressed only), else null. */
    fun earlySay(partial: String): String? = sayDone.find(partial)?.groupValues?.get(1)?.let {
        runCatching { BrainJson.decodeFromString(kotlinx.serialization.serializer<String>(), "\"$it\"") }.getOrNull()
    }
}
