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

/** Who answers a wake word several brains heard (the proxy's referee). */
data class WakeVerdict(val lead: Boolean, val winnerName: String, val claims: Int)

/** The proxy's wake referee (other Javs are devices with the "ai" capability; messages go through ai.tell). */
interface BrainNetwork {
    /** Heard the wake word with this confidence: answer, or stay quiet? Null if the proxy can't be asked. */
    suspend fun claim(score: Double): WakeVerdict?
    /** The proxy's notification bucket (what the email / Matrix modules pushed), oldest first. Null = can't be read. */
    suspend fun notifications(): List<ProxyNote>? = null
    /** Clears the bucket up to [upTo] (an id): the owner has heard them. */
    suspend fun clearNotifications(upTo: Long): Boolean = false
}

/** One notification in the proxy's bucket (Jav-CAP PROTOCOL.md). */
data class ProxyNote(val id: Long, val deviceName: String, val source: String, val title: String, val text: String, val at: Long)

/** Voice activation's session control (sent back through the VPU's socket). */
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
