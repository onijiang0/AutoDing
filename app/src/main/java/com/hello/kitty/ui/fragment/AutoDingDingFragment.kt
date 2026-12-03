package com.hello.kitty.ui.fragment

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.blankj.utilcode.util.ToastUtils
import com.drake.channel.receiveEvent
import com.hello.kitty.R
import com.hello.kitty.root.RootPunchRunner
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.ui.ScheduleActivity
import com.hello.kitty.ui.WelcomeActivity
import com.hello.kitty.schedule.ScheduleViews
import com.hello.kitty.utils.SendMailUtil
import com.hello.kitty.utils.Utils

class AutoDingDingFragment : Fragment(R.layout.fragment_day) {
    private val handler = Handler(Looper.getMainLooper())
    private var displayedStatus: Triple<Long, Boolean, Boolean>? = null
    private val refreshStatus = object : Runnable {
        override fun run() {
            val scheduler = AttendanceScheduler(requireContext())
            if (displayedStatus != statusOf(scheduler)) render(scheduler)
            handler.postDelayed(this, 5_000)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        receiveEvent<String> { notification ->
            val context = context ?: return@receiveEvent
            if (!RootPunchRunner.isRunning) {
                context.startActivity(Intent(context, WelcomeActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val email = Utils.readEmailAddress()
            if (email.isEmpty()) {
                ToastUtils.showShort("收件邮箱未设置")
            } else if (notification.isNotEmpty()) {
                SendMailUtil.send(email, notification)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val scheduler = AttendanceScheduler(requireContext())
        scheduler.refresh()
        render(scheduler)
        handler.postDelayed(refreshStatus, 5_000)
    }

    override fun onPause() {
        handler.removeCallbacks(refreshStatus)
        super.onPause()
    }

    private fun statusOf(scheduler: AttendanceScheduler) = Triple(
        scheduler.plannedAt,
        scheduler.pauseUntil > System.currentTimeMillis(),
        scheduler.hasExactPermission()
    )

    private fun render(scheduler: AttendanceScheduler) {
        val container = view?.findViewById<ViewGroup>(R.id.scheduleContent) ?: return
        val ui = ScheduleViews(container.context)
        container.removeAllViews()
        val page = ui.column()
        container.addView(page)
        page.addView(ui.column().apply {
            addView(ui.text("定时打卡", 30, bold = true))
            addView(ui.text("北京时间 · UTC+8", 13, ScheduleViews.MUTED), ui.block(3))
        }, ui.block(0, 16))
        val card = ui.card(ScheduleViews.INK)
        page.addView(card, ui.block(0, 20))
        val toggle = ui.toggle("自动打卡", scheduler.enabled)
        card.addView(toggle)
        val currentStatus = statusOf(scheduler)
        displayedStatus = currentStatus
        val (planned, paused, permitted) = currentStatus
        val status = when {
            !scheduler.enabled -> "自动打卡已关闭"
            paused -> "请假暂停中"
            !permitted -> "需要精确闹钟权限"
            planned == 0L -> "等待配置排班"
            else -> "下次计划 · 北京时间"
        }
        val detail = when {
            !scheduler.enabled -> "手动开启后恢复"
            paused -> "${ui.date(scheduler.pauseUntil)} 恢复"
            !permitted -> "允许后按排班执行"
            planned == 0L -> "请设置星期和时间"
            else -> ui.date(planned)
        }
        val summary = ui.column().apply {
            addView(ui.text(status, 13, 0xFFBCD0FF.toInt()), ui.block(8, 4))
            val link = scheduler.enabled && !paused && permitted && planned == 0L
            addView(ui.text(if (link) "$detail  ›" else detail, 25, ScheduleViews.WHITE, true))
            if (link) ui.click(this, "$detail，进入每周排班") { openSettings(false) }
        }
        card.addView(summary)
        toggle.setOnCheckedChangeListener { _, checked ->
            scheduler.enabled = checked
            // If the write failed the switch would show a state the alarms do not follow; put the
            // control back where it actually is instead of leaving the user misled.
            if (scheduler.enabled != checked) {
                ToastUtils.showShort("保存总开关失败，请重试")
                toggle.isChecked = scheduler.enabled
            }
            render(scheduler)
        }
        if (scheduler.enabled && !permitted) {
            page.addView(ui.button("授予精确闹钟权限", false) {
                val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:${requireContext().packageName}"))
                try {
                    startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    ToastUtils.showShort("请在系统设置中开启精确闹钟权限")
                }
            }, ui.block(0, 16))
        }
        page.addView(ui.heading("每日打卡时间", ui.days(scheduler.days)), ui.block(0, 10))
        val times = ui.card(padding = 0)
        scheduler.times.forEachIndexed { index, minute ->
            if (index > 0) times.addView(ui.divider())
            times.addView(ui.row(ScheduleViews.SLOTS[index], ui.time(minute)) { openSettings(false, index) })
        }
        page.addView(times, ui.block(0, 20))
        page.addView(ui.text("排班与暂停", 18, bold = true), ui.block(0, 10))
        val menu = ui.card(padding = 0)
        menu.addView(ui.menu("每周排班", "修改星期与打卡时间", false) { openSettings(false) })
        menu.addView(ui.divider())
        menu.addView(ui.menu("请假暂停", if (paused) "暂停中 · 可提前恢复" else "暂停指定天数，到期恢复", true) { openSettings(true) })
        page.addView(menu)
    }

    private fun openSettings(leave: Boolean, slot: Int = -1) {
        startActivity(Intent(requireContext(), ScheduleActivity::class.java)
            .putExtra(ScheduleActivity.EXTRA_LEAVE, leave)
            .putExtra(ScheduleActivity.EXTRA_SLOT, slot))
    }
}
