package com.hello.kitty.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class AttendanceScheduler(private val context: Context) {
    private val prefs = context.getSharedPreferences("weekly_attendance", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(AlarmManager::class.java)

    /**
     * Serializes every state transition (claim, reschedule, switch, leave, schedule save).
     * Claiming and re-planning used to interleave across Binder / UI / receiver threads, which
     * could cancel an alarm that was already recorded or record one that was never armed.
     */
    private inline fun <T> locked(block: () -> T): T = synchronized(STATE_LOCK, block)

    /** How the slot was registered on this device; decides which side the host may stand in for. */
    var routeState: String
        get() = prefs.getString(KEY_ROUTE_STATE, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_ROUTE_STATE, value).commit()
        }

    var enabled: Boolean
        get() = prefs.getBoolean("enabled", false)
        set(value) = locked {
            val edit = prefs.edit().putBoolean("enabled", value)
            if (!value) edit.remove("missed_at")
            if (!edit.commit()) {
                Log.e(TAG, "保存总开关失败，状态可能未生效")
                return@locked
            }
            if (!value) clearPendingRecovery()
            reschedule()
        }
    var pauseUntil: Long
        get() = prefs.getLong("pause_until", 0L)
        set(value) = locked {
            val edit = prefs.edit().putLong("pause_until", value)
            if (value > System.currentTimeMillis()) edit.remove("missed_at")
            if (!edit.commit()) {
                Log.e(TAG, "保存请假时间失败，状态可能未生效")
                return@locked
            }
            if (value > System.currentTimeMillis()) clearPendingRecovery()
            reschedule()
        }
    var failureRestartFallback: Boolean
        get() = prefs.getBoolean(KEY_FAILURE_RESTART_FALLBACK, false)
        set(value) {
            prefs.edit().putBoolean(KEY_FAILURE_RESTART_FALLBACK, value).commit()
            if (!value) clearPendingRecovery()
        }
    val days: Int
        get() = prefs.getInt("weekdays", WeeklySchedule.DEFAULT_DAYS)
    val times: List<Int>
        get() = List(WeeklySchedule.SLOT_COUNT) { prefs.getInt("slot_$it", -1) }
    val plannedAt: Long
        get() = prefs.getLong("planned_at", 0L)

    fun saveSchedule(days: Int, times: IntArray): Boolean = locked {
        val edit = prefs.edit().putInt("weekdays", days)
        times.forEachIndexed { index, minute -> edit.putInt("slot_$index", minute) }
        if (!edit.commit()) {
            Log.e(TAG, "保存排班失败，旧排班保持不变")
            return@locked false
        }
        reschedule()
        true
    }

    fun hasExactPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarms.canScheduleExactAlarms()

    fun refresh() = locked {
        val now = System.currentTimeMillis()
        // A registered slot whose alarm token disappeared (ROM cleanup, force-stop, reboot
        // before re-registration) is not deliverable any more. Repair it first: dueSlot() below
        // would otherwise treat it as "still claimable" and refuse to re-arm, leaving all three
        // trigger routes dead for that shift.
        repairMissingAlarms(now)
        if (!enabled) {
            if (plannedAt != 0L || prefs.getLong("backup_at", 0L) != 0L || existingAlarm()) {
                reschedule(now)
            }
            return
        }
        // Never re-plan over a shift that is due right now: the surviving token (often the only
        // thing still able to run this slot) must keep its turn until it is claimed or expires.
        if (dueSlot(now) != null) return
        if (!hasExactPermission() || plannedAt == 0L || !existingAlarm() ||
            plannedAt < now - DELIVERY_WINDOW
        ) {
            // An expired slot that still carries a planned time never reached the receiver:
            // record it before reschedule() wipes the evidence.
            recordMissedIfExpired(now)
            reschedule(now)
        }
    }

    /**
     * Re-arms a still-future slot whose PendingIntent token is gone. Only the missing route is
     * registered; an existing token is never cancelled here, so this cannot drop a live alarm.
     */
    private fun repairMissingAlarms(now: Long) {
        if (!enabled || !hasExactPermission()) return
        val planned = prefs.getLong("planned_at", 0L)
        val backup = prefs.getLong("backup_at", 0L)
        val slotMs = prefs.getLong(KEY_SLOT_MS, 0L)
        if (slotMs <= 0L) return
        val showIntent = PendingIntent.getActivity(
            context, 1,
            Intent(context, com.hello.kitty.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        var repaired = false
        if (planned > now && !existingAlarm(REQUEST_MAIN)) {
            if (arm(planned, REQUEST_MAIN, showIntent, asClock = true, identity = alarmIdentity(slotMs, false))) {
                Log.i(TAG, "主闹钟令牌丢失，已按原班次 $planned 重新登记")
                repaired = true
            }
        }
        if (backup > now && !existingAlarm(REQUEST_BACKUP)) {
            if (arm(backup, REQUEST_BACKUP, showIntent, asClock = false, identity = alarmIdentity(slotMs, true))) {
                Log.i(TAG, "备用闹钟令牌丢失，已按原班次 $backup 重新登记")
                repaired = true
            }
        }
        if (repaired) {
            notifyHostModule(
                true, planned.takeIf { it > 0L } ?: (backup - BACKUP_DELAY_MS), pauseUntil, slotMs,
                enabledMain = existingAlarm(REQUEST_MAIN),
                enabledBackup = existingAlarm(REQUEST_BACKUP)
            )
        }
    }

    /**
     * A slot whose alarm already fired but never reached the receiver (frozen process) leaves
     * planned_at in the past. Remember the first such slot so the app can report it later.
     */
    private fun recordMissedIfExpired(now: Long) {
        if (!enabled || now < pauseUntil) return
        val planned = prefs.getLong("planned_at", 0L)
        if (planned <= 0L || planned < pauseUntil || now <= planned + DELIVERY_WINDOW) return
        if (now - planned > STALE_SLOT_MS) return
        if (prefs.getLong("missed_at", 0L) == planned) return
        prefs.edit().putLong("missed_at", planned).commit()
    }

    /**
     * Registers the next configured slot. A slot that is still claimable is never replaced:
     * cancelling it would destroy the only route able to run that shift.
     */
    fun reschedule(now: Long = System.currentTimeMillis()) = locked {
        rescheduleLocked(now)
    }

    /**
     * Decides and records the next registration under the lock, then arms the alarms and notifies
     * the host outside it. AlarmManager and sendBroadcast are Binder calls into system_server and
     * the UI thread takes the same lock, so doing them inside would risk visible stalls.
     */
    private fun rescheduleLocked(now: Long) {
        if (dueSlot(now) != null) {
            // The pending slot is still claimable, so it is normally kept. But if the user just
            // deselected this weekday (e.g. removed Sunday), keeping it would run a punch they
            // explicitly cancelled. In that case the plan wins and the slot is dropped.
            val pending = dueSlot(now)!!
            val currentPlan = WeeklySchedule.snapshot(days, times)
            if (!WeeklySchedule.slotAllowedOn(pending, currentPlan.days, currentPlan.normalized)) {
                Log.i(TAG, "待执行班次 $pending 已不在所选星期内，取消并重排")
                cancelAlarm(REQUEST_MAIN)
                cancelAlarm(REQUEST_BACKUP)
                clearRegistration()
                // Fall through to planning the next allowed slot.
            } else {
                return
            }
        }
        val plan = preparePlan(now)
        if (plan == null) {
            notifyHostModule(false, 0L, pauseUntil)
            return
        }
        if (!persistPlan(plan)) {
            runCatching {
                prefs.edit()
                    .remove("planned_at").remove("backup_at")
                    .remove(KEY_SLOT_DATE).remove(KEY_SLOT_MINUTE)
                    .remove(KEY_PLAN_FINGERPRINT).remove(KEY_SLOT_MS)
                    .commit()
            }
            notifyHostModule(false, 0L, pauseUntil)
            return
        }
        registerPlan(plan)
    }

    /** Immutable description of the alarms to register; built and persisted under the lock. */
    private data class Plan(
        val slotAt: Long,
        val backupAt: Long,
        val slotMs: Long,
        val slotDate: String,
        val slotMinute: Int,
        val fingerprint: String,
        val pauseUntil: Long
    )

    /** Cancels the previous registration and computes the next one, or null when nothing is due. */
    private fun preparePlan(now: Long): Plan? {
        if (!enabled || !hasExactPermission()) {
            clearRegistration()
            return null
        }
        val next = WeeklySchedule.next(now, pauseUntil, days, times) ?: return null
        val plan = WeeklySchedule.snapshot(days, times)
        return Plan(
            slotAt = next,
            backupAt = next + BACKUP_DELAY_MS,
            slotMs = next + SLOT_MS,
            slotDate = slotDateOf(next),
            slotMinute = minuteOfDay(next),
            fingerprint = plan.fingerprint,
            pauseUntil = pauseUntil
        )
    }

    /** Drops the recorded registration. Alarm tokens are cancelled by registerPlan(). */
    private fun clearRegistration() {
        prefs.edit()
            .remove("planned_at").remove("backup_at")
            .remove(KEY_SLOT_DATE).remove(KEY_SLOT_MINUTE)
            .remove(KEY_PLAN_FINGERPRINT).remove(KEY_SLOT_MS)
            .commit()
    }

    /** Records the plan. Registration itself happens in registerPlan(), outside the lock. */
    private fun persistPlan(plan: Plan): Boolean =
        prefs.edit()
            .putString(KEY_SLOT_DATE, plan.slotDate)
            .putInt(KEY_SLOT_MINUTE, plan.slotMinute)
            .putString(KEY_PLAN_FINGERPRINT, plan.fingerprint)
            .putLong(KEY_SLOT_MS, plan.slotMs)
            .remove(KEY_LAST_REJECT)
            .commit()

    /** Arms both alarms and tells the host which routes really exist. Safe outside the lock. */
    private fun registerPlan(plan: Plan) {
        // Cancel the previous tokens outside the lock, right before re-arming.
        cancelAlarm(REQUEST_MAIN)
        cancelAlarm(REQUEST_BACKUP)
        val showIntent = PendingIntent.getActivity(
            context, 1,
            Intent(context, com.hello.kitty.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val mainArmed = arm(
            plan.slotAt, REQUEST_MAIN, showIntent, asClock = true,
            identity = alarmIdentity(plan.slotMs, false)
        )
        val backupArmed = arm(
            plan.backupAt, REQUEST_BACKUP, showIntent, asClock = false,
            identity = alarmIdentity(plan.slotMs, true)
        )
        locked {
            val edit = prefs.edit()
            if (mainArmed) edit.putLong("planned_at", plan.slotAt)
            if (backupArmed) edit.putLong("backup_at", plan.backupAt)
            if (!edit.commit()) {
                Log.e(TAG, "记录已登记闹钟失败，取消以免与系统不一致")
                cancelAlarm(REQUEST_MAIN)
                cancelAlarm(REQUEST_BACKUP)
            }
            routeState = when {
                mainArmed && backupArmed -> ROUTE_BOTH
                mainArmed -> ROUTE_MAIN
                backupArmed -> ROUTE_BACKUP
                else -> ROUTE_NONE
            }
        }
        notifyHostModule(
            mainArmed || backupArmed, plan.slotAt, plan.pauseUntil, plan.slotMs,
            enabledMain = mainArmed, enabledBackup = backupArmed
        )
    }

    /** Slot identity (minute of day from the scheduled date, truncated to the minute). */
    private fun minuteOfDay(at: Long): Int {
        val clock = Calendar.getInstance(TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID))
            .apply { timeInMillis = at }
        return clock.get(Calendar.HOUR_OF_DAY) * 60 + clock.get(Calendar.MINUTE)
    }

    /** yyyyMMdd of the scheduled date, so a slot never matches an occurrence on another day. */
    private fun slotDateOf(at: Long): String =
        SimpleDateFormat("yyyyMMdd", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID) }
            .format(Date(at))

    private fun alarmIdentity(slotMs: Long, backup: Boolean): String =
        "$slotMs:${if (backup) "backup" else "main"}"

    /**
     * Records a trigger that was refused before anything was consumed, so a silent morning is
     * still explainable afterwards (logcat plus the last rejection preference).
     */
    private fun noteRejection(time: Long, reason: String) {
        prefs.edit().putString(KEY_LAST_REJECT, "$time|$reason").commit()
        Log.i(TAG, "拒绝领取 time=$time 原因=$reason")
    }

    /**
     * Drops a registration that can never be claimed again (missing or foreign identity, edited
     * plan) and re-plans. Without this an upgraded install carrying an old alarm would keep a
     * token nobody can consume, and dueSlot() would block every later re-plan.
     */
    private fun dropUnusableRegistration() {
        runCatching {
            prefs.edit()
                .remove("planned_at").remove("backup_at")
                .remove(KEY_SLOT_DATE).remove(KEY_SLOT_MINUTE)
                .remove(KEY_PLAN_FINGERPRINT).remove(KEY_SLOT_MS)
                .commit()
            reschedule()
        }
    }

    /** Claim source: which registered alarm/time actually woke us up. */
    enum class ClaimSource(val extra: String) {
        MAIN("main"), BACKUP("backup"), HOST("host");

        companion object {
            fun of(value: String?): ClaimSource? = entries.firstOrNull { it.extra == value }
        }
    }

    data class ClaimOutcome(
        /** The slot time to execute; null when the claim was refused. */
        val slotAt: Long?,
        val punch: String?,
        val source: ClaimSource?,
        val reason: String
    ) {
        val eligible: Boolean get() = slotAt != null
    }

    private fun notifyHostModule(
        active: Boolean,
        plannedAt: Long,
        pauseUntilAt: Long,
        slotMs: Long = 0L,
        enabledMain: Boolean = active,
        enabledBackup: Boolean = active
    ) {
        runCatching {
            context.sendBroadcast(Intent(ACTION_SYNC_SCHEDULE).apply {
                setPackage(com.hello.kitty.utils.Constant.DINGDING)
                putExtra(PunchTriggerProvider.KEY_ENABLED, active)
                putExtra(PunchTriggerProvider.KEY_PLANNED_AT, plannedAt)
                putExtra(PunchTriggerProvider.KEY_PAUSE_UNTIL, pauseUntilAt)
                // The host only keeps its 5-second fallback when the local main alarm was
                // actually registered; otherwise it would fire into a slot nobody recorded.
                putExtra(PunchTriggerProvider.KEY_LOCAL_MAIN, enabledMain)
                putExtra(PunchTriggerProvider.KEY_LOCAL_BACKUP, enabledBackup)
                putExtra(PunchTriggerProvider.KEY_SLOT_AT, slotMs)
            })
        }
    }

    private fun arm(
        at: Long,
        requestCode: Int,
        showIntent: PendingIntent,
        asClock: Boolean,
        identity: String
    ): Boolean {
        val operation = PendingIntent.getBroadcast(
            context, requestCode, alarmIntent().putExtra(EXTRA_TIME, at).putExtra(EXTRA_CALL, identity),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        )
        return try {
            if (asClock) {
                alarms.setAlarmClock(AlarmManager.AlarmClockInfo(at, showIntent), operation)
            } else {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
            }
            true
        } catch (_: SecurityException) {
            operation.cancel()
            false
        }
    }

    private fun cancelAlarm(requestCode: Int) {
        PendingIntent.getBroadcast(
            context, requestCode, alarmIntent(),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        )?.let { operation ->
            alarms.cancel(operation)
            operation.cancel()
        }
    }

    fun claim(time: Long): Boolean = claim(time, null, null).eligible

    /**
     * Validates the delivered alarm against the registered slot identity and only then consumes
     * the slot. A late primary (already past its own window) therefore cannot destroy a backup
     * that is still inside the delivery window, and an early delivery cannot consume anything.
     */
    fun claim(time: Long, callIdentity: String?, source: ClaimSource?): ClaimOutcome =
        locked {
            val planned = prefs.getLong("planned_at", 0L)
            val backup = prefs.getLong("backup_at", 0L)
            val slotMs = prefs.getLong(KEY_SLOT_MS, 0L)
            val slotMinute = prefs.getInt(KEY_SLOT_MINUTE, -1)
            val slotDate = prefs.getString(KEY_SLOT_DATE, null)
            val planFp = prefs.getString(KEY_PLAN_FINGERPRINT, null)

            // The host fallback fires at planned+D; its delivery time is neither the main nor the
            // backup timestamp, so it is matched by slot identity only.
            val knownTime = time == planned || time == backup ||
                (source == ClaimSource.HOST && time in planned..(slotMs + DELIVERY_WINDOW))
            if (time == 0L || !knownTime) {
                noteRejection(time, if (planned == 0L && backup == 0L) "无待领取班次" else "不在已登记时段")
                return@locked ClaimOutcome(null, null, source, "不在已登记时段")
            }
            if (slotMs <= 0L || slotMinute < 0 || slotDate.isNullOrEmpty() || planFp.isNullOrEmpty()) {
                noteRejection(time, "缺少班次身份（旧版本登记）")
                dropUnusableRegistration()
                return@locked ClaimOutcome(null, null, source, "缺少班次身份")
            }
            if (slotDateOf(time) != slotDate || minuteOfDay(time) != slotMinute) {
                noteRejection(time, "送达时间与登记班次不符")
                return@locked ClaimOutcome(null, null, source, "送达时间与登记班次不符")
            }
            // Rejecting a delivery for *this* route must not touch any other route's token, and it
            // must not reschedule: the still-pending backup (or the host fallback) keeps its turn.
            if (source != null && source != ClaimSource.HOST) {
                val ownAt = if (source == ClaimSource.MAIN) planned else backup
                if (time != ownAt) {
                    noteRejection(time, "${source.extra} 触发与登记不符")
                    return@locked ClaimOutcome(null, null, source, "${source.extra} 触发与登记不符")
                }
                // This route's own freshness decides whether it may consume the slot. A primary
                // delivered past its window is refused here, leaving the slot for the backup.
                val age = System.currentTimeMillis() - time
                if (age < -EARLY_DELIVERY_TOLERANCE_MS) {
                    noteRejection(time, "早于允许窗口")
                    return@locked ClaimOutcome(null, null, source, "早于允许窗口")
                }
                if (age > DELIVERY_WINDOW) {
                    noteRejection(time, "晚于允许窗口")
                    return@locked ClaimOutcome(null, null, source, "晚于允许窗口")
                }
            }
            val routeBackup = source?.let { it == ClaimSource.BACKUP } ?: (time == backup && time != planned)
            if (callIdentity != null && callIdentity != alarmIdentity(slotMs, routeBackup)) {
                noteRejection(time, "闹钟身份与登记不符")
                return@locked ClaimOutcome(null, null, source, "闹钟身份与登记不符")
            }
            if (!enabled) {
                noteRejection(time, "自动打卡已关闭")
                return@locked ClaimOutcome(null, null, source, "自动打卡已关闭")
            }
            if (time < pauseUntil) {
                noteRejection(time, "处于暂停期")
                return@locked ClaimOutcome(null, null, source, "处于暂停期")
            }
            val plan = WeeklySchedule.snapshot(days, times)
            if (plan.fingerprint != planFp) {
                noteRejection(time, "排班已变更（$planFp → ${plan.fingerprint}）")
                dropUnusableRegistration()
                return@locked ClaimOutcome(null, null, source, "排班已变更")
            }
            val punch = WeeklySchedule.slotLabel(slotMinute, plan.normalized)
            if (punch == null) {
                noteRejection(time, "班次已从排班移除")
                dropUnusableRegistration()
                return@locked ClaimOutcome(null, null, source, "班次已从排班移除")
            }
            // Last line of defence for the user's weekday selection. The executor and the host
            // fallback never look at the weekday, so a trigger that survived an old schedule (or
            // was forged) must be refused here, before any credentials are consumed.
            if (!WeeklySchedule.slotAllowedOn(time, plan.days, plan.normalized)) {
                noteRejection(time, "当天不在所选星期内")
                return@locked ClaimOutcome(null, null, source, "当天不在所选星期内")
            }
            val now = System.currentTimeMillis()
            val early = now - time < -EARLY_DELIVERY_TOLERANCE_MS
            val late = now - time > DELIVERY_WINDOW
            if (early || late) {
                noteRejection(time, if (early) "早于允许窗口" else "晚于允许窗口")
                return@locked ClaimOutcome(null, null, source, if (early) "早于允许窗口" else "晚于允许窗口")
            }
            // Clear both slots on disk before allowing either launcher to start, so a duplicate
            // delivery (backup after a successful main, or a process restart) cannot claim again.
            if (!prefs.edit()
                    .remove("planned_at").remove("backup_at").putLong("last_claim_at", time).commit()
            ) {
                noteRejection(time, "领取状态写入失败")
                return@locked ClaimOutcome(null, null, source, "领取状态写入失败")
            }
            prefs.edit().remove(KEY_LAST_REJECT).commit()
            rescheduleLocked(maxOf(now, time + 1_000L))
            ClaimOutcome(time, punch, source, "已领取")
        }

    /**
     * The slot that would still be claimable right now, if any. Planning is never allowed to
     * overwrite such a slot: a newly registered alarm cannot replace a shift that is due.
     */
    fun dueSlot(now: Long): Long? = locked {
        if (!enabled) return@locked null
        // Only tokens that were really registered count. A leftover identity without a main or
        // backup timestamp cannot be delivered by anything, so it must not block re-planning.
        val candidates = listOf(
            prefs.getLong("planned_at", 0L),
            prefs.getLong("backup_at", 0L)
        )
        candidates.firstOrNull { slot ->
            slot > 0L && now - slot in -DELIVERY_WINDOW..DELIVERY_WINDOW && slot >= pauseUntil
        }
    }

    /** Which local alarms are currently registered (main, backup). */
    fun registeredRoutes(): Pair<Boolean, Boolean> = locked {
        val hasMain = prefs.getLong("planned_at", 0L) != 0L && existingAlarm(REQUEST_MAIN)
        val hasBackup = prefs.getLong("backup_at", 0L) != 0L && existingAlarm(REQUEST_BACKUP)
        hasMain to hasBackup
    }

    /** The slot the registered alarms belong to, 0 when nothing is registered. */
    fun registeredSlotAt(): Long = locked {
        if (prefs.getLong("planned_at", 0L) == 0L && prefs.getLong("backup_at", 0L) == 0L) 0L
        else prefs.getLong(KEY_SLOT_MS, 0L)
    }

    /** Host fallback is only meaningful while AutoDing still holds an unclaimed slot. */
    fun hostSlotAlive(now: Long): Boolean = dueSlot(now) != null

    fun slotFor(plannedAt: Long): Long {
        val stored = plannedAt + SLOT_MS
        return prefs.getLong(KEY_SLOT_MS, 0L).takeIf { it > 0L && it != stored } ?: stored
    }

    fun lastRejection(): String? = prefs.getString(KEY_LAST_REJECT, null)


    /**
     * Detects a slot whose alarm already fired but never reached the receiver, which is what
     * happens when the app process is frozen by the ROM at alarm time. Without this the morning
     * just passes silently with no log line at all.
     *
     * @return the missed slot time when one was reported.
     */
    fun reportMissedSlot(now: Long = System.currentTimeMillis()): Long? = locked {
        if (!enabled || now < pauseUntil) {
            prefs.edit().remove("missed_at").commit()
            return@locked null
        }
        recordMissedIfExpired(now)
        val missed = prefs.getLong("missed_at", 0L)
        if (missed <= 0L) return@locked null
        if (missed < pauseUntil || now - missed > STALE_SLOT_MS) {
            prefs.edit().remove("missed_at").commit()
            return@locked null
        }
        // Only report once per slot; the caller still reschedules afterwards.
        if (!prefs.edit().remove("missed_at").commit()) return@locked null
        missed
    }

    fun resolveSlotPunch(slotTime: Long): String? =
        WeeklySchedule.slotLabel(minuteOfDay(slotTime), WeeklySchedule.snapshot(days, times).normalized)

    fun punchLabelFor(slotTime: Long): String {

        // Recorded slots carry their own minute; a legacy timestamp without identity falls back
        // to the configured times, never to a neighbouring shift.
        val minute = prefs.getInt(KEY_SLOT_MINUTE, -1)
        val plan = WeeklySchedule.snapshot(days, times)
        val label = if (minute >= 0) WeeklySchedule.slotLabel(minute, plan.normalized) else null
        return label ?: WeeklySchedule.slotLabel(minuteOfDay(slotTime), plan.normalized) ?: "上班打卡"
    }

    fun armPendingRecovery(punch: String, now: Long = System.currentTimeMillis()): Boolean {
        if (!failureRestartFallback || !enabled || now < pauseUntil) return false
        val lastAt = prefs.getLong(KEY_LAST_RECOVERY_AT, 0L)
        if (now - lastAt in 0L until RECOVERY_COOLDOWN_MS) return false
        return prefs.edit()
            .putString(KEY_PENDING_RECOVERY_PUNCH, punch)
            .putLong(KEY_PENDING_RECOVERY_EXPIRES, now + RECOVERY_WINDOW_MS)
            .putLong(KEY_LAST_RECOVERY_AT, now)
            .commit()
    }

    fun consumePendingRecovery(now: Long = System.currentTimeMillis()): String? {
        val punch = prefs.getString(KEY_PENDING_RECOVERY_PUNCH, null)
        val expires = prefs.getLong(KEY_PENDING_RECOVERY_EXPIRES, 0L)
        if (punch == null && expires == 0L) return null
        clearPendingRecovery()
        if (punch.isNullOrBlank() || now > expires) return null
        if (!enabled || !failureRestartFallback || now < pauseUntil) return null
        return punch
    }

    fun clearPendingRecovery() {
        prefs.edit()
            .remove(KEY_PENDING_RECOVERY_PUNCH)
            .remove(KEY_PENDING_RECOVERY_EXPIRES)
            .commit()
    }

    private fun existingAlarm(requestCode: Int = REQUEST_MAIN): Boolean =
        PendingIntent.getBroadcast(
            context, requestCode, alarmIntent(),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        ) != null

    private fun alarmIntent() = Intent(context, AttendanceAlarmReceiver::class.java)
        .setAction(ACTION_ALARM)

    companion object {
        private const val TAG = "AttendanceScheduler"
        /** Reentrant state lock: one transition at a time across every entry point. */
        private val STATE_LOCK = Any()
        const val ACTION_ALARM = "com.hello.kitty.WEEKLY_ATTENDANCE_ALARM"
        const val ACTION_SYNC_SCHEDULE = "com.hello.kitty.SYNC_SCHEDULE"
        const val EXTRA_TIME = "scheduled_at"
        private const val EARLY_DELIVERY_TOLERANCE_MS = 15 * 1000L
        private const val DELIVERY_WINDOW = 5 * 60 * 1000L
        private const val STALE_SLOT_MS = 24 * 60 * 60 * 1000L
        private const val KEY_FAILURE_RESTART_FALLBACK = "failure_restart_fallback"
        private const val KEY_PENDING_RECOVERY_PUNCH = "pending_recovery_punch"
        private const val KEY_PENDING_RECOVERY_EXPIRES = "pending_recovery_expires"
        private const val KEY_LAST_RECOVERY_AT = "last_recovery_at"
        private const val RECOVERY_COOLDOWN_MS = 10 * 60 * 1000L
        private const val RECOVERY_WINDOW_MS = 90 * 1000L
        private const val BACKUP_DELAY_MS = 60 * 1000L
        private const val SLOT_MS = 60 * 1000L
        private const val KEY_SLOT_DATE = "slot_date"
        private const val KEY_SLOT_MINUTE = "slot_minute"
        private const val KEY_SLOT_MS = "slot_at"
        private const val KEY_PLAN_FINGERPRINT = "slot_plan_fingerprint"
        private const val KEY_LAST_REJECT = "last_reject"
        private const val KEY_ROUTE_STATE = "route_state"
        const val ROUTE_BOTH = "main+backup"
        const val ROUTE_MAIN = "main"
        const val ROUTE_BACKUP = "backup"
        const val ROUTE_NONE = "none"
        const val EXTRA_CALL = "call_identity"
        private const val REQUEST_MAIN = 0
        private const val REQUEST_BACKUP = 2
    }
}
