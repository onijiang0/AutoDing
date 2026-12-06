package com.hello.kitty.root

import android.app.KeyguardManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.notify.PushSettings
import com.hello.kitty.schedule.ExecutionLogStore
import com.hello.kitty.schedule.RunStage
import com.hello.kitty.schedule.RunStateStore
import com.hello.kitty.utils.Constant
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Accessibility-free punch engine: all coordinates come from the LSPosed module running
 * inside the DingTalk process (RootShell.queryModulePage) and every click is performed
 * with Root `input tap`. No accessibility service is involved.
 */
internal object RootPunchRunner {
    private const val TAG = "RootPunchRunner"
    private const val ROUND_TIMEOUT_MS = 60_000L
    private const val QUERY_INTERVAL_MS = 2_000L
    private const val HOME_RETRY_INTERVAL_MS = 7_000L
    private const val HOME_MAX_RETRIES = 3
    private const val MAX_SWIPE_UNLOCK = 3
    /** Bounded so an uncollapsible shade cannot make the unlock loop spin forever. */
    private const val MAX_COLLAPSE_TRIES = 2
    private const val POST_ENTRY_GRACE_MS = 4_000L
    private const val ENTRY_NO_NAV_FAIL_MS = 20_000L
    private const val PROXIMITY_SENSOR_KEY = "enable_screen_on_proximity_sensor"
    /**
     * Resume window and attempt cap live in RunStateStore so the two sides cannot drift apart;
     * these aliases keep the constants readable at the call site.
     */
    private val RESUME_WINDOW_MS: Long get() = RunStateStore.RESUME_WINDOW_MS
    private val MAX_ATTEMPTS_PER_SLOT: Int get() = RunStateStore.MAX_ATTEMPTS_PER_SLOT

    private val running = AtomicBoolean(false)

    val isRunning: Boolean
        get() = running.get()

    fun start(
        context: Context,
        punch: String?,
        slotAt: Long = 0L,
        enforceSchedule: Boolean = true,
        sourceLabel: String = "定时打卡",
        initialNote: String? = null,
        allowRestartFallback: Boolean = true,
        onComplete: ((succeeded: Boolean, log: String) -> Unit)? = null
    ): Boolean {
        val app = context.applicationContext
        if (!running.compareAndSet(false, true)) {
            notifyCaller(onComplete, false, "已有打卡任务正在运行")
            return false
        }
        val worker = Thread({
            val details = mutableListOf<String>()
            fun stamp(): String = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
            if (!initialNote.isNullOrBlank()) details += "[${stamp()}] $initialNote"
            var finished = false
            var restoreProximitySensor = false
            fun log(step: String) {
                details += "[${stamp()}] $step"
                Log.i(TAG, step)
            }
            fun finish(succeeded: Boolean, summary: String) {
                if (finished) return
                finished = true
                val detail = details.joinToString("\n")
                val logForCaller = if (detail.isBlank()) summary else "$detail\n$summary"
                try {
                    runCatching {
                        ExecutionLogStore.append(
                            app, sourceLabel, punch ?: "自动识别", succeeded, summary, logForCaller
                        )
                    }.onFailure { Log.e(TAG, "保存执行日志异常", it) }
                    // 推送到群机器人。异步执行且自带异常保护，不影响打卡结论。
                    runCatching {
                        PushSettings.notifyResult(
                            app, sourceLabel, punch ?: "自动识别", succeeded, summary, logForCaller
                        )
                    }.onFailure { Log.w(TAG, "推送打卡结果失败", it) }
                } finally {
                    if (slotAt > 0L) {
                        val phase = RunStateStore.find(app, slotAt)?.phase
                        // A tap that may already be on screen stays recorded as such; only a run
                        // that never sent anything collapses into a plain success/failure.
                        val terminal = when {
                            // Keep the most informative state when a tap may already be out.
                            RunStage.tapMaybeSent(phase) -> phase ?: RunStage.FAILED
                            succeeded -> RunStage.DONE
                            else -> RunStage.FAILED
                        }
                        RunStateStore.setPhase(app, slotAt, terminal, summary)
                    }
                    if (restoreProximitySensor) {
                        restoreProximitySensor = false
                        runCatching { RootShell.putGlobalSetting(PROXIMITY_SENSOR_KEY, "1") }
                            .onFailure { Log.w(TAG, "恢复防误触模式失败", it) }
                    }
                    runCatching { AttendanceRunService.stop(app) }
                        .onFailure { Log.w(TAG, "停止任务前台服务失败", it) }
                    running.set(false)
                    notifyCaller(onComplete, succeeded, logForCaller)
                }
            }
            fun fail(reason: String) = finish(false, reason)

            try {
                val scheduler = AttendanceScheduler(app)
                // A record left by a previous attempt decides whether this run may proceed.
                if (slotAt > 0L) {
                    val previous = RunStateStore.find(app, slotAt)
                    if (previous != null) {
                        val decision = RunStage.decide(
                            previous.phase, System.currentTimeMillis(), slotAt,
                            RESUME_WINDOW_MS, previous.attempts, MAX_ATTEMPTS_PER_SLOT
                        )
                        if (!decision.resume) {
                            fail(decision.reason)
                            return@Thread
                        }
                    }
                    if (!RunStateStore.begin(app, slotAt, punch ?: "自动识别", sourceLabel)) {
                        fail("无法写入执行阶段记录，为避免重复点击已停止")
                        return@Thread
                    }
                }
                fun paused(): Boolean = enforceSchedule &&
                    (!scheduler.enabled || scheduler.pauseUntil > System.currentTimeMillis())
                val pausedReason = "总开关已关闭或处于请假暂停期，停止执行"

                if (paused()) {
                    fail(pausedReason)
                    return@Thread
                }
                if (!RootShell.isRootAvailable()) {
                    fail("Root 不可用：请在 Root 管理器中授予「上班帮手」Root 权限")
                    return@Thread
                }
                if (AttendanceRunService.keepAlive(app)) {
                    log("打卡前台服务已启动，等待钉钉坐标回复")
                } else {
                    log("前台服务未启动；继续尝试完整 Root 读取模块缓存或接收广播")
                }
                // Temporarily disable MIUI pocket/proximity guard before waking the screen;
                // otherwise face-down phones pop ScreenOnProximitySensorGuide and eat all touch input.
                if (RootShell.getGlobalSetting(PROXIMITY_SENSOR_KEY) == "1") {
                    if (RootShell.putGlobalSetting(PROXIMITY_SENSOR_KEY, "0")) {
                        restoreProximitySensor = true
                        log("已临时关闭防误触模式（任务结束后自动恢复）")
                    }
                }
                log("Root 可用，唤醒屏幕")
                RootShell.wakeScreen()
                Thread.sleep(500L)

                val keyguard = app.getSystemService(KeyguardManager::class.java)
                if (keyguard != null && keyguard.isKeyguardLocked) {
                    if (keyguard.isKeyguardSecure) {
                        fail("设备处于密码锁屏，无法自动解锁，打卡终止")
                        return@Thread
                    }
                    log("检测到无密码锁屏，优先通过 wm dismiss-keyguard 解锁")
                    val dismissed = RootShell.dismissKeyguard()
                    log("wm dismiss-keyguard(${if (dismissed) "已发送" else "失败"})")
                    Thread.sleep(800L)
                    var unlocked = !keyguard.isKeyguardLocked
                    var lastFocus = ""
                    if (!unlocked) {
                        // A pulled-down notification shade swallows every upward swipe, so the
                        // blind three-swipe loop used to fail with the focus still on
                        // NotificationShade. Collapse the shade first, then swipe.
                        val dm = app.resources.displayMetrics
                        val cx = (dm.widthPixels / 2).coerceAtLeast(100)
                        val startY = (dm.heightPixels * 3 / 4).coerceAtLeast(400)
                        val endY = (dm.heightPixels / 5).coerceAtLeast(100)
                        var attempt = 0
                        var collapseTries = 0
                        while (!unlocked && attempt < MAX_SWIPE_UNLOCK) {
                            attempt++
                            lastFocus = RootShell.currentFocus()
                            when (UnlockStrategy.actionFor(attempt, MAX_SWIPE_UNLOCK, lastFocus)) {
                                UnlockStrategy.Action.COLLAPSE_SHADE -> {
                                    // Bounded separately: if the shade cannot be collapsed, keep
                                    // counting this against the swipe budget instead of looping.
                                    if (collapseTries < MAX_COLLAPSE_TRIES) {
                                        collapseTries++
                                        log("焦点在通知栏($lastFocus)，先收起通知栏(第 $collapseTries 次)")
                                        RootShell.collapseStatusBar()
                                        Thread.sleep(400L)
                                        attempt--
                                        continue
                                    }
                                    log("通知栏无法收起，继续尝试上滑")
                                    RootShell.swipe(cx, startY, cx, endY, 300)
                                }
                                UnlockStrategy.Action.SWIPE -> {
                                    if (UnlockStrategy.isProximityGuide(lastFocus)) {
                                        log("检测到防误触遮罩($lastFocus)，改用上滑兜底")
                                    }
                                    val swiped = RootShell.swipe(cx, startY, cx, endY, 300)
                                    log("第 $attempt 次上滑解锁(${if (swiped) "已发送" else "失败"})")
                                }
                                UnlockStrategy.Action.DISMISS_KEYGUARD -> {
                                    val sent = RootShell.dismissKeyguard()
                                    log("第 $attempt 次 dismiss-keyguard(${if (sent) "已发送" else "失败"})")
                                }
                                UnlockStrategy.Action.GIVE_UP -> Unit
                            }
                            Thread.sleep(1_500L)
                            unlocked = !keyguard.isKeyguardLocked
                        }
                    }
                    if (!unlocked) {
                        val focus = lastFocus.ifBlank { RootShell.currentFocus() }
                        fail("无密码锁屏解锁失败${UnlockStrategy.failureHint(focus)}，打卡终止")
                        return@Thread
                    }
                }

                val rounds = if (allowRestartFallback && scheduler.failureRestartFallback) 2 else 1
                log("计划共 $rounds 轮，目标：${punch ?: "自动识别"}")
                var lastReason = "未知原因"
                var tapIssued = false

                for (round in 1..rounds) {
                    if (finished) return@Thread
                    // Re-read the persisted phase before every force-stop: the in-memory flag is
                    // not enough if a previous attempt (or another thread) already sent a tap.
                    val persisted = if (slotAt > 0L) RunStateStore.find(app, slotAt)?.phase else null
                    if (tapIssued || RunStage.tapMaybeSent(persisted)) {
                        fail("已发送过点击，本任务不再强停钉钉或跨轮重跑；请本人检查当前页面")
                        return@Thread
                    }
                    if (paused()) {
                        fail(pausedReason)
                        return@Thread
                    }
                    log("第 $round/$rounds 轮：强停钉钉并重新打开首页")
                    if (!RootShell.forceStop()) {
                        lastReason = "强停钉钉失败，无法确认旧页面状态，本轮停止"
                        log(lastReason)
                        break
                    }
                    Thread.sleep(1_200L)

                    val launch = RootShell.openHome(UUID.randomUUID())
                    if (!launch.ok) {
                        lastReason = "打开钉钉首页失败：${launch.output.ifBlank { "退出码 ${launch.exitCode}" }}"
                        log(lastReason)
                        continue
                    }
                    log("已打开钉钉首页，等待模块坐标")
                    AttendanceRunService.updateProgress(app, "已打开钉钉首页，等待打卡入口坐标")

                    var entryClicks = 0
                    var lastEntryAt = 0L
                    var homeRetries = 0
                    var lastHomeRetryAt = 0L
                    var lastQueryAt = 0L
                    var lastObscuredLogAt = 0L
                    val deadline = SystemClock.elapsedRealtime() + ROUND_TIMEOUT_MS

                    while (!finished && SystemClock.elapsedRealtime() < deadline) {
                        if (paused()) {
                            fail(pausedReason)
                            return@Thread
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastQueryAt < QUERY_INTERVAL_MS) {
                            Thread.sleep(300L)
                            continue
                        }
                        lastQueryAt = now

                        // Fast-fail if the single entry tap mis-navigated into another app
                        // (for instance a heads-up notification) or got stuck on home.
                        if (entryClicks > 0 && now - lastEntryAt >= POST_ENTRY_GRACE_MS) {
                            val currentTop = RootShell.topActivity()
                            if (currentTop.isNotBlank() &&
                                !currentTop.contains(Constant.DINGDING) &&
                                !currentTop.contains(app.packageName)
                            ) {
                                fail("入口点击后前台已切至其他应用($currentTop)，疑似误触顶部横幅通知；已停止等待，请本人查看钉钉")
                                return@Thread
                            }
                        }

                        val page = RootShell.queryModulePage(app)
                        val web = page?.optJSONObject("web")
                        val entry = page?.optJSONObject("entry")
                        val pageActivity = page?.optString("activity").orEmpty()

                        if (web != null && CircleTapGate.ready(
                                entryClicks, lastEntryAt, SystemClock.elapsedRealtime()
                            )) {
                            val x = web.optInt("x")
                            val y = web.optInt("y")
                            val text = web.optString("text")
                            val top = RootShell.topActivity()
                            val metrics = app.resources.displayMetrics
                            if (!PunchTargetGuard.circle(
                                    pageActivity, top, text, punch,
                                    x, y, web.optInt("l"), web.optInt("t"),
                                    web.optInt("r"), web.optInt("b"),
                                    metrics.widthPixels, metrics.heightPixels
                                )) {
                                log("圆区坐标不符合页面或前台校验，停止点击")
                                fail("圆区目标无法安全确认，请本人查看钉钉；本任务不再强停或重试")
                                return@Thread
                            }
                            val obscured = PunchTargetGuard.obscuredBy(
                                RootShell.windowDump(), RootShell.currentFocus(),
                                PunchTargetGuard.ATTENDANCE, x, y
                            )
                            if (obscured != null) {
                                if (obscured.contains("NotificationShade") || obscured.contains("StatusBar")) {
                                    RootShell.collapseStatusBar()
                                }
                                if (now - lastObscuredLogAt >= 4_000L) {
                                    lastObscuredLogAt = now
                                    log("圆区上方存在遮挡窗口($obscured)，暂缓点击等待让出")
                                    AttendanceRunService.updateProgress(app, "等待遮挡窗口让出后点击圆区")
                                }
                                continue
                            }
                            // input tap may be delivered even when the shell command times out.
                            // Record the phase first: if the write fails we must not tap, because a
                            // later restart would have no way to know the tap might already be out.
                            // Re-check the switch right before the tap: the user may have turned
                            // it off during the (up to several seconds) validation above.
                            if (paused()) {
                                fail(pausedReason)
                                return@Thread
                            }
                            if (slotAt > 0L &&
                                !RunStateStore.setPhase(app, slotAt, RunStage.CIRCLE_CLICKING, "圆区 $x,$y")
                            ) {
                                fail("无法记录圆区点击阶段，为避免重复点击已停止")
                                return@Thread
                            }
                            tapIssued = true
                            val tapped = RootShell.tap(x, y)
                            if (slotAt > 0L) {
                                RunStateStore.setPhase(
                                    app,
                                    slotAt,
                                    if (tapped) RunStage.CIRCLE_SENT else RunStage.CIRCLE_CLICKING,
                                    if (tapped) "圆区点击已发送" else "圆区点击命令失败或超时，结果未知"
                                )
                            }
                            if (tapped) {
                                finish(true, "已发送一次圆区点击($x,$y,$text)；考勤及人脸/位置验证结果待本人确认")
                            } else {
                                fail("圆区点击命令失败或超时，是否已点中未知；不再点击，请本人检查钉钉")
                            }
                            return@Thread
                        }
                        if (entryClicks == 0 && entry != null && pageActivity == PunchTargetGuard.HOME) {
                            val x = entry.optInt("x")
                            val y = entry.optInt("y")
                            val text = entry.optString("text")
                            val top = RootShell.topActivity()
                            val metrics = app.resources.displayMetrics
                            if (!PunchTargetGuard.entry(
                                    pageActivity, top, text, entry.optString("viewId"),
                                    x, y, metrics.widthPixels, metrics.heightPixels
                                )) {
                                log("首页入口坐标不符合页面或前台校验，继续等待")
                                continue
                            }
                            val obscured = PunchTargetGuard.obscuredBy(
                                RootShell.windowDump(), RootShell.currentFocus(),
                                PunchTargetGuard.HOME, x, y
                            )
                            if (obscured != null) {
                                if (obscured.contains("NotificationShade") || obscured.contains("StatusBar")) {
                                    RootShell.collapseStatusBar()
                                }
                                if (now - lastObscuredLogAt >= 4_000L) {
                                    lastObscuredLogAt = now
                                    log("入口上方存在遮挡窗口($obscured)，暂缓点击等待让出")
                                    AttendanceRunService.updateProgress(app, "顶部有通知或浮窗遮挡，等待让出")
                                }
                                continue
                            }
                            if (paused()) {
                                fail(pausedReason)
                                return@Thread
                            }
                            if (slotAt > 0L &&
                                !RunStateStore.setPhase(app, slotAt, RunStage.ENTRY_CLICKING, "入口 $x,$y")
                            ) {
                                fail("无法记录入口点击阶段，为避免重复点击已停止")
                                return@Thread
                            }
                            tapIssued = true
                            val entryTapped = RootShell.tap(x, y)
                            if (slotAt > 0L) {
                                RunStateStore.setPhase(
                                    app,
                                    slotAt,
                                    if (entryTapped) RunStage.ENTRY_SENT else RunStage.ENTRY_CLICKING,
                                    if (entryTapped) "入口点击已发送" else "入口点击命令失败或超时，结果未知"
                                )
                            }
                            if (entryTapped) {
                                entryClicks++
                                lastEntryAt = SystemClock.elapsedRealtime()
                                log("已点击打卡入口($x,$y,$text)，第 $entryClicks 次")
                                AttendanceRunService.updateProgress(app, "已点打卡入口，等待进入考勤页")
                            } else {
                                fail("入口点击命令失败或超时，是否已点中未知；不再重试或强停")
                                return@Thread
                            }
                            continue
                        }
                        if (entryClicks > 0 && web == null &&
                            pageActivity == PunchTargetGuard.HOME &&
                            now - lastEntryAt >= ENTRY_NO_NAV_FAIL_MS
                        ) {
                            fail("已发送入口点击，但 20 秒内仍停留在钉钉首页（可能被弹窗挡住或未响应），已提前停止，请本人查看钉钉")
                            return@Thread
                        }
                        // Neither coordinate available: reopen home when DingTalk left the foreground.
                        if (!tapIssued && now - lastHomeRetryAt >= HOME_RETRY_INTERVAL_MS && homeRetries < HOME_MAX_RETRIES) {
                            lastHomeRetryAt = now
                            val top = RootShell.topActivity()
                            if (top.isNotBlank() && !top.contains(Constant.DINGDING)) {
                                homeRetries++
                                log("钉钉不在前台($top)，重新打开首页(第 $homeRetries 次)")
                                val relaunch = RootShell.openHome(UUID.randomUUID())
                                if (!relaunch.ok) {
                                    log("重新打开首页失败：${relaunch.output.ifBlank { "退出码 ${relaunch.exitCode}" }}")
                                }
                            }
                        }
                        Thread.sleep(300L)
                    }
                    if (finished) return@Thread
                    lastReason = if (tapIssued) {
                        "入口已发送点击，但 60 秒内未取得安全可用的圆区坐标；不再强停或重试，请本人查看钉钉"
                    } else {
                        "60 秒内未发现安全可用的入口坐标，本轮没有点击"
                    }
                    log(lastReason)
                    if (tapIssued) {
                        fail(lastReason)
                        return@Thread
                    }
                }
                fail("共 $rounds 轮尝试均未完成：$lastReason")
            } catch (error: Throwable) {
                // Catch Throwable, not just Exception: an Error would otherwise skip finish() and
                // leave enable_screen_on_proximity_sensor at 0 permanently.
                Log.e(TAG, "自动打卡异常", error)
                fail("自动打卡异常：${error.message ?: error.javaClass.simpleName}")
            }
        }, "kitty-root-attendance").apply { isDaemon = false }
        // A failed start() would leave `running` set forever, blocking every later shift.
        return try {
            worker.start()
            true
        } catch (error: Throwable) {
            running.set(false)
            notifyCaller(onComplete, false, "无法创建打卡线程：${error.message ?: error.javaClass.simpleName}")
            false
        }
    }

    private fun notifyCaller(
        callback: ((succeeded: Boolean, log: String) -> Unit)?,
        succeeded: Boolean,
        log: String
    ) {
        try {
            callback?.invoke(succeeded, log)
        } catch (error: Exception) {
            Log.e(TAG, "交付打卡结果异常", error)
        }
    }
}
