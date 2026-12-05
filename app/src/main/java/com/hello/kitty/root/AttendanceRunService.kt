package com.hello.kitty.root

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Keeps the coordinate reply receiver's process active only while a punch round is running. */
class AttendanceRunService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "打卡执行中", NotificationManager.IMPORTANCE_LOW)
                )
            }
            val text = intent?.getStringExtra(EXTRA_PROGRESS)?.takeIf { it.isNotBlank() }
                ?: "等待钉钉模块回传坐标"
            // Two-argument Notification.Builder is API 26+; minSdk is 23.
            @Suppress("DEPRECATION")
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL)
            } else {
                Notification.Builder(this)
            }
            val notification = builder
                .setSmallIcon(android.R.drawable.ic_popup_sync)
                .setContentTitle("正在执行打卡流程")
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build()
            startForeground(NOTIFICATION_ID, notification)
            val pm = getSystemService(PowerManager::class.java)
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kitty:attendance_run")
                .apply { acquire(150_000L) }
            started.countDown()
        } catch (error: Exception) {
            Log.e("AttendanceRunService", "无法保持打卡进程活跃", error)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "attendance_execution"
        private const val NOTIFICATION_ID = 113
        private const val EXTRA_PROGRESS = "progress_text"
        @Volatile private var started = CountDownLatch(1)

        fun updateProgress(context: Context, text: String) {
            runCatching {
                val manager = context.getSystemService(NotificationManager::class.java) ?: return
                @Suppress("DEPRECATION")
                val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Notification.Builder(context, CHANNEL)
                } else {
                    Notification.Builder(context)
                }
                val notification = builder
                    .setSmallIcon(android.R.drawable.ic_popup_sync)
                    .setContentTitle("正在执行打卡流程")
                    .setContentText(text)
                    .setOnlyAlertOnce(true)
                    .setOngoing(true)
                    .build()
                manager.notify(NOTIFICATION_ID, notification)
            }
        }

        fun keepAlive(context: Context): Boolean {
            started = CountDownLatch(1)
            val intent = Intent(context, AttendanceRunService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                return started.await(6, TimeUnit.SECONDS)
            } catch (error: Exception) {
                Log.e("AttendanceRunService", "启动打卡前台服务失败", error)
                context.stopService(intent)
                return false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AttendanceRunService::class.java))
        }
    }
}
