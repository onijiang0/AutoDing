package com.hello.kitty.schedule

import org.junit.Test


/**
 * 第 02 步纯逻辑回归：阶段判定与恢复决策。不依赖 Android。
 * 每个用例对应"进程在某个时刻死掉"的一种情形。
 */
private const val WINDOW = 5 * 60_000L
private const val MAX_ATTEMPTS = 2

private fun decide(phase: String?, now: Long, slot: Long, attempts: Int = 1): RunStage.Decision =
    RunStage.decide(phase, now, slot, WINDOW, attempts, MAX_ATTEMPTS)

class RunStageTest {
    @Test
    fun run() {
    val slot = 1_796_443_260_000L  // 12:01

    // 1. 尚未点击的两个阶段可以恢复
    for (phase in listOf(RunStage.CLAIMED, RunStage.STARTING)) {
        val d = decide(phase, slot + 30_000L, slot)
        check(d.resume) { "$phase 应可恢复：${d.reason}" }
        check(!RunStage.tapMaybeSent(phase)) { "$phase 不应被视为已点击" }
        check(!RunStage.finished(phase)) { "$phase 不是终态" }
    }

    // 2. 只要点击命令可能已发出，一律不恢复，也不允许再补点
    for (phase in listOf(
        RunStage.ENTRY_CLICKING, RunStage.ENTRY_SENT,
        RunStage.CIRCLE_CLICKING, RunStage.CIRCLE_SENT
    )) {
        val d = decide(phase, slot + 30_000L, slot)
        check(!d.resume) { "$phase 绝不能自动恢复" }
        check(d.reason.contains("不再补点")) { "$phase 的拒绝原因应说明不补点，实际：${d.reason}" }
        check(RunStage.tapMaybeSent(phase)) { "$phase 应被视为可能已点击" }
        check(RunStage.finished(phase)) { "$phase 对自动化而言是终态" }
    }

    // 3. 已结束的班次不再执行
    for (phase in listOf(RunStage.DONE, RunStage.FAILED)) {
        check(!decide(phase, slot + 1_000L, slot).resume) { "$phase 不应恢复" }
        check(RunStage.finished(phase))
    }
    check(!decide(null, slot, slot).resume) { "没有记录时不应恢复" }

    // 4. 窗口边界：班次前 5 分钟之外、班次后 5 分钟之外都不恢复
    check(decide(RunStage.CLAIMED, slot - WINDOW, slot).resume) { "窗口前边界应可恢复" }
    check(!decide(RunStage.CLAIMED, slot - WINDOW - 1, slot).resume) { "过早不应恢复" }
    check(decide(RunStage.CLAIMED, slot + WINDOW, slot).resume) { "窗口后边界应可恢复" }
    check(!decide(RunStage.CLAIMED, slot + WINDOW + 1, slot).resume) { "过期不应恢复" }

    // 5. 尝试次数上限：第一次可以，第二次已达上限
    check(decide(RunStage.STARTING, slot + 1_000L, slot, attempts = 1).resume) { "首次尝试可继续" }
    check(!decide(RunStage.STARTING, slot + 1_000L, slot, attempts = MAX_ATTEMPTS).resume) {
        "达到次数上限后不应再自动重试"
    }

    // 6. 缺少班次时间时不恢复（防止用 0 时间戳误触发）
    check(!decide(RunStage.CLAIMED, slot, 0L).resume) { "缺少班次时间不应恢复" }

    // 7. 描述文案可读，便于历史记录与日志核对
    check(RunStateText.describe(RunStage.CIRCLE_SENT).contains("待确认")) { "圆区已发送应标注待确认" }
    check(RunStateText.describe(RunStage.CLAIMED).contains("尚未执行")) { "领取态应标注尚未执行" }
    check(RunStateText.describe(null) == "无记录")

    // 8. 阶段只能单调前进：rank 必须严格递增，保证"可能已点击"不会被旧阶段覆盖
    val ordered = listOf(
        RunStage.CLAIMED, RunStage.STARTING, RunStage.ENTRY_CLICKING,
        RunStage.ENTRY_SENT, RunStage.CIRCLE_CLICKING, RunStage.CIRCLE_SENT
    )
    for (i in 1 until ordered.size) {
        check(RunStage.rank(ordered[i]) > RunStage.rank(ordered[i - 1])) {
            "${ordered[i]} 的 rank 应大于 ${ordered[i - 1]}"
        }
    }
    check(RunStage.rank(null) == 0) { "未知阶段 rank 为 0" }
    check(RunStage.rank(RunStage.DONE) > RunStage.rank(RunStage.CIRCLE_SENT)) { "终态 rank 最大" }

    // 9. 只有到过点击阶段的运行才消耗重试配额：早期失败（Root 不可用/锁屏/启动被拦）不扣
    check(!RunStage.countsAsAttempt(RunStage.CLAIMED)) { "仅领取不应消耗配额" }
    check(!RunStage.countsAsAttempt(RunStage.STARTING)) { "启动但未点击不应消耗配额" }
    check(RunStage.countsAsAttempt(RunStage.ENTRY_CLICKING))
    check(RunStage.countsAsAttempt(RunStage.CIRCLE_SENT))
    check(RunStage.countsAsAttempt(RunStage.FAILED)) { "失败也算一次引擎启动，避免无限重试" }

    // 10. 早期失败两次后不再无限重试，但两次之间允许恢复
    var attempts = 0
    repeat(3) {
        val d = decide(RunStage.STARTING, slot + 1_000L, slot, attempts)
        if (d.resume) attempts++ else check(attempts >= MAX_ATTEMPTS) { "第 ${it + 1} 次被拒应因配额耗尽" }
    }
    check(attempts == MAX_ATTEMPTS) { "最多恢复 $MAX_ATTEMPTS 次，实际 $attempts" }

    println("Run stage checks passed")
}

/** 与 RunStateStore.describe 相同的文案表，用于在无 Android 环境下核对措辞。 */
private object RunStateText {
    fun describe(phase: String?): String = when (phase) {
        RunStage.CLAIMED -> "已领取，尚未执行"
        RunStage.STARTING -> "已启动，尚未点击"
        RunStage.ENTRY_CLICKING -> "入口点击命令已发出（结果未知）"
        RunStage.ENTRY_SENT -> "入口已点击，未到圆区"
        RunStage.CIRCLE_CLICKING -> "圆区点击命令已发出（结果未知）"
        RunStage.CIRCLE_SENT -> "圆区点击已发送，考勤待确认"
        RunStage.DONE -> "已完成"
        RunStage.FAILED -> "已失败"
        else -> "无记录"
    }
}
}
