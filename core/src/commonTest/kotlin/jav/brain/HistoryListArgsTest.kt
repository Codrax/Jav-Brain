package jav.brain

import kotlin.test.Test
import kotlin.test.assertTrue

// Owner: "on PC it's stuck doing something, processes forever": a filesystem.delete {paths: [...]} in the history made
// every later request fail when the conversation was compressed ("JsonArray is not a JsonPrimitive").
class HistoryListArgsTest {
    @Test fun listArgumentsSummarize() {
        val m = ConversationMemory { 20 }
        m.add(Msg("user", "Transcript: \"delete the pdf and the picture\""),
            Msg("assistant", """{"addressed": true, "say": "Deleting them.", "actions": [{"device": "desktop", "action": "filesystem.delete", "args": {"paths": ["/a.pdf", "/b.jpg"], "recursive": false, "x": {"k": 1}}}], "then": "continue"}"""),
            Msg("user", "Results: ok"))
        m.add(Msg("user", "Transcript: \"thanks\""), Msg("assistant", """{"addressed": true, "say": "You're welcome.", "actions": [], "then": "listen"}"""))
        m.compactAll()
        val text = m.messages().joinToString("\n") { it.content }
        assertTrue("filesystem.delete" in text && "/a.pdf" in text, text)
    }
}
