package com.hello.kitty.xposed

import android.app.Activity
import android.app.AlarmManager
import android.app.Application
import android.app.Instrumentation
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val DINGTALK = "com.alibaba.android.rimet"
private const val KITTY_PKG = "com.hello.kitty"
private const val REQUEST_TOKEN = "com.hello.kitty.REQUEST_TOKEN"
private const val ATTENDANCE_CREATED = "com.hello.kitty.ATTENDANCE_CREATED"
/**
 * Signature-level permission owned by this app. Only packages signed with the same certificate
 * hold it, which is what makes the module's control channel non-forgeable.
 */
private const val ControlChannelPermission = "com.hello.kitty.permission.CONTROL"
private const val DOM_QUERY = "com.hello.kitty.DOM_QUERY"
private const val DOM_RESULT = "com.hello.kitty.DOM_RESULT"
private const val SYNC_SCHEDULE = "com.hello.kitty.SYNC_SCHEDULE"
private const val HOST_SCHEDULE_WAKE = "com.alibaba.android.rimet.KITTY_SCHEDULE_WAKE"
private const val EXTRA_SLOT_TIME = "slot_time"
private const val EXTRA_SLOT_CALL = "slot_call"
private const val TRIGGER_AUTHORITY = "com.hello.kitty.punch.trigger"
private const val METHOD_SYNC_SCHEDULE = "sync_schedule"
private const val METHOD_TRIGGER_SLOT = "trigger_slot"
private const val KEY_ENABLED = "enabled"
private const val KEY_PLANNED_AT = "planned_at"
private const val KEY_PAUSE_UNTIL = "pause_until"
private const val KEY_LOCAL_MAIN = "local_main"
private const val KEY_LOCAL_BACKUP = "local_backup"
private const val KEY_SLOT_AT = "slot_at"
private const val HOST_ALARM_REQUEST_CODE = 0x4B5459
private const val HOST_TAG = "KittyHostSchedule"
private const val HOST_ALARM_DELAY_MS = 5_000L
private const val KEY_CALL_IDENTITY = "call_identity"
private const val KEY_CLAIM_REASON = "claim_reason"
private const val KEY_CLAIMED = "claimed"
private const val KEY_STARTED = "started"
private const val SYNC_THROTTLE_MS = 10_000L
private const val EXPIRED_WINDOW_MS = 4 * 60 * 1000L
private const val RESULT_FILE = "kitty_dom.json"
private const val ATTENDANCE_ACTIVITY = "com.alibaba.lightapp.runtime.ariver.TheOneActivityMainTask"

/** Locates the punch circle element inside the mini-program WebView, in CSS pixels. */
private val PUNCH_JS = """
(function(){
  var els=document.querySelectorAll('*'),bestRect=null,bestArea=Infinity,bestText='';
  for(var i=0;i<els.length;i++){
    var el=els[i];
    var raw=(el.innerText||'');
    if(!raw) continue;
    if(raw.indexOf('上班打卡')<0 && raw.indexOf('下班打卡')<0) continue;
    var t=raw.replace(/\s+/g,'');
    if(t.length>40) continue;
    var r=el.getBoundingClientRect();
    if(r.width<60||r.height<60||r.left<0||r.top<0||
       r.right>window.innerWidth||r.bottom>window.innerHeight||
       !isFinite(r.left)||!isFinite(r.top)||!isFinite(r.right)||!isFinite(r.bottom)) continue;
    var a=r.width*r.height;
    if(a<bestArea){bestArea=a;bestRect=r;bestText=t.substring(0,24);}
  }
  if(!bestRect) return '';
  return JSON.stringify({l:bestRect.left,t:bestRect.top,r:bestRect.right,b:bestRect.bottom,
    txt:bestText,iw:window.innerWidth,ih:window.innerHeight});
})()
"""

class DingTalkXposedEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != DINGTALK || lpparam.processName != DINGTALK) return

        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        val app = param.thisObject as? Application ?: return
                        val ctx = app.applicationContext ?: app
                        registerReceiver(ctx)
                        maybeSyncScheduleAsync(ctx, force = true)
                    }
                }
            )
        }

        XposedHelpers.findAndHookMethod(
            Instrumentation::class.java, "callActivityOnCreate", Activity::class.java, Bundle::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val activity = param.args[0] as? Activity ?: return
                    val appCtx = activity.applicationContext ?: activity
                    registerReceiver(appCtx)
                    maybeSyncScheduleAsync(appCtx, force = false)
                    val launchIntent = activity.intent ?: return
                    if (activity.javaClass.name != "com.alibaba.android.rimet.biz.LaunchHomeActivity") return
                    val token = launchIntent.getStringExtra(REQUEST_TOKEN) ?: return
                    if (!isUuid(token)) return
                    activity.sendBroadcast(Intent(ATTENDANCE_CREATED).apply {
                        setPackage(KITTY_PKG)
                        putExtra(REQUEST_TOKEN, token)
                    })
                }
            }
        )

        XposedHelpers.findAndHookMethod(
            Instrumentation::class.java, "callActivityOnResume", Activity::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null) return
                    val activity = param.args[0] as? Activity ?: return
                    resumed = WeakReference(activity)
                    val appCtx = activity.applicationContext ?: activity
                    registerReceiver(appCtx)
                    maybeSyncScheduleAsync(appCtx, force = false)
                }
            }
        )
    }

    private fun isUuid(value: String): Boolean = runCatching {
        value.length == 36 && UUID.fromString(value).toString().equals(value, ignoreCase = true)
    }.getOrDefault(false)

    private fun registerReceiver(context: Context) {
        if (!registered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    when (intent.action) {
                        DOM_QUERY -> {
                            val token = intent.getStringExtra(REQUEST_TOKEN) ?: return
                            if (!isUuid(token)) return
                            mainHandler().post { replyWithCoordinates(appCtx, token) }
                        }
                        SYNC_SCHEDULE -> {
                            if (intent.hasExtra(KEY_ENABLED)) {
                                val enabled = intent.getBooleanExtra(KEY_ENABLED, false)
                                val plannedAt = intent.getLongExtra(KEY_PLANNED_AT, 0L)
                                val pauseUntil = intent.getLongExtra(KEY_PAUSE_UNTIL, 0L)
                                val slotAt = intent.getLongExtra(KEY_SLOT_AT, 0L)
                                val localMain = intent.getBooleanExtra(KEY_LOCAL_MAIN, false)
                                val localBackup = intent.getBooleanExtra(KEY_LOCAL_BACKUP, false)
                                bgExecutor.execute {
                                    scheduleHostAlarm(
                                        appCtx, enabled, plannedAt, pauseUntil, slotAt, localMain, localBackup
                                    )
                                }
                            } else {
                                maybeSyncScheduleAsync(appCtx, force = true)
                            }
                        }
                        HOST_SCHEDULE_WAKE -> {
                            val slotTime = intent.getLongExtra(EXTRA_SLOT_TIME, 0L)
                            val callIdentity = intent.getStringExtra(EXTRA_SLOT_CALL)
                            val pending = runCatching { goAsync() }.getOrNull()
                            bgExecutor.execute {
                                triggerKittyForSlot(appCtx, slotTime, callIdentity)
                                runCatching { pending?.finish() }
                            }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(DOM_QUERY)
                addAction(SYNC_SCHEDULE)
                addAction(HOST_SCHEDULE_WAKE)
            }
            // Only this app (same signing certificate) may drive the module. Registering the
            // control channel as exported let any installed app forge DOM_RESULT coordinates,
            // which become `input tap` targets executed as root.
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, filter, ControlChannelPermission, null, 2)
            } else {
                @Suppress("DEPRECATION")
                appCtx.registerReceiver(receiver, filter, ControlChannelPermission, null)
            }
        }.onFailure {
            registered.set(false)
        }
    }

    private fun maybeSyncScheduleAsync(context: Context, force: Boolean) {
        val now = System.currentTimeMillis()
        val prev = lastSyncAtMs.get()
        if (!force && now - prev < SYNC_THROTTLE_MS) return
        if (!lastSyncAtMs.compareAndSet(prev, now)) return
        val appCtx = context.applicationContext ?: context
        bgExecutor.execute {
            runCatching {
                val res = appCtx.contentResolver.call(
                    Uri.parse("content://$TRIGGER_AUTHORITY"),
                    METHOD_SYNC_SCHEDULE,
                    null,
                    null
                )
                if (res != null) {
                    lastSyncOk = true
                    scheduleHostAlarm(appCtx, res)
                } else {
                    lastSyncOk = false
                }
            }.onFailure {
                lastSyncOk = false
            }
        }
    }

    private fun triggerKittyForSlot(context: Context, slotTime: Long, callIdentity: String?) {
        var wakeLock: PowerManager.WakeLock? = null
        try {
            runCatching {
                val pm = context.getSystemService(PowerManager::class.java)
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rimet:kitty_schedule_wake")
                    ?.apply { acquire(15_000L) }
            }
            // Synchronous ContentProvider call forces Android to unfreeze/wake com.hello.kitty
            // even when MIUI / Freezer blocked the normal alarm broadcast.
            // The slot identity travels with the call so a stale host alarm cannot claim another
            // shift, and the reply tells us whether AutoDing actually consumed it.
            val extras = Bundle().apply {
                if (callIdentity != null) putString(KEY_CALL_IDENTITY, callIdentity)
            }
            val res = runCatching {
                context.contentResolver.call(
                    Uri.parse("content://$TRIGGER_AUTHORITY"),
                    METHOD_TRIGGER_SLOT,
                    slotTime.toString(),
                    extras
                )
            }.getOrNull()
            if (res != null) {
                lastSyncOk = true
                val claimed = res.getBoolean(KEY_CLAIMED, false)
                val started = res.getBoolean(KEY_STARTED, false)
                val reason = res.getString(KEY_CLAIM_REASON)
                if (!claimed || !started) {
                    Log.i(
                        HOST_TAG,
                        "宿主兜底未生效 slot=$slotTime claimed=$claimed started=$started reason=$reason"
                    )
                }
                scheduleHostAlarm(context, res)
            } else {
                lastSyncOk = false
            }
        } finally {
            runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        }
    }

    private fun scheduleHostAlarm(context: Context, res: Bundle) {
        scheduleHostAlarm(
            context,
            res.getBoolean(KEY_ENABLED, false),
            res.getLong(KEY_PLANNED_AT, 0L),
            res.getLong(KEY_PAUSE_UNTIL, 0L),
            res.getLong(KEY_SLOT_AT, 0L),
            res.getBoolean(KEY_LOCAL_MAIN, false),
            res.getBoolean(KEY_LOCAL_BACKUP, false)
        )
    }

    private fun scheduleHostAlarm(
        context: Context,
        enabled: Boolean,
        plannedAt: Long,
        pauseUntil: Long,
        slotAt: Long,
        localMain: Boolean,
        localBackup: Boolean
    ) {
        runCatching {
            val am = context.getSystemService(AlarmManager::class.java) ?: return
            val baseIntent = Intent(HOST_SCHEDULE_WAKE).setPackage(DINGTALK)
            val existing = PendingIntent.getBroadcast(
                context, HOST_ALARM_REQUEST_CODE, baseIntent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )
            if (existing != null) {
                am.cancel(existing)
                existing.cancel()
            }
            val now = System.currentTimeMillis()
            // The host is a real fallback only while AutoDing holds a slot it failed to arm, or
            // when its main alarm is due but a fallback is still useful (backup missing).
            val needsFallback = !localMain || !localBackup
            val effectiveSlot = if (slotAt > 0L) slotAt else plannedAt + 60_000L
            if (!enabled || plannedAt <= 0L || plannedAt < pauseUntil ||
                now > plannedAt + EXPIRED_WINDOW_MS || !needsFallback
            ) {
                armedSlotAt = 0L
                armedTriggerAt = 0L
                armedExact = false
                armedIdentity = ""
                return
            }
            // Fire 5s after AutoDing's own primary alarm: if AutoDing ran normally, its claim()
            // lock already consumed this slot; if AutoDing was frozen, we wake it 5s later.
            val triggerAt = maxOf(plannedAt + HOST_ALARM_DELAY_MS, now + 1_000L)
            // Same identity format as AutoDing's own alarms: minute-aligned slot + route.
            // Take over only the route that is missing locally; identical identity format to
            // AutoDing's own alarms (minute-aligned slot + route).
            val identity = "${effectiveSlot / 60_000L * 60_000L}:${if (!localMain) "main" else "backup"}"
            val wakeIntent = Intent(HOST_SCHEDULE_WAKE)
                .setPackage(DINGTALK)
                .putExtra(EXTRA_SLOT_TIME, effectiveSlot)
                .putExtra(EXTRA_SLOT_CALL, identity)
            val operation = PendingIntent.getBroadcast(
                context, HOST_ALARM_REQUEST_CODE, wakeIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (canExact) {
                // HyperOS SSRU defers setExactAndAllowWhileIdle by 365 days for apps outside
                // battery whitelist, whereas setAlarmClock is honored on time.
                val launch = context.packageManager.getLaunchIntentForPackage(DINGTALK)
                    ?: Intent(Intent.ACTION_MAIN).setPackage(DINGTALK)
                val showIntent = PendingIntent.getActivity(
                    context, HOST_ALARM_REQUEST_CODE + 1, launch,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent), operation)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
            }
            armedSlotAt = effectiveSlot
            armedTriggerAt = triggerAt
            armedExact = canExact
            armedIdentity = identity
        }
    }

    /**
     * Answers one DOM_QUERY with both coordinate kinds in the same kitty_dom.json:
     * web   = punch circle rect inside the mini-program WebView (null when absent),
     * entry = native "打卡" TextView on the resumed activity's decorView (null when absent).
     * ok=true means the query completed, not that anything was found.
     */
    private fun replyWithCoordinates(context: Context, token: String) {
        val activity = resumed?.get()
        val decor = activity?.window?.decorView
        val webView = decor?.let { findWebView(it) }
        val hostAlarm = JSONObject()
            .put("syncOk", lastSyncOk)
            .put("slotAt", armedSlotAt)
            .put("triggerAt", armedTriggerAt)
            .put("exact", armedExact)
            .put("identity", armedIdentity)
        val result = JSONObject()
            .put("ok", true)
            .put("token", token)
            .put("activity", activity?.javaClass?.name ?: "")
            .put("entry", if (activity?.javaClass?.name == "com.alibaba.android.rimet.biz.LaunchHomeActivity") {
                findPunchEntry(decor) ?: JSONObject.NULL
            } else JSONObject.NULL)
            .put("web", JSONObject.NULL)
            .put("hostAlarm", hostAlarm)
        if (activity?.javaClass?.name != ATTENDANCE_ACTIVITY || webView == null) {
            writeResult(context, result)
            return
        }
        runCatching {
            evaluateJs(webView, PUNCH_JS) { value ->
                result.put("web", computeWebRect(webView, parseJsString(value)) ?: JSONObject.NULL)
                writeResult(context, result)
            }
        }.onFailure {
            result.put("web", JSONObject.NULL)
            writeResult(context, result)
        }
    }

    /** Maps the CSS-pixel rect from PUNCH_JS into on-screen coordinates. */
    private fun computeWebRect(webView: View, payload: JSONObject?): JSONObject? {
        if (payload == null) return null
        val iw = payload.optDouble("iw", 0.0)
        val ih = payload.optDouble("ih", 0.0)
        val l = payload.optDouble("l", Double.NaN)
        val t = payload.optDouble("t", Double.NaN)
        val r = payload.optDouble("r", Double.NaN)
        val b = payload.optDouble("b", Double.NaN)
        if (iw <= 0.0 || ih <= 0.0 || webView.width <= 0 || webView.height <= 0 ||
            !l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite() ||
            l < 0.0 || t < 0.0 || r > iw || b > ih || r - l < 60.0 || b - t < 60.0
        ) return null
        val location = IntArray(2)
        webView.getLocationOnScreen(location)
        val scaleX = webView.width / iw
        val scaleY = webView.height / ih
        val left = location[0] + payload.optDouble("l") * scaleX
        val top = location[1] + payload.optDouble("t") * scaleY
        val right = location[0] + payload.optDouble("r") * scaleX
        val bottom = location[1] + payload.optDouble("b") * scaleY
        return JSONObject()
            .put("x", ((left + right) / 2).toInt())
            .put("y", ((top + bottom) / 2).toInt())
            .put("l", left.toInt()).put("t", top.toInt())
            .put("r", right.toInt()).put("b", bottom.toInt())
            .put("text", payload.optString("txt"))
    }

    /**
     * Finds the first visible native TextView whose text or contentDescription is exactly
     * "打卡". Tab-bar candidates (viewId containing home_bottom_tab) are deprioritized and
     * only used when nothing else matches.
     */
    private fun findPunchEntry(decor: View?): JSONObject? {
        if (decor == null) return null
        var firstAny: TextView? = null
        var firstNonTab: TextView? = null
        fun idNameOf(view: View): String = runCatching {
            if (view.id != View.NO_ID) view.resources.getResourceEntryName(view.id) else ""
        }.getOrDefault("")

        fun walk(view: View) {
            if (firstNonTab != null) return
            if (!view.isShown) return
            if (view is TextView) {
                val text = view.text?.toString()?.trim().orEmpty()
                val desc = view.contentDescription?.toString()?.trim().orEmpty()
                if (text == "打卡" || desc == "打卡") {
                    if (firstAny == null) firstAny = view
                    if (!idNameOf(view).contains("home_bottom_tab")) {
                        firstNonTab = view
                        return
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(decor)
        val target = firstNonTab ?: firstAny ?: return null
        val location = IntArray(2)
        target.getLocationOnScreen(location)
        return JSONObject()
            .put("x", location[0] + target.width / 2)
            .put("y", location[1] + target.height / 2)
            .put("text", target.text?.toString()?.trim().orEmpty())
            .put("viewId", idNameOf(target))
    }

    /** UC's kernel WebView does not extend android.webkit.WebView, so invoke evaluateJavascript reflectively. */
    private fun evaluateJs(view: View, js: String, onResult: (String?) -> Unit) {
        val method = view.javaClass.methods.firstOrNull {
            it.name == "evaluateJavascript" && it.parameterTypes.size == 2 &&
                it.parameterTypes[0] == String::class.java
        } ?: throw IllegalStateException("no evaluateJavascript on " + view.javaClass.name)
        val callbackType = method.parameterTypes[1]
        val callback = java.lang.reflect.Proxy.newProxyInstance(
            callbackType.classLoader, arrayOf(callbackType)
        ) { _, _, args -> runCatching { onResult(args?.firstOrNull() as? String) } }
        method.invoke(view, js, callback)
    }

    private fun parseJsString(value: String?): JSONObject? {
        if (value == null || value == "null" || value.length < 4) return null
        val decoded = runCatching { JSONTokener(value).nextValue() as? String }.getOrNull() ?: return null
        if (decoded.isBlank()) return null
        return runCatching { JSONObject(decoded) }.getOrNull()
    }

    private fun writeResult(context: Context, json: JSONObject) {
        runCatching {
            File(context.cacheDir, RESULT_FILE).writeText(json.toString())
        }
        runCatching {
            context.sendBroadcast(Intent(DOM_RESULT).apply {
                setPackage(KITTY_PKG)
                // Restrict delivery to holders of our signature permission; otherwise any app
                // could passively collect page coordinates and replay them.
                putExtra("payload", json.toString())
            }, ControlChannelPermission)
        }
    }

    private fun findWebView(view: View?): View? {
        if (view == null || !view.isShown) return null
        if (view.javaClass.name.contains("WebView")) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findWebView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private companion object {
        // The Handler must be created lazily: the companion init runs inside Zygote,
        // where the main looper queue is not prepared yet.
        private var handlerRef: Handler? = null

        fun mainHandler(): Handler {
            val existing = handlerRef
            if (existing != null) return existing
            return Handler(Looper.getMainLooper()).also { handlerRef = it }
        }

        val bgExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "kitty-host-sched").apply { isDaemon = true }
        }
        val registered = AtomicBoolean(false)
        val lastSyncAtMs = AtomicLong(0L)
        @Volatile var lastSyncOk = false
        @Volatile var armedSlotAt = 0L
        @Volatile var armedTriggerAt = 0L
        @Volatile var armedExact = false
        @Volatile var armedIdentity = ""
        var resumed: WeakReference<Activity>? = null
    }
}
