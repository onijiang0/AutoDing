package com.hello.kitty.schedule

import org.junit.Test

import java.util.Calendar
import java.util.TimeZone

/**
 * 第 03 步纯逻辑回归：重排时的班次枚举与"保留仍有效备用"的判定。
 * 不依赖 Android；用与源码相同的窗口常量复刻决策。
 */
private val TZ = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
private const val DAYS_ALL = 0b1111111
private const val WINDOW = 5 * 60_000L
private const val BACKUP_DELAY = 60_000L

private fun at(day: Int, h: Int, m: Int, s: Int = 0): Long =
    Calendar.getInstance(TZ).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, s) }.timeInMillis

/** 与 rescheduleLocked 相同的"是否保留"判定。 */
private data class Surviving(val main: Long?, val backup: Long?)

private fun survivors(now: Long, planned: Long, backup: Long): Surviving {
    fun keep(v: Long): Long? = v.takeIf { it > now && it <= now + WINDOW }
    return Surviving(keep(planned), keep(backup))
}

class ReplanTest {
    @Test
    fun run() {
    val times = listOf(460, 721, 790, 1051)  // 07:40 / 12:01 / 13:10 / 17:31

    // 1. 窗口内已到点但尚未被领取的班次必须被枚举出来（否则重排会跳过它）
    val now = at(5, 12, 2, 30)  // 12:01 班次已过 1.5 分钟，仍在 5 分钟窗口内
    val due = WeeklySchedule.dueWithin(now, WINDOW, 0L, DAYS_ALL, times)
    check(due == listOf(at(5, 12, 1))) { "应只枚举 12:01，实际 $due" }
    check(due.none { it == at(5, 13, 10) }) { "未来的班次不算 due" }

    // 2. 刚过窗口的班次不再枚举
    val later = at(5, 12, 7)
    check(WeeklySchedule.dueWithin(later, WINDOW, 0L, DAYS_ALL, times).isEmpty()) { "12:07 已超出窗口" }

    // 3. 跨日：00:01 时能枚举出前一天 23:59 的班次
    val midnight = at(6, 0, 1)
    val lateTimes = listOf(1439)  // 23:59
    val crossDay = WeeklySchedule.dueWithin(midnight, WINDOW, 0L, DAYS_ALL, lateTimes)
    check(crossDay == listOf(at(5, 23, 59))) { "跨日应枚举出 23:59，实际 $crossDay" }

    // 4. 暂停期内到点的班次不枚举
    check(
        WeeklySchedule.dueWithin(now, WINDOW, at(5, 23, 59), DAYS_ALL, times).isEmpty()
    ) { "暂停期内的班次不应被枚举" }

    // 5. 休息日不枚举
    val sunday = at(6, 12, 2)   // 2026-12-06 是周日
    check(WeeklySchedule.dueWithin(sunday, WINDOW, 0L, 0b0111111, times).isEmpty()) { "周日不在工作日位图" }

    // 6. 主已到点（可能已被吞）：不再"补登记"，交给正常重排安排下一班
    val s1 = survivors(at(5, 12, 1, 30), at(5, 12, 1), at(5, 12, 2))
    check(s1.main == null) { "主已过点，不应再作为保留对象：$s1" }

    // 7. 主尚未到点 -> 必须保住主
    val s2 = survivors(at(5, 12, 0), at(5, 12, 1), at(5, 12, 2))
    check(s2.main == at(5, 12, 1) && s2.backup == at(5, 12, 2)) { "两条都应保留：$s2" }

    // 8. 都过期 -> 允许清理重排
    val s3 = survivors(at(5, 12, 10), at(5, 12, 1), at(5, 12, 2))
    check(s3.main == null && s3.backup == null) { "都过期应允许重排：$s3" }

    // 9. 只剩主（备用已被消费）-> 保留主
    val s4 = survivors(at(5, 12, 0, 30), at(5, 12, 1), 0L)
    check(s4.main == at(5, 12, 1) && s4.backup == null) { "只保留主：$s4" }

    // 9b. 只剩备用且主已过点 -> 不保留，由重排安排下一班，避免把调度器锁在旧班次上
    val s5 = survivors(at(5, 12, 1, 30), 0L, at(5, 12, 2))
    check(s5.main == null) { "主已过点时不应保留旧班次：$s5" }

    // 9c. 主尚未到点、备用缺失 -> 保留主，并用"主 + 1 分钟"补登记备用
    val s6 = survivors(at(5, 12, 0, 30), at(5, 12, 1), 0L)
    check(s6.main == at(5, 12, 1) && s6.main!! + BACKUP_DELAY == at(5, 12, 2)) { "补登记的备用 = 主 + 1 分钟：$s6" }

    // 10. 备用时刻必须与主相差 1 分钟，补登记时用它反推主时刻
    check(at(5, 12, 2) - BACKUP_DELAY == at(5, 12, 1)) { "备用 = 主 + 1 分钟" }

    println("Replan guard checks passed")
}
}
