package com.miragecam.module.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.miragecam.module.BuildConfig
import com.miragecam.module.R
import com.miragecam.module.shared.ConfigStore
import com.miragecam.module.shared.DeviceProfile
import com.miragecam.module.shared.LensFilter
import com.miragecam.module.shared.ScaleMode
import com.miragecam.module.shared.VCamConfig
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var store: ConfigStore
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var config: VCamConfig = VCamConfig()
    private var previewBitmap: Bitmap? = null
    private var isBindingUi = false
    private var hasPendingDebouncedSave = false

    private val debouncedSaveRunnable = Runnable {
        if (hasPendingDebouncedSave) {
            hasPendingDebouncedSave = false
            config = store.saveConfig(config, synchronous = true)
        }
    }

    private lateinit var tvVersionPill: TextView
    private lateinit var tvDeviceProfile: TextView
    private lateinit var tvFpsHint: TextView
    private lateinit var cardStatus: MaterialCardView
    private lateinit var tvModuleStatus: TextView
    private lateinit var tvModuleSubStatus: TextView
    private lateinit var switchEnabled: MaterialSwitch
    private lateinit var chipGroupLens: ChipGroup
    private lateinit var chipGroupAspect: ChipGroup
    private lateinit var chipGroupScale: ChipGroup
    private lateinit var chipGroupFps: ChipGroup
    private lateinit var tvPhotoMeta: TextView
    private lateinit var framingPreview: FramingPreviewView
    private lateinit var btnPickPhoto: MaterialButton
    private lateinit var btnPickVideo: MaterialButton
    private lateinit var btnRotLeft: MaterialButton
    private lateinit var btnRotRight: MaterialButton
    private lateinit var btnMirrorH: MaterialButton
    private lateinit var btnMirrorV: MaterialButton
    private lateinit var btnResetTransform: MaterialButton
    private lateinit var tvZoomLabel: TextView
    private lateinit var sliderZoom: Slider
    private lateinit var tvFineRotLabel: TextView
    private lateinit var sliderFineRot: Slider
    private lateinit var presetButtons: List<MaterialButton>
    private lateinit var switchAutoSensorOri: MaterialSwitch
    private lateinit var switchAutoPreviewAspect: MaterialSwitch
    private lateinit var switchPreviewSensorRot: MaterialSwitch
    private lateinit var switchAutoMirrorFront: MaterialSwitch
    private lateinit var switchDebugLog: MaterialSwitch
    private lateinit var btnGithubStar: MaterialButton

    private val pickMediaLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) {
                importSelectedPhoto(uri)
            }
        }

    private val openDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                importSelectedPhoto(uri)
            }
        }

    private val openVideoLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSelectedVideo(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val rootContent: View = findViewById(R.id.rootContent)
        val basePadL = rootContent.paddingLeft
        val basePadT = rootContent.paddingTop
        val basePadR = rootContent.paddingRight
        val basePadB = rootContent.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(rootContent) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                basePadL + bars.left,
                basePadT + bars.top,
                basePadR + bars.right,
                basePadB + bars.bottom
            )
            insets
        }

        store = ConfigStore(this)
        bindViews()
        tvVersionPill.text = "v${BuildConfig.VERSION_NAME}"
        setupListeners()

        val profile = DeviceProfile.current
        tvDeviceProfile.text = getString(
            R.string.device_profile_format,
            profile.summaryLabel,
            Build.VERSION.RELEASE,
            Build.VERSION.SDK_INT
        )
        tvFpsHint.text = getString(R.string.fps_hint_recommended, profile.recommendedFps)

        config = store.loadConfig()
        bindConfigToUi()
        refreshStatusBanner()
        refreshPresetButtons()

        // Load preview bitmap and sync local photo to XSharedPreferences if module was just enabled
        val initialSnapshot = config
        ioExecutor.execute {
            var synced = store.resyncLocalPhotoIfNeeded(initialSnapshot)
            try {
                store.migrateLegacyVideoIfNeeded(synced)
                synced = store.ensureVideoCapability(synced)
            } catch (_: Throwable) { }
            val bmp = store.loadLocalPreviewBitmap()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                config = mergeMediaFields(config, synced)
                if (hasPendingDebouncedSave) flushPendingConfigSave()
                previewBitmap = bmp
                bindConfigToUi()
                refreshStatusBanner()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        flushPendingConfigSave()
    }

    override fun onDestroy() {
        super.onDestroy()
        flushPendingConfigSave()
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdown()
    }

    private fun scheduleDebouncedSave() {
        hasPendingDebouncedSave = true
        mainHandler.removeCallbacks(debouncedSaveRunnable)
        mainHandler.postDelayed(debouncedSaveRunnable, GESTURE_SAVE_DEBOUNCE_MS)
    }

    private fun flushPendingConfigSave() {
        mainHandler.removeCallbacks(debouncedSaveRunnable)
        if (hasPendingDebouncedSave) {
            hasPendingDebouncedSave = false
            config = store.saveConfig(config, synchronous = true)
        }
    }

    private fun bindViews() {
        tvVersionPill = findViewById(R.id.tvVersionPill)
        tvDeviceProfile = findViewById(R.id.tvDeviceProfile)
        tvFpsHint = findViewById(R.id.tvFpsHint)
        cardStatus = findViewById(R.id.cardStatus)
        tvModuleStatus = findViewById(R.id.tvModuleStatus)
        tvModuleSubStatus = findViewById(R.id.tvModuleSubStatus)
        switchEnabled = findViewById(R.id.switchEnabled)
        chipGroupLens = findViewById(R.id.chipGroupLens)
        chipGroupAspect = findViewById(R.id.chipGroupAspect)
        chipGroupScale = findViewById(R.id.chipGroupScale)
        chipGroupFps = findViewById(R.id.chipGroupFps)
        tvPhotoMeta = findViewById(R.id.tvPhotoMeta)
        framingPreview = findViewById(R.id.framingPreview)
        btnPickPhoto = findViewById(R.id.btnPickPhoto)
        btnPickVideo = findViewById(R.id.btnPickVideo)
        btnRotLeft = findViewById(R.id.btnRotLeft)
        btnRotRight = findViewById(R.id.btnRotRight)
        btnMirrorH = findViewById(R.id.btnMirrorH)
        btnMirrorV = findViewById(R.id.btnMirrorV)
        btnResetTransform = findViewById(R.id.btnResetTransform)
        tvZoomLabel = findViewById(R.id.tvZoomLabel)
        sliderZoom = findViewById(R.id.sliderZoom)
        tvFineRotLabel = findViewById(R.id.tvFineRotLabel)
        sliderFineRot = findViewById(R.id.sliderFineRot)
        presetButtons = listOf(
            findViewById(R.id.btnPreset1),
            findViewById(R.id.btnPreset2),
            findViewById(R.id.btnPreset3),
            findViewById(R.id.btnPreset4)
        )
        switchAutoSensorOri = findViewById(R.id.switchAutoSensorOri)
        switchAutoPreviewAspect = findViewById(R.id.switchAutoPreviewAspect)
        switchPreviewSensorRot = findViewById(R.id.switchPreviewSensorRot)
        switchAutoMirrorFront = findViewById(R.id.switchAutoMirrorFront)
        switchDebugLog = findViewById(R.id.switchDebugLog)
        btnGithubStar = findViewById(R.id.btnGithubStar)
    }

    private fun setupListeners() {
        switchEnabled.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            if (checked && !config.hasPhoto && previewBitmap == null) {
                Toast.makeText(this, getString(R.string.toast_pick_media_first), Toast.LENGTH_SHORT).show()
                isBindingUi = true
                switchEnabled.isChecked = false
                isBindingUi = false
                return@setOnCheckedChangeListener
            }
            updateConfig { it.copy(enabled = checked) }
        }

        chipGroupLens.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val filter = when (checkedIds.firstOrNull()) {
                R.id.chipLensBack -> LensFilter.BACK_ONLY
                R.id.chipLensFront -> LensFilter.FRONT_ONLY
                else -> LensFilter.ALL
            }
            updateConfig { it.copy(lensFilter = filter) }
        }

        chipGroupAspect.setOnCheckedStateChangeListener { _, checkedIds ->
            when (checkedIds.firstOrNull()) {
                R.id.chipAspect916 -> framingPreview.setAspectRatio(9f, 16f)
                R.id.chipAspect43 -> framingPreview.setAspectRatio(4f, 3f)
                R.id.chipAspect11 -> framingPreview.setAspectRatio(1f, 1f)
                else -> framingPreview.setAspectRatio(3f, 4f)
            }
        }

        chipGroupScale.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val mode = if (checkedIds.firstOrNull() == R.id.chipScaleFit) {
                ScaleMode.FIT_CENTER
            } else {
                ScaleMode.CENTER_CROP
            }
            updateConfig { it.copy(scaleMode = mode) }
        }

        chipGroupFps.setOnCheckedStateChangeListener { _, checkedIds ->
            if (isBindingUi) return@setOnCheckedStateChangeListener
            val fps = when (checkedIds.firstOrNull()) {
                R.id.chipFps15 -> 15
                R.id.chipFps24 -> 24
                R.id.chipFps30 -> 30
                else -> 20
            }
            updateConfig { it.copy(fps = fps) }
        }

        btnPickPhoto.setOnClickListener {
            try {
                pickMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            } catch (_: Throwable) {
                openDocumentLauncher.launch(arrayOf("image/*"))
            }
        }

        btnPickVideo.setOnClickListener { openVideoLauncher.launch(arrayOf("video/*")) }

        btnRotLeft.setOnClickListener {
            updateConfig { it.copy(rotationQuarter = (it.rotationQuarter + 270) % 360) }
        }

        btnRotRight.setOnClickListener {
            updateConfig { it.copy(rotationQuarter = (it.rotationQuarter + 90) % 360) }
        }

        btnMirrorH.setOnClickListener {
            updateConfig { it.copy(mirrorH = !it.mirrorH) }
        }

        btnMirrorV.setOnClickListener {
            updateConfig { it.copy(mirrorV = !it.mirrorV) }
        }

        btnResetTransform.setOnClickListener {
            resetFraming()
        }

        sliderZoom.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isBindingUi) return@addOnChangeListener
            config = config.copy(zoom = value)
            updateLabels()
            framingPreview.updateState(previewBitmap, config)
            scheduleDebouncedSave()
        }
        sliderZoom.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) = flushPendingConfigSave()
        })

        sliderFineRot.addOnChangeListener { _, value, fromUser ->
            if (!fromUser || isBindingUi) return@addOnChangeListener
            config = config.copy(fineRotation = value)
            updateLabels()
            framingPreview.updateState(previewBitmap, config)
            scheduleDebouncedSave()
        }
        sliderFineRot.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) = Unit
            override fun onStopTrackingTouch(slider: Slider) = flushPendingConfigSave()
        })

        presetButtons.forEachIndexed { idx, btn ->
            btn.setOnClickListener {
                val slot = store.loadPreset(idx)
                if (!slot.hasData) {
                    Toast.makeText(
                        this,
                        getString(R.string.toast_preset_empty, idx + 1),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    updateConfig {
                        it.copy(
                            rotationQuarter = slot.rotationQuarter,
                            fineRotation = slot.fineRotation,
                            mirrorH = slot.mirrorH,
                            mirrorV = slot.mirrorV,
                            zoom = slot.zoom,
                            panX = slot.panX,
                            panY = slot.panY,
                            scaleMode = slot.scaleMode
                        )
                    }
                    Toast.makeText(this, getString(R.string.toast_preset_loaded, idx + 1), Toast.LENGTH_SHORT).show()
                }
            }
            btn.setOnLongClickListener {
                flushPendingConfigSave()
                store.savePreset(idx, config)
                refreshPresetButtons()
                Toast.makeText(this, getString(R.string.toast_preset_saved, idx + 1), Toast.LENGTH_SHORT).show()
                true
            }
        }

        switchAutoSensorOri.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            updateConfig { it.copy(autoSensorOrientation = checked) }
        }

        switchAutoPreviewAspect.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            updateConfig { it.copy(autoPreviewAspect = checked) }
        }

        switchPreviewSensorRot.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            updateConfig { it.copy(previewSensorRotation = checked) }
        }

        switchAutoMirrorFront.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            updateConfig { it.copy(autoMirrorFront = checked) }
        }

        switchDebugLog.setOnCheckedChangeListener { _, checked ->
            if (isBindingUi) return@setOnCheckedChangeListener
            updateConfig { it.copy(debugLog = checked) }
        }

        btnGithubStar.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_REPO_URL)))
            } catch (_: Throwable) {
                Toast.makeText(this, GITHUB_REPO_URL, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun resetFraming() {
        updateConfig {
            it.copy(
                rotationQuarter = 0,
                fineRotation = 0f,
                mirrorH = false,
                mirrorV = false,
                zoom = 1.0f,
                panX = 0f,
                panY = 0f
            )
        }
    }

    private fun updateConfig(transform: (VCamConfig) -> VCamConfig) {
        mainHandler.removeCallbacks(debouncedSaveRunnable)
        hasPendingDebouncedSave = false
        config = store.saveConfig(transform(config), synchronous = true)
        bindConfigToUi()
    }

    private fun mergeMediaFields(current: VCamConfig, imported: VCamConfig): VCamConfig = current.copy(
        configRevision = maxOf(current.configRevision, imported.configRevision),
        photoRevision = imported.photoRevision,
        photoWidth = imported.photoWidth,
        photoHeight = imported.photoHeight,
        photoBytesSize = imported.photoBytesSize,
        videoRevision = imported.videoRevision,
        videoToken = imported.videoToken
    )

    private fun importSelectedPhoto(uri: Uri) {
        flushPendingConfigSave()
        btnPickPhoto.isEnabled = false
        btnPickVideo.isEnabled = false
        btnPickPhoto.text = getString(R.string.btn_pick_photo_loading)
        val snapshot = config
        ioExecutor.execute {
            try {
                val (updated, bmp) = store.importPhoto(uri, snapshot)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    config = mergeMediaFields(config, updated)
                    if (hasPendingDebouncedSave) flushPendingConfigSave()
                    previewBitmap = bmp
                    btnPickPhoto.isEnabled = true
                    btnPickVideo.isEnabled = true
                    btnPickPhoto.text = getString(R.string.btn_pick_photo)
                    bindConfigToUi()
                    refreshStatusBanner()
                    Toast.makeText(
                        this,
                        getString(R.string.toast_photo_loaded, updated.photoWidth, updated.photoHeight, updated.photoBytesSize / 1024),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnPickPhoto.isEnabled = true
                    btnPickVideo.isEnabled = true
                    btnPickPhoto.text = getString(R.string.btn_pick_photo)
                    Toast.makeText(this, getString(R.string.toast_photo_error, t.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun importSelectedVideo(uri: Uri) {
        flushPendingConfigSave()
        btnPickVideo.isEnabled = false
        btnPickPhoto.isEnabled = false
        btnPickVideo.text = getString(R.string.btn_pick_video_loading)
        val snapshot = config
        ioExecutor.execute {
            try {
                val (updated, bmp) = store.importVideo(uri, snapshot)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    config = mergeMediaFields(config, updated)
                    if (hasPendingDebouncedSave) flushPendingConfigSave()
                    previewBitmap = bmp
                    btnPickVideo.isEnabled = true
                    btnPickPhoto.isEnabled = true
                    btnPickVideo.text = getString(R.string.btn_pick_video)
                    bindConfigToUi()
                    refreshStatusBanner()
                    Toast.makeText(this, getString(R.string.toast_video_loaded), Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    btnPickVideo.isEnabled = true
                    btnPickPhoto.isEnabled = true
                    btnPickVideo.text = getString(R.string.btn_pick_video)
                    Toast.makeText(this, getString(R.string.toast_video_error, t.message.orEmpty()), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun bindConfigToUi() {
        isBindingUi = true
        switchEnabled.isChecked = config.enabled

        val lensId = when (config.lensFilter) {
            LensFilter.ALL -> R.id.chipLensAll
            LensFilter.BACK_ONLY -> R.id.chipLensBack
            LensFilter.FRONT_ONLY -> R.id.chipLensFront
        }
        chipGroupLens.check(lensId)

        val scaleId = when (config.scaleMode) {
            ScaleMode.CENTER_CROP -> R.id.chipScaleCrop
            ScaleMode.FIT_CENTER -> R.id.chipScaleFit
        }
        chipGroupScale.check(scaleId)

        val fpsId = when {
            config.fps <= 17 -> R.id.chipFps15
            config.fps <= 22 -> R.id.chipFps20
            config.fps <= 27 -> R.id.chipFps24
            else -> R.id.chipFps30
        }
        chipGroupFps.check(fpsId)

        sliderZoom.value = ((config.zoom * 20f).toInt() / 20f).coerceIn(0.5f, 3.0f)
        sliderFineRot.value = config.fineRotation.toInt().toFloat().coerceIn(-45f, 45f)

        btnMirrorH.text = getString(if (config.mirrorH) R.string.btn_mirror_h_active else R.string.btn_mirror_h)
        btnMirrorV.text = getString(if (config.mirrorV) R.string.btn_mirror_v_active else R.string.btn_mirror_v)

        switchAutoSensorOri.isChecked = config.autoSensorOrientation
        switchAutoPreviewAspect.isChecked = config.autoPreviewAspect
        switchPreviewSensorRot.isChecked = config.previewSensorRotation
        switchAutoMirrorFront.isChecked = config.autoMirrorFront
        switchDebugLog.isChecked = config.debugLog

        updateLabels()
        framingPreview.updateState(previewBitmap, config)
        isBindingUi = false
    }

    private fun updateLabels() {
        tvZoomLabel.text = getString(R.string.label_zoom, config.zoom)
        tvFineRotLabel.text = getString(
            R.string.label_fine_rot,
            config.fineRotation,
            config.totalUserRotationDegrees
        )
        tvPhotoMeta.text = when {
            config.videoRevision > 0L -> getString(R.string.meta_video, config.photoWidth, config.photoHeight)
            config.hasPhoto -> getString(R.string.meta_photo, config.photoWidth, config.photoHeight, config.photoBytesSize / 1024)
            else -> getString(R.string.meta_none)
        }
    }

    private fun refreshStatusBanner() {
        if (store.isXposedPrefsActive) {
            cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_active_bg))
            cardStatus.strokeColor = ContextCompat.getColor(this, R.color.status_active_stroke)
            tvModuleStatus.setTextColor(ContextCompat.getColor(this, R.color.status_active_text))
            tvModuleStatus.text = getString(R.string.status_active_title)
            tvModuleSubStatus.text = when {
                config.videoRevision > 0L && DeviceProfile.current.hasAggressiveBgLimits ->
                    getString(R.string.status_active_video_bg_sub)
                config.videoRevision > 0L ->
                    getString(R.string.status_active_video_sub)
                else ->
                    getString(R.string.status_active_sub)
            }
        } else {
            cardStatus.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_inactive_bg))
            cardStatus.strokeColor = ContextCompat.getColor(this, R.color.status_inactive_stroke)
            tvModuleStatus.setTextColor(ContextCompat.getColor(this, R.color.status_inactive_text))
            tvModuleStatus.text = getString(R.string.status_inactive_title)
            tvModuleSubStatus.text = getString(R.string.status_inactive_sub)
        }
    }

    private fun refreshPresetButtons() {
        presetButtons.forEachIndexed { idx, btn ->
            val slot = store.loadPreset(idx)
            btn.text = if (slot.hasData) "P${idx + 1} ●" else "P${idx + 1}"
        }
    }

    companion object {
        private const val GESTURE_SAVE_DEBOUNCE_MS = 65L
        private const val GITHUB_REPO_URL = "https://github.com/seroxiko/MirageCam"
    }
}
