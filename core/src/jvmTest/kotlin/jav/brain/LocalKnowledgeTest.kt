package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// Owner: "if no proxy server is defined, Javy should still be able to use memory, just local only. Same for personality".
class LocalKnowledgeTest {
    @Test fun remembersForgetsAndKeepsComments() = kotlinx.coroutines.runBlocking {
        val dir = kotlin.io.path.createTempDirectory("jav-lk").toFile()
        try {
            val k = LocalKnowledge(dir, DefaultKnowledge.of(BrainConfig()))
            assertTrue(k.current().personality.isNotBlank())
            assertTrue(k.remember("The owner's cat is called Star"))
            assertTrue(!k.remember("the owner's cat is called star."))
            assertEquals(listOf("The owner's cat is called Star."), k.current().facts)
            assertEquals(1, k.forget("cat").size)
            k.set("Be brief.", listOf("A", "B"))
            val again = LocalKnowledge(dir, DefaultKnowledge.of(BrainConfig())).current()
            assertEquals("Be brief.", again.personality); assertEquals(listOf("A", "B"), again.facts)
            assertTrue(java.io.File(dir, "facts.txt").readText().startsWith("#"))
        } finally { dir.deleteRecursively() }
    }
}
