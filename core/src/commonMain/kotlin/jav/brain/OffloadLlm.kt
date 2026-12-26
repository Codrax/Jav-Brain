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
 * Everything else stays here: hearing, deciding, device actions, the voice. The other Jav's own prompt cache is
 * evicted by our prompts, so its next own turn reads its system prompt again.
 */
class OffloadLlm(private val gateway: () -> DeviceGateway?, private val target: String, private val clock: () -> Long) : Llm {
    @Volatile private var label = target.take(8)
    @Volatile private var uuid: String? = null
    override val name get() = "offloaded to $label"
    override val ready get() = target.isNotBlank()

    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
        val g = gateway() ?: return LlmResult("", error = "no proxy: Proxy Offload needs one")
        if (target.isBlank()) return LlmResult("", error = "no Jav chosen for Proxy Offload")
        val id = uuid ?: run {
            val d = runCatching { g.devices() }.getOrElse { return LlmResult("", error = "proxy: ${it.message}") }
                .firstOrNull { it.uuid.equals(target, true) || it.name.equals(target, true) }
                ?: return LlmResult("", error = "the Jav to offload to isn't on the proxy")
            label = d.name; uuid = d.uuid; d.uuid
        }
        val args = buildJsonObject {
            put("system", prompt.system)
            put("messages", JsonArray(prompt.messages.map { m -> buildJsonObject { put("role", m.role); put("content", m.content) } }))
            if (grammar != null) put("grammar", grammar)
            put("maxTokens", maxTokens); put("temperature", temperature)
        }
        val t0 = clock()
        val r = runCatching { g.control(id, "ai.complete", args, 120_000) }.getOrElse { return LlmResult("", error = "$label: ${it.message}") }
        if (!r.ok) { uuid = null; return LlmResult("", error = "$label: ${r.error}") }
        val d = r.data
        val text = (d?.get("text") as? JsonPrimitive)?.contentOrNull.orEmpty()
        onText(text)
        fun n(k: String) = (d?.get(k) as? JsonPrimitive)?.longOrNull ?: 0L
        return LlmResult(text, n("promptTokens").toInt(), n("promptMs"), n("genTokens").toInt(), n("genMs"),
            cache = "offloaded to $label (${clock() - t0} ms there and back)")
    }
}
