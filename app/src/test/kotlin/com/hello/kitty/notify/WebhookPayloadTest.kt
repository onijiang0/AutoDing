package com.hello.kitty.notify

import org.junit.Test

/**
 * Webhook payload 与地址识别的回归。
 *
 * 关键点：企业微信与钉钉的文本消息结构一致，都必须是
 * {"msgtype":"text","text":{"content":"..."}}，
 * 且用户内容里的引号/换行不能破坏 JSON，否则机器人会拒收。
 */
class WebhookPayloadTest {
    @Test
    fun run() {
        // 1. 地址识别
        check(WebhookNotifier.kindOf("https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=x") == WebhookNotifier.Kind.WECOM)
        check(WebhookNotifier.kindOf("https://oapi.dingtalk.com/robot/send?access_token=x") == WebhookNotifier.Kind.DINGTALK)
        check(WebhookNotifier.kindOf("") == WebhookNotifier.Kind.NONE)
        check(WebhookNotifier.kindOf("https://example.com/hook") == WebhookNotifier.Kind.CUSTOM)

        // 2. payload 结构与转义
        val payload = WebhookNotifier.buildPayloadForTest("a\"b\nc")
        check(payload.startsWith("{\"msgtype\":\"text\",\"text\":{\"content\":")) { "结构不符: $payload" }
        check(!payload.contains("\n")) { "换行必须转义为 \\n，实际含真实换行" }
        check(payload.contains("\\\"")) { "引号必须转义" }
        check(payload.endsWith("}}")) { "必须以 }} 结尾" }

        // 3. 中文与 emoji 原样保留（不转成 \\u）
        val cn = WebhookNotifier.buildPayloadForTest("打卡成功 ✅")
        check(cn.contains("打卡成功 ✅")) { "中文与 emoji 不应被转义: $cn" }

        // 4. 空内容也要生成合法结构
        val empty = WebhookNotifier.buildPayloadForTest("")
        check(empty == "{\"msgtype\":\"text\",\"text\":{\"content\":\"\"}}") { "空内容结构: $empty" }

        println("Webhook payload checks passed")
    }
}
