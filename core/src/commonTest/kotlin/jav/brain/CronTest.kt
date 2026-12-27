package jav.brain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CronTest {
    @Test fun words() {
        assertEquals("0 8 * * 1-5", Cron.fromWords("every weekday at 8"))
        assertEquals("30 19 * * *", Cron.fromWords("daily at 7:30 pm"))
        assertEquals("*/15 * * * *", Cron.fromWords("every 15 minutes"))
        assertEquals("0 */2 * * *", Cron.fromWords("every 2 hours"))
        assertEquals("0 18 * * 1,5", Cron.fromWords("mondays and fridays at 6 pm"))
        assertEquals("0 9 1 * *", Cron.fromWords("on the 1st of every month at 9 am"))
        assertEquals("*/30 9-16 * * 1-5", Cron.fromWords("every 30 minutes between 9 am and 5 pm on weekdays"))
        assertEquals("0 7,21 * * *", Cron.fromWords("every day at 7 am and 9 pm"))
        assertEquals("0 12 * * 0,6", Cron.fromWords("weekends at noon"))
        assertEquals("5 4 * * *", Cron.fromWords("5 4 * * *"))
        assertNull(Cron.fromWords("whenever I feel like it"))
    }

    @Test fun describes() {
        assertEquals("Every weekday at 08:00", Cron.describe("0 8 * * 1-5"))
        assertEquals("Every 15 minutes", Cron.describe("*/15 * * * *"))
        assertEquals("Every 2 hours", Cron.describe("0 */2 * * *"))
        assertEquals("Mondays and Fridays at 18:00", Cron.describe("0 18 * * 1,5"))
        assertEquals("On the 1st of every month at 09:00", Cron.describe("0 9 1 * *"))
        assertEquals("Every 30 minutes from 09:00 to 16:59, every weekday", Cron.describe("*/30 9-16 * * 1-5"))
        assertEquals("Every day at 07:00 and 21:00", Cron.describe("0 7,21 * * *"))
        assertEquals("Every hour", Cron.describe("0 * * * *"))
        assertEquals("Sundays at 10:00", Cron.describe("0 10 * * 7"))
    }

    @Test fun matching() {
        // minute, hour, day of month, month, day of week (0 = Sunday)
        assertTrue(Cron.matches("0 8 * * 1-5", intArrayOf(0, 8, 28, 12, 1)))
        assertFalse(Cron.matches("0 8 * * 1-5", intArrayOf(0, 8, 27, 12, 0)))
        assertTrue(Cron.matches("*/15 * * * *", intArrayOf(45, 3, 1, 1, 3)))
        assertFalse(Cron.matches("*/15 * * * *", intArrayOf(44, 3, 1, 1, 3)))
        assertTrue(Cron.matches("0 10 * * 7", intArrayOf(0, 10, 27, 12, 0)))
        assertFalse(Cron.valid("61 * * * *")); assertFalse(Cron.valid("* * *"))
    }
}
