package jav.brain

import java.text.Normalizer
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Place names → time zones: every city of the tz database, then the tables below. */
private object Zones {
    fun key(s: String) = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
        .replace(Regex("[^a-z0-9+:,\\- ]"), " ").replace(Regex("\\s*,\\s*"), ", ").replace(Regex("\\s+"), " ").trim()

    /** "new york" → America/New_York, from the database's own city names. */
    val cities: Map<String, String> by lazy {
        ZoneId.getAvailableZoneIds().filter { '/' in it && !it.startsWith("Etc/") && !it.startsWith("SystemV/") && !it.startsWith("US/") }
            .sortedBy { if (it.startsWith("America/") || it.startsWith("Europe/") || it.startsWith("Asia/")) 0 else 1 }
            .associateBy { key(it.substringAfterLast('/').replace('_', ' ')) }.let { m -> m.toMutableMap().also { it.keys.retainAll { k -> k.isNotEmpty() } } }
            .let { m -> HashMap<String, String>().apply { m.forEach { (k, v) -> putIfAbsent(k, v) } } }
    }

    // Countries (the capital's zone; large ones by the zone most people live in), regions, states, big cities not in the database.
    val names: Map<String, String> = mapOf(
        // Europe
        "uk" to "Europe/London", "united kingdom" to "Europe/London", "britain" to "Europe/London", "great britain" to "Europe/London", "england" to "Europe/London",
        "scotland" to "Europe/London", "wales" to "Europe/London", "northern ireland" to "Europe/London", "manchester" to "Europe/London", "edinburgh" to "Europe/London",
        "ireland" to "Europe/Dublin", "portugal" to "Europe/Lisbon", "porto" to "Europe/Lisbon", "spain" to "Europe/Madrid", "barcelona" to "Europe/Madrid",
        "valencia" to "Europe/Madrid", "seville" to "Europe/Madrid", "france" to "Europe/Paris", "lyon" to "Europe/Paris", "marseille" to "Europe/Paris", "nice" to "Europe/Paris",
        "belgium" to "Europe/Brussels", "netherlands" to "Europe/Amsterdam", "holland" to "Europe/Amsterdam", "rotterdam" to "Europe/Amsterdam",
        "germany" to "Europe/Berlin", "munich" to "Europe/Berlin", "frankfurt" to "Europe/Berlin", "hamburg" to "Europe/Berlin", "cologne" to "Europe/Berlin",
        "switzerland" to "Europe/Zurich", "geneva" to "Europe/Zurich", "austria" to "Europe/Vienna", "italy" to "Europe/Rome", "milan" to "Europe/Rome",
        "venice" to "Europe/Rome", "naples" to "Europe/Rome", "florence" to "Europe/Rome", "denmark" to "Europe/Copenhagen", "norway" to "Europe/Oslo",
        "sweden" to "Europe/Stockholm", "finland" to "Europe/Helsinki", "iceland" to "Atlantic/Reykjavik", "poland" to "Europe/Warsaw", "krakow" to "Europe/Warsaw",
        "czech republic" to "Europe/Prague", "czechia" to "Europe/Prague", "slovakia" to "Europe/Bratislava", "hungary" to "Europe/Budapest",
        "romania" to "Europe/Bucharest", "cluj" to "Europe/Bucharest", "cluj napoca" to "Europe/Bucharest", "iasi" to "Europe/Bucharest", "timisoara" to "Europe/Bucharest",
        "brasov" to "Europe/Bucharest", "constanta" to "Europe/Bucharest", "moldova" to "Europe/Chisinau", "bulgaria" to "Europe/Sofia", "greece" to "Europe/Athens",
        "serbia" to "Europe/Belgrade", "croatia" to "Europe/Zagreb", "slovenia" to "Europe/Ljubljana", "bosnia" to "Europe/Sarajevo", "albania" to "Europe/Tirane",
        "north macedonia" to "Europe/Skopje", "montenegro" to "Europe/Podgorica", "ukraine" to "Europe/Kyiv", "kiev" to "Europe/Kyiv", "odesa" to "Europe/Kyiv",
        "lviv" to "Europe/Kyiv", "belarus" to "Europe/Minsk", "lithuania" to "Europe/Vilnius", "latvia" to "Europe/Riga", "estonia" to "Europe/Tallinn",
        "russia" to "Europe/Moscow", "saint petersburg" to "Europe/Moscow", "st petersburg" to "Europe/Moscow", "turkey" to "Europe/Istanbul", "ankara" to "Europe/Istanbul",
        "cyprus" to "Asia/Nicosia", "malta" to "Europe/Malta", "luxembourg" to "Europe/Luxembourg", "monaco" to "Europe/Monaco",
        // Americas
        "usa" to "America/New_York", "us" to "America/New_York", "united states" to "America/New_York", "america" to "America/New_York",
        "east coast" to "America/New_York", "west coast" to "America/Los_Angeles", "washington dc" to "America/New_York", "washington d c" to "America/New_York",
        "boston" to "America/New_York", "miami" to "America/New_York", "atlanta" to "America/New_York", "philadelphia" to "America/New_York", "orlando" to "America/New_York",
        "pittsburgh" to "America/New_York", "baltimore" to "America/New_York", "charlotte" to "America/New_York", "dallas" to "America/Chicago", "houston" to "America/Chicago",
        "austin" to "America/Chicago", "san antonio" to "America/Chicago", "new orleans" to "America/Chicago", "minneapolis" to "America/Chicago", "nashville" to "America/Chicago",
        "st louis" to "America/Chicago", "kansas city" to "America/Chicago", "san francisco" to "America/Los_Angeles", "seattle" to "America/Los_Angeles",
        "san diego" to "America/Los_Angeles", "las vegas" to "America/Los_Angeles", "portland" to "America/Los_Angeles", "san jose" to "America/Los_Angeles",
        "silicon valley" to "America/Los_Angeles", "hollywood" to "America/Los_Angeles", "salt lake city" to "America/Denver", "albuquerque" to "America/Denver",
        "honolulu" to "Pacific/Honolulu", "hawaii" to "Pacific/Honolulu", "alaska" to "America/Anchorage",
        "california" to "America/Los_Angeles", "texas" to "America/Chicago", "florida" to "America/New_York", "new york state" to "America/New_York", "illinois" to "America/Chicago",
        "washington state" to "America/Los_Angeles", "oregon" to "America/Los_Angeles", "nevada" to "America/Los_Angeles", "arizona" to "America/Phoenix",
        "colorado" to "America/Denver", "utah" to "America/Denver", "georgia state" to "America/New_York", "massachusetts" to "America/New_York", "michigan" to "America/Detroit",
        "ohio" to "America/New_York", "pennsylvania" to "America/New_York", "virginia" to "America/New_York", "new jersey" to "America/New_York", "tennessee" to "America/Chicago",
        "canada" to "America/Toronto", "ottawa" to "America/Toronto", "montreal" to "America/Toronto", "quebec" to "America/Toronto", "calgary" to "America/Edmonton",
        "alberta" to "America/Edmonton", "british columbia" to "America/Vancouver", "ontario" to "America/Toronto", "newfoundland" to "America/St_Johns",
        "mexico" to "America/Mexico_City", "guadalajara" to "America/Mexico_City", "cancun" to "America/Cancun", "brazil" to "America/Sao_Paulo", "rio de janeiro" to "America/Sao_Paulo",
        "rio" to "America/Sao_Paulo", "brasilia" to "America/Sao_Paulo", "argentina" to "America/Argentina/Buenos_Aires", "chile" to "America/Santiago", "peru" to "America/Lima",
        "colombia" to "America/Bogota", "medellin" to "America/Bogota", "venezuela" to "America/Caracas", "ecuador" to "America/Guayaquil", "quito" to "America/Guayaquil",
        "bolivia" to "America/La_Paz", "uruguay" to "America/Montevideo", "paraguay" to "America/Asuncion", "cuba" to "America/Havana", "jamaica" to "America/Jamaica",
        "dominican republic" to "America/Santo_Domingo", "puerto rico" to "America/Puerto_Rico", "costa rica" to "America/Costa_Rica", "panama" to "America/Panama",
        "guatemala" to "America/Guatemala",
        // Asia, Middle East
        "china" to "Asia/Shanghai", "beijing" to "Asia/Shanghai", "shenzhen" to "Asia/Shanghai", "guangzhou" to "Asia/Shanghai", "japan" to "Asia/Tokyo", "osaka" to "Asia/Tokyo",
        "kyoto" to "Asia/Tokyo", "south korea" to "Asia/Seoul", "korea" to "Asia/Seoul", "busan" to "Asia/Seoul", "north korea" to "Asia/Pyongyang", "taiwan" to "Asia/Taipei",
        "india" to "Asia/Kolkata", "delhi" to "Asia/Kolkata", "new delhi" to "Asia/Kolkata", "mumbai" to "Asia/Kolkata", "bombay" to "Asia/Kolkata", "bangalore" to "Asia/Kolkata",
        "bengaluru" to "Asia/Kolkata", "chennai" to "Asia/Kolkata", "hyderabad" to "Asia/Kolkata", "pakistan" to "Asia/Karachi", "islamabad" to "Asia/Karachi", "lahore" to "Asia/Karachi",
        "bangladesh" to "Asia/Dhaka", "nepal" to "Asia/Kathmandu", "sri lanka" to "Asia/Colombo", "thailand" to "Asia/Bangkok", "phuket" to "Asia/Bangkok", "vietnam" to "Asia/Ho_Chi_Minh",
        "hanoi" to "Asia/Bangkok", "saigon" to "Asia/Ho_Chi_Minh", "cambodia" to "Asia/Phnom_Penh", "malaysia" to "Asia/Kuala_Lumpur", "indonesia" to "Asia/Jakarta",
        "bali" to "Asia/Makassar", "philippines" to "Asia/Manila", "uae" to "Asia/Dubai", "united arab emirates" to "Asia/Dubai", "abu dhabi" to "Asia/Dubai",
        "saudi arabia" to "Asia/Riyadh", "mecca" to "Asia/Riyadh", "qatar" to "Asia/Qatar", "doha" to "Asia/Qatar", "kuwait" to "Asia/Kuwait", "israel" to "Asia/Jerusalem",
        "tel aviv" to "Asia/Jerusalem", "iran" to "Asia/Tehran", "iraq" to "Asia/Baghdad", "jordan" to "Asia/Amman", "lebanon" to "Asia/Beirut", "syria" to "Asia/Damascus",
        "afghanistan" to "Asia/Kabul", "kazakhstan" to "Asia/Almaty", "uzbekistan" to "Asia/Tashkent", "georgia" to "Asia/Tbilisi", "armenia" to "Asia/Yerevan",
        "azerbaijan" to "Asia/Baku", "mongolia" to "Asia/Ulaanbaatar", "myanmar" to "Asia/Yangon",
        // Africa
        "egypt" to "Africa/Cairo", "morocco" to "Africa/Casablanca", "marrakech" to "Africa/Casablanca", "algeria" to "Africa/Algiers", "tunisia" to "Africa/Tunis",
        "nigeria" to "Africa/Lagos", "abuja" to "Africa/Lagos", "ghana" to "Africa/Accra", "kenya" to "Africa/Nairobi", "ethiopia" to "Africa/Addis_Ababa",
        "tanzania" to "Africa/Dar_es_Salaam", "south africa" to "Africa/Johannesburg", "cape town" to "Africa/Johannesburg", "pretoria" to "Africa/Johannesburg",
        "senegal" to "Africa/Dakar", "uganda" to "Africa/Kampala", "rwanda" to "Africa/Kigali", "zimbabwe" to "Africa/Harare", "angola" to "Africa/Luanda",
        // Oceania
        "australia" to "Australia/Sydney", "canberra" to "Australia/Sydney", "queensland" to "Australia/Brisbane", "new south wales" to "Australia/Sydney",
        "victoria australia" to "Australia/Melbourne", "western australia" to "Australia/Perth", "new zealand" to "Pacific/Auckland", "wellington" to "Pacific/Auckland",
        "fiji" to "Pacific/Fiji",
        // Abbreviations and names of zones
        "utc" to "UTC", "gmt" to "UTC", "zulu" to "UTC", "est" to "America/New_York", "edt" to "America/New_York", "eastern" to "America/New_York", "eastern time" to "America/New_York",
        "cst" to "America/Chicago", "cdt" to "America/Chicago", "central" to "America/Chicago", "central time" to "America/Chicago", "mst" to "America/Denver",
        "mdt" to "America/Denver", "mountain time" to "America/Denver", "pst" to "America/Los_Angeles", "pdt" to "America/Los_Angeles", "pacific" to "America/Los_Angeles",
        "pacific time" to "America/Los_Angeles", "cet" to "Europe/Paris", "cest" to "Europe/Paris", "central european time" to "Europe/Paris", "eet" to "Europe/Athens",
        "eest" to "Europe/Athens", "eastern european time" to "Europe/Athens", "wet" to "Europe/Lisbon", "bst" to "Europe/London", "ist" to "Asia/Kolkata",
        "jst" to "Asia/Tokyo", "kst" to "Asia/Seoul", "aest" to "Australia/Sydney", "aedt" to "Australia/Sydney", "nzst" to "Pacific/Auckland", "msk" to "Europe/Moscow",
    )

    fun find(place: String): ZoneId? {
        var k = key(place).removePrefix("the ").removePrefix("in ").trim()
        Regex("""^(?:utc|gmt)\s*([+-])\s*(\d{1,2})(?::?(\d{2}))?$""").find(k)?.let { m ->
            val h = m.groupValues[2].toInt(); val mi = m.groupValues[3].ifEmpty { "0" }.toInt()
            if (h > 14 || mi > 59) return null
            val sign = if (m.groupValues[1] == "-") -1 else 1
            return ZoneOffset.ofHoursMinutes(sign * h, sign * mi)
        }
        for (v in listOf(k, k.removeSuffix(" city").trim(), k.substringBefore(",").trim(), k.replace("saint ", "st ").trim())) {
            (names[v] ?: cities[v])?.let { return runCatching { ZoneId.of(it) }.getOrNull() }
        }
        // "Paris, France", "Austin Texas": the first part that's known.
        for (part in k.split(",", " in ").map { it.trim() }.filter { it.isNotEmpty() }) (names[part] ?: cities[part])?.let { return runCatching { ZoneId.of(it) }.getOrNull() }
        // "Paris France", "Austin Texas USA": the longest known start.
        val w = k.replace(",", "").split(' ')
        for (n in w.size - 1 downTo 1) w.take(n).joinToString(" ").let { p -> (names[p] ?: cities[p])?.let { return runCatching { ZoneId.of(it) }.getOrNull() } }
        return null
    }
}

internal actual fun placeTime(place: String, epochMs: Long): PlaceTime? {
    val zone = Zones.find(place) ?: return null
    val now = Instant.ofEpochMilli(epochMs)
    val there = now.atZone(zone)
    val here = now.atZone(ZoneId.systemDefault())
    val ahead = (there.offset.totalSeconds - here.offset.totalSeconds) / 60
    val shift = ChronoUnit.DAYS.between(here.toLocalDate(), there.toLocalDate()).toInt()
    val shown = place.trim().split(Regex("\\s+")).joinToString(" ") { w ->
        if (w.length <= 4 && w.all { it.isLetter() } && Zones.names[w.lowercase()]?.let { w.lowercase() in setOf("utc", "gmt", "est", "edt", "cst", "cdt", "mst", "mdt", "pst", "pdt", "cet", "cest", "eet", "eest", "wet", "bst", "ist", "jst", "kst", "aest", "aedt", "nzst", "msk", "uae", "usa", "uk", "us") } == true) w.uppercase()
        else w.replaceFirstChar { it.titlecase(Locale.ROOT) }
    }
    return PlaceTime(shown, zone.id, there.format(DateTimeFormatter.ofPattern("HH:mm")), there.format(DateTimeFormatter.ofPattern("EEEE d MMMM", Locale.ENGLISH)), shift, ahead)
}
