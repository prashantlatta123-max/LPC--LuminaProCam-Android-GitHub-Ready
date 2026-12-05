package com.luminapro.cam.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.view.Surface
import com.luminapro.cam.model.BracketingMode
import java.io.OutputStream

class Camera2Controller(
    private val context: Context,
    private val onStatusMessage: (String) -> Unit
) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var rawImageReader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null

    var lensFacing: Int = CameraCharacteristics.LENS_FACING_BACK
        private set
    var supportsRaw: Boolean = false
        private set
    var supportsManualSensor: Boolean = false
        private set

    // Hardware Ranges (safely clamped per device)
    var isoRange: Range<Int> = Range(100, 3200)
        private set
    var exposureTimeRangeNs: Range<Long> = Range(125_000L, 1_000_000_000L)
        private set
    var evRange: Range<Int> = Range(-12, 12)
        private set
    var minFocusDistance: Float = 10f
        private set
    var maxDigitalZoom: Float = 4f
        private set

    // Active Hardware Controls
    var manualIso: Int? = null
    var manualShutterNs: Long? = null
    var evSteps: Int = 0
    var wbKelvin: Int = 5500
    var wbManual: Boolean = false
    var manualFocusDist: Float? = null
    var zoomRatio: Float = 1f
    var flashMode: Int = 0 // 0=OFF, 1=AUTO, 2=ON
    var aeAfLocked: Boolean = false

    private var pendingRawImage: Image? = null
    private var pendingRawResult: TotalCaptureResult? = null

    fun startBackgroundThread() {
        if (bgThread == null) {
            bgThread = HandlerThread("LuminaCamera2BG").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun stopBackgroundThread() {
        bgThread?.quitSafely()
        try { bgThread?.join() } catch (_: InterruptedException) {}
        bgThread = null
        bgHandler = null
    }

    @SuppressLint("MissingPermission")
    fun openCamera(surfaceTexture: SurfaceTexture) {
        startBackgroundThread()
        val camId = findCameraId(lensFacing) ?: return
        val chars = manager.getCameraCharacteristics(camId)
        characteristics = chars
        inspectCapabilities(chars)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSize = map?.getOutputSizes(SurfaceTexture::class.java)
            ?.firstOrNull { it.width <= 1920 && it.height <= 1440 }
            ?: android.util.Size(1280, 960)
        surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface = Surface(surfaceTexture)

        rawImageReader?.close()
        rawImageReader = null
        if (supportsRaw) {
            val rawSize = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
            if (rawSize != null) {
                rawImageReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 3).apply {
                    setOnImageAvailableListener({ reader ->
                        val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                        synchronized(this@Camera2Controller) {
                            pendingRawImage?.close()
                            pendingRawImage = img
                            tryWritePendingDng()
                        }
                    }, bgHandler)
                }
            }
        }

        try {
            manager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createSession()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                }
            }, bgHandler)
        } catch (e: Exception) {
            onStatusMessage("Camera open error: ${e.message}")
        }
    }

    fun switchCamera(surfaceTexture: SurfaceTexture) {
        closeCamera()
        lensFacing = if (lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        zoomRatio = 1f
        openCamera(surfaceTexture)
    }

    fun closeCamera() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            rawImageReader?.close()
            rawImageReader = null
            pendingRawImage?.close()
            pendingRawImage = null
        } catch (_: Exception) {}
    }

    private fun inspectCapabilities(chars: CameraCharacteristics) {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        exposureTimeRangeNs = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(125_000L, 1_000_000_000L)
        evRange = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(-12, 12)
        minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 10f
        maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
    }

    private fun createSession() {
        val cam = cameraDevice ?: return
        val surf = previewSurface ?: return
        val surfaces = mutableListOf(surf)
        rawImageReader?.surface?.let { surfaces.add(it) }

        try {
            previewRequestBuilder = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(surf)
            }
            @Suppress("DEPRECATION")
            cam.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    captureSession = session
                    updatePreviewRequest()
                }
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    onStatusMessage("Camera session failed")
                }
            }, bgHandler)
        } catch (e: Exception) {
            onStatusMessage("Session error: ${e.message}")
        }
    }

    fun updatePreviewRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        applyCommonControls(builder)
        try {
            session.setRepeatingRequest(builder.build(), null, bgHandler)
        } catch (_: Exception) {}
    }

    fun triggerTapToFocus(normX: Float, normY: Float) {
        val chars = characteristics ?: return
        val activeRect = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val cx = (normX.coerceIn(0.05f, 0.95f) * activeRect.width()).toInt()
        val cy = (normY.coerceIn(0.05f, 0.95f) * activeRect.height()).toInt()
        val half = 120
        val rect = Rect(
            (cx - half).coerceAtLeast(0),
            (cy - half).coerceAtLeast(0),
            (cx + half).coerceAtMost(activeRect.width()),
            (cy + half).coerceAtMost(activeRect.height())
        )
        val region = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX - 1))
        previewRequestBuilder?.let { b ->
            manualFocusDist = null
            b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            try {
                captureSession?.capture(b.build(), null, bgHandler)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                updatePreviewRequest()
            } catch (_: Exception) {}
        }
    }

    /**
     * Captures true RAW (DNG) + handles Exposure Bracketing (HDR ±2EV) & Focus Bracketing
     */
    fun captureRawOrBracket(bracketingMode: BracketingMode) {
        val cam = cameraDevice ?: return
        val session = captureSession ?: return
        val rawSurface = rawImageReader?.surface ?: return

        try {
            when (bracketingMode) {
                BracketingMode.OFF -> {
                    val req = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawSurface)
                        applyCommonControls(this)
                    }
                    session.capture(req.build(), rawCaptureCallback, bgHandler)
                }
                BracketingMode.EXPOSURE -> {
                    val evOffsets = listOf(-4, 0, 4)
                    val requests = evOffsets.map { offset ->
                        cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(rawSurface)
                            applyCommonControls(this)
                            val clamped = (evSteps + offset).coerceIn(evRange.lower, evRange.upper)
                            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
                        }.build()
                    }
                    session.captureBurst(requests, rawCaptureCallback, bgHandler)
                    onStatusMessage("HDR 3-Shot Bracketing captured")
                }
                BracketingMode.FOCUS -> {
                    val maxD = minFocusDistance.coerceAtLeast(1f)
                    val steps = listOf(0.15f * maxD, 0.50f * maxD, 0.85f * maxD)
                    val requests = steps.map { dist ->
                        cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                            addTarget(rawSurface)
                            applyCommonControls(this)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, dist)
                        }.build()
                    }
                    session.captureBurst(requests, rawCaptureCallback, bgHandler)
                    onStatusMessage("Macro 3-Shot Focus Bracketing captured")
                }
            }
        } catch (_: Exception) {}
    }

    private val rawCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            synchronized(this@Camera2Controller) {
                pendingRawResult = result
                tryWritePendingDng()
            }
        }
    }

    private fun tryWritePendingDng() {
        val img = pendingRawImage ?: return
        val res = pendingRawResult ?: return
        val chars = characteristics ?: return

        try {
            val name = "LUMINA_RAW_${System.currentTimeMillis()}.dng"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/LuminaPro")
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                val os: OutputStream? = context.contentResolver.openOutputStream(uri)
                os?.use { out ->
                    DngCreator(chars, res).use { dng ->
                        dng.writeImage(out, img)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            img.close()
            pendingRawImage = null
            pendingRawResult = null
        }
    }

    private fun applyCommonControls(b: CaptureRequest.Builder) {
        // Hardware ISP Bypass: disable harsh Android oversharpening for clean Apple look
        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)

        // Manual Sensor (ISO & Shutter Speed) when supported
        if (supportsManualSensor && (manualIso != null || manualShutterNs != null)) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            val isoVal = (manualIso ?: 200).coerceIn(isoRange.lower, isoRange.upper)
            val shutterVal = (manualShutterNs ?: 16_666_666L).coerceIn(exposureTimeRangeNs.lower, exposureTimeRangeNs.upper)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoVal)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterVal)
        } else {
            val aeMode = when (flashMode) {
                1 -> CaptureRequest.CONTROL_AE_MODE_ON_AUTO_FLASH
                2 -> CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CaptureRequest.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps.coerceIn(evRange.lower, evRange.upper))
        }

        b.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked)

        // Manual Focus vs Continuous Auto Focus
        val mf = manualFocusDist
        if (mf != null && minFocusDistance > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, mf.coerceIn(0f, minFocusDistance))
        } else if (!aeAfLocked) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }

        // Manual White Balance (Kelvin -> RGGB Gains)
        if (wbManual) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, kelvinToRggb(wbKelvin))
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        }

        // Optical / Digital Zoom
        val clampedZoom = zoomRatio.coerceIn(1f, maxDigitalZoom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, clampedZoom)
        } else {
            val active = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
            if (active != null) {
                val cropW = (active.width() / clampedZoom).toInt()
                val cropH = (active.height() / clampedZoom).toInt()
                val left = (active.width() - cropW) / 2
                val top = (active.height() - cropH) / 2
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
            }
        }
    }

    private fun kelvinToRggb(kelvin: Int): RggbChannelVector {
        val temp = (kelvin.coerceIn(2000, 10000) / 100f)
        val red = if (temp <= 66f) 1.0f else (1.292936f * Math.pow((temp - 60f).toDouble(), -0.1332047592)).toFloat()
        val green = if (temp <= 66f) {
            (0.39008157f * kotlin.math.ln(temp.toDouble()) - 0.63184144f).toFloat()
        } else {
            (1.12989086f * Math.pow((temp - 60f).toDouble(), -0.0755148492)).toFloat()
        }
        val blue = when {
            temp >= 66f -> 1.0f
            temp <= 19f -> 0.5f
            else -> (0.54320679f * kotlin.math.ln((temp - 10f).toDouble()) - 1.19625409f).toFloat()
        }
        return RggbChannelVector(
            (red * 1.8f).coerceIn(0.6f, 3.0f),
            (green * 1.0f).coerceIn(0.6f, 2.0f),
            (green * 1.0f).coerceIn(0.6f, 2.0f),
            (blue * 1.8f).coerceIn(0.6f, 3.0f)
        )
    }

    private fun findCameraId(facing: Int): String? {
        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == facing) return id
        }
        return manager.cameraIdList.firstOrNull()
    }
}
