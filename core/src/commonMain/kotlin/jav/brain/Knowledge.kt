package jav.brain

import kotlinx.serialization.Serializable

/**
 * Personality + facts the brain considers on every prompt. Comes from the knowledge & personality sync server
 * through the proxy; [hash] identifies the version so the brain only downloads changes.
 */
@Serializable
data class Knowledge(
    val hash: String = "",
    /** Who the assistant is and how it talks. Goes into the cached part of the prompt. */
    val personality: String = "",
    /** Things to remember about the owner, their devices and their life. */
    val facts: List<String> = emptyList(),
    val updatedAt: Long = 0,
    /** Where it came from: builtin | proxy | cache */
    val source: String = "builtin",
)

object DefaultKnowledge {
    fun of(cfg: BrainConfig) = Knowledge(
        personality = "You are friendly, quick and to the point. You speak casually, in short sentences, like a helpful " +
            "friend. You never lecture. When you did something, say so in a few words.",
        source = "builtin",
    )
}

/** Where knowledge comes from. The proxy implementation lives with the CAP client. */
interface KnowledgeSource {
    /** The current knowledge. Cheap when nothing changed (hash check). Never throws: falls back to what it has. */
    suspend fun current(): Knowledge
    val description: String
}

/** Knowledge kept on this device (no proxy): the brain remembers and forgets in it itself, as "this Jav". */
interface WritableKnowledge : KnowledgeSource {
    fun snapshot(): Knowledge
    fun remember(fact: String): Boolean
    fun forget(text: String): List<String>
    fun set(personality: String?, facts: List<String>?)
}

class StaticKnowledge(private val k: Knowledge) : KnowledgeSource {
    override suspend fun current() = k
    override val description = "built-in personality"
}
