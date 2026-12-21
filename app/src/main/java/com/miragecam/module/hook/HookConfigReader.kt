package com.miragecam.module.hook

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import com.miragecam.module.shared.VCamConfig
import com.miragecam.module.shared.VCamPrefsContract
import de.robv.android.xposed.XSharedPreferences

/**
 * Hook-side reader for LSPosed/Vector New XSharedPreferences.
 * Reloads lightweight config with throttling (~250ms to minimize MIUI/HyperOS IPC overhead)
 * and decodes the chunked Base64 photo only when photoRevision changes.
 */
object HookConfigReader {

    private const val RELOAD_INTERVAL_MS = 250L

    private var configPrefs: XSharedPreferences? = null
    private var mediaPrefs: XSharedPreferences? = null

    @Volatile
    private var lastReloadTimeMs: Long = 0L

    @Volatile
    private var cachedConfig: VCamConfig = VCamConfig()

    @Volatile
    private var lastLoggedConfigRev: Long = -1L

    @Volatile
    private var cachedPhotoRev: Long = -1L

    @Volatile
    private var cachedBitmap: Bitmap? = null

    private fun openPrefs(name: String): XSharedPreferences {
        return XSharedPreferences(VCamPrefsContract.MODULE_PACKAGE, name).apply {
            makeWorldReadable()
        }
    }

    private fun obtainConfigPrefs(allowRecreate: Boolean): XSharedPreferences {
        val current = configPrefs
        if (current != null) {
            val empty = try {
                current.all.isEmpty()
            } catch (_: Throwable) {
                false
            }
            if (!allowRecreate || !empty) {
                return current
            }
        }
        return openPrefs(VCamPrefsContract.CONFIG_PREFS_NAME).also { configPrefs = it }
    }

    private fun obtainMediaPrefs(allowRecreate: Boolean): XSharedPreferences {
        val current = mediaPrefs
        if (current != null) {
            val empty = try {
                current.all.isEmpty()
            } catch (_: Throwable) {
                false
            }
            if (!allowRecreate || !empty) {
                return current
            }
        }
        return openPrefs(VCamPrefsContract.MEDIA_PREFS_NAME).also { mediaPrefs = it }
    }

    @Synchronized
    fun getConfig(forceReload: Boolean = false): VCamConfig {
        val now = SystemClock.uptimeMillis()
        if (forceReload || now - lastReloadTimeMs >= RELOAD_INTERVAL_MS) {
            try {
                val prefs = obtainConfigPrefs(allowRecreate = forceReload)
                prefs.reload()
                val cfg = VCamConfig.fromPrefs(prefs)
                cachedConfig = cfg
                VCamLog.debugEnabled = cfg.debugLog
                lastReloadTimeMs = now
                if (cfg.configRevision != lastLoggedConfigRev) {
                    lastLoggedConfigRev = cfg.configRevision
                    VCamLog.i(
                        "Config synced rev=${cfg.configRevision} enabled=${cfg.enabled} " +
                            "autoSensor=${cfg.autoSensorOrientation} previewRot=${cfg.previewSensorRotation} " +
                            "autoAspect=${cfg.autoPreviewAspect} userRot=${cfg.rotationQuarter}"
                    )
                }
            } catch (t: Throwable) {
                VCamLog.e("Failed to reload config XSharedPreferences", t)
            }
        }
        return cachedConfig
    }

    @Synchronized
    fun getSourceBitmap(config: VCamConfig): Bitmap? {
        VideoFrameSource.frame(config.videoRevision, config.videoToken, config.fps)?.let { return it }
        if (!config.hasPhoto) {
            return null
        }
        val current = cachedBitmap
        if (cachedPhotoRev == config.photoRevision && current != null && !current.isRecycled) {
            return current
        }

        return try {
            val prefs = obtainMediaPrefs(allowRecreate = true)
            prefs.reload()
            val mediaRev = prefs.getLong(VCamPrefsContract.KEY_MEDIA_REV, 0L)
            val chunkCount = prefs.getInt(VCamPrefsContract.KEY_CHUNK_COUNT, 0)
            if (chunkCount <= 0) {
                VCamLog.d("mediaPrefs has chunkCount=$chunkCount (mediaRev=$mediaRev, expected=${config.photoRevision})")
                return current?.takeIf { !it.isRecycled }
            }

            val sb = StringBuilder(chunkCount * VCamPrefsContract.BASE64_CHUNK_SIZE)
            for (i in 0 until chunkCount) {
                val chunk = prefs.getString(VCamPrefsContract.KEY_CHUNK_PREFIX + i, null)
                if (chunk == null) {
                    VCamLog.e("Missing photo chunk $i/$chunkCount")
                    return current?.takeIf { !it.isRecycled }
                }
                sb.append(chunk)
            }

            val bytes = Base64.decode(sb.toString(), Base64.DEFAULT)
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (decoded != null) {
                cachedBitmap = decoded
                if (mediaRev == config.photoRevision) {
                    cachedPhotoRev = config.photoRevision
                }
                VCamLog.i("Decoded virtual photo ${decoded.width}x${decoded.height} (${bytes.size / 1024} KB, rev=$mediaRev)")
            } else {
                VCamLog.e("BitmapFactory.decodeByteArray returned null (bytes=${bytes.size})")
            }
            decoded ?: current?.takeIf { !it.isRecycled }
        } catch (t: Throwable) {
            VCamLog.e("Failed to decode virtual photo from XSharedPreferences", t)
            current?.takeIf { !it.isRecycled }
        }
    }
}
