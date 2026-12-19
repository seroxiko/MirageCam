package com.miragecam.module.shared

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.PackageManager
import android.app.Activity
import android.app.PendingIntent
import android.os.Build
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import java.security.SecureRandom

/** Video uses a per-selection capability shared via the same LSPosed prefs as photo data. */
object VideoSharing {
    fun videoFile(context: Context, revision: Long) = File(context.filesDir, "video/$revision.video")
    fun newToken(): String = ByteArray(32).also { SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    fun validToken(token: String): Boolean = token.length == 64 && token.all { it in '0'..'9' || it in 'a'..'f' }
    fun matches(expected: String, supplied: String): Boolean = validToken(expected) && validToken(supplied) &&
        MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), supplied.toByteArray(Charsets.US_ASCII))
    fun videoUri(revision: Long, token: String): Uri = Uri.Builder()
        .scheme("content")
        .authority("com.miragecam.module.video")
        .appendPath("video")
        .appendPath(revision.toString())
        .appendPath(token)
        .build()
    fun remove(context: Context, revision: Long, token: String = "") {
        if (revision > 0) {
            if (validToken(token)) {
                try {
                    context.revokeUriPermission(videoUri(revision, token), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) { }
            }
            videoFile(context, revision).delete()
        }
    }
}

/** No directory listing, writes, or access without the current random capability. */
class VideoContentProvider : ContentProvider() {
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context ?: throw FileNotFoundException("Not available")
        val parts = uri.pathSegments
        if (mode != "r" || parts.size != 3 || parts[0] != "video") throw FileNotFoundException("Not available")
        val revision = parts[1].toLongOrNull() ?: throw FileNotFoundException("Not available")
        if (revision <= 0) throw FileNotFoundException("Not available")
        val config = ConfigStore(app).loadConfig()
        if (revision != config.videoRevision || !VideoSharing.matches(config.videoToken, parts[2]))
            throw FileNotFoundException("Not available")
        return ParcelFileDescriptor.open(VideoSharing.videoFile(app, revision), ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

/** A scoped target presents the capability to obtain its own temporary read grant. */
class VideoAccessReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        resultCode = Activity.RESULT_CANCELED
        if (intent.action != "com.miragecam.module.VIDEO_ACCESS") return
        val revision = intent.getLongExtra("revision", 0L)
        val token = intent.getStringExtra("token") ?: return
        val target = intent.getStringExtra("target") ?: return
        @Suppress("DEPRECATION")
        val proof = intent.getParcelableExtra<PendingIntent>("proof") ?: return
        if (!target.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return
        val config = ConfigStore(context).loadConfig()
        if (revision <= 0 || revision != config.videoRevision || !VideoSharing.matches(config.videoToken, token)) return
        val targetUid = proof.creatorUid
        if (targetUid <= 0 || proof.creatorPackage != target) return
        // Cross-check PackageManager only when target is visible under Android 11+ package visibility.
        try {
            val pmUid = context.packageManager.getApplicationInfo(target, 0).uid
            if (pmUid != targetUid) return
        } catch (_: PackageManager.NameNotFoundException) {
            // Non-launcher / system / work-profile packages may be hidden from <queries>;
            // PendingIntent.creatorUid + creatorPackage are kernel/AMS-verified.
        } catch (_: Exception) {
            return
        }
        if (Build.VERSION.SDK_INT >= 34) {
            val uid = sentFromUid
            if (uid >= 0 && uid != targetUid) return
        }
        val uri = VideoSharing.videoUri(revision, token)
        try {
            context.grantUriPermission(target, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (context.checkUriPermission(uri, -1, targetUid, Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED)
                resultCode = Activity.RESULT_OK
        } catch (_: Exception) { }
    }
}
