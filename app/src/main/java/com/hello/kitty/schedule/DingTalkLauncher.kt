package com.hello.kitty.schedule

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.hello.kitty.utils.Constant
import java.util.concurrent.TimeUnit

internal object DingTalkLauncher {
    private const val TAG = "DingTalkLauncher"
    private const val ATTENDANCE_URI = "dingtalk://dingtalkclient/page/attendance"

    /**
     * Best-effort Root force-stop so DingTalk starts from a clean state without stale/frozen WebView windows.
     * Silently returns false if the app has not been granted Root.
     */
    fun tryForceStopDingTalk(): Boolean {
        return runCatching {
            val process = ProcessBuilder("su", "-c", "am force-stop ${Constant.DINGDING}")
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(2500L, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            val ok = process.exitValue() == 0
            Log.i(TAG, "Root 强停钉钉结果：$ok")
            ok
        }.getOrElse { error ->
            Log.d(TAG, "未启用 Root 强停钉钉：${error.message}")
            false
        }
    }

    /**
     * Launches DingTalk reliably via its standard launcher entry first, because DingTalk's
     * BokuiActivity deep-link trampoline frequently self-finishes on cold start.
     */
    fun launchAttendance(context: Context): String {
        val home = launchHome(context)
        if (home != "未找到钉钉应用") return home
        return launchDeepLink(context)
    }

    fun launchHome(context: Context): String {
        val launcher = context.packageManager.getLaunchIntentForPackage(Constant.DINGDING)
        if (launcher != null) {
            val started = runCatching {
                context.startActivity(
                    launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                )
                true
            }.getOrElse { error ->
                Log.w(TAG, "常规启动钉钉首页失败", error)
                false
            }
            if (started) return "常规启动钉钉首页"
        }
        return "未找到钉钉应用"
    }

    fun launchDeepLink(context: Context): String {
        val deepLink = Intent(Intent.ACTION_VIEW, Uri.parse(ATTENDANCE_URI)).apply {
            setPackage(Constant.DINGDING)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openedDeepLink = runCatching {
            context.startActivity(deepLink)
            true
        }.getOrElse { error ->
            Log.w(TAG, "深链直达考勤页失败", error)
            false
        }
        return if (openedDeepLink) "深链直达考勤页" else "未找到钉钉应用"
    }
}
