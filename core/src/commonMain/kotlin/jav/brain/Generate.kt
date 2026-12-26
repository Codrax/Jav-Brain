package jav.brain

/** The OS's secure random source (SecureRandom on the JVM and Android). */
internal expect fun secureRandom(): kotlin.random.Random

/**
 * "this Jav" random.generate (owner: like math.calc: passwords, UUIDs, random text with a length and the kinds of
 * characters, numbers, names, places, languages; many at once, saved one per line to a file). Done in code, never by the
 * model: a small model "generates" the same password every time.
 */
object Generate {
    class GenerateException(msg: String) : Exception(msg)

    val KINDS = listOf("password", "uuid", "text", "number", "pin", "name", "first name", "last name", "city", "country",
        "place", "language", "color", "word", "coin", "dice")

    private const val LOWER = "abcdefghijklmnopqrstuvwxyz"
    private const val UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    private const val DIGITS = "0123456789"
    private const val SYMBOLS = "!@#$%^&*()-_=+[]{};:,.?/~"

    /**
     * [kind] one of [KINDS] (loosely: "passwords", "guid", "random string" work too), [count] 1..1000, [length] for
     * password / text / pin (characters) or a number's range ("1-100", "100" = 1..100), [chars] for password / text: any of
     * lowercase, uppercase, both, letters, numbers / digits, symbols ("" = the kind's default).
     */
    fun generate(kind: String, count: Int = 1, length: String = "", chars: String = "", random: kotlin.random.Random = secureRandom()): List<String> {
        val k = normalize(kind)
        val n = count.coerceIn(1, 1000)
        val len = Regex("""\d+""").find(length)?.value?.toIntOrNull()
        return List(n) {
            when (k) {
                "password" -> password(len ?: 16, pool(chars, LOWER + UPPER + DIGITS + SYMBOLS), random)
                "text" -> password(len ?: 12, pool(chars, LOWER + UPPER), random)
                "pin" -> List(len ?: 4) { DIGITS[random.nextInt(10)] }.joinToString("")
                "uuid" -> uuid(random)
                "number" -> number(length, random)
                "name" -> "${FIRST.random(random)} ${LAST.random(random)}"
                "first name" -> FIRST.random(random)
                "last name" -> LAST.random(random)
                "city" -> CITIES.random(random)
                "country" -> COUNTRIES.random(random)
                "place" -> if (random.nextBoolean()) CITIES.random(random) else COUNTRIES.random(random)
                "language" -> LANGUAGES.random(random)
                "color" -> COLORS.random(random)
                "word" -> WORDS.random(random)
                "coin" -> if (random.nextBoolean()) "heads" else "tails"
                "dice" -> (random.nextInt(len?.coerceIn(2, 1000) ?: 6) + 1).toString()
                else -> throw GenerateException("can't generate \"$kind\"; I can do: ${KINDS.joinToString(", ")}")
            }
        }
    }

    internal fun normalize(kind: String): String {
        val k = kind.lowercase().trim().removeSuffix("s").removePrefix("random ").trim()
        return when {
            k.isEmpty() -> "text"
            "uuid" in k || "guid" in k -> "uuid"
            "pass" in k -> "password"
            "pin" == k || "pin code" == k || "code" == k -> "pin"
            "first" in k -> "first name"
            "last" in k || "surname" in k || "family" in k -> "last name"
            "name" in k || "person" in k || "people" in k -> "name"
            "city" in k || "citie" in k || "town" in k -> "city"
            "countr" in k || "nation" == k -> "country"
            "place" in k || "location" in k || "destination" in k -> "place"
            "lang" in k -> "language"
            "colo" in k -> "color"
            "word" in k -> "word"
            "coin" in k || "flip" in k -> "coin"
            "dice" in k || "die" == k || "roll" in k -> "dice"
            "number" in k || "integer" in k || "digit" == k -> "number"
            "text" in k || "string" in k || "letter" in k || "character" in k || "char" in k -> "text"
            else -> k
        }
    }

    /** The characters asked for: "lowercase", "uppercase", "both" / "letters", "numbers", "symbols", in any mix. */
    internal fun pool(chars: String, default: String): String {
        val c = chars.lowercase()
        if (c.isBlank() || "any" in c || "all" in c || "everything" in c) return default
        var p = ""
        val both = "both" in c || "mixed" in c || "letters" in c || ("upper" in c && "lower" in c)
        if (both || "lower" in c || "small" in c) p += LOWER
        if (both || "upper" in c || "capital" in c) p += UPPER
        if ("number" in c || "digit" in c || "numeric" in c) p += DIGITS
        if ("symbol" in c || "special" in c || "punctuation" in c) p += SYMBOLS
        return p.ifEmpty { default }
    }

    /** [len] characters from [pool], at least one of each kind the pool holds (when it fits). */
    private fun password(len: Int, pool: String, random: kotlin.random.Random): String {
        val l = len.coerceIn(1, 4096)
        val groups = listOf(LOWER, UPPER, DIGITS, SYMBOLS).filter { g -> g.any { it in pool } }
        val out = CharArray(l) { pool[random.nextInt(pool.length)] }
        if (groups.size <= l) {
            val spots = (0 until l).shuffled(random).take(groups.size)
            groups.forEachIndexed { i, g -> out[spots[i]] = g[random.nextInt(g.length)] }
        }
        return out.concatToString()
    }

    private fun uuid(random: kotlin.random.Random): String {
        val b = random.nextBytes(16)
        b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()   // version 4
        b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()   // RFC 4122 variant
        val h = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
    }

    /** "1-100", "between 5 and 10", "100" (= 1..100), "" (= 1..100). */
    private fun number(range: String, random: kotlin.random.Random): String {
        // "5-10" is a range, not 5 and -10; a minus only counts at the start or after a space.
        val nums = Regex("""(?:^|(?<=\s))-?\d+|\d+""").findAll(range.trim()).mapNotNull { it.value.toLongOrNull() }.toList()
        val (lo, hi) = when {
            nums.size >= 2 -> minOf(nums[0], nums[1]) to maxOf(nums[0], nums[1])
            nums.size == 1 -> (if (nums[0] >= 1) 1L else nums[0]) to maxOf(nums[0], 1L)
            else -> 1L to 100L
        }
        return (lo + random.nextLong(hi - lo + 1)).toString()
    }

    private val FIRST = listOf("Ana", "Maria", "Elena", "Ioana", "Andrei", "Mihai", "Alexandru", "Stefan", "Emma", "Olivia", "Sophia",
        "Mia", "Liam", "Noah", "Lucas", "Leo", "Hugo", "Chloe", "Lea", "Lina", "Sara", "Nora", "Eva", "Lena", "Jonas", "Felix", "Paul",
        "Mateo", "Diego", "Lucia", "Sofia", "Valentina", "Marco", "Giulia", "Luca", "Alessandro", "Yuki", "Haruto", "Sakura", "Wei",
        "Mei", "Jun", "Aarav", "Priya", "Anika", "Omar", "Layla", "Amir", "Zara", "Kofi", "Amara", "Chidi", "Ingrid", "Erik", "Astrid",
        "Oskar", "Freya", "Mila", "Ivan", "Daria", "Nikolai", "Tomas", "Eliska", "Jakub", "Zofia", "Kacper", "Isla", "Finn", "Grace",
        "Henry", "Charlotte", "James", "Amelia", "Benjamin", "Ava", "Daniel", "Chloé", "Mathis", "Inès", "Rafael", "Beatriz", "Tiago")
    private val LAST = listOf("Popescu", "Ionescu", "Smith", "Johnson", "Brown", "Garcia", "Martinez", "Rossi", "Bianchi", "Müller",
        "Schmidt", "Schneider", "Dubois", "Moreau", "Laurent", "Silva", "Santos", "Costa", "Novak", "Kowalski", "Nowak", "Horvat",
        "Andersson", "Johansson", "Nielsen", "Hansen", "Virtanen", "Ivanov", "Petrov", "Tanaka", "Suzuki", "Sato", "Kim", "Lee",
        "Park", "Wang", "Li", "Chen", "Patel", "Sharma", "Khan", "Haddad", "Mensah", "Okafor", "O'Brien", "Murphy", "Walsh",
        "Fernandez", "Lopez", "Wilson", "Taylor", "Clark", "Young", "Walker", "Hall", "Fischer", "Weber", "Wagner", "Becker")
    private val CITIES = listOf("Paris, France", "Rome, Italy", "Barcelona, Spain", "Lisbon, Portugal", "Amsterdam, Netherlands",
        "Berlin, Germany", "Vienna, Austria", "Prague, Czechia", "Budapest, Hungary", "Bucharest, Romania", "Cluj-Napoca, Romania",
        "Brasov, Romania", "Sofia, Bulgaria", "Athens, Greece", "Istanbul, Turkey", "Copenhagen, Denmark", "Stockholm, Sweden",
        "Oslo, Norway", "Helsinki, Finland", "Reykjavik, Iceland", "Dublin, Ireland", "Edinburgh, Scotland", "London, England",
        "Zurich, Switzerland", "Krakow, Poland", "Tallinn, Estonia", "Dubrovnik, Croatia", "New York, USA", "San Francisco, USA",
        "Chicago, USA", "New Orleans, USA", "Toronto, Canada", "Vancouver, Canada", "Montreal, Canada", "Mexico City, Mexico",
        "Havana, Cuba", "Buenos Aires, Argentina", "Rio de Janeiro, Brazil", "Lima, Peru", "Cusco, Peru", "Santiago, Chile",
        "Bogotá, Colombia", "Cape Town, South Africa", "Marrakesh, Morocco", "Cairo, Egypt", "Nairobi, Kenya", "Zanzibar, Tanzania",
        "Dubai, UAE", "Tokyo, Japan", "Kyoto, Japan", "Seoul, South Korea", "Beijing, China", "Shanghai, China", "Hong Kong",
        "Singapore", "Bangkok, Thailand", "Hanoi, Vietnam", "Bali, Indonesia", "Mumbai, India", "Jaipur, India", "Kathmandu, Nepal",
        "Sydney, Australia", "Melbourne, Australia", "Auckland, New Zealand", "Queenstown, New Zealand", "Honolulu, USA")
    private val COUNTRIES = listOf("Romania", "France", "Italy", "Spain", "Portugal", "Germany", "Austria", "Switzerland", "Netherlands",
        "Belgium", "Ireland", "United Kingdom", "Iceland", "Norway", "Sweden", "Finland", "Denmark", "Poland", "Czechia", "Hungary",
        "Croatia", "Greece", "Bulgaria", "Turkey", "Morocco", "Egypt", "Kenya", "Tanzania", "South Africa", "Japan", "South Korea",
        "China", "Vietnam", "Thailand", "Indonesia", "India", "Nepal", "United Arab Emirates", "Australia", "New Zealand", "Canada",
        "United States", "Mexico", "Cuba", "Brazil", "Argentina", "Chile", "Peru", "Colombia", "Costa Rica")
    private val LANGUAGES = listOf("English", "Romanian", "French", "Spanish", "Portuguese", "Italian", "German", "Dutch", "Swedish",
        "Norwegian", "Danish", "Finnish", "Icelandic", "Polish", "Czech", "Hungarian", "Greek", "Turkish", "Russian", "Ukrainian",
        "Bulgarian", "Serbian", "Croatian", "Arabic", "Hebrew", "Persian", "Hindi", "Bengali", "Urdu", "Tamil", "Mandarin Chinese",
        "Cantonese", "Japanese", "Korean", "Vietnamese", "Thai", "Indonesian", "Malay", "Tagalog", "Swahili", "Amharic", "Yoruba",
        "Zulu", "Irish", "Welsh", "Basque", "Catalan", "Latin", "Esperanto")
    private val COLORS = listOf("red", "orange", "yellow", "green", "blue", "purple", "pink", "brown", "black", "white", "grey", "teal",
        "turquoise", "navy", "maroon", "olive", "lime", "coral", "salmon", "gold", "silver", "beige", "lavender", "magenta", "indigo")
    private val WORDS = listOf("apple", "river", "window", "garden", "rocket", "pencil", "forest", "ocean", "mountain", "castle", "candle",
        "bridge", "thunder", "silver", "butterfly", "lantern", "compass", "harbor", "meadow", "puzzle", "violin", "glacier", "comet",
        "anchor", "maple", "falcon", "velvet", "island", "orbit", "pepper", "marble", "whisper", "canyon", "breeze", "ember", "pixel")
}
