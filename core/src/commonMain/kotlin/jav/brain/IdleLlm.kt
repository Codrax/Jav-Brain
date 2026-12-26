package jav.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Frees the model after [idleMs] without use and loads it again on the next request (owner: an option to unload
 * after inactivity; it frees RAM, the next request waits for the reload). [idleMs] 0 = never unload.
 */
class IdleLlm(private val open: () -> Llm, @Volatile var idleMs: Long, private val clock: () -> Long) : Llm {
    private val lock = Mutex()
    @Volatile private var inner: Llm? = null
    @Volatile private var lastUse = clock()
    @Volatile private var lastName = ""
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    init {
        scope.launch {
            while (true) {
                delay(15_000)
                val l = inner ?: continue
                if (idleMs > 0 && clock() - lastUse > idleMs) lock.withLock {
                    if (inner === l && clock() - lastUse > idleMs) { inner = null; l.close() }
                }
            }
        }
    }

    /** The loaded model, loading it first if it was freed. */
    private suspend fun get(): Llm = lock.withLock {
        lastUse = clock()
        inner ?: open().also { inner = it; lastName = it.name }
    }

    val loaded get() = inner != null
    override val name get() = inner?.name ?: if (lastName.isBlank()) "not loaded" else "$lastName (unloaded while idle)"
    override val ready get() = inner?.ready ?: true
    override val canSee get() = inner?.canSee ?: false

    override suspend fun warm(system: String) = get().warm(system)
    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
        val r = get().complete(prompt, grammar, maxTokens, temperature, onText)
        lastUse = clock()
        return r
    }
    override suspend fun see(image: ByteArray, question: String): String = get().see(image, question).also { lastUse = clock() }

    /** Loads now (startup), so the first request doesn't wait. */
    suspend fun load() { get() }

    override fun close() { inner?.close(); inner = null }
}
