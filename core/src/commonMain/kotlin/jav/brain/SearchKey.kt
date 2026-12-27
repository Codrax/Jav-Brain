package jav.brain

/** [s] without accents ("Ștefan" → "Stefan"); jvmShared: java.text.Normalizer. */
internal expect fun stripAccents(s: String): String

private val X_N_Y = Regex("\\b(\\p{Lu})n(\\p{Lu})\\b")
private val SPLIT = Regex("[^\\p{L}\\p{N}]+")

/**
 * Names compared the forgiving way, the same rule as the modules' searches (jav.dcm.SearchText; owner: "and and & are the
 * same thing, spaces don't matter, uppercase does not matter, symbols can usually be ignored"): lowercase words without
 * accents or symbols, "&" / "and" dropped ("RnD" = "R&D").
 */
internal fun searchWords(s: String): List<String> =
    stripAccents(s.replace(X_N_Y, "$1&$2")).lowercase().split(SPLIT).filter { it.isNotEmpty() && it != "and" }

/** All of it run together: "R&D Team", "r and d team", "RnD-Team" → "rdteam". */
internal fun searchKey(s: String): String = searchWords(s).joinToString("")
