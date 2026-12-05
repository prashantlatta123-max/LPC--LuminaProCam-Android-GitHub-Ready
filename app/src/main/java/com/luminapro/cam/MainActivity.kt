package com.luminapro.cam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaActionSound
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.luminapro.cam.camera.Camera2Controller
import com.luminapro.cam.data.PresetRepository
import com.luminapro.cam.databinding.ActivityMainBinding
import com.luminapro.cam.gl.CameraGLRenderer
import com.luminapro.cam.gl.CubeLutParser
import com.luminapro.cam.model.AppSettings
import com.luminapro.cam.model.AspectMode
import com.luminapro.cam.model.BracketingMode
import com.luminapro.cam.model.GridMode
import com.luminapro.cam.model.MasterPreset
import com.luminapro.cam.model.PeakingColor
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: PresetRepository
    private lateinit var cameraController: Camera2Controller
    private lateinit var glRenderer: CameraGLRenderer

    private var surfaceTexture: SurfaceTexture? = null
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private val shutterSound = MediaActionSound()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var activePreset: MasterPreset
    private lateinit var appSettings: AppSettings

    private var dualSaveRaw = true
    private var timerSeconds = 0
    private var aspectMode = AspectMode.RATIO_4_3
    private var bracketingMode = BracketingMode.OFF
    private var activeProParam = "ISO"
    private var selectedHslIndex = 0
    private var overlayCycleState = 0 // Cycles Zebra / Focus Peaking / Histogram combos
    private var lastSavedUri: Uri? = null

    private val hslNames = arrayOf("Red", "Orange", "Yellow", "Green", "Aqua", "Blue", "Purple", "Magenta")
    private val hslColors = intArrayOf(
        Color.parseColor("#FF453A"),
        Color.parseColor("#FF9F0A"),
        Color.parseColor("#FFD60A"),
        Color.parseColor("#30D158"),
        Color.parseColor("#64D2FF"),
        Color.parseColor("#0A84FF"),
        Color.parseColor("#BF5AF2"),
        Color.parseColor("#FF375F")
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            surfaceTexture?.let { cameraController.openCamera(it) }
        } else {
            Toast.makeText(this, getString(R.string.permission_camera_required), Toast.LENGTH_LONG).show()
        }
    }

    private val lutPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) loadCubeLut(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = PresetRepository(this)
        appSettings = repo.loadSettings()
        activePreset = repo.getBuiltInPresets().first().deepCopy()

        shutterSound.load(MediaActionSound.SHUTTER_CLICK)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        cameraController = Camera2Controller(this) { msg ->
            runOnUiThread { showHud(msg) }
        }

        setupGLViewfinder()
        setupTopBar()
        setupBottomDock()
        setupProDrawerTabs()
        setupProCamControls()
        setupAmbianceControls()
        setupHslControls()
        setupPresetControls()
        setupViewfinderGestures()
        applySettingsToEngine()
        applyPresetToEngine(activePreset)
    }

    private fun setupGLViewfinder() {
        binding.glSurfaceView.setEGLContextClientVersion(3)
        glRenderer = CameraGLRenderer(
            context = this,
            onSurfaceTextureReady = { st ->
                surfaceTexture = st
                runOnUiThread { openCameraIfPermitted() }
            },
            onHistogramReady = { r, g, b ->
                binding.cameraOverlay.updateHistogram(r, g, b)
            }
        )
        binding.glSurfaceView.setRenderer(glRenderer)
        binding.glSurfaceView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
    }

    private fun openCameraIfPermitted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            surfaceTexture?.let { cameraController.openCamera(it) }
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun setupTopBar() {
        binding.btnFlash.setOnClickListener {
            cameraController.flashMode = (cameraController.flashMode + 1) % 3
            binding.btnFlash.text = when (cameraController.flashMode) {
                1 -> "⚡AUTO"
                2 -> "⚡ON"
                else -> "⚡OFF"
            }
            binding.btnFlash.setTextColor(
                if (cameraController.flashMode == 0) Color.WHITE else Color.parseColor("#FFD60A")
            )
            cameraController.updatePreviewRequest()
        }

        binding.btnRawToggle.setOnClickListener {
            dualSaveRaw = !dualSaveRaw
            binding.btnRawToggle.text = if (dualSaveRaw) "RAW+JPG" else "JPG"
            binding.btnRawToggle.setTextColor(
                if (dualSaveRaw) Color.parseColor("#FFD60A") else Color.GRAY
            )
            showHud(if (dualSaveRaw) "Dual-Save: RAW (DNG) + Graded JPG" else "Graded JPG Only")
        }

        binding.btnTimer.setOnClickListener {
            timerSeconds = when (timerSeconds) {
                0 -> 3
                3 -> 10
                else -> 0
            }
            binding.btnTimer.text = "⏱${timerSeconds}s"
            binding.btnTimer.setTextColor(
                if (timerSeconds > 0) Color.parseColor("#FFD60A") else Color.WHITE
            )
        }

        binding.btnProChevron.setOnClickListener {
            val open = binding.proDrawer.visibility != View.VISIBLE
            binding.proDrawer.visibility = if (open) View.VISIBLE else View.GONE
            binding.btnProChevron.text = if (open) "⌄" else "⌃"
            binding.btnProChevron.setTextColor(if (open) Color.parseColor("#FFD60A") else Color.WHITE)
        }

        binding.btnAspect.setOnClickListener {
            aspectMode = when (aspectMode) {
                AspectMode.RATIO_4_3 -> AspectMode.RATIO_16_9
                AspectMode.RATIO_16_9 -> AspectMode.RATIO_1_1
                AspectMode.RATIO_1_1 -> AspectMode.RATIO_4_3
            }
            binding.btnAspect.text = aspectMode.label
            val lp = binding.glSurfaceView.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
            lp.dimensionRatio = when (aspectMode) {
                AspectMode.RATIO_4_3 -> "3:4"
                AspectMode.RATIO_16_9 -> "9:16"
                AspectMode.RATIO_1_1 -> "1:1"
            }
            binding.glSurfaceView.layoutParams = lp
            showHud("Aspect Ratio: ${aspectMode.label}")
        }

        binding.btnProOverlays.setOnClickListener {
            overlayCycleState = (overlayCycleState + 1) % 5
            when (overlayCycleState) {
                0 -> {
                    glRenderer.showZebra = false
                    glRenderer.showFocusPeaking = false
                    glRenderer.showHistogram = false
                    binding.cameraOverlay.showHistogram = false
                    binding.btnProOverlays.text = "Z|FP|H"
                    binding.btnProOverlays.setTextColor(Color.GRAY)
                    showHud("Pro Overlays: OFF")
                }
                1 -> {
                    glRenderer.showHistogram = true
                    binding.cameraOverlay.showHistogram = true
                    binding.btnProOverlays.text = "HIST"
                    binding.btnProOverlays.setTextColor(Color.parseColor("#FFD60A"))
                    showHud("Live RGB Histogram: ON")
                }
                2 -> {
                    glRenderer.showZebra = true
                    binding.btnProOverlays.text = "Z+H"
                    showHud("Zebra Stripes + Histogram: ON")
                }
                3 -> {
                    glRenderer.showFocusPeaking = true
                    binding.btnProOverlays.text = "ALL"
                    showHud("Zebra + Focus Peaking + Histogram: ON")
                }
                4 -> {
                    glRenderer.showZebra = false
                    glRenderer.showHistogram = false
                    binding.cameraOverlay.showHistogram = false
                    glRenderer.showFocusPeaking = true
                    binding.btnProOverlays.text = "FP"
                    showHud("Focus Peaking: ON")
                }
            }
        }

        binding.btnSettings.setOnClickListener { showSettingsDialog() }
    }

    private fun setupBottomDock() {
        val zoomButtons = listOf(
            binding.btnZoom05 to 1.0f,
            binding.btnZoom1 to 1.0f,
            binding.btnZoom2 to 2.0f,
            binding.btnZoom3 to 3.0f
        )
        zoomButtons.forEach { (btn, z) ->
            btn.setOnClickListener {
                cameraController.zoomRatio = z
                cameraController.updatePreviewRequest()
                zoomButtons.forEach { (b, _) ->
                    b.background = null
                    b.setTextColor(Color.WHITE)
                }
                btn.setBackgroundResource(R.drawable.bg_circle_btn)
                btn.setTextColor(Color.parseColor("#FFD60A"))
            }
        }

        binding.btnShutter.setOnClickListener {
            if (timerSeconds > 0) {
                startTimerAndCapture(timerSeconds)
            } else {
                executeCapture()
            }
        }

        binding.btnFlipCamera.setOnClickListener {
            surfaceTexture?.let { cameraController.switchCamera(it) }
        }

        binding.btnGallery.setOnClickListener {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                if (lastSavedUri != null) {
                    setDataAndType(lastSavedUri, "image/*")
                } else {
                    type = "image/*"
                }
                flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            }
            runCatching { startActivity(intent) }
        }
    }

    private fun startTimerAndCapture(sec: Int) {
        binding.tvCountdown.visibility = View.VISIBLE
        object : CountDownTimer(sec * 1000L, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                binding.tvCountdown.text = ((millisUntilFinished / 1000L) + 1).toString()
            }
            override fun onFinish() {
                binding.tvCountdown.visibility = View.GONE
                executeCapture()
            }
        }.start()
    }

    private fun executeCapture() {
        if (appSettings.shutterSound) {
            shutterSound.play(MediaActionSound.SHUTTER_CLICK)
        }
        // Visual flash feedback
        binding.btnShutter.animate().scaleX(0.86f).scaleY(0.86f).setDuration(80).withEndAction {
            binding.btnShutter.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
        }.start()

        // 1. Capture RAW (DNG) or Exposure/Focus Bracketing via Camera2 if enabled
        if (dualSaveRaw && cameraController.supportsRaw) {
            cameraController.captureRawOrBracket(bracketingMode)
        } else if (bracketingMode != BracketingMode.OFF) {
            cameraController.captureRawOrBracket(bracketingMode)
        }

        // 2. Always capture GPU-graded JPEG (iPhone Natural + Ambiance + 8-Color HSL + LUT)
        glRenderer.requestProcessedSnapshot { bitmap ->
            ioExecutor.execute {
                val uri = saveBitmapAsJpeg(bitmap)
                runOnUiThread {
                    if (uri != null) {
                        lastSavedUri = uri
                        binding.btnGallery.setImageBitmap(Bitmap.createScaledBitmap(bitmap, 128, 128, true))
                        val tag = if (dualSaveRaw && cameraController.supportsRaw) "Saved RAW + Graded JPG" else "Saved Graded JPG"
                        showHud(tag)
                    }
                    bitmap.recycle()
                }
            }
        }
    }

    private fun saveBitmapAsJpeg(bmp: Bitmap): Uri? {
        return try {
            val filename = "LUMINA_${System.currentTimeMillis()}.jpg"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, filename)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/LuminaPro")
                }
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
                }
            }
            uri
        } catch (_: Exception) {
            null
        }
    }

    private fun setupProDrawerTabs() {
        val tabs = listOf(
            binding.tabProCam to binding.panelProCam,
            binding.tabAmbiance to binding.panelAmbiance,
            binding.tabHsl to binding.panelHsl,
            binding.tabPresets to binding.panelPresets
        )
        tabs.forEach { (tab, panel) ->
            tab.setOnClickListener {
                tabs.forEach { (t, p) ->
                    t.setTextColor(Color.parseColor("#8E8E93"))
                    p.visibility = View.GONE
                }
                tab.setTextColor(Color.parseColor("#FFD60A"))
                panel.visibility = View.VISIBLE
            }
        }
    }

    private fun setupProCamControls() {
        val selectors = listOf(
            binding.btnSelIso to "ISO",
            binding.btnSelShutter to "SEC",
            binding.btnSelEv to "EV",
            binding.btnSelWb to "WB",
            binding.btnSelFocus to "MF"
        )
        selectors.forEach { (btn, key) ->
            btn.setOnClickListener {
                activeProParam = key
                selectors.forEach { (b, _) -> b.setTextColor(Color.WHITE) }
                btn.setTextColor(Color.parseColor("#FFD60A"))
                syncProSliderUI()
            }
        }

        binding.btnBracketMode.setOnClickListener {
            bracketingMode = when (bracketingMode) {
                BracketingMode.OFF -> BracketingMode.EXPOSURE
                BracketingMode.EXPOSURE -> BracketingMode.FOCUS
                BracketingMode.FOCUS -> BracketingMode.OFF
            }
            binding.btnBracketMode.text = bracketingMode.label
            binding.btnBracketMode.setTextColor(
                if (bracketingMode == BracketingMode.OFF) Color.WHITE else Color.parseColor("#FFD60A")
            )
        }

        binding.btnResetPro.setOnClickListener {
            cameraController.manualIso = null
            cameraController.manualShutterNs = null
            cameraController.evSteps = 0
            cameraController.wbManual = false
            cameraController.manualFocusDist = null
            activePreset.iso = null
            activePreset.shutterNs = null
            activePreset.evSteps = 0
            activePreset.wbManual = false
            activePreset.focusDistance = null
            glRenderer.softEvOffset = 0f
            glRenderer.showLoupe = false
            cameraController.updatePreviewRequest()
            syncProSliderUI()
            showHud("Manual Controls Reset to AUTO")
        }

        binding.seekProValue.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val frac = progress / 100f
                when (activeProParam) {
                    "ISO" -> {
                        val low = cameraController.isoRange.lower
                        val high = cameraController.isoRange.upper
                        val iso = (low + (high - low) * frac).toInt()
                        cameraController.manualIso = iso
                        activePreset.iso = iso
                        binding.tvParamLabel.text = "ISO: $iso"
                    }
                    "SEC" -> {
                        // Logarithmic shutter speed from 1/4000s to 1s
                        val minNs = maxOf(cameraController.exposureTimeRangeNs.lower, 250_000L)
                        val maxNs = minOf(cameraController.exposureTimeRangeNs.upper, 1_000_000_000L)
                        val ns = (minNs * Math.pow((maxNs.toDouble() / minNs.toDouble()), frac.toDouble())).toLong()
                        cameraController.manualShutterNs = ns
                        activePreset.shutterNs = ns
                        val denom = (1_000_000_000L / ns.coerceAtLeast(1L)).coerceAtLeast(1L)
                        binding.tvParamLabel.text = if (ns >= 500_000_000L) "SEC: %.1fs".format(ns / 1e9f) else "SEC: 1/${denom}s"
                    }
                    "EV" -> {
                        val ev = ((frac - 0.5f) * 24f).toInt()
                        cameraController.evSteps = ev
                        activePreset.evSteps = ev
                        glRenderer.softEvOffset = (frac - 0.5f) * 2.0f
                        binding.tvParamLabel.text = "EV: %+.1f".format((frac - 0.5f) * 4f)
                    }
                    "WB" -> {
                        val k = (2200 + frac * 7800).toInt()
                        cameraController.wbManual = true
                        cameraController.wbKelvin = k
                        activePreset.wbManual = true
                        activePreset.wbKelvin = k
                        binding.tvParamLabel.text = "WB: ${k}K"
                    }
                    "MF" -> {
                        val d = frac * cameraController.minFocusDistance
                        cameraController.manualFocusDist = d
                        activePreset.focusDistance = d
                        glRenderer.showLoupe = true
                        binding.tvParamLabel.text = "MF: %.1f diopters".format(d)
                    }
                }
                cameraController.updatePreviewRequest()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                if (activeProParam == "MF") {
                    binding.glSurfaceView.postDelayed({ glRenderer.showLoupe = false }, 1200)
                }
            }
        })
    }

    private fun syncProSliderUI() {
        binding.tvParamLabel.text = when (activeProParam) {
            "ISO" -> "ISO: ${cameraController.manualIso ?: "AUTO"}"
            "SEC" -> "SEC: ${cameraController.manualShutterNs?.let { "1/${(1_000_000_000L / it).coerceAtLeast(1)}s" } ?: "AUTO"}"
            "EV" -> "EV: ${cameraController.evSteps}"
            "WB" -> if (cameraController.wbManual) "WB: ${cameraController.wbKelvin}K" else "WB: AUTO"
            "MF" -> cameraController.manualFocusDist?.let { "MF: %.1f".format(it) } ?: "MF: AUTO"
            else -> ""
        }
    }

    private fun setupAmbianceControls() {
        binding.seekAmbiance.setOnSeekBarChangeListener(simpleSeekListener { p ->
            val valNorm = (p - 100) / 100f
            activePreset.ambiance = valNorm
            binding.tvAmbianceVal.text = "Ambiance: ${p - 100}"
        })
        binding.seekGrain.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.grain = p / 100f
            binding.tvGrainVal.text = "Film Grain: $p%"
        })
        binding.seekVignette.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.vignette = p / 100f
            binding.tvVignetteVal.text = "Vignette: $p%"
        })
        binding.seekSplitHi.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.splitHiSat = p / 100f
            binding.tvSplitHi.text = "Split Highlights: $p%"
        })
        binding.seekSplitSh.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.splitShSat = p / 100f
            binding.tvSplitSh.text = "Split Shadows: $p%"
        })
    }

    private fun setupHslControls() {
        binding.hslColorRow.removeAllViews()
        val sizePx = (24 * resources.displayMetrics.density).toInt()
        val marginPx = (6 * resources.displayMetrics.density).toInt()

        for (i in 0 until 8) {
            val dot = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    setMargins(marginPx, 0, marginPx, 0)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(hslColors[i])
                    if (i == selectedHslIndex) setStroke(5, Color.WHITE)
                }
                setOnClickListener {
                    selectedHslIndex = i
                    setupHslControls()
                    syncHslSliders()
                }
            }
            binding.hslColorRow.addView(dot)
        }

        binding.seekHslHue.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].hue = (p - 100) / 100f
            binding.tvHslHue.text = "${hslNames[selectedHslIndex]} Hue: ${p - 100}"
        })
        binding.seekHslSat.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].saturation = (p - 100) / 100f
            binding.tvHslSat.text = "${hslNames[selectedHslIndex]} Saturation: ${p - 100}"
        })
        binding.seekHslLum.setOnSeekBarChangeListener(simpleSeekListener { p ->
            activePreset.hslBands[selectedHslIndex].luminance = (p - 100) / 100f
            binding.tvHslLum.text = "${hslNames[selectedHslIndex]} Luminance: ${p - 100}"
        })
        syncHslSliders()
    }

    private fun syncHslSliders() {
        val band = activePreset.hslBands[selectedHslIndex]
        val h = (band.hue * 100).toInt()
        val s = (band.saturation * 100).toInt()
        val l = (band.luminance * 100).toInt()
        binding.seekHslHue.progress = h + 100
        binding.seekHslSat.progress = s + 100
        binding.seekHslLum.progress = l + 100
        binding.tvHslHue.text = "${hslNames[selectedHslIndex]} Hue: $h"
        binding.tvHslSat.text = "${hslNames[selectedHslIndex]} Saturation: $s"
        binding.tvHslLum.text = "${hslNames[selectedHslIndex]} Luminance: $l"
    }

    private fun setupPresetControls() {
        binding.btnSavePreset.setOnClickListener {
            val input = EditText(this).apply { hint = "Preset Name (e.g. Golden +35)" }
            AlertDialog.Builder(this)
                .setTitle("Save Master Preset")
                .setMessage("Saves Hardware + Ambiance + 8-Color HSL + Split Tone together.")
                .setView(input)
                .setPositiveButton("Save") { _, _ ->
                    val name = input.text.toString().trim().ifEmpty { "Custom ${System.currentTimeMillis() % 100}" }
                    val newPreset = activePreset.deepCopy(
                        newId = "custom_${System.currentTimeMillis()}",
                        newName = name,
                        builtIn = false
                    )
                    repo.saveCustomPreset(newPreset)
                    activePreset = newPreset
                    refreshPresetChips()
                    showHud("Saved Preset: $name")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        binding.btnLoadLut.setOnClickListener {
            lutPickerLauncher.launch(arrayOf("*/*"))
        }

        binding.btnExportPresets.setOnClickListener {
            val json = repo.exportAllAsJson()
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("LuminaProPresets", json))
            showHud("All Presets JSON copied to clipboard")
        }

        refreshPresetChips()
    }

    private fun refreshPresetChips() {
        binding.presetChipsContainer.removeAllViews()
        val padH = (12 * resources.displayMetrics.density).toInt()
        val padV = (7 * resources.displayMetrics.density).toInt()
        val marginEnd = (8 * resources.displayMetrics.density).toInt()

        repo.getAllPresets().forEach { preset ->
            val isActive = preset.id == activePreset.id
            val chip = TextView(this).apply {
                text = preset.name
                textSize = 11f
                setPadding(padH, padV, padH, padV)
                setTextColor(if (isActive) Color.BLACK else Color.WHITE)
                setBackgroundResource(if (isActive) R.drawable.bg_pill_active else R.drawable.bg_pill_dark)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, marginEnd, 0) }

                setOnClickListener {
                    activePreset = preset.deepCopy()
                    applyPresetToEngine(activePreset)
                    refreshPresetChips()
                }
                if (!preset.isBuiltIn) {
                    setOnLongClickListener {
                        repo.deleteCustomPreset(preset.id)
                        refreshPresetChips()
                        showHud("Deleted ${preset.name}")
                        true
                    }
                }
            }
            binding.presetChipsContainer.addView(chip)
        }
    }

    private fun applyPresetToEngine(p: MasterPreset) {
        glRenderer.currentPreset = p
        cameraController.manualIso = p.iso
        cameraController.manualShutterNs = p.shutterNs
        cameraController.evSteps = p.evSteps
        cameraController.wbKelvin = p.wbKelvin
        cameraController.wbManual = p.wbManual
        cameraController.manualFocusDist = p.focusDistance
        cameraController.updatePreviewRequest()

        binding.tvActiveProfile.text = "PHOTO • ${p.name}"
        binding.seekAmbiance.progress = (p.ambiance * 100).toInt() + 100
        binding.tvAmbianceVal.text = "Ambiance: ${(p.ambiance * 100).toInt()}"
        binding.seekGrain.progress = (p.grain * 100).toInt()
        binding.tvGrainVal.text = "Film Grain: ${(p.grain * 100).toInt()}%"
        binding.seekVignette.progress = (p.vignette * 100).toInt()
        binding.tvVignetteVal.text = "Vignette: ${(p.vignette * 100).toInt()}%"
        binding.seekSplitHi.progress = (p.splitHiSat * 100).toInt()
        binding.tvSplitHi.text = "Split Highlights: ${(p.splitHiSat * 100).toInt()}%"
        binding.seekSplitSh.progress = (p.splitShSat * 100).toInt()
        binding.tvSplitSh.text = "Split Shadows: ${(p.splitShSat * 100).toInt()}%"
        syncHslSliders()
        syncProSliderUI()
    }

    private fun loadCubeLut(uri: Uri) {
        ioExecutor.execute {
            try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    val lut = CubeLutParser.parse(stream)
                    runOnUiThread {
                        if (lut != null) {
                            glRenderer.setCubeLut(lut)
                            activePreset.lutUri = uri.toString()
                            showHud("Loaded ${lut.size}x 3D .cube LUT")
                        } else {
                            showHud("Invalid .cube LUT file")
                        }
                    }
                }
            } catch (_: Exception) {
                runOnUiThread { showHud("Failed to read .cube LUT") }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupViewfinderGestures() {
        var downX = 0f
        var downY = 0f
        var gestureMode = 0 // 0=Tap, 1=Vertical(EV), 2=Horizontal(MF)

        binding.glSurfaceView.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    gestureMode = 0
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = downY - event.y
                    if (gestureMode == 0 && (abs(dx) > 28f || abs(dy) > 28f)) {
                        gestureMode = if (abs(dy) >= abs(dx)) 1 else 2
                    }
                    if (gestureMode == 1) {
                        val deltaEv = (dy / v.height) * 2.5f
                        glRenderer.softEvOffset = deltaEv.coerceIn(-2f, 2f)
                        cameraController.evSteps = (deltaEv * 6f).toInt()
                        cameraController.updatePreviewRequest()
                        showHud("☀ EV: %+.1f".format(deltaEv))
                    } else if (gestureMode == 2) {
                        val frac = ((dx / v.width) + 0.5f).coerceIn(0f, 1f)
                        cameraController.manualFocusDist = frac * cameraController.minFocusDistance
                        cameraController.updatePreviewRequest()
                        glRenderer.showLoupe = true
                        showHud("MF Focus: ${(frac * 100).toInt()}%")
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (gestureMode == 0) {
                        val normX = (event.x / v.width).coerceIn(0f, 1f)
                        val normY = (event.y / v.height).coerceIn(0f, 1f)
                        glRenderer.focusPointX = normX
                        glRenderer.focusPointY = 1f - normY
                        cameraController.triggerTapToFocus(normX, normY)

                        // Show Apple yellow focus square
                        binding.focusIndicator.x = event.x - binding.focusIndicator.width / 2f
                        binding.focusIndicator.y = event.y - binding.focusIndicator.height / 2f
                        binding.focusIndicator.visibility = View.VISIBLE
                        binding.focusIndicator.animate().alpha(1f).setDuration(120).withEndAction {
                            binding.focusIndicator.postDelayed({ binding.focusIndicator.visibility = View.GONE }, 1300)
                        }.start()

                        // Toggle AE/AF Lock on long tap (>450ms)
                        if (event.eventTime - event.downTime > 450L) {
                            cameraController.aeAfLocked = !cameraController.aeAfLocked
                            binding.tvAeAfLock.visibility = if (cameraController.aeAfLocked) View.VISIBLE else View.GONE
                            cameraController.updatePreviewRequest()
                        }
                    } else if (gestureMode == 2) {
                        binding.glSurfaceView.postDelayed({ glRenderer.showLoupe = false }, 1000)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun showSettingsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_settings, null)
        val rgGrid = view.findViewById<RadioGroup>(R.id.rgGrid)
        val swHorizon = view.findViewById<Switch>(R.id.swHorizonLevel)
        val swSound = view.findViewById<Switch>(R.id.swShutterSound)
        val swMirror = view.findViewById<Switch>(R.id.swMirrorFront)
        val rgPeak = view.findViewById<RadioGroup>(R.id.rgPeakingColor)
        val tvWarmth = view.findViewById<TextView>(R.id.tvSensorWarmth)
        val seekWarmth = view.findViewById<SeekBar>(R.id.seekSensorWarmth)
        val tvTint = view.findViewById<TextView>(R.id.tvSensorTint)
        val seekTint = view.findViewById<SeekBar>(R.id.seekSensorTint)

        rgGrid.check(
            when (appSettings.gridMode) {
                GridMode.OFF -> R.id.rbGridOff
                GridMode.RULE_OF_THIRDS -> R.id.rbGrid3x3
                GridMode.GOLDEN_RATIO -> R.id.rbGridGolden
            }
        )
        swHorizon.isChecked = appSettings.horizonLevel
        swSound.isChecked = appSettings.shutterSound
        swMirror.isChecked = appSettings.mirrorFrontCamera
        rgPeak.check(
            when (appSettings.peakingColor) {
                PeakingColor.GREEN -> R.id.rbPeakGreen
                PeakingColor.RED -> R.id.rbPeakRed
                PeakingColor.YELLOW -> R.id.rbPeakYellow
            }
        )
        seekWarmth.progress = ((appSettings.sensorWarmthOffset * 100f) + 50f).toInt().coerceIn(0, 100)
        tvWarmth.text = "Warmth Offset: ${seekWarmth.progress - 50}"
        seekTint.progress = ((appSettings.sensorTintOffset * 100f) + 50f).toInt().coerceIn(0, 100)
        tvTint.text = "Tint Offset: ${seekTint.progress - 50}"

        seekWarmth.setOnSeekBarChangeListener(simpleSeekListener { p ->
            appSettings.sensorWarmthOffset = (p - 50) / 100f
            tvWarmth.text = "Warmth Offset: ${p - 50}"
        })
        seekTint.setOnSeekBarChangeListener(simpleSeekListener { p ->
            appSettings.sensorTintOffset = (p - 50) / 100f
            tvTint.text = "Tint Offset: ${p - 50}"
        })

        AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("Done") { _, _ ->
                appSettings.gridMode = when (rgGrid.checkedRadioButtonId) {
                    R.id.rbGridOff -> GridMode.OFF
                    R.id.rbGridGolden -> GridMode.GOLDEN_RATIO
                    else -> GridMode.RULE_OF_THIRDS
                }
                appSettings.horizonLevel = swHorizon.isChecked
                appSettings.shutterSound = swSound.isChecked
                appSettings.mirrorFrontCamera = swMirror.isChecked
                appSettings.peakingColor = when (rgPeak.checkedRadioButtonId) {
                    R.id.rbPeakRed -> PeakingColor.RED
                    R.id.rbPeakYellow -> PeakingColor.YELLOW
                    else -> PeakingColor.GREEN
                }
                repo.saveSettings(appSettings)
                applySettingsToEngine()
            }
            .show()
    }

    private fun applySettingsToEngine() {
        glRenderer.appSettings = appSettings
        binding.cameraOverlay.gridMode = appSettings.gridMode
        binding.cameraOverlay.showHorizon = appSettings.horizonLevel
    }

    private fun showHud(msg: String) {
        binding.tvGestureHud.text = msg
        binding.tvGestureHud.visibility = View.VISIBLE
        binding.tvGestureHud.removeCallbacks(hideHudRunnable)
        binding.tvGestureHud.postDelayed(hideHudRunnable, 1600)
    }

    private val hideHudRunnable = Runnable {
        binding.tvGestureHud.visibility = View.GONE
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {}
    }

    override fun onResume() {
        super.onResume()
        binding.glSurfaceView.onResume()
        accelerometer?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (surfaceTexture != null) openCameraIfPermitted()
    }

    override fun onPause() {
        sensorManager?.unregisterListener(this)
        cameraController.closeCamera()
        cameraController.stopBackgroundThread()
        binding.glSurfaceView.onPause()
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER) {
            val ax = event.values[0]
            val ay = event.values[1]
            val roll = Math.toDegrees(atan2(ax.toDouble(), ay.toDouble())).toFloat()
            binding.cameraOverlay.rollDegrees = roll
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
