package jav.brain.android

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * The phone's headless browser (owner: "a headless browser so it fetches most sites correctly"; "can it read source html
 * from a web view?": yes): an off-screen WebView loads the page, lets its scripts run, then hands back the rendered HTML
 * (`document.documentElement.outerHTML`). Android's own WebView: nothing bundled.
 */
object WebViewPage {
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun html(ctx: Context, url: String): String? = withTimeoutOrNull(25_000) {
        suspendCancellableCoroutine { cont ->
            val main = Handler(Looper.getMainLooper())
            main.post {
                val wv = WebView(ctx.applicationContext)
                var done = false
                fun finish(html: String?) {
                    if (done) return
                    done = true
                    if (cont.isActive) cont.resume(html)
                    main.post { runCatching { wv.stopLoading(); wv.destroy() } }
                }
                cont.invokeOnCancellation { main.post { finish(null) } }
                wv.settings.javaScriptEnabled = true
                wv.settings.domStorageEnabled = true
                wv.settings.blockNetworkImage = true   // the text is what's read
                wv.settings.mediaPlaybackRequiresUserGesture = true
                wv.measure(1080, 2400); wv.layout(0, 0, 1080, 2400)
                wv.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView, u: String) {
                        // Scripts that fill the page after it loads.
                        main.postDelayed({
                            if (!done) view.evaluateJavascript("document.documentElement.outerHTML") { s ->
                                finish(runCatching { org.json.JSONArray("[$s]").getString(0) }.getOrNull())
                            }
                        }, 1_500)
                    }
                }
                wv.loadUrl(url)
            }
        }
    }
}
