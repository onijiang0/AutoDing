package com.hello.kitty.schedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.util.Log
import com.hello.kitty.root.RootPunchRunner
import java.util.Calendar
import java.util.TimeZone

/**
 * Scheduled entry point.
 *
 * Android 12+ silently blocks background activity starts from a broadcast receiver
 * ("Background activity launch blocked"), and startActivity does not throw, so the
 * old WakeUnlockActivity trampoline could swallow the whole run without any log.
 * The alarm therefore hands straight to the Root engine, which wakes the screen and
 * dismisses a non-secure keyguard with Root input events, no Activity required.
 */
class AttendanceAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appContext = context.applicationContext
        val scheduler = AttendanceScheduler(appContext)
        if (intent.action != AttendanceScheduler.ACTION_ALARM) {
            scheduler.reschedule()
            return
        }
        val time = intent.getLongExtra(AttendanceScheduler.EXTRA_TIME, 0L)
        // Which registered alarm fired (main or backup) plus its slot identity, so a late backup
        // is validated against the shift it was registered for instead of the clock.
        val callIdentity = intent.getStringExtra(AttendanceScheduler.EXTRA_CALL)
        val source = AttendanceScheduler.ClaimSource.of(callIdentity?.substringAfterLast(':'))
        val outcome = scheduler.claim(time, callIdentity, source)
        if (!outcome.eligible) {
            Log.i(TAG, "闹钟 $time 未领取到执行资格：${outcome.reason}")
            return
        }
        val punch = outcome.punch ?: run {
            Log.w(TAG, "闹钟时段 $time 已不在当前排班中，跳过")
            return
        }

        // Persist "claimed, nothing sent yet" before asking the engine to run. A process death
        // or a busy engine can then be resumed instead of losing the shift silently.
        RunStateStore.markClaimed(appContext, outcome.slotAt ?: time, punch, "定时打卡")

        runCatching {
            val pm = appContext.getSystemService(PowerManager::class.java)
            val lock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kitty:alarm_wake")
            lock?.acquire(15_000L)
        }

        val started = RootPunchRunner.start(
            context = appContext,
            punch = punch,
            slotAt = outcome.slotAt ?: time,
            enforceSchedule = true,
            sourceLabel = "定时打卡",
            initialNote = "闹钟触发，交由 Root 引擎亮屏解锁并打开钉钉",
            allowRestartFallback = true
        )
        if (!started) {
            // Another run holds the engine. Leave a record so a silent morning is visible.
            val now = System.currentTimeMillis()
            ExecutionLogStore.append(
                context = appContext,
                source = "定时打卡",
                target = punch,
                succeeded = false,
                summary = "闹钟触发时已有打卡任务在运行，本次未执行；请检查是否有卡住的任务",
                detail = "闹钟时间 $time（来源 ${source?.extra ?: "未知"}），领取成功但引擎忙碌（$now）"
            )
            AttendanceFailureNotification.post(
                appContext, "定时打卡", punch, "已有打卡任务在运行，本次未执行"
            )
        }
    }

    private companion object {
        const val TAG = "AttendanceAlarm"
    }
}