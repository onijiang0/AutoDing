package com.hello.kitty.service

import android.app.Notification
import android.content.ComponentName
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.drake.channel.sendEvent
import com.hello.kitty.BaseApplication
import com.hello.kitty.bean.HistoryRecordBean
import com.hello.kitty.greendao.HistoryRecordBeanDao
import com.hello.kitty.utils.TimeOrDateUtil
import java.util.UUID

class NotificationMonitorService : NotificationListenerService() {
    private var recordBeanDao: HistoryRecordBeanDao? = null

    override fun onListenerConnected() {
        recordBeanDao = BaseApplication.daoSession?.historyRecordBeanDao
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val extras = sbn.notification.extras ?: return
        val packageName = sbn.packageName
        if (packageName != "com.alibaba.android.rimet") return

        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val combined = listOf(title, text).filter { it.isNotEmpty() }.joinToString(" · ")
        if (combined.isEmpty()) return

        if (isConfirmedPunchNotice(combined)) {
            lastPunchNoticeText = combined
            lastPunchNoticeAtMs = System.currentTimeMillis()
        }

        if (text.contains("考勤打卡") || title.contains("考勤打卡")) {
            val bean = HistoryRecordBean().apply {
                uuid = UUID.randomUUID().toString()
                date = TimeOrDateUtil.timestampToDate(System.currentTimeMillis())
                message = combined
            }
            runCatching {
                (recordBeanDao ?: BaseApplication.daoSession?.historyRecordBeanDao)?.save(bean)
            }
            sendEvent(combined)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {}

    override fun onListenerDisconnected() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            requestRebind(ComponentName(this, NotificationMonitorService::class.java))
        }
    }

    companion object {
        @Volatile
        internal var lastPunchNoticeAtMs: Long = 0L
            private set

        @Volatile
        internal var lastPunchNoticeText: String = ""
            private set

        private val NON_SUCCESS_HINTS = listOf("提醒", "即将", "未打卡", "缺卡", "迟到", "早退", "外勤", "失败")

        internal fun isConfirmedPunchNotice(content: String): Boolean {
            if (NON_SUCCESS_HINTS.any { content.contains(it) }) return false
            if (content.contains("打卡成功") || content.contains("极速打卡成功")) return true
            return content.contains("考勤打卡") && (content.contains("成功") || content.contains("已打卡"))
        }
    }
}
