package com.hello.kitty.ui

import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.blankj.utilcode.util.ToastUtils
import com.gyf.immersionbar.ImmersionBar
import com.hello.kitty.R
import com.hello.kitty.notify.PushSettings
import com.hello.kitty.notify.WebhookNotifier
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

    private var enabled = false
    private var notifySuccess = true
    private var notifyFailure = true
    private var atAll = false
    private var attachDetail = false
    private var onlyManual = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ScheduleViews(this)
        enabled = PushSettings.isEnabled(this)
        notifySuccess = PushSettings.notifySuccess(this)
        notifyFailure = PushSettings.notifyFailure(this)
        atAll = PushSettings.atAll(this)
        attachDetail = PushSettings.attachDetail(this)
        onlyManual = PushSettings.onlyManual(this)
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

    private fun render() {
        content.removeAllViews()
        footer.removeAllViews()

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
        urlField = field(PushSettings.url(this), "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=...", 2)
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
        titleField = field(PushSettings.title(this), "上班帮手", 1)
        contentCard.addView(titleField, LinearLayout.LayoutParams(-1, -2))
        contentCard.addView(label("内容模板"), ui.block(10, 0))
        templateField = field(PushSettings.template(this), PushSettings.DEFAULT_TEMPLATE, 5)
        contentCard.addView(templateField, LinearLayout.LayoutParams(-1, -2))
        contentCard.addView(
            ui.text("可用变量：" + PushSettings.TEMPLATE_VARS.joinToString("  ") { it.first }, 12, ScheduleViews.MUTED),
            ui.block(8, 0)
        )
        contentCard.addView(ui.button("恢复默认模板", false) {
            if (PushSettings.resetTemplate(this)) {
                templateField.setText(PushSettings.DEFAULT_TEMPLATE)
                ToastUtils.showShort("已恢复默认模板")
            }
        }, ui.block(8, 0))
        contentCard.addView(ui.divider(), ui.block(6, 6))
        contentCard.addView(ui.toggleRow("附加执行明细", attachDetail) { attachDetail = it; render() })
        content.addView(contentCard, ui.block(0, 10))

        // —— @ 提醒 ——
        content.addView(ui.heading("@ 提醒", "可选"), ui.block(0, 18))
        val atCard = ui.card(padding = 14)
        atCard.addView(label("手机号（逗号分隔，留空不 @）"))
        atField = field(PushSettings.atMobile(this), "13800000000", 1)
        atField.inputType = InputType.TYPE_CLASS_PHONE
        atCard.addView(atField, LinearLayout.LayoutParams(-1, -2))
        atCard.addView(ui.divider(), ui.block(8, 6))
        atCard.addView(ui.toggleRow("@所有人", atAll) { atAll = it; render() })
        content.addView(atCard, ui.block(0, 10))
        content.addView(
            ui.text("当前版本只发送文本消息；@ 提醒需机器人在群内具备权限。", 13, ScheduleViews.MUTED),
            ui.block(10, 0)
        )

        // —— 预览 ——
        content.addView(ui.heading("效果预览", "按当前模板生成"), ui.block(0, 18))
        content.addView(ui.card(padding = 14).apply {
            addView(ui.text(previewText(), 13, ScheduleViews.INK))
        }, ui.block(0, 10))

        // —— 上次结果 ——
        val lastResult = PushSettings.lastResult(this)
        if (lastResult.isNotBlank()) {
            val at = PushSettings.lastAt(this)
            content.addView(ui.heading("上次推送", if (at > 0) formatTime(at) else ""), ui.block(0, 18))
            content.addView(ui.card(padding = 14).apply {
                addView(ui.text(lastResult, 13, ScheduleViews.INK))
            })
        }

        // 底部留白，避免最后一张卡片贴住按钮区
        content.addView(ui.column(), ui.block(0, 24))

        footer.addView(ui.button("发送测试消息", false) { sendTest() }, ui.block(0, 8))
        footer.addView(ui.button("保存", true) { save() })
    }

    /** 统一风格的输入框。 */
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

    /** 用当前输入实时渲染预览，未保存也能看到效果。 */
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
        val at = com.hello.kitty.schedule.AttendanceScheduler(this).plannedAt
        if (at <= 0L) return "未安排"
        return formatTime(at)
    }

    private fun save() {
        val url = urlField.text?.toString().orEmpty().trim()
        if (enabled && url.isBlank()) {
            ToastUtils.showShort("启用推送前请先填写 Webhook 地址")
            return
        }
        if (url.isNotBlank() && !url.startsWith("http")) {
            ToastUtils.showShort("Webhook 地址应以 http 开头")
            return
        }
        if (!PushSettings.save(
                this, enabled, url, notifySuccess, notifyFailure,
                titleField.text?.toString().orEmpty(),
                templateField.text?.toString().orEmpty(),
                atField.text?.toString().orEmpty(),
                atAll, attachDetail, onlyManual
            )
        ) {
            ToastUtils.showShort("保存失败，请重试")
            return
        }
        ToastUtils.showShort("已保存")
        finish()
    }

    private fun sendTest() {
        val url = urlField.text?.toString().orEmpty().trim()
        if (url.isBlank()) {
            ToastUtils.showShort("请先填写 Webhook 地址")
            return
        }
        // 测试前先落盘，避免改了地址却没保存就测试。
        if (!PushSettings.save(
                this, enabled, url, notifySuccess, notifyFailure,
                titleField.text?.toString().orEmpty(),
                templateField.text?.toString().orEmpty(),
                atField.text?.toString().orEmpty(),
                atAll, attachDetail, onlyManual
            )
        ) {
            ToastUtils.showShort("保存失败，请重试")
            return
        }
        ToastUtils.showShort("正在发送…")
        Thread {
            val result = PushSettings.sendTest(applicationContext)
            runOnUiThread {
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
