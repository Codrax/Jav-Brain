package jav.brain

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.encodeURLParameter
import io.ktor.http.decodeURLQueryComponent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The brain's web access (owner: "all Javs should be able to look things up, a GET-based search engine, picked in
 * Settings"). Plain GET requests, results as short text for the model. Mojeek (captcha) and Brave (429) refuse
 * automated requests, so they aren't offered.
 */
class WebSearch(private val config: () -> BrainConfig) {
    private val http = HttpClient(CIO) {
        install(HttpTimeout) { requestTimeoutMillis = 12_000; connectTimeoutMillis = 6_000 }
        expectSuccess = false
        followRedirects = true
    }
    private val agent = "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0"

    data class Hit(val title: String, val snippet: String, val url: String)

    /** A picture found for a search: [thumb] for the row of circles, [full] to open, [page] where it's from. */
    @kotlinx.serialization.Serializable
    data class ImageHit(val title: String, val thumb: String, val full: String, val page: String = "")

    /**
     * Pictures for a search (owner: a row of images under the answer). DuckDuckGo's image search when it's the engine
     * (it refuses quickly, like its web search), SearXNG's images category, else / on refusal Wikipedia's page images.
     * Never throws: no pictures is fine.
     */
    suspend fun images(query: String, limit: Int = 8): List<ImageHit> {
        val c = config()
        val q = query.trim().encodeURLParameter()
        suspend fun wiki(): List<ImageHit> {
            val o = BrainJson.parseToJsonElement(get("https://en.wikipedia.org/w/api.php?action=query&generator=search&gsrlimit=${limit + 4}" +
                "&gsrsearch=$q&prop=pageimages&piprop=thumbnail%7Coriginal&pithumbsize=320&format=json")) as JsonObject
            val pages = ((o["query"] as? JsonObject)?.get("pages") as? JsonObject).orEmpty().values.map { it as JsonObject }
                .sortedBy { it["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 99 }
            return pages.mapNotNull { p ->
                val t = p["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val th = (p["thumbnail"] as? JsonObject)?.get("source")?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val full = (p["original"] as? JsonObject)?.get("source")?.jsonPrimitive?.contentOrNull ?: th
                ImageHit(t, th, full, "https://en.wikipedia.org/wiki/" + t.replace(' ', '_'))
            }
        }
        return runCatching {
            when (c.searchEngine) {
                "off", "custom" -> emptyList()
                "wikipedia" -> wiki()
                "searxng" -> {
                    val base = c.searchUrl.trim().trimEnd('/')
                    val o = BrainJson.parseToJsonElement(get("$base/search?format=json&categories=images&q=$q")) as JsonObject
                    (o["results"] as? JsonArray).orEmpty().map { it as JsonObject }.mapNotNull {
                        val full = it["img_src"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        ImageHit(it["title"]?.jsonPrimitive?.contentOrNull ?: "", it["thumbnail_src"]?.jsonPrimitive?.contentOrNull?.ifBlank { null } ?: full,
                            full, it["url"]?.jsonPrimitive?.contentOrNull ?: "")
                    }
                }
                else -> runCatching {
                    val vqd = Regex("""vqd=["']?([0-9-]+)""").find(get("https://duckduckgo.com/?q=$q&iax=images&ia=images"))?.groupValues?.get(1)
                        ?: error("no token")
                    val r = http.get("https://duckduckgo.com/i.js?l=us-en&o=json&q=$q&vqd=$vqd&f=,,,,,&p=1") {
                        header("User-Agent", agent); header("Referer", "https://duckduckgo.com/"); header("Accept", "application/json")
                    }
                    val o = BrainJson.parseToJsonElement(r.bodyAsText()) as JsonObject
                    (o["results"] as? JsonArray).orEmpty().map { it as JsonObject }.mapNotNull {
                        val full = it["image"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                        ImageHit(it["title"]?.jsonPrimitive?.contentOrNull ?: "", it["thumbnail"]?.jsonPrimitive?.contentOrNull ?: full,
                            full, it["url"]?.jsonPrimitive?.contentOrNull ?: "")
                    }.ifEmpty { error("none") }
                }.getOrElse { wiki() }
            }
        }.getOrDefault(emptyList()).filter { it.thumb.startsWith("http") }.distinctBy { it.thumb }.take(limit)
    }

    private suspend fun get(url: String): String {
        // Wikimedia wants a client that names itself (a browser name from a non-browser gets 429).
        val ua = if ("wikipedia.org" in url) "Jav/0.1 (local voice assistant)" else agent
        val r = http.get(url) { header("User-Agent", ua); header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8"); header("Accept-Language", "en") }
        if (r.status.value !in 200..299) throw IllegalStateException("the search site answered ${r.status.value}")
        val body = r.bodyAsText()
        // DuckDuckGo's bot check (after ~6 quick searches): 202 + an "anomaly" page with no results.
        if (r.status.value == 202 || ("anomaly.js" in body && "result__a" !in body)) throw Blocked()
        return body
    }
    private class Blocked : IllegalStateException("the search site is refusing automated searches for now")

    /** What the model reads: results, or Wikipedia's when DuckDuckGo blocks for a while (said so). */
    suspend fun searchText(query: String): String = try {
        WebSearch.render(search(query))
    } catch (e: Blocked) {
        if (config().searchEngine !in setOf("duckduckgo", "")) throw e
        "(DuckDuckGo is refusing searches for a minute; Wikipedia instead)\n" + WebSearch.render(search(query, engine = "wikipedia"))
    }

    suspend fun search(query: String, limit: Int = 5, engine: String? = null): List<Hit> {
        val c = config()
        val q = query.trim().encodeURLParameter()
        return when (engine ?: c.searchEngine) {
            "off" -> throw IllegalStateException("web search is off in the settings")
            "wikipedia" -> {
                val o = BrainJson.parseToJsonElement(get("https://en.wikipedia.org/w/api.php?action=query&list=search&format=json&srlimit=$limit&srsearch=$q")) as JsonObject
                ((o["query"] as? JsonObject)?.get("search") as? JsonArray).orEmpty().map { it as JsonObject }.map {
                    val t = it["title"]!!.jsonPrimitive.content
                    Hit(t, Html.text(it["snippet"]?.jsonPrimitive?.contentOrNull ?: ""), "https://en.wikipedia.org/wiki/" + t.replace(' ', '_'))
                }
            }
            "searxng" -> {
                val base = c.searchUrl.trim().trimEnd('/').ifBlank { throw IllegalStateException("no SearXNG address in the settings") }
                val o = BrainJson.parseToJsonElement(get("$base/search?format=json&q=$q")) as JsonObject
                (o["results"] as? JsonArray).orEmpty().map { it as JsonObject }.map {
                    Hit(it["title"]?.jsonPrimitive?.contentOrNull ?: "", it["content"]?.jsonPrimitive?.contentOrNull ?: "", it["url"]?.jsonPrimitive?.contentOrNull ?: "")
                }
            }
            "custom" -> {
                val t = c.searchUrl.trim().takeIf { "%s" in it } ?: throw IllegalStateException("the custom search address needs %s for the query")
                val url = t.replace("%s", q)
                listOf(Hit(url, Html.text(get(url)).take(2500), url))
            }
            else -> ddg(get("https://html.duckduckgo.com/html/?q=$q"))
        }.filter { it.title.isNotBlank() }.take(limit)
    }

    /** A page as plain text (scripts, styles and markup dropped), for "read that page". */
    suspend fun read(url: String, max: Int = 3000): String {
        val u = url.trim()
        require(u.startsWith("https://") || u.startsWith("http://")) { "not a web address: $u" }
        return Html.text(get(u)).take(max)
    }

    companion object {
        private val DDG_LINK = Regex("""class="result__a" href="([^"]*)"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
        private val DDG_SNIPPET = Regex("""class="result__snippet"[^>]*>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)

        /** DuckDuckGo's HTML results page → hits (links go through its redirect: the real address is `uddg`). */
        fun ddg(html: String): List<Hit> {
            val blocks = html.split("class=\"result results_links").drop(1)
            return blocks.mapNotNull { b ->
                if ("result--ad" in b.take(200)) return@mapNotNull null
                val l = DDG_LINK.find(b) ?: return@mapNotNull null
                val raw = Html.entities(l.groupValues[1])
                val url = Regex("""uddg=([^&]+)""").find(raw)?.groupValues?.get(1)?.decodeURLQueryComponent() ?: raw
                Hit(Html.text(l.groupValues[2]), Html.text(DDG_SNIPPET.find(b)?.groupValues?.get(1) ?: ""), url)
            }
        }

        /** The same search on the engine's own page, for the owner's browser (the answer card's link button). */
        fun browserUrl(c: BrainConfig, query: String): String {
            val q = query.trim().encodeURLParameter()
            return when (c.searchEngine) {
                "wikipedia" -> "https://en.wikipedia.org/w/index.php?search=$q"
                "searxng" -> c.searchUrl.trim().trimEnd('/') + "/search?q=$q"
                "custom" -> c.searchUrl.trim().replace("%s", q)
                else -> "https://duckduckgo.com/?q=$q"
            }
        }

        /** What the model reads. */
        fun render(hits: List<Hit>): String = if (hits.isEmpty()) "no results" else
            hits.mapIndexed { i, h -> "${i + 1}. ${h.title}: ${h.snippet} (${h.url})" }.joinToString("\n")
    }
}

/** Just enough HTML handling for search results and page text. */
object Html {
    private val DROP = Regex("""<(script|style|noscript|svg|head|nav|footer)\b.*?</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val BLOCK = Regex("""<(br|p|div|li|h[1-6]|tr)\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val TAG = Regex("<[^>]+>")
    private val NUM = Regex("&#(x?)([0-9a-fA-F]+);")

    fun entities(s: String): String = NUM.replace(s) { m ->
        val n = if (m.groupValues[1].isNotEmpty()) m.groupValues[2].toIntOrNull(16) else m.groupValues[2].toIntOrNull()
        n?.let { runCatching { buildString { appendCodePoint(it) } }.getOrNull() } ?: m.value
    }.replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    fun text(html: String): String = entities(TAG.replace(BLOCK.replace(DROP.replace(html, " "), "\n"), ""))
        .lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun StringBuilder.appendCodePoint(cp: Int) {
        if (cp < 0x10000) append(cp.toChar()) else { val v = cp - 0x10000; append((0xD800 + (v shr 10)).toChar()); append((0xDC00 + (v and 0x3FF)).toChar()) }
    }
}
