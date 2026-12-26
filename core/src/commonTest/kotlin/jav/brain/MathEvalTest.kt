package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MathEvalTest {
    private fun c(s: String) = MathEval.calc(s)

    @Test fun symbols() {
        assertEquals("391", c("17*23"))
        assertEquals("14", c("2+3*4"))
        assertEquals("20", c("(2+3)*4"))
        assertEquals("1024", c("2^10"))
        assertEquals("-8", c("-2^3"))
        assertEquals("3.333333333", c("10/3"))
        assertEquals("0.3", c("0.1+0.2"))
        assertEquals("120", c("5!"))
        assertEquals("1", c("10 mod 3"))
        assertEquals("12", c("15% * 80"))
        assertEquals("1.414213562", c("sqrt(2)"))
        assertEquals("0.5", c("sin(30)"))
        assertEquals("6.283185307", c("2pi"))
        assertEquals("125", c("1,000 / 8"))
        assertEquals("1e+20", c("10^20"))
    }

    @Test fun spokenWords() {
        assertEquals("391", c("what's 17 times 23?"))
        assertEquals("391", c("17 x 23"))
        assertEquals("12", c("15 percent of 80"))
        assertEquals("1024", c("2 to the power of 10"))
        assertEquals("12", c("square root of 144"))
        assertEquals("0.5", c("sine of 30 degrees"))
        assertEquals("49", c("7 squared"))
        assertEquals("19", c("Jav, what is 9 plus 10"))
        assertEquals("2.5", c("5 divided by 2"))
        assertEquals("3.5", c("3 point 5"))
        assertEquals("720", c("6 factorial"))
    }

    @Test fun refusals() {
        assertFailsWith<MathEval.MathException> { c("1/0") }
        assertFailsWith<MathEval.MathException> { c("set the volume to 50") }
        assertFailsWith<MathEval.MathException> { c("sqrt(-1)") }
        assertFailsWith<MathEval.MathException> { c("2 +") }
    }

    /** The model answered a calculation itself, wrongly: the brain works it out and says the right number. */
    @Test fun wrongAnswerIsFixed() = runBlocking {
        val llm = FakeLlm { """{"addressed":true,"say":"17 times 23 is 381.","actions":[],"then":"listen"}""" }
        val said = mutableListOf<String>()
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") synchronized(said) { said += d.text } } },
            { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("Jav, what's 17 times 23?")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        delay(200)
        assertEquals(listOf("That's 391."), said)
    }

    @Test fun rightAnswerIsKept() = runBlocking {
        val llm = FakeLlm { """{"addressed":true,"say":"9 plus 10 is 19.","actions":[],"then":"listen"}""" }
        val said = mutableListOf<String>()
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") synchronized(said) { said += d.text } } },
            { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("what is 9 plus 10")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        delay(200)
        assertTrue(said == listOf("9 plus 10 is 19."), said.toString())
    }

    @Test fun namedSearchEngine() {
        val c = BrainConfig()
        assertEquals("wikipedia" to "black holes", WebSearch.namedEngine("black holes", "search Wikipedia for black holes", c))
        assertEquals("duckduckgo" to "rust 1.90 release", WebSearch.namedEngine("rust 1.90 release on DuckDuckGo", "", c))
        assertEquals(null to "black holes", WebSearch.namedEngine("black holes", "look up black holes", c))
        assertEquals(null to "black holes", WebSearch.namedEngine("black holes on searxng", "", c))   // no SearXNG set up
    }
}
