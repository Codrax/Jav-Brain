package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "it failed to just read the pictures from the <img> tag … for pinterest … the pictures surely must have loaded".
class PagePicturesTest {
    private val web = WebSearch { BrainConfig() }

    @Test fun imgTagsLazyAndSrcset() {
        val html = """<html><head><meta property="og:image" content="https://site.org/cover.jpg"></head><body>
            <img src="/static/logo.png" alt="logo">
            <img src="data:image/gif;base64,AAA" data-src="https://static.wikia.nocookie.net/ddlc/images/a/a1/Sayori.png/revision/latest/scale-to-width-down/185?cb=1" alt="Sayori smiling">
            <img srcset="/p/small.jpg 320w, /p/big.jpg 1280w" src="/p/small.jpg">
            <img src="/p/tiny.jpg" width="16" height="16">
            <img src="https://site.org/icons/star.svg"></body></html>"""
        val p = web.pagePictures(html, "https://site.org/gallery")
        assertEquals(listOf("https://site.org/cover.jpg", "https://static.wikia.nocookie.net/ddlc/images/a/a1/Sayori.png/revision/latest?cb=1", "https://site.org/p/big.jpg"),
            p.map { it.full }, p.toString())
        assertEquals("Sayori smiling", p[1].title)
    }

    @Test fun picturesInThePagesCode() {
        // Pinterest: in JSON, several sizes of each pin.
        val html = """<script>{"images":{"170x":{"url":"https:\/\/i.pinimg.com\/170x\/06\/9b\/b8\/069b.jpg"},"736x":{"url":"https:\/\/i.pinimg.com\/736x\/06\/9b\/b8\/069b.jpg"},
            "orig":"https://i.pinimg.com/originals/06/9b/b8/069b.jpg"},"x":"https://i.pinimg.com/236x/2a/4d/22/2a4d.jpg"}</script>"""
        val p = web.pagePictures(html, "https://www.pinterest.com/ideas/x/1/")
        assertTrue(p.any { it.full == "https://i.pinimg.com/736x/06/9b/b8/069b.jpg" } && p.any { it.full == "https://i.pinimg.com/736x/2a/4d/22/2a4d.jpg" }, p.toString())
        assertEquals(2, p.size, p.toString())
    }
}
