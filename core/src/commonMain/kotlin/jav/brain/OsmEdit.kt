package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * Adding places to OpenStreetMap (owner: "I go to a location, take a photo of the schedule, type the address and name, and
 * ask it to add it to OSM. This should open a popup first with all the data so I can edit it before pressing send").
 * Signing in is OSM's own OAuth 2 page (PKCE, the out-of-band code the owner pastes back): Jav never sees the password.
 * The client id is the owner's own OSM application (Settings → Advanced → OpenStreetMap). Nothing is sent until the
 * owner presses Send in the popup.
 */
class OsmEdit(private val config: () -> BrainConfig) {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 30_000; connectTimeoutMillis = 8_000 }
        expectSuccess = false
    }

    /** A new point as the popup shows it: every field editable there. */
    @Serializable
    data class Draft(
        val name: String,
        /** "amenity=restaurant", "shop=bakery": the place's kind as an OSM tag. */
        val kind: String = "",
        val street: String = "",
        val housenumber: String = "",
        val city: String = "",
        val hours: String = "",
        val phone: String = "",
        val website: String = "",
        val cuisine: String = "",
        val lat: Double? = null,
        val lon: Double? = null,
        val comment: String = "",
    ) {
        fun tags(): Map<String, String> = buildMap {
            kind.split('=').takeIf { it.size == 2 && it[0].isNotBlank() && it[1].isNotBlank() }?.let { put(it[0].trim(), it[1].trim()) }
            put("name", name.trim())
            if (street.isNotBlank()) put("addr:street", street.trim())
            if (housenumber.isNotBlank()) put("addr:housenumber", housenumber.trim())
            if (city.isNotBlank()) put("addr:city", city.trim())
            if (hours.isNotBlank()) put("opening_hours", hours.trim())
            if (phone.isNotBlank()) put("phone", phone.trim())
            if (website.isNotBlank()) put("website", website.trim())
            if (cuisine.isNotBlank()) put("cuisine", cuisine.trim().lowercase().replace(", ", ";").replace(' ', '_'))
        }.filterValues { it.isNotEmpty() }
    }

    // ------------------------------------------------------------------ signing in (OAuth 2, PKCE, loopback redirect)
    // OpenStreetMap wants a redirect URI with a scheme (owner: "must specify a scheme"); http is allowed for 127.0.0.1, so
    // the browser comes back to this brain's own API (`GET /osm`, BrainServer), which finishes the sign-in itself.

    /** What to register as the app's redirect URI. */
    val redirectUri get() = "http://127.0.0.1:${config().listenPort}/osm"
    /** Tokens from finished sign-ins: the host saves them into the config (osmToken). */
    val signedIn = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 4)

    private val site get() = config().osmApi.trimEnd('/').replace("://api.", "://www.")
    private val api get() = config().osmApi.trimEnd('/')
    @Volatile private var verifier: String? = null

    /** The page the owner signs in on (opened in the browser); they paste the code it shows into [finishSignIn]. */
    fun signInUrl(): String {
        val id = CLIENT_ID
        val v = randomVerifier().also { verifier = it }
        return "$site/oauth2/authorize?response_type=code&client_id=${id.encodeURLParameter()}" +
            "&redirect_uri=${redirectUri.encodeURLParameter()}&scope=${"read_prefs write_api".encodeURLParameter()}" +
            "&code_challenge=${challenge(v)}&code_challenge_method=S256"
    }

    /** The pasted code → an access token (kept in the brain's config by the caller). */
    suspend fun finishSignIn(code: String): String {
        val v = verifier ?: throw IllegalStateException("open the sign-in page first")
        val r = http.submitForm("$site/oauth2/token", parameters {
            append("grant_type", "authorization_code"); append("code", code.trim().let { c -> Regex("[?&]code=([^&#]+)").find(c)?.groupValues?.get(1) ?: c }); append("redirect_uri", redirectUri)
            append("client_id", CLIENT_ID); append("code_verifier", v)
        })
        val body = r.bodyAsText()
        if (r.status.value !in 200..299) throw IllegalStateException("OpenStreetMap refused the code (${r.status.value}): ${body.take(160)}")
        verifier = null
        val t = (BrainJson.parseToJsonElement(body) as JsonObject)["access_token"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalStateException("no token in OpenStreetMap's answer")
        signedIn.tryEmit(t)
        return t
    }

    /** The signed-in user's name, or null when the token doesn't work (any more). */
    suspend fun userName(token: String = config().osmToken): String? {
        if (token.isBlank()) return null
        val r = http.get("$api/api/0.6/user/details.json") { header("Authorization", "Bearer $token"); header("User-Agent", UA) }
        if (r.status.value !in 200..299) return null
        val o = BrainJson.parseToJsonElement(r.bodyAsText()) as? JsonObject
        return ((o?.get("user") as? JsonObject)?.get("display_name"))?.jsonPrimitive?.contentOrNull
    }

    // ------------------------------------------------------------------ adding a point

    /** One changeset with one node: its id. Throws with OSM's own words when it refuses. */
    suspend fun add(d: Draft): Long {
        val token = config().osmToken.ifBlank { throw IllegalStateException("not signed in to OpenStreetMap (Settings → Advanced → OpenStreetMap)") }
        val lat = d.lat ?: throw IllegalStateException("no position for the place"); val lon = d.lon ?: throw IllegalStateException("no position for the place")
        if (d.name.isBlank()) throw IllegalStateException("the place needs a name")
        if (d.tags().keys.none { it in KIND_KEYS }) throw IllegalStateException("what kind of place is it? (amenity=…, shop=…)")
        suspend fun put(path: String, xml: String): String {
            val r = http.put("$api/api/0.6/$path") {
                header("Authorization", "Bearer $token"); header("User-Agent", UA)
                contentType(ContentType.Text.Xml); setBody(xml)
            }
            val body = r.bodyAsText()
            if (r.status.value !in 200..299) throw IllegalStateException("OpenStreetMap answered ${r.status.value}: ${body.take(200)}")
            return body.trim()
        }
        val comment = d.comment.ifBlank { "Add ${d.name}" }
        val cs = put("changeset/create", "<osm><changeset>${tag("created_by", "Jav")}${tag("comment", comment)}</changeset></osm>").toLong()
        try {
            val tags = d.tags().entries.joinToString("") { (k, v) -> tag(k, v) }
            return put("node/create", "<osm><node changeset=\"$cs\" lat=\"$lat\" lon=\"$lon\">$tags</node></osm>").toLong()
        } finally { runCatching { put("changeset/$cs/close", "") } }
    }

    companion object {
        /** Jav's OpenStreetMap OAuth 2 app (owner's, public: PKCE, no secret; "hard code it, it's for all clients"),
         *  redirect http://127.0.0.1:7740/osm, scopes read_prefs + write_api. */
        const val CLIENT_ID = "uZ8Ns7CBLcGL8WWM2YdYb5_XfBRWqsuNqQg5_Qvy9oI"
        private const val UA = "Jav/0.1 (local voice assistant)"
        private val KIND_KEYS = setOf("amenity", "shop", "tourism", "leisure", "healthcare", "office", "craft", "historic", "man_made", "public_transport")

        private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
        private fun tag(k: String, v: String) = "<tag k=\"${esc(k)}\" v=\"${esc(v.take(255))}\"/>"

        private fun randomVerifier(): String {
            val r = secureRandom()
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~"
            return (1..64).map { chars[r.nextInt(chars.length)] }.joinToString("")
        }

        @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
        private fun challenge(v: String): String {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(v.encodeToByteArray())
            return kotlin.io.encoding.Base64.UrlSafe.encode(hash).trimEnd('=')
        }

        /** "pizza restaurant" → amenity=restaurant (+ cuisine pizza); "" when unknown (the owner picks it in the popup). */
        fun kindTag(kind: String): Pair<String, String> {
            val k = kind.lowercase().trim()
            if ('=' in k) return k to ""
            val cuisine = listOf("pizza", "burger", "sushi", "italian", "chinese", "indian", "mexican", "kebab", "thai", "greek", "turkish", "romanian", "vegan")
                .firstOrNull { it in k }.orEmpty()
            val tag = when {
                Regex("""\b(pizzeria|restaurant|bistro|diner|trattoria)\b""").containsMatchIn(k) -> "amenity=restaurant"
                Regex("""\b(fast food|takeaway|kebab|burger|shawarma)\b""").containsMatchIn(k) -> "amenity=fast_food"
                Regex("""\b(cafe|café|coffee)\b""").containsMatchIn(k) -> "amenity=cafe"
                Regex("""\bpub\b""").containsMatchIn(k) -> "amenity=pub"
                Regex("""\bbar\b""").containsMatchIn(k) -> "amenity=bar"
                Regex("""\b(pharmacy|drugstore|chemist)\b""").containsMatchIn(k) -> "amenity=pharmacy"
                Regex("""\bbakery\b""").containsMatchIn(k) -> "shop=bakery"
                Regex("""\b(supermarket|grocery)\b""").containsMatchIn(k) -> "shop=supermarket"
                Regex("""\b(convenience|corner shop|mini ?market)\b""").containsMatchIn(k) -> "shop=convenience"
                Regex("""\b(hairdresser|barber|salon)\b""").containsMatchIn(k) -> "shop=hairdresser"
                Regex("""\b(bank)\b""").containsMatchIn(k) -> "amenity=bank"
                Regex("""\b(dentist)\b""").containsMatchIn(k) -> "amenity=dentist"
                Regex("""\b(doctor|clinic)\b""").containsMatchIn(k) -> "amenity=clinic"
                Regex("""\b(hotel)\b""").containsMatchIn(k) -> "tourism=hotel"
                Regex("""\b(gym|fitness)\b""").containsMatchIn(k) -> "leisure=fitness_centre"
                Regex("""\b(florist|flowers?)\b""").containsMatchIn(k) -> "shop=florist"
                Regex("""\b(clothes|clothing|fashion)\b""").containsMatchIn(k) -> "shop=clothes"
                Regex("""\b(butcher)\b""").containsMatchIn(k) -> "shop=butcher"
                Regex("""\b(post office)\b""").containsMatchIn(k) -> "amenity=post_office"
                Regex("""\b(shop|store)\b""").containsMatchIn(k) -> "shop=yes"
                cuisine.isNotEmpty() -> "amenity=restaurant"
                else -> ""
            }
            return tag to cuisine
        }

        /** "Strada Mihai Eminescu 5, Timisoara" → street, number, city. */
        fun address(a: String): Triple<String, String, String> {
            val parts = a.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (parts.isEmpty()) return Triple("", "", "")
            val first = parts[0]
            val num = Regex("""^(.*?)\s+(?:nr\.?\s*|no\.?\s*)?(\d+[A-Za-z]?(?:[-/]\d+[A-Za-z]?)?)$""", RegexOption.IGNORE_CASE).find(first)
            val lead = Regex("""^(\d+[A-Za-z]?)\s+(.+)$""").find(first)   // "5 Main Street"
            val (street, n) = when {
                num != null -> num.groupValues[1].trim() to num.groupValues[2]
                lead != null -> lead.groupValues[2].trim() to lead.groupValues[1]
                else -> first to ""
            }
            return Triple(street, n, parts.getOrNull(1)?.replace(Regex("""^\d{4,6}\s+"""), "").orEmpty())
        }
    }
}
