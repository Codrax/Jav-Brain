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

class PlacesAskTest {
    private val b = Supervisor(BrainConfig(), FakeLlm { "" }, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
        object : OutputSink { override suspend fun emit(d: OutputDirective) {} }, System::currentTimeMillis, { "now" })
    private fun ask(t: String) = b.placesAsked(t)?.let { it.action + " " + it.args }

    @kotlin.test.Test fun places() {
        println(listOf("Yo, you device. Look for pizza places nearby.", "Now look for nearby locations for pizza places.", "Look for restaurants near this location",
            "Which pharmacies are open near me?", "Tell me if the nearby Lidl is open", "Find the nearest pharmacy", "Find me the address of the Polytechnic University of Timisoara", "Is La Pronto open?",
            "What are pizza places that are open nearby", "pizza near Piata Victoriei").map { it + " → " + ask(it) }.joinToString("\n"))
        kotlin.test.assertEquals("""places.search {"query":"pizza","near":"","within":"nearby"}""", ask("Yo, you device. Look for pizza places nearby."))
        kotlin.test.assertEquals("""places.search {"query":"pizza","near":"","within":"nearby"}""", ask("Now look for nearby locations for pizza places."))
        kotlin.test.assertEquals("""places.search {"query":"restaurant","near":"","within":"nearby"}""", ask("Look for restaurants near this location"))
        kotlin.test.assertEquals("""places.search {"query":"pharmacy","near":"","within":"nearby","open":"true"}""", ask("Which pharmacies are open near me?"))
        kotlin.test.assertEquals("""places.search {"query":"Polytechnic University of Timisoara","near":""}""", ask("Find me the address of the Polytechnic University of Timisoara"))
        kotlin.test.assertEquals("""places.info {"name":"La Pronto"}""", ask("Is La Pronto open?"))
        kotlin.test.assertEquals("""places.search {"query":"pizza","near":"Piata Victoriei","within":"nearby"}""", ask("pizza near Piata Victoriei"))
        kotlin.test.assertEquals("""places.search {"query":"lidl","near":"","within":"nearby"}""", ask("Tell me if the nearby Lidl is open"))
        kotlin.test.assertEquals("""places.search {"query":"lidl","near":"","within":"nearest"}""", ask("Is the nearest Lidl open?"))
        kotlin.test.assertEquals("""places.search {"query":"pharmacy","near":"","within":"nearest"}""", ask("Find the nearest pharmacy"))
        kotlin.test.assertEquals("""places.search {"query":"supermarket","near":"","within":"nearby"}""", ask("supermarkets in the area"))
        kotlin.test.assertEquals("""places.search {"query":"ikea","near":"","within":"100000"}""", ask("Find an IKEA in a region of 100 km"))
        kotlin.test.assertEquals("""places.search {"query":"camping","near":"","within":"50000"}""", ask("camping places within 50 km"))
        kotlin.test.assertEquals("""places.search {"query":"pizza","near":"","within":"8045"}""", ask("pizza places nearby up to 5 miles away"))
        kotlin.test.assertEquals(100_000, Places.rangeOf("search in a 100km radius"))
        kotlin.test.assertEquals(null, ask("Search the web for the best pizza recipes"))
        kotlin.test.assertEquals(null, ask("Is the door open?"))
        kotlin.test.assertEquals(null, ask("What's the weather tomorrow?"))
    }
}

class FastTasksTest {
    private val ran = mutableListOf<String>()
    private val f = FastTasks(object : FastTasks.Host {
        override val selfName = "this Jav"
        override fun clock() = 1_798_390_000_000L
        override fun deviceFor(action: String, kind: String?) = if (action.startsWith("android-")) "phone" else "pc"
        override suspend fun run(a: PlannedAction): ActionOutcome {
            ran += "${a.device} ${a.action} ${a.args}"
            return when (a.action) {
                "math.calc" -> ActionOutcome(a.device, a.action, true, kotlinx.serialization.json.buildJsonObject { put("result", kotlinx.serialization.json.JsonPrimitive(MathEval.calc(jstr(a.args["expression"])!!))) })
                "email.viewemails" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"emails":[{"id":"g:1","from":"Ana <a@x.ro>","subject":"Lunch"},{"id":"g:2","from":"Bob","subject":"Invoice"}]}""") as kotlinx.serialization.json.JsonObject)
                "time.in" -> placeTime(jstr(a.args["place"])!!, 1_798_390_000_000L)!!.let { t -> ActionOutcome(a.device, a.action, true, kotlinx.serialization.json.buildJsonObject {
                    put("place", kotlinx.serialization.json.JsonPrimitive(t.place)); put("time", kotlinx.serialization.json.JsonPrimitive(t.time))
                    put("day", kotlinx.serialization.json.JsonPrimitive(t.day)); put("difference", kotlinx.serialization.json.JsonPrimitive(t.diffText())) }) }
                "timer.settimer" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"length":"10 min","left":"10 min"}""") as kotlinx.serialization.json.JsonObject)
                "timer.viewtimers" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"timers":[{"label":"pasta","left":"4 min 10 s","endsAt":"05:40:12"}]}""") as kotlinx.serialization.json.JsonObject)
                "stopwatch.status" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"running":true,"time":"1:05.0","laps":["lap 1: 0:30.0"]}""") as kotlinx.serialization.json.JsonObject)
                "alarm.viewalarms" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"next":{"time":"07:00","rings":"tomorrow at 07:00","in":"2 hours 20 minutes"},"setByJav":[{"time":"07:00","repeats":"once","in":"2 hours 20 minutes"},{"time":"09:00","label":"gym","repeats":"weekends","in":"4 days 4 hours"}]}""") as kotlinx.serialization.json.JsonObject)
                "alarm.createalarm" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"set":"${jstr(a.args["time"])}","repeats":"once","rings":"today at ${jstr(a.args["time"])}","in":"3 hours"}""") as kotlinx.serialization.json.JsonObject)
                "email.read" -> ActionOutcome(a.device, a.action, true, BrainJson.parseToJsonElement("""{"email":{"subject":"S ${jstr(a.args["email"])}","from":"Ana","text":"Hello there"}}""") as kotlinx.serialization.json.JsonObject)
                else -> ActionOutcome(a.device, a.action, true)
            }
        }
        override fun placesAsked(text: String): PlannedAction? = null
        override suspend fun tellAsked(text: String): Decision? = null
    })
    private fun jstr(e: kotlinx.serialization.json.JsonElement?) = (e as? kotlinx.serialization.json.JsonPrimitive)?.content

    // Owner (2026-12-28): "You Device" not always picked up, several sentences, media like / shuffle / repeat, volume.
    @kotlin.test.Test fun youDeviceAndMedia() = kotlinx.coroutines.runBlocking {
        val cases = mapOf(
            "Your device, sleep. Your device, put computer to sleep. Your device." to "sleep", "Hey, hey, Jay. You device. List my timers." to "timerview",
            "Yeah. Yo, yo device. Next song." to "music", "Hey you device, pause" to "music", "Your device, what time is it?" to "time",
            "youdevice, lock the screen" to "lock", "Jaev, next song" to "music", "List my timers." to "timerview",
            "turn it up" to "volume", "turn the volume down a bit" to "volume", "louder" to "volume", "set the volume to 40%" to "volume",
            "volume 30 percent" to "volume", "mute the sound" to "volume", "unmute the music" to "volume", "lower the volume" to "volume",
            "what's playing" to "nowplaying", "what song is this" to "nowplaying", "what am I listening to" to "nowplaying",
            "like this song" to "music", "add this to my liked songs" to "music", "thumbs up" to "music",
            "shuffle my music" to "music", "turn off shuffle" to "music", "shuffle" to "music",
            "repeat this song" to "music", "turn off repeat" to "music", "put it on repeat" to "music", "loop the playlist" to "music",
            "Your device next song." to "music", "Your device. Next song." to "music", "You're device, next song" to "music",
            "Your devices next song" to "music", "You devise, pause" to "music", "Hey your device what time is it" to "time",
            "Next song, your device." to "music", "Ok your device, next song" to "music")
        val wrong = cases.filter { (t, c) -> f.category(t) != c }.map { (t, c) -> "$t → ${f.category(t)} (want $c)" }
        kotlin.test.assertEquals(emptyList(), wrong)
        for (t in listOf("I like that", "I love it", "I'm gonna go to the store and see what happens.", "Hello, and welcome to the last episode.",
                "Too long to type.", "mute yourself", "There you go."))
            kotlin.test.assertEquals(null, f.category(t), t)
        suspend fun sent(t: String): String { ran.clear(); kotlin.test.assertNotNull(f.answer(t, { true }), t); return ran.single() }
        fun has(s: String, vararg kv: Pair<String, String>) = kv.forEach { (k, v) -> kotlin.test.assertTrue("\"$k\":\"$v\"" in s, "$k=$v in $s") }
        has(sent("turn it up"), "change" to "10"); has(sent("turn it down a lot"), "change" to "-25"); has(sent("set the volume to 40%"), "level" to "40")
        has(sent("mute the sound"), "mute" to "true"); has(sent("unmute the sound"), "mute" to "false")
        has(sent("shuffle my music"), "on" to "true"); has(sent("turn off shuffle"), "on" to "false"); has(sent("shuffle"), "on" to "toggle")
        has(sent("repeat this song"), "mode" to "one"); has(sent("turn off repeat"), "mode" to "off"); has(sent("loop the playlist"), "mode" to "all")
        kotlin.test.assertTrue(sent("like this song").contains("media.like"))
        kotlin.test.assertTrue(sent("Your device, sleep. Your device, put computer to sleep. Your device.").contains("sleep.now"))
    }

    @kotlin.test.Test fun phrasings() = kotlinx.coroutines.runBlocking {
        val cases = mapOf(
            "9+10/2" to "calc", "9 + 10 / 2 =" to "calc", "(2+3)*4" to "calc", "calc 2^10" to "calc", "Call Mama" to "call",
            "give Ana a call" to "call", "call mama on my phone" to "call", "Jav, call Mama please" to "call",
            "Yo, what time is it" to "time", "Yo you device what time is it" to "time", "Hey you Bob, next song" to "music",
            "hey there buddy, lock the screen" to "lock", "Good morning Jav what's the date" to "time", "ok so um take a screenshot" to "screenshot",
            "yo yo Javy, pause" to "music", "Hey Bob what time is it" to "time", "what time is it, buddy?" to "time", "Hey open Firefox" to "openapp",
            "Jav, what time is it?" to "time", "WHAT TIME IS IT, JAV???" to "time", "Hey Bob, whats   the time" to "time",
            "what time is it please, Jarvis" to "time", "next song, please!!" to "music", "can you please lock the screen?" to "lock",
            "Take a screenshot... please, Javy" to "screenshot", "what's the time, Alex?" to "time", "what's the date today" to "time", "Hey Jav, what is 15 times 23?" to "calc",
            "check my email please" to "checkemail", "Do I have new emails?" to "checkemail", "next song" to "music", "Pause" to "music",
            "take a screenshot" to "screenshot", "Open Firefox" to "openapp", "open youtube.com" to "url", "call Alex" to "call",
            "text Mom saying I'm on my way" to "sendsms", "email Ana saying I'll be late" to "sendemail", "start recording" to "recordstart",
            "stop recording" to "recordstop", "am I still recording" to "recordstatus", "transcribe my latest voice note" to "transcribe",
            "lock the screen" to "lock", "put the computer to sleep" to "sleep", "shut down the computer" to "poweroff", "CPU usage" to "usage",
            "share my clipboard" to "clipboard", "find the file called invoice" to "filesearch", "open report.pdf" to "fileopen",
            "check my texts on the phone" to "checksms",
            // Alarms (owner: "What upcoming alarms do I have" went to the calendar).
            "What upcoming alarms do I have?" to "alarmview", "what alarms do I have" to "alarmview", "when is my next alarm" to "alarmview",
            "do I have an alarm set for tomorrow" to "alarmview", "show my alarms" to "alarmview", "what time is my alarm set for" to "alarmview",
            "set an alarm for 7:30" to "alarmset", "set an alarm for 7.30 am" to "alarmset", "wake me up at 6 am on weekdays" to "alarmset",
            "set an alarm in 20 minutes" to "alarmset", "alarm for 6 tomorrow morning" to "alarmset", "set an alarm for tomorrow at 7" to "alarmset",
            "set an alarm at 9 called gym every monday and friday" to "alarmset", "set an alarm for 7 tomorrow" to "alarmset",
            "wake me up at 6 on monday" to "alarmset", "set an alarm for 6:30 on the 5th" to "alarmset",
            "delete the 7:30 alarm" to "alarmdelete", "cancel my alarm" to "alarmdelete", "delete all my alarms" to "alarmdelete",
            "turn off the alarm at 6" to "alarmdelete", "move my 7 am alarm to 8" to "alarmedit", "change my alarm to 8:15" to "alarmedit",
            // Timers, the stopwatch, the time elsewhere (owner).
            "set a timer for 10 minutes" to "timerset", "start a 5 minute timer" to "timerset", "timer for 1 hour and 30 minutes" to "timerset",
            "set a timer for half an hour" to "timerset", "10 minute timer for the pasta" to "timerset", "set a 90 second timer" to "timerset",
            "how much time is left on my timer" to "timerview", "check my timers" to "timerview", "how long is left" to "timerview",
            "stop the timer" to "timerstop", "cancel the pasta timer" to "timerstop", "stop all timers" to "timerstop",
            "start the stopwatch" to "stopwatch", "start a stopwatch" to "stopwatch", "stop the stopwatch" to "stopwatch", "lap" to "stopwatch",
            "how long has the stopwatch been running" to "stopwatch", "reset the stopwatch" to "stopwatch",
            "what time is it in Tokyo" to "timezone", "What's the time in New York right now?" to "timezone", "time in Cluj" to "timezone",
            "what's the time difference with London" to "timezone", "how many hours ahead is Japan" to "timezone", "what time is it in PST" to "timezone")
        val wrong = cases.filter { (t, c) -> f.category(t) != c }.map { (t, c) -> "$t → ${f.category(t)} (want $c)" }
        kotlin.test.assertEquals(emptyList(), wrong)
        for (t in listOf("what is the capital of France", "open the settings", "tell me a joke", "what time does the shop open tomorrow", "call it a day",
                "how do I open a file", "play some jazz on spotify", "I think the time is right", "0722-123-456", "27/12/2026",
                "call it a day", "call me later", "what do you call a baby goat", "what is an alarm clock", "set the table for 7"))
            kotlin.test.assertEquals(null, f.category(t), t)
        val a = f.answer("what is 15 times 23", { true })!!
        kotlin.test.assertTrue("345" in a.say, a.say)
        val b = f.answer("9+10/2", { true })!!
        kotlin.test.assertTrue("14" in b.say, b.say)
        // Alarms: when it rings and how long until then; what's sent to the phone.
        val v = f.answer("What upcoming alarms do I have?", { true })!!
        kotlin.test.assertTrue("tomorrow at 07:00, in 2 hours 20 minutes" in v.say && "09:00, gym, weekends, in 4 days 4 hours" in v.say, v.say)
        ran.clear(); val st = f.answer("set an alarm for 7:30 pm called gym every monday and friday", { true })!!
        kotlin.test.assertTrue("in 3 hours" in st.say, st.say)
        kotlin.test.assertTrue(ran.single().contains("\"time\":\"19:30\"") && ran.single().contains("\"repeat\":\"mon, fri\"") && ran.single().contains("\"label\":\"gym\""), ran.single())
        // Owner: no repeats unless asked; a day said = that day, once; never both.
        suspend fun sent(t: String): String { ran.clear(); kotlin.test.assertNotNull(f.answer(t, { true }), t); return ran.single() }
        fun has(s: String, vararg kv: Pair<String, String>) = kv.forEach { (k, v) -> kotlin.test.assertTrue("\"$k\":\"$v\"" in s, "$k=$v in $s") }
        has(sent("wake me up at 6 am on weekdays"), "time" to "06:00", "repeat" to "weekdays", "date" to "")
        has(sent("set an alarm for 7:30 am"), "time" to "07:30", "repeat" to "", "date" to "", "label" to "")
        has(sent("set an alarm for 7 tomorrow"), "time" to "07:00", "date" to "tomorrow", "repeat" to "")
        has(sent("set an alarm for tomorrow at 6:15"), "time" to "06:15", "date" to "tomorrow")
        has(sent("wake me up at 6 on monday"), "time" to "06:00", "date" to "monday", "repeat" to "")
        has(sent("set an alarm for 8 am on mondays"), "time" to "08:00", "repeat" to "mon", "date" to "")
        has(sent("set an alarm for 9 on the 3rd of january"), "time" to "09:00", "date" to "the 3rd of january")
        has(sent("set an alarm at 10 pm on 2027-01-05 called flight"), "time" to "22:00", "date" to "2027-01-05", "label" to "flight")
        has(sent("set an alarm for 7 tomorrow morning"), "time" to "07:00", "date" to "tomorrow")
        has(sent("set an alarm for 8 tonight"), "time" to "20:00", "date" to "today")
        has(sent("set an alarm for 7 every day"), "repeat" to "every day", "date" to "")
        kotlin.test.assertEquals(null, f.category("set an alarm for 7 every monday tomorrow"))
        kotlin.test.assertEquals(null, f.category("set an alarm on monday"))
        ran.clear(); f.answer("cancel my alarm", { true })
        kotlin.test.assertEquals(2, ran.size); kotlin.test.assertTrue(ran[1].contains("alarm.deletealarm") && ran[1].contains("\"time\":\"07:00\""), ran.toString())
        ran.clear(); f.answer("move my 7 am alarm to 8:15", { true })
        kotlin.test.assertTrue(ran.single().contains("\"time\":\"07:00\"") && ran.single().contains("\"newTime\":\"08:15\""), ran.single())
        has(sent("move my 7 am alarm to 8 on friday"), "time" to "07:00", "newTime" to "08:00", "newDate" to "friday", "repeat" to "")
        // Timers, the stopwatch and world time: what's sent and said.
        has(sent("start a 5 minute timer for the pasta"), "length" to "5 minute", "label" to "pasta")
        has(sent("set a timer for 1 hour and 30 minutes"), "length" to "1 hour and 30 minutes", "label" to "")
        has(sent("cancel the pasta timer"), "label" to "pasta", "all" to "")
        has(sent("stop all timers"), "all" to "true")
        kotlin.test.assertTrue("4 min 10 s left" in f.answer("how much time is left on my timer", { true })!!.say)
        kotlin.test.assertTrue("1:05.0" in f.answer("how long has the stopwatch been running", { true })!!.say)
        val tz = f.answer("what time is it in Tokyo", { true })!!.say
        kotlin.test.assertTrue("Tokyo" in tz && Regex("\\d\\d:\\d\\d").containsMatchIn(tz), tz)
        kotlin.test.assertEquals(null, f.category("what time is it in Narnia"))
        kotlin.test.assertEquals(null, f.category("set a timer"))
        kotlin.test.assertEquals("Mama", FastTasks.callTarget("Hey Jav, call Mama please"))
        kotlin.test.assertEquals("Ana", FastTasks.callTarget("give Ana a call"))
        kotlin.test.assertEquals(null, FastTasks.callTarget("call it a day"))
        val m = f.answer("check my email", { true })!!
        println(m.say); m.steps.forEach { println(it.label) }
        kotlin.test.assertTrue(m.say.contains("2"), m.say)
        kotlin.test.assertEquals(3, m.steps.size)
        kotlin.test.assertEquals(null, f.answer("what time is it", { it != "time" }))
    }
}

class WorldTimeTest {
    private val t = 1_798_390_000_000L
    @kotlin.test.Test fun places() {
        fun z(p: String) = placeTime(p, t)?.zone
        kotlin.test.assertEquals("Asia/Tokyo", z("Tokyo"))
        kotlin.test.assertEquals("America/New_York", z("new york city"))
        kotlin.test.assertEquals("America/Los_Angeles", z("PST"))
        kotlin.test.assertEquals("Europe/Paris", z("Paris, France"))
        kotlin.test.assertEquals("Europe/Bucharest", z("Cluj"))
        kotlin.test.assertEquals("America/Sao_Paulo", z("São Paulo"))
        kotlin.test.assertEquals("Asia/Kolkata", z("India"))
        kotlin.test.assertEquals("+03:00", z("UTC+3"))
        kotlin.test.assertEquals(null, z("Narnia"))
        kotlin.test.assertEquals("PST", placeTime("pst", t)!!.place)
        kotlin.test.assertEquals("New York", placeTime("new york", t)!!.place)
        kotlin.test.assertEquals("7 hours ahead of you", PlaceTime("x", "x", "", "", 0, 420).diffText())
        kotlin.test.assertEquals("5 hours 30 minutes behind you", PlaceTime("x", "x", "", "", 0, -330).diffText())
    }
}
