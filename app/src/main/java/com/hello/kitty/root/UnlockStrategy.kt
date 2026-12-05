package com.hello.kitty.root

/**
 * Recovery plan for a non-secure keyguard that did not unlock on the first `wm dismiss-keyguard`.
 *
 * The failure this fixes: when the notification shade is pulled down, `input swipe` from the
 * middle of the screen only opens/closes the shade instead of swiping the keyguard away. Three
 * blind swipes then all miss, and the run aborts with the focus still on `NotificationShade`.
 *
 * Pure logic so it can be regression tested without a device.
 */
internal object UnlockStrategy {
    const val FOCUS_SHADE = "NotificationShade"
    const val FOCUS_STATUS_BAR = "StatusBar"
    const val FOCUS_PROXIMITY = "ScreenOnProximitySensorGuide"

    enum class Action {
        /** `cmd statusbar collapse` — get the shade out of the way before swiping. */
        COLLAPSE_SHADE,

        /** `wm dismiss-keyguard` — cheap, works on many ROMs. */
        DISMISS_KEYGUARD,

        /** `input swipe` upward to dismiss the keyguard. */
        SWIPE,

        /** Stop: no automatic step can make progress, report to the user. */
        GIVE_UP
    }

    fun isShade(focus: String): Boolean =
        focus.contains(FOCUS_SHADE) || focus.contains(FOCUS_STATUS_BAR)

    fun isProximityGuide(focus: String): Boolean = focus.contains(FOCUS_PROXIMITY)

    /**
     * Steps to try, in order, before giving up. The shade is always collapsed first when present,
     * because a swipe underneath it never reaches the keyguard.
     */
    fun recoverySteps(focus: String): List<Action> {
        val steps = mutableListOf<Action>()
        if (isShade(focus)) steps += Action.COLLAPSE_SHADE
        steps += Action.SWIPE
        steps += Action.DISMISS_KEYGUARD
        return steps
    }

    /**
     * What to do on attempt [attempt] (1-based) given the current focus.
     * Returns GIVE_UP once the attempt budget is exhausted.
     */
    fun actionFor(attempt: Int, maxAttempts: Int, focus: String): Action {
        if (attempt > maxAttempts) return Action.GIVE_UP
        val steps = recoverySteps(focus)
        return steps[(attempt - 1) % steps.size]
    }

    /** User-facing hint for why the automatic unlock could not finish. */
    fun failureHint(focus: String): String = when {
        isProximityGuide(focus) ->
            "（被小米防误触遮罩拦截，请检查顶部遮挡或关闭系统防误触模式）"
        isShade(focus) ->
            "（通知栏一直处于展开状态，上滑被它拦截；已尝试收起但未成功，请检查是否有常驻通知或系统弹窗）"
        focus.isNotBlank() -> "（当前焦点：$focus）"
        else -> "（无法读取当前焦点窗口）"
    }
}
