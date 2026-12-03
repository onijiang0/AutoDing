package com.hello.kitty.ui.fragment

import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.appcompat.app.AlertDialog
import androidx.core.app.NotificationManagerCompat
import cn.jpush.android.api.JPushInterface
import com.blankj.utilcode.util.CacheDiskUtils
import com.blankj.utilcode.util.IntentUtils
import com.blankj.utilcode.util.ToastUtils
import com.hello.kitty.AndroidxBaseFragment
import com.hello.kitty.BaseApplication.Companion.daoSession
import com.hello.kitty.BuildConfig
import com.hello.kitty.R
import com.hello.kitty.actions.DingSignAction
import com.hello.kitty.databinding.FragmentSettingsBinding
import com.hello.kitty.root.RootShell
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.schedule.ExecutionLogStore
import com.hello.kitty.schedule.WeeklySchedule
import com.hello.kitty.service.NotificationMonitorService
import com.hello.kitty.ui.HistoryRecordActivity
import com.hello.kitty.ui.fragment.PushFragment.Companion.newInstance
import com.hello.kitty.utils.Constant
import com.hello.kitty.utils.Utils
import com.hello.kitty.utils.launchWithExpHandler
import com.hello.kitty.utils.toast
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Job
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class SettingsFragment : AndroidxBaseFragment<FragmentSettingsBinding?>(), View.OnClickListener {
    private var actionJob: Job? = null

    @Volatile
    private var statusRefreshing = false

    @Volatile
    private var dryRunning = false

    override fun initData() {
        val historyBeanDao = daoSession!!.historyRecordBeanDao
        val emailAddress = Utils.readEmailAddress()
        if (emailAddress != "") {
            viewBinding!!.emailTextView.text = emailAddress
        }
        viewBinding!!.recordSize.text = historyBeanDao.loadAll().size.toString()
        viewBinding!!.appVersion.text = BuildConfig.VERSION_NAME
        val savedRegId = CacheDiskUtils.getInstance().getString("regId")
        if (savedRegId != null) viewBinding!!.pushTextView.text = savedRegId
    }

    private val settingsLauncher =
        registerForActivityResult(StartActivityForResult()) {
            if (isNotificationEnable) {
                startNotificationMonitorService()
            }
        }

    //检测通知监听服务是否被授权
    private val isNotificationEnable: Boolean
        get() {
            val packageNames =
                NotificationManagerCompat.getEnabledListenerPackages(requireContext())
            return packageNames.contains(context?.packageName)
        }

    override fun initEvent() {
        if (!isNotificationEnable) {
            try {
                //打开通知监听设置页面
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                settingsLauncher.launch(intent)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        } else {
            startNotificationMonitorService()
        }
        viewBinding!!.tvRegValue.text = JPushInterface.getRegistrationID(context)
        viewBinding!!.btnCopy.setOnClickListener(this)
        viewBinding!!.btnTestLaunchDing.setOnClickListener(this)
        viewBinding!!.emailLayout.setOnClickListener(this)
        viewBinding!!.historyLayout.setOnClickListener(this)
        viewBinding!!.execLogLayout.setOnClickListener(this)
        viewBinding!!.introduceLayout.setOnClickListener(this)
        viewBinding!!.pushLayout.setOnClickListener(this)
        viewBinding!!.testLayout.setOnClickListener(this)
        viewBinding!!.rlVersion.setOnClickListener(this)
        viewBinding!!.permissionLayout.setOnClickListener(this)
        viewBinding!!.statusRootLayout.setOnClickListener(this)
        viewBinding!!.statusModuleLayout.setOnClickListener(this)
        viewBinding!!.statusAlarmLayout.setOnClickListener(this)
        viewBinding!!.statusNotifyLayout.setOnClickListener(this)
        viewBinding!!.statusParamsLayout.setOnClickListener(this)
        viewBinding!!.dryRunLayout.setOnClickListener(this)
        val scheduler = AttendanceScheduler(requireContext())
        viewBinding!!.restartFallbackSwitch.isChecked = scheduler.failureRestartFallback
        viewBinding!!.restartFallbackSwitch.setOnCheckedChangeListener { _, checked ->
            AttendanceScheduler(requireContext()).failureRestartFallback = checked
            ToastUtils.showShort(if (checked) "已开启失败后重跑一轮" else "已关闭失败后重跑一轮")
        }
        viewBinding!!.restartFallbackLayout.setOnClickListener {
            viewBinding!!.restartFallbackSwitch.toggle()
        }
    }

    //切换通知监听器服务
    private fun startNotificationMonitorService() {
        //创建常住通知栏
        Utils.createNotification()
        val pm = requireContext().packageManager
        pm.setComponentEnabledSetting(
            ComponentName(requireContext(), NotificationMonitorService::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP
        )
        pm.setComponentEnabledSetting(
            ComponentName(requireContext(), NotificationMonitorService::class.java),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP
        )
        viewBinding!!.noticeCheckBox.isChecked = isNotificationEnable
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun onClick(v: View) {
        when (v.id) {
            R.id.emailLayout -> {
                parentFragmentManager
                    .beginTransaction()
                    .add(R.id.fragmentContainer, MailConfFragment())
                    .commit()
            }
            R.id.historyLayout -> {
                startActivity(Intent(context, HistoryRecordActivity::class.java))
            }
            R.id.execLogLayout -> {
                val ctx = context ?: return
                AlertDialog.Builder(ctx)
                    .setTitle("自动执行日志（最近 20 次）")
                    .setMessage(ExecutionLogStore.readFormatted(ctx))
                    .setNeutralButton("清空日志") { _, _ ->
                        ExecutionLogStore.clear(ctx)
                        ToastUtils.showShort("已清空执行日志")
                    }
                    .setPositiveButton("关闭", null)
                    .show()
            }
            R.id.introduceLayout -> {
                Utils.showAlertDialog(
                    activity,
                    "功能介绍",
                    context?.getString(R.string.about),
                    "看完了",
                    true
                )
            }
            R.id.btnCopy -> {
                val clipboardManager = context
                    ?.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboardManager.setPrimaryClip(
                    ClipData.newPlainText(
                        null,
                        JPushInterface.getRegistrationID(context)
                    )
                )
                ToastUtils.showShort("已复制")
            }
            R.id.btnTestLaunchDing -> {
                activity?.startActivity(IntentUtils.getLaunchAppIntent(Constant.DINGDING))
            }
            R.id.pushLayout -> {
                parentFragmentManager
                    .beginTransaction()
                    .replace(R.id.fragmentContainer, newInstance())
                    .commit()
            }
            R.id.rlVersion -> {
                // undone
            }
            R.id.testLayout -> {
                val action = DingSignAction()
                if (actionJob?.isCompleted.let { it != null && !it }) {
                    toast("有正在运行的任务")
                    return
                }
                actionJob = launchWithExpHandler {
                    activity?.let { action.run(it) }
                }
                actionJob?.invokeOnCompletion {
                    val act = activity ?: return@invokeOnCompletion
                    act.runOnUiThread {
                        if (!act.isFinishing && !act.isDestroyed) {
                            Utils.showAlertDialog(
                                act, "执行日志", action.message.toString(),
                                "确定", true
                            )
                        }
                    }
                }
            }
            R.id.permissionLayout -> {
                val act = activity ?: return
                ToastUtils.showShort("正在检测 Root 与系统权限…")
                Thread {
                    val rootOk = RootShell.isRootAvailable()
                    val exactOk = AttendanceScheduler(act.applicationContext).hasExactPermission()
                    val notifListenOk = isNotificationEnable
                    val notifPostOk = NotificationManagerCompat.from(act).areNotificationsEnabled()
                    val report = buildString {
                        val uidResult = RootShell.exec("id -u", 3_000L)
                        val effectiveUid = uidResult.output.trim()
                        append("1. 实际 su 权限：").append(when {
                            uidResult.ok && effectiveUid == "0" -> "完整 Root（uid 0）"
                            uidResult.ok && effectiveUid == "2000" -> "当前为 shell（uid 2000）；请检查 KernelSU 中该应用的自定义 ADB 模版，改用完整 Root 配置"
                            else -> "不可用（${uidResult.output.ifBlank { "退出码 ${uidResult.exitCode}" }}）"
                        }).append("\n\n")
                        append("2. LSPosed 模块：模块在钉钉进程内提供打卡入口与圆区坐标，打卡由 Root 点击完成，无需开启无障碍服务。请启用模块并勾选钉钉作用域（com.alibaba.android.rimet），然后重启钉钉。\n")
                        val moduleReply = if (rootOk) RootShell.queryModulePage(act.applicationContext) else null
                        if (moduleReply != null) {
                            append("模块实时返回：$moduleReply\n（钉钉不在考勤页时 web 为 null 属正常）\n")
                        } else {
                            append("本次 DOM_QUERY 未收到模块回复（钉钉可能未在前台运行或模块未生效）。\n")
                        }
                        append("\n3. 精确闹钟权限：").append(if (exactOk) "已开启" else "未开启").append("\n\n")
                        append("4. 通知监听权限：").append(if (notifListenOk) "已开启（可即时确认打卡成功）" else "未开启").append("\n\n")
                        append("5. 异常提醒通知：").append(if (notifPostOk) "已允许" else "未允许")
                    }
                    act.runOnUiThread {
                        if (!act.isFinishing && !act.isDestroyed) {
                            AlertDialog.Builder(act)
                                .setTitle("运行环境诊断 (Root + LSPosed)")
                                .setMessage(report)
                                .setNeutralButton("旧版权限页") { _, _ ->
                                    parentFragmentManager
                                        .beginTransaction()
                                        .replace(R.id.fragmentContainer, PermissionFragment())
                                        .commit()
                                }
                                .setPositiveButton("确定", null)
                                .show()
                        }
                    }
                }.start()
            }
            R.id.statusRootLayout -> showRootStatusDialog()
            R.id.statusModuleLayout -> showModuleStatusDialog()
            R.id.statusAlarmLayout -> showAlarmStatusDialog()
            R.id.statusNotifyLayout -> showNotifyStatusDialog()
            R.id.statusParamsLayout -> showParamsDialog()
            R.id.dryRunLayout -> startDryRun()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRuntimeStatus()
    }

    //后台探测运行状态，回到主线程刷新「运行状态」分区副标题；viewBinding 可能已销毁，全程空安全
    private fun refreshRuntimeStatus() {
        if (statusRefreshing) return
        val act = activity ?: return
        val appCtx = act.applicationContext
        statusRefreshing = true
        Thread {
            var rootText: String
            var moduleText: String
            try {
                val uidResult = RootShell.exec("id -u", 3_000L)
                val uid = uidResult.output.trim()
                rootText = when {
                    uidResult.ok && uid == "0" -> "已授权 · Root（uid 0）"
                    uidResult.ok && uid == "2000" -> "当前 su 为 shell（uid 2000），请检查 KernelSU 配置"
                    uidResult.ok -> "未授权（实测 uid $uid，需 0 或 2000）"
                    else -> "未授权（${uidResult.output.ifBlank { "退出码 ${uidResult.exitCode}" }}）"
                }
                val reply = if (uidResult.ok && uid in setOf("0", "2000")) {
                    runCatching { RootShell.queryModulePage(appCtx) }.getOrNull()
                } else null
                moduleText = when {
                    reply != null -> {
                        val entry = reply.optJSONObject("entry")
                        val web = reply.optJSONObject("web")
                        val hostAlarm = reply.optJSONObject("hostAlarm")
                        val hostTrigger = hostAlarm?.optLong("triggerAt", 0L) ?: 0L
                        buildString {
                            append("最近探测：模块已回复")
                            append(if (entry != null) " · 入口已找到" else " · 入口 null")
                            append(if (web != null) " · 圆区已找到" else " · 圆区 null")
                            if (hostTrigger > 0L) {
                                append(" · 模块闹钟 ${formatBeijing(hostTrigger)}")
                            }
                        }
                    }
                    uidResult.ok && uid in setOf("0", "2000") -> "最近探测：未收到模块回复（钉钉未在前台或模块未生效）"
                    else -> "未探测（特权未授权）"
                }
            } catch (e: Exception) {
                rootText = "检测失败：${e.message ?: e.javaClass.simpleName}"
                moduleText = "检测失败：${e.message ?: e.javaClass.simpleName}"
            }
            val alarmText = runCatching {
                val scheduler = AttendanceScheduler(appCtx)
                val slotCount = scheduler.times.count { it in 0 until 1440 }
                when {
                    !scheduler.enabled -> "总开关已关闭 · $slotCount 个时段"
                    scheduler.pauseUntil > System.currentTimeMillis() ->
                        "请假暂停至 ${formatBeijing(scheduler.pauseUntil)}"
                    !scheduler.hasExactPermission() -> "精确闹钟权限未开启 · $slotCount 个时段"
                    scheduler.plannedAt > 0L -> "已开启 · 下次 ${formatBeijing(scheduler.plannedAt)}"
                    else -> "已开启 · $slotCount 个时段 · 暂无下次计划"
                }
            }.getOrElse { "读取排班失败：${it.message ?: it.javaClass.simpleName}" }
            val notifyText = runCatching {
                val postOk = NotificationManagerCompat.from(appCtx).areNotificationsEnabled()
                val listenOk = NotificationManagerCompat.getEnabledListenerPackages(appCtx)
                    .contains(appCtx.packageName)
                "异常提醒${if (postOk) "已允许" else "未允许"} · 监听${if (listenOk) "已开启" else "未开启"}"
            }.getOrElse { "读取通知状态失败：${it.message ?: it.javaClass.simpleName}" }
            act.runOnUiThread {
                statusRefreshing = false
                val binding = viewBinding ?: return@runOnUiThread
                if (!act.isFinishing && !act.isDestroyed) {
                    binding.tvRootStatus.text = rootText
                    binding.tvModuleStatus.text = moduleText
                    binding.tvAlarmStatus.text = alarmText
                    binding.tvNotifyStatus.text = notifyText
                }
            }
        }.start()
    }

    private fun formatBeijing(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).apply {
            timeZone = TimeZone.getTimeZone(WeeklySchedule.TIME_ZONE_ID)
        }.format(Date(millis))

    private fun isPackageInstalled(packageName: String): Boolean = runCatching {
        requireContext().packageManager.getPackageInfo(packageName, 0)
        true
    }.getOrDefault(false)

    //跳转外部 App 前先确认已安装，避免 ActivityNotFoundException
    private fun launchExternalApp(packageName: String, missingTip: String) {
        val ctx = context ?: return
        if (!isPackageInstalled(packageName)) {
            ToastUtils.showShort(missingTip)
            return
        }
        val intent = IntentUtils.getLaunchAppIntent(packageName)
        if (intent == null) {
            ToastUtils.showShort(missingTip)
            return
        }
        try {
            ctx.startActivity(intent)
        } catch (e: Exception) {
            ToastUtils.showShort("打开失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun showRootStatusDialog() {
        val act = activity ?: return
        ToastUtils.showShort("正在检测特权授权…")
        Thread {
            val result = runCatching { RootShell.exec("id -u", 3_000L) }
            val message = result.fold(
                onSuccess = { r ->
                    val uid = r.output.trim()
                    buildString {
                        append("实测 uid：${uid.ifBlank { "（无输出）" }}（退出码 ${r.exitCode}）\n\n")
                        when {
                            r.ok && uid == "0" -> append("已授权：完整 Root。可执行强停、点击与私有文件读取。")
                            r.ok && uid == "2000" -> append("当前 su 实际返回 shell（uid 2000），没有得到完整 Root。若 KernelSU 显示已授予完整 Root，请检查「上班帮手」是否仍套用了 ADB 自定义模版；改用完整 Root 配置后重新打开本页检测。")
                            r.ok -> append("未授权：su 返回 uid $uid，既不是完整 Root（0），也不是 shell（2000）。")
                            else -> append("未授权：su 执行失败（${r.output.ifBlank { "无输出" }}）。请在 Root 管理器中为「上班帮手」授予完整 Root。")
                        }
                    }
                },
                onFailure = { "检测失败：${it.message ?: it.javaClass.simpleName}\n请确认已安装 KernelSU 等 Root 管理器。" }
            )
            act.runOnUiThread {
                if (!act.isFinishing && !act.isDestroyed) {
                    AlertDialog.Builder(act)
                        .setTitle("上班帮手实际 su 权限")
                        .setMessage(message)
                        .setNeutralButton("打开 KernelSU") { _, _ ->
                            launchExternalApp("me.weishu.kernelsu", "未安装 KernelSU 管理器（me.weishu.kernelsu）")
                        }
                        .setPositiveButton("关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun showModuleStatusDialog() {
        val act = activity ?: return
        val appCtx = act.applicationContext
        ToastUtils.showShort("正在向钉钉进程内的模块发起探测…")
        Thread {
            val reply = runCatching { RootShell.queryModulePage(appCtx) }.getOrNull()
            val message = if (reply != null) {
                buildString {
                    append("原始回包：\n").append(reply.toString(2)).append("\n\n解读：\n")
                    val entry = reply.optJSONObject("entry")
                    append("entry（考勤入口按钮）：")
                    if (entry != null) {
                        append("已找到，坐标 (${entry.optInt("x")}, ${entry.optInt("y")})，文本「${entry.optString("text")}」\n")
                    } else {
                        append("null —— 当前页面没有考勤入口（可能已在考勤页内，或首页尚未加载出该按钮）\n")
                    }
                    val web = reply.optJSONObject("web")
                    append("web（打卡圆区）：")
                    if (web != null) {
                        append("已找到，中心 (${web.optInt("x")}, ${web.optInt("y")})，文本「${web.optString("text")}」\n")
                    } else {
                        append("null —— 钉钉不在考勤页时属正常；若已在考勤页仍为 null，请检查模块作用域并重启钉钉\n")
                    }
                }
            } else {
                "本次 DOM_QUERY 未收到模块回复。\n可能原因：钉钉未在前台运行、模块未启用或未勾选钉钉作用域（com.alibaba.android.rimet）、启用后未重启钉钉、或特权未授权。"
            }
            act.runOnUiThread {
                if (!act.isFinishing && !act.isDestroyed) {
                    AlertDialog.Builder(act)
                        .setTitle("LSPosed 模块（钉钉）")
                        .setMessage(message)
                        .setNeutralButton("打开 LSPosed") { _, _ ->
                            launchExternalApp("org.lsposed.manager", "未安装 LSPosed 管理器（org.lsposed.manager）")
                        }
                        .setPositiveButton("关闭", null)
                        .show()
                }
            }
        }.start()
    }

    private fun showAlarmStatusDialog() {
        val ctx = context ?: return
        val scheduler = AttendanceScheduler(ctx.applicationContext)
        val weekdayNames = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        val daysText = (0..6).filter { scheduler.days and (1 shl it) != 0 }
            .joinToString("、") { weekdayNames[it] }.ifEmpty { "未选择" }
        val slotsText = scheduler.times.filter { it in 0 until 1440 }.distinct().sorted()
            .joinToString("、") { String.format(Locale.CHINA, "%02d:%02d", it / 60, it % 60) }
            .ifEmpty { "未设置" }
        val now = System.currentTimeMillis()
        val message = buildString {
            append("自动打卡总开关：").append(if (scheduler.enabled) "已开启" else "已关闭").append('\n')
            append("精确闹钟权限：").append(if (scheduler.hasExactPermission()) "已开启" else "未开启").append('\n')
            append("请假暂停：")
            if (scheduler.pauseUntil > now) {
                append("暂停至 ").append(formatBeijing(scheduler.pauseUntil))
            } else {
                append("无")
            }
            append('\n')
            append("重复星期：").append(daysText).append('\n')
            append("打卡时段：").append(slotsText).append('\n')
            append("下次计划时间：")
            append(if (scheduler.plannedAt > 0L) formatBeijing(scheduler.plannedAt) else "暂无（未开启 / 未配置 / 权限缺失）")
            append("\n\n以上均为北京时间（UTC+8）。")
        }
        AlertDialog.Builder(ctx)
            .setTitle("精确闹钟与排班")
            .setMessage(message)
            .setNeutralButton("精确闹钟设置") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                Uri.parse("package:${ctx.packageName}")
                            )
                        )
                    } catch (e: Exception) {
                        ToastUtils.showShort("无法打开精确闹钟设置：${e.message ?: e.javaClass.simpleName}")
                    }
                } else {
                    ToastUtils.showShort("Android 12 以下无需单独授权精确闹钟")
                }
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showNotifyStatusDialog() {
        val ctx = context ?: return
        val postOk = NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        val listenOk = isNotificationEnable
        val message = buildString {
            append("异常提醒通知：").append(if (postOk) "已允许" else "未允许")
            append("（打卡失败 / 异常时发送提醒）\n\n")
            append("通知监听：").append(if (listenOk) "已开启" else "未开启")
            append("（用于接收系统通知事件；Root + LSPosed 打卡本身不依赖它）")
        }
        AlertDialog.Builder(ctx)
            .setTitle("通知（异常提醒 / 监听）")
            .setMessage(message)
            .setNeutralButton("应用通知设置") { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Settings.ACTION_APP_NOTIFICATION_SETTINGS
                        ).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    )
                } catch (e: Exception) {
                    ToastUtils.showShort("无法打开通知设置：${e.message ?: e.javaClass.simpleName}")
                }
            }
            .setNegativeButton("通知监听设置") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (e: Exception) {
                    ToastUtils.showShort("无法打开通知监听设置：${e.message ?: e.javaClass.simpleName}")
                }
            }
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun showParamsDialog() {
        val ctx = context ?: return
        val fallbackOn = AttendanceScheduler(ctx.applicationContext).failureRestartFallback
        val message = """
            引擎实际参数（RootPunchRunner）：
            · 单轮超时：60 秒
            · 模块坐标查询间隔：2 秒
            · 考勤入口：只发送一次点击，之后等待考勤页，超时请本人检查
            · 打开钉钉首页失败：每 7 秒重试，最多 3 次
            · 无密码锁屏解锁：亮屏前临时关闭防误触模式（结束后恢复），优先 wm dismiss-keyguard，失败再上滑兜底最多 3 次
            · 每轮开始前强停钉钉并打开首页；本任务一旦发送点击，不再强停
            · 点击前确认钉钉仍在前台、无通知横幅或弹窗遮挡（如有则收起并等待让出）、页面和坐标匹配；圆区点击只发送一次
            · 入口点击后若切至其他应用或 20 秒仍未离开首页，立即止损提示，不再空等 60 秒
            · 闹钟时段会另设一个 2 分钟后的备用闹钟，且钉钉内模块会同步挂一个 +5 秒闹钟并通过 ContentProvider 同步拉活本应用
            · 若整个时段都没有执行记录，下次打开应用会补一条「未执行」记录并推送提醒

            圆区点击命令成功仅代表已发出点击；考勤及人脸 / 位置验证结果由本人确认。

            跨轮重跑受「失败后重跑一轮」开关控制：当前${if (fallbackOn) "已开启，但仅在本任务尚未发送任何点击时允许再开一轮" else "已关闭，只执行 1 轮"}。
        """.trimIndent()
        AlertDialog.Builder(ctx)
            .setTitle("执行参数说明")
            .setMessage(message)
            .setPositiveButton("关闭", null)
            .show()
    }

    //只读体检：不调用 tap / swipe / forceStop / openHome，不产生任何点击
    private fun startDryRun() {
        if (dryRunning) {
            toast("体检试跑正在进行中")
            return
        }
        val act = activity ?: return
        val appCtx = act.applicationContext
        dryRunning = true
        ToastUtils.showShort("体检试跑开始（只读，不点击）…")
        Thread {
            val details = mutableListOf<String>()
            var succeeded = false
            var summary: String
            try {
                val uidResult = RootShell.exec("id -u", 3_000L)
                val uid = uidResult.output.trim()
                val privileged = uidResult.ok && uid in setOf("0", "2000")
                details += "特权检查：uid=${uid.ifBlank { "无输出" }}（退出码 ${uidResult.exitCode}）→ ${if (privileged) "可用" else "不可用"}"
                if (!privileged) {
                    summary = "特权不可用，体检终止（未做任何点击）"
                } else {
                    val top = runCatching { RootShell.topActivity() }.getOrDefault("")
                    val dingForeground = top.contains(Constant.DINGDING)
                    details += "前台检查：${top.ifBlank { "未取得前台信息" }}"
                    if (!dingForeground) {
                        details += "钉钉未在前台，先手动打开钉钉考勤页再试跑"
                    }
                    val replies = mutableListOf<JSONObject?>()
                    for (i in 1..2) {
                        val reply = runCatching { RootShell.queryModulePage(appCtx) }.getOrNull()
                        replies += reply
                        details += "第 $i 次探测：" + (reply?.toString() ?: "未收到模块回复")
                        if (i == 1) Thread.sleep(2_000L)
                    }
                    val lastWithWeb = replies.lastOrNull { it?.optJSONObject("web") != null }
                    val lastReply = replies.lastOrNull { it != null }
                    succeeded = lastWithWeb != null
                    summary = when {
                        lastWithWeb != null -> {
                            val web = lastWithWeb.optJSONObject("web")!!
                            "拿到圆区坐标 (${web.optInt("x")}, ${web.optInt("y")})「${web.optString("text")}」，链路正常（未点击）"
                        }
                        lastReply != null -> "模块已回复但未拿到圆区坐标（web 为 null），请打开钉钉考勤页后重试（未点击）"
                        !dingForeground -> "钉钉未在前台，先手动打开钉钉考勤页再试跑（未点击）"
                        else -> "两次探测均未收到模块回复，请检查模块作用域并重启钉钉（未点击）"
                    }
                    val entry = lastReply?.optJSONObject("entry")
                    if (entry != null) {
                        details += "入口汇总：(${entry.optInt("x")}, ${entry.optInt("y")})「${entry.optString("text")}」"
                    }
                    val web = lastWithWeb?.optJSONObject("web")
                    if (web != null) {
                        details += "圆区汇总：中心 (${web.optInt("x")}, ${web.optInt("y")})，区域 [${web.optInt("l")},${web.optInt("t")},${web.optInt("r")},${web.optInt("b")}]「${web.optString("text")}」"
                    }
                }
            } catch (e: Exception) {
                summary = "体检异常：${e.message ?: e.javaClass.simpleName}（未点击）"
                details += summary
            }
            val detail = details.joinToString("\n")
            runCatching {
                ExecutionLogStore.append(appCtx, "体检试跑", "只读探测", succeeded, summary, detail)
            }
            act.runOnUiThread {
                dryRunning = false
                if (!act.isFinishing && !act.isDestroyed) {
                    AlertDialog.Builder(act)
                        .setTitle("体检试跑（不点击）")
                        .setMessage("$summary\n\n$detail")
                        .setPositiveButton("关闭", null)
                        .show()
                    refreshRuntimeStatus()
                }
            }
        }.start()
    }

    override fun setupTopBarLayout() {
    }
}