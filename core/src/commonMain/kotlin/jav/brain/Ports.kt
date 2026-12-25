package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.serialization.json.JsonObject

/** Devices and their actions (the proxy). */
interface DeviceGateway : AutoCloseable {
    suspend fun devices(): List<DeviceInfo>
    suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long = 30_000): ActionOutcome
    override fun close() {}
}

/** A message from another brain (another Jav instance), through the proxy. */
data class PeerMessage(val from: String, val fromName: String, val text: String)

/** Who answers a wake word several brains heard (the proxy's referee). */
data class WakeVerdict(val lead: Boolean, val winnerName: String, val claims: Int)

/** Other brains, through the proxy: presence, an inbox, and the wake referee. */
interface BrainNetwork {
    /** "I'm online": also lists the others. */
    suspend fun hello(): List<String>
    /** Waits up to [waitMs] for messages. */
    suspend fun inbox(waitMs: Long): List<PeerMessage>
    /** Heard the wake word with this confidence: answer, or stay quiet? Null if the proxy can't be asked. */
    suspend fun claim(score: Double): WakeVerdict?
}

/** Voice activation's session control. */
interface SessionControl {
    suspend fun extend(ms: Long)
    suspend fun end()
}

/** Where "say" directives go: the output module. */
interface OutputSink {
    suspend fun emit(d: OutputDirective)
    /** Suspends until nothing is being said (or [timeoutMs]). */
    suspend fun awaitIdle(timeoutMs: Long) {}
}

class HttpSessionControl(private val baseUrl: String, private val token: String) : SessionControl {
    private val http = HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 3_000; connectTimeoutMillis = 1_000 }; expectSuccess = false }
    private suspend fun post(path: String) = http.post(baseUrl.trimEnd('/') + path) { if (token.isNotEmpty()) header("Authorization", "Bearer $token") }
    override suspend fun extend(ms: Long) { post("/session/extend?ms=$ms") }
    override suspend fun end() { post("/session/end") }
}

/** POSTs directives to the output module. */
class HttpOutput(private val url: String) : OutputSink {
    private val http = HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 3_000; connectTimeoutMillis = 1_000 }; expectSuccess = false }
    override suspend fun emit(d: OutputDirective) {
        val res = http.post(url) { contentType(ContentType.Application.Json); setBody(BrainJson.encodeToString(OutputDirective.serializer(), d)) }
        check(res.status.isSuccess()) { "output $url → ${res.status}" }
    }
}

class MultiOutput(private val sinks: List<OutputSink>, private val onError: (String) -> Unit) : OutputSink {
    override suspend fun emit(d: OutputDirective) { for (s in sinks) runCatching { s.emit(d) }.onFailure { onError(it.message ?: "output failed") } }
    override suspend fun awaitIdle(timeoutMs: Long) { for (s in sinks) s.awaitIdle(timeoutMs) }
}
