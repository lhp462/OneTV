package com.onetv.core.player.dv

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.onetv.model.DynamicRangeType
import com.onetv.model.GpuSamplerMode
import com.onetv.model.VideoAspectMode
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import javax.microedition.khronos.egl.EGLSurface
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.max

class AdaptiveDvGlSurfaceView(
    context: Context,
    private val sessionBridge: DoviSessionBridge,
    private val wantHdr10Surface: Boolean,
    private val onDecoderSurfaceReady: (Surface) -> Unit,
    private val onDecoderSurfaceDestroyed: (Surface?) -> Unit
) : GLSurfaceView(context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val surfaceTexThread = HandlerThread(
        "OneTvDvSurfaceTex",
        Process.THREAD_PRIORITY_URGENT_DISPLAY
    ).apply { start() }
    private val surfaceTexHandler = Handler(surfaceTexThread.looper)
    private val glRenderer: DoviGlShaderRenderer
    @Volatile
    private var eglBt2020PqActive: Boolean = false
    @Volatile
    private var isDetached: Boolean = false

    @Volatile
    private var selected10BitConfig: Boolean = false

    private val pendingSupersededLock = Any()
    private val pendingSupersededSurfaces = mutableListOf<Pair<Surface?, SurfaceTexture?>>()

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true

        val dm = resources.displayMetrics
        if (sessionBridge.playerSettings.maliPerformanceCap1080p &&
            (dm.widthPixels > 2048 || dm.heightPixels > 1152)
        ) {
            holder.setFixedSize(1920, 1080)
        }

        setEGLConfigChooser { egl, display ->
            chooseBestConfig(egl, display, wantHdr10Surface)
        }

        setEGLWindowSurfaceFactory(object : EGLWindowSurfaceFactory {
            override fun createWindowSurface(
                egl: EGL10,
                display: EGLDisplay,
                config: EGLConfig,
                nativeWindow: Any
            ): EGLSurface {
                eglBt2020PqActive = false
                if (wantHdr10Surface && selected10BitConfig && sessionBridge.hardwareCaps.glOsdSupportsTrueHdr10Output) {
                    val eglExts = runCatching {
                        EGL14.eglQueryString(
                            EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY),
                            EGL14.EGL_EXTENSIONS
                        ).orEmpty()
                    }.getOrDefault("")

                    if (eglExts.contains("EGL_EXT_gl_colorspace_bt2020_pq")) {
                        val hdrAttrs = intArrayOf(
                            EGL_GL_COLORSPACE_KHR,
                            EGL_GL_COLORSPACE_BT2020_PQ_EXT,
                            EGL10.EGL_NONE
                        )
                        val hdrSurface = runCatching {
                            egl.eglCreateWindowSurface(display, config, nativeWindow, hdrAttrs)
                        }.getOrNull()
                        if (hdrSurface != null && hdrSurface != EGL10.EGL_NO_SURFACE) {
                            eglBt2020PqActive = true
                            sessionBridge.updateTelemetry { it.copy(gl10BitHdrSurfaceActive = true) }
                            return hdrSurface
                        }
                    }
                }
                sessionBridge.updateTelemetry { it.copy(gl10BitHdrSurfaceActive = false) }
                return egl.eglCreateWindowSurface(display, config, nativeWindow, null)
            }

            override fun destroySurface(egl: EGL10, display: EGLDisplay, surface: EGLSurface) {
                egl.eglDestroySurface(display, surface)
            }
        })

        glRenderer = DoviGlShaderRenderer(
            sessionBridge = sessionBridge,
            surfaceTexHandler = surfaceTexHandler,
            isHdrSurfaceActiveProvider = { eglBt2020PqActive },
            isDetachedProvider = { isDetached },
            requestGlRender = { requestRender() },
            onSurfaceCreatedCallback = { newSurface, newSurfaceTex, oldSurface, oldSurfaceTex ->
                val oldPair = if (oldSurface != null && oldSurface !== newSurface) {
                    (oldSurface to oldSurfaceTex).also { pair ->
                        synchronized(pendingSupersededLock) { pendingSupersededSurfaces.add(pair) }
                    }
                } else null
                mainHandler.post {
                    if (oldPair != null) {
                        val removed = synchronized(pendingSupersededLock) {
                            pendingSupersededSurfaces.remove(oldPair)
                        }
                        if (removed) {
                            onDecoderSurfaceDestroyed(oldPair.first)
                            runCatching { oldPair.first?.release() }
                            runCatching { oldPair.second?.release() }
                        }
                    }
                    if (isDetached) {
                        runCatching { newSurface.release() }
                        runCatching { newSurfaceTex.setOnFrameAvailableListener(null) }
                        runCatching { newSurfaceTex.release() }
                    } else {
                        onDecoderSurfaceReady(newSurface)
                    }
                }
            }
        )
        setRenderer(glRenderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    private var lastAppliedFrameRate: Float = -1f
    private var pendingFrameRate: Float = 0f

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        if (pendingFrameRate > 0f) {
            applyFrameRateToSurface(pendingFrameRate)
        }
    }

    fun notifyFramePts(presentationTimeUs: Long, releaseTimeNs: Long) {
        glRenderer.notifyIncomingFramePts(presentationTimeUs, releaseTimeNs)
    }

    /**
     * Automatically hints Android 11+ TV panels to switch seamlessly (no HDMI black screen)
     * to a matching integer multiple of the video frame rate (23.976 / 24 / 25 / 50 / 59.94Hz).
     */
    fun setVideoFrameRate(fps: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val normalized = if (fps in 15f..120f) fps else 0f
        pendingFrameRate = normalized
        applyFrameRateToSurface(normalized)
    }

    private fun applyFrameRateToSurface(normalized: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (lastAppliedFrameRate >= 0f && abs(normalized - lastAppliedFrameRate) < 0.05f) return
        runCatching {
            val surf = holder.surface ?: return
            if (!surf.isValid) return
            val compat = if (normalized > 0f) {
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            } else {
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surf.setFrameRate(normalized, compat, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            } else {
                surf.setFrameRate(normalized, compat)
            }
            lastAppliedFrameRate = normalized
        }
    }

    fun updateVideoDimensions(width: Int, height: Int, aspectMode: VideoAspectMode) {
        glRenderer.updateVideoGeometry(width, height, aspectMode)
        requestRender()
    }

    override fun onDetachedFromWindow() {
        isDetached = true
        setVideoFrameRate(0f)
        mainHandler.removeCallbacksAndMessages(null)
        val detachedPair = glRenderer.takeOwnedSurfaceForRelease()
        val oldSurface = detachedPair.first
        val oldSurfaceTex = detachedPair.second
        val drainedSuperseded = synchronized(pendingSupersededLock) {
            val copy = pendingSupersededSurfaces.toList()
            pendingSupersededSurfaces.clear()
            copy
        }
        runCatching { oldSurfaceTex?.setOnFrameAvailableListener(null) }
        // Detach decoder surface before joining GLThread, then release SurfaceTextures only AFTER GLThread stops!
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for ((supSurf, _) in drainedSuperseded) {
                onDecoderSurfaceDestroyed(supSurf)
            }
            onDecoderSurfaceDestroyed(oldSurface)
        } else {
            mainHandler.post {
                for ((supSurf, _) in drainedSuperseded) {
                    onDecoderSurfaceDestroyed(supSurf)
                }
                onDecoderSurfaceDestroyed(oldSurface)
            }
        }
        super.onDetachedFromWindow()
        runCatching { surfaceTexThread.quitSafely() }
        for ((supSurf, supTex) in drainedSuperseded) {
            runCatching { supSurf?.release() }
            runCatching { supTex?.release() }
        }
        runCatching { oldSurface?.release() }
        runCatching { oldSurfaceTex?.release() }
    }

    private fun chooseBestConfig(egl: EGL10, display: EGLDisplay, prefer10Bit: Boolean): EGLConfig {
        selected10BitConfig = false
        if (prefer10Bit && sessionBridge.hardwareCaps.glOsdSupportsTrueHdr10Output) {
            val attrs10Bit = intArrayOf(
                EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
                EGL10.EGL_RED_SIZE, 10,
                EGL10.EGL_GREEN_SIZE, 10,
                EGL10.EGL_BLUE_SIZE, 10,
                EGL10.EGL_ALPHA_SIZE, 2,
                EGL10.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfig = IntArray(1)
            if (egl.eglChooseConfig(display, attrs10Bit, configs, 1, numConfig) &&
                numConfig[0] > 0 && configs[0] != null
            ) {
                selected10BitConfig = true
                return configs[0]!!
            }
        }
        val attrs8Bit = intArrayOf(
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfig = IntArray(1)
        if (egl.eglChooseConfig(display, attrs8Bit, configs, 1, numConfig) &&
            numConfig[0] > 0 && configs[0] != null
        ) {
            return configs[0]!!
        }
        val minimalAttrs = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_NONE
        )
        egl.eglChooseConfig(display, minimalAttrs, configs, 1, numConfig)
        return configs[0] ?: throw IllegalStateException("Unable to choose EGLConfig")
    }

    companion object {
        private const val EGL_OPENGL_ES3_BIT = 0x0040
        private const val EGL_GL_COLORSPACE_KHR = 0x309D
        private const val EGL_GL_COLORSPACE_BT2020_PQ_EXT = 0x3340
    }
}

private class BakeShaderHandles(val programId: Int) {
    val uRpuLutTexLoc = GLES30.glGetUniformLocation(programId, "uRpuLutTex")
    val uMmrTexLoc = GLES30.glGetUniformLocation(programId, "uMmrTex")
    val uSliceZLoc = GLES30.glGetUniformLocation(programId, "uSliceZ")
    val uPipelineModeLoc = GLES30.glGetUniformLocation(programId, "uPipelineMode")
    val uUseLutLoc = GLES30.glGetUniformLocation(programId, "uUseLut")
    val uMmrFlagsLoc = GLES30.glGetUniformLocation(programId, "uMmrFlags")
    val uOutputHdr10Loc = GLES30.glGetUniformLocation(programId, "uOutputHdr10")
    val uTonemapCurveLoc = GLES30.glGetUniformLocation(programId, "uTonemapCurve")
    val uNonlinearOffsetLoc = GLES30.glGetUniformLocation(programId, "uNonlinearOffset")
    val uNonlinearMatLoc = GLES30.glGetUniformLocation(programId, "uNonlinearMat")
    val uLinearMatLoc = GLES30.glGetUniformLocation(programId, "uLinearMat")
    val uLmsToBt2020MatLoc = GLES30.glGetUniformLocation(programId, "uLmsToBt2020Mat")
    val uBt2020ToBt709MatLoc = GLES30.glGetUniformLocation(programId, "uBt2020ToBt709Mat")
    val uSourceMaxNitsLoc = GLES30.glGetUniformLocation(programId, "uSourceMaxNits")
    val uTargetPeakNitsLoc = GLES30.glGetUniformLocation(programId, "uTargetPeakNits")
    val uBrightnessBoostLoc = GLES30.glGetUniformLocation(programId, "uBrightnessBoost")
    val uSaturationLoc = GLES30.glGetUniformLocation(programId, "uSaturation")
    val uContrastLoc = GLES30.glGetUniformLocation(programId, "uContrast")
}

private class VideoFastShaderHandles(
    val programId: Int,
    val isExtYuv: Boolean
) {
    val uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
    val uScaleLoc = GLES30.glGetUniformLocation(programId, "uScale")
    val uFrameTexLoc = GLES30.glGetUniformLocation(programId, "uFrameTex")
    val uBakedLutTexLoc = GLES30.glGetUniformLocation(programId, "uBakedLutTex")
    val uPipelineModeLoc = GLES30.glGetUniformLocation(programId, "uPipelineMode")
    val uSwapChromaLoc = GLES30.glGetUniformLocation(programId, "uSwapChroma")
    val uDitherScaleLoc = GLES30.glGetUniformLocation(programId, "uDitherScale")
    val uTexelStepLoc = GLES30.glGetUniformLocation(programId, "uTexelStep")
    val uCasSharpnessLoc = GLES30.glGetUniformLocation(programId, "uCasSharpness")
}

private class DoviGlShaderRenderer(
    private val sessionBridge: DoviSessionBridge,
    private val surfaceTexHandler: Handler,
    private val isHdrSurfaceActiveProvider: () -> Boolean,
    private val isDetachedProvider: () -> Boolean,
    private val requestGlRender: () -> Unit,
    private val onSurfaceCreatedCallback: (newSurface: Surface, newSurfaceTex: SurfaceTexture, oldSurface: Surface?, oldSurfaceTex: SurfaceTexture?) -> Unit
) : GLSurfaceView.Renderer, SurfaceTexture.OnFrameAvailableListener {

    private val surfaceLock = Any()
    private var oesTexId: Int = 0
    private var lutTexId: Int = 0
    private var mmrTexId: Int = 0
    private var bakedLutTexId: Int = 0
    private var bakeFboId: Int = 0
    private var videoQuadVboId: Int = 0
    private var bakeQuadVboId: Int = 0
    private var bakeFboReady: Boolean = false
    private val aspectScaleOut = floatArrayOf(1f, 1f)

    private var surfaceTexture: SurfaceTexture? = null
    private var decoderSurface: Surface? = null

    private var bakeProgram: BakeShaderHandles? = null
    private var fastExtYuvProgram: VideoFastShaderHandles? = null
    private var fastOesFallbackProgram: VideoFastShaderHandles? = null

    private val texMatrix = FloatArray(16)
    private val pendingFrames = AtomicInteger(0)
    private val latestFallbackPtsUs = AtomicLong(0L)
    private val latestFallbackReleaseNs = AtomicLong(0L)
    private val resolvedTimingOut = LongArray(2)

    private var hasValidFrame: Boolean = false
    private var lastLatchedBufferTsNs: Long = -1L
    private var latchedPtsUs: Long = -1L
    private var cachedRpuMeta: DoviFrameMetadata? = null
    private var smoothedPeakNits: Float = 0f

    // Exact releaseTimeNs / mediaPtsNs -> (presentationTimeUs, releaseTimeNs) mapping table
    private val ptsMapCapacity = 64
    private val releaseNsRing = LongArray(ptsMapCapacity)
    private val mediaPtsUsRing = LongArray(ptsMapCapacity) { -1L }
    private var ptsWriteIdx = 0
    private val ptsMapLock = Any()

    @Volatile
    private var viewWidth: Int = 1920
    @Volatile
    private var viewHeight: Int = 1080
    @Volatile
    private var videoWidth: Int = 3840
    @Volatile
    private var videoHeight: Int = 2160
    @Volatile
    private var aspectMode: VideoAspectMode = VideoAspectMode.FIT

    private var lastUploadedLutRef: FloatArray? = null
    private var lastUploadedMmrRef: FloatArray? = null

    // Dirty-tracking state for 64x32x32 FBO-baked 3D LUT (re-baked ONLY on RPU / settings changes!)
    private var lutNeedsBake: Boolean = true
    private var bakedPipelineMode: Int = -1
    private var bakedLutRef: FloatArray? = null
    private var bakedMmrRef: FloatArray? = null
    private var bakedNonlinearRef: FloatArray? = null
    private var bakedLinearRef: FloatArray? = null
    private var bakedOffset0: Float = Float.NaN
    private var bakedOffset1: Float = Float.NaN
    private var bakedOffset2: Float = Float.NaN
    private var bakedPeakNits: Float = -100f
    private var bakedTargetNits: Float = -100f
    private var bakedBrightnessBoost: Float = -1f
    private var bakedTonemapCurve: Int = -1
    private var bakedOutputHdr10: Int = -1
    private var bakedSaturation: Float = -1f
    private var bakedContrast: Float = -1f

    private val singleRowUploadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(DoviColorMatrices.LUT_SIZE * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val mmrUploadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(DoviColorMatrices.MMR_FLOATS * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                    1f, -1f, 1f, 0f,
                    -1f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f
                )
            )
            position(0)
        }

    private val bakeQuadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(8 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f,
                    1f, -1f,
                    -1f, 1f,
                    1f, 1f
                )
            )
            position(0)
        }

    private val lmsToBt2020ColMajor = DoviColorMatrices.toColumnMajor(DoviColorMatrices.LMS_HPE_TO_BT2020)
    private val bt2020ToBt709ColMajor = DoviColorMatrices.toColumnMajor(DoviColorMatrices.BT2020_TO_BT709)

    fun notifyIncomingFramePts(ptsUs: Long, releaseTimeNs: Long) {
        latestFallbackPtsUs.set(ptsUs)
        if (releaseTimeNs > 0L) {
            latestFallbackReleaseNs.set(releaseTimeNs)
        }
        synchronized(ptsMapLock) {
            releaseNsRing[ptsWriteIdx] = releaseTimeNs
            mediaPtsUsRing[ptsWriteIdx] = ptsUs
            ptsWriteIdx = (ptsWriteIdx + 1) and (ptsMapCapacity - 1)
        }
        // Do NOT call requestGlRender() here: MediaCodec hasn't queued the buffer to SurfaceTexture yet!
        // Rendering strictly on SurfaceTexture.onFrameAvailable() eliminates 60fps duplicate spin-draws
        // on 24fps movies and cuts Mali-G31 GPU load by ~60%.
    }

    private fun resolveFrameTimingInto(bufferTimestampNs: Long, out: LongArray) {
        if (bufferTimestampNs > 0L) {
            synchronized(ptsMapLock) {
                var bestRelIdx = -1
                var bestRelDiff = Long.MAX_VALUE
                var bestPtsIdx = -1
                var bestPtsDiff = Long.MAX_VALUE
                for (i in 0 until ptsMapCapacity) {
                    val rNs = releaseNsRing[i]
                    if (rNs > 0L) {
                        val diff = abs(rNs - bufferTimestampNs)
                        if (diff < bestRelDiff) {
                            bestRelDiff = diff
                            bestRelIdx = i
                            if (diff == 0L) break
                        }
                    }
                    val pUs = mediaPtsUsRing[i]
                    if (pUs >= 0L) {
                        val diffPts = abs(pUs * 1000L - bufferTimestampNs)
                        if (diffPts < bestPtsDiff) {
                            bestPtsDiff = diffPts
                            bestPtsIdx = i
                        }
                    }
                }
                if (bestRelIdx >= 0 && bestRelDiff <= 12_000_000L) {
                    out[0] = mediaPtsUsRing[bestRelIdx]
                    out[1] = releaseNsRing[bestRelIdx]
                    return
                }
                if (bestPtsIdx >= 0 && bestPtsDiff <= 12_000_000L) {
                    out[0] = mediaPtsUsRing[bestPtsIdx]
                    out[1] = releaseNsRing[bestPtsIdx]
                    return
                }
            }
        }
        out[0] = latestFallbackPtsUs.get()
        out[1] = latestFallbackReleaseNs.get()
    }

    fun updateVideoGeometry(w: Int, h: Int, mode: VideoAspectMode) {
        if (w > 0 && h > 0) {
            videoWidth = w
            videoHeight = h
            synchronized(surfaceLock) {
                runCatching { surfaceTexture?.setDefaultBufferSize(w, h) }
            }
        }
        aspectMode = mode
    }

    override fun onFrameAvailable(st: SurfaceTexture?) {
        pendingFrames.incrementAndGet()
        requestGlRender()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        // Elevate GLThread from NI=0 to display priority so Mali command submission is never preempted
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glClearColor(0f, 0f, 0f, 1f)

        val extensions = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty()
        val extSupported = extensions.contains("GL_EXT_YUV_target")

        // Release prior GL programs if onSurfaceCreated is re-invoked on an existing EGL context
        bakeProgram?.let { GLES30.glDeleteProgram(it.programId) }
        fastExtYuvProgram?.let { GLES30.glDeleteProgram(it.programId) }
        fastOesFallbackProgram?.let { GLES30.glDeleteProgram(it.programId) }
        bakeProgram = null
        fastExtYuvProgram = null
        fastOesFallbackProgram = null

        val bakePid = buildProgram(BAKE_VERTEX_SHADER, BAKE_FRAGMENT_SHADER)
        bakeProgram = if (bakePid != 0) BakeShaderHandles(bakePid) else null

        if (extSupported) {
            val pid = buildProgram(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER_EXT_YUV)
            if (pid != 0) {
                fastExtYuvProgram = VideoFastShaderHandles(pid, isExtYuv = true)
            }
        }

        val fallbackPid = buildProgram(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER_OES_FALLBACK)
        fastOesFallbackProgram = if (fallbackPid != 0) {
            VideoFastShaderHandles(fallbackPid, isExtYuv = false)
        } else null

        sessionBridge.updateTelemetry {
            it.copy(glExtYuvTargetActive = fastExtYuvProgram != null)
        }

        initTexturesAndBakeFbo()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
    }

    private fun pickActiveVideoProgram(mode: GpuSamplerMode): VideoFastShaderHandles? {
        return when (mode) {
            GpuSamplerMode.OES_INVERSE_CSC -> fastOesFallbackProgram ?: fastExtYuvProgram
            GpuSamplerMode.EXT_YUV_RAW -> fastExtYuvProgram ?: fastOesFallbackProgram
            GpuSamplerMode.AUTO -> fastExtYuvProgram ?: fastOesFallbackProgram
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = synchronized(surfaceLock) { surfaceTexture }
        if (st == null || (pendingFrames.get() <= 0 && !hasValidFrame)) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glViewport(0, 0, viewWidth, viewHeight)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            return
        }

        // Strict event-driven single-frame latch with backlog catch-up for lip-sync under extreme 4K60/2.0x load:
        // Normally latches exactly 1 frame per onFrameAvailable(). Only if 3+ frames back up in SurfaceTexture
        // (e.g. 2.0x boost or temporary GPU spike) do we skip 1 stale queued frame so video stays locked to audio!
        var newFrameLatched = false
        var latchedReleaseNs = 0L
        val queuedCount = pendingFrames.get()
        if (queuedCount > 0) {
            runCatching {
                synchronized(surfaceLock) {
                    if (surfaceTexture !== st) return@synchronized
                    val catchUpSkips = if (queuedCount >= 3) 1 else 0
                    for (s in 0 until catchUpSkips) {
                        st.updateTexImage()
                        while (true) {
                            val cur = pendingFrames.get()
                            if (cur <= 0 || pendingFrames.compareAndSet(cur, cur - 1)) break
                        }
                    }
                    st.updateTexImage()
                    val newBufTs = st.timestamp
                    if (!hasValidFrame || newBufTs != lastLatchedBufferTsNs) {
                        hasValidFrame = true
                        lastLatchedBufferTsNs = newBufTs
                        newFrameLatched = true
                        while (true) {
                            val cur = pendingFrames.get()
                            if (cur <= 0 || pendingFrames.compareAndSet(cur, cur - 1)) break
                        }
                        st.getTransformMatrix(texMatrix)
                        resolveFrameTimingInto(newBufTs, resolvedTimingOut)
                        val resolvedPts = resolvedTimingOut[0]
                        latchedReleaseNs = resolvedTimingOut[1]
                        if (resolvedPts != latchedPtsUs || cachedRpuMeta == null) {
                            latchedPtsUs = resolvedPts
                            cachedRpuMeta = sessionBridge.findMetadataForPts(resolvedPts)
                                ?: DoviColorMatrices.defaultProfile5Metadata(resolvedPts)
                        }
                    } else {
                        // No newer buffer available in SurfaceTexture; clear pending count so we never spin.
                        pendingFrames.set(0)
                    }
                }
            }.onFailure {
                // Prevent endless render spin if updateTexImage() fails after surface teardown
                pendingFrames.set(0)
            }
        }

        val settings = sessionBridge.playerSettings
        val videoHandles = pickActiveVideoProgram(settings.gpuSamplerMode) ?: return

        val telemetry = sessionBridge.telemetry.value
        if (telemetry.glExtYuvTargetActive != videoHandles.isExtYuv) {
            sessionBridge.updateTelemetry { it.copy(glExtYuvTargetActive = videoHandles.isExtYuv) }
        }

        val strategy = telemetry.activeStrategy
        val pipelineMode = when {
            strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10 ||
                strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR -> 0
            telemetry.streamDetectedRange == DynamicRangeType.HLG ||
                telemetry.detectedDvCompatId == 4 -> 2
            else -> 1
        }

        val ptsUs = if (latchedPtsUs >= 0L) latchedPtsUs else latestFallbackPtsUs.get()
        val rpuMeta = cachedRpuMeta ?: sessionBridge.findMetadataForPts(ptsUs)
            ?: DoviColorMatrices.defaultProfile5Metadata(ptsUs)

        if (rpuMeta.lutRgbInterleaved !== lastUploadedLutRef) {
            uploadRpuLutRow0(rpuMeta.lutRgbInterleaved)
            lastUploadedLutRef = rpuMeta.lutRgbInterleaved
            lutNeedsBake = true
        }
        if (rpuMeta.mmrPackedRow != null && rpuMeta.mmrPackedRow !== lastUploadedMmrRef) {
            uploadMmrTexture(rpuMeta.mmrPackedRow)
            lastUploadedMmrRef = rpuMeta.mmrPackedRow
            lutNeedsBake = true
        }

        val hasLiveRpu = telemetry.parsedRpuFrames > 0L
        val desiredPeakNits = rpuMeta.stabilizedTonemapPeakNits
        if (smoothedPeakNits <= 0f || newFrameLatched) {
            smoothedPeakNits = when {
                smoothedPeakNits <= 0f || rpuMeta.sceneRefreshFlag || abs(desiredPeakNits - smoothedPeakNits) < 5f ->
                    desiredPeakNits
                else -> smoothedPeakNits + (desiredPeakNits - smoothedPeakNits) * 0.08f
            }
            if (newFrameLatched && (pipelineMode == 0 || hasLiveRpu)) {
                sessionBridge.reportDisplayedSceneLuminance(rpuMeta.effectiveMaxNits, rpuMeta.effectiveAvgNits)
            }
        }

        val outputHdr10 = if (
            isHdrSurfaceActiveProvider() &&
            strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10
        ) 1 else 0

        val targetPeak = if (outputHdr10 == 1) {
            settings.hdrTargetPeakNits.coerceIn(200f, 4000f)
        } else {
            settings.sdrTargetPeakNits.coerceIn(100f, 400f)
        }

        val useLutFlag = if (pipelineMode == 0 && !rpuMeta.hasIdentityLut) 1 else 0
        val brightnessBoost = settings.toneExposureGain.coerceIn(0.70f, 1.60f)
        val hdr10StaticPeak = sessionBridge.hdr10StaticMeta?.effectiveTonemapPeakNits()
            ?: Hdr10StaticMetadata.DEFAULT_FALLBACK_PEAK_NITS
        val effectiveSourcePeak = when {
            pipelineMode == 2 -> if (outputHdr10 == 1) 1000f else 650f
            hasLiveRpu -> smoothedPeakNits
            else -> hdr10StaticPeak
        }

        // Pass 1 (ONLY when RPU / HDR10 metadata / user settings actually changed!):
        // Bakes the entire DoVi / HDR10 / HLG color & gamut pipeline into a 64x32x32 RGB10_A2 3D LUT!
        bake3dLutIfNeeded(
            pipelineMode = pipelineMode,
            useLut = useLutFlag,
            rpuMeta = rpuMeta,
            sourcePeakNits = effectiveSourcePeak,
            targetPeakNits = targetPeak,
            brightnessBoost = brightnessBoost,
            tonemapCurveOrdinal = settings.tonemapCurve.shaderId,
            outputHdr10 = outputHdr10,
            saturation = settings.saturation,
            contrast = settings.contrast
        )

        // Pass 2 (Fast 1080p video frame draw on Mali-G31; single hardware trilinear GL_TEXTURE_3D lookup
        // + optional single-pass noise-guarded FidelityFX CAS luma detail enhancement!)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(videoHandles.programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniform1i(videoHandles.uFrameTexLoc, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexId)
        GLES30.glUniform1i(videoHandles.uBakedLutTexLoc, 2)

        GLES30.glUniformMatrix4fv(videoHandles.uTexMatrixLoc, 1, false, texMatrix, 0)
        computeAspectScaleInto(aspectScaleOut)
        GLES30.glUniform2f(videoHandles.uScaleLoc, aspectScaleOut[0], aspectScaleOut[1])
        GLES30.glUniform1i(videoHandles.uPipelineModeLoc, pipelineMode)
        GLES30.glUniform1i(videoHandles.uSwapChromaLoc, if (settings.swapUvChroma) 1 else 0)
        GLES30.glUniform1f(videoHandles.uDitherScaleLoc, if (outputHdr10 == 1) 1f / 1023f else 1f / 255f)
        val scaleU = kotlin.math.hypot(texMatrix[0].toDouble(), texMatrix[1].toDouble()).toFloat()
            .takeIf { it > 0.05f } ?: 1.0f
        val scaleV = kotlin.math.hypot(texMatrix[4].toDouble(), texMatrix[5].toDouble()).toFloat()
            .takeIf { it > 0.05f } ?: 1.0f
        val sampleW = minOf(videoWidth.coerceAtLeast(640).toFloat(), viewWidth.coerceAtLeast(640) * 1.25f)
        val sampleH = minOf(videoHeight.coerceAtLeast(360).toFloat(), viewHeight.coerceAtLeast(360) * 1.25f)
        GLES30.glUniform2f(videoHandles.uTexelStepLoc, scaleU / sampleW, scaleV / sampleH)
        val bypassCasForHighFps = sessionBridge.mediaHintFrameRate > 45f &&
            sessionBridge.hardwareCaps.isAmlogicSoC
        val effectiveCas = if (bypassCasForHighFps) 0f else settings.detailEnhancement.casStrength
        GLES30.glUniform1f(videoHandles.uCasSharpnessLoc, effectiveCas)

        if (videoQuadVboId != 0) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, videoQuadVboId)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        } else {
            quadVertices.position(0)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadVertices)
            quadVertices.position(2)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadVertices)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }

        // Stamp SurfaceFlinger with ExoPlayer's exact VSync-aligned release timestamp for silky 3:2 pulldown!
        if (newFrameLatched && latchedReleaseNs > 0L) {
            val nowAfterDrawNs = System.nanoTime()
            if (latchedReleaseNs in (nowAfterDrawNs + 1_000_000L)..(nowAfterDrawNs + 120_000_000L)) {
                runCatching {
                    val eglDisplay = EGL14.eglGetCurrentDisplay()
                    val eglSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, latchedReleaseNs)
                    }
                }
            }
        }

        // Only request another draw if another real frame queued into SurfaceTexture while drawing this one.
        if (pendingFrames.get() > 0) {
            requestGlRender()
        }
    }

    private fun mat3AlmostEquals(a: FloatArray?, b: FloatArray): Boolean {
        if (a === b) return true
        if (a == null || a.size < 9 || b.size < 9) return false
        for (i in 0 until 9) {
            if (abs(a[i] - b[i]) > 1e-4f) return false
        }
        return true
    }

    private fun bake3dLutIfNeeded(
        pipelineMode: Int,
        useLut: Int,
        rpuMeta: DoviFrameMetadata,
        sourcePeakNits: Float,
        targetPeakNits: Float,
        brightnessBoost: Float,
        tonemapCurveOrdinal: Int,
        outputHdr10: Int,
        saturation: Float,
        contrast: Float
    ) {
        val bakeHandles = bakeProgram ?: return
        if (!bakeFboReady) return

        val nlOff = rpuMeta.nonlinearOffset
        val peakThreshold = max(18.0f, bakedPeakNits * 0.03f)
        val changed = lutNeedsBake ||
            bakedPipelineMode != pipelineMode ||
            bakedLutRef !== rpuMeta.lutRgbInterleaved ||
            bakedMmrRef !== rpuMeta.mmrPackedRow ||
            !mat3AlmostEquals(bakedNonlinearRef, rpuMeta.nonlinearColMajor) ||
            !mat3AlmostEquals(bakedLinearRef, rpuMeta.linearColMajor) ||
            abs(bakedOffset0 - nlOff[0]) > 1e-4f ||
            abs(bakedOffset1 - nlOff[1]) > 1e-4f ||
            abs(bakedOffset2 - nlOff[2]) > 1e-4f ||
            abs(sourcePeakNits - bakedPeakNits) >= peakThreshold ||
            abs(targetPeakNits - bakedTargetNits) >= 1.0f ||
            abs(brightnessBoost - bakedBrightnessBoost) >= 0.005f ||
            bakedTonemapCurve != tonemapCurveOrdinal ||
            bakedOutputHdr10 != outputHdr10 ||
            abs(saturation - bakedSaturation) >= 0.005f ||
            abs(contrast - bakedContrast) >= 0.005f

        if (!changed) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bakeFboId)
        GLES30.glViewport(0, 0, LUT3D_Y_DIM, LUT3D_C_DIM)
        GLES30.glUseProgram(bakeHandles.programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTexId)
        GLES30.glUniform1i(bakeHandles.uRpuLutTexLoc, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mmrTexId)
        GLES30.glUniform1i(bakeHandles.uMmrTexLoc, 3)

        GLES30.glUniform1i(bakeHandles.uPipelineModeLoc, pipelineMode)
        GLES30.glUniform1i(bakeHandles.uUseLutLoc, useLut)
        val mmr = rpuMeta.mmrFlags
        GLES30.glUniform3i(bakeHandles.uMmrFlagsLoc, mmr[0], mmr[1], mmr[2])
        GLES30.glUniform1i(bakeHandles.uOutputHdr10Loc, outputHdr10)
        GLES30.glUniform1i(bakeHandles.uTonemapCurveLoc, tonemapCurveOrdinal)
        GLES30.glUniform3fv(bakeHandles.uNonlinearOffsetLoc, 1, nlOff, 0)
        GLES30.glUniformMatrix3fv(bakeHandles.uNonlinearMatLoc, 1, false, rpuMeta.nonlinearColMajor, 0)
        GLES30.glUniformMatrix3fv(bakeHandles.uLinearMatLoc, 1, false, rpuMeta.linearColMajor, 0)
        GLES30.glUniformMatrix3fv(bakeHandles.uLmsToBt2020MatLoc, 1, false, lmsToBt2020ColMajor, 0)
        GLES30.glUniformMatrix3fv(bakeHandles.uBt2020ToBt709MatLoc, 1, false, bt2020ToBt709ColMajor, 0)
        GLES30.glUniform1f(bakeHandles.uSourceMaxNitsLoc, sourcePeakNits)
        GLES30.glUniform1f(bakeHandles.uTargetPeakNitsLoc, targetPeakNits)
        GLES30.glUniform1f(bakeHandles.uBrightnessBoostLoc, brightnessBoost)
        GLES30.glUniform1f(bakeHandles.uSaturationLoc, saturation)
        GLES30.glUniform1f(bakeHandles.uContrastLoc, contrast)

        if (bakeQuadVboId != 0) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, bakeQuadVboId)
            GLES30.glDisableVertexAttribArray(1)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        } else {
            bakeQuadVertices.position(0)
            GLES30.glDisableVertexAttribArray(1)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, bakeQuadVertices)
        }
        for (zSlice in 0 until LUT3D_C_DIM) {
            GLES30.glFramebufferTextureLayer(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                bakedLutTexId,
                0,
                zSlice
            )
            GLES30.glUniform1i(bakeHandles.uSliceZLoc, zSlice)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
        if (bakeQuadVboId != 0) {
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)

        lutNeedsBake = false
        bakedPipelineMode = pipelineMode
        bakedLutRef = rpuMeta.lutRgbInterleaved
        bakedMmrRef = rpuMeta.mmrPackedRow
        bakedNonlinearRef = rpuMeta.nonlinearColMajor
        bakedLinearRef = rpuMeta.linearColMajor
        bakedOffset0 = nlOff[0]
        bakedOffset1 = nlOff[1]
        bakedOffset2 = nlOff[2]
        bakedPeakNits = sourcePeakNits
        bakedTargetNits = targetPeakNits
        bakedBrightnessBoost = brightnessBoost
        bakedTonemapCurve = tonemapCurveOrdinal
        bakedOutputHdr10 = outputHdr10
        bakedSaturation = saturation
        bakedContrast = contrast
    }

    private fun computeAspectScaleInto(out: FloatArray) {
        if (aspectMode == VideoAspectMode.STRETCH) {
            out[0] = 1f
            out[1] = 1f
            return
        }
        val viewRatio = viewWidth.toFloat() / viewHeight.toFloat()
        val contentRatio = when (aspectMode) {
            VideoAspectMode.RATIO_16_9 -> 16f / 9f
            VideoAspectMode.RATIO_21_9 -> 21f / 9f
            else -> if (videoHeight > 0) videoWidth.toFloat() / videoHeight.toFloat() else 16f / 9f
        }
        if (aspectMode == VideoAspectMode.ZOOM) {
            if (contentRatio > viewRatio) {
                out[0] = contentRatio / viewRatio
                out[1] = 1f
            } else {
                out[0] = 1f
                out[1] = viewRatio / contentRatio
            }
        } else {
            if (contentRatio > viewRatio) {
                out[0] = 1f
                out[1] = viewRatio / contentRatio
            } else {
                out[0] = contentRatio / viewRatio
                out[1] = 1f
            }
        }
    }

    private fun initTexturesAndBakeFbo() {
        val prevPair = takeOwnedSurfaceForRelease()
        val prevSurface = prevPair.first
        val prevSurfaceTex = prevPair.second
        runCatching { prevSurfaceTex?.setOnFrameAvailableListener(null) }

        // Release previously allocated GL objects if onSurfaceCreated is re-invoked on the same EGL context.
        val oldVbos = intArrayOf(videoQuadVboId, bakeQuadVboId).filter { it != 0 }.toIntArray()
        if (oldVbos.isNotEmpty()) {
            GLES30.glDeleteBuffers(oldVbos.size, oldVbos, 0)
            videoQuadVboId = 0
            bakeQuadVboId = 0
        }
        val oldTexs = intArrayOf(oesTexId, lutTexId, mmrTexId, bakedLutTexId).filter { it != 0 }.toIntArray()
        if (oldTexs.isNotEmpty()) {
            GLES30.glDeleteTextures(oldTexs.size, oldTexs, 0)
            oesTexId = 0
            lutTexId = 0
            mmrTexId = 0
            bakedLutTexId = 0
        }
        if (bakeFboId != 0) {
            GLES30.glDeleteFramebuffers(1, intArrayOf(bakeFboId), 0)
            bakeFboId = 0
            bakeFboReady = false
        }

        val vboIds = IntArray(2)
        GLES30.glGenBuffers(2, vboIds, 0)
        videoQuadVboId = vboIds[0]
        bakeQuadVboId = vboIds[1]
        if (videoQuadVboId != 0) {
            quadVertices.position(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, videoQuadVboId)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 16 * 4, quadVertices, GLES30.GL_STATIC_DRAW)
        }
        if (bakeQuadVboId != 0) {
            bakeQuadVertices.position(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, bakeQuadVboId)
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 8 * 4, bakeQuadVertices, GLES30.GL_STATIC_DRAW)
        }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)

        val texIds = IntArray(4)
        GLES30.glGenTextures(4, texIds, 0)
        oesTexId = texIds[0]
        lutTexId = texIds[1]
        mmrTexId = texIds[2]
        bakedLutTexId = texIds[3]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 1024x1 GL_RGBA16F 1D RPU polynomial LUT (removed unused PQ Row 1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        singleRowUploadBuffer.clear()
        for (i in 0 until DoviColorMatrices.LUT_SIZE) {
            val base = i * 3
            singleRowUploadBuffer.put(DoviColorMatrices.IDENTITY_LUT[base])
            singleRowUploadBuffer.put(DoviColorMatrices.IDENTITY_LUT[base + 1])
            singleRowUploadBuffer.put(DoviColorMatrices.IDENTITY_LUT[base + 2])
            singleRowUploadBuffer.put(1.0f)
        }
        singleRowUploadBuffer.position(0)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA16F,
            DoviColorMatrices.LUT_SIZE,
            1,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_FLOAT,
            singleRowUploadBuffer
        )

        // Dedicated 256x1 GL_RGBA32F texture (4 KB, full 32-bit IEEE precision via texelFetch) for 8-piece 3D MMR
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mmrTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        mmrUploadBuffer.clear()
        for (i in 0 until DoviColorMatrices.MMR_FLOATS) mmrUploadBuffer.put(0.0f)
        mmrUploadBuffer.position(0)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA32F,
            DoviColorMatrices.MMR_TEXELS,
            1,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_FLOAT,
            mmrUploadBuffer
        )

        // Core GLES 3.0 native 64x32x32 GL_TEXTURE_3D 10-bit RGB10_A2 LUT:
        // 2x luminance resolution (64 steps along Y/I PQ axis) eliminates dark-shadow micro-contrast
        // quantization while staying at 256 KB VRAM with 1 hardware trilinear fetch per pixel!
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        val fboIds = IntArray(1)
        GLES30.glGenFramebuffers(1, fboIds, 0)
        bakeFboId = fboIds[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bakeFboId)

        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGB10_A2,
            LUT3D_Y_DIM,
            LUT3D_C_DIM,
            LUT3D_C_DIM,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_INT_2_10_10_10_REV,
            null
        )
        GLES30.glFramebufferTextureLayer(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            bakedLutTexId,
            0,
            0
        )
        var status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (status != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                GLES30.GL_RGBA8,
                LUT3D_Y_DIM,
                LUT3D_C_DIM,
                LUT3D_C_DIM,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                null
            )
            GLES30.glFramebufferTextureLayer(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                bakedLutTexId,
                0,
                0
            )
            status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        }
        bakeFboReady = (status == GLES30.GL_FRAMEBUFFER_COMPLETE)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        lastUploadedLutRef = DoviColorMatrices.IDENTITY_LUT
        lastUploadedMmrRef = null
        lutNeedsBake = true
        hasValidFrame = false
        lastLatchedBufferTsNs = -1L
        latchedPtsUs = -1L
        cachedRpuMeta = null
        smoothedPeakNits = 0f

        android.opengl.Matrix.setIdentityM(texMatrix, 0)
        val st = SurfaceTexture(oesTexId)
        st.setDefaultBufferSize(videoWidth.coerceAtLeast(1920), videoHeight.coerceAtLeast(1080))
        st.setOnFrameAvailableListener(this, surfaceTexHandler)
        val surf = Surface(st)
        var detachedNow = false
        synchronized(surfaceLock) {
            if (isDetachedProvider()) {
                detachedNow = true
            } else {
                surfaceTexture = st
                decoderSurface = surf
            }
        }
        if (detachedNow) {
            runCatching { st.setOnFrameAvailableListener(null) }
            runCatching { surf.release() }
            runCatching { st.release() }
            runCatching { prevSurface?.release() }
            runCatching { prevSurfaceTex?.release() }
            return
        }
        onSurfaceCreatedCallback(surf, st, prevSurface, prevSurfaceTex)
    }

    private fun uploadRpuLutRow0(rgbInterleaved: FloatArray) {
        singleRowUploadBuffer.clear()
        for (i in 0 until DoviColorMatrices.LUT_SIZE) {
            val base = i * 3
            singleRowUploadBuffer.put(rgbInterleaved[base])
            singleRowUploadBuffer.put(rgbInterleaved[base + 1])
            singleRowUploadBuffer.put(rgbInterleaved[base + 2])
            singleRowUploadBuffer.put(1.0f)
        }
        singleRowUploadBuffer.position(0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTexId)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            0,
            0,
            DoviColorMatrices.LUT_SIZE,
            1,
            GLES30.GL_RGBA,
            GLES30.GL_FLOAT,
            singleRowUploadBuffer
        )
    }

    private fun uploadMmrTexture(mmrFloats: FloatArray) {
        mmrUploadBuffer.clear()
        mmrUploadBuffer.put(mmrFloats, 0, minOf(mmrFloats.size, DoviColorMatrices.MMR_FLOATS))
        mmrUploadBuffer.position(0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, mmrTexId)
        GLES30.glTexSubImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            0,
            0,
            DoviColorMatrices.MMR_TEXELS,
            1,
            GLES30.GL_RGBA,
            GLES30.GL_FLOAT,
            mmrUploadBuffer
        )
    }

    fun takeOwnedSurfaceForRelease(): Pair<Surface?, SurfaceTexture?> {
        synchronized(surfaceLock) {
            val s = decoderSurface
            val st = surfaceTexture
            decoderSurface = null
            surfaceTexture = null
            return s to st
        }
    }

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val linkStatus = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, linkStatus, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (linkStatus[0] == 0) {
            Log.e("AdaptiveDvGl", "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        if (sh == 0) return 0
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val status = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e("AdaptiveDvGl", "Shader compile failed: ${GLES30.glGetShaderInfoLog(sh)}")
            GLES30.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    companion object {
        private const val LUT3D_Y_DIM = 64
        private const val LUT3D_C_DIM = 32

        private const val BAKE_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
void main() {
    gl_Position = vec4(aPosition, 0.0, 1.0);
}
"""

        private const val VIDEO_VERTEX_SHADER = """#version 300 es
layout(location = 0) in vec2 aPosition;
layout(location = 1) in vec2 aTexCoord;
uniform mat4 uTexMatrix;
uniform vec2 uScale;
out highp vec2 vTexCoord;

void main() {
    gl_Position = vec4(aPosition * uScale, 0.0, 1.0);
    vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
}
"""

        private const val BAKE_FRAGMENT_SHADER = """#version 300 es
precision highp float;
layout(location = 0) out vec4 fragColor;

uniform highp sampler2D uRpuLutTex;
uniform highp sampler2D uMmrTex;
uniform int uSliceZ;
uniform int uPipelineMode;
uniform int uUseLut;
uniform ivec3 uMmrFlags;
uniform int uOutputHdr10;
uniform int uTonemapCurve;
uniform vec3 uNonlinearOffset;
uniform mat3 uNonlinearMat;
uniform mat3 uLinearMat;
uniform mat3 uLmsToBt2020Mat;
uniform mat3 uBt2020ToBt709Mat;
uniform float uSourceMaxNits;
uniform float uTargetPeakNits;
uniform float uBrightnessBoost;
uniform float uSaturation;
uniform float uContrast;

const float LUT_SCALE = 1023.0 / 1024.0;
const float LUT_BIAS = 0.5 / 1024.0;

float pqScalarEotf(float e) {
    float ep = clamp(e, 0.0, 1.0);
    if (ep <= 0.0) return 0.0;
    const float m1 = 2610.0 / 16384.0;
    const float m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = 2413.0 / 128.0;
    const float c3 = 2392.0 / 128.0;
    float em = pow(ep, 1.0 / m2);
    float num = max(em - c1, 0.0);
    if (num <= 0.0) return 0.0;
    float den = max(c2 - c3 * em, 1e-6);
    return pow(num / den, 1.0 / m1);
}

vec3 pqEotfExact(vec3 e) {
    return vec3(pqScalarEotf(e.r), pqScalarEotf(e.g), pqScalarEotf(e.b));
}

float pqScalarOetf(float l) {
    float y = clamp(l, 0.0, 1.0);
    if (y <= 0.0) return 0.0;
    const float m1 = 2610.0 / 16384.0;
    const float m2 = 2523.0 / 32.0;
    const float c1 = 3424.0 / 4096.0;
    const float c2 = 2413.0 / 128.0;
    const float c3 = 2392.0 / 128.0;
    float ym = pow(y, m1);
    return pow((c1 + c2 * ym) / (1.0 + c3 * ym), m2);
}

vec3 pqOetf(vec3 l) {
    return vec3(pqScalarOetf(l.r), pqScalarOetf(l.g), pqScalarOetf(l.b));
}

// ARIB STD-B67 / ITU-R BT.2100 HLG Inverse OETF + System OOTF (1000-nit reference -> 10000-nit normalized domain)
float hlgInvOetfScalar(float e) {
    float v = clamp(e, 0.0, 1.0);
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    if (v <= 0.5) {
        return (v * v) / 3.0;
    }
    return (exp((v - c) / a) + b) / 12.0;
}

vec3 hlgEotfTo10kNorm(vec3 rgbHlg) {
    vec3 scene = vec3(
        hlgInvOetfScalar(rgbHlg.r),
        hlgInvOetfScalar(rgbHlg.g),
        hlgInvOetfScalar(rgbHlg.b)
    );
    if (uOutputHdr10 == 1) {
        float ys = max(dot(scene, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
        float ootfGain = pow(ys, 0.2); // gamma = 1.2 for 1000-nit HLG reference display
        return scene * (ootfGain * (1000.0 / 10000.0));
    }
    // For ~203-nit SDR displays, ITU-R BT.2100 system gamma ≈ 1.0: avoid double 1000-nit OOTF darkening
    // so HLG 75% diffuse white stays crisp & natural while BT.2390 smoothly compresses 75%..100% speculars.
    return scene * (650.0 / 10000.0);
}

float bt2390EetfPq(float ePq, float srcMaxPq, float dstMaxPq) {
    if (srcMaxPq <= dstMaxPq + 0.005) return min(ePq, dstMaxPq);
    float e1 = clamp(ePq / srcMaxPq, 0.0, 1.0);
    float maxLum = clamp(dstMaxPq / srcMaxPq, 0.05, 1.0);
    // Earlier soft-shoulder knee (~75 nits) prevents highlight clipping & facial washout
    float ks = max(1.25 * maxLum - 0.35, 0.0);
    float e2 = e1;
    if (e1 > ks) {
        float t = (e1 - ks) / max(1.0 - ks, 1e-5);
        float t2 = t * t;
        float t3 = t2 * t;
        float h00 = 2.0 * t3 - 3.0 * t2 + 1.0;
        float h10 = t3 - 2.0 * t2 + t;
        float h01 = -2.0 * t3 + 3.0 * t2;
        e2 = h00 * ks + h10 * (1.0 - ks) + h01 * maxLum;
    }
    return e2 * srcMaxPq;
}

float hableCurve(float x) {
    const float A = 0.15;
    const float B = 0.50;
    const float C = 0.10;
    const float D = 0.20;
    const float E = 0.02;
    const float F = 0.30;
    return ((x * (A * x + C * B) + D * E) / (x * (A * x + B) + D * F)) - E / F;
}

float evalTonemapScalar(float valNits, float effectiveSrcMax) {
    if (uTonemapCurve == 0) {
        float eIn = pqScalarOetf(valNits / 10000.0);
        float srcMaxPq = pqScalarOetf(clamp(effectiveSrcMax, 400.0, 10000.0) / 10000.0);
        float dstMaxPq = pqScalarOetf(clamp(uTargetPeakNits, 100.0, 4000.0) / 10000.0);
        float eOut = bt2390EetfPq(eIn, srcMaxPq, dstMaxPq);
        return pqScalarEotf(eOut) * 10000.0;
    } else if (uTonemapCurve == 1) {
        float normIn = valNits / max(uTargetPeakNits, 100.0);
        float whiteScale = 1.0 / max(hableCurve(max(effectiveSrcMax / uTargetPeakNits, 1.5)), 1e-4);
        return hableCurve(normIn) * whiteScale * uTargetPeakNits;
    } else if (uTonemapCurve == 2) {
        float rMax = max(effectiveSrcMax / max(uTargetPeakNits, 100.0), 1.2);
        float x = valNits / max(uTargetPeakNits, 100.0);
        float j = 0.72;
        if (x <= j) {
            return x * uTargetPeakNits;
        }
        float a = -j * j * (rMax - 1.0) / (j * j - 2.0 * j + rMax);
        float b = (j * j - 2.0 * j * rMax + rMax) / max(rMax - 1.0, 1e-4);
        return ((b * b + 2.0 * b * j + j * j) / max(b - a, 1e-4)) * ((x + a) / (x + b)) * uTargetPeakNits;
    } else {
        float x = valNits / max(uTargetPeakNits, 100.0);
        float lWhite = max(effectiveSrcMax / uTargetPeakNits, 1.5);
        return (x * (1.0 + x / (lWhite * lWhite)) / (1.0 + x)) * uTargetPeakNits;
    }
}

vec3 applyDynamicTonemap(vec3 rgbBt2020Linear) {
    vec3 rawNits = max(rgbBt2020Linear * 10000.0, vec3(0.0));
    float lumaIn = dot(rawNits, vec3(0.2627, 0.6780, 0.0593));

    // Studio adaptive exposure curve for GPU SDR tonemapping:
    // - True black (< 0.5 nit): anchored crisp to zero (eliminates LCD milky haze)
    // - Dark shadows (2–30 nits): smooth lift so cave/night robes & hair stay rich & readable
    // - Midtones (30–80 nits): clean, vibrant skin & cloth luminance
    // - Highlights (> 70 nits): smoothly tapers to 1.02x to preserve specular detail
    float exposureMul;
    if (uOutputHdr10 == 1) {
        exposureMul = uBrightnessBoost;
    } else {
        float shadowWeight = 1.0 / (1.0 + lumaIn / 20.0);
        float blackAnchor = smoothstep(0.15, 2.5, lumaIn);
        float highlightTaper = smoothstep(70.0, 240.0, lumaIn);
        float baseGain = mix(1.16, 1.02, highlightTaper);
        exposureMul = (baseGain + 0.28 * shadowWeight * blackAnchor) * uBrightnessBoost;
    }

    vec3 nits = rawNits * exposureMul;
    float lumaScaled = max(dot(nits, vec3(0.2627, 0.6780, 0.0593)), 1e-4);
    float peakIn = max(max(nits.r, nits.g), max(nits.b, 1e-4));
    float effectiveSrcMax = max(uSourceMaxNits * (1.06 * uBrightnessBoost), uTargetPeakNits * 1.45);

    float mappedLuma = evalTonemapScalar(lumaScaled, effectiveSrcMax);
    float mappedPeak = evalTonemapScalar(peakIn, effectiveSrcMax);
    float lumaGain = mappedLuma / lumaScaled;
    float peakGain = mappedPeak / peakIn;

    vec3 mappedNits;
    if (uOutputHdr10 == 1) {
        mappedNits = nits * peakGain;
    } else {
        // Hybrid Luminance + MaxRGB mapping (libplacebo / BT.2390 perceptual style):
        // Keeps vivid cyan/azure/gold HDR anime lighting bright & glowing instead of over-darkening
        // saturated channels, then smoothly converges to peakGain in extreme highlights to prevent
        // channel clipping and hue skew.
        float peakBlend = smoothstep(0.45 * uTargetPeakNits, 1.35 * uTargetPeakNits, peakIn);
        float hybridGain = mix(mix(lumaGain, peakGain, 0.32), peakGain, peakBlend);
        float safeMaxGain = (uTargetPeakNits * 1.12) / peakIn;
        mappedNits = nits * min(hybridGain, safeMaxGain);
    }

    // Filmic specular roll-off ONLY for extreme >88% highlight cores (natural glow to pure white)
    float lumaNits = dot(mappedNits, vec3(0.2627, 0.6780, 0.0593));
    float mappedMax = max(max(mappedNits.r, mappedNits.g), mappedNits.b);
    float hiRatio = smoothstep(0.88 * uTargetPeakNits, 1.12 * uTargetPeakNits, mappedMax);
    mappedNits = mix(mappedNits, vec3(min(lumaNits, uTargetPeakNits)), hiRatio * 0.20);

    if (uOutputHdr10 == 1) {
        return pqOetf(clamp(mappedNits / 10000.0, 0.0, 1.0));
    } else {
        vec3 sdrLinear2020 = mappedNits / max(uTargetPeakNits, 100.0);
        vec3 sdrLinear709 = uBt2020ToBt709Mat * sdrLinear2020;

        // C1-continuous perceptual soft-clip gamut compression (BT.2020 -> BT.709):
        // - Inside 80% of BT.709 gamut (all natural skin tones & everyday colors): 100% untouched.
        // - Outside 80% (ultra-vivid BT.2020 cyan/jade/fire VFX): smoothly compressed along constant
        //   luminance into [0.80 .. 1.00] so color gradients stay silky instead of flat-clipped!
        float y709 = clamp(dot(sdrLinear709, vec3(0.2126, 0.7152, 0.0722)), 0.0, 1.0);
        if (y709 > 1e-5) {
            vec3 d = sdrLinear709 - vec3(y709);
            float maxRatio = 0.0;
            if (d.r < 0.0) maxRatio = max(maxRatio, -d.r / y709);
            if (d.g < 0.0) maxRatio = max(maxRatio, -d.g / y709);
            if (d.b < 0.0) maxRatio = max(maxRatio, -d.b / y709);
            float head = max(1.0 - y709, 1e-4);
            if (d.r > 0.0) maxRatio = max(maxRatio, d.r / head);
            if (d.g > 0.0) maxRatio = max(maxRatio, d.g / head);
            if (d.b > 0.0) maxRatio = max(maxRatio, d.b / head);

            const float knee = 0.80;
            if (maxRatio > knee) {
                float excess = (maxRatio - knee) / (1.0 - knee);
                float compressed = knee + (1.0 - knee) * (excess / (1.0 + excess));
                sdrLinear709 = vec3(y709) + d * (compressed / maxRatio);
            }
        }

        // Exact C0-continuous Rec.709 / BT.1886 OETF with crisp black floor
        vec3 safeSdr = clamp(sdrLinear709, 0.0, 1.0);
        float gammaExp = clamp(1.0 / (2.26 + 0.12 * clamp(uBrightnessBoost - 1.0, -0.25, 0.80)), 0.39, 0.49);
        float toeVal = 1.099 * pow(0.018, gammaExp) - 0.099;
        float toeSlope = toeVal / 0.018;
        vec3 encoded = mix(
            safeSdr * toeSlope,
            1.099 * pow(max(safeSdr, vec3(0.018)), vec3(gammaExp)) - 0.099,
            step(vec3(0.018), safeSdr)
        );
        encoded = clamp(encoded, 0.0, 1.0);

        // Subtle perceptual S-curve micro-contrast (10% Hermite blend, black/white anchored at 0 & 1)
        float encLuma0 = dot(encoded, vec3(0.2126, 0.7152, 0.0722));
        if (encLuma0 > 1e-4 && encLuma0 < 0.9999) {
            float sCurve = encLuma0 * encLuma0 * (3.0 - 2.0 * encLuma0);
            float lumaCrisp = mix(encLuma0, sCurve, 0.10);
            encoded = clamp(encoded * (lumaCrisp / encLuma0), 0.0, 1.0);
        }

        encoded = clamp((encoded - 0.5) * uContrast + 0.5, 0.0, 1.0);

        // Adaptive Natural Vibrance: gentle +7% boost on low/mid chroma (jade/azure/foliage pop),
        // smoothly tapering to 0% on high-chroma skin & reds so faces never oversaturate.
        float encLuma = dot(encoded, vec3(0.2126, 0.7152, 0.0722));
        float cMax = max(max(encoded.r, encoded.g), encoded.b);
        float cMin = min(min(encoded.r, encoded.g), encoded.b);
        float chroma = cMax - cMin;
        float vibranceBoost = 1.0 + 0.07 * (1.0 - smoothstep(0.18, 0.62, chroma));
        encoded = clamp(mix(vec3(encLuma), encoded, uSaturation * vibranceBoost), 0.0, 1.0);
        return encoded;
    }
}

float evalMmrChannel(int cmp, vec3 v) {
    int chBase = cmp * 64;
    vec4 hdr0 = texelFetch(uMmrTex, ivec2(chBase, 0), 0);
    vec4 hdr1 = texelFetch(uMmrTex, ivec2(chBase + 1, 0), 0);
    vec4 hdr2 = texelFetch(uMmrTex, ivec2(chBase + 2, 0), 0);
    int numPieces = int(hdr0.x + 0.5);
    float x = (cmp == 0) ? v.r : ((cmp == 1) ? v.g : v.b);

    int piece = 0;
    if (numPieces > 1 && x > hdr0.z) piece = 1;
    if (numPieces > 2 && x > hdr0.w) piece = 2;
    if (numPieces > 3 && x > hdr1.x) piece = 3;
    if (numPieces > 4 && x > hdr1.y) piece = 4;
    if (numPieces > 5 && x > hdr1.z) piece = 5;
    if (numPieces > 6 && x > hdr1.w) piece = 6;
    if (numPieces > 7 && x > hdr2.x) piece = 7;

    int pBase = chBase + 3 + piece * 7;
    vec4 meta = texelFetch(uMmrTex, ivec2(pBase, 0), 0);
    int order = int(meta.y + 0.5);
    float res = meta.z;

    vec4 w1a = texelFetch(uMmrTex, ivec2(pBase + 1, 0), 0);
    vec4 w1b = texelFetch(uMmrTex, ivec2(pBase + 2, 0), 0);
    res += dot(vec4(v.r, v.g, v.b, v.r * v.g), w1a);
    res += dot(vec3(v.r * v.b, v.g * v.b, v.r * v.g * v.b), w1b.xyz);

    if (order >= 2) {
        vec3 v2 = v * v;
        vec4 w2a = texelFetch(uMmrTex, ivec2(pBase + 3, 0), 0);
        vec4 w2b = texelFetch(uMmrTex, ivec2(pBase + 4, 0), 0);
        res += dot(vec4(v2.r, v2.g, v2.b, v2.r * v2.g), w2a);
        res += dot(vec3(v2.r * v2.b, v2.g * v2.b, v2.r * v2.g * v2.b), w2b.xyz);
    }

    if (order >= 3) {
        vec3 v3 = v * v * v;
        vec4 w3a = texelFetch(uMmrTex, ivec2(pBase + 5, 0), 0);
        vec4 w3b = texelFetch(uMmrTex, ivec2(pBase + 6, 0), 0);
        res += dot(vec4(v3.r, v3.g, v3.b, v3.r * v3.g), w3a);
        res += dot(vec3(v3.r * v3.b, v3.g * v3.b, v3.r * v3.g * v3.b), w3b.xyz);
    }

    return clamp(res, 0.0, 1.0);
}

vec3 sampleReshapedIpt(vec3 ch) {
    if (uUseLut == 0) return ch;
    vec3 c = clamp(ch, 0.0, 1.0) * LUT_SCALE + LUT_BIAS;
    float r = (uMmrFlags.x == 1) ? evalMmrChannel(0, ch) : texture(uRpuLutTex, vec2(c.r, 0.5)).r;
    float g = (uMmrFlags.y == 1) ? evalMmrChannel(1, ch) : texture(uRpuLutTex, vec2(c.g, 0.5)).g;
    float b = (uMmrFlags.z == 1) ? evalMmrChannel(2, ch) : texture(uRpuLutTex, vec2(c.b, 0.5)).b;
    return vec3(r, g, b);
}

void main() {
    ivec2 pix = ivec2(gl_FragCoord.xy);
    vec3 gridIpt = vec3(
        float(pix.x) * (1.0 / 63.0),
        float(pix.y) * (1.0 / 31.0),
        float(uSliceZ) * (1.0 / 31.0)
    );

    vec3 outRgb;
    if (uPipelineMode == 0) {
        vec3 reshaped = sampleReshapedIpt(gridIpt);
        vec3 centered = reshaped - uNonlinearOffset;
        vec3 lmsPq = uNonlinearMat * centered;
        vec3 lmsControlled = pqEotfExact(lmsPq);
        vec3 lmsHpe = uLinearMat * lmsControlled;
        vec3 bt2020Linear = max(uLmsToBt2020Mat * lmsHpe, vec3(0.0));
        outRgb = applyDynamicTonemap(bt2020Linear);
    } else if (uPipelineMode == 2) {
        float y = (gridIpt.r - 64.0 / 1023.0) * (1023.0 / 876.0);
        float cb = (gridIpt.g - 0.5) * (1023.0 / 896.0);
        float cr = (gridIpt.b - 0.5) * (1023.0 / 896.0);
        vec3 rgbHlg = vec3(
            y + 1.4746 * cr,
            y - 0.164553 * cb - 0.571353 * cr,
            y + 1.8814 * cb
        );
        vec3 bt2020Linear = hlgEotfTo10kNorm(rgbHlg);
        outRgb = applyDynamicTonemap(bt2020Linear);
    } else {
        float y = (gridIpt.r - 64.0 / 1023.0) * (1023.0 / 876.0);
        float cb = (gridIpt.g - 0.5) * (1023.0 / 896.0);
        float cr = (gridIpt.b - 0.5) * (1023.0 / 896.0);
        vec3 rgbPq = vec3(
            y + 1.4746 * cr,
            y - 0.164553 * cb - 0.571353 * cr,
            y + 1.8814 * cb
        );
        vec3 bt2020Linear = pqEotfExact(rgbPq);
        outRgb = applyDynamicTonemap(bt2020Linear);
    }
    fragColor = vec4(outRgb, 1.0);
}
"""

        private const val VIDEO_SAMPLE_3DLUT_GLSL = """
uniform mediump sampler3D uBakedLutTex;
uniform int uPipelineMode;
uniform int uSwapChroma;
uniform mediump float uDitherScale;
uniform highp vec2 uTexelStep;
uniform mediump float uCasSharpness;

mediump float applyCasLuma(
    mediump float ye,
    mediump float yb,
    mediump float yd,
    mediump float yf,
    mediump float yh,
    mediump float floorY,
    mediump float ceilY
) {
    mediump float minY = min(min(min(yb, yd), min(yf, yh)), ye);
    mediump float maxY = max(max(max(yb, yd), max(yf, yh)), ye);
    mediump float loHead = max(minY - floorY, 0.0);
    mediump float hiHead = max(ceilY - maxY, 0.0);
    mediump float rcpSpan = 1.0 / max(maxY - floorY, 0.02);
    mediump float amp = sqrt(clamp(min(loHead, hiHead) * rcpSpan, 0.0, 1.0));
    mediump float detailGate = smoothstep(0.003, 0.015, maxY - minY);
    mediump float w = amp * detailGate * (-uCasSharpness);
    return clamp((ye + w * (yb + yd + yf + yh)) / (1.0 + 4.0 * w), 0.0, 1.0);
}

mediump vec3 sampleBaked3dLut(mediump vec3 rawYuv) {
    mediump vec3 ch = clamp((uSwapChroma == 1) ? vec3(rawYuv.r, rawYuv.b, rawYuv.g) : rawYuv, 0.0, 1.0);
    mediump vec3 uvw = ch * vec3(63.0 / 64.0, 31.0 / 32.0, 31.0 / 32.0)
                     + vec3(0.5 / 64.0, 0.5 / 32.0, 0.5 / 32.0);
    mediump vec3 rgb = texture(uBakedLutTex, uvw).rgb;
    highp float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    mediump float dither = (ign - 0.5) * uDitherScale;
    return clamp(rgb + dither, 0.0, 1.0);
}
"""

        private const val VIDEO_FRAGMENT_SHADER_EXT_YUV = """#version 300 es
#extension GL_EXT_YUV_target : require
precision mediump float;

in highp vec2 vTexCoord;
layout(location = 0) out mediump vec4 fragColor;
uniform __samplerExternal2DY2YEXT uFrameTex;

$VIDEO_SAMPLE_3DLUT_GLSL

void main() {
    mediump vec3 rawYuv = texture(uFrameTex, vTexCoord).rgb;
    if (uCasSharpness > 0.001) {
        mediump float yb = texture(uFrameTex, vTexCoord + vec2(0.0, -uTexelStep.y)).r;
        mediump float yd = texture(uFrameTex, vTexCoord + vec2(-uTexelStep.x, 0.0)).r;
        mediump float yf = texture(uFrameTex, vTexCoord + vec2(uTexelStep.x, 0.0)).r;
        mediump float yh = texture(uFrameTex, vTexCoord + vec2(0.0, uTexelStep.y)).r;
        mediump float floorY = (uPipelineMode == 0) ? 0.0 : 0.0626;
        mediump float ceilY = (uPipelineMode == 0) ? 0.985 : 0.925;
        rawYuv.r = applyCasLuma(rawYuv.r, yb, yd, yf, yh, floorY, ceilY);
    }
    fragColor = vec4(sampleBaked3dLut(rawYuv), 1.0);
}
"""

        private const val VIDEO_FRAGMENT_SHADER_OES_FALLBACK = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in highp vec2 vTexCoord;
layout(location = 0) out mediump vec4 fragColor;
uniform samplerExternalOES uFrameTex;

$VIDEO_SAMPLE_3DLUT_GLSL

mediump float oesToLuma(mediump vec3 rgb) {
    if (uPipelineMode == 0) {
        return 0.299000 * rgb.r + 0.587000 * rgb.g + 0.114000 * rgb.b;
    }
    return 0.225613 * rgb.r + 0.582282 * rgb.g + 0.050928 * rgb.b + (16.0 / 255.0);
}

void main() {
    mediump vec3 oesRgb = texture(uFrameTex, vTexCoord).rgb;
    mediump vec3 rawIpt;
    if (uPipelineMode == 0) {
        // Profile 5 IPTPQc2 is full-range [0..1] (undo full-range BT.601 without limited +16/255 lift!)
        mediump float iChan = 0.299000 * oesRgb.r + 0.587000 * oesRgb.g + 0.114000 * oesRgb.b;
        mediump float pChan = -0.168736 * oesRgb.r - 0.331264 * oesRgb.g + 0.500000 * oesRgb.b + 0.5;
        mediump float tChan = 0.500000 * oesRgb.r - 0.418688 * oesRgb.g - 0.081312 * oesRgb.b + 0.5;
        rawIpt = vec3(iChan, pChan, tChan);
    } else {
        mediump float yChan = 0.225613 * oesRgb.r + 0.582282 * oesRgb.g + 0.050928 * oesRgb.b + (16.0 / 255.0);
        mediump float cbChan = -0.122655 * oesRgb.r - 0.316560 * oesRgb.g + 0.439216 * oesRgb.b + 0.5;
        mediump float crChan = 0.439216 * oesRgb.r - 0.403890 * oesRgb.g - 0.035326 * oesRgb.b + 0.5;
        rawIpt = vec3(yChan, cbChan, crChan);
    }
    if (uCasSharpness > 0.001) {
        mediump float yb = oesToLuma(texture(uFrameTex, vTexCoord + vec2(0.0, -uTexelStep.y)).rgb);
        mediump float yd = oesToLuma(texture(uFrameTex, vTexCoord + vec2(-uTexelStep.x, 0.0)).rgb);
        mediump float yf = oesToLuma(texture(uFrameTex, vTexCoord + vec2(uTexelStep.x, 0.0)).rgb);
        mediump float yh = oesToLuma(texture(uFrameTex, vTexCoord + vec2(0.0, uTexelStep.y)).rgb);
        mediump float floorY = (uPipelineMode == 0) ? 0.0 : 0.0626;
        mediump float ceilY = (uPipelineMode == 0) ? 0.985 : 0.925;
        rawIpt.r = applyCasLuma(rawIpt.r, yb, yd, yf, yh, floorY, ceilY);
    }
    fragColor = vec4(sampleBaked3dLut(rawIpt), 1.0);
}
"""
    }
}
