package com.hello.kitty.schedule

import org.junit.Test

import java.util.Calendar
import java.util.TimeZone

/**
 * 升级兼容与"不可用登记"回归：不启动 Android，用与 claim 相同的纯规则复刻判定，
 * 验证旧版凭据或结构性拒绝不会把调度器永久锁死。
 */
private val TZ = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
private const val DAYS_ALL = 0b1111111
private const val WINDOW = 5 * 60_000L
private const val EARLY = 15_000L
private const val LATE_LIMIT_MS = 300_000L

private fun at(day: Int, h: Int, m: Int): Long =
    Calendar.getInstance(TZ).apply { clear(); set(2026, Calendar.DECEMBER, day, h, m) }.timeInMillis

private fun minuteOf(t: Long): Int =
    Calendar.getInstance(TZ).apply { timeInMillis = t }
        .let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

private fun dateOf(t: Long): String =
    java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply { timeZone = TZ }.format(t)

/** 一份持久化状态：模拟 SharedPreferences 里的排班键。 */
private class Store {
    var planned = 0L
    var backup = 0L
    var slotDate: String? = null
    var slotMinute = -1
    var planFp: String? = null
    var slotAt = 0L
    var enabled = true
    var pauseUntil = 0L
    var rescheduleCalls = 0

    fun dropUnusable() {
        planned = 0L
        backup = 0L
        slotDate = null
        slotMinute = -1
        planFp = null
        slotAt = 0L
        reschedule()
    }

    /** 与源码一致：只有真正登记过的主/备凭据才可能"仍然可领取"。 */
    fun dueSlot(now: Long): Long? {
        if (!enabled) return null
        return listOf(planned, backup).firstOrNull { slot ->
            slot > 0L && now - slot in -WINDOW..WINDOW && slot >= pauseUntil
        }
    }

    fun reschedule(now: Long = System.currentTimeMillis()) {
        rescheduleCalls++
        if (dueSlot(now) != null) return
        planned = 0L
        backup = 0L
        slotDate = null
        slotMinute = -1
        planFp = null
        slotAt = 0L
    }

    fun claim(time: Long, now: Long, identity: String?, route: String?, plan: WeeklySchedule.PlanSnapshot): String {
        val known = time == planned || time == backup ||
            (route == "host" && time in planned..(slotAt + WINDOW))
        if (time == 0L || !known) return "不在已登记时段"
        if (slotAt <= 0L || slotMinute < 0 || slotDate.isNullOrEmpty() || planFp.isNullOrEmpty()) {
            dropUnusable()
            return "缺少班次身份"
        }
        if (route != "host" && dateOf(time) != slotDate) return "送达时间与登记班次不符"
        val age = now - time
        if (age < -EARLY) return "早于允许窗口"
        if (age > LATE_LIMIT_MS) return "晚于允许窗口"
        val planNow = WeeklySchedule.snapshot(DAYS_ALL, plan.normalized)
        if (planNow.fingerprint != planFp) {
            dropUnusable()
            return "排班已变更"
        }
        val punch = WeeklySchedule.slotLabel(slotMinute, planNow.normalized)
        if (punch == null) {
            dropUnusable()
            return "班次已从排班移除"
        }
        planned = 0L
        backup = 0L
        return "已领取:$punch"
    }
}

class ScheduleUpgradeTest {
    @Test
    fun run() {
    val plan = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051))
    val slot = at(5, 7, 40)
    val mainId = "${slot / 60_000L * 60_000L}:main"

    // A. 2.1.16 遗留凭据（无 slot_date/minute/fingerprint）：被拒时必须清掉凭据并放行重排
    Store().apply {
        planned = slot
        backup = slot + 60_000L
        val r = claim(slot, slot + 1_000L, mainId, "main", plan)
        check(r == "缺少班次身份") { "A1 got=$r" }
        check(planned == 0L && backup == 0L && slotAt == 0L) { "A2 旧凭据未清理" }
        check(rescheduleCalls == 1) { "A3 未触发重排" }
        check(dueSlot(slot + 2_000L) == null) { "A4 仍被视为可领取，会把调度器锁死" }
    }

    // B. 遗留凭据已过期很久：同样可自愈（dueSlot 只认登记过的主/备）
    Store().apply {
        planned = slot - 3 * 3_600_000L
        backup = slot - 3 * 3_600_000L + 60_000L
        check(dueSlot(slot) == null) { "B1 过期凭据不应阻塞" }
        reschedule()
        check(rescheduleCalls == 1) { "B2 重排应执行" }
    }

    // C. 排班被改：指纹不符时清凭据并重排
    Store().apply {
        planned = slot
        backup = slot + 60_000L
        slotDate = dateOf(slot)
        slotMinute = minuteOf(slot)
        planFp = "0:1"
        slotAt = slot
        val r = claim(slot, slot + 1_000L, mainId, "main", plan)
        check(r == "排班已变更") { "C1 got=$r" }
        check(planned == 0L && rescheduleCalls == 1) { "C2 应清理并重排" }
    }

    // D. 正常登记：仍可领取一次，且清理后 dueSlot 为空
    Store().apply {
        planned = slot
        backup = slot + 60_000L
        slotDate = dateOf(slot)
        slotMinute = minuteOf(slot)
        planFp = plan.fingerprint
        slotAt = slot
        check(claim(slot, slot + 2_000L, mainId, "main", plan) == "已领取:上班打卡") { "D1" }
        check(planned == 0L && backup == 0L) { "D2" }
        check(dueSlot(slot + 3_000L) == null) { "D3" }
    }

    // E. due 保护仍然有效：班次刚触发、备用尚未到期时不允许覆盖
    Store().apply {
        planned = slot
        backup = slot + 60_000L
        slotDate = dateOf(slot)
        slotMinute = minuteOf(slot)
        planFp = plan.fingerprint
        slotAt = slot
        // 主闹钟迟到被拒（超过 5 分钟），凭据保留，备用仍可用
        // 注意：迟到判定基准是"该路由自己的登记时刻"，主闹钟在 07:45:01 时已迟 5 分钟零 1 秒
        val late = claim(slot, slot + LATE_LIMIT_MS + 1_000L, mainId, "main", plan)
        check(late == "晚于允许窗口") { "E1 got=$late" }
        check(planned != 0L) { "E2 迟到不应清理凭据" }
        // due 保护：此刻主/备都在窗口内，reschedule 必须直接返回，不清凭据
        reschedule(slot + LATE_LIMIT_MS + 1_000L)
        check(rescheduleCalls == 1) { "E3 有可领取班次时不得重排" }
        check(planned != 0L && backup != 0L) { "E3b 重排不得清掉仍有效的凭据" }
        // 迟到判定按"送达时刻 - 该路由登记时刻"：主 07:40 在 07:45:01 迟到被拒，
        // 备用 07:42 在 07:46 送达仍只迟 4 分钟，必须能接手。
        val e4 = claim(slot + 60_000L, slot + 60_000L + 120_000L, "${slot / 60_000L * 60_000L}:backup", "backup", plan)
        check(e4 == "已领取:上班打卡") { "E4 备用仍可领取 got=[$e4]" }
    }

    println("Upgrade and due-guard checks passed")
}
}
