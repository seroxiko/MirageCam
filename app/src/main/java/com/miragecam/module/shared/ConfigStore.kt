package com.miragecam.module.shared

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Base64
import androidx.exifinterface.media.ExifInterface
import com.miragecam.module.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class PresetSlot(
    val index: Int,
    val hasData: Boolean,
    val rotationQuarter: Int = 0,
    val fineRotation: Float = 0f,
    val mirrorH: Boolean = false,
    val mirrorV: Boolean = false,
    val zoom: Float = 1.0f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val scaleMode: ScaleMode = ScaleMode.CENTER_CROP
)

/**
 * App-side storage managing LSPosed/Vector New XSharedPreferences (MODE_WORLD_READABLE),
 * chunked Base64 photo sync, local preview cache, and 4 framing presets.
 */
class ConfigStore(private val context: Context) {

    val isXposedPrefsActive: Boolean
    private val configPrefs: SharedPreferences
    private val mediaPrefs: SharedPreferences
    private val presetsPrefs: SharedPreferences =
        context.getSharedPreferences(VCamPrefsContract.PRESETS_PREFS_NAME, Context.MODE_PRIVATE)

    init {
        val worldPair = openWorldReadableOrFallback()
        isXposedPrefsActive = worldPair.first
        configPrefs = worldPair.second.first
        mediaPrefs = worldPair.second.second
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    private fun openWorldReadableOrFallback(): Pair<Boolean, Pair<SharedPreferences, SharedPreferences>> {
        return try {
            val cfg = context.getSharedPreferences(
                VCamPrefsContract.CONFIG_PREFS_NAME,
                Context.MODE_WORLD_READABLE
            )
            val media = context.getSharedPreferences(
                VCamPrefsContract.MEDIA_PREFS_NAME,
                Context.MODE_WORLD_READABLE
            )
            true to (cfg to media)
        } catch (_: SecurityException) {
            val cfg = context.getSharedPreferences(
                VCamPrefsContract.CONFIG_PREFS_NAME,
                Context.MODE_PRIVATE
            )
            val media = context.getSharedPreferences(
                VCamPrefsContract.MEDIA_PREFS_NAME,
                Context.MODE_PRIVATE
            )
            false to (cfg to media)
        }
    }

    fun loadConfig(): VCamConfig = VCamConfig.fromPrefs(configPrefs)

    fun saveConfig(config: VCamConfig, synchronous: Boolean = false): VCamConfig {
        val nextRev = max(System.currentTimeMillis(), config.configRevision + 1L)
        val updated = config.copy(configRevision = nextRev)
        val editor = configPrefs.edit()
            .putBoolean(VCamPrefsContract.KEY_ENABLED, updated.enabled)
            .putInt(VCamPrefsContract.KEY_LENS_FILTER, updated.lensFilter.code)
            .putInt(VCamPrefsContract.KEY_SCALE_MODE, updated.scaleMode.code)
            .putInt(VCamPrefsContract.KEY_ROTATION_QUARTER, updated.rotationQuarter)
            .putFloat(VCamPrefsContract.KEY_FINE_ROTATION, updated.fineRotation)
            .putBoolean(VCamPrefsContract.KEY_MIRROR_H, updated.mirrorH)
            .putBoolean(VCamPrefsContract.KEY_MIRROR_V, updated.mirrorV)
            .putFloat(VCamPrefsContract.KEY_ZOOM, updated.zoom)
            .putFloat(VCamPrefsContract.KEY_PAN_X, updated.panX)
            .putFloat(VCamPrefsContract.KEY_PAN_Y, updated.panY)
            .putBoolean(VCamPrefsContract.KEY_AUTO_SENSOR_ORIENTATION, updated.autoSensorOrientation)
            .putBoolean(VCamPrefsContract.KEY_PREVIEW_SENSOR_ROTATION, updated.previewSensorRotation)
            .putBoolean(VCamPrefsContract.KEY_AUTO_PREVIEW_ASPECT, updated.autoPreviewAspect)
            .putBoolean(VCamPrefsContract.KEY_AUTO_MIRROR_FRONT, updated.autoMirrorFront)
            .putInt(VCamPrefsContract.KEY_FPS, updated.fps)
            .putBoolean(VCamPrefsContract.KEY_DEBUG_LOG, updated.debugLog)
            .putLong(VCamPrefsContract.KEY_CONFIG_REV, updated.configRevision)
            .putLong(VCamPrefsContract.KEY_PHOTO_REV, updated.photoRevision)
            .putInt(VCamPrefsContract.KEY_PHOTO_WIDTH, updated.photoWidth)
            .putInt(VCamPrefsContract.KEY_PHOTO_HEIGHT, updated.photoHeight)
            .putInt(VCamPrefsContract.KEY_PHOTO_BYTES, updated.photoBytesSize)
            .putLong("video_revision", updated.videoRevision)
            .putString("video_token", updated.videoToken)
        if (synchronous) editor.commit() else editor.apply()
        return updated
    }

    private fun localPhotoFile(): File = File(context.filesDir, "current_photo.jpg")

    fun loadLocalPreviewBitmap(): Bitmap? {
        val file = localPhotoFile()
        if (!file.exists()) return null
        return BitmapFactory.decodeFile(file.absolutePath)
    }

    /**
     * Imports a photo from [uri], normalizes EXIF orientation, downscales to MAX_IMPORT_EDGE_PX,
     * saves locally AND syncs chunked Base64 into MODE_WORLD_READABLE media prefs atomically.
     * Call on a background thread.
     */
    fun importPhoto(uri: Uri, currentConfig: VCamConfig): Pair<VCamConfig, Bitmap> {
        val exifOrientation = readExifOrientation(uri)
        val decoded = decodeSampledBitmap(uri, VCamPrefsContract.MAX_IMPORT_EDGE_PX)
            ?: throw IllegalArgumentException(context.getString(R.string.err_decode_image))

        val normalized = applyExifAndResize(decoded, exifOrientation, VCamPrefsContract.MAX_IMPORT_EDGE_PX)
        if (normalized !== decoded) {
            decoded.recycle()
        }

        val jpegBytes = ByteArrayOutputStream().use { out ->
            normalized.compress(Bitmap.CompressFormat.JPEG, VCamPrefsContract.IMPORT_JPEG_QUALITY, out)
            out.toByteArray()
        }

        // 1. Save local preview file
        FileOutputStream(localPhotoFile()).use { fos ->
            fos.write(jpegBytes)
            fos.flush()
        }

        // 2. Write chunked Base64 to mediaPrefs with commit() BEFORE bumping photoRevision
        val latestBeforeSave = loadConfig()
        val nextPhotoRev = max(
            System.currentTimeMillis(),
            max(currentConfig.photoRevision, latestBeforeSave.photoRevision) + 1L
        )
        writePhotoToMediaPrefs(jpegBytes, nextPhotoRev)

        // 3. Bump photoRevision in configPrefs synchronously (merging onto latest settings)
        val updated = saveConfig(
            latestBeforeSave.copy(
                photoRevision = nextPhotoRev,
                photoWidth = normalized.width,
                photoHeight = normalized.height,
                photoBytesSize = jpegBytes.size,
                videoRevision = 0L,
                videoToken = ""
            ),
            synchronous = true
        )
        if (latestBeforeSave.videoRevision > 0) {
            VideoSharing.remove(context, latestBeforeSave.videoRevision, latestBeforeSave.videoToken)
        }
        if (currentConfig.videoRevision > 0 && currentConfig.videoRevision != latestBeforeSave.videoRevision) {
            VideoSharing.remove(context, currentConfig.videoRevision, currentConfig.videoToken)
        }
        return updated to normalized
    }

    /** Copies video as a private file and shares its capability via LSPosed prefs. */
    fun importVideo(uri: Uri, currentConfig: VCamConfig): Pair<VCamConfig, Bitmap> {
        require(isXposedPrefsActive) { context.getString(R.string.err_enable_module_first) }
        val dir = File(context.filesDir, "video")
        check(dir.isDirectory || dir.mkdirs()) { context.getString(R.string.err_create_video_dir) }
        val temp = File.createTempFile("import-", ".tmp", dir)
        try {
            val input = context.contentResolver.openInputStream(uri) ?: error(context.getString(R.string.err_open_video))
            input.use { stream -> temp.outputStream().use { out -> stream.copyTo(out, 64 * 1024) } }
            require(temp.length() > 0) { context.getString(R.string.err_empty_file) }
            val decoder = MediaMetadataRetriever()
            val frame: Bitmap
            try {
                decoder.setDataSource(temp.absolutePath)
                val duration = decoder.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                require(duration > 0) { context.getString(R.string.err_video_duration) }
                frame = decoder.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: decoder.frameAtTime
                    ?: error(context.getString(R.string.err_video_first_frame))
            } finally { decoder.release() }
            val longest = max(frame.width, frame.height).coerceAtLeast(1)
            val preview = if (longest > 1024) Bitmap.createScaledBitmap(frame,
                max(1, frame.width * 1024 / longest), max(1, frame.height * 1024 / longest), true) else frame
            if (preview !== frame) frame.recycle()
            val jpeg = ByteArrayOutputStream().use { out ->
                check(preview.compress(Bitmap.CompressFormat.JPEG, 90, out)); out.toByteArray()
            }
            val latestBeforeSave = loadConfig()
            val revision = max(
                System.currentTimeMillis(),
                max(currentConfig.photoRevision, latestBeforeSave.photoRevision) + 1L
            )
            val destination = VideoSharing.videoFile(context, revision)
            check(temp.renameTo(destination)) { context.getString(R.string.err_save_video) }
            try {
                FileOutputStream(localPhotoFile()).use { it.write(jpeg) }
                writePhotoToMediaPrefs(jpeg, revision)
                val updated = saveConfig(
                    latestBeforeSave.copy(
                        photoRevision = revision,
                        photoWidth = preview.width,
                        photoHeight = preview.height,
                        photoBytesSize = jpeg.size,
                        videoRevision = revision,
                        videoToken = VideoSharing.newToken()
                    ),
                    synchronous = true
                )
                if (latestBeforeSave.videoRevision > 0 && latestBeforeSave.videoRevision != revision) {
                    VideoSharing.remove(context, latestBeforeSave.videoRevision, latestBeforeSave.videoToken)
                }
                if (currentConfig.videoRevision > 0 &&
                    currentConfig.videoRevision != revision &&
                    currentConfig.videoRevision != latestBeforeSave.videoRevision
                ) {
                    VideoSharing.remove(context, currentConfig.videoRevision, currentConfig.videoToken)
                }
                return updated to preview
            } catch (failure: Throwable) { destination.delete(); throw failure }
        } finally { temp.delete() }
    }

    /** Upgrade videos saved by the earlier experimental build without exposing them. */
    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    fun migrateLegacyVideoIfNeeded(config: VCamConfig) {
        val revision = config.videoRevision
        if (revision <= 0 || !isXposedPrefsActive || VideoSharing.videoFile(context, revision).isFile) return
        val prefs = context.getSharedPreferences("vcam_video", Context.MODE_WORLD_READABLE)
        if (prefs.getLong("revision", 0L) != revision) return
        val count = prefs.getInt("count", 0)
        if (count !in 1..350) return
        val text = StringBuilder()
        for (i in 0 until count) text.append(prefs.getString("chunk_$i", null) ?: return)
        val bytes = Base64.decode(text.toString(), Base64.DEFAULT)
        if (bytes.size !in 1..(8 * 1024 * 1024)) return
        val target = VideoSharing.videoFile(context, revision)
        if (!target.parentFile!!.isDirectory && !target.parentFile!!.mkdirs()) return
        val temp = File.createTempFile("migration-", ".tmp", target.parentFile)
        try {
            temp.writeBytes(bytes)
            if (temp.renameTo(target)) {
                prefs.edit().clear().commit()
            }
        } finally { temp.delete() }
    }

    fun ensureVideoCapability(config: VCamConfig): VCamConfig {
        val latest = loadConfig()
        if (latest.videoRevision <= 0 || !isXposedPrefsActive ||
            !VideoSharing.videoFile(context, latest.videoRevision).isFile ||
            VideoSharing.validToken(latest.videoToken)
        ) {
            return latest
        }
        return saveConfig(latest.copy(videoToken = VideoSharing.newToken()), synchronous = true)
    }

    /**
     * Re-syncs the existing local photo into MODE_WORLD_READABLE prefs
     * (useful right after the user activates the module in LSPosed/Vector and restarts the app).
     */
    fun resyncLocalPhotoIfNeeded(currentConfig: VCamConfig): VCamConfig {
        if (!isXposedPrefsActive) return currentConfig
        val file = localPhotoFile()
        if (!file.exists()) return currentConfig
        val latest = loadConfig()
        val existingRev = mediaPrefs.getLong(VCamPrefsContract.KEY_MEDIA_REV, 0L)
        val existingChunks = mediaPrefs.getInt(VCamPrefsContract.KEY_CHUNK_COUNT, 0)
        if (existingRev > 0L && existingChunks > 0 && existingRev == latest.photoRevision) {
            return latest
        }
        val bytes = file.readBytes()
        if (bytes.isEmpty()) return latest
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val nextPhotoRev = max(
            System.currentTimeMillis(),
            max(currentConfig.photoRevision, latest.photoRevision) + 1L
        )
        writePhotoToMediaPrefs(bytes, nextPhotoRev)
        return saveConfig(
            latest.copy(
                photoRevision = nextPhotoRev,
                photoWidth = opts.outWidth.coerceAtLeast(0),
                photoHeight = opts.outHeight.coerceAtLeast(0),
                photoBytesSize = bytes.size
            ),
            synchronous = true
        )
    }

    private fun writePhotoToMediaPrefs(jpegBytes: ByteArray, photoRev: Long) {
        val base64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val chunkSize = VCamPrefsContract.BASE64_CHUNK_SIZE
        val chunkCount = (base64.length + chunkSize - 1) / chunkSize

        val editor = mediaPrefs.edit().clear()
        editor.putLong(VCamPrefsContract.KEY_MEDIA_REV, photoRev)
        editor.putInt(VCamPrefsContract.KEY_CHUNK_COUNT, chunkCount)
        for (i in 0 until chunkCount) {
            val start = i * chunkSize
            val end = minOf(start + chunkSize, base64.length)
            editor.putString(VCamPrefsContract.KEY_CHUNK_PREFIX + i, base64.substring(start, end))
        }
        editor.commit()
    }

    fun loadPreset(index: Int): PresetSlot {
        val p = "p${index}_"
        val hasData = presetsPrefs.getBoolean(p + "used", false)
        if (!hasData) return PresetSlot(index = index, hasData = false)
        return PresetSlot(
            index = index,
            hasData = true,
            rotationQuarter = presetsPrefs.getInt(p + "rotQ", 0),
            fineRotation = presetsPrefs.getFloat(p + "rotF", 0f),
            mirrorH = presetsPrefs.getBoolean(p + "mirH", false),
            mirrorV = presetsPrefs.getBoolean(p + "mirV", false),
            zoom = presetsPrefs.getFloat(p + "zoom", 1f),
            panX = presetsPrefs.getFloat(p + "panX", 0f),
            panY = presetsPrefs.getFloat(p + "panY", 0f),
            scaleMode = ScaleMode.fromCode(presetsPrefs.getInt(p + "scale", 0))
        )
    }

    fun savePreset(index: Int, config: VCamConfig) {
        val p = "p${index}_"
        presetsPrefs.edit()
            .putBoolean(p + "used", true)
            .putInt(p + "rotQ", config.rotationQuarter)
            .putFloat(p + "rotF", config.fineRotation)
            .putBoolean(p + "mirH", config.mirrorH)
            .putBoolean(p + "mirV", config.mirrorV)
            .putFloat(p + "zoom", config.zoom)
            .putFloat(p + "panX", config.panX)
            .putFloat(p + "panY", config.panY)
            .putInt(p + "scale", config.scaleMode.code)
            .apply()
    }

    private fun readExifOrientation(uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Throwable) {
            ExifInterface.ORIENTATION_NORMAL
        }
    }

    private fun decodeSampledBitmap(uri: Uri, maxEdge: Int): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, boundsOpts)
        }
        val origW = boundsOpts.outWidth
        val origH = boundsOpts.outHeight
        if (origW <= 0 || origH <= 0) return null

        var sampleSize = 1
        while (max(origW / sampleSize, origH / sampleSize) > maxEdge * 2) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return context.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOpts)
        }
    }

    private fun applyExifAndResize(src: Bitmap, exifOrientation: Int, maxEdge: Int): Bitmap {
        val matrix = Matrix()
        when (exifOrientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
        }

        val longest = max(src.width, src.height)
        if (longest > maxEdge) {
            val factor = maxEdge.toFloat() / longest.toFloat()
            matrix.postScale(factor, factor)
        }

        val transformed = if (matrix.isIdentity) {
            src
        } else {
            Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        }
        // Always ensure even dimensions for YUV compatibility (including when matrix.isIdentity)
        val evenW = (transformed.width and 1.inv()).coerceAtLeast(2)
        val evenH = (transformed.height and 1.inv()).coerceAtLeast(2)
        return if (evenW != transformed.width || evenH != transformed.height) {
            val scaled = Bitmap.createScaledBitmap(transformed, evenW, evenH, true)
            if (scaled !== transformed && transformed !== src) {
                transformed.recycle()
            }
            scaled
        } else {
            transformed
        }
    }
}
