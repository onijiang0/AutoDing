package com.hello.kitty.ui

import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.blankj.utilcode.util.ToastUtils
import com.gyf.immersionbar.ImmersionBar
import com.hello.kitty.R
import com.hello.kitty.notify.PushSettings
import com.hello.kitty.notify.WebhookNotifier
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.schedule.ScheduleViews
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 打卡结果推送到企业微信 / 钉钉群机器人。
 *
 * 版式与「每周排班」一致：标题栏 + 分区标题 + 卡片 + 底部按钮。
 * 只推送本应用自己的打卡结果，不需要通知使用权。
 */
class PushSettingsActivity : AppCompatActivity() {
    private lateinit var ui: ScheduleViews
    private lateinit var content: LinearLayout
    private lateinit var footer: LinearLayout
    private lateinit var urlField: EditText
    private lateinit var titleField: EditText
    private lateinit var templateField: EditText
    private lateinit var atField: EditText
    private var previewView: TextView? = null

    private var enabled = false
    private var notifySuccess = true
    private var notifyFailure = true
    private var atAll = false
    private var attachDetail = false
    private var onlyManual = false

    /** 发送中的状态锁：异步未结束前忽略再次触发，避免连点发多次请求。 */
    private var sending = false

    /**
     * 未保存的输入草稿。
     * render() 会重建所有输入框，若不暂存，切换任一开关都会冲掉用户刚敲的内容。
     */
    private var draftUrl: String? = null
    private var draftTitle: String? = null
    private var draftTemplate: String? = null
    private var draftAt: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ScheduleViews(this)
        enabled = PushSettings.isEnabled(this)
        notifySuccess = PushSettings.notifySuccess(this)
        notifyFailure = PushSettings.notifyFailure(this)
        atAll = PushSettings.atAll(this)
        attachDetail = PushSettings.attachDetail(this)
        onlyManual = PushSettings.onlyManual(this)
        draftUrl = PushSettings.url(this)
        draftTitle = PushSettings.title(this)
        draftTemplate = PushSettings.template(this)
        draftAt = PushSettings.atMobile(this)

        ImmersionBar.with(this)
            .fitsSystemWindows(true)
            .statusBarColor(R.color.scheduleBackground)
            .statusBarDarkFont(true)
            .navigationBarColor(R.color.scheduleBackground)
            .navigationBarDarkIcon(true)
            .init()
        val root = ui.column().apply {
            isFocusableInTouchMode = true
            setBackgroundColor(ScheduleViews.BACKGROUND)
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12))
        }
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(
                ui.backButton { finish() },
                LinearLayout.LayoutParams(ui.dp(40), ui.dp(44))
            )
            addView(
                ui.text("结果推送", 25, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(8) }
            )
        }, ui.block(0, 16))
        content = ui.column()
        root.addView(ScrollView(this).apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = false
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        footer = ui.column()
        root.addView(footer, ui.block(8))
        setContentView(root)
        render()
    }

    /** 重建 UI 前把输入框当前内容存进草稿，避免切换开关时丢失未保存的输入。 */
    private fun captureDrafts() {
        if (::urlField.isInitialized) draftUrl = urlField.text?.toString().orEmpty()
        if (::titleField.isInitialized) draftTitle = titleField.text?.toString().orEmpty()
        if (::templateField.isInitialized) draftTemplate = templateField.text?.toString().orEmpty()
        if (::atField.isInitialized) draftAt = atField.text?.toString().orEmpty()
    }

    private fun render() {
        captureDrafts()
        content.removeAllViews()
        footer.removeAllViews()
        previewView = null

        // —— 开关 ——
        content.addView(ui.heading("推送开关", "打卡结束后发到群里"), ui.block(4, 12))
        val switches = ui.card(padding = 4)
        switches.addView(ui.toggleRow("启用推送", enabled) { enabled = it; render() })
        switches.addView(ui.divider())
        switches.addView(ui.toggleRow("推送成功结果", notifySuccess) { notifySuccess = it; render() })
        switches.addView(ui.divider())
        switches.addView(ui.toggleRow("推送失败结果", notifyFailure) { notifyFailure = it; render() })
        switches.addView(ui.divider())
        switches.addView(ui.toggleRow("只推送手动测试", onlyManual) { onlyManual = it; render() })
        content.addView(switches, ui.block(0, 18))

        // —— 地址 ——
        content.addView(ui.heading("Webhook 地址", "企业微信 / 钉钉"), ui.block(0, 18))
        val urlCard = ui.card(padding = 14)
        urlField = field(draftUrl.orEmpty(), "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=...", 2)
        urlCard.addView(urlField, LinearLayout.LayoutParams(-1, -2))
        content.addView(urlCard, ui.block(0, 10))
        content.addView(
            ui.text(
                "企业微信：群设置 → 群机器人 → 添加 → 复制 Webhook\n" +
                    "钉钉：群设置 → 智能群助手 → 添加机器人 → 自定义 → 复制",
                13, ScheduleViews.MUTED
            ),
            ui.block(10, 0)
        )

        // —— 消息内容 ——
        content.addView(ui.heading("消息内容", "可自定义标题与模板"), ui.block(0, 18))
        val contentCard = ui.card(padding = 14)
        contentCard.addView(label("消息标题"))
        titleField = field(draftTitle.orEmpty().ifBlank { "上班帮手" }, "上班帮手", 1)
        contentCard.addView(titleField, LinearLayout.LayoutParams(-1, -2))
        contentCard.addView(label("内容模板"), ui.block(10, 0))
        templateField = field(draftTemplate.orEmpty(), PushSettings.DEFAULT_TEMPLATE, 5)
        contentCard.addView(templateField, LinearLayout.LayoutParams(-1, -2))
        contentCard.addView(
            ui.text("可用变量：" + PushSettings.TEMPLATE_VARS.joinToString("  ") { it.first }, 12, ScheduleViews.MUTED),
            ui.block(8, 0)
        )
        contentCard.addView(ui.button("恢复默认模板", false) {
            // 只改草稿与模板框，不整体 render：保留焦点与滚动位置。
            draftTemplate = PushSettings.DEFAULT_TEMPLATE
            templateField.setText(PushSettings.DEFAULT_TEMPLATE)
            refreshPreview()
            ToastUtils.showShort("已恢复默认模板")
        }, ui.block(8, 0))
        contentCard.addView(ui.divider(), ui.block(6, 6))
        contentCard.addView(ui.toggleRow("附加执行明细", attachDetail) { attachDetail = it; render() })
        content.addView(contentCard, ui.block(0, 10))

        // —— @ 提醒 ——
        content.addView(ui.heading("@ 提醒", "可选"), ui.block(0, 18))
        val atCard = ui.card(padding = 14)
        atCard.addView(label("手机号（逗号分隔，留空不 @）"))
        atField = field(draftAt.orEmpty(), "13800000000", 1)
        atField.inputType = InputType.TYPE_CLASS_PHONE
        atCard.addView(atField, LinearLayout.LayoutParams(-1, -2))
        atCard.addView(ui.divider(), ui.block(8, 6))
        atCard.addView(ui.toggleRow("@所有人", atAll) { atAll = it; render() })
        content.addView(atCard, ui.block(0, 10))
        content.addView(
            ui.text("只发送文本消息；@ 提醒需机器人在群内具备权限。", 13, ScheduleViews.MUTED),
            ui.block(10, 0)
        )

        // —— 预览 ——
        content.addView(ui.heading("效果预览", "随输入实时更新"), ui.block(0, 18))
        val preview = ui.text(previewText(), 13, ScheduleViews.INK)
        previewView = preview
        content.addView(ui.card(padding = 14).apply { addView(preview) }, ui.block(0, 10))
        // 模板一变就刷新预览，不必先切开关触发 render。
        templateField.addTextChangedListener(simpleWatcher { refreshPreview() })

        // —— 上次结果 ——
        val lastResult = PushSettings.lastResult(this)
        if (lastResult.isNotBlank()) {
            val at = PushSettings.lastAt(this)
            content.addView(ui.heading("上次推送", if (at > 0) formatTime(at) else ""), ui.block(0, 18))
            content.addView(ui.card(padding = 14).apply {
                addView(ui.text(lastResult, 13, ScheduleViews.INK))
            })
        }

        content.addView(ui.column(), ui.block(0, 24))

        // 发送中把测试按钮置灰并改文案，形成明确的 loading 反馈。
        val testButton = ui.button(if (sending) "发送中…" else "发送测试消息", false) { sendTest() }
        testButton.isEnabled = !sending
        testButton.alpha = if (sending) 0.5f else 1f
        footer.addView(testButton, ui.block(0, 8))
        footer.addView(ui.button("保存", true) { save() })
    }

    /** 只刷新预览文本，不重建视图。 */
    private fun refreshPreview() {
        previewView?.text = previewText()
    }

    private fun simpleWatcher(onChange: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) = onChange()
    }

    private fun field(value: String, hint: String, lines: Int) = EditText(this).apply {
        setText(value)
        this.hint = hint
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        setSingleLine(false)
        minLines = lines
        textSize = 13f
        setTextColor(ScheduleViews.INK)
        setHintTextColor(ScheduleViews.MUTED)
        setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
        background = ui.rounded(ScheduleViews.BACKGROUND, 10, ScheduleViews.LINE)
    }

    private fun label(text: String) = ui.text(text, 13, ScheduleViews.MUTED).apply {
        setPadding(ui.dp(4), 0, 0, ui.dp(6))
    }

    private fun previewText(): String = PushSettings.renderTemplate(
        template = templateField.text?.toString().orEmpty().ifBlank { PushSettings.DEFAULT_TEMPLATE },
        succeeded = true,
        source = "定时打卡",
        target = "上班打卡",
        summary = "已发送一次圆区点击(540,1480)；考勤待本人确认",
        detail = if (attachDetail) "…执行明细…" else "",
        next = formatNext()
    )

    private fun formatNext(): String {
        val at = AttendanceScheduler(this).plannedAt
        return if (at <= 0L) "未安排" else formatTime(at)
    }

    /**
     * 集中做前置校验，返回 null 表示通过。
     * URL 必须是 http(s):// 且带主机名；手机号只允许数字。
     */
    private fun validate(url: String, requireUrl: Boolean): String? {
        if (requireUrl && url.isBlank()) return "启用推送前请先填写 Webhook 地址"
        if (url.isNotBlank()) {
            val hasScheme = url.startsWith("https://") || url.startsWith("http://")
            val host = url.substringAfter("://").substringBefore('/')
            if (!hasScheme || host.isBlank()) {
                return "Webhook 地址格式不正确，应以 https:// 开头并包含域名"
            }
        }
        val phones = atField.text?.toString().orEmpty()
            .split(',', ' ', ';', '，')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val bad = phones.firstOrNull { phone -> phone.any { !it.isDigit() } || phone.length !in 5..20 }
        if (bad != null) return "手机号格式不正确：$bad"
        return null
    }

    /** 把当前输入写入配置。返回 true 表示落盘成功。 */
    private fun persist(url: String): Boolean = PushSettings.save(
        this, enabled, url, notifySuccess, notifyFailure,
        titleField.text?.toString().orEmpty(),
        templateField.text?.toString().orEmpty(),
        atField.text?.toString().orEmpty(),
        atAll, attachDetail, onlyManual
    )

    private fun save() {
        val url = urlField.text?.toString().orEmpty().trim()
        // 校验提前到保存前，避免「保存成功但发不出去」。
        validate(url, requireUrl = enabled)?.let {
            ToastUtils.showShort(it)
            return
        }
        if (!persist(url)) {
            ToastUtils.showShort("保存失败，请重试")
            return
        }
        ToastUtils.showShort("已保存")
        finish()
    }

    private fun sendTest() {
        // 状态锁：异步未结束前直接忽略后续点击。
        if (sending) return
        val url = urlField.text?.toString().orEmpty().trim()
        if (url.isBlank()) {
            ToastUtils.showShort("请先填写 Webhook 地址")
            return
        }
        validate(url, requireUrl = false)?.let {
            ToastUtils.showShort(it)
            return
        }
        if (!persist(url)) {
            ToastUtils.showShort("保存失败，请重试")
            return
        }
        sending = true
        render()
        Thread {
            // 无论成功、失败还是抛异常，finally 都要复位状态，否则按钮永久卡死。
            val result = try {
                PushSettings.sendTest(applicationContext)
            } catch (error: Throwable) {
                WebhookNotifier.Result(false, error.message ?: "发送异常")
            } finally {
                sending = false
            }
            runOnUiThread {
                // 页面已关闭时不再弹窗、不再刷新视图，否则 BadTokenException。
                if (isFinishing || isDestroyed) return@runOnUiThread
                AlertDialog.Builder(this)
                    .setTitle(if (result.ok) "推送成功" else "推送失败")
                    .setMessage(result.detail)
                    .setPositiveButton("确定", null)
                    .show()
                render()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun formatTime(at: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
            .apply { timeZone = TimeZone.getTimeZone("GMT+08:00") }
            .format(Date(at))
}
