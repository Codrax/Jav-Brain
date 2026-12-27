package jav.brain

import io.ktor.client.HttpClient
import kotlinx.coroutines.async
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
    suspend fun images(query: String, limit: Int = 8, engine: String? = null): List<ImageHit> {
        val c = config().let { if (engine != null) it.copy(searchEngine = engine) else it }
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
                }.getOrElse { log("DuckDuckGo images refused (${it.message}): none from it"); emptyList() }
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
    /** [searchText] and the hits it was made from (their links become suggestion pills). */
    suspend fun searchWithHits(query: String, engine: String? = null): Pair<String, List<Hit>> = try {
        search(query, engine = engine).let { WebSearch.render(it) to it }
    } catch (e: Blocked) {
        if ((engine ?: config().searchEngine) !in setOf("duckduckgo", "")) throw e
        search(query, engine = "wikipedia").let { "(DuckDuckGo is refusing searches for a minute; Wikipedia instead)\n" + WebSearch.render(it) to it }
    }

    suspend fun searchText(query: String, engine: String? = null): String = try {
        WebSearch.render(search(query, engine = engine))
    } catch (e: Blocked) {
        if ((engine ?: config().searchEngine) !in setOf("duckduckgo", "")) throw e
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

    /**
     * A page as plain text for "read that page" (owner: it failed on a lot of sites). Sent like a browser's page load;
     * the article's text, not its menus; Wikipedia and Stack Exchange through their APIs (Stack Overflow refuses
     * readers). Sites that still refuse give their summary if the page has one, else an error that tells the model
     * to read another result or answer from the snippets.
     */
    suspend fun read(url: String, max: Int = 3000): String = readPage(url, max).text

    /** A page read: its text and the pictures on it. */
    class Page(val text: String, val pictures: List<ImageHit>)

    /**
     * [read] with the page's pictures (owner: "it failed to just read the pictures from the <img> tag"). With
     * [wantPictures] a page whose plain HTML has fewer than 3 goes through the headless browser too (pictures built by
     * script; Cloudflare checks), and Wikipedia's article (read through its API) has its HTML fetched for them.
     */
    suspend fun readPage(url: String, max: Int = 3000, wantPictures: Boolean = false): Page {
        val u = url.trim()
        var pics: List<ImageHit> = emptyList()
        var plainHtml: String? = null
        val text = try { readText(u, max) { html -> plainHtml = plainHtml ?: html; if (pics.size < 3) pagePictures(html, u).let { if (it.size > pics.size) pics = it } } }
            catch (e: Exception) { if (!wantPictures) throw e; null }
        if (wantPictures && pics.size < 3) {
            if (plainHtml == null) runCatching { fetchPage(u) }.getOrNull()?.takeIf { it.first in 200..299 }?.let { (_, b) ->
                plainHtml = b; pagePictures(b, u).let { if (it.size > pics.size) pics = it } }
            if (pics.size < 3) renderer?.let { render ->
                runCatching { render(u) }.getOrNull()?.let { h -> pagePictures(h, u).let { if (it.size > pics.size) pics = it } }
            }
        }
        if (text == null && pics.isEmpty()) readText(u, max) {}   // the reason, as before
        log("read $u: ${pics.size} pictures")
        return Page(text ?: "(the page's text couldn't be read; its pictures could)", pics)
    }

    private suspend fun readText(u: String, max: Int, seen: (String) -> Unit): String {
        require(u.startsWith("https://") || u.startsWith("http://")) { "not a web address: $u" }
        val host = u.substringAfter("://").substringBefore('/').substringBefore(':').lowercase()
        runCatching { wikipediaPage(u, host) }.getOrNull()?.let { return it.take(max) }
        runCatching { stackExchangePage(u, host) }.getOrNull()?.let { return it.take(max) }
        // Java's own HTTP client (owner: "it failed to read the CachyOS website": Ktor's CIO engine has no TLS 1.3).
        val (status, body) = runCatching { fetchPage(u) }.getOrElse { e -> 0 to "" .also { log("read $u: ${e.message}") } }
        fun withFiles(html: String, text0: String): String {
            // Links to files on the page (owner: "download the latest CachyOS ISO": the model needs the file's address).
            val files = fileLinks(html, u)
            return if (files.isEmpty()) text0 else text0.take(max - 900).trimEnd() + "\nDownload links on this page: " + files.joinToString(" ; ")
        }
        if (status in 200..299) seen(body)
        val text = if (status in 200..299) withFiles(body, Html.article(body)) else ""
        val wall = status == 0 || status in setOf(202, 401, 403, 429, 503) || Regex("(?i)captcha|just a moment\\.\\.\\.|enable javascript|are you a robot|access denied").containsMatchIn(body.take(20_000)) && text.length < 600
        // Text but no file links on a page about downloads (owner's Fabric installer page: its button is built by script).
        val wantsFiles = !wall && text.length >= 200 && "Download links on this page" !in text &&
            Regex("(?i)\\b(download|installer|get it|latest version|release)").containsMatchIn(text) && renderer != null
        if (!wall && text.length >= 200 && !wantsFiles) return text.take(max)
        // A real browser, headless (owner: "spin up a headless browser so it fetches most sites correctly"): pages built
        // by JavaScript, robot checks that pass a browser, sites that refuse plain clients.
        renderer?.let { render ->
            val html = runCatching { render(u) }.onFailure { log("headless $u: ${it.message}") }.getOrNull()
            if (!html.isNullOrBlank()) {
                seen(html)
                val t = withFiles(html, Html.article(html))
                if (t.length >= 200) return t.take(max)
            }
        }
        if (wantsFiles) return text.take(max)
        val summary = Html.description(body)
        if (summary.length >= 40) return "(only the page's summary could be read) $summary"
        val why = when {
            status !in 200..299 -> "$host refuses automated readers ($status)"
            wall -> "$host shows a robot check instead of the page"
            else -> "$host builds its page with JavaScript, there's no text to read"
        }
        throw IllegalStateException("$why: read another result's link, or answer from the search snippets")
    }

    /** GET a page like a browser does (gzip, the page's charset); (status, body). */
    private suspend fun fetchPage(u: String): Pair<Int, String> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        var url = java.net.URL(u)
        repeat(8) {
            val c = url.openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8_000; c.readTimeout = 12_000; c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", agent)
            c.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.5")
            c.setRequestProperty("Accept-Encoding", "gzip")
            c.setRequestProperty("Upgrade-Insecure-Requests", "1")
            try {
                val code = c.responseCode
                if (code in 300..399) { val loc = c.getHeaderField("Location"); if (loc != null) { url = java.net.URL(url, loc); return@repeat } }
                val raw = (if (code < 400) c.inputStream else c.errorStream) ?: return@withContext code to ""
                val inp = if (c.contentEncoding.equals("gzip", true)) java.util.zip.GZIPInputStream(raw) else raw
                val bytes = inp.use { it.readNBytes(3 shl 20) }
                val cs = Regex("(?i)charset=([\\w-]+)").find(c.contentType.orEmpty())?.groupValues?.get(1)
                return@withContext code to String(bytes, runCatching { charset(cs ?: "UTF-8") }.getOrDefault(Charsets.UTF_8))
            } finally { c.disconnect() }
        }
        throw IllegalStateException("too many redirects")
    }

    private fun log(s: String) { runCatching { println("[web] $s") } }

    private val FILE_LINK = Regex("""href\s*=\s*["']([^"'#\s]+\.(?:iso|img|zip|7z|rar|tar|gz|xz|zst|bz2|tgz|exe|msi|dmg|pkg|apk|deb|rpm|appimage|flatpak|jar|pdf|mp3|mp4|mkv|torrent))(?:\?[^"'\s]*)?["']""", RegexOption.IGNORE_CASE)

    private val EXTS = "iso|img|zip|7z|rar|tar|gz|xz|zst|bz2|tgz|exe|msi|dmg|pkg|apk|deb|rpm|appimage|flatpak|jar|pdf|mp3|mp4|mkv|torrent"
    /** File addresses anywhere in the page's code too (CachyOS keeps its ISO links in JSON for a script). */
    private val FILE_URL = Regex("""https?://[^\s"'<>\\]+?\.(?:$EXTS)(?=["'<>\s\\?&]|$)(?:\?[^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)

    /** Absolute addresses of the files a page links to (up to 8, checksums and signatures left out). */
    internal fun fileLinks(html: String, base: String): List<String> {
        val hrefs = FILE_LINK.findAll(html).mapNotNull { m ->
            runCatching { java.net.URI(base).resolve(m.groupValues[1].replace("&amp;", "&")).toString() }.getOrNull()
        }
        val plain = html.replace("&quot;", "\"").replace("&#34;", "\"").replace("&amp;", "&").replace("\\/", "/")
        val inCode = FILE_URL.findAll(plain).map { it.value }
        // Download buttons whose address has no file name (owner: the Purpur server jar: mcjars.com's button is
        // api.purpurmc.org/v2/purpur/26.4.1/2669/download): a /download path, a `download` attribute, or "Download" as its text.
        val buttons = ANCHOR.findAll(html).mapNotNull { m ->
            val tag = m.groupValues[1]
            val href = ATTR.findAll(tag).firstOrNull { it.groupValues[1].equals("href", true) }?.let { it.groupValues[2].ifEmpty { it.groupValues[3] } } ?: return@mapNotNull null
            val label = m.groupValues[2].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            val path = href.substringBefore('?').substringBefore('#').trimEnd('/')
            val looks = Regex("""(?i)/(download|dl|get)$|/download/(latest|file|direct)$""").containsMatchIn(path) ||
                Regex("""(?i)\sdownload(\s|=|$)""").containsMatchIn(" " + tag.substringAfter(' ')) ||
                (Regex("""(?i)^(download|get|direct download)\b""").containsMatchIn(label) && label.length < 60 && !Regex("(?i)utm_|/downloads?$").containsMatchIn(href))
            if (!looks || href.startsWith("#") || href.startsWith("javascript:")) null
            else runCatching { java.net.URI(base).resolve(href.replace("&amp;", "&")).toString() }.getOrNull()?.takeIf { it.substringBefore('#') != base.substringBefore('#') }
        }
        return (hrefs + inCode + buttons).filter { it.startsWith("http") }.distinct().take(8).toList()
    }

    private val ANCHOR = Regex("""<a\b([^>]*)>(.{0,400}?)</a>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val IMG_TAG = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTR = Regex("""([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val OG_IMAGE = Regex("""<meta[^>]+(?:property|name)\s*=\s*["'](?:og:image|twitter:image)(?::src)?["'][^>]*>""", RegexOption.IGNORE_CASE)
    private val IMG_URL = Regex("""https?://[^\s"'<>()\\]+?\.(?:jpe?g|png|webp|avif)(?:\?[^\s"'<>\\]*)?(?=["'<>\s\\),]|$)""", RegexOption.IGNORE_CASE)
    private val NOT_A_PICTURE = Regex("""(?i)(icon|logo|sprite|favicon|avatar|emoji|badge|placeholder|blank|spacer|pixel|1x1|/rp/|captcha|loading|spinner|flag[-_]|button)""")

    /**
     * The pictures on a page: <img> tags (src, lazy-load data-src…, the largest of srcset), og:image, and picture
     * addresses in the page's code (Pinterest keeps them in JSON). Icons, logos and tiny ones left out; one per
     * picture (size variants of Pinterest / Fandom / Wikimedia folded into the largest).
     */
    internal fun pagePictures(html: String, base: String, limit: Int = 24): List<ImageHit> {
        fun abs(x: String): String? = runCatching { java.net.URI(base).resolve(x.trim().replace("&amp;", "&").replace(" ", "%20")).toString() }.getOrNull()?.takeIf { it.startsWith("http") }
        val found = mutableListOf<Pair<String, String>>()   // url, title
        for (m in OG_IMAGE.findAll(html)) {
            val c = ATTR.findAll(m.value).firstOrNull { it.groupValues[1].equals("content", true) }?.let { it.groupValues[2].ifEmpty { it.groupValues[3] } }
            c?.let(::abs)?.let { found += it to "" }
        }
        for (m in IMG_TAG.findAll(html)) {
            val a = ATTR.findAll(m.value).associate { it.groupValues[1].lowercase() to it.groupValues[2].ifEmpty { it.groupValues[3] } }
            val w = a["width"]?.toIntOrNull(); val h = a["height"]?.toIntOrNull()
            if ((w != null && w < 100) || (h != null && h < 100)) continue
            val set = (a["srcset"] ?: a["data-srcset"])?.split(',')?.mapNotNull { part ->
                val bits = part.trim().split(Regex("\\s+")); bits.getOrNull(0)?.let { it to (bits.getOrNull(1)?.filter { c -> c.isDigit() }?.toIntOrNull() ?: 1) }
            }?.maxByOrNull { it.second }?.first
            val src = listOf(a["data-src"], a["data-original"], a["data-lazy-src"], a["data-image"], set, a["src"])
                .firstOrNull { !it.isNullOrBlank() && !it.startsWith("data:") } ?: continue
            abs(src)?.let { found += it to (a["alt"] ?: a["title"] ?: "") }
        }
        val plain = html.replace("\\/", "/").replace("\\u002F", "/").replace("&quot;", "\"").replace("&#34;", "\"").replace("&amp;", "&")
        IMG_URL.findAll(plain).forEach { found += it.value to "" }
        fun biggest(u: String): String = u
            .replace(Regex("""(i\.pinimg\.com)/(?:\d+x\d*|originals)/"""), "$1/736x/")
            .replace(Regex("""(/revision/latest)/(?:scale-to-width-down|scale-to-width|thumbnail|smart|top-crop|zoom-crop)[^?]*"""), "$1")
            .replace(Regex("""(upload\.wikimedia\.org/.+?)/thumb/(.+?)/\d+px-[^/]+$"""), "$1/$2")
        fun key(u: String) = biggest(u).substringBefore('?').substringAfter("://").lowercase()
        val out = LinkedHashMap<String, ImageHit>()
        for ((u, t) in found) {
            if (u.endsWith(".svg", true) || NOT_A_PICTURE.containsMatchIn(u.substringAfter("://").substringAfter('/'))) continue
            val k = key(u)
            if (k in out) continue
            val full = biggest(u)
            val thumb = if ("i.pinimg.com" in full) full.replace("/736x/", "/236x/") else u
            out[k] = ImageHit(Html.text(t).take(80), thumb, full, base)
            if (out.size >= limit) break
        }
        return out.values.toList()
    }

    /** Pictures from search results' pages, when the picture search itself refused (DuckDuckGo's image API now asks for a
     *  browser challenge): the first pages that have some, read at the same time. */
    suspend fun picturesFromPages(urls: List<String>, limit: Int = 12): List<ImageHit> = kotlinx.coroutines.coroutineScope {
        urls.take(4).map { u -> async { kotlinx.coroutines.withTimeoutOrNull(20_000) { runCatching { readPage(u, 500, wantPictures = true).pictures }.getOrNull() }.orEmpty() } }
            .flatMap { it.await() }.distinctBy { it.full }.take(limit)
    }

    /** en.wikipedia.org/wiki/Title → the article as plain text (the API, not the page). */
    private suspend fun wikipediaPage(u: String, host: String): String? {
        if (!host.endsWith("wikipedia.org") || "/wiki/" !in u) return null
        val title = u.substringAfter("/wiki/").substringBefore('#').substringBefore('?')
        val o = BrainJson.parseToJsonElement(get("https://$host/w/api.php?action=query&prop=extracts&explaintext=1&redirects=1&format=json&titles=$title")) as JsonObject
        val page = ((o["query"] as? JsonObject)?.get("pages") as? JsonObject)?.values?.firstOrNull() as? JsonObject ?: return null
        return page["extract"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    /** stackoverflow.com/questions/123 (and the other Stack Exchange sites) → the question and its best answers. */
    private suspend fun stackExchangePage(u: String, host: String): String? {
        val site = when {
            host.endsWith("stackoverflow.com") -> "stackoverflow"
            host.endsWith(".stackexchange.com") -> host.removeSuffix(".stackexchange.com").removePrefix("www.")
            host in setOf("superuser.com", "serverfault.com", "askubuntu.com", "www.superuser.com", "www.serverfault.com", "www.askubuntu.com") -> host.removePrefix("www.").removeSuffix(".com")
            else -> return null
        }
        val id = Regex("/(?:questions|q|a)/(\\d+)").find(u)?.groupValues?.get(1) ?: return null
        val api = "https://api.stackexchange.com/2.3"
        fun items(json: String) = ((BrainJson.parseToJsonElement(json) as JsonObject)["items"] as? JsonArray).orEmpty().map { it as JsonObject }
        val q = items(get("$api/questions/$id?site=$site&filter=withbody")).firstOrNull() ?: return null
        val answers = items(get("$api/questions/$id/answers?site=$site&sort=votes&order=desc&pagesize=2&filter=withbody"))
        fun body(o: JsonObject) = Html.text(o["body"]?.jsonPrimitive?.contentOrNull ?: "")
        return buildString {
            appendLine("Question: " + Html.text(q["title"]?.jsonPrimitive?.contentOrNull ?: "")); appendLine(body(q).take(800))
            answers.forEachIndexed { i, a ->
                val accepted = a["is_accepted"]?.jsonPrimitive?.contentOrNull == "true"
                appendLine(); appendLine("Answer ${i + 1}" + (if (accepted) " (accepted)" else "") + ", score ${a["score"]?.jsonPrimitive?.contentOrNull}:"); appendLine(body(a))
            }
        }
    }

    companion object {
        /** A headless browser of the host (PC: Firefox / Waterfox / Chromium; phone: a WebView): url → the page's HTML. */
        @Volatile var renderer: (suspend (String) -> String?)? = null
        private val NAMED = Regex("""\s*\b(?:(?:on|in|using|with|from|via|through)\s+)?(wikipedia|wiki|duck\s*duck\s*go|ddg|searx(?:ng)?|searchx)\b\s*""", RegexOption.IGNORE_CASE)

        /**
         * An engine the owner named for this search (owner: "search Wikipedia for …"), found in [query] or in what they
         * said, and the query without it: ("wikipedia", "black holes"). Null engine = the default from the settings.
         */
        fun namedEngine(query: String, heard: String, c: BrainConfig): Pair<String?, String> {
            val m = NAMED.find(query) ?: NAMED.find(heard)
            val engine = when (m?.groupValues?.get(1)?.lowercase()?.replace(Regex("\\s+"), "")) {
                null -> null
                "wikipedia", "wiki" -> "wikipedia"
                "duckduckgo", "ddg" -> "duckduckgo"
                else -> if (c.searchUrl.isNotBlank()) "searxng" else null
            }
            val q = NAMED.replace(query, " ").replace(Regex("^\\s*(search|look up|find)\\s+(for\\s+)?", RegexOption.IGNORE_CASE), "").replace(Regex("\\s+"), " ").trim()
            return engine to q.ifBlank { query }
        }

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

    private val CHROME = Regex("""<(header|aside|form|button|iframe|template|select|dialog)\b.*?</\1>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val ARTICLE_BODY = Regex(""""articleBody"\s*:\s*"((?:[^"\\]|\\.){200,})"""")

    /**
     * The readable part of a page: a news site's articleBody (JSON-LD) when there is one, else the biggest <article>,
     * else <main>, else the body; menus, headers, forms dropped; lines of one or two words (menu items) dropped.
     */
    fun article(html: String): String {
        ARTICLE_BODY.find(html)?.let { m ->
            return runCatching { (BrainJson.parseToJsonElement("\"" + m.groupValues[1] + "\"") as kotlinx.serialization.json.JsonPrimitive).content }.getOrNull() ?: entities(m.groupValues[1])
        }
        val clean = CHROME.replace(DROP.replace(html, " "), " ")
        fun inside(tag: String) = Regex("""<$tag\b[^>]*>(.*?)</$tag>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .findAll(clean).map { it.groupValues[1] }.maxByOrNull { it.length }
        val part = inside("article")?.takeIf { it.length > 1500 } ?: inside("main")?.takeIf { it.length > 1500 } ?: clean
        return text(part).lines().filter { l -> l.split(' ').size >= 4 || l.any { it.isDigit() } }.joinToString("\n")
    }

    /** The page's own summary (meta description / og:description), for pages that can't be read. */
    fun description(html: String): String {
        val metas = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE).findAll(html.take(200_000)).map { it.value }
        val m = metas.firstOrNull { Regex("""(name|property)\s*=\s*["'](og:)?description["']""", RegexOption.IGNORE_CASE).containsMatchIn(it) } ?: return ""
        return entities(Regex("""content\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE).find(m)?.groupValues?.get(1) ?: "").trim()
    }

    fun text(html: String): String = entities(TAG.replace(BLOCK.replace(DROP.replace(html, " "), "\n"), ""))
        .lines().map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }.joinToString("\n")

    private fun StringBuilder.appendCodePoint(cp: Int) {
        if (cp < 0x10000) append(cp.toChar()) else { val v = cp - 0x10000; append((0xD800 + (v shr 10)).toChar()); append((0xDC00 + (v and 0x3FF)).toChar()) }
    }
}
