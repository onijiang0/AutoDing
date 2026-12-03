package com.hello.kitty.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityWindowInfo
import android.view.accessibility.AccessibilityNodeInfo
import cn.vove7.andro_accessibility_api.AccessibilityApi
import cn.vove7.auto.core.AppScope
import com.blankj.utilcode.util.TimeUtils
import com.hello.kitty.actions.AttendanceClickFlow
import com.hello.kitty.actions.AttendanceDecision
import com.hello.kitty.actions.UiBox
import com.hello.kitty.actions.UiNodeSnapshot
import com.hello.kitty.schedule.AttendanceFailureNotification
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.root.RootShell
import com.hello.kitty.schedule.DingTalkLauncher
import com.hello.kitty.schedule.ExecutionLogStore
import com.hello.kitty.schedule.ServiceRestartFallback
import com.hello.kitty.ui.WakeUnlockActivity
import com.hello.kitty.utils.Constant

class BaseAccessibilityService : AccessibilityApi() {

    override val enableListenPageUpdate: Boolean
        get() = true

    companion object {
        internal var connected: BaseAccessibilityService? = null
            private set
        internal val isPunchActive: Boolean
            get() = connected?.pending != null
        private const val TAG = "BaseAccessibilityService"
        private const val WEB_CONTAINER_ID = "${Constant.DINGDING}:id/h5_pc_container"
        private const val LOADING_VIEW_ID = "${Constant.DINGDING}:id/h5_loading_view"
        private const val PROGRESS_VIEW_ID = "${Constant.DINGDING}:id/h5_pb_progress"
        private const val MAX_CACHE_RECOVERIES = 3
        private const val CACHE_RECOVERY_INTERVAL_MS = 3_000L
        private const val MAX_SWIPE_UNLOCK_ATTEMPTS = 3
    }

    override fun onCreate() {
        baseService = this
        super.onCreate()
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = this
        AttendanceFailureNotification.ensureChannel(applicationContext)
        val scheduler = AttendanceScheduler(applicationContext)
        scheduler.refresh()
        val recoveryPunch = scheduler.consumePendingRecovery()
        if (recoveryPunch != null) {
            Log.i(TAG, "检测到失败兜底重绑完成，2.5 秒后补跑一次：$recoveryPunch")
            acquireRunWakeLock(20_000L)
            handler.postDelayed({ launchRecoveryPunch(recoveryPunch) }, 2_500L)
        }
    }

    private fun launchRecoveryPunch(punch: String) {
        if (connected !== this) return
        val scheduler = AttendanceScheduler(applicationContext)
        if (!scheduler.enabled || scheduler.pauseUntil > System.currentTimeMillis()) return
        acquireRunWakeLock(60_000L)
        // Same reason as AttendanceAlarmReceiver: a background activity launch is silently
        // blocked on Android 12+, so go straight to the Root engine that can wake the screen.
        com.hello.kitty.root.RootPunchRunner.start(
            context = applicationContext,
            punch = punch,
            enforceSchedule = true,
            sourceLabel = "定时打卡(重启兜底)",
            initialNote = "Root 直连模式",
            allowRestartFallback = false
        )
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var activeWakeLock: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private fun acquireRunWakeLock(durationMs: Long) {
        releaseRunWakeLock()
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val lock = pm.newWakeLock(
                PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "kitty:auto_punch_run"
            )
            lock.setReferenceCounted(false)
            lock.acquire(durationMs + 5_000L)
            activeWakeLock = lock
        }
    }

    private fun releaseRunWakeLock() {
        runCatching {
            activeWakeLock?.takeIf { it.isHeld }?.release()
        }
        activeWakeLock = null
    }

    internal fun startScheduledPunch(
        punch: String?,
        enforceSchedule: Boolean = true,
        timeoutMs: Long = 60_000L,
        sourceLabel: String = "定时打卡",
        initialNote: String? = null,
        allowRestartFallback: Boolean = false,
        onComplete: ((succeeded: Boolean, log: String) -> Unit)? = null
    ) {
        pending?.let(handler::removeCallbacks)
        acquireRunWakeLock(timeoutMs)

        val flow = AttendanceClickFlow(punch)
        val scheduler = AttendanceScheduler(this)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        val keyguard = getSystemService(KeyguardManager::class.java)
        val logBuilder = StringBuilder()
        var lastWaitReason = ""
        var swipeUnlockAttempts = 0
        var lastUnlockSwipeAtMs = 0L
        var relaunchedAfterUnlock = false
        var sawLockedKeyguard = false
        var waitingDingTalkSinceMs = 0L
        var relaunchRetries = 0
        var lastRelaunchAtMs = 0L
        var pendingPostHomeMode: String? = null

        var cacheRecoveries = 0
        var nextCacheRecoveryAt = SystemClock.elapsedRealtime() + CACHE_RECOVERY_INTERVAL_MS
        var timeoutReason = "超时未获取钉钉窗口"
        var blockedBySecureLock = false
        var submittedWallAtMs = 0L
        var modulePoint: UiBox? = null
        var modulePointAtMs = 0L
        var moduleQueryAtMs = 0L

        fun record(msg: String) {
            Log.i(TAG, msg)
            logBuilder.append(msg).append(" ----- ").append(TimeUtils.getNowString()).append('\n')
        }

        fun recoverCache(now: Long, cause: String): Boolean {
            if (flow.didSubmit() || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                cacheRecoveries >= MAX_CACHE_RECOVERIES || now < nextCacheRecoveryAt
            ) return false
            cacheRecoveries++
            nextCacheRecoveryAt = now + CACHE_RECOVERY_INTERVAL_MS
            val primary = runCatching { clearCache() }.getOrNull()
            val gesture = runCatching { GestureService.connected?.clearCache() }.getOrNull()
            record("第 $cacheRecoveries 次刷新无障碍缓存（$cause，base=$primary，gesture=$gesture，${describeVisibleWindows()}）")
            return true
        }

        fun finish(succeeded: Boolean, reason: String) {
            pending = null
            releaseRunWakeLock()
            record(reason)
            val fullLog = logBuilder.toString()
            ExecutionLogStore.append(
                context = applicationContext,
                source = sourceLabel,
                target = punch ?: "自动识别",
                succeeded = succeeded,
                summary = reason,
                detail = fullLog
            )
            onComplete?.invoke(succeeded, fullLog)
        }

        record("开始执行自动打卡流程，目标：${punch ?: "自动识别上下班打卡"}${if (!initialNote.isNullOrBlank()) "（$initialNote）" else ""}")

        val task = object : Runnable {
            override fun run() {
                if (enforceSchedule && (!scheduler.enabled || scheduler.pauseUntil > System.currentTimeMillis())) {
                    finish(false, "总开关已关闭或处于请假暂停期，停止执行")
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now >= deadline) {
                    if (flow.didSubmit()) {
                        finish(false, "已点击打卡按钮，超时未确认页面结果")
                        return
                    }
                    val targetPunch = punch ?: "上班打卡"
                    val armedRestart = allowRestartFallback &&
                        !blockedBySecureLock &&
                        ServiceRestartFallback.arm(applicationContext, targetPunch)
                    val reason = if (armedRestart) {
                        "$timeoutReason，已请求清理钉钉并重启服务补跑一次"
                    } else {
                        timeoutReason
                    }
                    finish(false, reason)
                    if (armedRestart) {
                        ServiceRestartFallback.emitRestartSignal(targetPunch, "pre_submit_timeout")
                        acquireRunWakeLock(16_000L)
                        handler.postDelayed({
                            val localFallback = AttendanceScheduler(applicationContext).consumePendingRecovery()
                            if (localFallback != null) {
                                Log.w(TAG, "未检测到外部重绑重启，执行本地兜底补跑：$localFallback")
                                launchRecoveryPunch(localFallback)
                            } else {
                                releaseRunWakeLock()
                            }
                        }, 12_000L)
                    }
                    return
                }

                var delay = 800L
                try {
                    if (flow.didSubmit()) {
                        blockedBySecureLock = false
                        if (submittedWallAtMs > 0L &&
                            NotificationMonitorService.lastPunchNoticeAtMs >= submittedWallAtMs
                        ) {
                            finish(
                                true,
                                "已点击打卡，收到钉钉打卡成功通知（${NotificationMonitorService.lastPunchNoticeText}）"
                            )
                            return
                        }
                        val resultRoot = if (keyguard.isKeyguardLocked) null else findDingTalkRoot()
                        val result = if (resultRoot == null) {
                            if (lastWaitReason != "等待提交结果窗口") {
                                lastWaitReason = "等待提交结果窗口"
                                record("已提交，等待钉钉结果窗口（${describeVisibleWindows()}）")
                            }
                            AttendanceDecision.Done(false, "已点击打卡，未获取到前台结果窗口")
                        } else {
                            val snapshot = captureSnapshot(resultRoot)
                            flow.decide(snapshot.nodes, snapshot.webBounds, snapshot.isLoading, now)
                        }
                        if (result is AttendanceDecision.Done) {
                            finish(result.succeeded, result.reason)
                            return
                        }
                    } else if (keyguard.isKeyguardLocked) {
                        blockedBySecureLock = keyguard.isKeyguardSecure
                        timeoutReason = "超时未解锁屏幕"
                        sawLockedKeyguard = true
                        if (!keyguard.isKeyguardSecure &&
                            swipeUnlockAttempts < MAX_SWIPE_UNLOCK_ATTEMPTS &&
                            now - lastUnlockSwipeAtMs >= 1600L
                        ) {
                            swipeUnlockAttempts++
                            lastUnlockSwipeAtMs = now
                            val dm = resources.displayMetrics
                            val x = dm.widthPixels / 2
                            val startY = (dm.heightPixels * 0.82f).toInt()
                            val endY = (dm.heightPixels * 0.22f).toInt()
                            val swiped = dispatchSwipe(x, startY, x, endY, 350L)
                            record("检测到无密码锁屏，执行第 ${swipeUnlockAttempts} 次上滑解锁(${if (swiped) "已发送" else "失败"})")
                            delay = 1400L
                        } else if (lastWaitReason != "等待解锁屏幕") {
                            lastWaitReason = "等待解锁屏幕"
                            record(if (keyguard.isKeyguardSecure) "检测到密码锁屏，等待手动解锁" else "等待解锁屏幕")
                        }
                    } else if (pendingPostHomeMode != null) {
                        val relaunchMode = pendingPostHomeMode
                        pendingPostHomeMode = null
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            runCatching { clearCache() }
                            runCatching { GestureService.connected?.clearCache() }
                        }
                        lastRelaunchAtMs = now
                        val mode = if (relaunchMode == "deeplink") {
                            DingTalkLauncher.launchDeepLink(this@BaseAccessibilityService)
                        } else {
                            DingTalkLauncher.launchAttendance(this@BaseAccessibilityService)
                        }
                        record("切回桌面后重新拉起钉钉（$mode）")
                        delay = 2500L
                    } else {
                        blockedBySecureLock = false
                        val root = findDingTalkRoot()
                        if (root == null) {
                            val foreground = rootInActiveWindow?.packageName?.toString()
                            if (foreground == Constant.DINGDING || foreground == "android" ||
                                foreground?.startsWith("com.android.systemui") == true ||
                                foreground?.contains("permissioncontroller") == true ||
                                foreground?.contains("biometric") == true || flow.hasClickedEntry()) {
                                finish(false, "当前窗口无法确认可安全操作，请本人检查钉钉或系统验证界面")
                                return
                            }
                            val diag = describeVisibleWindows()
                            timeoutReason = if (diag.hasReadableRoot) {
                                "超时未找到钉钉窗口（$diag）"
                            } else {
                                "超时未读取到无障碍窗口根节点（$diag）"
                            }
                            recoverCache(now, "钉钉窗口不可读")
                            if (waitingDingTalkSinceMs == 0L) waitingDingTalkSinceMs = now
                            if (sawLockedKeyguard && !relaunchedAfterUnlock) {
                                relaunchedAfterUnlock = true
                                lastRelaunchAtMs = now
                                val mode = DingTalkLauncher.launchAttendance(this@BaseAccessibilityService)
                                record("解锁完成，重新拉起钉钉（$mode）")
                                delay = 2000L
                            } else if (relaunchRetries < 3 &&
                                now - waitingDingTalkSinceMs >= 6_000L &&
                                now - lastRelaunchAtMs >= 8_000L
                            ) {
                                relaunchRetries++
                                lastRelaunchAtMs = now
                                when (relaunchRetries) {
                                    1 -> {
                                        val mode = DingTalkLauncher.launchAttendance(this@BaseAccessibilityService)
                                        record("长时间未获取到钉钉前台窗口，第 1 次重试拉起（$mode）")
                                        delay = 2500L
                                    }
                                    2 -> {
                                        val wentHome = performGlobalAction(GLOBAL_ACTION_HOME)
                                        pendingPostHomeMode = "home"
                                        record("长时间未获取到钉钉前台窗口，第 2 次恢复：切回桌面($wentHome)后重拉钉钉首页")
                                        delay = 1200L
                                    }
                                    else -> {
                                        val wentHome = performGlobalAction(GLOBAL_ACTION_HOME)
                                        pendingPostHomeMode = "deeplink"
                                        record("长时间未获取到钉钉前台窗口，第 3 次恢复：切回桌面($wentHome)后尝试考勤深链")
                                        delay = 1200L
                                    }
                                }
                            } else {
                                val waitMsg = "等待钉钉进入前台（$diag）"
                                if (lastWaitReason != waitMsg) {
                                    lastWaitReason = waitMsg
                                    record(waitMsg)
                                }
                            }
                        } else {
                            waitingDingTalkSinceMs = 0L
                            val snapshot = captureSnapshot(root)
                            val emptyTree = snapshot.nodes.none { it.label.isNotBlank() }
                            val emptyWeb = snapshot.webBounds != null && snapshot.nodes.none {
                                it.inWebContainer && it.label.isNotBlank()
                            }
                            timeoutReason = when {
                                emptyWeb -> "超时未读取到考勤网页文本"
                                emptyTree -> "超时未读取到钉钉界面文本"
                                else -> "超时未找到可执行的打卡按钮"
                            }
                            val refreshed = (emptyTree || emptyWeb) &&
                                recoverCache(now, "钉钉节点缺少可读文本，节点数=${snapshot.nodes.size}")
                            if (refreshed || (emptyTree && snapshot.webBounds == null)) {
                                handler.postDelayed(this, delay)
                                return
                            }
                            // Ask the in-process module for the exact punch-circle rect on the opaque page.
                            if (!flow.didSubmit() && flow.hasClickedEntry() && emptyWeb &&
                                now - moduleQueryAtMs >= 2_500L
                            ) {
                                moduleQueryAtMs = now
                                Thread {
                                    // queryModulePage returns the whole payload; only the
                                    // legacy accessibility flow needs the web circle rect.
                                    val json = RootShell.queryModulePage()?.optJSONObject("web")
                                    if (json != null) {
                                        modulePoint = UiBox(json.optInt("l"), json.optInt("t"), json.optInt("r"), json.optInt("b"))
                                        modulePointAtMs = SystemClock.elapsedRealtime()
                                        Log.i(TAG, "模块返回考勤圆区：$json")
                                    }
                                }.start()
                            }
                            when (val decision = flow.decide(snapshot.nodes, snapshot.webBounds, snapshot.isLoading, now)) {
                                is AttendanceDecision.Done -> {
                                    finish(decision.succeeded, decision.reason)
                                    return
                                }
                                is AttendanceDecision.Wait -> {
                                    timeoutReason += "（${decision.reason}）"
                                    if (decision.reason != lastWaitReason) {
                                        lastWaitReason = decision.reason
                                        record(decision.reason)
                                    }
                                }
                                is AttendanceDecision.ClickNav -> {
                                    lastWaitReason = ""
                                    val clicked = clickNodeOrTap(root, decision.node) {
                                        if (pending !== this) return@clickNodeOrTap
                                        flow.markNavClicked(decision.label)
                                        record("已点击入口：${decision.label}")
                                    }
                                    if (clicked) delay = 2000L
                                }
                                is AttendanceDecision.ScrollDown -> {
                                    lastWaitReason = ""
                                    val dm = resources.displayMetrics
                                    val x = dm.widthPixels / 2
                                    val swiped = dispatchSwipe(
                                        x,
                                        (dm.heightPixels * 0.72f).toInt(),
                                        x,
                                        (dm.heightPixels * 0.28f).toInt(),
                                        380L
                                    )
                                    flow.markScrolled()
                                    record("${decision.reason}(${if (swiped) "已滑动" else "滑动失败"})")
                                    delay = 1600L
                                }
                                is AttendanceDecision.NavigateBack -> {
                                    lastWaitReason = ""
                                    val backed = performGlobalAction(GLOBAL_ACTION_BACK)
                                    flow.markBacked()
                                    record("${decision.reason}(${if (backed) "已返回" else "返回失败"})")
                                    delay = 1600L
                                }
                                is AttendanceDecision.TapPoint -> {
                                    lastWaitReason = ""
                                    var tapX = decision.x
                                    var tapY = decision.y
                                    val point = modulePoint
                                    if (decision.label == "考勤页圆区" && point != null && point.isValid &&
                                        now - modulePointAtMs <= 20_000L &&
                                        snapshot.webBounds != null &&
                                        point.centerY >= snapshot.webBounds.top &&
                                        point.centerY <= snapshot.webBounds.bottom
                                    ) {
                                        tapX = point.centerX
                                        tapY = point.centerY
                                        record("使用模块定位的圆区坐标：($tapX, $tapY)")
                                    }
                                    val active = findDingTalkRoot()
                                    if (active != null && active.windowId == root.windowId) {
                                        val fresh = captureSnapshot(active)
                                        if (flow.decide(fresh.nodes, fresh.webBounds, fresh.isLoading, now) == decision &&
                                            isPointUnobscured(active, tapX, tapY)) {
                                            submittedWallAtMs = System.currentTimeMillis()
                                            flow.markSubmitted()
                                            if (!dispatchTap(tapX, tapY)) {
                                                finish(false, "打卡手势未受理，结束本次任务")
                                                return
                                            }
                                            record("已点击打卡按钮：${decision.label} ($tapX, $tapY)")
                                            delay = 3500L
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (error: IllegalStateException) {
                    if (flow.didSubmit()) {
                        finish(false, "提交或确认时页面已切换，无法确认结果")
                        return
                    }
                    Log.d(TAG, "页面切换中，稍后重试")
                }
                handler.postDelayed(this, delay)
            }
        }
        pending = task
        handler.postDelayed(task, 900L)
    }

    private fun findDingTalkRoot(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName != Constant.DINGDING) return null
        val window = root.window ?: return null
        if (!window.isActive || !window.isFocused || window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
        return root
    }

    private fun isPointUnobscured(root: AccessibilityNodeInfo, x: Int, y: Int): Boolean {
        val active = findDingTalkRoot() ?: return false
        if (active.windowId != root.windowId) return false
        val visible = windows.orEmpty()
        val current = visible.firstOrNull { it.id == active.windowId } ?: return false
        val bounds = Rect()
        current.getBoundsInScreen(bounds)
        if (!bounds.contains(x, y)) return false
        return visible.none { window ->
            window.layer > current.layer && run {
                window.getBoundsInScreen(bounds)
                bounds.contains(x, y)
            }
        }
    }

    private data class WindowDiagnostic(val hasReadableRoot: Boolean, val detail: String) {
        override fun toString() = detail
    }

    private fun describeVisibleWindows(): WindowDiagnostic {
        var hasReadableRoot = false
        fun describe(service: AccessibilityService): String {
            val active = runCatching { service.rootInActiveWindow }.getOrNull()
            if (active != null) hasReadableRoot = true
            val visible = runCatching {
                service.windows.orEmpty().take(8).joinToString { window ->
                    val root = window.root
                    if (root != null) hasReadableRoot = true
                    "${window.id}/${window.type}/${root?.packageName ?: "null"}"
                }
            }.getOrDefault("unavailable")
            return "active=${active?.packageName}, windows=[$visible]"
        }
        val primary = describe(this)
        val gesture = GestureService.connected?.let(::describe) ?: "disconnected"
        return WindowDiagnostic(hasReadableRoot, "base={$primary}, gesture={$gesture}")
    }

    private data class TreeSnapshot(
        val nodes: List<UiNodeSnapshot>,
        val webBounds: UiBox?,
        val isLoading: Boolean
    )

    private fun captureSnapshot(root: AccessibilityNodeInfo): TreeSnapshot {
        val list = ArrayList<UiNodeSnapshot>(96)
        var webBounds: UiBox? = null
        var loading = false
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, inWeb: Boolean, depth: Int) {
            if (node == null || depth > 64) return
            if (!node.isVisibleToUser) return
            val viewId = node.viewIdResourceName ?: ""
            if (viewId == LOADING_VIEW_ID || viewId == PROGRESS_VIEW_ID) {
                loading = true
            }
            val nowInWeb = inWeb || viewId == WEB_CONTAINER_ID
            node.getBoundsInScreen(rect)
            val box = UiBox(rect.left, rect.top, rect.right, rect.bottom)
            if (viewId == WEB_CONTAINER_ID && box.isValid) {
                webBounds = box
            }
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val className = node.className?.toString().orEmpty()
            if (text.isNotEmpty() || desc.isNotEmpty() || viewId.isNotEmpty() || className.isNotEmpty()) {
                list.add(
                    UiNodeSnapshot(
                        text = text,
                        desc = desc,
                        viewId = viewId,
                        bounds = box,
                        clickable = node.isClickable && node.isEnabled,
                        inWebContainer = nowInWeb,
                        className = className
                    )
                )
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i), nowInWeb, depth + 1)
            }
        }

        walk(root, inWeb = false, depth = 0)
        return TreeSnapshot(list, webBounds, loading)
    }

    private fun clickNodeOrTap(root: AccessibilityNodeInfo, target: UiNodeSnapshot, onClicked: () -> Unit): Boolean {
        if (!isPointUnobscured(root, target.bounds.centerX, target.bounds.centerY)) return false
        val match = root.findAccessibilityNodeInfosByText(target.label).firstOrNull { node ->
            if (!node.isVisibleToUser) return@firstOrNull false
            val rect = Rect()
            node.getBoundsInScreen(rect)
            rect.left == target.bounds.left && rect.top == target.bounds.top &&
                rect.right == target.bounds.right && rect.bottom == target.bounds.bottom
        }
        if (match == null || (match.text?.toString()?.trim() != target.label &&
                match.contentDescription?.toString()?.trim() != target.label)) return false
        val clickable = findClickableAncestor(match)
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            onClicked()
            return true
        }
        return isPointUnobscured(root, target.bounds.centerX, target.bounds.centerY) &&
            dispatchTap(target.bounds.centerX, target.bounds.centerY, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = onClicked()
            })
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops < 8) {
            if (current.isEnabled && current.isClickable && current.isVisibleToUser) return current
            current = current.parent
            hops++
        }
        return null
    }

    private fun dispatchTap(x: Int, y: Int, callback: GestureResultCallback? = null): Boolean {
        if (x <= 0 || y <= 0) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
                .build()
            return dispatchGesture(gesture, callback, handler)
        }
        return false
    }

    private fun dispatchSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 350L): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
            if (dispatchGesture(gesture, null, null)) return true
        }
        return GestureService.connected?.swipe(x1, y1, x2, y2, durationMs) == true
    }

    override fun onDestroy() {
        pending?.let(handler::removeCallbacks)
        releaseRunWakeLock()
        if (connected === this) connected = null
        baseService = null
        super.onDestroy()
    }

    override fun onPageUpdate(currentScope: AppScope) {
        Log.d(TAG, "onPageUpdate: $currentScope")
    }
}
