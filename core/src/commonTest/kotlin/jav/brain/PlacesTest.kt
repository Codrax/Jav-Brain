package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Places, opening hours, OSM drafts and signatures (owner, 2026-12-27). */
class PlacesTest {
    // minute, hour, day of month, month, day of week (0 = Sunday)
    private fun at(h: Int, m: Int, dow: Int) = intArrayOf(m, h, 27, 12, dow)

    @Test fun wordsOfASearch() {
        assertEquals("pizza", Places.term("pizza places that are open nearby"))
        assertEquals("pharmacy", Places.term("pharmacies near me"))
        assertEquals("coffee shop", Places.term("coffee shops"))
        assertEquals("la paul pizza", Places.term("Is La Paul pizza place open"))
    }

    @Test fun openingHours() {
        val h = "Mo-Fr 09:00-18:00; Sa 10:00-14:00; Su off"
        assertEquals(true to "open until 18:00", OpeningHours.now(h, at(12, 0, 3)))
        assertEquals(false to "closed, opens at 10:00", OpeningHours.now(h, at(8, 0, 6)))
        assertEquals(false, OpeningHours.now(h, at(11, 0, 0)).first)
        assertTrue(OpeningHours.now(h, at(11, 0, 0)).second.contains("tomorrow at 09:00"))
        // Past midnight, two ranges, 24/7, and what isn't followed.
        assertEquals(true to "open until 02:00", OpeningHours.now("Mo-Su 18:00-02:00", at(1, 30, 2)))
        assertEquals(false to "closed, opens at 13:00", OpeningHours.now("Mo-Fr 08:00-12:00,13:00-17:00", at(12, 30, 1)))
        assertEquals(true, OpeningHours.now("24/7", at(3, 0, 0)).first)
        assertEquals(null, OpeningHours.now("Jan-Mar Mo-Fr 09:00-17:00; PH off", at(12, 0, 1)).first)
    }

    @Test fun osmDraft() {
        assertEquals(Triple("Strada Mihai Eminescu", "5", "Timisoara"), OsmEdit.address("Strada Mihai Eminescu 5, Timisoara"))
        assertEquals(Triple("Main Street", "12", "Springfield"), OsmEdit.address("12 Main Street, 300011 Springfield"))
        assertEquals("amenity=restaurant" to "pizza", OsmEdit.kindTag("pizza restaurant"))
        assertEquals("shop=bakery" to "", OsmEdit.kindTag("Bakery"))
        val tags = OsmEdit.Draft("La Paul", "amenity=restaurant", "Strada X", "5", "Timisoara", "Mo-Su 10:00-22:00", cuisine = "pizza").tags()
        assertEquals("restaurant", tags["amenity"]); assertEquals("Mo-Su 10:00-22:00", tags["opening_hours"]); assertEquals("pizza", tags["cuisine"])
    }

    @Test fun distances() {
        assertTrue(Places.distance(45.7489, 21.2087, 45.7537, 21.2257) in 1_300..1_550)
        assertEquals("1.4 km", Places.distanceText(1_420))
        assertEquals("350 m", Places.distanceText(347))
    }
}

class SignatureTest {
    private fun sent(cfg: BrainConfig, plan: String): List<String> {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val gw = object : DeviceGateway {
            override suspend fun devices() = listOf(
                DeviceInfo("ph", "S23", "android", true, listOf("android-message"), listOf("android-message.send")),
                DeviceInfo("mx", "Matrix", "matrix", true, listOf("message"), listOf("message.send")),
                DeviceInfo("em", "Email", "email", true, listOf("email"), listOf("email.send")))
            override suspend fun control(uuid: String, action: String, args: JsonObject, timeoutMs: Long): ActionOutcome {
                calls += "$action ${args["text"]} footer=${args["footer"]}"
                return ActionOutcome("", action, true, buildJsonObject { put("sent", true) })
            }
        }
        var n = 0
        val b = Supervisor(cfg.copy(deviceId = "S23", speculative = false), FakeLlm { listOf(plan).getOrElse(n++) {
            """{"addressed": true, "say": "Sent.", "actions": [], "then": "listen"}""" } },
            { gw }, StaticKnowledge(Knowledge(personality = "p")), { null }, object : OutputSink { override suspend fun emit(d: OutputDirective) {} },
            { System.currentTimeMillis() }, { "now" })
        b.start(); b.input("send it")
        runBlocking { withTimeout(5_000) { while (b.turns.value.none { it.status == "done" }) delay(10) } }
        return calls.toList()
    }
    private val plan = """{"addressed": true, "say": "Sending.", "actions": [
        {"device": "S23", "action": "android-message.send", "args": {"to": "Ana", "text": "On my way"}},
        {"device": "Matrix", "action": "message.send", "args": {"chat": "Ana", "text": "On my way"}},
        {"device": "Email", "action": "email.send", "args": {"to": "ana@example.com", "subject": "Hi", "text": "On my way"}}], "then": "continue"}"""

    @Test fun signedByDefault() {
        val c = sent(BrainConfig(), plan)
        assertTrue(c.any { it.startsWith("android-message.send \"On my way\\n(sent by Jav Assistant)\"") }, c.toString())
        assertTrue(c.any { it.startsWith("message.send \"On my way\\n(sent by Jav Assistant)\"") }, c.toString())
        assertTrue(c.any { it.startsWith("email.send \"On my way\"") && it.endsWith("footer=true") }, c.toString())
    }

    @Test fun switchedOff() {
        val c = sent(BrainConfig(signSms = false, signMessages = false, signEmail = false), plan)
        assertTrue(c.any { it.startsWith("android-message.send \"On my way\" ") }, c.toString())
        assertTrue(c.any { it.startsWith("message.send \"On my way\" ") }, c.toString())
        assertTrue(c.any { it.startsWith("email.send") && it.endsWith("footer=false") }, c.toString())
    }
}
