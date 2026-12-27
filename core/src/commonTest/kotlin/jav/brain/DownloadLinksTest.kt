package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "it embarrassingly failed to do a simple task of downloading a minecraft server jar": mcjars.com's Download
// button points at api.purpurmc.org/v2/purpur/26.4.1/2669/download (no file name), so no "Download links" were listed.
class DownloadLinksTest {
    @Test fun buttonsWithoutAFileName() {
        val html = """<a href="/purpur">Purpur</a><a class="btn" href="https://api.purpurmc.org/v2/purpur/26.4.1/2669/download"><svg></svg><span>Download</span></a>
            <a href="https://sparkedhost.com/?utm_source=mcjars">Get a server</a><a href="/files/tool.zip">zip</a><a href="https://x.org/get" download>x</a>"""
        val links = WebSearch { BrainConfig() }.fileLinks(html, "https://mcjars.com/purpur/26.4.1-2669")
        assertTrue("https://api.purpurmc.org/v2/purpur/26.4.1/2669/download" in links, links.toString())
        assertTrue("https://mcjars.com/files/tool.zip" in links && "https://x.org/get" in links, links.toString())
        assertEquals(3, links.size, links.toString())
    }
}
