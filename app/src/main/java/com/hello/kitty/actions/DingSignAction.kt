package com.hello.kitty.actions

import android.app.Activity
import com.hello.kitty.root.RootPunchRunner
import com.hello.kitty.utils.toast
import kotlinx.coroutines.CompletableDeferred

class DingSignAction(
    private val enforceSchedule: Boolean = false,
    private val sourceLabel: String = "手动测试"
) : Action() {
    var message = StringBuilder()
    override val name: String
        get() = "从钉钉首页执行自动打卡"

    override suspend fun run(act: Activity) {
        toast("正在打开钉钉首页并执行自动打卡")
        val done = CompletableDeferred<Pair<Boolean, String>>()
        RootPunchRunner.start(
            context = act.applicationContext,
            punch = null,
            enforceSchedule = enforceSchedule,
            sourceLabel = sourceLabel,
            initialNote = if (sourceLabel == "手动测试") "手动触发" else "远程指令触发",
            allowRestartFallback = true
        ) { succeeded, log ->
            done.complete(succeeded to log)
        }
        val (succeeded, log) = done.await()
        message.append(log)
        val reason = log.trimEnd().substringAfterLast('\n').substringBeforeLast(" ----- ")
        toast(if (succeeded) "圆区点击已发送，考勤结果待本人确认" else "打卡未完成：$reason")
    }
}
