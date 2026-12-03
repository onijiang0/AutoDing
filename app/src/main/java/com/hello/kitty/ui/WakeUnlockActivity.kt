package com.hello.kitty.ui

import android.app.Activity
import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import com.hello.kitty.root.RootPunchRunner
import com.hello.kitty.schedule.AttendanceScheduler

/**
 * Lightweight transparent trampoline Activity used by scheduled alarms to reliably
 * wake the display, dismiss a non-secure swipe keyguard, and immediately hand off
 * to the Root attendance launcher.
 */
class WakeUnlockActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        @Suppress("DEPRECATION")
        window.addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        )

        val punch = intent.getStringExtra(EXTRA_PUNCH) ?: "上班打卡"
        acquireWakePulse()

        val keyguard = getSystemService(KeyguardManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && keyguard != null && keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    proceed(punch)
                }

                override fun onDismissError() {
                    proceed(punch)
                }

                override fun onDismissCancelled() {
                    proceed(punch)
                }
            })
            handler.postDelayed({ proceed(punch) }, 1600L)
        } else {
            handler.postDelayed({ proceed(punch) }, 350L)
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWakePulse() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val lock = pm.newWakeLock(
                PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.SCREEN_BRIGHT_WAKE_LOCK,
                "kitty:wake_unlock"
            )
            lock.acquire(12_000L)
        }
    }

    private fun proceed(punch: String) {
        if (launched) return
        launched = true
        handler.removeCallbacksAndMessages(null)
        val appCtx = applicationContext
        val scheduler = AttendanceScheduler(appCtx)
        if (!scheduler.enabled || scheduler.pauseUntil > System.currentTimeMillis()) {
            finish()
            return
        }
        val recovery = intent.getBooleanExtra(EXTRA_IS_RECOVERY, false)
        RootPunchRunner.start(
            context = appCtx,
            punch = punch,
            enforceSchedule = true,
            sourceLabel = if (recovery) "定时打卡(重启兜底)" else "定时打卡",
            initialNote = "亮屏后打开钉钉首页",
            allowRestartFallback = !recovery
        )
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PUNCH = "punch_label"
        const val EXTRA_IS_RECOVERY = "is_recovery_retry"
    }
}
