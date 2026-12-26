package jav.brain

import kotlinx.coroutines.runBlocking
import kotlin.test.Test

/** Real searches: only with JAV_LIVE_WEB=1 (sends the queries to the search sites). */
class WebSearchLiveTest {
    @Test fun live() {
        if (System.getenv("JAV_LIVE_WEB") != "1") return
        runBlocking {
            for (engine in listOf("duckduckgo", "wikipedia")) {
                val w = WebSearch { BrainConfig(searchEngine = engine) }
                println("== $engine\n" + runCatching { w.searchText("how tall the Eiffel Tower is") }.fold({ it }, { "FAILED: $it" }))
                w.images("Eiffel Tower").forEach { println("  image: ${it.title} | ${it.thumb.take(80)}") }
            }
        }
    }
}
