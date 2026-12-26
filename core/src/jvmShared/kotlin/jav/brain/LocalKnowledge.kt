package jav.brain

import java.io.File
import java.security.MessageDigest

/**
 * Memory and personality on this device alone (owner: "if no proxy server is defined, Javy should still be able to use
 * memory, just local only. Same for personality"). The knowledge server's files, here: `personality.txt` and `facts.txt`
 * (one fact per line, "# …" lines are comments) in [dir], hand-editable. The brain reads it like the synced copy and
 * offers knowledge.remember / forget on "this Jav"; Javy's Customize page edits it when there's no knowledge server.
 */
class LocalKnowledge(private val dir: File, private val fallback: Knowledge) : WritableKnowledge {
    private val personalityFile = File(dir, "personality.txt")
    private val factsFile = File(dir, "facts.txt")
    @Volatile private var have: Knowledge = fallback
    private var stamp = -1L

    init {
        dir.mkdirs()
        if (!personalityFile.isFile) personalityFile.writeText(fallback.personality.trim() + "\n")
        if (!factsFile.isFile) factsFile.writeText(HEADER)
        reload()
    }

    override val description get() = "on this device (${have.facts.size} facts)"

    override suspend fun current(): Knowledge = synchronized(this) { reloadIfChanged(); have }

    /** The knowledge as it is now (the Customize page). */
    override fun snapshot(): Knowledge = synchronized(this) { reloadIfChanged(); have }

    private fun reloadIfChanged() { if (maxOf(personalityFile.lastModified(), factsFile.lastModified()) != stamp) reload() }

    private fun reload() {
        stamp = maxOf(personalityFile.lastModified(), factsFile.lastModified())
        val p = runCatching { personalityFile.readText().trim() }.getOrDefault("").ifBlank { fallback.personality }
        val f = runCatching { factsFile.readLines() }.getOrDefault(emptyList()).map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        have = Knowledge(hashOf(p, f), p, f, stamp, source = "local")
    }

    /** Adds a fact (false: it was there already). */
    override fun remember(fact: String): Boolean = synchronized(this) {
        val f = fact.trim().replace(Regex("\\s+"), " ").removeSuffix(".").plus(".")
        require(f.length in 3..300) { "a fact is 3–300 characters" }
        reloadIfChanged()
        if (have.facts.any { it.equals(f, ignoreCase = true) }) return false
        val text = factsFile.readText()
        factsFile.appendText((if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + f + "\n")
        reload(); true
    }

    /** Removes every fact containing [text]; the removed ones. */
    override fun forget(text: String): List<String> = synchronized(this) {
        val t = text.trim().removeSuffix(".")
        require(t.length >= 2) { "say what to forget" }
        val lines = factsFile.readLines()
        val removed = lines.filter { !it.trim().startsWith("#") && it.contains(t, ignoreCase = true) }
        if (removed.isNotEmpty()) { factsFile.writeText(lines.filter { it !in removed }.joinToString("\n", postfix = "\n")); reload() }
        removed.map { it.trim() }
    }

    /** The Customize page saves both at once; comments in facts.txt stay. */
    override fun set(personality: String?, facts: List<String>?): Unit = synchronized(this) {
        personality?.let { require(it.isNotBlank()) { "empty personality" }; personalityFile.writeText(it.trim() + "\n") }
        facts?.let { list ->
            val comments = factsFile.readLines().filter { it.trim().startsWith("#") }
            val clean = list.map { it.trim().replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() && !it.startsWith("#") }.distinct()
            factsFile.writeText((comments + clean).joinToString("\n", postfix = "\n"))
        }
        reload()
    }

    companion object {
        fun hashOf(personality: String, facts: List<String>): String {
            val d = MessageDigest.getInstance("SHA-256").digest((personality + "\n\u0000\n" + facts.joinToString("\n")).toByteArray())
            return d.take(12).joinToString("") { "%02x".format(it) }
        }
        private const val HEADER = "# Things Jav knows about the owner, one per line (this device only: no proxy set).\n# Lines starting with # are ignored.\n"
    }
}
