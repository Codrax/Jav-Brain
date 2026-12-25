package jav.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Where the knowledge summary is kept between runs (desktop: a file next to the config, Android: app storage). */
interface DigestCache {
    fun load(): Pair<String, List<String>>?
    fun save(hash: String, lines: List<String>)
}

object NoDigestCache : DigestCache {
    override fun load(): Pair<String, List<String>>? = null
    override fun save(hash: String, lines: List<String>) {}
}

/**
 * The facts as they go into the system prompt. While they fit their share of the context they go in as they are;
 * beyond that the model compresses them once, and the summary is kept against the knowledge hash: it's made again
 * only when a fetch brings a new hash, never per prompt. Until it's ready, the newest facts that fit are used.
 */
class KnowledgeDigest(
    private val llm: () -> Llm,
    /** Tokens the facts may take in the system prompt. */
    private val budgetTokens: () -> Int,
    private val cache: DigestCache,
    private val scope: CoroutineScope,
    private val log: (LogLevel, String) -> Unit,
) {
    @Volatile private var digest: Pair<String, List<String>>? = runCatching { cache.load() }.getOrNull()
    @Volatile private var working: String? = null

    /** Lines for the prompt, for this version of the knowledge. */
    fun linesFor(k: Knowledge): List<String> {
        if (k.facts.isEmpty() || ConversationMemory.estimate(k.facts.joinToString("\n")) <= budgetTokens()) return k.facts
        digest?.takeIf { it.first == k.hash }?.let { return it.second }
        if (working != k.hash) {
            working = k.hash
            scope.launch { summarize(k) }
        }
        // Meanwhile: the newest facts that fit.
        val out = ArrayList<String>()
        var used = 0
        for (f in k.facts.asReversed()) {
            used += ConversationMemory.estimate(f) + 2
            if (used > budgetTokens()) break
            out.add(0, f)
        }
        return out
    }

    private suspend fun summarize(k: Knowledge) {
        val budget = budgetTokens()
        log(LogLevel.INFO, "knowledge ${k.hash.take(10)}: ${k.facts.size} facts don't fit, summarizing them once")
        val prompt = Prompt(
            "You compress notes about a person for an assistant's memory. Rewrite the notes as short lines, one per line, " +
                "each starting with \"- \". Merge duplicates and related notes. Keep every name, number, date, place and " +
                "preference. Drop nothing that could matter later. Use at most about ${budget * 3} characters in total.",
            listOf(Msg("user", "Notes:\n" + k.facts.joinToString("\n") { "- $it" })),
        )
        val r = llm().complete(prompt, null, budget + 50, 0f) { true }
        val lines = r.text.lines().map { it.trim() }.filter { it.startsWith("- ") }.map { it.removePrefix("- ").trim() }.filter { it.isNotEmpty() }
        if (r.error != null || lines.isEmpty()) {
            log(LogLevel.WARN, "knowledge summary failed: ${r.error ?: "empty"}; using the newest facts")
            working = null
            return
        }
        digest = k.hash to lines
        runCatching { cache.save(k.hash, lines) }
        log(LogLevel.INFO, "knowledge ${k.hash.take(10)}: ${k.facts.size} facts → ${lines.size} lines (${r.genMs} ms)")
    }
}
