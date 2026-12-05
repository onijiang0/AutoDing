package com.hello.kitty.root

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import com.hello.kitty.utils.Constant
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal object RootShell {
    private const val TAG = "KittyRootShell"

    const val REQUEST_TOKEN = "com.hello.kitty.REQUEST_TOKEN"

    /** Signature-level permission shared with the LSPosed module (same APK signature). */
    private const val CONTROL_PERMISSION = "com.hello.kitty.permission.CONTROL"
    @Volatile private var canReadPrivateFiles = false

    data class Result(val ok: Boolean, val exitCode: Int, val output: String)

    internal fun exec(command: String, timeoutMs: Long = 5_000L): Result {
        return runCatching {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val outBuf = StringBuffer()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { br ->
                        val chunk = CharArray(2048)
                        var n: Int
                        while (br.read(chunk).also { n = it } != -1) {
                            if (outBuf.length < 262_144) outBuf.append(chunk, 0, n)
                        }
                    }
                }
            }.apply { start() }

            // Process.waitFor(long, TimeUnit) is API 26+; minSdk is 23.
            val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            } else {
                // Older devices: poll exitValue() (throws IllegalThreadStateException while alive)
                // instead of blocking forever.
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (runCatching { process.exitValue() }.isSuccess) break
                    Thread.sleep(50L)
                }
                runCatching { process.exitValue() }.isSuccess
            }
            if (!finished) {
                process.destroyForcibly()
                reader.join(200L)
                return Result(false, -1, outBuf.toString())
            }
            reader.join(400L)
            val code = process.exitValue()
            Result(code == 0, code, outBuf.toString().trim())
        }.getOrElse { err ->
            Log.w(TAG, "Root command failed: ${err.message}")
            Result(false, -1, err.message.orEmpty())
        }
    }

    /**
     * Accepts full root (uid 0) or KernelSU's ADB template (uid 2000 shell).
     * Shell level is enough for force-stop / input / am / dumpsys; private-file reads
     * fall back to the module's broadcast reply.
     */
    fun isRootAvailable(): Boolean {
        val r = exec("id -u", 3_000L)
        canReadPrivateFiles = r.ok && r.output.trim() == "0"
        return r.ok && r.output.trim() in setOf("0", "2000")
    }

    fun wakeScreen(): Boolean = exec("input keyevent KEYCODE_WAKEUP", 3_000L).ok

    /** Dismisses a non-secure keyguard directly via WindowManager without relying on touch gestures. */
    fun dismissKeyguard(): Boolean = exec("wm dismiss-keyguard", 3_000L).ok

    fun currentFocus(): String =
        exec("dumpsys window | grep 'mCurrentFocus=' | head -1", 3_000L).output.trim()

    fun windowDump(): String =
        exec(
            "dumpsys window windows | grep -E 'Window #|package=|fl=|touchable region=|Frames:|isOnScreen=|isVisible='",
            3_500L
        ).output

    fun collapseStatusBar(): Boolean = exec("cmd statusbar collapse", 2_500L).ok

    fun getGlobalSetting(key: String): String =
        exec("settings get global $key", 2_500L).output.trim()

    fun putGlobalSetting(key: String, value: String): Boolean =
        exec("settings put global $key $value", 2_500L).ok

    /** Root click; coordinates must be positive on-screen points. */
    fun tap(x: Int, y: Int): Boolean {
        if (x <= 0 || y <= 0) return false
        return exec("input tap $x $y", 3_000L).ok
    }

    /** Root swipe, mainly used to dismiss a non-secure swipe keyguard. */
    fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int, durationMs: Long = 300L): Boolean {
        if (fromX <= 0 || fromY <= 0 || toX <= 0 || toY <= 0) return false
        return exec("input swipe $fromX $fromY $toX $toY $durationMs", 5_000L).ok
    }

    /** Raw dumpsys line describing the currently resumed activity / focused window. */
    fun topActivity(): String {
        val result = exec(
            "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|^[[:space:]]*Resumed:' | head -1",
            3_000L
        )
        if (result.output.isNotBlank()) return result.output.trim()
        return exec("dumpsys window | grep 'mCurrentFocus=' | head -1", 3_000L).output.trim()
    }

    fun forceStop(): Boolean = exec("am force-stop ${Constant.DINGDING}", 6_000L).ok

    /**
     * Asks the in-process module for the current page coordinates (web circle and/or native
     * entry). The module replies into its own cache dir, which this app reads back with Root.
     * Returns the whole JSON payload when the token matches and ok=true; web/entry may be null.
     */
    fun queryModulePage(context: Context? = null): JSONObject? {
        val token = UUID.randomUUID().toString()
        val viaBroadcast = listenForModuleResult(context, token)
        // -p limits the target to DingTalk; --receiver-permission additionally requires the
        // receiving component to hold our signature permission, so only the injected module
        // (same APK signature) can answer.
        val sent = exec(
            "am broadcast -a com.hello.kitty.DOM_QUERY --es $REQUEST_TOKEN $token " +
                "-p ${Constant.DINGDING} --receiver-permission $CONTROL_PERMISSION",
            3_000L
        )
        if (!sent.ok) {
            viaBroadcast.close()
            return null
        }
        // ADB-template su is uid 2000 and cannot read DingTalk's private cache. Wait for
        // the module's reply first so denied file reads never delay the initial page query.
        val broadcastResult = viaBroadcast.await(2_000L)
        viaBroadcast.close()
        if (broadcastResult != null || !canReadPrivateFiles) return broadcastResult
        val paths = listOf(
            "/data_mirror/data_ce/null/0/${Constant.DINGDING}/cache/kitty_dom.json",
            "/data/user/0/${Constant.DINGDING}/cache/kitty_dom.json"
        )
        return pollResultFile(paths, System.currentTimeMillis() + 1_500L, token)
    }

    private fun pollResultFile(paths: List<String>, deadline: Long, token: String): JSONObject? {
        while (System.currentTimeMillis() < deadline) {
            for (path in paths) {
                val res = exec("cat '$path' 2>/dev/null", 1_500L)
                if (!res.ok || !res.output.startsWith("{")) continue
                val json = runCatching { JSONObject(res.output) }.getOrNull() ?: continue
                if (json.optString("token") != token) continue
                return if (json.optBoolean("ok")) json else null
            }
            runCatching { Thread.sleep(120L) }
        }
        return null
    }

    /** Listens for the module's DOM_RESULT broadcast so ADB-level privileges suffice. */
    private fun listenForModuleResult(context: Context?, token: String): ModuleReply {
        val reply = ModuleReply()
        if (context == null) return reply
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    if (intent.action != "com.hello.kitty.DOM_RESULT") return
                    val payload = intent.getStringExtra("payload") ?: return
                    val json = runCatching { JSONObject(payload) }.getOrNull() ?: return
                    if (json.optString("token") != token) return
                    if (json.optBoolean("ok")) {
                        reply.set(json)
                    }
                }
            }
            val filter = IntentFilter("com.hello.kitty.DOM_RESULT")
            // Accept replies only from a sender holding our signature permission, so a third
            // party cannot inject forged coordinates for the pending token.
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, CONTROL_PERMISSION, null, 2)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter, CONTROL_PERMISSION, null)
            }
            reply.registered(receiver, context)
        }
        return reply
    }

    private class ModuleReply {
        private val ref = AtomicReference<JSONObject?>(null)
        private val latch = CountDownLatch(1)
        private var receiver: BroadcastReceiver? = null
        private var context: Context? = null

        fun set(json: JSONObject) {
            if (ref.compareAndSet(null, json)) latch.countDown()
        }

        fun registered(receiver: BroadcastReceiver, context: Context) {
            this.receiver = receiver
            this.context = context
        }

        fun await(ms: Long): JSONObject? {
            latch.await(ms, TimeUnit.MILLISECONDS)
            return ref.get()
        }

        val result: JSONObject?
            get() = ref.get()

        fun close() {
            val r = receiver ?: return
            runCatching { context?.unregisterReceiver(r) }
        }
    }

    fun openHome(token: UUID): Result {
        val result = exec("am start --user current -n ${Constant.DINGDING}/.biz.LaunchHomeActivity --es $REQUEST_TOKEN $token")
        val rejected = result.output.lineSequence().any { line ->
            line.startsWith("Error", ignoreCase = true) || line.contains("Exception")
        }
        return result.copy(ok = result.ok && !rejected && result.output.contains("Starting: Intent"))
    }
}
