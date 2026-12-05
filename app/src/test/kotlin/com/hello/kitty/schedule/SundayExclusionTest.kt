package com.hello.kitty.schedule

import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/**
 * 周日不打卡的端到端约束。
 *
 * 现状：星期位图只在 WeeklySchedule.next/previousSlot/dueWithin 里生效，而执行器和
 * LSPosed 宿主兜底都不看星期。只要有一路在周日领到班次，就会真的去点。这里把三条
 * 可能绕过排班的路径都固定住。
 */
class SundayExclusionTest {
    private val tz = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)

    /** 周一~周六，不含周日。 */
    private val monToSat = 0b0111111
    private val allDays = 0b1111111
    private val slots = listOf(460, 721, 790, 1051)

    private fun at(year: Int, month: Int, day: Int, h: Int, m: Int): Long =
        Calendar.getInstance(tz).apply {
            clear()
            set(year, month, day, h, m)
        }.timeInMillis

    @Test
    fun run() {
        // 2026-12-06 是周日，2026-12-05 是周六
        val saturday = at(2026, Calendar.DECEMBER, 5, 12, 0)
        val sunday = at(2026, Calendar.DECEMBER, 6, 12, 0)
        check(Calendar.getInstance(tz).apply { timeInMillis = sunday }.get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY) {
            "测试基准日必须是周日"
        }

        // 1. 从周六最后一班之后排下一班：必须跳过周日，落到周一
        val saturdayEvening = at(2026, Calendar.DECEMBER, 5, 18, 0)
        val next = WeeklySchedule.next(saturdayEvening, 0L, monToSat, slots)
        val nextCal = Calendar.getInstance(tz).apply { timeInMillis = next!! }
        val nextDay = nextCal.get(Calendar.DAY_OF_WEEK)
        check(nextDay != Calendar.SUNDAY) { "周六之后不能排到周日，实际 day=$nextDay" }
        check(nextDay == Calendar.MONDAY) { "周六最后一班之后应排到周一，实际 day=$nextDay" }
        check(nextCal.get(Calendar.DAY_OF_MONTH) == 7) { "应落在 12-07 周一" }
        check(nextCal.get(Calendar.HOUR_OF_DAY) == 7 && nextCal.get(Calendar.MINUTE) == 40) {
            "周一第一班应是 07:40"
        }

        // 2. 周日当天枚举"已到点班次"必须为空（漏跑检测/重排都依赖它）
        check(WeeklySchedule.dueWithin(sunday, 5 * 60_000L, 0L, monToSat, slots).isEmpty()) {
            "周日不应枚举出任何待执行班次"
        }

        // 3. 周日的前序班次必须为空（防止迟到检测把周日算成有班）
        check(WeeklySchedule.previousSlot(sunday, monToSat, slots, 24 * 3_600_000L) == null) {
            "周日不应有前序班次"
        }

        // 4. 关键：执行器只看"开关 + 暂停"，不看星期。若 claim 放行了周日班次，就真会点。
        //    因此 claim 必须拒绝非排班日的送达。
        val sundaySlot = at(2026, Calendar.DECEMBER, 6, 12, 1)
        val plan = WeeklySchedule.snapshot(monToSat, slots)
        check(!WeeklySchedule.slotAllowedOn(sundaySlot, monToSat, plan.normalized)) {
            "周日班次必须被判为不在排班内"
        }
        check(WeeklySchedule.slotAllowedOn(at(2026, Calendar.DECEMBER, 5, 12, 1), monToSat, plan.normalized)) {
            "周六班次应被允许"
        }

        // 5. 全选时周日才允许
        check(WeeklySchedule.slotAllowedOn(sundaySlot, allDays, plan.normalized)) {
            "全选星期时周日应允许"
        }

        // 6. 只选周日：其他日子都不能跑
        val onlySunday = 0b1000000
        check(WeeklySchedule.slotAllowedOn(sundaySlot, onlySunday, plan.normalized)) { "只选周日时周日应允许" }
        check(!WeeklySchedule.slotAllowedOn(saturday, onlySunday, plan.normalized)) { "只选周日时周六不应允许" }

        // 7. 未配置的分钟数在任何日子都不允许
        val oddMinute = at(2026, Calendar.DECEMBER, 5, 18, 0)
        check(!WeeklySchedule.slotAllowedOn(oddMinute, allDays, plan.normalized)) {
            "18:00 不在配置时段内，任何日子都不应允许"
        }

        println("Sunday exclusion checks passed")
    }
}
