package jav.brain

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * HTTP API (PROTOCOL.md):
 *   GET  /health, GET /status
 *   WS   /vpu                   – the VPU's socket: its events in (live | transcript | session), extend / end out
 *   POST /brain/events          – the same events over HTTP (testing)
 *   POST /brain/input {"text"}  – type to Jav (testing): handled like a transcript addressed to it
 *   GET  /turns                 – recent utterances and what the brain did
 *   GET  /outputs?after=<id>    – "say" directives, oldest first (for an output module that polls)
 *   POST /output/spoke {"start","end"} – the output reports when Jav's voice played (echo suppression)
 */
class BrainServer(private val brain: Supervisor, private val deviceId: () -> String, private val token: () -> String) {
    private var server: EmbeddedServer<*, *>? = null

    fun start(host: String, port: Int) {
        server = embeddedServer(CIO, port = port, host = host) {
            install(ContentNegotiation) { json(BrainJson) }
            install(WebSockets) { pingPeriod = 20.seconds; timeout = 70.seconds }
            routing {
                // The VPU connects here and keeps the socket open: its events in, session commands back out.
                webSocket("/vpu") { vpuSocket(this) }
                get("/health") { call.respondText("ok") }
                // OpenStreetMap's sign-in comes back here (the browser, on this device): the code → a token (OsmEdit.signedIn).
                get("/osm") {
                    val code = call.request.queryParameters["code"]
                    val err = call.request.queryParameters["error_description"] ?: call.request.queryParameters["error"]
                    val msg = when {
                        code.isNullOrBlank() -> "Not signed in: ${err ?: "OpenStreetMap sent no code"}."
                        else -> runCatching { brain.osm.finishSignIn(code); "Signed in to OpenStreetMap. You can close this page and go back to Jav." }
                            .getOrElse { "Not signed in: ${it.message}" }
                    }
                    val safe = msg.replace("&", "&amp;").replace("<", "&lt;")
                    call.respondText("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Jav</title>" +
                        "<body style='font:18px sans-serif;padding:2em;background:#16161d;color:#fff'><p>$safe</p></body>", io.ktor.http.ContentType.Text.Html)
                }
                get("/status") { if (authorized()) call.respond(brain.status(deviceId())) }
                post("/brain/events") {
                    if (!authorized()) return@post
                    val e = try { BrainJson.decodeFromString(BrainEvent.serializer(), call.receiveText()) } catch (ex: Exception) {
                        call.respondText("bad event: ${ex.message}", status = HttpStatusCode.BadRequest); return@post
                    }
                    brain.onEvent(e)
                    call.respond(HttpStatusCode.NoContent)
                }
                post("/brain/input") {
                    if (!authorized()) return@post
                    val text = runCatching { BrainJson.parseToJsonElement(call.receiveText()).jsonObject["text"]!!.jsonPrimitive.content }.getOrNull()
                    if (text.isNullOrBlank()) { call.respondText("body: {\"text\":\"…\"}", status = HttpStatusCode.BadRequest); return@post }
                    brain.input(text)
                    call.respond(HttpStatusCode.Accepted)
                }
                get("/turns") {
                    if (!authorized()) return@get
                    call.respondText(BrainJson.encodeToString(ListSerializer(Turn.serializer()), brain.turns.value), io.ktor.http.ContentType.Application.Json)
                }
                get("/jobs") {
                    if (!authorized()) return@get
                    call.respondText(BrainJson.encodeToString(ListSerializer(BackgroundJob.serializer()), brain.jobs.value), io.ktor.http.ContentType.Application.Json)
                }
                get("/outputs") {
                    if (!authorized()) return@get
                    val after = call.request.queryParameters["after"]?.toLongOrNull() ?: 0
                    val list = brain.outputs.value.filter { it.id > after }.sortedBy { it.id }
                    call.respondText(BrainJson.encodeToString(ListSerializer(OutputDirective.serializer()), list), io.ktor.http.ContentType.Application.Json)
                }
                post("/output/spoke") {
                    if (!authorized()) return@post
                    val o = runCatching { BrainJson.parseToJsonElement(call.receiveText()).jsonObject }.getOrNull()
                    val s = o?.get("start")?.jsonPrimitive?.content?.toLongOrNull()
                    val e = o?.get("end")?.jsonPrimitive?.content?.toLongOrNull()
                    if (s == null || e == null) { call.respondText("body: {\"start\":ms,\"end\":ms}", status = HttpStatusCode.BadRequest); return@post }
                    brain.onSpoke(s, e)
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }.start(wait = false)
    }

    private val vpus = java.util.Collections.synchronizedList(ArrayList<DefaultWebSocketServerSession>())

    private suspend fun vpuSocket(ws: DefaultWebSocketServerSession) {
        vpus += ws
        brain.log(LogLevel.INFO, "VPU connected")
        try {
            for (f in ws.incoming) if (f is Frame.Text) {
                val e = runCatching { BrainJson.decodeFromString(BrainEvent.serializer(), f.readText()) }.getOrNull() ?: continue
                brain.onEvent(e)
            }
        } finally {
            vpus -= ws
            brain.log(LogLevel.WARN, "VPU disconnected")
        }
    }

    /** Extend / end voice activation's session: back through the VPU's socket, which passes it on. */
    val sessionControl = object : SessionControl {
        override suspend fun extend(ms: Long) = command("""{"type":"extend","ms":$ms}""")
        override suspend fun end() = command("""{"type":"end"}""")
        private suspend fun command(json: String) {
            val targets = synchronized(vpus) { vpus.toList() }
            for (ws in targets) runCatching { ws.send(Frame.Text(json)) }
        }
    }

    private suspend fun RoutingContext.authorized(): Boolean {
        val t = token()
        if (t.isEmpty() || call.request.headers["Authorization"] == "Bearer $t") return true
        call.respondText("unauthorized", status = HttpStatusCode.Unauthorized)
        return false
    }

    fun stop() = server?.stop(500, 1_000)
}
