package com.miragecam.module.hook

import android.util.Log
import de.robv.android.xposed.XposedBridge

object VCamLog {
    private const val TAG = "MirageCam"

    @Volatile
    var debugEnabled: Boolean = false

    fun d(msg: String) {
        if (!debugEnabled) return
        try {
            Log.d(TAG, msg)
        } catch (_: Throwable) {
        }
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }

    fun i(msg: String) {
        try {
            Log.i(TAG, msg)
        } catch (_: Throwable) {
        }
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }

    fun e(msg: String, t: Throwable? = null) {
        try {
            if (t != null) Log.e(TAG, msg, t) else Log.e(TAG, msg)
        } catch (_: Throwable) {
        }
        try {
            XposedBridge.log("[$TAG] ERROR: $msg" + if (t != null) " -> ${t.javaClass.simpleName}: ${t.message}" else "")
            if (t != null) XposedBridge.log(t)
        } catch (_: Throwable) {
        }
    }
}
