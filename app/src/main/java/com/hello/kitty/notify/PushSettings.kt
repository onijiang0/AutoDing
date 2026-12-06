package com.hello.kitty.notify

import android.content.Context
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.schedule.ExecutionLogStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 打卡结果的 webhook 推送配置与触发。
 *
 * 只推送本应用自己的打卡结果，不监听其它应用的通知——需求是「把打卡结果发到企微/钉钉」，
 * 而不是做通用通知转发，因此不需要通知使用权（NotificationListenerService），
 * 少一个常驻服务、少一项系统授权。
 */
internal object PushSettings {
    private const val PREF = "webhook_push"
    private const val KEY_URL = "url"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SUCCESS = "notify_success"
    private const val KEY_FAILURE = "notify_failure"
    private const val KEY_LAST_RESULT = "last_result"
    private const val KEY_LAST_AT = "last_at"

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun url(context: Context): String = prefs(context).getString(KEY_URL, "").orEmpty()

    fun notifySuccess(context: Context): Boolean = prefs(context).getBoolean(KEY_SUCCESS, true)

    fun notifyFailure(context: Context): Boolean = prefs(context).getBoolean(KEY_FAILURE, true)

    fun lastResult(context: Context): String = prefs(context).getString(KEY_LAST_RESULT, "").orEmpty()

    fun lastAt(context: Context): Long = prefs(context).getLong(KEY_LAST_AT, 0L)

    /** 保存配置；返回 false 表示写入失败，界面据此提示而不是假装成功。 */
    fun save(
        context: Context,
        enabled: Boolean,
        url: String,
        notifyOnSuccess: Boolean,
        notifyOnFailure: Boolean
    ): Boolean = prefs(context).edit()
        .putBoolean(KEY_ENABLED, enabled)
        .putString(KEY_URL, url.trim())
        .putBoolean(KEY_SUCCESS, notifyOnSuccess)
        .putBoolean(KEY_FAILURE, notifyOnFailure)
        .commit()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /**
     * 打卡结束后调用。成功与失败分别受开关控制；推送失败只记录，不影响打卡结论。
     * 在后台线程执行，避免阻塞执行器收尾。
     */
    fun notifyResult(context: Context, source: String, target: String, succeeded: Boolean, summary: String) {
        val app = context.applicationContext
        if (!isEnabled(app)) return
        val endpoint = url(app)
        if (endpoint.isBlank()) return
        if (succeeded && !notifySuccess(app)) return
        if (!succeeded && !notifyFailure(app)) return

        Thread {
            val stamp = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
                .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
                .format(Date())
            val status = if (succeeded) "✅ 打卡成功" else "❌ 打卡失败"
            val body = buildString {
                append(status).append('\n')
                append("时间：").append(stamp).append('\n')
                append("来源：").append(source).append('\n')
                append("目标：").append(target).append('\n')
                append("说明：").append(summary)
            }
            val result = WebhookNotifier.send(app, endpoint, "上班帮手", body)
            prefs(app).edit()
                .putString(KEY_LAST_RESULT, "${if (result.ok) "成功" else "失败"} · ${result.detail}".take(200))
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .commit()
            if (result.ok) {
                // 推送成功也留一条执行日志，方便在界面上看到「已发出」。
                ExecutionLogStore.append(
                    context = app,
                    source = source,
                    target = target,
                    succeeded = succeeded,
                    summary = "已推送打卡结果到${WebhookNotifier.kindOf(endpoint).label}",
                    detail = result.detail
                )
            }
        }.apply { isDaemon = true }.start()
    }

    /** 供设置页「发送测试消息」使用，同步返回结果。 */
    fun sendTest(context: Context): WebhookNotifier.Result {
        val endpoint = url(context)
        if (endpoint.isBlank()) return WebhookNotifier.Result(false, "请先填写 webhook 地址")
        val scheduler = AttendanceScheduler(context)
        val body = buildString {
            append("这是一条测试消息，收到说明推送配置正确。\n")
            append("总开关：").append(if (scheduler.enabled) "开启" else "关闭").append('\n')
            append("下次打卡：").append(formatNext(scheduler.plannedAt))
        }
        val result = WebhookNotifier.send(context, endpoint, "上班帮手", body)
        prefs(context).edit()
            .putString(KEY_LAST_RESULT, "${if (result.ok) "成功" else "失败"} · ${result.detail}".take(200))
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .commit()
        return result
    }

    private fun formatNext(at: Long): String {
        if (at <= 0L) return "未安排"
        return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
            .format(Date(at))
    }
}
