package jav.brain

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModelStoreTest {
    private val body = ByteArray(9_000_000) { (it % 251).toByte() }

    /** Serves [body] at /m/test.gguf, honouring "Range: bytes=N-". */
    private fun server(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/m/") { ex ->
            val from = ex.requestHeaders.getFirst("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
            ex.sendResponseHeaders(if (from > 0) 206 else 200, (body.size - from).toLong())
            ex.responseBody.use { it.write(body, from, body.size - from) }
        }
        start()
    }

    @Test fun customDownloadResumesAndDeleteForgets() = runBlocking {
        val srv = server()
        val dir = Files.createTempDirectory("models").toFile()
        try {
            val url = "http://127.0.0.1:${srv.address.port}/m/test.gguf"
            // A half-finished earlier download: only the rest is fetched.
            File(dir, "llm/custom").mkdirs()
            File(dir, "llm/custom/test.gguf.part").writeBytes(body.copyOf(3_000_000))
            val store = ModelStore(dir, "desktop")
            val e = store.addCustom(url)
            withTimeout(20_000) { while (!store.file(e).isFile) delay(50) }
            assertContentEquals(body, store.file(e).readBytes())
            assertFalse(File(store.file(e).path + ".part").exists())
            val row = store.rows().last()
            assertTrue(row.entry.custom && row.installed)
            assertEquals("Qwen3.5 4B · Q4_K_M", store.rows().first().entry.name)   // the PC's recommended one
            assertTrue(store.rows().first().recommended)

            store.delete(e)
            assertFalse(store.file(e).exists())
            assertTrue(store.rows().none { it.entry.custom }, "a deleted custom model leaves the list")
        } finally { srv.stop(0); dir.deleteRecursively() }
    }

    @Test fun rejectsNonGguf() {
        val store = ModelStore(Files.createTempDirectory("models").toFile(), "android-npu")
        assertTrue(runCatching { store.addCustom("https://example.com/readme.txt") }.isFailure)
        assertTrue(runCatching { store.addCustom("file:///etc/passwd") }.isFailure)
        assertEquals("Qwen3.5 2B · Q4_0", store.rows().first().entry.name)
    }
}
