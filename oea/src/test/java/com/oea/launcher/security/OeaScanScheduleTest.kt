package com.oea.launcher.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The automatic scan's schedule.
 *
 * "Daily at 14:45" is a promise printed on the security screen, so the arithmetic
 * behind it is pinned here. The interesting case is the boundary: an alarm set for a
 * time that has already passed today must roll to tomorrow, not fire immediately and
 * then every 24 hours from the wrong hour — which is what a naive `set` does, and what
 * makes an "automatic" scan run at a random time of night.
 */
class OeaScanScheduleTest {

    /** The same rule the scheduler uses, so the test can pin it without a Context. */
    private fun nextRun(hour: Int, minute: Int, now: Long): Long {
        val calendar = java.util.Calendar.getInstance().apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, hour)
            set(java.util.Calendar.MINUTE, minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= now) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        return calendar.timeInMillis
    }

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        java.util.Calendar.getInstance().apply {
            set(y, mo, d, h, mi, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test
    fun aTimeLaterTodayIsToday() {
        val now = at(2026, 11, 1, 9, 0)
        val next = nextRun(14, 45, now)
        val c = java.util.Calendar.getInstance().apply { timeInMillis = next }
        assertEquals(14, c.get(java.util.Calendar.HOUR_OF_DAY))
        assertEquals(45, c.get(java.util.Calendar.MINUTE))
        assertEquals(1, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    @Test
    fun aTimeAlreadyPassedIsTomorrow() {
        val now = at(2026, 11, 1, 20, 0)
        val next = nextRun(3, 0, now)
        val c = java.util.Calendar.getInstance().apply { timeInMillis = next }
        assertEquals(3, c.get(java.util.Calendar.HOUR_OF_DAY))
        assertEquals(2, c.get(java.util.Calendar.DAY_OF_MONTH))
    }

    @Test
    fun theExactCurrentMinuteRollsForwardRatherThanFiringNow() {
        // Setting the alarm for "now" and firing the instant it is armed is how a
        // toggle appears to scan the moment it is switched on.
        val now = at(2026, 11, 1, 14, 45)
        val next = nextRun(14, 45, now)
        assertTrue(next > now)
        assertEquals(24 * 60 * 60 * 1000L, next - now)
    }

    @Test
    fun theNextRunIsAlwaysInTheFuture() {
        val now = System.currentTimeMillis()
        (0..23).forEach { hour ->
            listOf(0, 30, 59).forEach { minute ->
                assertTrue(
                    "hour $hour:$minute produced a past alarm",
                    nextRun(hour, minute, now) > now
                )
            }
        }
    }

    @Test
    fun theNextRunIsNeverMoreThanADayAway() {
        val now = System.currentTimeMillis()
        (0..23).forEach { hour ->
            val delta = nextRun(hour, 0, now) - now
            assertTrue("hour $hour scheduled too far out: $delta", delta <= 24L * 60 * 60 * 1000)
        }
    }
}
