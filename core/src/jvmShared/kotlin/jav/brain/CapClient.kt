package jav.brain

import java.io.File
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.delete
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
    /** This brain's device uuid on the proxy (BrainLink), for the wake referee. */
    private val brainId: String = "",
    private val brainName: String = "",
    /**
     * Apps with a screen (Javy): an unknown or changed certificate is refused (nothing is sent, not the password)
     * and reported here as (seen, pinned or ""), so the owner can look at it and pin it. Null = trust the first one.
     */
    private val askTrust: ((seen: String, pinned: String) -> Unit)? = null,
    /**
     * This Jav's device identity (uuid, pairing key): with no password, the brain logs in as that registered device
     * (owner: the password is only asked once, to pair; it isn't stored).
     */
    private val deviceKey: (() -> Pair<String, String>?)? = null,
) : DeviceGateway, BrainNetwork {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 65_000; connectTimeoutMillis = 3_000 }
        expectSuccess = false
        engine { https { trustManager = PinningTrustManager(fingerprint, onFirstUse, askTrust, runCatching { java.net.URI(url).host }.getOrNull().orEmpty()) } }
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
        if (System.currentTimeMillis() < loginRefusedUntil) error(loginRefusal)
        if (password.isEmpty()) {
            val (uuid, key) = deviceKey?.invoke() ?: error("not paired with the proxy: Settings → Proxy → Save & connect")
            return deviceLogin(uuid, key)
        }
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

    private suspend fun deviceLogin(uuid: String, key: String): String {
        fun post(body: JsonObject) = suspend {
            http.post("$base/auth/device") { contentType(ContentType.Application.Json); setBody(body.toString()) }
        }
        val first = post(buildJsonObject { put("uuid", JsonPrimitive(uuid)) })()
        if (first.status == HttpStatusCode.NotFound) error("this proxy can't log in devices: update it to 0.1.3 or later")
        val nonce = BrainJson.parseToJsonElement(first.bodyAsText()).jsonObject["nonce"]?.jsonPrimitive?.content
            ?: error("proxy device login: ${first.status}")
        val res = post(buildJsonObject {
            put("uuid", JsonPrimitive(uuid)); put("nonce", JsonPrimitive(nonce))
            put("mac", JsonPrimitive(jav.link.Auth.mac(key, "client", uuid.lowercase(), nonce, "")))
        })()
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

    override suspend fun claim(score: Double): WakeVerdict? = runCatching {
        val (st, body) = postJson("/brains/claim", buildJsonObject { put("id", JsonPrimitive(brainId)); put("score", JsonPrimitive(score)) }, 5_000)
        if (st != HttpStatusCode.OK) return null
        val o = BrainJson.parseToJsonElement(body).jsonObject
        WakeVerdict(o["lead"]!!.jsonPrimitive.booleanOrNull == true, o["winnerName"]!!.jsonPrimitive.content, o["claims"]!!.jsonPrimitive.content.toInt())
    }.getOrNull()

    override suspend fun notifications(): List<ProxyNote>? = runCatching {
        val (st, body) = getJson("/notifications")
        if (st != HttpStatusCode.OK) return null
        (BrainJson.parseToJsonElement(body).jsonObject["items"] as? kotlinx.serialization.json.JsonArray).orEmpty().map { e ->
            val o = e.jsonObject
            fun s(k: String) = (o[k] as? JsonPrimitive)?.content.orEmpty()
            ProxyNote(s("id").toLong(), s("deviceName"), s("source"), s("title"), s("text"), s("at").toLongOrNull() ?: 0)
        }
    }.getOrNull()

    override suspend fun clearNotifications(upTo: Long): Boolean = runCatching {
        postJson("/notifications/clear", buildJsonObject { put("upTo", JsonPrimitive(upTo)) }).first == HttpStatusCode.OK
    }.getOrDefault(false)

    /**
     * Registers a device of this app on the proxy (owner: having the password is enough): its uuid, name and pairing
     * key go into cap.conf. Returns "added" | "updated" | "known"; throws if the proxy refuses or is too old.
     */
    suspend fun register(uuid: String, name: String, key: String): String {
        val (st, body) = postJson("/devices/register", buildJsonObject {
            put("uuid", JsonPrimitive(uuid)); put("name", JsonPrimitive(name)); put("key", JsonPrimitive(key))
        })
        if (st == HttpStatusCode.NotFound) error("this proxy can't register devices (update it to 0.1.2 or later)")
        if (st != HttpStatusCode.OK) error("proxy: $st ${body.take(200)}")
        return BrainJson.parseToJsonElement(body).jsonObject["result"]?.jsonPrimitive?.content ?: "?"
    }

    private suspend fun getJson(path: String): Pair<HttpStatusCode, String> {
        val t = auth()
        var res = http.get("$base$path") { header("Authorization", "Bearer $t") }
        if (res.status == HttpStatusCode.Unauthorized) { token = null; res = http.get("$base$path") { header("Authorization", "Bearer ${auth()}") } }
        return res.status to res.bodyAsText()
    }

    /** Every device in the proxy's cap.conf, online or not (the client manager: owner). */
    suspend fun clientList(): List<ProxyClient> {
        val (st, body) = getJson("/clients")
        if (st != HttpStatusCode.OK) error("proxy: $st ${body.take(200)}")
        return BrainJson.parseToJsonElement(body).jsonArray.map { e ->
            val o = e.jsonObject
            fun str(k: String) = (o[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ProxyClient(o["uuid"]!!.jsonPrimitive.content, o["name"]!!.jsonPrimitive.content,
                o["connected"]?.jsonPrimitive?.booleanOrNull == true, str("platform"), str("deviceName"),
                (o["capabilities"] as? JsonArray)?.map { it.jsonPrimitive.content } ?: emptyList(),
                str("host"), o["lastSeen"]?.jsonPrimitive?.longOrNull)
        }
    }

    /** Removes a device from the proxy's cap.conf (needs a password login; its link is closed). */
    suspend fun removeClient(uuid: String) {
        val t = auth()
        val res = http.delete("$base/clients/$uuid") { header("Authorization", "Bearer $t") }
        when (res.status) {
            HttpStatusCode.OK -> {}
            HttpStatusCode.MethodNotAllowed, HttpStatusCode.NotFound ->
                if ("no device" in res.bodyAsText()) error("not on the proxy any more") else error("this proxy can't remove devices: update it")
            else -> error("proxy: ${res.status} ${res.bodyAsText().take(200)}")
        }
    }

    /** Connected devices with their usable actions. */
    override suspend fun devices(): List<DeviceInfo> {
        val (st, body) = getJson("/clients")
        if (st != HttpStatusCode.OK) error("proxy /clients → $st")
        return BrainJson.parseToJsonElement(body).jsonArray.map { e ->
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

}

/**
 * The proxy's certificate is self-signed: it's checked against the pinned SHA-256 fingerprint (capFingerprint).
 * Without a pin, the first certificate seen is trusted for the rest of the run (and reported, to be pinned), unless
 * [ask] is set: then nothing unpinned is trusted, and the owner is asked.
 */
private class PinningTrustManager(
    pin: String,
    private val onFirstUse: (String) -> Unit,
    private val ask: ((String, String) -> Unit)?,
    private val host: String = "",
) : X509TrustManager {
    @Volatile private var want = pin.uppercase().replace(" ", "")
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
        // A certificate a real authority issued for this host name (the proxy behind nginx with Let's Encrypt, owner):
        // trusted without a pin, so the ~60-day renewals don't bring the warning back. Self-signed ones stay pinned.
        if (host.isNotEmpty() && caValid(chain, authType, host)) return
        val got = MessageDigest.getInstance("SHA-256").digest(chain[0].encoded).joinToString(":") { "%02X".format(it) }
        if (want.isEmpty()) {
            if (ask != null) { ask(got, ""); throw java.security.cert.CertificateException("proxy certificate $got isn't trusted yet: confirm it in the app") }
            want = got; onFirstUse(got); return
        }
        if (got != want) { ask?.invoke(got, want); throw java.security.cert.CertificateException("proxy certificate $got doesn't match the pinned $want") }
    }
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private val systemTrust: X509TrustManager? by lazy {
    runCatching {
        val f = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
        f.init(null as java.security.KeyStore?)
        f.trustManagers.filterIsInstance<X509TrustManager>().first()
    }.getOrNull()
}

/** [chain] verifies against the system's certificate authorities and names [host] (DNS name, `*.` one level). */
internal fun caValid(chain: Array<out X509Certificate>, authType: String?, host: String): Boolean {
    if (host.isEmpty() || host.first().isDigit() || ':' in host) return false   // IP addresses: always pinned
    val tm = systemTrust ?: return false
    if (runCatching { tm.checkServerTrusted(chain, authType ?: "ECDHE_RSA") }.isFailure) return false
    val h = host.lowercase().trimEnd('.')
    val names = runCatching { chain[0].subjectAlternativeNames }.getOrNull().orEmpty()
        .filter { it.size >= 2 && it[0] == 2 }.map { (it[1] as String).lowercase().trimEnd('.') }
    return names.any { n -> n == h || (n.startsWith("*.") && h.endsWith(n.drop(1)) && '.' !in h.dropLast(n.length - 1)) }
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

/** A device in the proxy's cap.conf, as /clients lists it. */
data class ProxyClient(
    val uuid: String, val name: String, val connected: Boolean, val platform: String?, val deviceName: String?,
    val capabilities: List<String>, val host: String?, val lastSeen: Long?,
)

/**
 * The client manager (owner: Javy's Settings → Proxy → Clients): a password login held while the screen is open.
 * An unknown certificate is refused, as everywhere in Javy (pin it with Save & connect first). Close it when done.
 */
class ProxyAdmin(url: String, fingerprint: String, password: String) : AutoCloseable {
    private val c = CapClient(url, password, fingerprint, askTrust = { _, _ -> })
    suspend fun list() = c.clientList()
    suspend fun remove(uuid: String) = c.removeClient(uuid)
    /** "added" | "updated" | "known". */
    suspend fun add(uuid: String, name: String, key: String) = c.register(uuid.trim().lowercase(), name.trim(), key.trim())
    override fun close() = c.close()

    companion object {
        /** A failure as the owner should read it (wrong password, certificate, unreachable). */
        fun message(e: Throwable): String = generateSequence(e) { it.cause }.mapNotNull { it.message }.firstOrNull()
            ?.removePrefix("proxy login: ")?.substringBefore(" (not retrying") ?: "can't reach the proxy"

        /**
         * A device's pairing block (what the DCM prints, `[uuid]` + `name=` + `key=`), or uuid / name / key lines in any
         * order. Null = no uuid or key in it.
         */
        fun parseBlock(text: String): Triple<String, String, String>? {
            var uuid: String? = null; var name = ""; var key: String? = null
            for (raw in text.lines()) {
                val l = raw.trim()
                if (l.startsWith("#") || l.isEmpty()) continue
                if (l.startsWith("[") && l.endsWith("]")) { uuid = l.drop(1).dropLast(1).trim(); continue }
                when (l.substringBefore('=').trim().lowercase()) {
                    "uuid" -> uuid = l.substringAfter('=').trim()
                    "name" -> name = l.substringAfter('=').trim()
                    "key" -> key = l.substringAfter('=').trim()
                }
            }
            if (uuid == null || !jav.link.Auth.isUuid(uuid) || key.isNullOrBlank()) return null
            return Triple(uuid.lowercase(), name, key)
        }
    }
}

/**
 * Pairing (owner: "the password is needed only the first time"): logs in with [password] once and registers [devices]
 * (this Jav's link identity, the app's device control) on the proxy. The password is used for this and then dropped.
 * Returns null when done, else what went wrong (wrong password, certificate not trusted yet, proxy unreachable or old).
 */
object ProxyPairing {
    suspend fun pair(url: String, fingerprint: String, password: String, devices: List<jav.dcm.DcmConfig>,
                     askTrust: ((String, String) -> Unit)? = null): String? {
        if (password.isBlank()) return "enter the proxy's password"
        val c = CapClient(url, password, fingerprint, askTrust = askTrust)
        return try {
            for (d in devices) c.register(d.uuid, d.name, d.key)
            null
        } catch (e: Exception) {
            generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.firstOrNull()?.removePrefix("proxy login: ")
                ?.substringBefore(" (not retrying") ?: "can't reach the proxy"
        } finally { c.close() }
    }

    /** This Jav's identity on the proxy (the one BrainLink uses), created if it doesn't exist yet. */
    fun linkIdentity(linkDir: File, deviceId: String): jav.dcm.DcmConfig {
        linkDir.mkdirs()
        val f = File(linkDir, "brain.conf")
        val (c, created) = jav.dcm.DcmConfigFile.load(f, "Jav on $deviceId")
        if (created) jav.dcm.DcmConfigFile.save(f, c, emptyList())   // the same uuid/key BrainLink uses afterwards
        return c.copy(name = "Jav on $deviceId")
    }
}
