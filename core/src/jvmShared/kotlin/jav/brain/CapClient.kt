package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * The brain as a client of the proxy (Jav-CAP PROTOCOL.md): log in, list devices + their actions, run actions,
 * and sync knowledge by hash.
 */
class CapClient(
    private val url: String, private val password: String, private val fingerprint: String,
    private val onFirstUse: (String) -> Unit = {},
    /** This brain on the proxy's brain bus: id (its device id) and a display name ("Jav on codrut-desktop"). */
    private val brainId: String = "",
    private val brainName: String = "",
) : DeviceGateway, BrainNetwork {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 65_000; connectTimeoutMillis = 3_000 }
        expectSuccess = false
        engine { https { trustManager = PinningTrustManager(fingerprint, onFirstUse) } }
    }
    @Volatile private var token: String? = null
    @Volatile private var tokenExpires = 0L
    /** The proxy's client API: /client/… (an older proxy without the prefix is detected at login). */
    @Volatile var base = url.trimEnd('/') + "/client"
        private set

    /** After a refused login, don't try again for a while: the proxy locks logins after 5 failures. */
    @Volatile private var loginRefusedUntil = 0L
    @Volatile private var loginRefusal = ""

    private suspend fun auth(): String {
        token?.let { if (System.currentTimeMillis() < tokenExpires - 60_000) return it }
        if (password.isEmpty()) error("no proxy password set (Settings → proxy password)")
        if (System.currentTimeMillis() < loginRefusedUntil) error(loginRefusal)
        var res = http.post("$base/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("password", JsonPrimitive(password)) }.toString())
        }
        if (res.status == HttpStatusCode.NotFound && base.endsWith("/client")) {
            base = base.removeSuffix("/client")   // an older proxy: the same API without the prefix
            res = http.post("$base/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("password", JsonPrimitive(password)) }.toString())
            }
        }
        val body = BrainJson.parseToJsonElement(res.bodyAsText()).jsonObject
        if (res.status != HttpStatusCode.OK) {
            loginRefusal = "proxy login: ${body["error"]?.jsonPrimitive?.content ?: res.status} (not retrying for 5 min, or until the config changes)"
            loginRefusedUntil = System.currentTimeMillis() + 5 * 60_000
            error(loginRefusal)
        }
        token = body["token"]!!.jsonPrimitive.content
        tokenExpires = body["expiresAt"]?.jsonPrimitive?.longOrNull ?: (System.currentTimeMillis() + 3_600_000)
        return token!!
    }

    private suspend fun postJson(path: String, body: JsonObject, timeoutMs: Long = 10_000): Pair<HttpStatusCode, String> {
        val t = auth()
        val res = http.post("$base$path") {
            header("Authorization", "Bearer $t"); contentType(ContentType.Application.Json); setBody(body.toString())
            timeout { requestTimeoutMillis = timeoutMs }
        }
        return res.status to res.bodyAsText()
    }

    // ---- BrainNetwork: other brains through the proxy

    override suspend fun hello(): List<String> {
        if (brainId.isEmpty()) return emptyList()
        val (st, body) = postJson("/brains/hello", buildJsonObject {
            put("id", JsonPrimitive(brainId)); put("name", JsonPrimitive(brainName)); put("device", JsonPrimitive(brainId))
        })
        if (st != HttpStatusCode.OK) error("proxy /brains/hello → $st")
        return BrainJson.parseToJsonElement(body).jsonObject["peers"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }

    override suspend fun inbox(waitMs: Long): List<PeerMessage> {
        val t = auth()
        val res = http.get("$base/brains/$brainId/inbox?wait=$waitMs") {
            header("Authorization", "Bearer $t"); timeout { requestTimeoutMillis = waitMs + 10_000 }
        }
        if (res.status != HttpStatusCode.OK) error("proxy inbox → ${res.status}")
        return BrainJson.parseToJsonElement(res.bodyAsText()).jsonArray.map { e ->
            val o = e.jsonObject
            PeerMessage(o["from"]!!.jsonPrimitive.content, o["fromName"]!!.jsonPrimitive.content, o["text"]!!.jsonPrimitive.content)
        }
    }

    override suspend fun claim(score: Double): WakeVerdict? = runCatching {
        val (st, body) = postJson("/brains/claim", buildJsonObject { put("id", JsonPrimitive(brainId)); put("score", JsonPrimitive(score)) }, 5_000)
        if (st != HttpStatusCode.OK) return null
        val o = BrainJson.parseToJsonElement(body).jsonObject
        WakeVerdict(o["lead"]!!.jsonPrimitive.booleanOrNull == true, o["winnerName"]!!.jsonPrimitive.content, o["claims"]!!.jsonPrimitive.content.toInt())
    }.getOrNull()

    /** The other brains online, as devices with one action (jav.tell). */
    private suspend fun peerDevices(): List<DeviceInfo> = runCatching {
        val (st, body) = getJson("/brains")
        if (st != HttpStatusCode.OK) return emptyList()
        BrainJson.parseToJsonElement(body).jsonArray.map { it.jsonObject }
            .filter { it["id"]!!.jsonPrimitive.content != brainId }
            .map { o -> DeviceInfo(BRAIN_PREFIX + o["id"]!!.jsonPrimitive.content, o["name"]!!.jsonPrimitive.content, "brain", true, listOf("jav"), listOf("jav.tell"),
                model = o["device"]?.jsonPrimitive?.content) }
    }.getOrDefault(emptyList())

    private suspend fun getJson(path: String): Pair<HttpStatusCode, String> {
        val t = auth()
        var res = http.get("$base$path") { header("Authorization", "Bearer $t") }
        if (res.status == HttpStatusCode.Unauthorized) { token = null; res = http.get("$base$path") { header("Authorization", "Bearer ${auth()}") } }
        return res.status to res.bodyAsText()
    }

    /** Connected devices with their usable actions. */
    override suspend fun devices(): List<DeviceInfo> {
        val (st, body) = getJson("/clients")
        if (st != HttpStatusCode.OK) error("proxy /clients → $st")
        return peerDevices() + BrainJson.parseToJsonElement(body).jsonArray.map { e ->
            val o = e.jsonObject
            val uuid = o["uuid"]!!.jsonPrimitive.content
            val connected = o["connected"]?.jsonPrimitive?.booleanOrNull == true
            val actions = if (!connected) emptyList() else runCatching {
                val (s2, b2) = getJson("/clients/$uuid/capabilities")
                if (s2 != HttpStatusCode.OK) emptyList() else
                    BrainJson.parseToJsonElement(b2).jsonObject["data"]!!.jsonObject["all"]!!.jsonArray.map { it.jsonObject }
                        .filter { it["enabled"]?.jsonPrimitive?.booleanOrNull == true && it["available"]?.jsonPrimitive?.booleanOrNull == true }
                        .flatMap { c -> c["actions"]!!.jsonArray.map { it.jsonPrimitive.content } }
            }.getOrDefault(emptyList())
            DeviceInfo(uuid, o["name"]!!.jsonPrimitive.content, o["platform"]?.jsonPrimitive?.content, connected,
                (o["capabilities"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(), actions,
                o["deviceName"]?.jsonPrimitive?.content)
        }
    }

    override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
        // Another brain: jav.tell goes to its inbox on the proxy.
        if (uuid.startsWith(BRAIN_PREFIX)) {
            val text = (args["text"] as? JsonPrimitive)?.content ?: return ActionOutcome("", action, false, error = "missing text")
            val (st, body) = postJson("/brains/${uuid.removePrefix(BRAIN_PREFIX)}/message", buildJsonObject {
                put("from", JsonPrimitive(brainId)); put("text", JsonPrimitive(text))
            })
            return if (st == HttpStatusCode.OK) ActionOutcome("", action, true, buildJsonObject { put("delivered", JsonPrimitive(true)) })
            else ActionOutcome("", action, false, error = runCatching { BrainJson.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull() ?: "proxy: $st")
        }
        val t = auth()
        val res = http.post("$base/clients/$uuid/control") {
            header("Authorization", "Bearer $t")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("action", JsonPrimitive(action)); put("args", args); put("timeoutMs", JsonPrimitive(timeoutMs)) }.toString())
        }
        val o = runCatching { BrainJson.parseToJsonElement(res.bodyAsText()).jsonObject }.getOrNull()
        val ok = o?.get("ok")?.jsonPrimitive?.booleanOrNull == true
        return ActionOutcome("", action, ok, o?.get("data") as? JsonObject, if (ok) null else (o?.get("error")?.jsonPrimitive?.content ?: "proxy: ${res.status}"))
    }

    /**
     * Knowledge sync: sends the hash the brain has. 304 → unchanged (returns null); 200 → the new version.
     * Throws if the proxy has no knowledge server linked (404) or is unreachable.
     */
    suspend fun knowledge(haveHash: String): Knowledge? {
        val (st, body) = getJson("/knowledge?hash=" + java.net.URLEncoder.encode(haveHash, Charsets.UTF_8))
        return when (st) {
            HttpStatusCode.NotModified -> null
            HttpStatusCode.OK -> BrainJson.decodeFromString(Knowledge.serializer(), body).copy(source = "proxy")
            HttpStatusCode.NotFound -> error("no knowledge server linked to the proxy")
            else -> error("proxy /knowledge → $st")
        }
    }

    override fun close() = http.close()

    companion object { const val BRAIN_PREFIX = "brain:" }
}

/**
 * The proxy's certificate is self-signed: it's checked against the pinned SHA-256 fingerprint (capFingerprint).
 * Without a pin, the first certificate seen is trusted for the rest of the run (and reported, to be pinned).
 */
private class PinningTrustManager(pin: String, private val onFirstUse: (String) -> Unit) : X509TrustManager {
    @Volatile private var want = pin.uppercase().replace(" ", "")
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString(":") { "%02X".format(it) }
        if (want.isEmpty()) { want = got; onFirstUse(got); return }
        if (got != want) throw java.security.cert.CertificateException("proxy certificate $got doesn't match the pinned $want")
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Knowledge from the proxy, checked by hash on every prompt; the last good copy is kept (and persisted by [save]). */
class ProxyKnowledge(
    private val cap: () -> CapClient?,
    private val timeoutMs: Long,
    initial: Knowledge?,
    private val fallback: Knowledge,
    private val save: (Knowledge) -> Unit,
    private val log: (String) -> Unit,
) : KnowledgeSource {
    @Volatile private var have: Knowledge? = initial
    @Volatile var lastCheck: String = "not checked yet"
        private set
    override val description get() = have?.let { "synced ${it.hash.take(10)} · $lastCheck" } ?: "built-in personality · $lastCheck"

    override suspend fun current(): Knowledge {
        val c = cap() ?: return have ?: fallback
        try {
            val fresh = kotlinx.coroutines.withTimeout(timeoutMs) { c.knowledge(have?.hash ?: "") }
            if (fresh != null) {
                have = fresh; save(fresh)
                log("knowledge updated: ${fresh.hash.take(12)} (${fresh.facts.size} facts)")
            }
            lastCheck = "ok"
        } catch (e: Exception) {
            lastCheck = e.message?.take(80) ?: "unreachable"
        }
        val k = have ?: return fallback
        return if (k.personality.isBlank()) k.copy(personality = fallback.personality) else k
    }
}
