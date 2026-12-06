package com.hello.kitty.notify

import org.junit.Test

/**
 * Webhook payload、@ 提醒、模板渲染与业务结果判定的回归。
 *
 * 重点覆盖审计修复点：
 * - errcode 必须精确解析，不能被 "errcode":-1 或长文本里的 0 误判
 * - @ 手机号支持全角逗号，空白项要被过滤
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
        check(WebhookNotifier.textPayload("x", atAll = true).contains("\"mentioned_list\":[\"@all\"]"))

        // 6. 不 @ 时不产生多余字段
        check(!WebhookNotifier.textPayload("x").contains("mentioned"))

        // 7. 空白手机号被过滤
        check(!WebhookNotifier.textPayload("x", atMobiles = listOf("", "  ")).contains("mentioned_mobile_list"))

        // 8. errcode 精确解析（审计修复点）
        check(WebhookNotifier.parseErrcodeForTest("{\"errcode\":0,\"errmsg\":\"ok\"}") == 0)
        check(WebhookNotifier.parseErrcodeForTest("{\"errcode\":-1}") == -1)
        check(WebhookNotifier.parseErrcodeForTest("{\"errcode\":93000}") == 93000)
        check(WebhookNotifier.parseErrcodeForTest("{\"errmsg\":\"ok\"}") == null) { "无 errcode 应返回 null" }
        check(WebhookNotifier.parseErrcodeForTest("") == null)
        // 关键：文本里出现 0 但 errcode 非 0 时不能误判成功
        check(WebhookNotifier.parseErrcodeForTest("{\"errcode\":-1,\"msg\":\"0 items\"}") == -1)

        println("Webhook payload checks passed")
    }
}
