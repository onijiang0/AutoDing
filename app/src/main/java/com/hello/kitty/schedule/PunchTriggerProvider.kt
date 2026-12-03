package com.hello.kitty.schedule

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.util.Log
import com.hello.kitty.root.RootPunchRunner
import com.hello.kitty.utils.Constant

/**
 * Synchronous Binder bridge called by our LSPosed module running inside DingTalk.
 *
 * When MIUI / Freezer freezes this app process at alarm time, broadcast delivery to
 * AttendanceAlarmReceiver can be skipped. Calling a ContentProvider forces Android
 * to unfreeze and wake this process synchronously; the provider then shares the exact
 * same atomic AttendanceScheduler.claim() lock so each slot still executes at most once.
 */
class PunchTriggerProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (callingPackage != Constant.DINGDING) {
            Log.w(TAG, "拒绝非钉钉包调用 PunchTriggerProvider: $callingPackage")
            return null
        }
        val appContext = context?.applicationContext ?: return null
        val scheduler = AttendanceScheduler(appContext)
        return when (method) {
            METHOD_SYNC_SCHEDULE -> {
                if (scheduler.enabled && scheduler.plannedAt == 0L) {
                    scheduler.refresh()
                }
                scheduleBundle(scheduler)
            }
            METHOD_TRIGGER_SLOT -> {
                val slotTime = arg?.toLongOrNull() ?: 0L
                // The host sends the slot it was registered for plus that registration's identity,
                // so a stale host alarm cannot consume a different shift.
                val callIdentity = extras?.getString(KEY_CALL_IDENTITY)
                val outcome = scheduler.claim(
                    slotTime, callIdentity, AttendanceScheduler.ClaimSource.HOST
                )
                val claimed = outcome.eligible
                var started = false
                if (claimed) {
                    val punch = outcome.punch ?: scheduler.resolveSlotPunch(slotTime)
                    if (punch != null) {
                        RunStateStore.markClaimed(
                            appContext, outcome.slotAt ?: slotTime, punch, "定时打卡(模块拉起)"
                        )
                        runCatching {
                            val pm = appContext.getSystemService(PowerManager::class.java)
                            val lock = pm?.newWakeLock(
                                PowerManager.PARTIAL_WAKE_LOCK,
                                "kitty:module_trigger_wake"
                            )
                            lock?.acquire(15_000L)
                        }
                        started = RootPunchRunner.start(
                            context = appContext,
                            punch = punch,
                            slotAt = outcome.slotAt ?: slotTime,
                            enforceSchedule = true,
                            sourceLabel = "定时打卡(模块拉起)",
                            initialNote = "由钉钉内模块按排班唤醒并拉起执行",
                            allowRestartFallback = true
                        )
                        if (!started) {
                            ExecutionLogStore.append(
                                context = appContext,
                                source = "定时打卡(模块拉起)",
                                target = punch,
                                succeeded = false,
                                summary = "模块拉起时已有打卡任务在运行，本次未重复执行",
                                detail = "排班时段 $slotTime 已领取但引擎忙碌"
                            )
                        }
                    } else {
                        Log.w(TAG, "模块触发的时段 $slotTime 已不在当前排班中，忽略")
                    }
                } else {
                    Log.i(TAG, "模块触发时段 $slotTime 未领取（${outcome.reason}）")
                }
                scheduleBundle(scheduler).apply {
                    putBoolean(KEY_CLAIMED, claimed)
                    putBoolean(KEY_STARTED, started)
                    putString(KEY_CLAIM_REASON, outcome.reason)
                }
            }
            else -> null
        }
    }

    /**
     * Full registration state, including whether the local main/backup alarm really exists.
     * The host decides from local_main/local_backup whether its 5s fallback is still needed.
     */
    private fun scheduleBundle(scheduler: AttendanceScheduler): Bundle = Bundle().apply {
        val routes = scheduler.registeredRoutes()
        putBoolean(KEY_ENABLED, scheduler.enabled)
        putLong(KEY_PLANNED_AT, scheduler.plannedAt)
        putLong(KEY_PAUSE_UNTIL, scheduler.pauseUntil)
        putBoolean(KEY_LOCAL_MAIN, routes.first)
        putBoolean(KEY_LOCAL_BACKUP, routes.second)
        putLong(KEY_SLOT_AT, scheduler.registeredSlotAt())
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        private const val TAG = "PunchTriggerProvider"
        const val AUTHORITY = "com.hello.kitty.punch.trigger"
        const val METHOD_SYNC_SCHEDULE = "sync_schedule"
        const val METHOD_TRIGGER_SLOT = "trigger_slot"
        const val KEY_ENABLED = "enabled"
        const val KEY_PLANNED_AT = "planned_at"
        const val KEY_PAUSE_UNTIL = "pause_until"
        const val KEY_CALL_IDENTITY = "call_identity"
        const val KEY_CLAIM_REASON = "claim_reason"
        const val KEY_LOCAL_MAIN = "local_main"
        const val KEY_LOCAL_BACKUP = "local_backup"
        const val KEY_SLOT_AT = "slot_at"
        const val KEY_CLAIMED = "claimed"
        const val KEY_STARTED = "started"
    }
}
