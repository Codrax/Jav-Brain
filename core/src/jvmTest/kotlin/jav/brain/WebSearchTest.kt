package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WebSearchTest {
    @Test fun parsesDuckDuckGo() {
        val html = javaClass.getResource("/ddg-sample.html")!!.readText()
        val hits = WebSearch.ddg(html)
        assertTrue(hits.size >= 5, "hits: ${hits.size}")
        assertEquals("Canberra - Wikipedia", hits[0].title)
        assertEquals("https://en.wikipedia.org/wiki/Canberra", hits[0].url)
        assertTrue(hits[0].snippet.startsWith("Canberra") && "capital city of Australia" in hits[0].snippet, hits[0].snippet)
        assertTrue(hits.none { "<" in it.title || "&amp;" in it.title })
    }

    @Test fun pageText() {
        val t = Html.text("<html><head><title>x</title></head><body><script>var a=1</script><h1>Hi &amp; bye</h1><p>One&nbsp;two</p><p>&#169; 2026</p></body></html>")
        assertEquals("Hi & bye\nOne two\n© 2026", t)
    }
}
