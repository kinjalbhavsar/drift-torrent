package dev.drift.torrent.platform

import java.util.Calendar

/**
 * Pure JVM time-window and weekday-mask evaluator for the bandwidth scheduler.
 * Bitmask convention: Monday = bit 0 .. Sunday = bit 6.
 */
object SchedulerManager {
    data class EffectiveLimits(val downloadBps: Long, val uploadBps: Long, val usingAltLimits: Boolean)

    fun isInSchedule(
        hourOfDay: Int,
        calendarDayOfWeek: Int,
        startHour: Int,
        endHour: Int,
        daysMask: Int
    ): Boolean {
        val dayBit = when (calendarDayOfWeek) {
            Calendar.MONDAY -> 0
            Calendar.TUESDAY -> 1
            Calendar.WEDNESDAY -> 2
            Calendar.THURSDAY -> 3
            Calendar.FRIDAY -> 4
            Calendar.SATURDAY -> 5
            Calendar.SUNDAY -> 6
            else -> return false
        }
        val h = hourOfDay.coerceIn(0, 23)
        val s = startHour.coerceIn(0, 23)
        val e = endHour.coerceIn(0, 23)
        return when {
            s == e -> (daysMask and (1 shl dayBit)) != 0 // 24h window when start == end
            s < e -> (daysMask and (1 shl dayBit)) != 0 && h in s until e
            else -> {
                // Overnight window (e.g. 23:00..07:00): post-midnight hours belong to yesterday's start day.
                val prevDayBit = (dayBit + 6) % 7
                (h >= s && (daysMask and (1 shl dayBit)) != 0) ||
                    (h < e && (daysMask and (1 shl prevDayBit)) != 0)
            }
        }
    }

    fun computeLimits(
        enabled: Boolean,
        normalDlBps: Long,
        normalUlBps: Long,
        altDlKbps: Long,
        altUlKbps: Long,
        startHour: Int,
        endHour: Int,
        daysMask: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): EffectiveLimits {
        if (!enabled) return EffectiveLimits(normalDlBps, normalUlBps, false)
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val inAlt = isInSchedule(
            hourOfDay = cal.get(Calendar.HOUR_OF_DAY),
            calendarDayOfWeek = cal.get(Calendar.DAY_OF_WEEK),
            startHour = startHour,
            endHour = endHour,
            daysMask = daysMask
        )
        return if (inAlt) {
            EffectiveLimits(
                downloadBps = altDlKbps.coerceAtLeast(0L) * 1024L,
                uploadBps = altUlKbps.coerceAtLeast(0L) * 1024L,
                usingAltLimits = true
            )
        } else {
            EffectiveLimits(normalDlBps, normalUlBps, false)
        }
    }
}
