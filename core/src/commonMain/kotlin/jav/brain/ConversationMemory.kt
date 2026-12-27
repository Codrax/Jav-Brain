package jav.brain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/**
 * The conversation the model sees: recent exchanges word for word, older ones compressed to one line each
 * ("Owner: … → Jav: … (did: …)") in a summary message at the top. Compression happens in code, in batches (half
 * the exchanges at once), so the prompt prefix — and with it the native prompt cache — stays the same between
 * compressions. An exchange = a transcript message and everything after it until the next one (assistant steps,
 * "Results: …" messages).
 */
class ConversationMemory(private val maxExchanges: () -> Int) {
    private val recent = ArrayList<Msg>()
    private val earlier = ArrayList<String>()

    fun add(vararg m: Msg) {
        recent.addAll(m)
        if (exchanges().size > maxExchanges()) compactOldest()
    }

    fun clear() { recent.clear(); earlier.clear() }
    fun isEmpty() = recent.isEmpty() && earlier.isEmpty()
    val summaryLines: Int get() = earlier.size

    fun messages(): List<Msg> = buildList {
        if (earlier.isNotEmpty()) add(Msg("user", "Earlier in this conversation (summary, oldest first):\n" + earlier.joinToString("\n") { "- $it" }))
        addAll(recent)
    }

    fun estimate(): Int = estimate(messages())

    /** What the owner said in this conversation, oldest first: the summary's lines, then the recent transcripts. */
    fun ownerSaid(max: Int = 4): List<String> {
        val fromSummary = earlier.mapNotNull { Regex("""^Owner: "(.*?)"""").find(it)?.groupValues?.get(1) }
        val recentSaid = recent.filter { it.role == "user" && isTranscript(it.content) }.mapNotNull { transcript.find(it.content)?.groupValues?.get(1) }
        return (fromSummary + recentSaid).takeLast(max)
    }

    /** Shrinks until the messages fit [budgetTokens]. Returns false if even the latest exchange alone doesn't fit. */
    fun fit(budgetTokens: Int): Boolean {
        while (estimate() > budgetTokens) {
            when {
                exchanges().size > 1 -> compactOldest()
                earlier.isNotEmpty() -> repeat(maxOf(1, earlier.size / 2)) { earlier.removeAt(0) }
                else -> return false
            }
        }
        return true
    }

    /** Everything into the summary (the "prompt too long" safety net). */
    fun compactAll() {
        val ex = exchanges()
        ex.forEach { earlier += summarize(it) }
        recent.clear()
        while (earlier.size > 12) earlier.removeAt(0)
    }

    private fun compactOldest() {
        val ex = exchanges()
        val n = maxOf(1, ex.size / 2)
        ex.take(n).forEach { earlier += summarize(it) }
        val drop = ex.take(n).sumOf { it.size }
        repeat(drop) { recent.removeAt(0) }
        while (earlier.size > 24) earlier.removeAt(0)
    }

    private fun exchanges(): List<List<Msg>> {
        val out = ArrayList<MutableList<Msg>>()
        for (m in recent) {
            if (out.isEmpty() || (m.role == "user" && isTranscript(m.content))) out += mutableListOf(m) else out.last() += m
        }
        return out
    }

    companion object {
        private val transcript = Regex("""Transcript: "(.*)"\s*$""", RegexOption.DOT_MATCHES_ALL)

        fun isTranscript(content: String) = content.startsWith("Transcript:") || content.contains("\nTranscript: \"")

        /** ~3.2 characters a token for English + JSON, plus the chat template per message: errs on the safe side. */
        fun estimate(messages: List<Msg>): Int = messages.sumOf { (it.content.length / 3.2).toInt() + 6 }
        fun estimate(text: String): Int = (text.length / 3.2).toInt()

        fun summarize(ex: List<Msg>): String {
            val said = ex.firstOrNull()?.content?.let { transcript.find(it)?.groupValues?.get(1) } ?: ex.firstOrNull()?.content?.take(80).orEmpty()
            val says = ArrayList<String>()
            val did = ArrayList<String>()
            var addressed = true
            var failed = 0
            for (m in ex.drop(1)) {
                if (m.role == "assistant") {
                    val o = runCatching { BrainJson.parseToJsonElement(m.content).jsonObject }.getOrNull() ?: continue
                    if ((o["addressed"] as? JsonPrimitive)?.booleanOrNull == false) { addressed = false; continue }
                    (o["say"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }?.let { says += it }
                    runCatching { o["actions"]!!.jsonArray }.getOrNull()?.forEach { a ->
                        // Arguments may be lists or objects (owner's stuck PC Jav: filesystem.delete {paths: […]} broke every request).
                        val ao = a as? JsonObject ?: return@forEach
                        val args = (ao["args"] as? JsonObject)?.values?.joinToString(" ") { v -> (v as? JsonPrimitive)?.contentOrNull ?: v.toString() }.orEmpty()
                        did += "${(ao["device"] as? JsonPrimitive)?.contentOrNull} ${(ao["action"] as? JsonPrimitive)?.contentOrNull} $args".trim()
                    }
                } else if (m.content.startsWith("Results:")) failed += Regex("FAILED").findAll(m.content).count()
            }
            if (!addressed) return "Overheard (not for you): \"${said.take(80)}\""
            return buildString {
                append("Owner: \"${said.take(140)}\"")
                if (says.isNotEmpty()) append(" → Jav: \"${says.joinToString(" / ").take(160)}\"")
                if (did.isNotEmpty()) append(" (did: ${did.joinToString("; ").take(120)}${if (failed > 0) ", $failed failed" else ""})")
            }
        }
    }
}
