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
 * 只推送本应用自己的打卡结果，不做通用通知转发，因此不需要「通知使用权」。
 */
class PushSettingsActivity : AppCompatActivity() {
    private lateinit var ui: ScheduleViews
    private lateinit var content: LinearLayout
    private lateinit var footer: LinearLayout
    private lateinit var urlField: EditText
    private var enabled = false
    private var notifySuccess = true
    private var notifyFailure = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ScheduleViews(this)
        enabled = PushSettings.isEnabled(this)
        notifySuccess = PushSettings.notifySuccess(this)
        notifyFailure = PushSettings.notifyFailure(this)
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
                ui.button("‹", false) { finish() }.apply { contentDescription = "返回" },
                LinearLayout.LayoutParams(ui.dp(48), ui.dp(48))
            )
            addView(
                ui.text("结果推送", 25, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(12) }
            )
        }, ui.block(0, 12))
        content = ui.column()
        footer = ui.column()
        root.addView(
            ScrollView(this).apply {
                isFillViewport = true
                addView(content, ViewGroup.LayoutParams(-1, -2))
            },
            LinearLayout.LayoutParams(-1, 0, 1f)
        )
        root.addView(footer, ui.block(8))
        setContentView(root)
        render()
    }

    private fun render() {
        content.removeAllViews()
        footer.removeAllViews()

        content.addView(ui.heading("推送开关", "打卡结束后把结果发到群里"), ui.block(4, 12))
        val card = ui.card(padding = 4)
        card.addView(ui.row("启用推送", if (enabled) "已开启" else "已关闭") {
            enabled = !enabled
            render()
        }, ui.block(0, 0))
        card.addView(ui.divider())
        card.addView(ui.row("推送成功结果", if (notifySuccess) "推送" else "不推送") {
            notifySuccess = !notifySuccess
            render()
        })
        card.addView(ui.divider())
        card.addView(ui.row("推送失败结果", if (notifyFailure) "推送" else "不推送") {
            notifyFailure = !notifyFailure
            render()
        })
        content.addView(card, ui.block(0, 16))

        content.addView(ui.heading("Webhook 地址", "企业微信 / 钉钉群机器人"), ui.block(0, 16))
        val urlCard = ui.card(padding = 14)
        urlField = EditText(this).apply {
            setText(PushSettings.url(this@PushSettingsActivity))
            hint = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(false)
            minLines = 2
            textSize = 13f
            setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10))
            background = ui.rounded(ScheduleViews.WHITE, 10, ScheduleViews.MUTED)
        }
        urlCard.addView(urlField, LinearLayout.LayoutParams(-1, -2))
        urlCard.addView(
            ui.text(
                "企业微信：群设置 → 群机器人 → 添加 → 复制 Webhook 地址\n" +
                    "钉钉：群设置 → 智能群助手 → 添加机器人 → 自定义 → 复制 Webhook",
                13, ScheduleViews.MUTED
            ),
            ui.block(8, 0)
        )
        content.addView(urlCard, ui.block(0, 8))

        val lastResult = PushSettings.lastResult(this)
        val lastAt = PushSettings.lastAt(this)
        if (lastResult.isNotBlank()) {
            content.addView(
                ui.text("上次推送：${if (lastAt > 0) formatTime(lastAt) + " · " else ""}$lastResult", 13, ScheduleViews.MUTED),
                ui.block(0, 12)
            )
        }

        content.addView(ui.text(
            "只推送本应用的打卡结果，不读取其它应用的通知，无需通知使用权。\n" +
                "推送失败不会影响打卡，失败原因显示在「上次推送」里。",
            13, ScheduleViews.MUTED
        ), ui.block(0, 16))

        footer.addView(ui.button("发送测试消息") { sendTest() }, ui.block(0, 8))
        footer.addView(ui.button("保存", primary = true) { save() })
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
        val ok = PushSettings.save(this, enabled, url, notifySuccess, notifyFailure)
        if (!ok) {
            ToastUtils.showShort("保存失败，请重试")
            return
        }
        ToastUtils.showShort("已保存")
        render()
    }

    private fun sendTest() {
        val url = urlField.text?.toString().orEmpty().trim()
        if (url.isBlank()) {
            ToastUtils.showShort("请先填写 Webhook 地址")
            return
        }
        // 测试前先把当前输入落盘，避免用户改了地址却没保存就测试。
        if (!PushSettings.save(this, enabled, url, notifySuccess, notifyFailure)) {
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
