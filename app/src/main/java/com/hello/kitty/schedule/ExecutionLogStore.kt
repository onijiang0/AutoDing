package com.hello.kitty.schedule

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal object ExecutionLogStore {
    private const val PREF_NAME = "attendance_logs"
    private const val KEY_LOGS = "entries"
    private const val MAX_ENTRIES = 20

    fun append(
        context: Context,
        source: String,
        target: String,
        succeeded: Boolean,
        summary: String,
        detail: String
    ) {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val array = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]")) }.getOrDefault(JSONArray())
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
        }.format(Date())
        val item = JSONObject().apply {
            put("time", stamp)
            put("source", source)
            put("target", target)
            put("succeeded", succeeded)
            put("summary", summary)
            put("detail", detail)
        }
        val next = JSONArray()
        next.put(item)
        for (i in 0 until minOf(array.length(), MAX_ENTRIES - 1)) {
            next.put(array.get(i))
        }
        prefs.edit().putString(KEY_LOGS, next.toString()).commit()
        if (succeeded) {
            AttendanceFailureNotification.cancel(context.applicationContext)
        } else {
            AttendanceFailureNotification.post(context.applicationContext, source, target, summary)
        }
    }

    fun readFormatted(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val array = runCatching { JSONArray(prefs.getString(KEY_LOGS, "[]")) }.getOrDefault(JSONArray())
        if (array.length() == 0) return "暂无自动执行日志"
        val sb = StringBuilder()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val summary = obj.optString("summary")
            val status = when {
                summary.startsWith("已发送一次圆区点击") -> "圆区已点击·待本人确认"
                obj.optBoolean("succeeded") -> "成功"
                else -> "未确认/失败"
            }
            sb.append("[").append(obj.optString("time")).append("] ")
                .append(obj.optString("source")).append(" · ")
                .append(obj.optString("target")).append(" → ").append(status).append('\n')
                .append(obj.optString("summary")).append('\n')
            val detail = obj.optString("detail").trim()
            if (detail.isNotEmpty()) {
                sb.append(detail).append('\n')
            }
            if (i < array.length() - 1) sb.append("\n────────────────\n\n")
        }
        return sb.toString()
    }

    fun clear(context: Context) {
        context.applicationContext
            .getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LOGS)
            .apply()
    }
}
