package com.hello.kitty.ui

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.text.method.DigitsKeyListener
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
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.schedule.ScheduleViews
import com.hello.kitty.schedule.WeeklySchedule

class ScheduleActivity : AppCompatActivity() {
    private lateinit var scheduler: AttendanceScheduler
    private lateinit var ui: ScheduleViews
    private lateinit var content: LinearLayout
    private lateinit var footer: LinearLayout
    private lateinit var drafts: Array<String>
    private val fields = mutableListOf<EditText>()
    private var days = 0
    private var leaveDays = 3
    private var editingPause = false
    private var showLeave = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ScheduleViews(this)
        scheduler = AttendanceScheduler(this)
        showLeave = intent.getBooleanExtra(EXTRA_LEAVE, false)
        days = savedInstanceState?.getInt("days") ?: scheduler.days
        drafts = savedInstanceState?.getStringArray("drafts") ?: scheduler.times.map { if (it < 0) "" else ui.time(it) }.toTypedArray()
        leaveDays = savedInstanceState?.getInt("leaveDays") ?: 3
        editingPause = savedInstanceState?.getBoolean("editingPause") ?: false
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
            addView(ui.button("‹", false) { finish() }.apply { contentDescription = "返回" },
                LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)))
            addView(ui.text(if (showLeave) "请假暂停" else "每周排班", 25, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(12) })
        }, ui.block(0, 16))
        content = ui.column()
        root.addView(ScrollView(this).apply {
            isFillViewport = false
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        footer = ui.column()
        root.addView(footer, ui.block(8))
        setContentView(root)
        render()
        val slot = intent.getIntExtra(EXTRA_SLOT, -1)
        if (!showLeave && savedInstanceState == null && slot in fields.indices) {
            val field = fields[slot]
            field.requestFocus()
            field.post { getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("days", days)
        captureDrafts()
        outState.putStringArray("drafts", drafts)
        outState.putInt("leaveDays", leaveDays)
        outState.putBoolean("editingPause", editingPause)
    }

    private fun render() {
        content.removeAllViews()
        footer.removeAllViews()
        if (showLeave) renderLeave() else renderSchedule()
    }

    private fun renderSchedule() {
        content.addView(ui.heading("重复星期", "北京时间 · UTC+8"), ui.block(4, 12))
        val weekdays = LinearLayout(this)
        for ((index, name) in ScheduleViews.DAYS.withIndex()) {
            val flag = 1 shl index
            weekdays.addView(choice(name.last().toString(), days and flag != 0) {
                captureDrafts()
                days = days xor flag
                render()
            }.apply { contentDescription = "$name，${if (days and flag != 0) "已选" else "未选"}" },
                chipLayout(index))
        }
        content.addView(weekdays, ui.block(0, 12))
        content.addView(ui.text("所选星期共用下面的打卡时间。", 14, ScheduleViews.MUTED), ui.block(0, 25))
        content.addView(ui.text("每日打卡时间", 17, bold = true), ui.block(0, 10))
        val list = ui.card(padding = 12)
        fields.clear()
        for ((index, label) in ScheduleViews.SLOTS.withIndex()) {
            if (index > 0) list.addView(ui.divider())
            val field = EditText(this).apply {
                setSingleLine()
                keyListener = DigitsKeyListener.getInstance("0123456789:：")
                setRawInputType(InputType.TYPE_CLASS_NUMBER)
                hint = "HH:mm"
                contentDescription = "$label，24 小时时间"
                setText(drafts[index])
                setSelectAllOnFocus(true)
                gravity = Gravity.CENTER
                imeOptions = if (index == drafts.lastIndex) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
                setOnEditorActionListener { _, action, _ ->
                    when (action) {
                        EditorInfo.IME_ACTION_NEXT -> fields.getOrNull(index + 1)?.requestFocus() ?: false
                        EditorInfo.IME_ACTION_DONE -> { saveSchedule(); true }
                        else -> false
                    }
                }
            }
            fields.add(field)
            list.addView(LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(ui.text(label, 16), LinearLayout.LayoutParams(0, -2, 1f))
                addView(field, LinearLayout.LayoutParams(ui.dp(104), ui.dp(52)))
            })
        }
        content.addView(list)
        content.addView(ui.text("按 24 小时制输入，例如 830 或 18:30。留空可停用该项。", 14, ScheduleViews.MUTED), ui.block(14, 10))
        footer.addView(ui.button("保存排班") { saveSchedule() })
    }

    private fun captureDrafts() {
        fields.forEachIndexed { index, field -> drafts[index] = field.text.toString() }
    }

    private fun saveSchedule() {
        captureDrafts()
        val times = IntArray(drafts.size) { -1 }
        for ((index, value) in drafts.withIndex()) {
            if (value.isEmpty()) continue
            val match = TIME_PATTERN.matchEntire(value)
            val hour = match?.groupValues?.get(1)?.toIntOrNull()
            val minute = match?.groupValues?.get(2)?.toIntOrNull()
            if (hour == null || hour !in 0..23 || minute == null || minute !in 0..59) {
                fields[index].requestFocus()
                fields[index].error = "请输入 00:00 到 23:59 的时间"
                return
            }
            times[index] = hour * 60 + minute
        }
        when {
            days == 0 -> ToastUtils.showShort("请至少选择一个星期")
            times.all { it < 0 } -> ToastUtils.showShort("请至少设置一个打卡时间")
            times.filter { it >= 0 }.let { it.size != it.toSet().size } -> ToastUtils.showShort("打卡时间不能重复")
            else -> {
                // Keep the editor open when the write failed: closing it would leave the user
                // believing the new schedule is in force while the old one is still armed.
                if (scheduler.saveSchedule(days, times)) {
                    finish()
                } else {
                    ToastUtils.showShort("保存排班失败，请重试")
                }
            }
        }
    }

    private fun renderLeave() {
        val now = System.currentTimeMillis()
        val active = scheduler.pauseUntil > now
        if (active && !editingPause) {
            content.addView(ui.card(ScheduleViews.AMBER_BG).apply {
                addView(ui.text("请假暂停中", 17, ScheduleViews.AMBER, true))
                addView(ui.text("${ui.date(scheduler.pauseUntil)} 自动恢复", 22, bold = true), ui.block(12, 8))
                addView(ui.text("北京时间 · UTC+8", 14, ScheduleViews.MUTED))
                if (!scheduler.enabled) addView(ui.text("总开关已关闭，需手动开启后执行。", 14, ScheduleViews.MUTED), ui.block(8))
            })
            footer.addView(ui.button("调整暂停天数", false) {
                editingPause = true
                render()
            }, ui.block(0, 8))
            footer.addView(ui.button("立即结束暂停") {
                scheduler.pauseUntil = 0
                finish()
            })
            return
        }
        content.addView(ui.card().apply {
            addView(ui.text("暂停自动打卡", 17, bold = true))
            addView(ui.text("从现在起暂停，今天算第 1 天。到期后按排班执行。", 14, ScheduleViews.MUTED), ui.block(8))
            if (!scheduler.enabled) addView(ui.text("总开关已关闭，需手动开启后执行。", 14, ScheduleViews.MUTED), ui.block(8))
        }, ui.block(0, 24))
        content.addView(ui.text("暂停天数", 17, bold = true), ui.block(0, 10))
        val presets = listOf(1, 2, 3, 7)
        content.addView(LinearLayout(this).apply {
            presets.forEachIndexed { index, count ->
                addView(choice("$count 天", leaveDays == count) {
                    leaveDays = count
                    render()
                }, chipLayout(index))
            }
        }, ui.block(0, 12))
        content.addView(ui.card(padding = 0).apply {
            addView(ui.row("自定义天数", if (leaveDays in presets) "" else "$leaveDays 天") { customDays() })
        }, ui.block(0, 20))
        content.addView(ui.card(ScheduleViews.PALE).apply {
            addView(ui.text("预计恢复 · 北京时间", 13, ScheduleViews.BLUE, true))
            addView(ui.text(ui.date(WeeklySchedule.pauseUntil(now, leaveDays)), 23, bold = true), ui.block(8))
        })
        footer.addView(ui.button("确认暂停 $leaveDays 天") {
            scheduler.pauseUntil = WeeklySchedule.pauseUntil(System.currentTimeMillis(), leaveDays)
            finish()
        })
    }

    private fun customDays() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1–365"
            setSingleLine()
        }
        val dialog = AlertDialog.Builder(this).setTitle("自定义天数")
            .setView(ui.column().apply {
                setPadding(ui.dp(24), 0, ui.dp(24), 0)
                addView(input)
            }).setNegativeButton("取消", null).setPositiveButton("确定", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text.toString().toIntOrNull()
            if (value == null || value !in 1..365) {
                input.error = "请输入 1 到 365 天"
            } else {
                leaveDays = value
                dialog.dismiss()
                render()
            }
        }
    }

    private fun choice(label: String, selected: Boolean, action: () -> Unit) =
        ui.button(label, selected, action).apply {
            setPadding(0, 0, 0, 0)
            minimumWidth = 0
            minWidth = 0
            isSelected = selected
        }

    private fun chipLayout(index: Int) = LinearLayout.LayoutParams(0, ui.dp(48), 1f).apply {
        if (index > 0) marginStart = ui.dp(5)
    }

    companion object {
        private val TIME_PATTERN = Regex("([0-9]{1,2})[:：]?([0-9]{2})")
        const val EXTRA_SLOT = "edit_slot"
        const val EXTRA_LEAVE = "edit_leave"
    }
}
