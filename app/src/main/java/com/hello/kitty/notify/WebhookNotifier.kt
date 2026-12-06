package com.hello.kitty.notify

import android.content.Context
import android.util.Log
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * 打卡结果推送到群机器人（企业微信 / 钉钉）。
 *
 * 两者都是「POST 一个 JSON 到 webhook 地址」，区别只在 payload 结构：
 *   企业微信 {"msgtype":"text","text":{"content":"..."}}
 *   钉钉     {"msgtype":"text","text":{"content":"..."}}
 * 结构相同，因此按地址域名自动选择即可，不需要用户额外选类型。
 */
internal object WebhookNotifier {
    private const val TAG = "WebhookNotifier"
    private const val TIMEOUT_MS = 8_000

    /** 根据 webhook 地址判断机器人类型，仅用于展示与错误提示。 */
    fun kindOf(url: String): Kind = when {
        url.contains("qyapi.weixin.qq.com") -> Kind.WECOM
        url.contains("oapi.dingtalk.com") -> Kind.DINGTALK
        url.isBlank() -> Kind.NONE
        else -> Kind.CUSTOM
    }

    enum class Kind(val label: String) {
        NONE("未配置"),
        WECOM("企业微信"),
        DINGTALK("钉钉"),
        CUSTOM("自定义")
    }

    /**
     * 群机器人文本消息。企微与钉钉的文本结构一致，@ 提醒的字段名也一致：
     *   mentioned_list      被 @ 的成员（企微填 userid，钉钉填手机号）
     *   mentioned_mobile_list  被 @ 的手机号
     * 两者都是可选数组，留空即不 @。
     */
    fun textPayload(content: String, atMobiles: List<String> = emptyList(), atAll: Boolean = false): String {
        val mobiles = atMobiles.filter { it.isNotBlank() }
        val mention = buildString {
            if (mobiles.isNotEmpty()) {
                append(",\"mentioned_mobile_list\":[")
                append(mobiles.joinToString(",") { quote(it) })
                append("]")
            }
            if (atAll) append(",\"mentioned_list\":[\"@all\"]")
        }
        return """{"msgtype":"text","text":{"content":${quote(content)}$mention}}"""
    }

    /**
     * 发送一条文本消息。返回值说明结果，便于界面与日志直接展示。
     * 网络失败不会抛出：推送是附加能力，不能影响打卡主流程。
     */
    fun send(
        context: Context,
        url: String,
        title: String,
        body: String,
        atMobiles: List<String> = emptyList(),
        atAll: Boolean = false
    ): Result {
        if (url.isBlank()) return Result(false, "未配置 webhook")
        val content = buildString {
            if (title.isNotBlank()) append(title).append('\n')
            append(body)
        }
        val payload = textPayload(content, atMobiles, atAll)
        return try {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use { it.write(payload) }
            val code = connection.responseCode
            val text = (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            connection.disconnect()
            // 企微/钉钉都用 errcode 表达业务结果，0 才是成功。
            val businessOk = !text.contains("\"errcode\":") || text.contains("\"errcode\":0")
            val ok = code in 200..299 && businessOk
            val summary = "HTTP $code ${text.take(120)}".trim()
            if (!ok) Log.w(TAG, "推送失败: $summary") else Log.i(TAG, "推送成功: $summary")
            Result(ok, summary)
        } catch (error: Exception) {
            Log.w(TAG, "推送异常", error)
            Result(false, error.message ?: error.javaClass.simpleName)
        }
    }

    /** 最小 JSON 字符串转义，避免引号与换行破坏 payload。 */
    private fun quote(value: String): String {
        val sb = StringBuilder("\"")
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    data class Result(val ok: Boolean, val detail: String)
}
