package com.luminapro.cam.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import com.luminapro.cam.model.AppSettings
import com.luminapro.cam.model.MasterPreset
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

class CameraGLRenderer(
    private val context: Context,
    private val onSurfaceTextureReady: (SurfaceTexture) -> Unit,
    private val onHistogramReady: (IntArray, IntArray, IntArray) -> Unit
) : GLSurfaceView.Renderer {

    private var program = 0
    private var oesTextureId = 0
    private var lutTextureId = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)

    private var viewWidth = 1080
    private var viewHeight = 1920
    private var frameCounter = 0L
    private val startTimeMs = System.currentTimeMillis()

    // Live Shader State
    @Volatile var currentPreset: MasterPreset = MasterPreset("default", "iPhone Natural")
    @Volatile var appSettings: AppSettings = AppSettings()
    @Volatile var showZebra: Boolean = false
    @Volatile var showFocusPeaking: Boolean = false
    @Volatile var showHistogram: Boolean = false
    @Volatile var showLoupe: Boolean = false
    @Volatile var focusPointX: Float = 0.5f
    @Volatile var focusPointY: Float = 0.5f
    @Volatile var softEvOffset: Float = 0f

    // Pending 3D LUT upload
    @Volatile private var pendingLut: CubeLutData? = null
    @Volatile private var hasActiveLut: Boolean = false

    // Pending processed JPEG snapshot callback
    @Volatile private var pendingCaptureCallback: ((Bitmap) -> Unit)? = null
    private val frameAvailable = AtomicBoolean(false)

    // Full-screen quad (x, y, u, v)
    private val quadData: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    // Uniform locations
    private var uTexMatrix = -1
    private var uCameraTexture = -1
    private var uLutTexture = -1
    private var uUseLut = -1
    private var uLutIntensity = -1
    private var uTexelSize = -1
    private var uEvOffset = -1
    private var uWarmth = -1
    private var uTint = -1
    private var uContrast = -1
    private var uHighlightRoll = -1
    private var uShadowLift = -1
    private var uMonoMode = -1
    private var uAmbiance = -1
    private var uHslAdjust = -1
    private var uSplitHiHue = -1
    private var uSplitHiSat = -1
    private var uSplitShHue = -1
    private var uSplitShSat = -1
    private var uGrain = -1
    private var uVignette = -1
    private var uTime = -1
    private var uShowZebra = -1
    private var uShowFocusPeaking = -1
    private var uPeakingColor = -1
    private var uShowLoupe = -1
    private var uFocusPoint = -1

    private val hslFlatArray = FloatArray(24)

    fun setCubeLut(lut: CubeLutData?) {
        if (lut == null) {
            hasActiveLut = false
            pendingLut = null
        } else {
            pendingLut = lut
        }
    }

    fun requestProcessedSnapshot(callback: (Bitmap) -> Unit) {
        pendingCaptureCallback = callback
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        val vertSrc = context.assets.open("shaders/camera_vert.glsl").bufferedReader().use { it.readText() }
        val fragSrc = context.assets.open("shaders/camera_frag.glsl").bufferedReader().use { it.readText() }
        program = createProgram(vertSrc, fragSrc)
        cacheUniforms()

        // Create External OES Camera Texture
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        oesTextureId = tex[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // Create 3D LUT Texture slot
        val lutTex = IntArray(1)
        GLES30.glGenTextures(1, lutTex, 0)
        lutTextureId = lutTex[0]

        surfaceTexture = SurfaceTexture(oesTextureId).apply {
            setOnFrameAvailableListener { frameAvailable.set(true) }
        }
        onSurfaceTextureReady(surfaceTexture!!)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
        }

        // Upload 3D LUT if newly loaded
        pendingLut?.let { lut ->
            upload3DLut(lut)
            pendingLut = null
            hasActiveLut = true
        }

        val captureCb = pendingCaptureCallback
        val isCapturing = captureCb != null

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
        GLES30.glUseProgram(program)

        bindUniforms(disableOverlays = isCapturing)

        quadData.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadData)

        quadData.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadData)

        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        // Capture clean GPU-graded frame if requested
        if (captureCb != null) {
            pendingCaptureCallback = null
            val bmp = readPixelsToBitmap(viewWidth, viewHeight)
            captureCb(bmp)
        }

        // Throttled lightweight RGB Histogram every 8 frames when enabled
        frameCounter++
        if (showHistogram && !isCapturing && frameCounter % 8L == 0L) {
            computeLightweightHistogram()
        }
    }

    private fun bindUniforms(disableOverlays: Boolean) {
        val p = currentPreset
        val s = appSettings

        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES30.glUniform1i(uCameraTexture, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glUniform1i(uLutTexture, 1)

        GLES30.glUniform1i(uUseLut, if (hasActiveLut) 1 else 0)
        GLES30.glUniform1f(uLutIntensity, p.lutIntensity)
        GLES30.glUniform2f(uTexelSize, 1f / viewWidth, 1f / viewHeight)

        GLES30.glUniform1f(uEvOffset, softEvOffset)
        GLES30.glUniform1f(uWarmth, p.warmth + s.sensorWarmthOffset)
        GLES30.glUniform1f(uTint, p.tint + s.sensorTintOffset)
        GLES30.glUniform1f(uContrast, p.contrast)
        GLES30.glUniform1f(uHighlightRoll, p.highlightRoll)
        GLES30.glUniform1f(uShadowLift, p.shadowLift)
        GLES30.glUniform1i(uMonoMode, if (p.monoMode) 1 else 0)
        GLES30.glUniform1f(uAmbiance, p.ambiance)

        for (i in 0 until 8) {
            val b = p.hslBands.getOrNull(i)
            hslFlatArray[i * 3] = b?.hue ?: 0f
            hslFlatArray[i * 3 + 1] = b?.saturation ?: 0f
            hslFlatArray[i * 3 + 2] = b?.luminance ?: 0f
        }
        GLES30.glUniform3fv(uHslAdjust, 8, hslFlatArray, 0)

        GLES30.glUniform1f(uSplitHiHue, p.splitHiHue)
        GLES30.glUniform1f(uSplitHiSat, p.splitHiSat)
        GLES30.glUniform1f(uSplitShHue, p.splitShHue)
        GLES30.glUniform1f(uSplitShSat, p.splitShSat)
        GLES30.glUniform1f(uGrain, p.grain)
        GLES30.glUniform1f(uVignette, p.vignette)
        GLES30.glUniform1f(uTime, ((System.currentTimeMillis() - startTimeMs) % 10000L) / 1000f)

        GLES30.glUniform1i(uShowZebra, if (!disableOverlays && showZebra) 1 else 0)
        GLES30.glUniform1i(uShowFocusPeaking, if (!disableOverlays && showFocusPeaking) 1 else 0)
        GLES30.glUniform3f(uPeakingColor, s.peakingColor.r, s.peakingColor.g, s.peakingColor.b)
        GLES30.glUniform1i(uShowLoupe, if (!disableOverlays && showLoupe) 1 else 0)
        GLES30.glUniform2f(uFocusPoint, focusPointX, focusPointY)
    }

    private fun upload3DLut(lut: CubeLutData) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTextureId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGB8,
            lut.size, lut.size, lut.size, 0,
            GLES30.GL_RGB, GLES30.GL_UNSIGNED_BYTE, lut.rgbBytes
        )
    }

    private fun computeLightweightHistogram() {
        val sampleW = 64
        val sampleH = 64
        val x = (viewWidth - sampleW) / 2
        val y = (viewHeight - sampleH) / 2
        if (x < 0 || y < 0) return

        val buf = ByteBuffer.allocateDirect(sampleW * sampleH * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(x, y, sampleW, sampleH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)

        val rBins = IntArray(64)
        val gBins = IntArray(64)
        val bBins = IntArray(64)
        buf.position(0)
        for (i in 0 until sampleW * sampleH) {
            val r = (buf.get().toInt() and 0xFF) shr 2
            val g = (buf.get().toInt() and 0xFF) shr 2
            val b = (buf.get().toInt() and 0xFF) shr 2
            buf.get() // alpha
            rBins[r]++
            gBins[g]++
            bBins[b]++
        }
        onHistogramReady(rBins, gBins, bBins)
    }

    private fun readPixelsToBitmap(width: Int, height: Int): Bitmap {
        val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, width, height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        val pixels = IntArray(width * height)
        buf.asIntBuffer().get(pixels)

        // Flip vertically and convert ABGR -> ARGB
        val flipped = IntArray(width * height)
        for (row in 0 until height) {
            val srcOffset = row * width
            val dstOffset = (height - 1 - row) * width
            for (col in 0 until width) {
                val p = pixels[srcOffset + col]
                val r = p and 0xFF
                val g = (p shr 8) and 0xFF
                val b = (p shr 16) and 0xFF
                val a = (p shr 24) and 0xFF
                flipped[dstOffset + col] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(flipped, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun cacheUniforms() {
        uTexMatrix = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uCameraTexture = GLES30.glGetUniformLocation(program, "uCameraTexture")
        uLutTexture = GLES30.glGetUniformLocation(program, "uLutTexture")
        uUseLut = GLES30.glGetUniformLocation(program, "uUseLut")
        uLutIntensity = GLES30.glGetUniformLocation(program, "uLutIntensity")
        uTexelSize = GLES30.glGetUniformLocation(program, "uTexelSize")
        uEvOffset = GLES30.glGetUniformLocation(program, "uEvOffset")
        uWarmth = GLES30.glGetUniformLocation(program, "uWarmth")
        uTint = GLES30.glGetUniformLocation(program, "uTint")
        uContrast = GLES30.glGetUniformLocation(program, "uContrast")
        uHighlightRoll = GLES30.glGetUniformLocation(program, "uHighlightRoll")
        uShadowLift = GLES30.glGetUniformLocation(program, "uShadowLift")
        uMonoMode = GLES30.glGetUniformLocation(program, "uMonoMode")
        uAmbiance = GLES30.glGetUniformLocation(program, "uAmbiance")
        uHslAdjust = GLES30.glGetUniformLocation(program, "uHslAdjust")
        uSplitHiHue = GLES30.glGetUniformLocation(program, "uSplitHiHue")
        uSplitHiSat = GLES30.glGetUniformLocation(program, "uSplitHiSat")
        uSplitShHue = GLES30.glGetUniformLocation(program, "uSplitShHue")
        uSplitShSat = GLES30.glGetUniformLocation(program, "uSplitShSat")
        uGrain = GLES30.glGetUniformLocation(program, "uGrain")
        uVignette = GLES30.glGetUniformLocation(program, "uVignette")
        uTime = GLES30.glGetUniformLocation(program, "uTime")
        uShowZebra = GLES30.glGetUniformLocation(program, "uShowZebra")
        uShowFocusPeaking = GLES30.glGetUniformLocation(program, "uShowFocusPeaking")
        uPeakingColor = GLES30.glGetUniformLocation(program, "uPeakingColor")
        uShowLoupe = GLES30.glGetUniformLocation(program, "uShowLoupe")
        uFocusPoint = GLES30.glGetUniformLocation(program, "uFocusPoint")
    }

    private fun createProgram(vertSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }
}
