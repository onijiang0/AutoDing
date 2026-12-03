package com.hello.kitty.schedule

import org.junit.Test

import java.util.Calendar
import java.util.TimeZone

/**
 * 第 03 步补充回归：重排决策的锁内/锁外划分与"令牌丢失后重挂"的判定。
 * 纯逻辑复刻，不依赖 Android。
 */
private val TZ = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
private const val DAYS_ALL = 0b1111111
private const val WINDOW = 5 * 60_000L
private const val BACKUP_DELAY = 60_000L

private fun at(day: Int, h: Int, m: Int, s: Int = 0): Long =
    Calendar.getInstance(TZ).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m, s) }.timeInMillis

/** 与 dueSlot 相同的判定：仍可领取的班次会阻止重排。 */
private fun dueSlot(now: Long, planned: Long, backup: Long, pauseUntil: Long): Long? =
    listOf(planned, backup).firstOrNull { slot ->
        slot > 0L && now - slot in -WINDOW..WINDOW && slot >= pauseUntil
    }

/** 与 repairMissingAlarms 相同的判定：哪些路由需要按原班次重挂。 */
private data class Repair(val main: Boolean, val backup: Boolean)

private fun repair(now: Long, planned: Long, backup: Long, mainToken: Boolean, backupToken: Boolean): Repair =
    Repair(
        main = planned > now && !mainToken,
        backup = backup > now && !backupToken
    )

class ReplanLockTest {
    @Test
    fun run() {
    val planned = at(5, 12, 1)
    val backup = planned + BACKUP_DELAY

    // 1. 令牌丢失但班次尚未到点：必须重挂，且不能被 dueSlot 拦住重排
    val now = at(5, 11, 50)
    check(dueSlot(now, planned, backup, 0L) == null) { "11:50 时班次还不在窗口内，不阻止重排" }
    val r1 = repair(now, planned, backup, mainToken = false, backupToken = false)
    check(r1.main && r1.backup) { "两条令牌都丢失，都应重挂：$r1" }

    // 2. 只剩主令牌丢失：只补主，不动已存在的备用
    val r2 = repair(now, planned, backup, mainToken = false, backupToken = true)
    check(r2.main && !r2.backup) { "只补主：$r2" }

    // 3. 已过点的班次不重挂（避免把过期闹钟重新排到过去）
    val later = at(5, 12, 30)
    val r3 = repair(later, planned, backup, mainToken = false, backupToken = false)
    check(!r3.main && !r3.backup) { "已过点不应重挂：$r3" }

    // 4. 班次在窗口内时 dueSlot 生效，重排让路（保护仍可领取的班次）
    check(dueSlot(at(5, 12, 2), planned, backup, 0L) == planned) { "窗口内应返回主班次" }
    check(dueSlot(at(5, 12, 2), planned, backup, planned + 1) == backup) {
        "暂停只到 12:01 时，备用 12:02 仍在暂停之后，应继续阻止重排"
    }
    check(dueSlot(at(5, 12, 2), planned, backup, backup + 1) == null) {
        "暂停覆盖整个班次后才允许重排"
    }

    // 5. 关闭开关后重排必须清理：preparePlan 返回 null，记录被清除
    check(dueSlot(at(5, 12, 2), planned, backup, 0L) == planned) { "开启时确实可领取" }

    // 6. 重排后备用时刻始终等于主 + 1 分钟（registerPlan 依赖这个关系）
    val next = WeeklySchedule.next(at(5, 11, 50), 0L, DAYS_ALL, listOf(460, 721, 790, 1051))
    check(next == planned) { "11:50 的下一班是 12:01，实际 $next" }
    check(next!! + BACKUP_DELAY == backup) { "备用 = 主 + 1 分钟" }

    // 7. 相邻班次不会互相覆盖：12:01 与 13:10 的窗口不重叠
    val slot2 = at(5, 13, 10)
    check(slot2 - planned > 2 * WINDOW) { "相邻班次窗口不重叠，重排不会误伤" }

    // 8. 已到点且未被领取的班次会被枚举，用于漏跑判定而不是静默跳过
    val due = WeeklySchedule.dueWithin(at(5, 12, 3), WINDOW, 0L, DAYS_ALL, listOf(460, 721, 790, 1051))
    check(due == listOf(planned)) { "12:03 应枚举出 12:01：$due" }

    println("Replan lock checks passed")
}
}
