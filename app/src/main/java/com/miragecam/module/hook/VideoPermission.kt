package com.miragecam.module.hook

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Requests a temporary URI read grant automatically using a dedicated background Looper
 * (so it never deadlocks even if invoked on the main thread) and reuses existing grants
 * before sending a cross-process broadcast.
 */
internal object VideoPermission {

    private val callbackThread: HandlerThread by lazy {
        HandlerThread("MirageCam-VideoPerm", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    }
    private val callbackHandler: Handler by lazy {
        Handler(callbackThread.looper)
    }

    fun openReadableVideo(context: Context, uri: Uri, revision: Long, token: String): ParcelFileDescriptor? {
        try {
            context.contentResolver.openFileDescriptor(uri, "r")?.let { return it }
        } catch (_: SecurityException) {
            // Permission not yet granted to this target process; request below.
        }
        if (!request(context, revision, token)) return null
        return context.contentResolver.openFileDescriptor(uri, "r")
    }

    fun request(context: Context, revision: Long, token: String): Boolean {
        val latch = CountDownLatch(1)
        var granted = false
        val proof = PendingIntent.getBroadcast(
            context,
            0,
            Intent("com.miragecam.module.VIDEO_ACCESS_PROOF").setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE
        )
        val intent = Intent("com.miragecam.module.VIDEO_ACCESS")
            .setClassName("com.miragecam.module", "com.miragecam.module.shared.VideoAccessReceiver")
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("revision", revision)
            .putExtra("token", token)
            .putExtra("target", context.packageName)
            .putExtra("proof", proof)
        return try {
            context.sendOrderedBroadcast(
                intent,
                null,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        granted = resultCode == Activity.RESULT_OK
                        latch.countDown()
                    }
                },
                callbackHandler,
                Activity.RESULT_CANCELED,
                null,
                null
            )
            latch.await(3, TimeUnit.SECONDS) && granted
        } catch (_: Exception) {
            false
        }
    }
}
