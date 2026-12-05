package com.hello.kitty.schedule

import java.util.Calendar
import java.util.TimeZone

internal object WeeklySchedule {
    const val DEFAULT_DAYS = 0b0111111
    const val SLOT_COUNT = 4
    const val TIME_ZONE_ID = "GMT+08:00"

    private val timeZone = TimeZone.getTimeZone(TIME_ZONE_ID)

    fun pauseUntil(now: Long, days: Int): Long {
        val midnight = Calendar.getInstance(timeZone).apply { timeInMillis = now }
        midnight.set(Calendar.HOUR_OF_DAY, 0)
        midnight.set(Calendar.MINUTE, 0)
        midnight.set(Calendar.SECOND, 0)
        midnight.set(Calendar.MILLISECOND, 0)
        midnight.add(Calendar.DAY_OF_YEAR, days)
        return midnight.timeInMillis
    }

    /**
     * Snapshot of the slots configured at planning time (four minute values plus weekday mask).
     * A delivered alarm keeps this fingerprint so it can be matched against the exact slot that
     * was planned, even if the user edits the schedule or time zone afterwards.
     */
    data class PlanSnapshot(val days: Int, val minutes: List<Int>, val fingerprint: String) {
        val normalized: List<Int>
            get() = minutes.filter { it in 0 until 1440 }.distinct().sorted()
    }

    fun snapshot(days: Int, minutes: List<Int>): PlanSnapshot {
        val normalized = minutes.filter { it in 0 until 1440 }.distinct().sorted()
        return PlanSnapshot(days, normalized, "$days:${normalized.joinToString(",")}")
    }

    /**
     * Direction of a configured slot, decided by its index in the sorted slot list.
     * @return "上班打卡" or "下班打卡", or null when the slot is no longer configured.
     */
    fun slotLabel(minuteOfDay: Int, minutes: List<Int>): String? {
        val slot = minutes.withIndex()
            .filter { it.value in 0 until 1440 }
            .firstOrNull { it.value == minuteOfDay }
            ?.index ?: return null
        return if (slot % 2 == 0) "上班打卡" else "下班打卡"
    }

    /**
     * Previous configured slot starting strictly before [stamp]; null when an occurrence lies
     * later on the same day, or when [window] has already passed (nothing could still be due).
     */
    fun previousSlot(stamp: Long, days: Int, minutes: List<Int>, window: Long): Long? {
        val times = minutes.filter { it in 0 until 1440 }.distinct().sorted()
        if (times.isEmpty() || days == 0) return null
        val day = Calendar.getInstance(timeZone).apply {
            timeInMillis = stamp
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val weekday = (day.get(Calendar.DAY_OF_WEEK) + 5) % 7
        if (days and (1 shl weekday) == 0) return null
        var found: Long? = null
        for (time in times) {
            val slot = (day.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, time / 60)
                set(Calendar.MINUTE, time % 60)
            }.timeInMillis
            if (slot < stamp) found = slot
        }
        return found?.takeIf { stamp - it <= window }
    }

    /**
     * Every configured slot that starts inside [window] before [now]. Used when re-planning so a
     * shift that is already due is not silently skipped just because a newer one was registered.
     */
    fun dueWithin(now: Long, window: Long, pauseUntil: Long, days: Int, minutes: List<Int>): List<Long> {
        val times = minutes.filter { it in 0 until 1440 }.distinct().sorted()
        if (times.isEmpty() || days == 0) return emptyList()
        val out = mutableListOf<Long>()
        // Walk the two calendar days that can still contain a slot inside the window.
        for (dayOffset in -1..0) {
            val day = Calendar.getInstance(timeZone).apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, dayOffset)
            }
            val weekday = (day.get(Calendar.DAY_OF_WEEK) + 5) % 7
            if (days and (1 shl weekday) == 0) continue
            for (time in times) {
                val slot = (day.clone() as Calendar).apply {
                    set(Calendar.HOUR_OF_DAY, time / 60)
                    set(Calendar.MINUTE, time % 60)
                }.timeInMillis
                if (slot in (now - window)..now && slot >= pauseUntil) out += slot
            }
        }
        return out.sorted()
    }

    /**
     * True when [at] falls on a selected weekday AND its minute is one of the configured slots.
     *
     * The scheduler already filters by weekday when it picks the next alarm, but the executor and
     * the LSPosed host fallback only look at the on/off switch and the leave window. A stale or
     * forged trigger could therefore punch on a day the user explicitly deselected, so claim()
     * re-checks this before anything is consumed.
     */
    fun slotAllowedOn(at: Long, days: Int, minutes: List<Int>): Boolean {
        if (days == 0) return false
        val times = minutes.filter { it in 0 until 1440 }
        if (times.isEmpty()) return false
        val clock = Calendar.getInstance(timeZone).apply { timeInMillis = at }
        val weekday = (clock.get(Calendar.DAY_OF_WEEK) + 5) % 7
        if (days and (1 shl weekday) == 0) return false
        val minute = clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
        return times.contains(minute)
    }

    fun next(
        after: Long,
        pauseUntil: Long,
        days: Int,
        minutes: List<Int>
    ): Long? {
        val times = minutes.filter { it in 0 until 1440 }.distinct().sorted()
        if (times.isEmpty() || days == 0) return null
        val day = Calendar.getInstance(timeZone).apply { timeInMillis = maxOf(after, pauseUntil) }
        day.set(Calendar.HOUR_OF_DAY, 12)
        day.set(Calendar.MINUTE, 0)
        day.set(Calendar.SECOND, 0)
        day.set(Calendar.MILLISECOND, 0)
        repeat(8) {
            val weekday = (day.get(Calendar.DAY_OF_WEEK) + 5) % 7
            if (days and (1 shl weekday) != 0) {
                for (time in times) {
                    val slot = (day.clone() as Calendar).apply {
                        set(Calendar.HOUR_OF_DAY, time / 60)
                        set(Calendar.MINUTE, time % 60)
                    }.timeInMillis
                    if (slot > after && slot >= pauseUntil) return slot
                }
            }
            day.add(Calendar.DAY_OF_YEAR, 1)
        }
        return null
    }
}
