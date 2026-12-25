package jav.brain

import kotlinx.serialization.Serializable
import java.io.File

@Serializable
private data class DigestFile(val hash: String, val lines: List<String>)

/** The knowledge summary in a small JSON file (it only changes when the knowledge does). */
class FileDigestCache(private val file: File) : DigestCache {
    override fun load(): Pair<String, List<String>>? =
        runCatching { BrainJson.decodeFromString(DigestFile.serializer(), file.readText()) }.getOrNull()?.let { it.hash to it.lines }
    override fun save(hash: String, lines: List<String>) = file.writeText(BrainJson.encodeToString(DigestFile.serializer(), DigestFile(hash, lines)))
}
