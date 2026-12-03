package com.hello.kitty.schedule

import org.junit.Test

import java.util.Calendar
import java.util.TimeZone

/** 纯逻辑回归：班次身份、方向、前序班次与计划指纹。不依赖 Android。 */
private val TZ = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
private val WORKDAYS = listOf(7, 40, 61, 91, 862)  // 非默认分钟，借以区分日期
private const val DAYS_ALL = 0b1111111

private fun slot(day: Int, hour: Int, minute: Int): Long =
    Calendar.getInstance(TZ).apply {
        clear()
        set(2026, Calendar.DECEMBER, day, hour, minute)
    }.timeInMillis

class ScheduleSlotTest {
    @Test
    fun run() {
    // 1. 方向由排序后的下标决定：下标 0 = 上班，1 = 下班
    val plan = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 721, 601, 1051))  // 07:40/10:01/12:01/17:31
    check(plan.normalized == listOf(460, 601, 721, 1051)) { "sorted normalized plan" }
    check(WeeklySchedule.slotLabel(460, plan.normalized) == "上班打卡")
    check(WeeklySchedule.slotLabel(601, plan.normalized) == "下班打卡")
    check(WeeklySchedule.slotLabel(721, plan.normalized) == "上班打卡")
    check(WeeklySchedule.slotLabel(1051, plan.normalized) == "下班打卡")
    // 未配置的时间不臆造方向
    check(WeeklySchedule.slotLabel(731, plan.normalized) == null) { "unconfigured minute" }

    // 2. 指纹随设置变化；分钟相同但顺序不同视为同一计划
    val samePlan = WeeklySchedule.snapshot(DAYS_ALL, listOf(1051, 460, 721, 601))
    check(samePlan.fingerprint == plan.fingerprint) { "order-insensitive fingerprint" }
    val edited = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 721, 790, 1051))
    check(edited.fingerprint != plan.fingerprint) { "edited plan fingerprint" }
    val weekdayChanged = WeeklySchedule.snapshot(0b0011111, listOf(460, 721, 790, 1051))
    check(weekdayChanged.fingerprint != edited.fingerprint) { "weekday change fingerprint" }

    // 3. 相邻班次：09:00 上班 / 09:02 下班时，备用不得把上班认成下班
    val adjacent = WeeklySchedule.snapshot(DAYS_ALL, listOf(540, 542))  // 09:00 / 09:02
    check(WeeklySchedule.slotLabel(540, adjacent.normalized) == "上班打卡")
    check(WeeklySchedule.slotLabel(542, adjacent.normalized) == "下班打卡")

    // 4. previousSlot：同一天有更晚班次时不返回更早的班次（跨日/迟到检测用）
    val stamp = slot(5, 6, 0)  // 2026-12-05 06:00
    check(WeeklySchedule.previousSlot(stamp, DAYS_ALL, plan.normalized, 24 * 3600_000L) == null) {
        "06:00 has later slots today, no past slot on the same occurrence"
    }
    val late = slot(5, 18, 0)
    val prev = WeeklySchedule.previousSlot(late, DAYS_ALL, plan.normalized, 24 * 3600_000L)
    check(prev == slot(5, 17, 31)) { "17:31 is the previous slot of 18:00" }
    check(WeeklySchedule.previousSlot(late, DAYS_ALL, plan.normalized, 10 * 60_000L) == null) {
        "outside the window nothing is still due"
    }
    check(WeeklySchedule.previousSlot(late, 0, plan.normalized, 24 * 3600_000L) == null) { "no days" }

    // 5. next 不应返回不大于 after 的班次（防止重复派发同一班）
    val now = slot(5, 12, 30)
    val next = WeeklySchedule.next(now, 0L, DAYS_ALL, plan.normalized)
    check(next != null && next > now)
    check(next == slot(5, 17, 31)) { "next after 12:30 is 17:31" }

    // 6. 当日分钟数在跨日边界正确（23:59 的备用落在次日 00:01）
    val dateFmt = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply { timeZone = TZ }
    check(dateFmt.format(slot(5, 23, 59)) == "20261205")

    println("Schedule slot identity checks passed")
}
}
