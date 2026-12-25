package jav.brain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Action results rewritten for a small model: bytes → "7.6 GB", seconds → "1 d 4 h", nulls dropped. */
object Readable {
    private val bytesKey = Regex("(?i)(memory|storage|size|bytes|disk)")
    private val secondsKey = Regex("(?i)(seconds|uptime)")

    fun of(e: JsonElement?, key: String = ""): JsonElement? = when (e) {
        null, JsonNull -> null
        is JsonObject -> JsonObject(e.mapNotNull { (k, v) -> of(v, k)?.let { k to it } }.toMap())
        is JsonArray -> JsonArray(e.take(30).mapNotNull { of(it, key) })
        is JsonPrimitive -> {
            val n = if (e.isString) null else e.longOrNull
            when {
                n != null && n >= 10_000 && bytesKey.containsMatchIn(key) -> JsonPrimitive(bytes(n))
                n != null && secondsKey.containsMatchIn(key) -> JsonPrimitive(duration(n))
                else -> e
            }
        }
    }

    fun bytes(n: Long): String = when {
        n >= 1L shl 30 -> "${(n * 10 / (1L shl 30)) / 10.0} GB"
        n >= 1L shl 20 -> "${n / (1L shl 20)} MB"
        else -> "${n / 1024} KB"
    }

    fun duration(s: Long): String = when {
        s >= 86_400 -> "${s / 86_400} d ${s % 86_400 / 3600} h"
        s >= 3600 -> "${s / 3600} h ${s % 3600 / 60} min"
        s >= 60 -> "${s / 60} min"
        else -> "$s s"
    }

    /** {"memoryTotal":"62.6 GB","cpus":20} → "memory total: 62.6 GB, cpus: 20". Nested values stay JSON. */
    fun words(e: JsonElement?): String {
        val r = of(e) ?: return "ok"
        if (r !is JsonObject) return r.toString()
        return r.entries.joinToString(", ") { (k, v) ->
            val name = k.replace(Regex("([a-z])([A-Z])"), "$1 $2").lowercase()
            "$name: " + if (v is JsonPrimitive && v.isString) v.content else v.toString()
        }
    }
}
