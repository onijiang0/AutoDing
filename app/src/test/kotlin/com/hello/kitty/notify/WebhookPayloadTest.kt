package com.hello.kitty.notify

import org.junit.Test

/**
 * Webhook payload、@ 提醒与模板渲染的回归。
 *
 * 关键点：企业微信与钉钉的文本消息结构一致，都是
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

        // 2. 基础 payload 与转义
        val payload = WebhookNotifier.textPayload("a\"b\nc")
        check(payload.startsWith("{\"msgtype\":\"text\",\"text\":{\"content\":")) { "结构不符: $payload" }
        check(!payload.contains("\n")) { "换行必须转义" }
        check(payload.contains("\\\"")) { "引号必须转义" }

        // 3. 中文与 emoji 原样保留
        check(WebhookNotifier.textPayload("打卡成功 ✅").contains("打卡成功 ✅"))

        // 4. @ 手机号
        val at = WebhookNotifier.textPayload("x", atMobiles = listOf("13800000000", "13900000000"))
        check(at.contains("\"mentioned_mobile_list\":[\"13800000000\",\"13900000000\"]")) { "手机号 @: $at" }

        // 5. @所有人
        val all = WebhookNotifier.textPayload("x", atAll = true)
        check(all.contains("\"mentioned_list\":[\"@all\"]")) { "@所有人: $all" }

        // 6. 不 @ 时不产生多余字段
        val plain = WebhookNotifier.textPayload("x")
        check(!plain.contains("mentioned")) { "无 @ 时不应有 mentioned 字段: $plain" }

        // 7. 空白手机号被过滤
        val blank = WebhookNotifier.textPayload("x", atMobiles = listOf("", "  "))
        check(!blank.contains("mentioned_mobile_list")) { "空白号码应被过滤: $blank" }

        // 8. 模板渲染：所有变量都被替换
        val rendered = PushSettings.renderTemplate(
            template = PushSettings.DEFAULT_TEMPLATE,
            succeeded = true, source = "定时打卡", target = "上班打卡",
            summary = "已点击", detail = "明细", next = "12-07 07:40"
        )
        check(rendered.contains("✅ 打卡成功")) { "状态未替换: $rendered" }
        check(rendered.contains("定时打卡") && rendered.contains("上班打卡")) { "来源/目标未替换: $rendered" }
        check(rendered.contains("已点击")) { "说明未替换: $rendered" }
        check(!rendered.contains("{time}") && !rendered.contains("{status}")) { "仍有未替换变量: $rendered" }

        // 9. 失败状态与未知变量
        val fail = PushSettings.renderTemplate(
            template = "{status} {unknown}", succeeded = false, source = "", target = "",
            summary = "", detail = "", next = ""
        )
        check(fail.contains("❌ 打卡失败")) { "失败状态: $fail" }
        check(fail.contains("{unknown}")) { "未知变量应原样保留，便于发现拼写错误: $fail" }

        // 10. 默认模板包含关键变量
        for (v in listOf("{status}", "{time}", "{source}", "{target}", "{summary}")) {
            check(PushSettings.DEFAULT_TEMPLATE.contains(v)) { "默认模板缺少 $v" }
        }

        println("Webhook payload checks passed")
    }
}
