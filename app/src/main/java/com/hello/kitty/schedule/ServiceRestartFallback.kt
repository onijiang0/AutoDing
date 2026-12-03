package com.hello.kitty.schedule

import android.content.Context
import android.util.Log

internal object ServiceRestartFallback {
    private const val TAG = "KittyRecovery"

    fun arm(context: Context, punch: String): Boolean {
        return AttendanceScheduler(context.applicationContext).armPendingRecovery(punch)
    }

    fun emitRestartSignal(punch: String, reason: String) {
        Log.w(TAG, "REQUEST_SERVICE_RESTART reason=$reason target=$punch")
    }
}
