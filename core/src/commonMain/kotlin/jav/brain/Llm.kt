package jav.brain

/** A chat message. role: system | user | assistant */
data class Msg(val role: String, val content: String)

/**
 * What the model sees: a [system] part that rarely changes (persona, rules, devices, examples: cached by the local backend)
 * and the [messages] of this conversation.
 */
data class Prompt(val system: String, val messages: List<Msg>)

data class LlmResult(
    val text: String,
    val promptTokens: Int = 0,
    val promptMs: Long = 0,
    val genTokens: Int = 0,
    val genMs: Long = 0,
    /** Stopped early by the caller (e.g. "addressed": false). */
    val stopped: Boolean = false,
    val error: String? = null,
    /** How much of the prompt was reused (local models). */
    val cache: String? = null,
)

interface Llm : AutoCloseable {
    /** Evaluate (and cache) a system prompt ahead of time. */
    suspend fun warm(system: String) {}
    /** [text]'s length in this model's tokens, or -1 when it can't tell (not loaded, a remote model): then it's estimated. */
    suspend fun countTokens(text: String): Int = -1
    val name: String
    val ready: Boolean

    /**
     * Generates the reply to [prompt]. [grammar]: GBNF the output must follow (local backends; others get JSON mode).
     * [onText] gets the text so far after every token; return false to stop.
     */
    suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean = { true }): LlmResult

    /** Can [see] answer questions about images right now (the vision file is there)? */
    val canSee: Boolean get() = false
    /** Answers [question] about an image (PNG/JPEG bytes). Throws when it can't. */
    suspend fun see(image: ByteArray, question: String): String = throw IllegalStateException("this model can't see images")

    override fun close() {}
}

class MissingLlm(private val why: String) : Llm {
    override val name = "no model ($why)"
    override val ready = false
    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean) =
        LlmResult("", error = why)
}

/** ChatML (Qwen) with thinking off. */
object ChatMl {
    fun system(system: String) = "<|im_start|>system\n$system<|im_end|>\n"
    fun turns(messages: List<Msg>) = buildString {
        // Past assistant turns get the same empty think block as the live one: the text then matches what was
        // already evaluated, so the native cache can skip it.
        for (m in messages) append("<|im_start|>${m.role}\n${if (m.role == "assistant") THINK_OFF else ""}${m.content}<|im_end|>\n")
        append("<|im_start|>assistant\n$THINK_OFF")
    }
    private const val THINK_OFF = "<think>\n\n</think>\n\n"
}
