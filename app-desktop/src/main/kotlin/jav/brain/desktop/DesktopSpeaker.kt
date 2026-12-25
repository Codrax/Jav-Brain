package jav.brain.desktop

import jav.brain.OutputDirective
import jav.brain.OutputSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Temporary voice until the output module exists: speech-dispatcher (spd-say) on Linux, System.Speech on Windows.
 * Reports when it spoke, so the brain can ignore its own voice coming back through the mic.
 */
class DesktopSpeaker(private val onSpoke: (Long, Long) -> Unit, private val onError: (String) -> Unit) : OutputSink {
    private val windows = System.getProperty("os.name").lowercase().contains("win")
    private val lock = Mutex()
    @Volatile private var busy = false

    override suspend fun emit(d: OutputDirective) {
        if (d.type != "say" || d.text.isBlank()) return
        lock.withLock {
            busy = true
            val start = System.currentTimeMillis()
            try {
                withContext(Dispatchers.IO) {
                    val cmd = if (windows) listOf("powershell", "-NoProfile", "-Command",
                        "Add-Type -AssemblyName System.Speech; (New-Object System.Speech.Synthesis.SpeechSynthesizer).Speak('${d.text.replace("'", "''")}')")
                    else listOf("spd-say", "-w", "-e")
                    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
                    if (!windows) p.outputStream.use { it.write(d.text.toByteArray()) } else p.outputStream.close()
                    if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroy()
                }
            } catch (e: Exception) {
                onError("speaker: ${e.message}")
            } finally {
                busy = false
                onSpoke(start, System.currentTimeMillis())
            }
        }
    }

    override suspend fun awaitIdle(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { delay(100); while (busy || lock.isLocked) delay(100) }
    }
}
