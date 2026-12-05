package com.hello.kitty.root

import org.junit.Test

/**
 * 遮挡判定必须 fail-closed：拿不到焦点、拿不到窗口列表、解析失败，都不能当成"无遮挡"。
 * 这三条是 2.1.15 那两次误点的根因，回归里固定住。
 */
class ObscuredByFailClosedTest {
    @Test
    fun run() {
        val home = PunchTargetGuard.HOME
        val cleanDump = """
            Window #0 Window{2c9f4d u0 com.alibaba.android.rimet/com.alibaba.android.rimet.biz.LaunchHomeActivity}
              mDisplayId=0 mFrame=[0,0][1080,2400] mHasSurface=true
              package=com.alibaba.android.rimet
              frame=[0,0][1080,2400]
        """.trimIndent()

        // 1. 空焦点：必须拦截，不能放行
        val blankFocus = PunchTargetGuard.obscuredBy(cleanDump, "", home, 540, 1480)
        check(blankFocus != null) { "空焦点必须拦截，实际放行" }

        // 2. 焦点在别的应用：必须拦截
        val otherFocus = PunchTargetGuard.obscuredBy(
            cleanDump, "Window{1 u0 com.tencent.mm/com.tencent.mm.ui.LauncherUI}", home, 540, 1480
        )
        check(otherFocus != null) { "焦点非钉钉必须拦截" }

        // 3. 空窗口列表：必须拦截
        check(PunchTargetGuard.obscuredBy("", "Window{x u0 com.alibaba.android.rimet/Home}", home, 540, 1480) != null) {
            "空窗口列表必须拦截"
        }

        // 4. 无法解析的窗口列表：必须拦截
        check(PunchTargetGuard.obscuredBy("garbage output", "Window{x u0 com.alibaba.android.rimet/Home}", home, 540, 1480) != null) {
            "无法解析的窗口列表必须拦截"
        }

        println("Obscured-by fail-closed checks passed")
    }
}
