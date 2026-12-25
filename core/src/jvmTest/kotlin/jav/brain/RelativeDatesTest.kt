package jav.brain

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals

class RelativeDatesTest {
    private val fri = LocalDate.of(2026, 12, 25)   // a Friday
    @Test fun resolves() {
        assertEquals("The owner is flying to Paris on Tuesday 29 December 2026.", RelativeDates.resolve("The owner is flying to Paris next Tuesday.", fri))
        assertEquals("Dinner with Ana on Saturday 26 December 2026.", RelativeDates.resolve("Dinner with Ana tomorrow.", fri))
        assertEquals("The owner works from home on Friday 1 January 2027.", RelativeDates.resolve("The owner works from home on Friday.", fri))
        assertEquals("Exam on Tuesday 29 December.", RelativeDates.resolve("Exam on Tuesday 29 December.", fri))
        assertEquals("The owner's cat is called Star.", RelativeDates.resolve("The owner's cat is called Star.", fri))
    }
}
