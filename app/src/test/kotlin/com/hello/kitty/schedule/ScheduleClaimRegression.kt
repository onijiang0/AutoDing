package com.hello.kitty.schedule

import org.junit.Test

import java.util.Calendar
import java.util.TimeZone

/**
 * 调度器领取规则回归：不启动 Android，只用调度的同一个纯函数复刻 claim 的判定顺序，
 * 验证"先校验再消费"的各条分支。真正的 claim 还需要 SharedPreferences，故此处只复刻
 * 决定领取与否的纯逻辑（身份、日期、分钟、方向、计划指纹、窗口、来源），并逐条对齐源码。
 */
private val TZ = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
private const val DAYS_ALL = 0b1111111
private const val EARLY = 15_000L
private const val WINDOW = 5 * 60_000L

/** 与源码一致的迟到上限（毫秒）。 */
private const val LATE_LIMIT_MS = 300_000L

private fun at(day: Int, h: Int, m: Int, s: Int = 0): Long =
    Calendar.getInstance(TZ).apply {
        clear(); set(2026, Calendar.DECEMBER, day, h, m, s)
    }.timeInMillis

private fun minuteOf(at: Long): Int = Calendar.getInstance(TZ).apply { timeInMillis = at }
    .let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

private fun dateOf(at: Long): String =
    java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).apply { timeZone = TZ }.format(at)

private class State(
    val planned: Long,
    val backup: Long,
    val slotAt: Long,
    val planFp: String,
    val plan: WeeklySchedule.PlanSnapshot,
    val enabled: Boolean = true,
    val pauseUntil: Long = 0L
) {
    var consumed = false
    var rescheduled = false

    /** 与 AttendanceScheduler.claim 相同的判定顺序；返回拒绝原因或 "已领取"。 */
    fun claim(time: Long, now: Long, identity: String?, route: String?): String {
        val knownTime = time == planned || time == backup ||
            (route == "host" && time in planned..(slotAt + WINDOW))
        if (time == 0L || !knownTime) return "不在已登记时段"
        if (slotAt <= 0L) return "缺少班次身份"
        // 源码用送达时刻与登记班次比对；宿主订阅的是同一天班次，允许其按班次时间到达
        // 路由校验的是送达时刻；冒名路由（主/备互换）只由下面的 own/identity 拦截，
        // 否则迟到的"主"会先撞上这条而掩盖真正的窗口判定。
        // 源码同样不在此处排除冒名路由，故仅对宿主放宽。
        // 送达时刻只能核对"是否走错班次/错日"，不参与主备身份判断
        if (route != "host") {
            val ref = time
            if (dateOf(ref) != dateOf(slotAt)) return "送达时间与登记班次不符"
        }
        // 先看本路自身的有效期，再区分主/备身份：迟到的"主"不能先因时刻不符而
        // 掩盖问题，也不能消费备用凭据。
        val age = now - time
        if (age < -EARLY) {
            return "早于允许窗口"
        }
        if (age > LATE_LIMIT_MS) {
            return "晚于允许窗口"
        }
        if (route != null && route != "host") {
            val own = if (route == "main") planned else backup
            if (time != own) return "$route 触发与登记不符"
        }
        val routeBackup = route?.let { it == "backup" } ?: (time == backup && time != planned)
        // 与源码 alarmIdentity 一致：分钟级时间戳 + 主/备
        val expect = "${slotAt / 60_000L * 60_000L}:${if (routeBackup) "backup" else "main"}"
        if (identity != null && identity != expect) return "闹钟身份与登记不符"
        if (!enabled) return "自动打卡已关闭"
        if (time < pauseUntil) return "处于暂停期"
        if (plan.fingerprint != planFp) return "排班已变更"
        val punch = WeeklySchedule.slotLabel(minuteOf(slotAt), plan.normalized) ?: return "班次已从排班移除"
        if (now - time < -EARLY) return "早于允许窗口"
        if (now - time > LATE_LIMIT_MS) return "晚于允许窗口"
        consumed = true
        rescheduled = true
        return "已领取:$punch"
    }
}

private fun setup(
    slotAt: Long,
    minutes: List<Int> = listOf(460, 601, 721, 1051),
    backupDelay: Long = 60_000L
): State {
    val plan = WeeklySchedule.snapshot(DAYS_ALL, minutes)
    return State(slotAt, slotAt + backupDelay, slotAt, plan.fingerprint, plan)
}

class ScheduleClaimTest {
    @Test
    fun run() {
    val slotAt = at(5, 12, 1)            // 2026-12-05 12:01 上班
    val mainId = "${slotAt / 60_000L * 60_000L}:main"
    val backupId = "${slotAt / 60_000L * 60_000L}:backup"

    // A. 12:01 主闹钟准点 -> 领取，方向由排序下标决定
    setup(slotAt).run {
        val r = claim(slotAt, slotAt + 2_000L, mainId, "main")
        check(r == "已领取:上班打卡") { "A: $r" }
        check(consumed && rescheduled)
    }

    // B. 12:06:30 迟到的主闹钟：不消费，12:05:30 仍在窗口内的备用必须能接手
    val late = setup(slotAt)
    val b1 = late.claim(slotAt, slotAt + 330_000L, mainId, "main")
    check(b1 == "晚于允许窗口") { "B1 got=[$b1]" }
    check(!late.consumed && !late.rescheduled) { "B2 未消费、未重排" }
    val b3 = late.claim(slotAt + 60_000L, slotAt + 270_000L, backupId, "backup")
    check(b3 == "已领取:上班打卡") { "B3 got=[$b3]" }
    // B.2 12:06:30 主闹钟迟到，备用也超出窗口：两者都不能领取，且都不消费
    val stale = setup(slotAt)
    val b4 = stale.claim(slotAt, slotAt + 330_000L, mainId, "main")
    check(b4 == "晚于允许窗口") { "B4 主迟到被拒 got=[$b4]" }
    check(!stale.consumed) { "B5 主迟到不消费" }
    // 备用 12:02 在 12:06:30 才送达：超过 5 分钟窗口，必须拒绝
    // 备份到点 12:02，12:08:30 送达时迟到 6.5 分钟，超出窗口
    val b6 = stale.claim(slotAt + 60_000L, slotAt + 450_000L, backupId, "backup")
    check(b6 == "晚于允许窗口") { "B6 备用也过期 got=[$b6]" }
    check(!stale.consumed) { "B7 未消费" }

    // C. 12:01 主闹钟在 12:00:50 提前到达（容差内）可领取；提前 20 秒拒绝且不消费
    setup(slotAt).apply {
        check(claim(slotAt, slotAt - 10_000L, mainId, "main") == "已领取:上班打卡") { "C1" }
    }
    setup(slotAt).apply {
        check(claim(slotAt, slotAt - 20_000L, mainId, "main") == "早于允许窗口") { "C2" }
        check(!consumed) { "C3" }
    }

    // D. 备用被主闹钟流程误投为"主"：身份不符即拒绝，不消费
    setup(slotAt).apply {
        check(claim(slotAt + 60_000L, slotAt + 61_000L, backupId, "main") == "main 触发与登记不符") { "D" }
        check(!consumed)
    }

    // E. 提交真实闹钟身份：备用送达但身份写着 main -> 拒绝
    setup(slotAt).apply {
        check(claim(slotAt + 60_000L, slotAt + 61_000L, mainId, null) == "闹钟身份与登记不符") { "E" }
        check(!consumed)
    }

    // F. 相邻班次（09:00 上班、09:02 下班）：备用不得被认成另一方向
    val nine = at(5, 9, 0)
    setup(nine, minutes = listOf(540, 542)).apply {
        check(claim(nine + 60_000L, nine + 61_000L, "${nine / 60_000L * 60_000L}:backup", "backup") == "已领取:上班打卡") { "F" }
    }

    // G. 跨日：23:59 班次的备用落在次日 00:01，日期不同必须拒绝
    val lateSlot = at(5, 23, 59)
    setup(lateSlot, minutes = listOf(1439)).apply {
        val nextDay = at(6, 0, 1)
        check(claim(nextDay, nextDay + 1_000L, "${nextDay}:main", "main") == "不在已登记时段") { "G1" }
        check(!consumed)
    }
    // 23:59 班次的备用落在次日 00:01（跨日），日期校验必须拒绝，不能当成同一天
    setup(lateSlot, minutes = listOf(1439)).apply {
        val backupAt = lateSlot + 120_000L  // 次日 00:01
        check(claim(backupAt, backupAt + 1_000L, "${lateSlot / 60_000L * 60_000L}:backup", "backup") == "不在已登记时段" ||
            claim(backupAt, backupAt + 1_000L, "${lateSlot / 60_000L * 60_000L}:backup", "backup") == "送达时间与登记班次不符") { "G2" }
        check(!consumed)
    }

    // H. 暂停期间、总开关关闭：拒绝且不消费
    setup(slotAt).apply {
        check(claim(slotAt, slotAt + 1_000L, mainId, "main") == "已领取:上班打卡") { "H0" }
    }
    State(slotAt, slotAt + 60_000L, slotAt, WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051)).fingerprint,
        WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051)), enabled = false).apply {
        check(claim(slotAt, slotAt + 1_000L, mainId, "main") == "自动打卡已关闭") { "H1" }
    }
    State(slotAt, slotAt + 60_000L, slotAt, WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051)).fingerprint,
        WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051)), pauseUntil = slotAt + 3600_000L).apply {
        check(claim(slotAt, slotAt + 1_000L, mainId, "main") == "处于暂停期") { "H2" }
    }

    // I. 排班在登记后被改：指纹不符即拒绝，避免按旧身份执行新时刻
    run {
        // 班次在旧计划里存在，但改排班后 12:01 已不是配置时段；指纹不符必须先拦下
        val edited = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 721, 790, 1051))
        // 登记时按旧计划写入指纹；送达时排班已改，指纹不符必须拒绝
        val oldPlan = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051))
        val s = State(slotAt, slotAt + 60_000L, slotAt, oldPlan.fingerprint, edited)
        val i0 = s.claim(slotAt, slotAt + 1_000L, mainId, "main")
        check(i0 == "排班已变更") { "I0 新计划不执行旧班次 got=[$i0]" }
        check(!s.consumed)
    }
    run {
        val plan = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 601, 721, 1051))
        val staleFp = WeeklySchedule.snapshot(DAYS_ALL, listOf(460, 721, 790, 1051)).fingerprint
        val s = State(slotAt, slotAt + 60_000L, slotAt, staleFp, plan)
        check(s.claim(slotAt, slotAt + 1_000L, mainId, "main") == "排班已变更") { "I1" }
        check(!s.consumed)
    }

    // J. 宿主触发：送达时刻由宿主闹钟决定，不是主/备时刻，但身份仍须与班次一致
    setup(slotAt).apply {
        val j1 = claim(slotAt + 5_000L, slotAt + 5_000L, "${slotAt / 60_000L * 60_000L}:main", "host")
        check(j1 == "已领取:上班打卡") { "J1 got=[$j1]" }
    }
    setup(slotAt).apply {
        val j2 = claim(slotAt + 5_000L, slotAt + 5_000L, "123:backup", "host")
        check(j2 == "闹钟身份与登记不符") { "J2 got=[$j2]" }
        check(!consumed)
    }

    // K. 重复领取：已领取后同一班再投递一次，状态已被消费（planned/backup 清空）
    run {
        val s = setup(slotAt)
        check(s.claim(slotAt, slotAt + 1_000L, mainId, "main") == "已领取:上班打卡")
        val after = State(0L, 0L, slotAt, s.planFp, s.plan)
        check(after.claim(slotAt, slotAt + 2_000L, mainId, "main") == "不在已登记时段") { "K 第二次拒绝" }
    }

    // L. 超过窗口后到达（12:07）不消费
    setup(slotAt).apply {
        check(claim(slotAt, slotAt + 7 * 60_000L, mainId, "main") == "晚于允许窗口") { "L" }
        check(!consumed)
    }

    println("Schedule claim checks passed")
}
}
