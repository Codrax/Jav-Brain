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
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * HTTP API (PROTOCOL.md):
 *   GET  /health, GET /status
 *   POST /brain/events          – from the VPU: live | transcript | session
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
            routing {
                get("/health") { call.respondText("ok") }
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

    private suspend fun RoutingContext.authorized(): Boolean {
        val t = token()
        if (t.isEmpty() || call.request.headers["Authorization"] == "Bearer $t") return true
        call.respondText("unauthorized", status = HttpStatusCode.Unauthorized)
        return false
    }

    fun stop() = server?.stop(500, 1_000)
}
