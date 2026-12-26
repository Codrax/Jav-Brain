package jav.brain

import kotlin.math.*

/**
 * "this Jav" units.convert (owner: a unit convert plugin): length, mass, volume, temperature, speed, area, time,
 * data, energy, pressure, power. Names as people say them ("miles", "km", "degrees Fahrenheit", "square feet").
 * No currencies (they change: web.search).
 */
object UnitConvert {
    class UnitException(message: String) : Exception(message)

    private class U(val dim: String, val factor: Double, val name: String, val offset: Double = 0.0)

    private val units = HashMap<String, U>()
    private fun def(dim: String, factor: Double, name: String, vararg aliases: String, offset: Double = 0.0) {
        val u = U(dim, factor, name, offset)
        (aliases.toList() + name).forEach { units[it.lowercase()] = u }
    }

    init {
        // length (m)
        def("length", 1.0, "meters", "m", "meter", "metre", "metres")
        def("length", 1000.0, "kilometers", "km", "kilometer", "kilometre", "kilometres", "k")
        def("length", 0.01, "centimeters", "cm", "centimeter", "centimetre", "centimetres")
        def("length", 0.001, "millimeters", "mm", "millimeter", "millimetre", "millimetres")
        def("length", 1e-6, "micrometers", "µm", "um", "micrometer", "micron", "microns")
        def("length", 1609.344, "miles", "mi", "mile")
        def("length", 0.9144, "yards", "yd", "yard")
        def("length", 0.3048, "feet", "ft", "foot")
        def("length", 0.0254, "inches", "inch", "\"")
        def("length", 1852.0, "nautical miles", "nmi", "nautical mile")
        def("length", 9.4607e15, "light years", "ly", "light year", "lightyear", "lightyears")
        // mass (kg)
        def("mass", 1.0, "kilograms", "kg", "kilogram", "kilo", "kilos")
        def("mass", 0.001, "grams", "g", "gram", "gramme", "grammes")
        def("mass", 1e-6, "milligrams", "mg", "milligram")
        def("mass", 1000.0, "tonnes", "t", "tonne", "metric ton", "metric tons")
        def("mass", 0.45359237, "pounds", "lb", "lbs", "pound")
        def("mass", 0.028349523125, "ounces", "oz", "ounce")
        def("mass", 6.35029318, "stone", "st", "stones")
        def("mass", 907.18474, "US tons", "ton", "tons", "short ton", "short tons")
        // volume (m³)
        def("volume", 0.001, "liters", "l", "liter", "litre", "litres")
        def("volume", 1e-6, "milliliters", "ml", "milliliter", "millilitre", "millilitres", "cc")
        def("volume", 1e-5, "centiliters", "cl", "centiliter", "centilitre")
        def("volume", 1e-4, "deciliters", "dl", "deciliter", "decilitre")
        def("volume", 1.0, "cubic meters", "m3", "m³", "cubic meter", "cubic metre", "cubic metres")
        def("volume", 0.003785411784, "gallons", "gal", "gallon", "us gallon", "us gallons")
        def("volume", 0.00454609, "imperial gallons", "imperial gallon", "uk gallon", "uk gallons")
        def("volume", 0.000473176473, "pints", "pt", "pint", "us pint", "us pints")
        def("volume", 0.000946352946, "quarts", "qt", "quart")
        def("volume", 0.0002365882365, "cups", "cup")
        def("volume", 2.95735295625e-5, "fluid ounces", "fl oz", "floz", "fluid ounce")
        def("volume", 1.478676478125e-5, "tablespoons", "tbsp", "tablespoon")
        def("volume", 4.92892159375e-6, "teaspoons", "tsp", "teaspoon")
        // temperature (kelvin = value * factor + offset)
        def("temperature", 1.0, "degrees Celsius", "c", "°c", "celsius", "centigrade", "degree celsius", "degrees celsius", "degrees c", offset = 273.15)
        def("temperature", 5.0 / 9, "degrees Fahrenheit", "f", "°f", "fahrenheit", "degree fahrenheit", "degrees fahrenheit", "degrees f", offset = 459.67 * 5 / 9)
        def("temperature", 1.0, "kelvin", "kelvins", "degrees kelvin")
        // speed (m/s)
        def("speed", 1.0, "meters per second", "m/s", "meter per second", "metres per second", "mps")
        def("speed", 1 / 3.6, "kilometers per hour", "km/h", "kmh", "kph", "kilometer per hour", "kilometres per hour", "kilometre per hour")
        def("speed", 0.44704, "miles per hour", "mph", "mile per hour")
        def("speed", 0.514444, "knots", "kn", "knot", "kt")
        def("speed", 0.3048, "feet per second", "ft/s", "fps")
        // area (m²)
        def("area", 1.0, "square meters", "m2", "m²", "sq m", "square meter", "square metre", "square metres")
        def("area", 1e6, "square kilometers", "km2", "km²", "sq km", "square kilometer", "square kilometre", "square kilometres")
        def("area", 0.0001, "square centimeters", "cm2", "cm²", "square centimeter", "square centimetre")
        def("area", 10000.0, "hectares", "ha", "hectare")
        def("area", 4046.8564224, "acres", "acre", "ac")
        def("area", 0.09290304, "square feet", "ft2", "ft²", "sq ft", "square foot")
        def("area", 0.00064516, "square inches", "in2", "in²", "sq in", "square inch")
        def("area", 2589988.110336, "square miles", "mi2", "mi²", "sq mi", "square mile")
        // time (s)
        def("time", 1.0, "seconds", "s", "sec", "secs", "second")
        def("time", 0.001, "milliseconds", "ms", "millisecond")
        def("time", 60.0, "minutes", "min", "mins", "minute")
        def("time", 3600.0, "hours", "h", "hr", "hrs", "hour")
        def("time", 86400.0, "days", "d", "day")
        def("time", 604800.0, "weeks", "wk", "week")
        def("time", 2629800.0, "months", "month")
        def("time", 31557600.0, "years", "yr", "yrs", "year")
        // data (bytes; KB = 1000, KiB = 1024)
        def("data", 1.0, "bytes", "b", "byte")
        def("data", 0.125, "bits", "bit")
        def("data", 1e3, "kilobytes", "kb", "kilobyte")
        def("data", 1e6, "megabytes", "mb", "megabyte", "megs")
        def("data", 1e9, "gigabytes", "gb", "gigabyte", "gigs")
        def("data", 1e12, "terabytes", "tb", "terabyte")
        def("data", 1024.0, "kibibytes", "kib", "kibibyte")
        def("data", 1048576.0, "mebibytes", "mib", "mebibyte")
        def("data", 1073741824.0, "gibibytes", "gib", "gibibyte")
        def("data", 1099511627776.0, "tebibytes", "tib", "tebibyte")
        def("data", 125.0, "kilobits", "kbit", "kilobit")
        def("data", 125000.0, "megabits", "mbit", "megabit")
        def("data", 1.25e8, "gigabits", "gbit", "gigabit")
        // energy (J)
        def("energy", 1.0, "joules", "j", "joule")
        def("energy", 1000.0, "kilojoules", "kj", "kilojoule")
        def("energy", 4.184, "calories", "cal", "calorie")
        def("energy", 4184.0, "kilocalories", "kcal", "kilocalorie", "food calories")
        def("energy", 3600.0, "watt hours", "wh", "watt hour", "watt-hour", "watt-hours")
        def("energy", 3.6e6, "kilowatt hours", "kwh", "kilowatt hour", "kilowatt-hour", "kilowatt-hours")
        // pressure (Pa)
        def("pressure", 1.0, "pascals", "pa", "pascal")
        def("pressure", 1000.0, "kilopascals", "kpa", "kilopascal")
        def("pressure", 1e5, "bar", "bars")
        def("pressure", 6894.757293168, "psi", "pounds per square inch")
        def("pressure", 101325.0, "atmospheres", "atm", "atmosphere")
        // power (W)
        def("power", 1.0, "watts", "w", "watt")
        def("power", 1000.0, "kilowatts", "kw", "kilowatt")
        def("power", 745.69987158227, "horsepower", "hp")
    }

    private fun unit(name: String): U {
        val n = name.trim().lowercase().replace(Regex("\\s+"), " ").removePrefix("a ").removePrefix("an ").removePrefix("the ")
        return units[n] ?: units[n.removeSuffix("s")] ?: units[n.removeSuffix("es")]
            ?: units[n.removePrefix("degrees ").removePrefix("degree ")]
            ?: throw UnitException("unknown unit \"$name\"")
    }

    /** [value] in [from] → [to]: "26.22 miles". Throws UnitException. */
    fun convert(value: Double, from: String, to: String): String = "${format(number(value, from, to))} ${unit(to).name}"

    fun number(value: Double, from: String, to: String): Double {
        val a = unit(from); val b = unit(to)
        if (a.dim != b.dim) throw UnitException("can't convert ${a.dim} (${a.name}) to ${b.dim} (${b.name})")
        if (a.dim == "temperature") return (value * a.factor + a.offset - b.offset) / b.factor
        return value * a.factor / b.factor
    }

    /** Four significant digits: speech, not a lab ("26.22", "0.0003048", "1,609" → "1609"). */
    fun format(v: Double): String {
        if (v == 0.0) return "0"
        val k = 3 - floor(log10(abs(v))).toInt()
        val r = if (k > 0) round(v * 10.0.pow(k)) / 10.0.pow(k) else round(v / 10.0.pow(-k)) * 10.0.pow(-k)
        return MathEval.format(r)
    }

    private val ASK = Regex("""(-?\d[\d,]*(?:\.\d+)?)\s*([a-zA-Z°/²³"][a-zA-Z°/²³ .\-]*?)\s+(?:in|to|into|as)\s+([a-zA-Z°/²³][a-zA-Z°/²³ .\-]*?)\s*[?.!]*$""")

    /** "how many km is 26.2 miles" / "convert 26.2 miles to km" → (26.2, miles, km), or null. */
    internal fun parseAsk(heard: String): Triple<Double, String, String>? {
        val h = heard.trim()
        ASK.find(h)?.let { m ->
            val v = m.groupValues[1].replace(",", "").toDoubleOrNull() ?: return null
            return Triple(v, m.groupValues[2], m.groupValues[3])
        }
        Regex("""how many ([a-zA-Z°/²³ ]+?) (?:is|are|in|make|makes|equals?) (-?\d[\d,]*(?:\.\d+)?)\s*([a-zA-Z°/²³ .\-]+?)\s*[?.!]*$""", RegexOption.IGNORE_CASE).find(h)?.let { m ->
            val v = m.groupValues[2].replace(",", "").toDoubleOrNull() ?: return null
            return Triple(v, m.groupValues[3], m.groupValues[1])
        }
        return null
    }

    /** The conversion asked in [heard] → ("26.2 miles in km", "42.16 kilometers"), when both units are known. */
    fun fromSpeech(heard: String): Pair<String, String>? {
        val (v, from, to) = parseAsk(heard) ?: return null
        val r = runCatching { convert(v, from, to) }.getOrNull() ?: return null
        return "${MathEval.format(v)} ${from.trim()} in ${to.trim()}" to r
    }
}
