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
 * 版式与「每周排班」保持一致：标题栏 + 分区标题 + 卡片 + 底部按钮，
 * 只推送本应用自己的打卡结果，不需要通知使用权。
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
        // 标题栏与排班页一致：小返回按钮 + 25sp 粗体标题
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

        // —— 开关区 ——
        content.addView(ui.heading("推送开关", "打卡结束后发到群里"), ui.block(4, 12))
        val switches = ui.card(padding = 4)
        switches.addView(ui.toggleRow("启用推送", enabled) {
            enabled = !enabled
            render()
        })
        switches.addView(ui.divider())
        switches.addView(ui.toggleRow("推送成功结果", notifySuccess) {
            notifySuccess = !notifySuccess
            render()
        })
        switches.addView(ui.divider())
        switches.addView(ui.toggleRow("推送失败结果", notifyFailure) {
            notifyFailure = !notifyFailure
            render()
        })
        content.addView(switches, ui.block(0, 18))

        // —— 地址区 ——
        content.addView(ui.heading("Webhook 地址", "企业微信 / 钉钉"), ui.block(0, 18))
        val urlCard = ui.card(padding = 14)
        urlField = EditText(this).apply {
            setText(PushSettings.url(this@PushSettingsActivity))
            hint = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(false)
            minLines = 2
            textSize = 13f
            setTextColor(ScheduleViews.INK)
            setHintTextColor(ScheduleViews.MUTED)
            setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
            background = ui.rounded(ScheduleViews.BACKGROUND, 10, ScheduleViews.LINE)
        }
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

        // —— 上次结果 ——
        val lastResult = PushSettings.lastResult(this)
        if (lastResult.isNotBlank()) {
            val at = PushSettings.lastAt(this)
            content.addView(ui.heading("上次推送", if (at > 0) formatTime(at) else ""), ui.block(0, 18))
            content.addView(ui.card(padding = 14).apply {
                addView(ui.text(lastResult, 13, ScheduleViews.INK))
            })
        }

        content.addView(
            ui.text(
                "只推送本应用的打卡结果，不读取其它应用的通知。\n" +
                    "推送失败不影响打卡，失败原因显示在「上次推送」。",
                13, ScheduleViews.MUTED
            ),
            ui.block(0, 18)
        )

        footer.addView(ui.button("发送测试消息", false) { sendTest() }, ui.block(0, 8))
        footer.addView(ui.button("保存", true) { save() })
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
        if (!PushSettings.save(this, enabled, url, notifySuccess, notifyFailure)) {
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
