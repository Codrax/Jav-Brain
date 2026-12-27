package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Places from OpenStreetMap (owner: "search for locations, especially nearby, but also other places … name, information,
 * phone, email, opening hours, if it's open now"; "What are pizza places nearby", "Is La Paul pizza place open", "Find me
 * the address of Polytechnics University of Timisoara"). Overpass for what is around a point (names, cuisines and kinds
 * of place), Nominatim for a place by its name. Both are free and keyless; only the words searched and the point go out.
 */
class Places(private val clock: () -> Long) {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 25_000; connectTimeoutMillis = 8_000 }
        expectSuccess = false
    }

    @Serializable
    data class Place(
        val id: String,
        val name: String,
        val lat: Double,
        val lon: Double,
        /** "pizza restaurant", "pharmacy", "university"… */
        val kind: String = "",
        val address: String = "",
        val phone: String = "",
        val email: String = "",
        val website: String = "",
        /** OSM opening_hours as written ("Mo-Fr 09:00-18:00; Sa 10:00-14:00"). */
        val hours: String = "",
        /** Open right now: true / false, null = unknown (no hours, or hours this reader doesn't follow). */
        val open: Boolean? = null,
        /** "open until 23:00", "closed, opens 09:00". */
        val openText: String = "",
        val distanceM: Int? = null,
        val description: String = "",
    )

    @Serializable
    data class Found(val places: List<Place>, val lat: Double? = null, val lon: Double? = null, val near: String = "", val note: String = "")

    private suspend fun get(url: String): String {
        // Nominatim and Overpass ask for a client that names itself (their usage policies).
        suspend fun once(u: String): Pair<Int, String> {
            val r = http.get(u) { header("User-Agent", "Jav/0.1 (local voice assistant)"); header("Accept", "application/json") }
            return r.status.value to r.bodyAsText()
        }
        var (code, body) = try { once(url) } catch (e: Exception) { if (!url.startsWith(OVERPASS)) throw e; 0 to (e.message ?: "") }
        // The main Overpass server rate-limits (429 after a few quick searches) or times out: the same query on a mirror.
        if (url.startsWith(OVERPASS) && code !in 200..299 && (code == 0 || code == 429 || code >= 500))
            once(OVERPASS_MIRROR + url.removePrefix(OVERPASS)).let { code = it.first; body = it.second }
        if (code !in 200..299) throw IllegalStateException("OpenStreetMap answered $code: ${body.take(160)}")
        return body
    }

    /** A town, an address or a landmark → its point and name. */
    suspend fun geocode(text: String): Triple<Double, Double, String>? {
        val a = BrainJson.parseToJsonElement(get(NOMINATIM + "?format=jsonv2&limit=1&q=" + text.trim().encodeURLParameter())) as? JsonArray
        val o = a?.firstOrNull() as? JsonObject ?: return null
        val lat = o.d("lat") ?: return null; val lon = o.d("lon") ?: return null
        return Triple(lat, lon, o.s("display_name")?.split(", ")?.take(2)?.joinToString(", ") ?: text)
    }

    /**
     * [query]: what (pizza, pharmacy, a coffee shop) or a place's name; around [lat] / [lon] when given (nearby, widening
     * 1.5 → 5 → 15 km), else by name anywhere. [openOnly]: only the ones open now (all of them when none is).
     */
    /**
     * [within] (owner: "it keeps finding things like 300 km away … nearby and in the area should limit the search radius; find the
     * nearest = a few, not too far away, sorted by closest"): "nearby" = at most [NEARBY_M] around the point, nothing further;
     * "nearest" = growing circles up to [NEAREST_M], the closest few; "" = any distance (a place by its name), nearest first.
     */
    suspend fun search(query: String, lat: Double?, lon: Double?, near: String, openOnly: Boolean, within: String = ""): Found {
        val term = term(query)
        if (term.isBlank()) throw IllegalStateException("what kind of place, or which one?")
        val point = lat != null && lon != null
        // A distance the owner named ("within 100 km", "in a region of 20 km"): meters, up to MAX_M.
        val named = within.toIntOrNull()?.coerceIn(200, MAX_M)
        val cap = (named ?: when (within) { "nearby" -> NEARBY_M; "nearest" -> NEAREST_M; else -> null }).takeIf { point }
        var found = emptyList<Place>()
        if (point) {
            val radii = when {
                named != null -> (listOf(1_500, 5_000, 15_000, 50_000).filter { it < named } + named)
                within == "nearby" -> listOf(1_500, NEARBY_M)
                within == "nearest" -> listOf(1_500, 5_000, 15_000, NEAREST_M)
                else -> listOf(1_500, 5_000, 15_000)
            }
            for (r in radii) {
                found = runCatching { around(term, lat!!, lon!!, r) }.getOrElse { if (r == radii.last()) throw it else emptyList() }
                if (found.size >= 3 || (found.isNotEmpty() && r >= 5_000)) break
            }
            // By name: inside the circle only when one was asked for (a box of the cap's size, bounded).
            if (found.isEmpty()) found = byName(query, lat, lon, cap)
        } else found = byName(query, null, null, null)
        if (cap != null) found = found.filter { (it.distanceM ?: Int.MAX_VALUE) <= cap }
        if (found.isEmpty()) return Found(emptyList(), lat, lon, near, "nothing called or like \"$query\" found" +
            (if (cap != null) " within ${distanceText(cap)}" else "") + if (near.isNotBlank()) " of $near" else "")
        val sorted = found.sortedWith(compareBy({ it.distanceM ?: Int.MAX_VALUE }, { it.name })).take(if (within == "nearest") 5 else 20)
        if (!openOnly) return Found(sorted, lat, lon, near)
        val open = sorted.filter { it.open == true }
        return if (open.isNotEmpty()) Found(open, lat, lon, near)
            else Found(sorted, lat, lon, near, "none of them is known to be open now: these are all of them, with their hours")
    }

    /** Overpass: names, cuisines and kinds of place matching [term] within [radius] m. */
    private suspend fun around(term: String, lat: Double, lon: Double, radius: Int): List<Place> {
        val a = "around:$radius,$lat,$lon"
        val safe = term.replace(Regex("[^\\p{L}\\p{N} '&.-]"), "").replace("\"", "")
        val kinds = KINDS[term] ?: listOf(null to "^${safe.replace(' ', '_')}$")
        val q = buildString {
            append("[out:json][timeout:20];(")
            append("nwr($a)[\"name\"~\"$safe\",i];")
            append("nwr($a)[\"cuisine\"~\"$safe\",i];")
            for ((k, v) in kinds) {
                val key = k ?: "^(amenity|shop|tourism|leisure|healthcare|office|craft|historic)$"
                if (k == null) append("nwr($a)[~\"$key\"~\"$v\",i];") else append("nwr($a)[\"$key\"~\"$v\",i];")
            }
            append(");out center tags 80;")
        }
        val o = BrainJson.parseToJsonElement(get(OVERPASS + "?data=" + q.encodeURLParameter())) as JsonObject
        return (o["elements"] as? JsonArray).orEmpty().mapNotNull { e ->
            val el = e as? JsonObject ?: return@mapNotNull null
            val tags = el["tags"] as? JsonObject ?: return@mapNotNull null
            val name = tags.s("name") ?: return@mapNotNull null
            val c = el["center"] as? JsonObject
            val plat = el.d("lat") ?: c?.d("lat") ?: return@mapNotNull null
            val plon = el.d("lon") ?: c?.d("lon") ?: return@mapNotNull null
            place("${el.s("type")}/${el.s("id")}", name, plat, plon, tags, null, lat, lon)
        }.distinctBy { it.name.lowercase() + (it.lat * 2000).roundToInt() + (it.lon * 2000).roundToInt() }
    }

    /** Nominatim: a place by name, nearer ones first when a point is known. */
    private suspend fun byName(query: String, lat: Double?, lon: Double?, capM: Int?): List<Place> {
        // ~111 km a degree: a box of the cap around the point, bounded (only inside it) when there is a cap.
        val d = if (capM != null) capM / 111_000.0 else 0.3
        val box = if (lat != null && lon != null) "&viewbox=${lon - d},${lat + d},${lon + d},${lat - d}" + (if (capM != null) "&bounded=1" else "") else ""
        val a = BrainJson.parseToJsonElement(get(NOMINATIM + "?format=jsonv2&limit=8&addressdetails=1&extratags=1$box&q=" + term(query).ifBlank { query.trim() }.encodeURLParameter())) as? JsonArray
        if (a.isNullOrEmpty()) return photon(query, lat, lon)
        return a.orEmpty().mapNotNull { e ->
            val o = e as? JsonObject ?: return@mapNotNull null
            val plat = o.d("lat") ?: return@mapNotNull null; val plon = o.d("lon") ?: return@mapNotNull null
            val tags = (o["extratags"] as? JsonObject) ?: JsonObject(emptyMap())
            val name = o.s("name")?.takeIf { it.isNotBlank() } ?: o.s("display_name")?.substringBefore(',') ?: return@mapNotNull null
            val kind = listOfNotNull(o.s("type")?.takeIf { it != "yes" })
                .joinToString().replace('_', ' ')
            val address = (o["address"] as? JsonObject)?.let { ad ->
                listOfNotNull(listOfNotNull(ad.s("road"), ad.s("house_number")).joinToString(" ").ifBlank { null },
                    ad.s("city") ?: ad.s("town") ?: ad.s("village"), ad.s("country")).joinToString(", ")
            } ?: o.s("display_name").orEmpty()
            place("${o.s("osm_type")}/${o.s("osm_id")}", name, plat, plon, tags, address.ifBlank { null }, lat, lon, kind)
        }
    }

    /**
     * Photon (komoot, OpenStreetMap data): finds names in other languages that Nominatim misses ("Polytechnic University of
     * Timisoara" = Universitatea Politehnica Timișoara). The hours and contacts come from the same objects through Overpass.
     */
    private suspend fun photon(query: String, lat: Double?, lon: Double?): List<Place> {
        val bias = if (lat != null && lon != null) "&lat=$lat&lon=$lon" else ""
        val o = runCatching { BrainJson.parseToJsonElement(get(PHOTON + "?limit=5&q=" + query.trim().encodeURLParameter() + bias)) as JsonObject }.getOrNull() ?: return emptyList()
        val hits = (o["features"] as? JsonArray).orEmpty().mapNotNull { f ->
            val fo = f as? JsonObject ?: return@mapNotNull null
            val p = fo["properties"] as? JsonObject ?: return@mapNotNull null
            val c = ((fo["geometry"] as? JsonObject)?.get("coordinates") as? JsonArray) ?: return@mapNotNull null
            val plon = (c.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            val plat = (c.getOrNull(1) as? kotlinx.serialization.json.JsonPrimitive)?.doubleOrNull ?: return@mapNotNull null
            Triple(p, plat, plon)
        }.take(3)
        if (hits.isEmpty()) return emptyList()
        // The OSM objects' own tags (opening_hours, phone…), one Overpass call for all of them.
        val ids = hits.mapNotNull { (p, _, _) -> val t = when (p.s("osm_type")) { "N" -> "node"; "W" -> "way"; "R" -> "relation"; else -> null }
            val id = p.s("osm_id"); if (t != null && id != null) "$t($id);" else null }
        val tagsById = runCatching {
            val r = BrainJson.parseToJsonElement(get(OVERPASS + "?data=" + "[out:json][timeout:15];(${ids.joinToString("")});out tags;".encodeURLParameter())) as JsonObject
            (r["elements"] as? JsonArray).orEmpty().mapNotNull { e -> (e as? JsonObject)?.let { el -> "${el.s("type")?.first()?.uppercaseChar()}${el.s("id")}" to (el["tags"] as? JsonObject ?: JsonObject(emptyMap())) } }.toMap()
        }.getOrDefault(emptyMap())
        return hits.mapNotNull { (p, plat, plon) ->
            val name = p.s("name") ?: return@mapNotNull null
            val tags = tagsById["${p.s("osm_type")}${p.s("osm_id")}"] ?: JsonObject(emptyMap())
            val address = listOfNotNull(listOfNotNull(p.s("street"), p.s("housenumber")).joinToString(" ").ifBlank { null },
                p.s("city"), p.s("country")).joinToString(", ")
            place("${p.s("osm_type")}/${p.s("osm_id")}", name, plat, plon, tags, address.ifBlank { null }, lat, lon, p.s("osm_value")?.replace('_', ' ').orEmpty())
        }
    }

    private fun place(id: String, name: String, lat: Double, lon: Double, tags: JsonObject, address: String?, fromLat: Double?, fromLon: Double?, kind0: String = ""): Place {
        val hours = tags.s("opening_hours").orEmpty()
        val (open, openText) = if (hours.isBlank()) null to "" else OpeningHours.now(hours, cronFields(clock()))
        val cuisine = tags.s("cuisine")?.replace('_', ' ')?.replace(";", ", ")
        val what = listOfNotNull(tags.s("amenity"), tags.s("shop"), tags.s("tourism"), tags.s("leisure"), tags.s("healthcare"), tags.s("office"))
            .firstOrNull()?.replace('_', ' ')
        val kind = listOfNotNull(cuisine, what ?: kind0.ifBlank { null }).joinToString(" ")
        val addr = address ?: listOfNotNull(
            listOfNotNull(tags.s("addr:street"), tags.s("addr:housenumber")).joinToString(" ").ifBlank { null },
            tags.s("addr:city")).joinToString(", ")
        return Place(id, name, lat, lon, kind, addr,
            phone = tags.s("phone") ?: tags.s("contact:phone") ?: "",
            email = tags.s("email") ?: tags.s("contact:email") ?: "",
            website = tags.s("website") ?: tags.s("contact:website") ?: tags.s("url") ?: "",
            hours = hours, open = open, openText = openText,
            distanceM = if (fromLat != null && fromLon != null) distance(fromLat, fromLon, lat, lon) else null,
            description = tags.s("description") ?: "")
    }

    companion object {
        /** "Nearby" / "in the area": this far at most. "The nearest": up to this. */
        const val NEARBY_M = 5_000
        const val NEAREST_M = 30_000
        /** The widest range one may name (Overpass gets slow and refuses beyond this). */
        const val MAX_M = 200_000

        /** "within 100 km", "in a 20 km radius", "in a region of 5 miles", "up to 800 m away" → meters (null = none named). */
        fun rangeOf(text: String): Int? {
            val m = RANGE.find(text) ?: return null
            val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null
            val u = m.groupValues[2].lowercase()
            val meters = when { u.startsWith("mi") -> n * 1609.0; u == "m" || u.startsWith("met") -> n; else -> n * 1000.0 }
            return meters.toInt().takeIf { it > 0 }
        }
        val RANGE = Regex("""\b(?:within|in a radius of|in a region of|in an area of|in a range of|up to|less than|under|at most|max(?:imum)?(?: of)?|in a|in an|inside)?\s*(\d+(?:[.,]\d+)?)\s*(km|kms|kilomet(?:er|re)s?|k|m|met(?:er|re)s?|mi|miles?)\b(?:\s*(?:radius|region|area|range|around( me| here)?|away|from (?:me|here)|of (?:me|here)))?""", RegexOption.IGNORE_CASE)
        private const val NOMINATIM = "https://nominatim.openstreetmap.org/search"
        private const val OVERPASS = "https://overpass-api.de/api/interpreter"
        private const val OVERPASS_MIRROR = "https://overpass.private.coffee/api/interpreter"
        private const val PHOTON = "https://photon.komoot.io/api/"

        /** Metres between two points (haversine). */
        fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Int {
            val r = 6_371_000.0
            fun rad(d: Double) = d * PI / 180
            val a = sin(rad(lat2 - lat1) / 2).let { it * it } + cos(rad(lat1)) * cos(rad(lat2)) * sin(rad(lon2 - lon1) / 2).let { it * it }
            return (2 * r * asin(sqrt(a))).roundToInt()
        }

        fun distanceText(m: Int?): String = when {
            m == null -> ""
            m < 1_000 -> "${(m / 10.0).roundToInt() * 10} m"
            else -> "${(m / 100.0).roundToInt() / 10.0} km"
        }

        /** "pizza places that are open nearby" → "pizza"; "pharmacies" → "pharmacy". */
        internal fun term(q: String): String {
            var t = " " + q.lowercase().replace(Regex("[?!.,]"), " ") + " "
            for (w in listOf("that are open", "which are open", "open now", "currently open", "right now", "near me", "near here", "nearby",
                    "around me", "around here", "close to me", "closest", "nearest", "near", "around", "in the area", "places", "place", "spots",
                    "spot", "some", "any", "good", "best", "the", "a", "an", "find", "me", "open", "are", "is", "there", "what", "where",
                    "tell", "if", "whether", "let", "know", "check", "see", "currently", "still", "today", "now", "in", "area", "my", "us", "by",
                    "this", "location", "here", "close", "one", "ones", "few", "couple", "of", "please", "show", "look", "for", "search", "can", "you"))
                t = t.replace(Regex("\\s${Regex.escape(w)}(?=\\s)"), " ")
            t = t.trim().replace(Regex("\\s+"), " ")
            fun single(w: String) = when {
                w.endsWith("ies") && w.length > 4 -> w.dropLast(3) + "y"
                w.endsWith("ses") || w.endsWith("shes") || w.endsWith("ches") -> w.dropLast(2)
                w.endsWith("s") && !w.endsWith("ss") && w.length > 3 -> w.dropLast(1)
                else -> w
            }
            return t.split(' ').let { ws -> (ws.dropLast(1) + single(ws.last())).joinToString(" ") }.trim()
        }

        /** Words for kinds of place → OSM tags (key, value regex). Anything else matches names, cuisines and kinds by itself. */
        private val KINDS: Map<String, List<Pair<String?, String>>> = buildMap {
            fun k(vararg words: String, tags: List<Pair<String?, String>>) { for (w in words) put(w, tags) }
            k("pizza", "pizzeria", tags = listOf("cuisine" to "pizza", "name" to "pizz"))
            k("coffee", "coffee shop", "cafe", "café", tags = listOf("amenity" to "^cafe$"))
            k("gas station", "petrol station", "fuel", "gas", tags = listOf("amenity" to "^fuel$"))
            k("pharmacy", "drugstore", "chemist", tags = listOf("amenity" to "^pharmacy$", "shop" to "^chemist$"))
            k("atm", "cash machine", tags = listOf("amenity" to "^atm$"))
            k("bank", tags = listOf("amenity" to "^bank$"))
            k("hospital", tags = listOf("amenity" to "^hospital$"))
            k("doctor", "clinic", tags = listOf("amenity" to "^(doctors|clinic)$"))
            k("dentist", tags = listOf("amenity" to "^dentist$"))
            k("supermarket", "grocery", "grocery store", "groceries", tags = listOf("shop" to "^(supermarket|convenience|greengrocer)$"))
            k("bakery", tags = listOf("shop" to "^bakery$"))
            k("bar", "pub", tags = listOf("amenity" to "^(bar|pub)$"))
            k("restaurant", "food", "somewhere to eat", "eat", tags = listOf("amenity" to "^(restaurant|fast_food)$"))
            k("fast food", tags = listOf("amenity" to "^fast_food$"))
            k("hotel", tags = listOf("tourism" to "^(hotel|guest_house|hostel)$"))
            k("parking", "car park", tags = listOf("amenity" to "^parking$"))
            k("park", tags = listOf("leisure" to "^park$"))
            k("gym", "fitness", tags = listOf("leisure" to "^fitness_centre$"))
            k("post office", tags = listOf("amenity" to "^post_office$"))
            k("museum", tags = listOf("tourism" to "^museum$"))
            k("cinema", "movie theater", tags = listOf("amenity" to "^cinema$"))
            k("charging station", "ev charger", tags = listOf("amenity" to "^charging_station$"))
            k("toilet", "restroom", tags = listOf("amenity" to "^toilets$"))
        }
    }
}

private fun JsonObject.s(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
private fun JsonObject.d(k: String) = (this[k] as? kotlinx.serialization.json.JsonPrimitive)?.let { it.doubleOrNull ?: it.contentOrNull?.toDoubleOrNull() }

/**
 * OSM `opening_hours`, the common part of it: "24/7"; rules split by ";", later ones replacing earlier ones for their
 * days; day lists and ranges (Mo-Fr, Sa,Su, Mo-Su); times and several ranges (08:00-12:00,13:00-17:00), past midnight
 * (22:00-02:00), "off" / "closed". PH, months, weeks and the like: unknown (null), never guessed.
 */
object OpeningHours {
    private val DAYS = listOf("su", "mo", "tu", "we", "th", "fr", "sa")

    /** [now] = cronFields: minute, hour, day of month, month, day of week (0 = Sunday). → open?, "open until 23:00". */
    fun now(hours: String, now: IntArray): Pair<Boolean?, String> {
        val h = hours.trim()
        if (h == "24/7" || h.equals("00:00-24:00", true) || h.equals("Mo-Su 00:00-24:00", true)) return true to "open 24/7"
        val week = week(h) ?: return null to ""
        val min = now[1] * 60 + now[0]
        val dow = now[4]
        val today = week[dow].orEmpty()
        val yesterday = week[(dow + 6) % 7].orEmpty()
        // A range past midnight yesterday (22:00-02:00) still covers the small hours.
        for ((a, b) in yesterday) if (b > 1440 && min < b - 1440) return true to "open until ${hm(b - 1440)}"
        for ((a, b) in today) if (min in a until b) return true to "open until ${hm(b)}"
        val later = today.filter { it.first > min }.minByOrNull { it.first }
        if (later != null) return false to "closed, opens at ${hm(later.first)}"
        for (i in 1..7) {
            val d = week[(dow + i) % 7].orEmpty().minByOrNull { it.first } ?: continue
            return false to "closed, opens ${if (i == 1) "tomorrow" else DAY_NAMES[(dow + i) % 7]} at ${hm(d.first)}"
        }
        return false to "closed"
    }

    private val DAY_NAMES = listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")
    private fun hm(m: Int) = "${(m / 60) % 24}".padStart(2, '0') + ":" + "${m % 60}".padStart(2, '0')

    /** Minutes from midnight for each day of the week (0 = Sunday), or null when a rule isn't understood. */
    internal fun week(h: String): Array<List<Pair<Int, Int>>?>? {
        val week = arrayOfNulls<List<Pair<Int, Int>>>(7)
        for (rule0 in h.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            val rule = rule0.replace(Regex("\\s*-\\s*"), "-").replace(Regex("\\s*,\\s*"), ",")
            val m = Regex("""^((?:(?:Mo|Tu|We|Th|Fr|Sa|Su)(?:-(?:Mo|Tu|We|Th|Fr|Sa|Su))?,?)+)?\s*(.*)$""", RegexOption.IGNORE_CASE).find(rule) ?: return null
            val daysPart = m.groupValues[1].trimEnd(',')
            val rest = m.groupValues[2].trim().trim('"')
            val days = if (daysPart.isEmpty()) (0..6).toList() else daysPart.split(',').flatMap { part ->
                val ends = part.lowercase().split('-').map { DAYS.indexOf(it) }
                if (ends.any { it < 0 }) return null
                if (ends.size == 1) listOf(ends[0]) else generateSequence(ends[0]) { (it + 1) % 7 }.takeWhile { true }.take(((ends[1] - ends[0] + 7) % 7) + 1).toList()
            }
            val spans: List<Pair<Int, Int>> = when {
                rest.isEmpty() -> listOf(0 to 1440)
                rest.equals("off", true) || rest.equals("closed", true) -> emptyList()
                else -> rest.split(',').map { r ->
                    val t = Regex("""^(\d{1,2}):(\d{2})-(\d{1,2}):(\d{2})\+?$""").find(r.trim())
                    val open = Regex("""^(\d{1,2}):(\d{2})\+$""").find(r.trim())
                    when {
                        t != null -> {
                            val a = t.groupValues[1].toInt() * 60 + t.groupValues[2].toInt()
                            var b = t.groupValues[3].toInt() * 60 + t.groupValues[4].toInt()
                            if (b <= a) b += 1440
                            a to b
                        }
                        open != null -> (open.groupValues[1].toInt() * 60 + open.groupValues[2].toInt()) to 1440
                        else -> return null
                    }
                }
            }
            for (d in days) week[d] = spans
        }
        return week
    }
}
