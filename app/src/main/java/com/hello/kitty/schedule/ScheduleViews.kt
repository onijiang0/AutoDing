package com.hello.kitty.schedule

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal class ScheduleViews(private val context: Context) {
    fun dp(value: Int) = (context.resources.displayMetrics.density * value + 0.5f).toInt()

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun block(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        setMargins(0, dp(top), 0, dp(bottom))
    }

    fun text(value: String, size: Int, color: Int = INK, bold: Boolean = false) = TextView(context).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size.toFloat())
        setTextColor(color)
        if (bold) setTypeface(null, Typeface.BOLD)
    }

    fun rounded(color: Int, radius: Int = 16, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    fun card(color: Int = WHITE, padding: Int = 16) = column().apply {
        background = rounded(color, 19)
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    /**
     * 开关统一走系统默认配色，与 fragment_settings.xml 里的 SwitchCompat 保持一致。
     * 之前这里自定义了 track/thumb 颜色，导致同一应用里出现两种蓝色开关。
     */
    fun toggle(value: String, enabled: Boolean) = SwitchCompat(context).apply {
        text = value
        textSize = 17f
        minHeight = dp(48)
        isChecked = enabled
    }

    /**
     * 左标题 + 右开关的整行，供设置类页面复用。
     * 与 row() 的区别是右侧是可切换控件而不是文字，点击整行即可切换。
     */
    fun toggleRow(title: String, checked: Boolean, onChange: (Boolean) -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54)
        setPadding(dp(16), dp(9), dp(16), dp(9))
        addView(text(title, 16), LinearLayout.LayoutParams(0, -2, 1f))
        val switch = toggle("", checked).apply {
            minWidth = dp(44)
            setPadding(0, 0, 0, 0)
            isClickable = false
            isFocusable = false
        }
        addView(switch)
        click(this, "$title，${if (checked) "已开启" else "已关闭"}") {
            val next = !switch.isChecked
            switch.isChecked = next
            onChange(next)
        }
    }

    fun divider() = View(context).apply {
        setBackgroundColor(LINE)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
        }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun heading(title: String, subtitle: String) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(text(title, 18, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        addView(text(subtitle, 13, MUTED))
    }

    fun row(title: String, value: String, action: (() -> Unit)? = null) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(50)
        setPadding(dp(16), dp(9), dp(16), dp(9))
        addView(text(title, 16), LinearLayout.LayoutParams(0, -2, 1f))
        addView(text(value, 16, if (action == null) INK else BLUE, true))
        if (action != null) {
            addView(chevron())
            click(this, "$title，$value", action)
        }
    }

    fun menu(title: String, subtitle: String, pause: Boolean, action: () -> Unit) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(74)
        setPadding(dp(16), dp(9), dp(16), dp(9))
        val symbol = text(if (pause) "Ⅱ" else "▦", 20, if (pause) AMBER else BLUE, true).apply {
            gravity = Gravity.CENTER
            background = rounded(if (pause) AMBER_BG else PALE, 12)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(symbol, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })
        addView(column().apply {
            addView(text(title, 16, bold = true))
            addView(text(subtitle, 13, MUTED), block(3))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(chevron())
        click(this, "$title，$subtitle", action)
    }

    private fun chevron() = text("›", 23, MUTED).apply {
        setPadding(dp(10), 0, 0, 0)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    /**
     * 标题栏返回按钮：无边框、透明背景，只留一个 ‹ 字形。
     * 之前复用 button() 会在按钮外再套一层描边方块，看起来像「方块里套方块」。
     */
    fun backButton(action: () -> Unit) = androidx.appcompat.widget.AppCompatButton(context).apply {
        text = "\u2039"
        textSize = 26f
        setTextColor(INK)
        setAllCaps(false)
        stateListAnimator = null
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = dp(44)
        setPadding(0, 0, 0, 0)
        background = null
        click(this, "返回", action)
    }

    fun button(label: String, primary: Boolean = true, action: () -> Unit) =
        androidx.appcompat.widget.AppCompatButton(context).apply {
            text = label
            textSize = 16f
            minimumHeight = dp(50)
            setTextColor(if (primary) WHITE else INK)
            setAllCaps(false)
            stateListAnimator = null
            background = rounded(if (primary) BLUE else WHITE, 14, if (primary) null else LINE)
            click(this, null, action)
        }

    /**
     * 绑定点击并做 400ms 防抖。
     *
     * 业务层仍需要自己的状态锁（异步期间禁用按钮），这里只是兜底：
     * 避免同一帧内的重复 ACTION_UP、或手抖误触导致同一动作执行两次。
     */
    fun click(view: View, label: String?, action: () -> Unit) {
        val ripple = TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
        view.foreground = context.getDrawable(ripple.resourceId)
        view.isFocusable = true
        view.contentDescription = label
        var lastClickAt = 0L
        view.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastClickAt < CLICK_DEBOUNCE_MS) return@setOnClickListener
            lastClickAt = now
            action()
        }
    }

    fun time(minute: Int): String = if (minute < 0) "未设置" else
        String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

    fun date(timestamp: Long): String = SimpleDateFormat("EEE MM月dd日 HH:mm", Locale.CHINA).apply {
        timeZone = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
    }.format(Date(timestamp))

    fun days(mask: Int): String = when (mask) {
        WeeklySchedule.DEFAULT_DAYS -> "周一至周六"
        127 -> "每天"
        0 -> "未选择星期"
        else -> DAYS.filterIndexed { index, _ -> mask and (1 shl index) != 0 }.joinToString("、")
    }

    companion object {
        val SLOTS = listOf("上午上班", "上午下班", "下午上班", "下午下班")
        val DAYS = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        const val BACKGROUND = 0xFFF4F6F8.toInt()
        const val WHITE = 0xFFFFFFFF.toInt()
        const val INK = 0xFF142339.toInt()
        const val MUTED = 0xFF596B7E.toInt()
        const val LINE = 0xFFDFE6ED.toInt()
        /** 点击防抖窗口，兼顾误触与正常连点操作。 */
        private const val CLICK_DEBOUNCE_MS = 400L
        const val BLUE = 0xFF2054D2.toInt()
        const val PALE = 0xFFEAF0FF.toInt()
        const val AMBER = 0xFF92501C.toInt()
        const val AMBER_BG = 0xFFFFF1DF.toInt()
    }
}
