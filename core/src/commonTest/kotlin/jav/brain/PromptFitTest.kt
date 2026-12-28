package jav.brain

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The phone's 8k window: with every module linked the full device list didn't fit ("prefix decode failed"). */
class PromptFitTest {
    private val all = ActionHints.args.keys.toList()
    private fun pick(vararg p: String) = all.filter { a -> p.any { a.startsWith("$it.") } }
    private val many = listOf(
        DeviceInfo("s", "this Jav", "self", true, actions = pick("conversation", "math", "units", "random", "time", "app", "web", "weather", "exchange", "places", "screen", "picture", "jobs", "download", "ai", "osm")),
        DeviceInfo("p", "S23", "android", true, actions = all.filter { a -> listOf("email.", "message.", "knowledge.", "workflows.").none { a.startsWith(it) } }.take(70), model = "samsung SM-S911B"),
        DeviceInfo("c", "codrut-desktop", "linux", true, actions = all.take(53)),
        DeviceInfo("e", "email", "service", true, actions = pick("email")),
        DeviceInfo("m", "matrix", "service", true, actions = pick("message")),
        DeviceInfo("k", "knowledge", "service", true, actions = pick("knowledge")),
        DeviceInfo("d", "caldav", "service", true, actions = pick("calendar", "tasks", "contacts")),
    )
    private val facts = Knowledge(facts = List(40) { "The owner's thing number $it is something fairly ordinary, said in one sentence." })
    private fun cfg(ctx: Int) = BrainConfig().let { it.copy(model = it.model.copy(contextSize = ctx)) }

    @Test fun everyModuleLinkedStillFitsThePhonesWindow() = runBlocking {
        val f = PromptBuilder.fitted(cfg(8_192), facts, many)
        assertTrue(f.fits, "est ${ConversationMemory.estimate(f.text)}")
        assertTrue(f.level > 0)
        for (d in many) for (a in d.actions.filter { it !in ActionHints.hidden }) assertTrue(a in f.text, a)
    }

    @Test fun aRealCountKeepsMoreDetail() = runBlocking {
        val estimated = PromptBuilder.fitted(cfg(8_192), facts, many)
        // A tokenizer packing ~4.5 characters a token (Qwen on English) needs less shortening than the cautious estimate.
        val counted = PromptBuilder.fitted(cfg(8_192), facts, many) { it.length * 2 / 9 }
        assertTrue(counted.fits)
        assertTrue(counted.level <= estimated.level)
        assertEquals(counted.text.length * 2 / 9, counted.tokens)
    }

    @Test fun aFewDevicesKeepEveryHint() = runBlocking {
        val few = listOf(many[0], many[3])
        val f = PromptBuilder.fitted(cfg(8_192), facts, few)
        assertEquals(0, f.level)
        assertEquals(PromptBuilder.system(cfg(8_192), facts, few), f.text)
    }

    @Test fun theOwnersDeviceKeepsItsHintsLongest() {
        // Names alone for everything else, but the phone's alarm hint stays (its model picked the calendar for alarms without it).
        val phone = DeviceInfo("p", "S23", "android", true, actions = listOf("alarm.viewalarms", "calendar.viewevents"))
        val pc = DeviceInfo("c", "codrut-desktop", "linux", true, actions = listOf("weather.get", "calendar.viewevents"))
        val keep = { d: DeviceInfo -> d.name == "S23" }
        val l4 = PromptBuilder.system(cfg(8_192), facts, listOf(pc, phone), 4, keep)
        assertTrue(ActionHints.describe("alarm.viewalarms") in l4, l4)
        assertTrue(ActionHints.describe("calendar.viewevents") in l4)
        assertTrue(ActionHints.describe("weather.get") !in l4 && "weather.get" in l4)
        val l5 = PromptBuilder.system(cfg(8_192), facts, listOf(pc, phone), 5, keep)
        assertTrue(ActionHints.describe("alarm.viewalarms", 2) in l5, l5)
        val l6 = PromptBuilder.system(cfg(8_192), facts, listOf(pc, phone), 6, keep)
        assertTrue(ActionHints.describe("alarm.viewalarms", 2) !in l6 && "alarm.viewalarms" in l6)
    }

    @Test fun shorterHints() {
        assertEquals("weather.get(place: a city, or empty for the owner's home -> now and the next 7 days)", ActionHints.describe("weather.get", 1))
        assertEquals("weather.get(place: a city, or empty for the owner's home)", ActionHints.describe("weather.get", 2))
        assertEquals("weather.get", ActionHints.describe("weather.get", 3))
    }
}
