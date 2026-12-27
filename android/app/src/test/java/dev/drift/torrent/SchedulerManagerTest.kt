package dev.drift.torrent

import dev.drift.torrent.platform.SchedulerManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class SchedulerManagerTest {
    @Test
    fun evaluatesDaytimeAndOvernightWindows() {
        val allDays = 0b1111111
        // Daytime 09:00..17:00
        assertTrue(SchedulerManager.isInSchedule(9, Calendar.MONDAY, 9, 17, allDays))
        assertTrue(SchedulerManager.isInSchedule(16, Calendar.MONDAY, 9, 17, allDays))
        assertFalse(SchedulerManager.isInSchedule(17, Calendar.MONDAY, 9, 17, allDays))
        assertFalse(SchedulerManager.isInSchedule(8, Calendar.MONDAY, 9, 17, allDays))

        // Overnight 23:00..07:00
        assertTrue(SchedulerManager.isInSchedule(23, Calendar.FRIDAY, 23, 7, allDays))
        assertTrue(SchedulerManager.isInSchedule(3, Calendar.SATURDAY, 23, 7, allDays))
        assertFalse(SchedulerManager.isInSchedule(7, Calendar.SATURDAY, 23, 7, allDays))
        assertFalse(SchedulerManager.isInSchedule(12, Calendar.SATURDAY, 23, 7, allDays))

        // Day mask: Monday only (bit 0)
        assertTrue(SchedulerManager.isInSchedule(10, Calendar.MONDAY, 9, 17, 0b0000001))
        assertFalse(SchedulerManager.isInSchedule(10, Calendar.TUESDAY, 9, 17, 0b0000001))

        // Overnight crossover: Monday-only 23:00..07:00 matches Mon 23:00 and Tue 02:00, not Mon 02:00 or Tue 23:00
        assertTrue(SchedulerManager.isInSchedule(23, Calendar.MONDAY, 23, 7, 0b0000001))
        assertTrue(SchedulerManager.isInSchedule(2, Calendar.TUESDAY, 23, 7, 0b0000001))
        assertFalse(SchedulerManager.isInSchedule(2, Calendar.MONDAY, 23, 7, 0b0000001))
        assertFalse(SchedulerManager.isInSchedule(23, Calendar.TUESDAY, 23, 7, 0b0000001))

        // Start == End means 24h
        assertTrue(SchedulerManager.isInSchedule(15, Calendar.SUNDAY, 8, 8, allDays))
    }

    @Test
    fun computeLimitsReturnsNormalWhenDisabled() {
        val lim = SchedulerManager.computeLimits(
            enabled = false,
            normalDlBps = 1000L,
            normalUlBps = 500L,
            altDlKbps = 10L,
            altUlKbps = 5L,
            startHour = 0,
            endHour = 0,
            daysMask = 0b1111111
        )
        assertFalse(lim.usingAltLimits)
        assertEquals(1000L, lim.downloadBps)
        assertEquals(500L, lim.uploadBps)
    }

    @Test
    fun computeLimitsReturnsAltDuringActiveWindow() {
        val lim = SchedulerManager.computeLimits(
            enabled = true,
            normalDlBps = 1000L,
            normalUlBps = 500L,
            altDlKbps = 512L,
            altUlKbps = 128L,
            startHour = 0,
            endHour = 0,
            daysMask = 0b1111111
        )
        assertTrue(lim.usingAltLimits)
        assertEquals(512L * 1024L, lim.downloadBps)
        assertEquals(128L * 1024L, lim.uploadBps)
    }
}
