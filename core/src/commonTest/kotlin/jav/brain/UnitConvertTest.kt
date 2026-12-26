package jav.brain

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class UnitConvertTest {
    @Test fun conversions() {
        assertEquals("42.16 kilometers", UnitConvert.convert(26.2, "miles", "km"))
        assertEquals("37.78 degrees Celsius", UnitConvert.convert(100.0, "fahrenheit", "celsius"))
        assertEquals("212 degrees Fahrenheit", UnitConvert.convert(100.0, "°C", "F"))
        assertEquals("273.2 kelvin", UnitConvert.convert(0.0, "celsius", "kelvin"))
        assertEquals("1183 milliliters", UnitConvert.convert(5.0, "cups", "ml"))
        assertEquals("62.14 miles per hour", UnitConvert.convert(100.0, "km/h", "mph"))
        assertEquals("1.82 meters", UnitConvert.convert(5.97112861, "feet", "meters"))
        assertEquals("70 kilograms", UnitConvert.convert(154.324, "pounds", "kg"))
        assertEquals("1000 megabytes", UnitConvert.convert(1.0, "gigabyte", "MB"))
        assertEquals("1.5 hours", UnitConvert.convert(90.0, "minutes", "hours"))
        assertFailsWith<UnitConvert.UnitException> { UnitConvert.convert(1.0, "miles", "kg") }
        assertFailsWith<UnitConvert.UnitException> { UnitConvert.convert(1.0, "euros", "dollars") }
    }

    @Test fun fromSpeech() {
        assertEquals("42.16 kilometers", UnitConvert.fromSpeech("Jav, what's 26.2 miles in km?")?.second)
        assertEquals("37.78 degrees Celsius", UnitConvert.fromSpeech("convert 100 degrees Fahrenheit to Celsius")?.second)
        assertEquals("1.609 kilometers", UnitConvert.fromSpeech("how many kilometers is 1 mile?")?.second)
        assertNull(UnitConvert.fromSpeech("remind me in 5 minutes to call mom"))
        assertNull(UnitConvert.fromSpeech("set the volume to 50 percent"))
    }

    @Test fun wrongConversionIsFixed() = runBlocking {
        val llm = FakeLlm { """{"addressed":true,"say":"That's about 40 kilometers.","actions":[],"then":"listen"}""" }
        val said = mutableListOf<String>()
        val b = Supervisor(BrainConfig(), llm, { null }, StaticKnowledge(Knowledge(personality = "p")), { null },
            object : OutputSink { override suspend fun emit(d: OutputDirective) { if (d.type == "say") synchronized(said) { said += d.text } } },
            { System.currentTimeMillis() }, { "now" })
        b.start()
        b.input("how far is 26.2 miles in km")
        withTimeout(5_000) { while (b.turns.value.firstOrNull()?.status != "done") delay(10) }
        delay(200)
        assertEquals(listOf("That's 42.16 kilometers."), said)
    }
}
