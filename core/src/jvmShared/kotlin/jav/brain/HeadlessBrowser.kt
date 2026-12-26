package jav.brain

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.InputStream
import java.net.Socket

/**
 * A headless Chromium (owner: "spin up a headless browser so it fetches most sites correctly", "bundle a small chromium
 * with it"), for pages the plain fetch can't read (built by JavaScript, robot checks, refusals): Google's
 * chrome-headless-shell, bundled at Jav-Brain/chromium (scripts/fetch-chromium.sh; Javy's installer links it into data/),
 * run once per page with `--dump-dom` and a generic user agent. Not the owner's own browser.
 */
object HeadlessBrowser {
    /** A plain desktop Chrome (owner: a generic user agent): the shell's own says "HeadlessChrome", which sites block. */
    const val AGENT = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Safari/537.36"

    /** Where the bundled shell lives under a modules folder (the repos, or the installed app's data/). */
    fun bundled(modules: File) = File(modules, "Jav-Brain/chromium/chrome-headless-shell-linux64/chrome-headless-shell")

    /** The renderer for [WebSearch.renderer], or null when the bundled Chromium isn't there. */
    fun renderer(shell: File): (suspend (String) -> String?)? {
        if (!shell.canExecute()) return null
        return { url -> chromium(shell.path, url) }
    }

    private suspend fun chromium(bin: String, url: String): String? = withContext(Dispatchers.IO) {
        val p = ProcessBuilder(bin, "--disable-gpu", "--disable-dev-shm-usage", "--no-first-run", "--hide-scrollbars", "--mute-audio", "--user-agent=$AGENT", "--virtual-time-budget=4000",
            "--dump-dom", url).redirectError(ProcessBuilder.Redirect.to(File("/dev/null"))).start()
        val out = async(p.inputStream)
        if (!p.waitFor(25, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); return@withContext null }
        out.join(); out.text
    }

    private class Reader(val stream: InputStream) : Thread() { var text = ""; override fun run() { text = stream.bufferedReader().readText() } }
    private fun async(s: InputStream) = Reader(s).also { it.isDaemon = true; it.start() }


}
