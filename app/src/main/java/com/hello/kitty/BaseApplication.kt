package com.hello.kitty

import android.app.Application
import android.content.Context
import cn.jpush.android.api.JPushInterface
import cn.vove7.andro_accessibility_api.AccessibilityApi
import com.blankj.utilcode.util.CacheDiskUtils
import com.hello.kitty.greendao.DaoMaster
import com.hello.kitty.greendao.DaoMaster.DevOpenHelper
import com.hello.kitty.greendao.DaoSession
import com.hello.kitty.service.BaseAccessibilityService
import com.hello.kitty.service.GestureService
import com.hello.kitty.schedule.AttendanceScheduler
import com.hello.kitty.schedule.AttendanceFailureNotification
import com.hello.kitty.schedule.ExecutionLogStore
import com.hello.kitty.schedule.RunStateStore
import com.hello.kitty.utils.Utils

class BaseApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        application = this
        Utils.init(this)
        initDataBase()
        JPushInterface.setDebugMode(true)
        JPushInterface.init(this)
        val strings = HashSet<String>()
        strings.add("main")
        JPushInterface.setTags(this, 0, strings)
        val pushRegId = JPushInterface.getRegistrationID(this)
        CacheDiskUtils.getInstance().put("pushRegId", pushRegId)

        //辅助服务
        AccessibilityApi.apply {
            BASE_SERVICE_CLS = BaseAccessibilityService::class.java
            GESTURE_SERVICE_CLS = GestureService::class.java
        }
        if (android.os.Build.VERSION.SDK_INT < 28 || getProcessName() == packageName) {
            reportMissedSlotIfAny()
            resumeUnfinishedRun()
        }
    }

    /** A frozen process at alarm time silently loses the broadcast; surface it once we wake up. */
    private fun reportMissedSlotIfAny() {
        Thread {
            runCatching {
                val scheduler = AttendanceScheduler(this)
                val missed = scheduler.reportMissedSlot() ?: return@runCatching
                val punch = scheduler.punchLabelFor(missed)
                val stamp = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                    .format(java.util.Date(missed))
                val summary = "计划 $stamp 的自动打卡未执行：应用当时被系统冻结，广播未能送达"
                ExecutionLogStore.append(
                    context = this,
                    source = "定时打卡",
                    target = punch,
                    succeeded = false,
                    summary = summary,
                    detail = "检测到已过期的计划时段 $missed，且没有执行记录；" +
                        "常见原因是电量管理/Thanox 等冻结了该应用。已重新安排下一次闹钟。"
                )
                AttendanceFailureNotification.post(this, "定时打卡", punch, summary)
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * A claimed slot whose tap never went out survives a process death as a record. Pick it up
     * again here; a slot that may already have been tapped is deliberately left alone.
     */
    private fun resumeUnfinishedRun() {
        Thread {
            runCatching { RunStateStore.resumeIfPossible(this) }
                .onFailure { android.util.Log.w("BaseApplication", "恢复未完成的打卡失败", it) }
        }.apply { isDaemon = true }.start()
    }

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        application = this;
    }

    private fun initDataBase() {
        val helper = DevOpenHelper(this, "DingRecord.db")
        val db = helper.writableDatabase
        val daoMaster = DaoMaster(db)
        daoSession = daoMaster.newSession()
    }

    companion object {
        @JvmStatic
        var daoSession: DaoSession? = null
            private set

        @Volatile
        var application: BaseApplication? = null
    }
}