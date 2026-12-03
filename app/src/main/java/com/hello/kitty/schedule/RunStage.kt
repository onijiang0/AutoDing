package com.hello.kitty.schedule

/**
 * Execution phases of one claimed slot. The phase is written to disk *before* every tap, so a
 * process death can never turn "tap may already have reached the screen" into a silent retry.
 */
internal object RunStage {
    /** Slot claimed, nothing sent yet. */
    const val CLAIMED = "claimed"

    /** The engine picked the slot up and started waking / launching DingTalk. */
    const val STARTING = "starting"

    /** Entry tap is about to be issued (written immediately before the command). */
    const val ENTRY_CLICKING = "entry_clicking"

    /** Entry tap command was issued; the screen may have received it. */
    const val ENTRY_SENT = "entry_sent"

    /** Circle tap is about to be issued. */
    const val CIRCLE_CLICKING = "circle_clicking"

    /** Circle tap command was issued; attendance still needs the user's confirmation. */
    const val CIRCLE_SENT = "circle_sent"

    const val DONE = "done"
    const val FAILED = "failed"

    /**
     * True when a tap command may already have reached the screen. From this point on the task
     * must never re-issue that tap, never force-stop DingTalk and never be retried blindly.
     */
    fun tapMaybeSent(phase: String?): Boolean = when (phase) {
        ENTRY_CLICKING, ENTRY_SENT, CIRCLE_CLICKING, CIRCLE_SENT -> true
        else -> false
    }

    /** Only a slot that has not sent any tap may be resumed automatically. */
    fun resumable(phase: String?): Boolean = phase == CLAIMED || phase == STARTING

    /**
     * True when automation must not act on this slot again. A phase where a tap may already be
     * on screen is final for the engine even though the attendance result is still unconfirmed.
     */
    fun finished(phase: String?): Boolean =
        phase == DONE || phase == FAILED || tapMaybeSent(phase)

    /**
     * Monotonic rank of a phase. A record may only move forward: an older phase must never
     * overwrite a newer one, or "tap may already be sent" could silently turn back into
     * "nothing sent yet" and be re-issued after a restart.
     */
    fun rank(phase: String?): Int = when (phase) {
        CLAIMED -> 1
        STARTING -> 2
        ENTRY_CLICKING -> 3
        ENTRY_SENT -> 4
        CIRCLE_CLICKING -> 5
        CIRCLE_SENT -> 6
        DONE, FAILED -> 7
        else -> 0
    }

    /**
     * True when the engine got far enough that a tap could plausibly have been attempted, i.e.
     * the attempt deserves to count against the per-slot budget. A run that never reached the
     * click stage (Root missing, screen locked, app launch blocked) must not burn a retry.
     */
    fun countsAsAttempt(phase: String?): Boolean = when (phase) {
        // Reached a click stage in a previous attempt.
        ENTRY_CLICKING, ENTRY_SENT, CIRCLE_CLICKING, CIRCLE_SENT -> true
        // A plain failure before any click still consumed an engine start; count it too, so a
        // slot that keeps failing early (locked screen, blocked launch) cannot loop forever.
        FAILED -> true
        else -> false
    }

    data class Decision(val resume: Boolean, val reason: String)

    /**
     * Pure decision for "may this record run again right now?".
     *
     * @param attempts how many times the engine already picked this slot up.
     */
    fun decide(
        phase: String?,
        now: Long,
        slotAt: Long,
        window: Long,
        attempts: Int,
        maxAttempts: Int
    ): Decision {
        if (phase == null) return Decision(false, "没有待执行记录")
        // Checked before finished(): the user-facing reason matters more than the generic one.
        if (tapMaybeSent(phase)) {
            return Decision(false, "上次已发出点击命令，结果未知；不再补点，请本人确认考勤")
        }
        if (finished(phase)) return Decision(false, "该班次已结束")
        if (attempts >= maxAttempts) return Decision(false, "已尝试 $attempts 次，不再自动重试")
        if (slotAt <= 0L) return Decision(false, "缺少班次时间")
        if (now - slotAt > window) return Decision(false, "已超出可执行窗口")
        if (now - slotAt < -window) return Decision(false, "班次时间尚未到达")
        return Decision(true, "可以恢复执行")
    }
}
