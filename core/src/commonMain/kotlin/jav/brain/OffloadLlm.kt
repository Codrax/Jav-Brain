package jav.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Proxy Offload (owner): this Jav's model calls run on another Jav, through the proxy (that Jav's `ai.complete`).
 * Everything else stays here: hearing, deciding, device actions, the voice. [targets]: the Javs to use (proxy uuids,
 * toggled in Settings; empty = any online Jav), the first online one wins. [local]: this device's own model, used while
 * none of them is online ("If available"); null = always offload ("Enabled"). The other Jav's own prompt cache is
 * evicted by our prompts, so its next own turn reads its system prompt again.
 */
class OffloadLlm(
    private val gateway: () -> DeviceGateway?,
    private val targets: () -> List<String>,
    val local: Llm?,
    private val clock: () -> Long,
) : Llm {
    @Volatile private var label = ""
    @Volatile private var picked: DeviceInfo? = null
    @Volatile private var pickedAt = 0L
    override val name get() = picked?.let { "offloaded to ${it.name.removePrefix("Jav on ")}" } ?: local?.name?.let { "$it (no Jav to offload to online)" } ?: "offload: no Jav online"
    override val ready get() = true
    override suspend fun warm(system: String) { local?.warm(system) }
    override val canSee get() = local?.canSee == true
    override suspend fun see(image: ByteArray, question: String) = local?.see(image, question) ?: throw IllegalStateException("this model can't see images")
    override fun close() { local?.close() }

    /** The first online Jav among [targets] (looked up again every 10 s, or after a failure), or null. */
    private suspend fun pick(g: DeviceGateway): DeviceInfo? {
        if (clock() - pickedAt < 10_000) return picked
        val want = targets()
        val javs = runCatching { g.devices() }.getOrDefault(emptyList()).filter { it.connected && "ai" in it.capabilities }
        picked = if (want.isEmpty()) javs.firstOrNull() else want.firstNotNullOfOrNull { w -> javs.firstOrNull { it.uuid.equals(w, true) || it.name.equals(w, true) } }
        pickedAt = clock()
        return picked
    }

    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
        val g = gateway()
        val dev = g?.let { pick(it) }
        if (g == null || dev == null) return local?.complete(prompt, grammar, maxTokens, temperature, onText)
            ?: LlmResult("", error = if (g == null) "no proxy: Proxy Offload needs one" else "no Jav to offload to is online")
        val args = buildJsonObject {
            put("system", prompt.system)
            put("messages", JsonArray(prompt.messages.map { m -> buildJsonObject { put("role", m.role); put("content", m.content) } }))
            if (grammar != null) put("grammar", grammar)
            put("maxTokens", maxTokens); put("temperature", temperature)
        }
        val t0 = clock()
        val r = runCatching { g.control(dev.uuid, "ai.complete", args, 120_000) }.getOrElse { ActionOutcome(dev.name, "ai.complete", false, error = it.message) }
        if (!r.ok) {
            pickedAt = 0   // look again next time
            // "If available": this device's model takes over when the other Jav fails.
            return local?.complete(prompt, grammar, maxTokens, temperature, onText) ?: LlmResult("", error = "${dev.name}: ${r.error}")
        }
        val d = r.data
        val text = (d?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        onText(text)
        fun n(k: String) = (d?.get(k) as? JsonPrimitive)?.longOrNull ?: 0L
        return LlmResult(text, n("promptTokens").toInt(), n("promptMs"), n("genTokens").toInt(), n("genMs"),
            cache = "offloaded to ${dev.name} (${clock() - t0} ms there and back)")
    }
}
