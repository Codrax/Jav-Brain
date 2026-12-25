package jav.brain.android

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import jav.brain.OutputDirective
import jav.brain.OutputSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Temporary voice until the output module exists: Android's system text-to-speech. */
class AndroidSpeaker(context: Context, private val onSpoke: (Long, Long) -> Unit, private val onError: (String) -> Unit) : OutputSink {
    private val ready = CompletableDeferred<Boolean>()
    private val started = ConcurrentHashMap<String, Long>()
    private val pending = AtomicLong()
    private val ids = AtomicLong()
    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status -> ready.complete(status == TextToSpeech.SUCCESS) }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { started[id] = System.currentTimeMillis() }
            override fun onDone(id: String) = finished(id)
            @Deprecated("old API") override fun onError(id: String) = finished(id)
            override fun onError(id: String, errorCode: Int) { onError("text-to-speech error $errorCode"); finished(id) }
        })
    }

    private fun finished(id: String) {
        val s = started.remove(id) ?: System.currentTimeMillis()
        onSpoke(s, System.currentTimeMillis())
        pending.decrementAndGet()
    }

    override suspend fun emit(d: OutputDirective) {
        if (d.text.isBlank()) return
        if (withTimeoutOrNull(5_000) { ready.await() } != true) { onError("text-to-speech not available"); return }
        if (d.type == "stop") { tts.stop(); pending.set(0); return }
        tts.language = Locale.US
        pending.incrementAndGet()
        val mode = if (d.interrupt) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        if (tts.speak(d.text, mode, null, "jav-${ids.incrementAndGet()}") != TextToSpeech.SUCCESS) {
            pending.decrementAndGet(); onError("text-to-speech refused the text")
        }
    }

    override suspend fun awaitIdle(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { delay(100); while (pending.get() > 0) delay(100) }
    }

    fun close() = tts.shutdown()
}
