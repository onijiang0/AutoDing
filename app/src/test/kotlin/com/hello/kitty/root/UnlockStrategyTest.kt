package com.hello.kitty.root

import org.junit.Test

/**
 * 解锁恢复策略回归。
 *
 * 复现 12-05 17:31 的现场：焦点停在 NotificationShade，三次上滑全部作用在通知栏上，
 * 解锁失败并终止。修复后必须先收起通知栏再滑，且收起失败不能死循环。
 */
class UnlockStrategyTest {
    @Test
    fun run() {
        // 1. 通知栏挡住时必须先收起，不能直接滑
        val shade = "mCurrentFocus=Window{23cfa5f u0 NotificationShade}"
        check(UnlockStrategy.isShade(shade)) { "应识别为通知栏" }
        val steps = UnlockStrategy.recoverySteps(shade)
        check(steps.first() == UnlockStrategy.Action.COLLAPSE_SHADE) {
            "通知栏在场时第一步必须是收起，实际 ${steps.first()}"
        }
        check(steps.contains(UnlockStrategy.Action.SWIPE)) { "收起后仍需上滑" }

        // 2. 状态栏也算遮挡，同样先收起
        check(UnlockStrategy.isShade("mCurrentFocus=Window{x u0 StatusBar}")) { "StatusBar 也应识别" }

        // 3. 焦点正常时不做多余的收起
        val normal = "mCurrentFocus=Window{abc u0 com.android.systemui/Keyguard}"
        check(!UnlockStrategy.isShade(normal)) { "普通锁屏不应判为通知栏" }
        check(UnlockStrategy.recoverySteps(normal).first() == UnlockStrategy.Action.SWIPE) {
            "正常锁屏第一步应为上滑"
        }

        // 4. 尝试次数用完必须放弃，不能无限重试
        check(UnlockStrategy.actionFor(4, 3, shade) == UnlockStrategy.Action.GIVE_UP) { "超出预算应放弃" }
        check(UnlockStrategy.actionFor(1, 3, shade) == UnlockStrategy.Action.COLLAPSE_SHADE)
        check(UnlockStrategy.actionFor(2, 3, shade) == UnlockStrategy.Action.SWIPE)
        check(UnlockStrategy.actionFor(3, 3, shade) == UnlockStrategy.Action.DISMISS_KEYGUARD)

        // 5. 防误触遮罩单独识别，提示要指向真实原因
        val guide = "mCurrentFocus=Window{1 u0 ScreenOnProximitySensorGuide}"
        check(UnlockStrategy.isProximityGuide(guide)) { "应识别防误触遮罩" }
        check(UnlockStrategy.failureHint(guide).contains("防误触")) { "提示应提到防误触" }

        // 6. 失败提示要能区分通知栏卡住这一具体原因（17:31 那次的现场）
        check(UnlockStrategy.failureHint(shade).contains("通知栏")) {
            "通知栏卡住时提示应说明通知栏，实际 ${UnlockStrategy.failureHint(shade)}"
        }

        // 7. 焦点读不到时也要给出可读提示，而不是空字符串
        check(UnlockStrategy.failureHint("").isNotBlank()) { "空焦点也应有提示" }

        println("Unlock strategy checks passed")
    }
}
