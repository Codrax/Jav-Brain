package jav.brain.desktop

import jav.brain.OutputDirective
import jav.brain.OutputSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit

/**
 * Temporary voice until the output module exists: speech-dispatcher (spd-say) on Linux, System.Speech on Windows.
 *
 * Never blocks the brain: the text is handed over and played in order by speech-dispatcher's own queue.
 * `spd-say -w` (wait until spoken) is not used: on the owner's PC it returns 45–50 s late, which held every
 * turn. When Jav is speaking is estimated from the text length (for echo suppression and awaitIdle).
 */
class DesktopSpeaker(private val onSpoke: (Long, Long) -> Unit, private val onError: (String) -> Unit) : OutputSink {
    private val windows = System.getProperty("os.name").lowercase().contains("win")
    /** When the queued speech should be over (epoch ms). */
    @Volatile private var busyUntil = 0L

    override suspend fun emit(d: OutputDirective) {
        if (d.text.isBlank()) return
        if (d.type == "stop") { stop(); return }
        val now = System.currentTimeMillis()
        if (d.interrupt) stop()
        val start = maxOf(now, busyUntil)
        val end = start + estimateMs(d.text)
        busyUntil = end
        onSpoke(start, end)
        try {
            withContext(Dispatchers.IO) {
                if (windows) {
                    // Speak() blocks until done: run it detached.
                    ProcessBuilder("powershell", "-NoProfile", "-Command",
                        "Add-Type -AssemblyName System.Speech; (New-Object System.Speech.Synthesis.SpeechSynthesizer).Speak('${d.text.replace("'", "''")}')")
                        .redirectErrorStream(true).start().outputStream.close()
                } else {
                    val p = ProcessBuilder("spd-say", "-e").redirectErrorStream(true).start()
                    p.outputStream.use { it.write(d.text.toByteArray()) }
                    if (!p.waitFor(5, TimeUnit.SECONDS)) p.destroy()
                }
            }
        } catch (e: Exception) {
            onError("speaker: ${e.message}")
        }
    }

    private fun stop() {
        busyUntil = 0
        if (!windows) runCatching { ProcessBuilder("spd-say", "-C").start().waitFor(2, TimeUnit.SECONDS) }
    }

    override suspend fun awaitIdle(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { while (System.currentTimeMillis() < busyUntil) delay(100) }
    }

    /** About 2.6 words a second for the default voices, plus the time it takes to start. */
    private fun estimateMs(text: String): Long {
        val words = text.trim().split(Regex("\\s+")).size
        return 600L + words * 385L + text.count { it in ",.;:!?" } * 150L
    }
}
