package jav.brain

import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * The text of a PDF (owner: "it should also be able to read PDFs"), on the JDK alone (no PDF library in the cache):
 * objects and object streams, FlateDecode, text operators (Tj, TJ, ', ") and the fonts' ToUnicode maps (bfchar /
 * bfrange). Enough for ordinary documents; scanned pages (pictures only) have no text, and odd encodings may come out
 * wrong. Null = not a PDF or nothing readable.
 */
internal object PdfText {
    private class Obj(val dict: String, val stream: ByteArray?)

    fun text(pdf: ByteArray, max: Int = 200_000): String? {
        if (pdf.size < 8 || String(pdf, 0, 5, Charsets.ISO_8859_1) != "%PDF-") return null
        val objs = objects(pdf)
        // Fonts: resource name (/F1) → ToUnicode map (the first font of that name wins; good enough for one document).
        val cmaps = HashMap<Int, Map<Int, String>>()
        fun cmapOf(fontObj: Int): Map<Int, String>? = cmaps.getOrPut(fontObj) {
            val f = objs[fontObj] ?: return null
            val ref = Regex("""/ToUnicode\s+(\d+)\s+\d+\s+R""").find(f.dict)?.groupValues?.get(1)?.toInt()
                ?: Regex("""/DescendantFonts\s*\[\s*(\d+)\s+\d+\s+R""").find(f.dict)?.let { return null }
                ?: return null
            objs[ref]?.stream?.let { parseCmap(String(it, Charsets.ISO_8859_1)) } ?: emptyMap()
        }.takeIf { it.isNotEmpty() }
        val fontNames = HashMap<String, Int>()
        for (o in objs.values) {
            val fontDicts = Regex("""/Font\s*<<(.*?)>>""", RegexOption.DOT_MATCHES_ALL).findAll(o.dict).map { it.groupValues[1] }.toMutableList()
            Regex("""/Font\s+(\d+)\s+\d+\s+R""").findAll(o.dict).forEach { m -> objs[m.groupValues[1].toInt()]?.let { fontDicts += it.dict } }
            for (d in fontDicts) Regex("""/([^\s/<>\[\]()]+)\s+(\d+)\s+\d+\s+R""").findAll(d).forEach { m -> fontNames.putIfAbsent(m.groupValues[1], m.groupValues[2].toInt()) }
        }
        // Content streams in page order when the pages say so, else every stream that draws text.
        val pageContents = objs.entries.filter { Regex("""/Type\s*/Page\b(?!s)""").containsMatchIn(it.value.dict) }.sortedBy { it.key }.flatMap { (_, p) ->
            Regex("""/Contents\s*(?:\[(.*?)]|(\d+)\s+\d+\s+R)""", RegexOption.DOT_MATCHES_ALL).find(p.dict)?.let { m ->
                if (m.groupValues[2].isNotEmpty()) listOf(m.groupValues[2].toInt())
                else Regex("""(\d+)\s+\d+\s+R""").findAll(m.groupValues[1]).map { it.groupValues[1].toInt() }.toList()
            }.orEmpty()
        }
        val streams = (pageContents.ifEmpty { objs.keys.sorted() }).mapNotNull { objs[it]?.stream }
            .filter { s -> String(s, Charsets.ISO_8859_1).let { "BT" in it && ("Tj" in it || "TJ" in it) } }
        val out = StringBuilder()
        for (s in streams) {
            draw(String(s, Charsets.ISO_8859_1), out) { name -> fontNames[name]?.let(::cmapOf) }
            out.append("\n\n")
            if (out.length > max) break
        }
        return out.toString().lines().joinToString("\n") { it.replace(Regex("[ \\t]+"), " ").trim() }
            .replace(Regex("\n{3,}"), "\n\n").trim().take(max).ifBlank { null }
    }

    private fun objects(pdf: ByteArray): Map<Int, Obj> {
        val s = String(pdf, Charsets.ISO_8859_1)
        val out = HashMap<Int, Obj>()
        val head = Regex("""(?<![0-9])(\d+)\s+(\d+)\s+obj\b""")
        var m = head.find(s)
        while (m != null) {
            val num = m.groupValues[1].toInt()
            val start = m.range.last + 1
            val end = s.indexOf("endobj", start).takeIf { it > 0 } ?: s.length
            val body = s.substring(start, end)
            val si = Regex("""\bstream\r?\n""").find(body)
            val obj = if (si != null) {
                val dict = body.substring(0, si.range.first)
                val from = start + si.range.last + 1
                val len = Regex("""/Length\s+(\d+)(?!\s+\d+\s+R)""").find(dict)?.groupValues?.get(1)?.toIntOrNull()
                val to = (if (len != null && from + len <= end) from + len else s.indexOf("endstream", from).takeIf { it in from..end } ?: end)
                Obj(dict, decode(dict, pdf.copyOfRange(from, to)))
            } else Obj(body, null)
            out[num] = obj
            m = head.find(s, end)
        }
        // Object streams (PDF 1.5+): fonts and pages often live in them.
        for (o in out.values.toList()) {
            if (o.stream == null || !Regex("""/Type\s*/ObjStm""").containsMatchIn(o.dict)) continue
            val n = Regex("""/N\s+(\d+)""").find(o.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val first = Regex("""/First\s+(\d+)""").find(o.dict)?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val txt = String(o.stream, Charsets.ISO_8859_1)
            val nums = txt.take(first).trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.chunked(2).take(n).filter { it.size == 2 }
            nums.forEachIndexed { i, (num, off) ->
                val a = first + off; val b = if (i + 1 < nums.size) first + nums[i + 1][1] else txt.length
                if (a in 0..b && b <= txt.length) out.putIfAbsent(num, Obj(txt.substring(a, b), null))
            }
        }
        return out
    }

    private fun decode(dict: String, raw: ByteArray): ByteArray? = when {
        Regex("""/(DCTDecode|JPXDecode|CCITTFaxDecode|JBIG2Decode)""").containsMatchIn(dict) -> null   // pictures
        "/FlateDecode" in dict -> runCatching {
            val inf = Inflater(); inf.setInput(raw)
            val o = ByteArrayOutputStream(); val buf = ByteArray(65536)
            while (!inf.finished()) { val k = inf.inflate(buf); if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break; o.write(buf, 0, k); if (o.size() > 50_000_000) break }
            inf.end(); o.toByteArray()
        }.getOrNull()
        Regex("""/Filter""").containsMatchIn(dict) -> null
        else -> raw
    }

    /** bfchar / bfrange → code → text. */
    private fun parseCmap(c: String): Map<Int, String> {
        val map = HashMap<Int, String>()
        fun hex(h: String): Int = h.toIntOrNull(16) ?: 0
        fun uni(h: String): String = h.chunked(4).mapNotNull { it.toIntOrNull(16) }.map { it.toChar() }.joinToString("")
        Regex("""beginbfchar(.*?)endbfchar""", RegexOption.DOT_MATCHES_ALL).findAll(c).forEach { b ->
            Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]*)>""").findAll(b.groupValues[1]).forEach { map[hex(it.groupValues[1])] = uni(it.groupValues[2]) }
        }
        Regex("""beginbfrange(.*?)endbfrange""", RegexOption.DOT_MATCHES_ALL).findAll(c).forEach { b ->
            Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*(<[0-9A-Fa-f]*>|\[[^\]]*])""").findAll(b.groupValues[1]).forEach { m ->
                val lo = hex(m.groupValues[1]); val hi = hex(m.groupValues[2]).coerceAtMost(lo + 65535)
                val dst = m.groupValues[3]
                if (dst.startsWith("[")) Regex("""<([0-9A-Fa-f]*)>""").findAll(dst).forEachIndexed { i, x -> map[lo + i] = uni(x.groupValues[1]) }
                else { val h = dst.trim('<', '>'); val base = hex(h.takeLast(4)); val pre = uni(h.dropLast(4))
                    for (code in lo..hi) map[code] = pre + (base + code - lo).toChar() }
            }
        }
        // Two-byte codes when the codespace says so.
        if (Regex("""begincodespacerange\s*<[0-9A-Fa-f]{4}>""").containsMatchIn(c)) map[-2] = "2"
        return map
    }

    /** Runs a content stream's text operators into [out]. */
    private fun draw(cs: String, out: StringBuilder, font: (String) -> Map<Int, String>?) {
        var cmap: Map<Int, String>? = null
        val operands = ArrayList<Any>()
        fun show(bytes: ByteArray) {
            val m = cmap
            if (m == null) { out.append(String(bytes, Charsets.ISO_8859_1)); return }
            val two = m[-2] != null
            var i = 0
            while (i < bytes.size) {
                val code = if (two && i + 1 < bytes.size) ((bytes[i].toInt() and 0xff) shl 8) or (bytes[i + 1].toInt() and 0xff) else bytes[i].toInt() and 0xff
                out.append(m[code] ?: "")
                i += if (two) 2 else 1
            }
        }
        var i = 0
        val n = cs.length
        while (i < n) {
            val c = cs[i]
            when {
                c == '(' -> { val (b, e) = literal(cs, i); operands.add(b); i = e }
                c == '<' && i + 1 < n && cs[i + 1] != '<' -> { val e = cs.indexOf('>', i).let { if (it < 0) n else it }
                    operands.add(cs.substring(i + 1, e).filter { it.isLetterOrDigit() }.let { h -> (if (h.length % 2 == 1) h + "0" else h).chunked(2).map { it.toInt(16).toByte() }.toByteArray() }); i = e + 1 }
                c == '[' -> { operands.add("["); i++ }
                c == ']' -> { val k = operands.lastIndexOf("["); if (k >= 0) { val arr = ArrayList(operands.subList(k + 1, operands.size)); while (operands.size > k) operands.removeAt(operands.size - 1); operands.add(arr) }; i++ }
                c == '/' -> { var e = i + 1; while (e < n && !cs[e].isWhitespace() && cs[e] !in "/[]()<>{}") e++; operands.add(cs.substring(i, e)); i = e }
                c == '%' -> { while (i < n && cs[i] != '\n' && cs[i] != '\r') i++ }
                c.isWhitespace() -> i++
                else -> {
                    var e = i; while (e < n && !cs[e].isWhitespace() && cs[e] !in "/[]()<>{}%") e++
                    if (e == i) e = i + 1
                    val tok = cs.substring(i, e); i = e
                    val num = tok.toDoubleOrNull()
                    if (num != null) { operands.add(num); continue }
                    when (tok) {
                        "Tf" -> { (operands.getOrNull(operands.size - 2) as? String)?.takeIf { it.startsWith("/") }?.let { cmap = font(it.drop(1)) } }
                        "Tj" -> (operands.lastOrNull() as? ByteArray)?.let(::show)
                        "'", "\"" -> { out.append('\n'); (operands.lastOrNull() as? ByteArray)?.let(::show) }
                        "TJ" -> (operands.lastOrNull() as? List<*>)?.forEach { x -> when (x) { is ByteArray -> show(x); is Double -> if (x < -180) out.append(' ') } }
                        "T*" -> out.append('\n')
                        "Td", "TD" -> { val y = operands.getOrNull(operands.size - 1) as? Double ?: 0.0; val x = operands.getOrNull(operands.size - 2) as? Double ?: 0.0
                            if (kotlin.math.abs(y) > 0.5) out.append('\n') else if (x > 1) out.append(' ') }
                        "Tm" -> out.append('\n')
                        "ET" -> out.append('\n')
                    }
                    operands.clear()
                }
            }
        }
    }

    private fun literal(s: String, from: Int): Pair<ByteArray, Int> {
        val o = ByteArrayOutputStream(); var i = from + 1; var depth = 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '\\' && i + 1 < s.length -> {
                    val d = s[i + 1]
                    when (d) {
                        'n' -> o.write(10); 'r' -> o.write(13); 't' -> o.write(9); 'b' -> o.write(8); 'f' -> o.write(12)
                        '\r', '\n' -> {}
                        in '0'..'7' -> { var e = i + 1; while (e < s.length && e < i + 4 && s[e] in '0'..'7') e++; o.write(s.substring(i + 1, e).toInt(8)); i = e - 2 }
                        else -> o.write(d.code)
                    }
                    i += 2; continue
                }
                c == '(' -> { depth++; o.write(c.code) }
                c == ')' -> { depth--; if (depth == 0) return o.toByteArray() to i + 1; o.write(c.code) }
                else -> o.write(c.code and 0xff)
            }
            i++
        }
        return o.toByteArray() to s.length
    }
}

internal actual fun pdfText(bytes: ByteArray): String? = runCatching { PdfText.text(bytes) }.getOrNull()

/** A picture from the web for picture.look (≤ 20 MB). */
internal actual suspend fun fetchBytes(url: String): ByteArray = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val c = java.net.URI(url).toURL().openConnection() as java.net.HttpURLConnection
    c.setRequestProperty("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36")
    c.connectTimeout = 10_000; c.readTimeout = 20_000; c.instanceFollowRedirects = true
    if (c.responseCode !in 200..299) error("${c.responseCode} from $url")
    c.inputStream.use { inp ->
        val o = ByteArrayOutputStream(); val buf = ByteArray(65536)
        while (true) { val k = inp.read(buf); if (k < 0) break; o.write(buf, 0, k); if (o.size() > 20 shl 20) error("over 20 MB") }
        o.toByteArray()
    }
}
