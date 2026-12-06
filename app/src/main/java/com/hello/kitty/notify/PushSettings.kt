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
    private const val KEY_TITLE = "title"
    private const val KEY_TEMPLATE = "template"
    private const val KEY_AT_MOBILE = "at_mobile"
    private const val KEY_AT_ALL = "at_all"
    private const val KEY_ATTACH_DETAIL = "attach_detail"
    private const val KEY_ONLY_MANUAL = "only_manual"

    /** 默认内容模板，变量见 [renderTemplate]。 */
    const val DEFAULT_TEMPLATE = "{status}\n时间：{time}\n来源：{source}\n目标：{target}\n说明：{summary}"

    /** 模板可用变量，供界面展示。 */
    val TEMPLATE_VARS = listOf(
        "{status}" to "打卡结果",
        "{time}" to "时间",
        "{source}" to "触发来源",
        "{target}" to "上班/下班",
        "{summary}" to "结果说明",
        "{detail}" to "执行明细（较长）",
        "{next}" to "下次打卡时间"
    )

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun url(context: Context): String = prefs(context).getString(KEY_URL, "").orEmpty()

    fun notifySuccess(context: Context): Boolean = prefs(context).getBoolean(KEY_SUCCESS, true)

    fun notifyFailure(context: Context): Boolean = prefs(context).getBoolean(KEY_FAILURE, true)

    fun title(context: Context): String =
        prefs(context).getString(KEY_TITLE, "上班帮手").orEmpty().ifBlank { "上班帮手" }

    fun template(context: Context): String =
        prefs(context).getString(KEY_TEMPLATE, DEFAULT_TEMPLATE).orEmpty().ifBlank { DEFAULT_TEMPLATE }

    /** 需要 @ 的手机号，逗号或空格分隔；企业微信要求填手机号，钉钉要求填手机号。 */
    fun atMobile(context: Context): String = prefs(context).getString(KEY_AT_MOBILE, "").orEmpty()

    fun atAll(context: Context): Boolean = prefs(context).getBoolean(KEY_AT_ALL, false)

    fun attachDetail(context: Context): Boolean = prefs(context).getBoolean(KEY_ATTACH_DETAIL, false)

    /** 只推送手动触发的打卡，忽略定时任务。 */
    fun onlyManual(context: Context): Boolean = prefs(context).getBoolean(KEY_ONLY_MANUAL, false)

    fun lastResult(context: Context): String = prefs(context).getString(KEY_LAST_RESULT, "").orEmpty()

    fun lastAt(context: Context): Long = prefs(context).getLong(KEY_LAST_AT, 0L)

    /** 保存配置；返回 false 表示写入失败，界面据此提示而不是假装成功。 */
    fun save(
        context: Context,
        enabled: Boolean,
        url: String,
        notifyOnSuccess: Boolean,
        notifyOnFailure: Boolean,
        title: String = title(context),
        template: String = template(context),
        atMobile: String = atMobile(context),
        atAll: Boolean = atAll(context),
        attachDetail: Boolean = attachDetail(context),
        onlyManual: Boolean = onlyManual(context)
    ): Boolean = prefs(context).edit()
        .putBoolean(KEY_ENABLED, enabled)
        .putString(KEY_URL, url.trim())
        .putBoolean(KEY_SUCCESS, notifyOnSuccess)
        .putBoolean(KEY_FAILURE, notifyOnFailure)
        .putString(KEY_TITLE, title.trim().ifBlank { "上班帮手" })
        .putString(KEY_TEMPLATE, template.ifBlank { DEFAULT_TEMPLATE })
        .putString(KEY_AT_MOBILE, atMobile.trim())
        .putBoolean(KEY_AT_ALL, atAll)
        .putBoolean(KEY_ATTACH_DETAIL, attachDetail)
        .putBoolean(KEY_ONLY_MANUAL, onlyManual)
        .commit()

    /** 恢复默认模板。 */
    fun resetTemplate(context: Context): Boolean =
        prefs(context).edit().putString(KEY_TEMPLATE, DEFAULT_TEMPLATE).commit()

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /**
     * 打卡结束后调用。成功与失败分别受开关控制；推送失败只记录，不影响打卡结论。
     * 在后台线程执行，避免阻塞执行器收尾。
     */
    fun notifyResult(
        context: Context,
        source: String,
        target: String,
        succeeded: Boolean,
        summary: String,
        detail: String = ""
    ) {
        val app = context.applicationContext

        Thread {
            // 审计修复：开关判定与配置读取全部放到后台线程，
            // 避免在打卡收尾线程（可能被调用方当作 UI 线程）里做多次 prefs 读取。
            if (!isEnabled(app)) return@Thread
            val endpoint = url(app)
            if (endpoint.isBlank()) return@Thread
            if (succeeded && !notifySuccess(app)) return@Thread
            if (!succeeded && !notifyFailure(app)) return@Thread
            if (onlyManual(app) && !source.contains("手动") && !source.contains("测试")) return@Thread

            val scheduler = AttendanceScheduler(app)
            val content = renderTemplate(
                template = template(app),
                succeeded = succeeded,
                source = source,
                target = target,
                summary = summary,
                detail = if (attachDetail(app)) detail else "",
                next = formatNext(scheduler.plannedAt)
            )
            val result = WebhookNotifier.send(
                app, endpoint, title(app), content,
                atMobiles = atMobile(app).split(',', ' ', ';', '，').map { it.trim() }.filter { it.isNotBlank() },
                atAll = atAll(app)
            )
            // 后台线程无需同步落盘，apply 即可，避免阻塞。
            prefs(app).edit()
                .putString(KEY_LAST_RESULT, "${if (result.ok) "成功" else "失败"} · ${result.detail}".take(200))
                .putLong(KEY_LAST_AT, System.currentTimeMillis())
                .apply()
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
        val content = renderTemplate(
            template = template(context),
            succeeded = true,
            source = "测试",
            target = "测试消息",
            summary = "这是一条测试消息，收到说明推送配置正确。",
            detail = "",
            next = formatNext(scheduler.plannedAt)
        )
        val result = WebhookNotifier.send(
            context, endpoint, title(context), content,
            atMobiles = atMobile(context).split(',', ' ', ';', '，').map { it.trim() }.filter { it.isNotBlank() },
            atAll = atAll(context)
        )
        prefs(context).edit()
            .putString(KEY_LAST_RESULT, "${if (result.ok) "成功" else "失败"} · ${result.detail}".take(200))
            .putLong(KEY_LAST_AT, System.currentTimeMillis())
            .commit()
        return result
    }

    /** 生成预览文本，界面用来展示模板效果（不发送）。 */
    fun preview(context: Context): String = renderTemplate(
        template = template(context),
        succeeded = true,
        source = "定时打卡",
        target = "上班打卡",
        summary = "已发送一次圆区点击(540,1480)；考勤待本人确认",
        detail = "…执行明细…",
        next = formatNext(AttendanceScheduler(context).plannedAt)
    )

    /**
     * 模板渲染。未知变量原样保留，便于用户发现拼写错误；
     * {detail} 未开启附加明细时替换为空串。
     */
    fun renderTemplate(
        template: String,
        succeeded: Boolean,
        source: String,
        target: String,
        summary: String,
        detail: String,
        next: String
    ): String {
        val status = if (succeeded) "✅ 打卡成功" else "❌ 打卡失败"
        return template
            .replace("{status}", status)
            .replace("{time}", now())
            .replace("{source}", source)
            .replace("{target}", target)
            .replace("{summary}", summary)
            .replace("{detail}", detail)
            .replace("{next}", next)
            .trim()
    }

    private fun now(): String = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
        .format(Date())

    private fun formatNext(at: Long): String {
        if (at <= 0L) return "未安排"
        return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
            .format(Date(at))
    }
}
