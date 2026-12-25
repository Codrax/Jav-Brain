package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Any OpenAI-compatible chat server: Ollama (http://host:11434/v1), LM Studio, llama-server, or an online API.
 * JSON mode instead of a grammar; the parser tolerates extra text.
 */
class OpenAiLlm(private val cfg: ModelConfig, private val clock: () -> Long) : Llm {
    private val http = HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 120_000; connectTimeoutMillis = 5_000 }; expectSuccess = false }
    override val name = "${cfg.name} @ ${cfg.url}"
    override val ready = cfg.url.isNotBlank() && cfg.name.isNotBlank()

    override suspend fun complete(prompt: Prompt, grammar: String?, maxTokens: Int, temperature: Float, onText: (String) -> Boolean): LlmResult {
        val t0 = clock()
        val body = buildJsonObject {
            put("model", JsonPrimitive(cfg.name))
            put("messages", JsonArray((listOf(Msg("system", prompt.system)) + prompt.messages).map {
                buildJsonObject { put("role", JsonPrimitive(it.role)); put("content", JsonPrimitive(it.content)) }
            }))
            put("max_tokens", JsonPrimitive(maxTokens))
            put("temperature", JsonPrimitive(temperature))
            if (grammar != null) put("response_format", buildJsonObject { put("type", JsonPrimitive("json_object")) })
        }
        return try {
            val res = http.post(cfg.url.trimEnd('/') + "/chat/completions") {
                contentType(ContentType.Application.Json)
                if (cfg.apiKey.isNotBlank()) header("Authorization", "Bearer ${cfg.apiKey}")
                setBody(body.toString())
            }
            val text = res.bodyAsText()
            if (!res.status.isSuccess()) return LlmResult("", error = "${res.status}: ${text.take(300)}")
            val o = BrainJson.parseToJsonElement(text).jsonObject
            val content = o["choices"]!!.jsonArray[0].jsonObject["message"]!!.jsonObject["content"]!!.jsonPrimitive.content
            val usage = o["usage"] as? JsonObject
            onText(content)
            LlmResult(content, usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull ?: 0, 0,
                usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull ?: 0, clock() - t0)
        } catch (e: Exception) {
            LlmResult("", error = e.message ?: e::class.simpleName)
        }
    }

    override fun close() = http.close()
}
