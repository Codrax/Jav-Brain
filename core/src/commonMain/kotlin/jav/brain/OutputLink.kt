package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The socket to Jav's voice (Jav-Output, ws://127.0.0.1:7750/brain), kept open like every link in the pipeline:
 * say / stop go out, speaking / spoke come back. [onSpoke] gets each stretch of speech (echo suppression: what VA
 * hears while Jav talks is Jav). Directives made while the voice is away are dropped: late speech is worse than none.
 */
class OutputLink(
    private val scope: CoroutineScope,
    private val url: String,
    private val clock: () -> Long,
    private val onSpoke: (Long, Long) -> Unit,
    private val log: (LogLevel, String) -> Unit,
) : OutputSink {
    private val http = HttpClient(CIO) { install(WebSockets) { pingIntervalMillis = 20_000 } }
    private val queue = Channel<String>(16, BufferOverflow.DROP_OLDEST)
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _speaking = MutableStateFlow(false)
    @Volatile private var since = 0L

    init { scope.launch { run() } }

    private suspend fun run() {
        var failing = false
        while (true) {
            try {
                val ws = http.webSocketSession(url)
                _connected.value = true
                log(LogLevel.INFO, "voice connected at $url"); failing = false
                while (queue.tryReceive().isSuccess) { }
                val sender = scope.launch { for (m in queue) ws.send(Frame.Text(m)) }
                try {
                    for (f in ws.incoming) if (f is Frame.Text) {
                        val o = runCatching { BrainJson.parseToJsonElement(f.readText()).jsonObject }.getOrNull() ?: continue
                        when (o["type"]?.jsonPrimitive?.content) {
                            "speaking" -> { since = clock(); _speaking.value = true }
                            "spoke" -> { if (_speaking.value) onSpoke(since, clock()); _speaking.value = false }
                        }
                    }
                } finally { sender.cancel(); _connected.value = false; _speaking.value = false }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (!failing) { failing = true; log(LogLevel.DEBUG, "voice at $url not reachable (${e.message}); retrying quietly") }
            }
            delay(2_000)
        }
    }

    override suspend fun emit(d: OutputDirective) {
        if (!_connected.value) return
        if (d.interrupt || d.type == "stop") queue.trySend(buildJsonObject { put("type", "stop") }.toString())
        if (d.type == "say" && d.text.isNotBlank()) queue.trySend(buildJsonObject {
            put("type", "say"); put("id", d.id); put("text", d.text); put("kind", d.kind); d.sessionId?.let { put("sessionId", it) }
        }.toString())
    }

    override suspend fun awaitIdle(timeoutMs: Long) {
        if (!_connected.value) return
        withTimeoutOrNull(timeoutMs) { _speaking.first { !it } }
    }

    fun close() = http.close()
}
