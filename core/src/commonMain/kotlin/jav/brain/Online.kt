package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToInt

/**
 * Exchange rates and weather for "this Jav" (owner: an exchange rate capability, a weather one). Free services with no
 * key: the European Central Bank's daily rates through Frankfurter, Open-Meteo for weather and place names. Only the
 * currency codes / the place name go out.
 */
class Online(private val config: () -> BrainConfig, private val clock: () -> Long) {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 12_000; connectTimeoutMillis = 6_000 }
        expectSuccess = false
    }

    private suspend fun json(url: String): JsonObject {
        val r = http.get(url) { header("User-Agent", "Jav/0.1 (local voice assistant)"); header("Accept", "application/json") }
        val body = r.bodyAsText()
        if (r.status.value !in 200..299) throw IllegalStateException("the service answered ${r.status.value}: ${body.take(200)}")
        return BrainJson.parseToJsonElement(body) as JsonObject
    }

    // ------------------------------------------------------------------ exchange rates

    class CurrencyException(message: String) : Exception(message)

    private val rates = HashMap<String, Pair<Long, JsonObject>>()

    /** "50 EUR = 267.45 RON (European Central Bank, 2026-12-24)". [amount] may be 1 for "the rate". */
    suspend fun exchange(amount: Double, from: String, to: String): String {
        val a = currency(from); val b = currency(to)
        if (a == b) return "${UnitConvert.format(amount)} $a = ${UnitConvert.format(amount)} $b"
        val now = clock()
        val o = rates[a]?.takeIf { now - it.first < 3_600_000 }?.second
            ?: json("https://api.frankfurter.dev/v1/latest?base=$a").also { rates[a] = now to it }
        val rate = ((o["rates"] as? JsonObject)?.get(b))?.jsonPrimitive?.doubleOrNull
            ?: throw CurrencyException("no rate for $a to $b (the European Central Bank lists about 30 main currencies, no crypto)")
        val date = o["date"]?.jsonPrimitive?.contentOrNull ?: ""
        val source = "European Central Bank, $date"
        return if (amount == 1.0) "1 $a = ${UnitConvert.format(rate)} $b ($source)"
            else "${money(amount)} $a = ${money(amount * rate)} $b (1 $a = ${UnitConvert.format(rate)} $b; $source)"
    }

    private fun money(v: Double) = if (v >= 100) MathEval.format(kotlin.math.round(v * 100) / 100) else UnitConvert.format(v)

    private val currencyNames = mapOf(
        "euro" to "EUR", "eur" to "EUR", "€" to "EUR",
        "dollar" to "USD", "us dollar" to "USD", "american dollar" to "USD", "buck" to "USD", "usd" to "USD", "$" to "USD",
        "leu" to "RON", "lei" to "RON", "romanian leu" to "RON", "romanian lei" to "RON", "ron" to "RON",
        "pound" to "GBP", "british pound" to "GBP", "pound sterling" to "GBP", "sterling" to "GBP", "quid" to "GBP", "£" to "GBP",
        "yen" to "JPY", "japanese yen" to "JPY", "¥" to "JPY", "swiss franc" to "CHF", "franc" to "CHF",
        "yuan" to "CNY", "renminbi" to "CNY", "chinese yuan" to "CNY", "rupee" to "INR", "indian rupee" to "INR",
        "canadian dollar" to "CAD", "australian dollar" to "AUD", "new zealand dollar" to "NZD", "hong kong dollar" to "HKD",
        "singapore dollar" to "SGD", "zloty" to "PLN", "polish zloty" to "PLN", "forint" to "HUF", "hungarian forint" to "HUF",
        "koruna" to "CZK", "czech koruna" to "CZK", "crown" to "CZK", "swedish krona" to "SEK", "krona" to "SEK",
        "norwegian krone" to "NOK", "danish krone" to "DKK", "krone" to "DKK", "lira" to "TRY", "turkish lira" to "TRY",
        "real" to "BRL", "brazilian real" to "BRL", "reais" to "BRL", "mexican peso" to "MXN", "peso" to "MXN",
        "won" to "KRW", "korean won" to "KRW", "rand" to "ZAR", "shekel" to "ILS", "lev" to "BGN", "leva" to "BGN",
        "bulgarian lev" to "BGN", "ringgit" to "MYR", "baht" to "THB", "rupiah" to "IDR", "philippine peso" to "PHP",
        "icelandic krona" to "ISK",
    )

    private fun currency(name: String): String {
        val n = name.trim().lowercase().removeSuffix(".").replace(Regex("\\s+"), " ")
        if (Regex("[a-z]{3}").matches(n) && currencyNames[n] == null && n !in setOf("lei", "leu", "won", "yen")) return n.uppercase()
        return currencyNames[n] ?: currencyNames[n.removeSuffix("s")] ?: currencyNames[n.removeSuffix("es")]
            ?: throw CurrencyException("unknown currency \"$name\" (use its code, e.g. EUR, USD, RON)")
    }

    // ------------------------------------------------------------------ weather

    /** Current weather and the week ahead at [place] (default: the home location in the settings), as words. */
    /** What the apps draw next to a weather answer (owner: "an icon representing the current weather"): hidden from the model. */
    @kotlinx.serialization.Serializable
    data class WeatherNow(val code: Int, val day: Boolean, val temp: Int?, val place: String, val sky: String)

    suspend fun weather(place: String?): String = weatherWithIcon(place).first

    suspend fun weatherWithIcon(place: String?): Pair<String, WeatherNow?> {
        val where = place?.trim()?.takeIf { it.isNotEmpty() && it.lowercase() !in setOf("here", "home", "my location", "outside") }
            ?: config().location.trim().ifEmpty { throw IllegalStateException("no place given and no home location set: ask the owner which city (or they set it in Settings → Location)") }
        val g = ((json("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name=" +
            where.substringBefore(',').trim().encodeURLParameter())["results"]) as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw IllegalStateException("couldn't find a place called \"$where\"")
        fun s(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.contentOrNull
        fun d(o: JsonObject, k: String) = o[k]?.jsonPrimitive?.doubleOrNull
        val name = listOfNotNull(s(g, "name"), s(g, "country")).joinToString(", ")
        val w = json("https://api.open-meteo.com/v1/forecast?latitude=${d(g, "latitude")}&longitude=${d(g, "longitude")}" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m,precipitation,is_day" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,sunrise,sunset" +
            "&timezone=auto&forecast_days=7")
        val c = w["current"] as JsonObject
        val daily = w["daily"] as JsonObject
        fun col(k: String) = (daily[k] as? JsonArray).orEmpty()
        val days = col("time").map { it.jsonPrimitive.content }
        val nowCode = d(c, "weather_code")?.toInt()
        val icon = nowCode?.let { WeatherNow(it, d(c, "is_day")?.toInt() != 0, d(c, "temperature_2m")?.roundToInt(), name, sky(it)) }
        return buildString {
            append("$name now (${s(c, "time")?.substringAfter('T')}): ${d(c, "temperature_2m")?.roundToInt()} °C, feels like ${d(c, "apparent_temperature")?.roundToInt()} °C, ")
            append("${sky(d(c, "weather_code")?.toInt())}, wind ${d(c, "wind_speed_10m")?.roundToInt()} km/h, humidity ${d(c, "relative_humidity_2m")?.roundToInt()} %.")
            days.forEachIndexed { i, day ->
                val label = when (i) { 0 -> "Today"; 1 -> "Tomorrow"; else -> weekday(day) } + " ($day)"
                val lo = col("temperature_2m_min").getOrNull(i)?.jsonPrimitive?.doubleOrNull?.roundToInt()
                val hi = col("temperature_2m_max").getOrNull(i)?.jsonPrimitive?.doubleOrNull?.roundToInt()
                val rain = col("precipitation_probability_max").getOrNull(i)?.jsonPrimitive?.doubleOrNull?.roundToInt()
                val code = col("weather_code").getOrNull(i)?.jsonPrimitive?.doubleOrNull?.toInt()
                append("\n$label: ${sky(code)}, $lo to $hi °C" + (if (rain != null && rain > 0) ", $rain % chance of rain or snow" else ""))
                if (i == 0) {
                    col("sunrise").getOrNull(0)?.jsonPrimitive?.contentOrNull?.substringAfter('T')?.let { append(", sunrise $it") }
                    col("sunset").getOrNull(0)?.jsonPrimitive?.contentOrNull?.substringAfter('T')?.let { append(", sunset $it") }
                }
            }
        } to icon
    }

    private fun weekday(isoDate: String): String = runCatching {
        val (y, m, d) = isoDate.split('-').map { it.toInt() }
        // Zeller-style day of week (no java.time in common code).
        val t = intArrayOf(0, 3, 2, 5, 0, 3, 5, 1, 4, 6, 2, 4)
        val yy = if (m < 3) y - 1 else y
        listOf("Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday")[(yy + yy / 4 - yy / 100 + yy / 400 + t[m - 1] + d) % 7]
    }.getOrDefault(isoDate)

    /** WMO weather codes in words. */
    private fun sky(code: Int?): String = when (code) {
        0 -> "clear sky"; 1 -> "mostly clear"; 2 -> "partly cloudy"; 3 -> "overcast"
        45, 48 -> "fog"; 51, 53, 55 -> "drizzle"; 56, 57 -> "freezing drizzle"
        61 -> "light rain"; 63 -> "rain"; 65 -> "heavy rain"; 66, 67 -> "freezing rain"
        71 -> "light snow"; 73 -> "snow"; 75 -> "heavy snow"; 77 -> "snow grains"
        80 -> "light showers"; 81 -> "showers"; 82 -> "violent showers"; 85, 86 -> "snow showers"
        95 -> "thunderstorm"; 96, 99 -> "thunderstorm with hail"
        else -> "unknown"
    }
}
