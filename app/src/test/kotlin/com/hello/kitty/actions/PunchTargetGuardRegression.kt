package com.hello.kitty.root

import org.junit.Test

/** Exercises the same checks RootPunchRunner uses immediately before a shell tap. */
class PunchTargetGuardTest {
    @Test
    fun run() {
    val home = "topResumedActivity=ActivityRecord{u0 com.alibaba.android.rimet/.biz.LaunchHomeActivity}"
    val attendance = "topResumedActivity=ActivityRecord{u0 com.alibaba.android.rimet/com.alibaba.lightapp.runtime.ariver.TheOneActivityMainTask}"
    val otherApp = "topResumedActivity=ActivityRecord{u0 com.other.app/.MainActivity}"
    fun entry(top: String, x: Int, viewId: String = "im_ding_kit_item_txt") =
        PunchTargetGuard.entry(PunchTargetGuard.HOME, top, "打卡", viewId, x, 307, 1080, 2400)
    check(entry(home, 699))
    check(!entry(otherApp, 699))
    check(!entry("topResumedActivity=ActivityRecord{u0 com.alibaba.android.rimet/.biz.LaunchHomeActivityOther}", 699))
    check(!entry(home, 0))
    check(!entry(home, 699, "h5_tabbaritem_txticon"))

    fun circle(top: String, punch: String?, text: String = "下班打卡12月1日周二") =
        PunchTargetGuard.circle(PunchTargetGuard.ATTENDANCE, top, text, punch,
            540, 1480, 309, 1250, 770, 1711, 1080, 2400)
    check(circle(attendance, "下班打卡"))
    check(circle(attendance, null))
    check(!circle(otherApp, "下班打卡"))
    check(!circle(attendance, "上班打卡"))
    check(!circle(attendance, null, "上班打卡 下班打卡"))
    check(!PunchTargetGuard.circle(PunchTargetGuard.ATTENDANCE, attendance,
        "下班打卡", null, 0, 1480, 309, 1250, 770, 1711, 1080, 2400))
    println("Punch target guards passed")
}
}
