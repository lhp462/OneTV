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
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.SurfaceHolder
import com.onetv.model.AutoFrameRateMode
import com.onetv.model.DetailEnhancementLevel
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
import kotlin.math.exp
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
    private var lastAppliedAfrMode: AutoFrameRateMode? = null
    private var pendingFrameRate: Float = 0f
    private var pendingAfrMode: AutoFrameRateMode = AutoFrameRateMode.SEAMLESS

    override fun surfaceCreated(holder: SurfaceHolder) {
        super.surfaceCreated(holder)
        if (pendingFrameRate > 0f) {
            applyFrameRateToSurface(pendingFrameRate, pendingAfrMode)
        }
    }

    fun notifyFramePts(presentationTimeUs: Long, releaseTimeNs: Long) {
        glRenderer.notifyIncomingFramePts(presentationTimeUs, releaseTimeNs)
    }

    /**
     * Hints Android 11+ TV & high-refresh-rate panels to match the video frame rate
     * (23.976 / 24 / 25 / 50 / 59.94 / 60 / 120Hz) according to [afrMode].
     */
    fun setVideoFrameRate(fps: Float, afrMode: AutoFrameRateMode = AutoFrameRateMode.SEAMLESS) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val normalized = if (afrMode == AutoFrameRateMode.OFF) {
            0f
        } else if (fps in 15f..240f) {
            fps
        } else {
            0f
        }
        pendingFrameRate = normalized
        pendingAfrMode = afrMode
        applyFrameRateToSurface(normalized, afrMode)
    }

    private fun applyFrameRateToSurface(normalized: Float, afrMode: AutoFrameRateMode) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (lastAppliedFrameRate >= 0f &&
            lastAppliedAfrMode == afrMode &&
            abs(normalized - lastAppliedFrameRate) < 0.05f
        ) return
        runCatching {
            val surf = holder.surface ?: return
            if (!surf.isValid) return
            val compat = if (normalized > 0f) {
                Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
            } else {
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val changeStrategy = if (afrMode == AutoFrameRateMode.ALWAYS && normalized > 0f) {
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                } else {
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                }
                surf.setFrameRate(normalized, compat, changeStrategy)
            } else {
                surf.setFrameRate(normalized, compat)
            }
            lastAppliedFrameRate = normalized
            lastAppliedAfrMode = afrMode
        }
    }

    fun updateVideoDimensions(width: Int, height: Int, aspectMode: VideoAspectMode) {
        glRenderer.updateVideoGeometry(width, height, aspectMode)
        requestRender()
    }

    override fun onDetachedFromWindow() {
        isDetached = true
        setVideoFrameRate(0f, AutoFrameRateMode.OFF)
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
    val uSourceMaxNitsLoc = GLES30.glGetUniformLocation(programId, "uSourceMaxNits")
    val uSceneAvgNitsLoc = GLES30.glGetUniformLocation(programId, "uSceneAvgNits")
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
    val uDitherOffsetLoc = GLES30.glGetUniformLocation(programId, "uDitherOffset")
    val uTexelStepLoc = GLES30.glGetUniformLocation(programId, "uTexelStep")
    val uCasSharpnessLoc = GLES30.glGetUniformLocation(programId, "uCasSharpness")
}

private class PeakProbeShaderHandles(
    val programId: Int,
    val isExtYuv: Boolean
) {
    val uTexMatrixLoc = GLES30.glGetUniformLocation(programId, "uTexMatrix")
    val uScaleLoc = GLES30.glGetUniformLocation(programId, "uScale")
    val uFrameTexLoc = GLES30.glGetUniformLocation(programId, "uFrameTex")
    val uSwapChromaLoc = GLES30.glGetUniformLocation(programId, "uSwapChroma")
    val uProbeStepLoc = GLES30.glGetUniformLocation(programId, "uProbeStep")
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
    // Double-buffered 65x33x33 3D LUTs: Pass 2 reads bakedLutTexIds[activeLutSlot] while gradual
    // dynamic luminance re-bakes write bakedLutTexIds[1 - activeLutSlot] incrementally (6 slices/frame),
    // eliminating the 15-23ms single-frame Mali-G31 bake stall!
    private val bakedLutTexIds = IntArray(2)
    private var activeLutSlot: Int = 0
    private var doubleBufferedLutReady: Boolean = false
    private var incrementalBakeActive: Boolean = false
    private var incrementalBakeSlot: Int = 1
    private var incrementalBakeNextSlice: Int = 0
    private var incrementalBakeSlicesPerFrame: Int = 6
    private var incPipelineMode: Int = 0
    private var incUseLut: Int = 0
    private var incRpuMeta: DoviFrameMetadata? = null
    private var incSourcePeakNits: Float = 1000f
    private var incSceneAvgNits: Float = 28f
    private var incTargetPeakNits: Float = 203f
    private var incBrightnessBoost: Float = 1f
    private var incTonemapCurve: Int = 0
    private var incOutputHdr10: Int = 0
    private var incSaturation: Float = 1f
    private var incContrast: Float = 1f
    private var bakeFboId: Int = 0
    private var videoQuadVboId: Int = 0
    private var bakeQuadVboId: Int = 0
    private var bakeFboReady: Boolean = false
    private var supportsHalfFloatFbo: Boolean = false
    private var activeLutFormatTag: String = "10bit"
    private val aspectScaleOut = floatArrayOf(1f, 1f)

    // Async double-buffered PBO GPU peak & APL detector for static HDR10 streams (no RPU)
    private var probeFboId: Int = 0
    private var probeTexId: Int = 0
    private val probePboIds = IntArray(2)
    private val probePboHasData = BooleanArray(2)
    private var probeWriteSlot: Int = 0
    private var probeFrameCounter: Int = 0
    private var probeDeferPending: Boolean = false
    private var framesSinceLastDynamicBake: Int = 999
    private var probeReady: Boolean = false
    private var probeMeasuredPeakNits: Float = 0f
    private var probeMeasuredAvgNits: Float = 0f
    private var probePrevAvgPq: Float = -1f
    private var probeSceneCutPending: Boolean = false
    private val probeHist = IntArray(256)
    private var probeExtYuvProgram: PeakProbeShaderHandles? = null
    private var probeOesProgram: PeakProbeShaderHandles? = null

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
    private var smoothedAvgNits: Float = 0f
    private var lastSmoothTimeNs: Long = 0L
    private var ditherFrameCounter: Int = 0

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

    // Dirty-tracking state for 65x33x33 FBO-baked 3D LUT (re-baked ONLY on RPU / peak / settings changes!)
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
    private var bakedAvgNits: Float = -100f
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
        supportsHalfFloatFbo = extensions.contains("GL_EXT_color_buffer_float") ||
            extensions.contains("GL_EXT_color_buffer_half_float")

        // Release prior GL programs if onSurfaceCreated is re-invoked on an existing EGL context
        bakeProgram?.let { GLES30.glDeleteProgram(it.programId) }
        fastExtYuvProgram?.let { GLES30.glDeleteProgram(it.programId) }
        fastOesFallbackProgram?.let { GLES30.glDeleteProgram(it.programId) }
        probeExtYuvProgram?.let { GLES30.glDeleteProgram(it.programId) }
        probeOesProgram?.let { GLES30.glDeleteProgram(it.programId) }
        bakeProgram = null
        fastExtYuvProgram = null
        fastOesFallbackProgram = null
        probeExtYuvProgram = null
        probeOesProgram = null

        val bakePid = buildProgram(BAKE_VERTEX_SHADER, BAKE_FRAGMENT_SHADER)
        bakeProgram = if (bakePid != 0) BakeShaderHandles(bakePid) else null

        if (extSupported) {
            val pid = buildProgram(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER_EXT_YUV)
            if (pid != 0) {
                fastExtYuvProgram = VideoFastShaderHandles(pid, isExtYuv = true)
            }
            val probePid = buildProgram(VIDEO_VERTEX_SHADER, PROBE_FRAGMENT_SHADER_EXT_YUV)
            if (probePid != 0) {
                probeExtYuvProgram = PeakProbeShaderHandles(probePid, isExtYuv = true)
            }
        }

        val fallbackPid = buildProgram(VIDEO_VERTEX_SHADER, VIDEO_FRAGMENT_SHADER_OES_FALLBACK)
        fastOesFallbackProgram = if (fallbackPid != 0) {
            VideoFastShaderHandles(fallbackPid, isExtYuv = false)
        } else null

        val probeFallbackPid = buildProgram(VIDEO_VERTEX_SHADER, PROBE_FRAGMENT_SHADER_OES_FALLBACK)
        probeOesProgram = if (probeFallbackPid != 0) {
            PeakProbeShaderHandles(probeFallbackPid, isExtYuv = false)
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

        val outputHdr10 = if (
            isHdrSurfaceActiveProvider() &&
            strategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10
        ) 1 else 0

        val caps = sessionBridge.hardwareCaps
        val targetPeak = if (outputHdr10 == 1) {
            val manual = settings.hdrTargetPeakNits
            when {
                manual > 50f -> manual.coerceIn(200f, 4000f)
                caps.displayMaxLuminanceReported -> caps.displayMaxLuminanceNits.coerceIn(400f, 4000f)
                else -> 1000f
            }
        } else {
            settings.sdrTargetPeakNits.coerceIn(100f, 400f)
        }

        val hasLiveRpu = telemetry.parsedRpuFrames > 0L
        val isHighFpsAmlogic = sessionBridge.mediaHintFrameRate > 45f && caps.isAmlogicSoC
        val useDynamicHdr10Probe = pipelineMode == 1 && !hasLiveRpu && !isHighFpsAmlogic && probeReady
        var shouldKickProbe = false
        if (newFrameLatched) {
            ditherFrameCounter = (ditherFrameCounter + 1) and 0x3F
            framesSinceLastDynamicBake = (framesSinceLastDynamicBake + 1).coerceAtMost(999)
            if (useDynamicHdr10Probe) {
                probeFrameCounter++
                val phase = probeFrameCounter % PROBE_INTERVAL_FRAMES
                // Strictly stagger PBO readback vs PBO write across opposite halves of the 12-frame cycle:
                // - phase == 1: enqueue tiny 32x18 FBO + async glReadPixels into PBO
                // - phase == 7 (~240ms later): read retired PBO via glMapBufferRange (zero Mali pipeline flush stall!)
                if (probeFrameCounter == 1 || phase == 1 || probeDeferPending) {
                    shouldKickProbe = true
                } else if (phase == PROBE_READ_PHASE) {
                    tryReadCompletedPeakPbo()
                }
            } else {
                probeDeferPending = false
            }
        }

        val hdr10Static = sessionBridge.hdr10StaticMeta
        val hdr10StaticPeak = hdr10Static?.effectiveTonemapPeakNits()
            ?: Hdr10StaticMetadata.DEFAULT_FALLBACK_PEAK_NITS
        val hdr10StaticAvg = hdr10Static?.maxFallNits?.takeIf { it in 10f..1000f }?.let { (it * 0.35f).coerceIn(12f, 90f) }
            ?: 28f

        val curveId = settings.tonemapCurve.shaderId
        val usingGpuMeasuredPeak = useDynamicHdr10Probe && probeMeasuredPeakNits > 0f
        val desiredPeakNits = when {
            pipelineMode == 2 -> 1000f
            hasLiveRpu -> rpuMeta.stabilizedPeakForPipeline(
                tonemapCurveId = curveId,
                targetPeakNits = targetPeak,
                outputHdr10 = outputHdr10 == 1
            )
            usingGpuMeasuredPeak -> {
                val ceilPeak = hdr10Static?.maxCllNits?.takeIf { it in 250f..10000f }
                    ?.let { max(it * 1.15f, 1000f) } ?: 4000f
                val floorPeak = if (curveId == 0) max(targetPeak * 1.5f, 350f) else 480f
                probeMeasuredPeakNits.coerceIn(floorPeak, ceilPeak)
            }
            else -> hdr10StaticPeak
        }
        val desiredAvgNits = when {
            pipelineMode == 2 -> 35f
            hasLiveRpu -> rpuMeta.effectiveAvgNits
            usingGpuMeasuredPeak && probeMeasuredAvgNits > 0f -> probeMeasuredAvgNits
            else -> hdr10StaticAvg
        }

        if (smoothedPeakNits <= 0f || smoothedAvgNits <= 0f || newFrameLatched) {
            val nowNs = SystemClock.elapsedRealtimeNanos()
            val dtSec = if (lastSmoothTimeNs > 0L) {
                ((nowNs - lastSmoothTimeNs) * 1e-9f).coerceIn(0.004f, 0.25f)
            } else {
                1f / 24f
            }
            lastSmoothTimeNs = nowNs

            val suddenRatio = if (smoothedPeakNits > 1f) desiredPeakNits / smoothedPeakNits else 1f
            val isSceneCut = smoothedPeakNits <= 0f ||
                (hasLiveRpu && rpuMeta.sceneRefreshFlag) ||
                probeSceneCutPending ||
                suddenRatio > 1.8f ||
                suddenRatio < 0.55f
            probeSceneCutPending = false

            if (isSceneCut) {
                smoothedPeakNits = desiredPeakNits
                smoothedAvgNits = desiredAvgNits
            } else {
                // Frame-rate-independent asymmetric temporal smoothing (fast attack, smooth release)
                val tauPeak = if (desiredPeakNits > smoothedPeakNits) 0.12f else 0.65f
                val alphaPeak = (1f - exp(-dtSec / tauPeak)).coerceIn(0.01f, 1f)
                smoothedPeakNits += (desiredPeakNits - smoothedPeakNits) * alphaPeak

                val alphaAvg = (1f - exp(-dtSec / 0.45f)).coerceIn(0.01f, 1f)
                smoothedAvgNits += (desiredAvgNits - smoothedAvgNits) * alphaAvg
            }
            if (newFrameLatched) {
                if (pipelineMode == 0 || hasLiveRpu) {
                    sessionBridge.reportDisplayedSceneLuminance(
                        maxNits = rpuMeta.effectiveMaxNits,
                        avgNits = rpuMeta.effectiveAvgNits,
                        fromGpuPeakDetector = false
                    )
                } else if (usingGpuMeasuredPeak) {
                    sessionBridge.reportDisplayedSceneLuminance(
                        maxNits = probeMeasuredPeakNits,
                        avgNits = probeMeasuredAvgNits,
                        fromGpuPeakDetector = true
                    )
                }
            }
        }

        val useLutFlag = if (pipelineMode == 0 && !rpuMeta.hasIdentityLut) 1 else 0
        val brightnessBoost = settings.toneExposureGain.coerceIn(0.70f, 1.60f)
        val effectiveSourcePeak = if (pipelineMode == 2) 1000f else smoothedPeakNits
        val effectiveSceneAvg = smoothedAvgNits.coerceIn(2f, 4000f)

        // Pass 1 (ONLY when RPU / dynamic peak / user settings actually changed!):
        // Bakes the entire DoVi / HDR10 / HLG + Oklab gamut pipeline into a 65x33x33 3D LUT!
        val didBakeLutThisFrame = bake3dLutIfNeeded(
            pipelineMode = pipelineMode,
            useLut = useLutFlag,
            rpuMeta = rpuMeta,
            sourcePeakNits = effectiveSourcePeak,
            sceneAvgNits = effectiveSceneAvg,
            targetPeakNits = targetPeak,
            brightnessBoost = brightnessBoost,
            tonemapCurveOrdinal = curveId,
            outputHdr10 = outputHdr10,
            saturation = settings.saturation,
            contrast = settings.contrast,
            isAmlogicSoC = caps.isAmlogicSoC,
            isHighFpsAmlogic = isHighFpsAmlogic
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
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexIds[activeLutSlot])
        GLES30.glUniform1i(videoHandles.uBakedLutTexLoc, 2)

        GLES30.glUniformMatrix4fv(videoHandles.uTexMatrixLoc, 1, false, texMatrix, 0)
        computeAspectScaleInto(aspectScaleOut)
        GLES30.glUniform2f(videoHandles.uScaleLoc, aspectScaleOut[0], aspectScaleOut[1])
        GLES30.glUniform1i(videoHandles.uPipelineModeLoc, pipelineMode)
        GLES30.glUniform1i(videoHandles.uSwapChromaLoc, if (settings.swapUvChroma) 1 else 0)
        GLES30.glUniform1f(videoHandles.uDitherScaleLoc, if (outputHdr10 == 1) 1f / 1023f else 1f / 255f)
        val ditherPhase = ditherFrameCounter * 5.588238f
        GLES30.glUniform2f(videoHandles.uDitherOffsetLoc, ditherPhase, ditherPhase)
        val scaleU = kotlin.math.hypot(texMatrix[0].toDouble(), texMatrix[1].toDouble()).toFloat()
            .takeIf { it > 0.05f } ?: 1.0f
        val scaleV = kotlin.math.hypot(texMatrix[4].toDouble(), texMatrix[5].toDouble()).toFloat()
            .takeIf { it > 0.05f } ?: 1.0f
        val sampleW = minOf(videoWidth.coerceAtLeast(640).toFloat(), viewWidth.coerceAtLeast(640) * 1.25f)
        val sampleH = minOf(videoHeight.coerceAtLeast(360).toFloat(), viewHeight.coerceAtLeast(360) * 1.25f)
        GLES30.glUniform2f(videoHandles.uTexelStepLoc, scaleU / sampleW, scaleV / sampleH)
        // On Amlogic Mali-G31, 4K->1080p downscaling already performs 4x hardware bilinear supersampling;
        // running 5-tap 4K CAS on every 1080p pixel doubles GPU load (~28% -> ~56%) and causes frame drops.
        // Auto-bypass default STANDARD CAS on Amlogic 4K->1080p while keeping explicit VIVID override intact.
        val is4kDownscaleAmlogic = caps.isAmlogicSoC && videoWidth >= 3000 && viewWidth <= 2048
        val casActiveTag: String
        val effectiveCas = when {
            settings.detailEnhancement == DetailEnhancementLevel.OFF -> {
                casActiveTag = "关闭"
                0f
            }
            isHighFpsAmlogic -> {
                casActiveTag = "自动关闭(高帧保护)"
                0f
            }
            is4kDownscaleAmlogic && settings.detailEnhancement == DetailEnhancementLevel.STANDARD -> {
                casActiveTag = "自动关闭(4K超采)"
                0f
            }
            else -> {
                casActiveTag = settings.detailEnhancement.label
                settings.detailEnhancement.casStrength
            }
        }
        if (telemetry.glCasActiveTag != casActiveTag) {
            sessionBridge.updateTelemetry { it.copy(glCasActiveTag = casActiveTag) }
        }
        GLES30.glUniform1f(videoHandles.uCasSharpnessLoc, effectiveCas)

        drawVideoQuad()

        // Optional Pass 3 (tiny 32x18 async PBO capture every 12 frames on static HDR10 streams).
        // Never stack 33-slice 3D-LUT bake + PBO capture on the same Mali-G31 frame: defer 1 frame if LUT baked!
        if (shouldKickProbe) {
            if (didBakeLutThisFrame) {
                probeDeferPending = true
            } else {
                probeDeferPending = false
                enqueueAsyncPeakProbe(
                    useExtYuv = videoHandles.isExtYuv,
                    swapChroma = settings.swapUvChroma,
                    scaleU = scaleU,
                    scaleV = scaleV
                )
            }
        }

        // Stamp SurfaceFlinger with ExoPlayer's VSync-aligned release timestamp (-4ms centering bias so the
        // timestamp lands cleanly inside the target VSync bucket instead of straddling the +1.5ms cutoff edge!).
        if (newFrameLatched && latchedReleaseNs > 0L) {
            val targetPresentNs = latchedReleaseNs - 4_000_000L
            val nowAfterDrawNs = System.nanoTime()
            if (targetPresentNs in (nowAfterDrawNs + 1_000_000L)..(nowAfterDrawNs + 120_000_000L)) {
                runCatching {
                    val eglDisplay = EGL14.eglGetCurrentDisplay()
                    val eglSurface = EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
                    if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, targetPresentNs)
                    }
                }
            }
        }

        // Only request another draw if another real frame queued into SurfaceTexture while drawing this one.
        if (pendingFrames.get() > 0) {
            requestGlRender()
        }
    }

    private fun drawVideoQuad() {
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
    }

    private fun tryReadCompletedPeakPbo() {
        val readSlot = 1 - probeWriteSlot
        if (!probePboHasData[readSlot] || probePboIds[readSlot] == 0) return
        probePboHasData[readSlot] = false
        try {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, probePboIds[readSlot])
            val mapped = GLES30.glMapBufferRange(
                GLES30.GL_PIXEL_PACK_BUFFER,
                0,
                PROBE_BYTES,
                GLES30.GL_MAP_READ_BIT
            ) as? ByteBuffer ?: return
            try {
                probeHist.fill(0)
                var totalSamples = 0
                var activeSamples = 0
                var activeAvgPqSum = 0L
                // Skip 1-pixel border on all sides to ignore decoder stride padding (30x16 = 480 samples)
                for (y in 1 until PROBE_H - 1) {
                    val rowOff = y * PROBE_W * 4
                    for (x in 1 until PROBE_W - 1) {
                        val pxOff = rowOff + x * 4
                        val maxByte = mapped.get(pxOff).toInt() and 0xFF
                        val avgByte = mapped.get(pxOff + 1).toInt() and 0xFF
                        probeHist[maxByte]++
                        totalSamples++
                        if (maxByte > 3) {
                            activeSamples++
                            activeAvgPqSum += avgByte.toLong()
                        }
                    }
                }
                if (totalSamples > 0) {
                    // P99.5 peak bin ignores single-pixel hot artifacts while capturing real specular highlights
                    val p995Rank = ((totalSamples * 995) / 1000).coerceIn(1, totalSamples)
                    var acc = 0
                    var p995Bin = 0
                    for (bin in 0 until 256) {
                        acc += probeHist[bin]
                        if (acc >= p995Rank) {
                            p995Bin = bin
                            break
                        }
                    }
                    val avgPqNorm = if (activeSamples > 16) {
                        (activeAvgPqSum.toFloat() / activeSamples.toFloat()) / 255f
                    } else {
                        0f
                    }
                    val avgBin = (avgPqNorm * 255f).toInt().coerceIn(0, 255)
                    probeMeasuredPeakNits = PQ_8BIT_TO_NITS_LUT[p995Bin]
                    probeMeasuredAvgNits = PQ_8BIT_TO_NITS_LUT[avgBin].coerceIn(2f, 1000f)
                    if (probePrevAvgPq >= 0f && abs(avgPqNorm - probePrevAvgPq) > 0.08f) {
                        probeSceneCutPending = true
                    }
                    probePrevAvgPq = avgPqNorm
                }
            } finally {
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
            }
        } catch (_: Throwable) {
            // Silently ignore PBO map failure on non-compliant drivers and keep static HDR10 metadata
        } finally {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        }
    }

    private fun enqueueAsyncPeakProbe(
        useExtYuv: Boolean,
        swapChroma: Boolean,
        scaleU: Float,
        scaleV: Float
    ) {
        val probeHandles = if (useExtYuv) {
            probeExtYuvProgram ?: probeOesProgram
        } else {
            probeOesProgram ?: probeExtYuvProgram
        } ?: return
        val writePbo = probePboIds[probeWriteSlot]
        if (!probeReady || probeFboId == 0 || writePbo == 0) return

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFboId)
        GLES30.glViewport(0, 0, PROBE_W, PROBE_H)
        GLES30.glUseProgram(probeHandles.programId)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES30.glUniform1i(probeHandles.uFrameTexLoc, 0)
        GLES30.glUniformMatrix4fv(probeHandles.uTexMatrixLoc, 1, false, texMatrix, 0)
        GLES30.glUniform2f(probeHandles.uScaleLoc, 1f, 1f)
        GLES30.glUniform1i(probeHandles.uSwapChromaLoc, if (swapChroma) 1 else 0)
        GLES30.glUniform2f(
            probeHandles.uProbeStepLoc,
            scaleU * (0.25f / PROBE_W.toFloat()),
            scaleV * (0.25f / PROBE_H.toFloat())
        )

        drawVideoQuad()

        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, writePbo)
        GLES30.glReadPixels(
            0,
            0,
            PROBE_W,
            PROBE_H,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            0
        )
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewWidth, viewHeight)

        probePboHasData[probeWriteSlot] = true
        probeWriteSlot = 1 - probeWriteSlot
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
        sceneAvgNits: Float,
        targetPeakNits: Float,
        brightnessBoost: Float,
        tonemapCurveOrdinal: Int,
        outputHdr10: Int,
        saturation: Float,
        contrast: Float,
        isAmlogicSoC: Boolean,
        isHighFpsAmlogic: Boolean
    ): Boolean {
        val bakeHandles = bakeProgram ?: return false
        if (!bakeFboReady) return false

        val nlOff = rpuMeta.nonlinearOffset
        val structuralChanged = lutNeedsBake ||
            bakedPipelineMode != pipelineMode ||
            bakedLutRef !== rpuMeta.lutRgbInterleaved ||
            bakedMmrRef !== rpuMeta.mmrPackedRow ||
            !mat3AlmostEquals(bakedNonlinearRef, rpuMeta.nonlinearColMajor) ||
            !mat3AlmostEquals(bakedLinearRef, rpuMeta.linearColMajor) ||
            abs(bakedOffset0 - nlOff[0]) > 1e-4f ||
            abs(bakedOffset1 - nlOff[1]) > 1e-4f ||
            abs(bakedOffset2 - nlOff[2]) > 1e-4f ||
            abs(targetPeakNits - bakedTargetNits) >= 1.0f ||
            abs(brightnessBoost - bakedBrightnessBoost) >= 0.005f ||
            bakedTonemapCurve != tonemapCurveOrdinal ||
            bakedOutputHdr10 != outputHdr10 ||
            abs(saturation - bakedSaturation) >= 0.005f ||
            abs(contrast - bakedContrast) >= 0.005f

        val peakThreshold = when {
            isHighFpsAmlogic -> max(24.0f, bakedPeakNits * 0.04f)
            isAmlogicSoC -> max(20.0f, bakedPeakNits * 0.03f)
            else -> max(12.0f, bakedPeakNits * 0.02f)
        }
        val avgThreshold = when {
            isAmlogicSoC -> max(6.0f, bakedAvgNits * 0.14f)
            else -> max(3.5f, bakedAvgNits * 0.10f)
        }
        val peakDelta = abs(sourcePeakNits - bakedPeakNits)
        val avgDelta = abs(sceneAvgNits - bakedAvgNits)
        val largeLuminanceJump = bakedPeakNits <= 0f ||
            peakDelta >= max(80.0f, bakedPeakNits * 0.25f) ||
            (outputHdr10 == 0 && avgDelta >= max(20.0f, bakedAvgNits * 0.40f))
        val gradualLuminanceChanged = (peakDelta >= peakThreshold ||
            (outputHdr10 == 0 && avgDelta >= avgThreshold)) &&
            framesSinceLastDynamicBake >= MIN_DYNAMIC_BAKE_INTERVAL_FRAMES

        // Case 1: First frame, RPU structural change, or user setting edit -> synchronous full 33-slice bake
        // into the active LUT slot so Frame 1 and interactive slider changes take effect immediately.
        if (structuralChanged || bakedPeakNits <= 0f || !doubleBufferedLutReady) {
            if (!structuralChanged && !largeLuminanceJump && !gradualLuminanceChanged) {
                return false
            }
            incrementalBakeActive = false
            bakeLutSliceRange(
                bakeHandles = bakeHandles,
                targetTexId = bakedLutTexIds[activeLutSlot],
                startSlice = 0,
                endSliceExclusive = LUT3D_C_DIM,
                pipelineMode = pipelineMode,
                useLut = useLut,
                rpuMeta = rpuMeta,
                sourcePeakNits = sourcePeakNits,
                sceneAvgNits = sceneAvgNits,
                targetPeakNits = targetPeakNits,
                brightnessBoost = brightnessBoost,
                tonemapCurveOrdinal = tonemapCurveOrdinal,
                outputHdr10 = outputHdr10,
                saturation = saturation,
                contrast = contrast
            )
            recordBakedState(
                pipelineMode = pipelineMode,
                rpuMeta = rpuMeta,
                sourcePeakNits = sourcePeakNits,
                sceneAvgNits = sceneAvgNits,
                targetPeakNits = targetPeakNits,
                brightnessBoost = brightnessBoost,
                tonemapCurveOrdinal = tonemapCurveOrdinal,
                outputHdr10 = outputHdr10,
                saturation = saturation,
                contrast = contrast
            )
            return true
        }

        // Case 2: Dynamic luminance shift during playback -> incremental double-buffered bake into the
        // inactive 3D LUT texture (6 slices/frame for gradual drift ~2ms/frame; 11 slices/frame on scene cuts
        // ~4ms/frame) so Mali-G31 never suffers a 15-23ms single-frame stall!
        if (!incrementalBakeActive) {
            if (!largeLuminanceJump && !gradualLuminanceChanged) return false
            incrementalBakeSlot = 1 - activeLutSlot
            incrementalBakeNextSlice = 0
            incrementalBakeSlicesPerFrame = if (largeLuminanceJump) 11 else 6
            incPipelineMode = pipelineMode
            incUseLut = useLut
            incRpuMeta = rpuMeta
            incSourcePeakNits = sourcePeakNits
            incSceneAvgNits = sceneAvgNits
            incTargetPeakNits = targetPeakNits
            incBrightnessBoost = brightnessBoost
            incTonemapCurve = tonemapCurveOrdinal
            incOutputHdr10 = outputHdr10
            incSaturation = saturation
            incContrast = contrast
            incrementalBakeActive = true
        }

        val snapRpu = incRpuMeta ?: rpuMeta
        val startSlice = incrementalBakeNextSlice
        val endSlice = minOf(LUT3D_C_DIM, startSlice + incrementalBakeSlicesPerFrame)
        bakeLutSliceRange(
            bakeHandles = bakeHandles,
            targetTexId = bakedLutTexIds[incrementalBakeSlot],
            startSlice = startSlice,
            endSliceExclusive = endSlice,
            pipelineMode = incPipelineMode,
            useLut = incUseLut,
            rpuMeta = snapRpu,
            sourcePeakNits = incSourcePeakNits,
            sceneAvgNits = incSceneAvgNits,
            targetPeakNits = incTargetPeakNits,
            brightnessBoost = incBrightnessBoost,
            tonemapCurveOrdinal = incTonemapCurve,
            outputHdr10 = incOutputHdr10,
            saturation = incSaturation,
            contrast = incContrast
        )
        incrementalBakeNextSlice = endSlice
        if (incrementalBakeNextSlice >= LUT3D_C_DIM) {
            activeLutSlot = incrementalBakeSlot
            incrementalBakeActive = false
            recordBakedState(
                pipelineMode = incPipelineMode,
                rpuMeta = snapRpu,
                sourcePeakNits = incSourcePeakNits,
                sceneAvgNits = incSceneAvgNits,
                targetPeakNits = incTargetPeakNits,
                brightnessBoost = incBrightnessBoost,
                tonemapCurveOrdinal = incTonemapCurve,
                outputHdr10 = incOutputHdr10,
                saturation = incSaturation,
                contrast = incContrast
            )
        }
        return true
    }

    private fun bakeLutSliceRange(
        bakeHandles: BakeShaderHandles,
        targetTexId: Int,
        startSlice: Int,
        endSliceExclusive: Int,
        pipelineMode: Int,
        useLut: Int,
        rpuMeta: DoviFrameMetadata,
        sourcePeakNits: Float,
        sceneAvgNits: Float,
        targetPeakNits: Float,
        brightnessBoost: Float,
        tonemapCurveOrdinal: Int,
        outputHdr10: Int,
        saturation: Float,
        contrast: Float
    ) {
        val nlOff = rpuMeta.nonlinearOffset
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
        GLES30.glUniform1f(bakeHandles.uSourceMaxNitsLoc, sourcePeakNits)
        GLES30.glUniform1f(bakeHandles.uSceneAvgNitsLoc, sceneAvgNits)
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
        for (zSlice in startSlice until endSliceExclusive) {
            GLES30.glFramebufferTextureLayer(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                targetTexId,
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
    }

    private fun recordBakedState(
        pipelineMode: Int,
        rpuMeta: DoviFrameMetadata,
        sourcePeakNits: Float,
        sceneAvgNits: Float,
        targetPeakNits: Float,
        brightnessBoost: Float,
        tonemapCurveOrdinal: Int,
        outputHdr10: Int,
        saturation: Float,
        contrast: Float
    ) {
        val nlOff = rpuMeta.nonlinearOffset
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
        bakedAvgNits = sceneAvgNits
        bakedTargetNits = targetPeakNits
        bakedBrightnessBoost = brightnessBoost
        bakedTonemapCurve = tonemapCurveOrdinal
        bakedOutputHdr10 = outputHdr10
        bakedSaturation = saturation
        bakedContrast = contrast
        framesSinceLastDynamicBake = 0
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
        val oldVbos = intArrayOf(videoQuadVboId, bakeQuadVboId, probePboIds[0], probePboIds[1])
            .filter { it != 0 }.toIntArray()
        if (oldVbos.isNotEmpty()) {
            GLES30.glDeleteBuffers(oldVbos.size, oldVbos, 0)
            videoQuadVboId = 0
            bakeQuadVboId = 0
            probePboIds[0] = 0
            probePboIds[1] = 0
        }
        val oldTexs = intArrayOf(oesTexId, lutTexId, mmrTexId, bakedLutTexIds[0], bakedLutTexIds[1], probeTexId)
            .filter { it != 0 }.toIntArray()
        if (oldTexs.isNotEmpty()) {
            GLES30.glDeleteTextures(oldTexs.size, oldTexs, 0)
            oesTexId = 0
            lutTexId = 0
            mmrTexId = 0
            bakedLutTexIds[0] = 0
            bakedLutTexIds[1] = 0
            probeTexId = 0
        }
        val oldFbos = intArrayOf(bakeFboId, probeFboId).filter { it != 0 }.toIntArray()
        if (oldFbos.isNotEmpty()) {
            GLES30.glDeleteFramebuffers(oldFbos.size, oldFbos, 0)
            bakeFboId = 0
            probeFboId = 0
            bakeFboReady = false
            doubleBufferedLutReady = false
            incrementalBakeActive = false
            probeReady = false
        }

        val vboIds = IntArray(4)
        GLES30.glGenBuffers(4, vboIds, 0)
        videoQuadVboId = vboIds[0]
        bakeQuadVboId = vboIds[1]
        probePboIds[0] = vboIds[2]
        probePboIds[1] = vboIds[3]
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

        for (i in 0..1) {
            if (probePboIds[i] != 0) {
                GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, probePboIds[i])
                GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, PROBE_BYTES, null, GLES30.GL_STREAM_READ)
            }
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)

        val texIds = IntArray(6)
        GLES30.glGenTextures(6, texIds, 0)
        oesTexId = texIds[0]
        lutTexId = texIds[1]
        mmrTexId = texIds[2]
        bakedLutTexIds[0] = texIds[3]
        bakedLutTexIds[1] = texIds[4]
        probeTexId = texIds[5]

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

        // Core GLES 3.0 native odd-sized 65x33x33 double-buffered GL_TEXTURE_3D LUTs:
        // Odd dimensions place neutral chroma (0.5 -> slice 16/32) AND 10-bit limited black (64/1024 -> 4/64)
        // dead-on exact grid nodes, eliminating neutral-grey color tint & black lift at zero per-frame cost!
        for (slot in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexIds[slot])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        }

        val fboIds = IntArray(2)
        GLES30.glGenFramebuffers(2, fboIds, 0)
        bakeFboId = fboIds[0]
        probeFboId = fboIds[1]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, bakeFboId)

        // Hardware-aware precision tiering:
        // - HDR10 10-bit output or non-Amlogic GPUs with FP16 FBO support: prefer GL_RGBA16F -> RGB10_A2 -> RGBA8
        // - Amlogic Mali-G31 SDR: prefer GL_RGB10_A2 (2x L2 cache hit rate, half bandwidth) -> FP16 -> RGBA8
        val preferHalfFloat = supportsHalfFloatFbo &&
            (isHdrSurfaceActiveProvider() || !sessionBridge.hardwareCaps.isAmlogicSoC)
        val formatCandidates = if (preferHalfFloat) {
            listOf(
                Triple(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT, "FP16"),
                Triple(GLES30.GL_RGB10_A2, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, "10bit"),
                Triple(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE, "8bit")
            )
        } else {
            buildList {
                add(Triple(GLES30.GL_RGB10_A2, GLES30.GL_UNSIGNED_INT_2_10_10_10_REV, "10bit"))
                if (supportsHalfFloatFbo) {
                    add(Triple(GLES30.GL_RGBA16F, GLES30.GL_HALF_FLOAT, "FP16"))
                }
                add(Triple(GLES30.GL_RGBA8, GLES30.GL_UNSIGNED_BYTE, "8bit"))
            }
        }
        var fboOk = false
        var doubleBufOk = false
        var chosenFormatTag = "10bit"
        for ((internalFmt, pixelType, tag) in formatCandidates) {
            while (GLES30.glGetError() != GLES30.GL_NO_ERROR) { /* clear stale error */ }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexIds[0])
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                internalFmt,
                LUT3D_Y_DIM,
                LUT3D_C_DIM,
                LUT3D_C_DIM,
                0,
                GLES30.GL_RGBA,
                pixelType,
                null
            )
            GLES30.glFramebufferTextureLayer(
                GLES30.GL_FRAMEBUFFER,
                GLES30.GL_COLOR_ATTACHMENT0,
                bakedLutTexIds[0],
                0,
                0
            )
            val err0 = GLES30.glGetError()
            val status0 = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
            if (err0 == GLES30.GL_NO_ERROR && status0 == GLES30.GL_FRAMEBUFFER_COMPLETE) {
                fboOk = true
                chosenFormatTag = tag
                // Allocate second LUT buffer for zero-stall incremental dynamic luminance baking
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, bakedLutTexIds[1])
                GLES30.glTexImage3D(
                    GLES30.GL_TEXTURE_3D,
                    0,
                    internalFmt,
                    LUT3D_Y_DIM,
                    LUT3D_C_DIM,
                    LUT3D_C_DIM,
                    0,
                    GLES30.GL_RGBA,
                    pixelType,
                    null
                )
                GLES30.glFramebufferTextureLayer(
                    GLES30.GL_FRAMEBUFFER,
                    GLES30.GL_COLOR_ATTACHMENT0,
                    bakedLutTexIds[1],
                    0,
                    0
                )
                val err1 = GLES30.glGetError()
                val status1 = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
                doubleBufOk = (err1 == GLES30.GL_NO_ERROR && status1 == GLES30.GL_FRAMEBUFFER_COMPLETE)
                break
            }
        }
        bakeFboReady = fboOk
        doubleBufferedLutReady = doubleBufOk
        activeLutSlot = 0
        incrementalBakeActive = false
        incrementalBakeNextSlice = 0
        activeLutFormatTag = chosenFormatTag
        sessionBridge.updateTelemetry { it.copy(glLutFormatTag = chosenFormatTag) }

        // Setup 64x36 RGBA8 offscreen FBO for async double-buffered PBO HDR10 dynamic peak detection
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, probeTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            PROBE_W,
            PROBE_H,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            null
        )
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, probeFboId)
        GLES30.glFramebufferTexture2D(
            GLES30.GL_FRAMEBUFFER,
            GLES30.GL_COLOR_ATTACHMENT0,
            GLES30.GL_TEXTURE_2D,
            probeTexId,
            0
        )
        probeReady = (GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) &&
            probePboIds[0] != 0 && probePboIds[1] != 0
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        lastUploadedLutRef = DoviColorMatrices.IDENTITY_LUT
        lastUploadedMmrRef = null
        lutNeedsBake = true
        hasValidFrame = false
        lastLatchedBufferTsNs = -1L
        latchedPtsUs = -1L
        cachedRpuMeta = null
        smoothedPeakNits = 0f
        smoothedAvgNits = 0f
        lastSmoothTimeNs = 0L
        probePboHasData[0] = false
        probePboHasData[1] = false
        probeWriteSlot = 0
        probeFrameCounter = 0
        probeMeasuredPeakNits = 0f
        probeMeasuredAvgNits = 0f
        probePrevAvgPq = -1f
        probeSceneCutPending = false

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
        private const val LUT3D_Y_DIM = 65
        private const val LUT3D_C_DIM = 33

        // Lightweight 32x18 (480 active multi-tap samples) staggered PBO probe:
        // Enqueue at frame%12==1, read retired PBO at frame%12==7 (~240ms later -> 0 Mali pipeline flush stall!)
        private const val PROBE_W = 32
        private const val PROBE_H = 18
        private const val PROBE_BYTES = PROBE_W * PROBE_H * 4
        private const val PROBE_INTERVAL_FRAMES = 12
        private const val PROBE_READ_PHASE = 7
        private const val MIN_DYNAMIC_BAKE_INTERVAL_FRAMES = 8

        private val PQ_8BIT_TO_NITS_LUT: FloatArray = FloatArray(256) { bin ->
            DoviColorMatrices.pqEotf(bin / 255f) * 10000f
        }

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
uniform float uSourceMaxNits;
uniform float uSceneAvgNits;
uniform float uTargetPeakNits;
uniform float uBrightnessBoost;
uniform float uSaturation;
uniform float uContrast;

const float LUT_SCALE = 1023.0 / 1024.0;
const float LUT_BIAS = 0.5 / 1024.0;

// Exact Oklab transform matrices (column-major GLSL; all BT2020_TO_OKLAB_LMS entries > 0, row sums = 1.0)
const mat3 BT2020_TO_OKLAB_LMS = mat3(
    0.6167557, 0.2651331, 0.1001027,
    0.3601984, 0.6358394, 0.2039065,
    0.0230458, 0.0990276, 0.6959908
);

const mat3 OKLAB_LMS_TO_BT2020 = mat3(
     2.1399070, -0.8847360, -0.0485738,
    -1.2463898,  2.1632311, -0.4545031,
     0.1064828, -0.2784951,  1.5030769
);

const mat3 OKLAB_LMS_TO_SRGB = mat3(
     4.0767417, -1.2684380, -0.0041961,
    -3.3077116,  2.6097574, -0.7034186,
     0.2309699, -0.3413194,  1.7076147
);

const mat3 OKLAB_LMS_CBRT_TO_LAB = mat3(
     0.21045426,  1.97799850,  0.02590404,
     0.79361779, -2.42859221,  0.78277177,
    -0.00407205,  0.45059371, -0.80867577
);

const mat3 OKLAB_LAB_TO_LMS_CBRT = mat3(
    1.0,         1.0,         1.0,
    0.39633778, -0.10556135, -0.08948418,
    0.21580376, -0.06385417, -1.29148555
);

float cbrtSafe(float x) {
    return (x > 1e-12) ? pow(x, 1.0 / 3.0) : 0.0;
}

vec3 bt2020ToOklab(vec3 rgb2020) {
    vec3 lms = BT2020_TO_OKLAB_LMS * max(rgb2020, vec3(0.0));
    vec3 lmsCbrt = vec3(cbrtSafe(lms.x), cbrtSafe(lms.y), cbrtSafe(lms.z));
    return OKLAB_LMS_CBRT_TO_LAB * lmsCbrt;
}

vec3 oklabToSrgb(vec3 lab) {
    vec3 c = OKLAB_LAB_TO_LMS_CBRT * lab;
    vec3 lms = c * c * c;
    return OKLAB_LMS_TO_SRGB * lms;
}

vec3 oklabToBt2020(vec3 lab) {
    vec3 c = OKLAB_LAB_TO_LMS_CBRT * lab;
    vec3 lms = c * c * c;
    return OKLAB_LMS_TO_BT2020 * lms;
}

// Björn Ottosson closed-form max saturation S = C/L for sRGB/BT.709 in Oklab (zero loops)
float computeSrgbMaxSaturation(float a, float b) {
    float k0, k1, k2, k3, k4;
    float wl, wm, ws;
    if (-1.88170328 * a - 0.80936493 * b > 1.0) {
        k0 = +1.19086277; k1 = +1.76576728; k2 = +0.59662641; k3 = +0.75515197; k4 = +0.56771245;
        wl = +4.07674166; wm = -3.30771159; ws = +0.23096993;
    } else if (1.81444104 * a - 1.19445276 * b > 1.0) {
        k0 = +0.73956515; k1 = -0.45954404; k2 = +0.08285427; k3 = +0.12541070; k4 = +0.14503204;
        wl = -1.26843800; wm = +2.60975740; ws = -0.34131940;
    } else {
        k0 = +1.35733652; k1 = -0.00915799; k2 = -1.15130210; k3 = -0.50559606; k4 = +0.00692167;
        wl = -0.00419609; wm = -0.70341861; ws = +1.70761470;
    }
    float S = k0 + k1 * a + k2 * b + k3 * a * a + k4 * a * b;
    float kl = +0.39633778 * a + 0.21580376 * b;
    float km = -0.10556135 * a - 0.06385417 * b;
    float ks = -0.08948418 * a - 1.29148555 * b;
    float l_ = 1.0 + S * kl;
    float m_ = 1.0 + S * km;
    float s_ = 1.0 + S * ks;
    float l = l_ * l_ * l_;
    float m = m_ * m_ * m_;
    float s = s_ * s_ * s_;
    float l1 = 3.0 * kl * l_ * l_;
    float m1 = 3.0 * km * m_ * m_;
    float s1 = 3.0 * ks * s_ * s_;
    float l2 = 6.0 * kl * kl * l_;
    float m2 = 6.0 * km * km * m_;
    float s2 = 6.0 * ks * ks * s_;
    float f  = wl * l  + wm * m  + ws * s;
    float f1 = wl * l1 + wm * m1 + ws * s1;
    float f2 = wl * l2 + wm * m2 + ws * s2;
    float den = f1 * f1 - 0.5 * f * f2;
    if (abs(den) > 1e-7) {
        S -= f * f1 / den;
    }
    return max(S, 1e-4);
}

vec2 findSrgbCusp(float a, float b) {
    float sCusp = computeSrgbMaxSaturation(a, b);
    vec3 rgbAtMax = oklabToSrgb(vec3(1.0, sCusp * a, sCusp * b));
    float maxCh = max(max(rgbAtMax.r, rgbAtMax.g), max(rgbAtMax.b, 1e-5));
    float lc = cbrtSafe(1.0 / maxCh);
    return vec2(lc, lc * sCusp);
}

float findSrgbGamutIntersection(float a, float b, float L1, float C1, float L0, float Lc, float Cc) {
    float t;
    if (((L1 - L0) * Cc - (Lc - L0) * C1) <= 0.0) {
        t = Cc * L0 / max(C1 * Lc + Cc * (L0 - L1), 1e-6);
    } else {
        t = Cc * (L0 - 1.0) / min(C1 * (Lc - 1.0) + Cc * (L0 - L1), -1e-6);
        float dL = L1 - L0;
        float dC = C1;
        float kl = +0.39633778 * a + 0.21580376 * b;
        float km = -0.10556135 * a - 0.06385417 * b;
        float ks = -0.08948418 * a - 1.29148555 * b;
        float l_dt = dL + dC * kl;
        float m_dt = dL + dC * km;
        float s_dt = dL + dC * ks;
        float L = L0 * (1.0 - t) + t * L1;
        float C = t * C1;
        float l_ = L + C * kl;
        float m_ = L + C * km;
        float s_ = L + C * ks;
        float l = l_ * l_ * l_;
        float m = m_ * m_ * m_;
        float s = s_ * s_ * s_;
        float ldt = 3.0 * l_dt * l_ * l_;
        float mdt = 3.0 * m_dt * m_ * m_;
        float sdt = 3.0 * s_dt * s_ * s_;
        float ldt2 = 6.0 * l_dt * l_dt * l_;
        float mdt2 = 6.0 * m_dt * m_dt * m_;
        float sdt2 = 6.0 * s_dt * s_dt * s_;

        float r  = +4.07674166 * l    - 3.30771159 * m    + 0.23096993 * s - 1.0;
        float r1 = +4.07674166 * ldt  - 3.30771159 * mdt  + 0.23096993 * sdt;
        float r2 = +4.07674166 * ldt2 - 3.30771159 * mdt2 + 0.23096993 * sdt2;
        float dr = r1 * r1 - 0.5 * r * r2;
        float ur = (abs(dr) > 1e-7) ? (r1 / dr) : -1.0;
        float tr = (ur >= 0.0) ? (-r * ur) : 1e6;

        float g  = -1.26843800 * l    + 2.60975740 * m    - 0.34131940 * s - 1.0;
        float g1 = -1.26843800 * ldt  + 2.60975740 * mdt  - 0.34131940 * sdt;
        float g2 = -1.26843800 * ldt2 + 2.60975740 * mdt2 - 0.34131940 * sdt2;
        float dg = g1 * g1 - 0.5 * g * g2;
        float ug = (abs(dg) > 1e-7) ? (g1 / dg) : -1.0;
        float tg = (ug >= 0.0) ? (-g * ug) : 1e6;

        float bl = -0.00419609 * l    - 0.70341861 * m    + 1.70761470 * s - 1.0;
        float b1 = -0.00419609 * ldt  - 0.70341861 * mdt  + 1.70761470 * sdt;
        float b2 = -0.00419609 * ldt2 - 0.70341861 * mdt2 + 1.70761470 * sdt2;
        float db = b1 * b1 - 0.5 * bl * b2;
        float ub = (abs(db) > 1e-7) ? (b1 / db) : -1.0;
        float tb = (ub >= 0.0) ? (-bl * ub) : 1e6;

        float stepT = min(tr, min(tg, tb));
        if (stepT < 1e5) {
            t += stepT;
        }
    }
    return clamp(t, 1e-5, 100.0);
}

// Perceptual hue-preserving soft gamut mapping (BT.2020/Oklab -> BT.709 linear):
// - Inside 90% of BT.709 gamut (all skin tones & normal cinema colors): 100% untouched.
// - Outside 90% (wide-gamut DCI-P3 / BT.2020 colors): C-infinity tanh compression along an
//   adaptive cusp-aware Oklab projection ray -> exact 0.00 deg Oklab hue preservation, no blue->purple shift!
vec3 gamutMapOklabToBt709(vec3 lab) {
    float L = clamp(lab.x, 0.0, 1.0);
    float a = lab.y;
    float b = lab.z;
    float C = sqrt(a * a + b * b);
    if (C < 1e-5 || L <= 1e-5 || L >= 1.0 - 1e-5) {
        float g = L * L * L;
        return vec3(g);
    }
    float ca = a / C;
    float cb = b / C;
    vec2 cusp = findSrgbCusp(ca, cb);
    float L0 = mix(L, cusp.x, 0.45);
    float tBound = findSrgbGamutIntersection(ca, cb, L, C, L0, cusp.x, cusp.y);
    float ratio = 1.0 / tBound;
    const float knee = 0.90;
    if (ratio <= knee) {
        return clamp(oklabToSrgb(vec3(L, a, b)), 0.0, 1.0);
    }
    float ex = clamp((ratio - knee) / (1.0 - knee), 0.0, 10.0);
    float comp = knee + (1.0 - knee) * tanh(ex);
    float s = clamp(comp * tBound, 0.0, 1.0);
    float Lout = mix(L0, L, s);
    float Cout = s * C;
    return clamp(oklabToSrgb(vec3(Lout, Cout * ca, Cout * cb)), 0.0, 1.0);
}

// Black-and-white-pinned C1-continuous contrast S-curve pivoted at 18% linear gray (Oklab L = 0.565)
float applyOklabContrast(float L, float c) {
    if (abs(c - 1.0) <= 1e-4) return L;
    float x = clamp(L, 0.0, 1.0);
    const float p = 0.565;
    if (x <= 1e-6) return 0.0;
    if (x >= 1.0 - 1e-6) return 1.0;
    if (x <= p) {
        return p * pow(max(x / p, 1e-6), c);
    }
    return 1.0 - (1.0 - p) * pow(max((1.0 - x) / (1.0 - p), 1e-6), c);
}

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
    // Standard ITU-R BT.2100 / BT.2408 1000-nit HLG reference OOTF (gamma = 1.2):
    // Places 75% HLG diffuse white at exact 203.1 nits while maintaining deep, cinema-accurate shadows.
    float ys = max(dot(scene, vec3(0.2627, 0.6780, 0.0593)), 1e-6);
    float ootfGain = pow(ys, 0.2);
    return scene * (ootfGain * (1000.0 / 10000.0));
}

float bt2390EetfPq(float ePq, float srcMaxPq, float dstMaxPq) {
    if (srcMaxPq <= dstMaxPq + 0.002) return min(ePq, dstMaxPq);
    float e1 = clamp(ePq / srcMaxPq, 0.0, 1.0);
    float maxLum = clamp(dstMaxPq / srcMaxPq, 0.05, 1.0);
    // Soft-shoulder knee preserves highlight roll-off without midtone washout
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
    float target = max(uTargetPeakNits, 100.0);
    // Exact 1:1 passthrough whenever content peak already fits inside target display peak
    if (effectiveSrcMax <= target + 1.0) {
        return min(valNits, target);
    }
    if (uTonemapCurve == 0) {
        float eIn = pqScalarOetf(valNits / 10000.0);
        float srcMaxPq = pqScalarOetf(clamp(effectiveSrcMax, 100.0, 10000.0) / 10000.0);
        float dstMaxPq = pqScalarOetf(clamp(target, 100.0, 4000.0) / 10000.0);
        float eOut = bt2390EetfPq(eIn, srcMaxPq, dstMaxPq);
        return pqScalarEotf(eOut) * 10000.0;
    } else if (uTonemapCurve == 1) {
        // Calibrated exposure bias (3.2) matches BT.2390 midtone brightness while keeping Hable's filmic shoulder
        const float bias = 3.2;
        float x = valNits / target;
        float rMax = max(effectiveSrcMax / target, 1.05);
        float whiteScale = 1.0 / max(hableCurve(rMax * bias), 1e-4);
        return min(hableCurve(x * bias) * whiteScale, 1.0) * target;
    } else if (uTonemapCurve == 2) {
        float rMax = max(effectiveSrcMax / target, 1.05);
        float x = valNits / target;
        float j = 0.72;
        if (x <= j) {
            return x * target;
        }
        float a = -j * j * (rMax - 1.0) / (j * j - 2.0 * j + rMax);
        float b = (j * j - 2.0 * j * rMax + rMax) / max(rMax - 1.0, 1e-4);
        return min(((b * b + 2.0 * b * j + j * j) / max(b - a, 1e-4)) * ((x + a) / (x + b)), 1.0) * target;
    } else {
        // Contrast-calibrated normalized Reinhard (maps 0 -> 0 and effectiveSrcMax -> target exactly, zero clipping!)
        float x = valNits / target;
        float rMax = max(effectiveSrcMax / target, 1.05);
        float whiteNorm = rMax / (rMax + 1.0);
        return min((x / (x + 1.0)) / max(whiteNorm, 1e-4), 1.0) * target;
    }
}

vec3 applyDynamicTonemap(vec3 rgbBt2020Linear) {
    vec3 rawNits = max(rgbBt2020Linear * 10000.0, vec3(0.0));
    float lumaIn = dot(rawNits, vec3(0.2627, 0.6780, 0.0593));

    // Scene-APL-adaptive exposure for SDR living-room viewing (decoupled from display gamma):
    // - Near-black (< 1.5 nits): protected by blackGuard so compression noise/macroblocks are never lifted
    // - Dark scenes (low uSceneAvgNits): gentle midtone lift keeps indoor/night faces clear
    // - Bright scenes (high uSceneAvgNits): settles near 1.0x to keep daylight crisp & punchy
    // - Highlights (> 180 nits): tapers cleanly to exact 1.00x
    float exposureMul;
    if (uOutputHdr10 == 1) {
        exposureMul = uBrightnessBoost;
    } else {
        float avgClamped = clamp(uSceneAvgNits, 4.0, 160.0);
        float darkSceneFactor = 1.0 - smoothstep(12.0, 65.0, avgClamped);
        float blackGuard = smoothstep(0.3, 4.0, lumaIn);
        float shadowBand = blackGuard / (1.0 + lumaIn / 26.0);
        float highlightTaper = smoothstep(70.0, 180.0, lumaIn);
        float midGain = mix(1.0, 1.04 + 0.10 * darkSceneFactor, blackGuard * (1.0 - highlightTaper));
        float shadowLift = (0.06 + 0.14 * darkSceneFactor) * shadowBand * (1.0 - highlightTaper);
        exposureMul = (midGain + shadowLift) * uBrightnessBoost;
    }

    vec3 nits = rawNits * exposureMul;
    float lumaScaled = max(dot(nits, vec3(0.2627, 0.6780, 0.0593)), 1e-4);
    float peakIn = max(max(nits.r, nits.g), max(nits.b, 1e-4));
    float target = max(uTargetPeakNits, 100.0);
    float effectiveSrcMax = uSourceMaxNits * uBrightnessBoost;

    float mappedLuma = evalTonemapScalar(lumaScaled, effectiveSrcMax);
    float mappedPeak = evalTonemapScalar(peakIn, effectiveSrcMax);
    float lumaGain = mappedLuma / lumaScaled;
    float peakGain = mappedPeak / peakIn;

    vec3 mappedNits;
    if (uOutputHdr10 == 1) {
        mappedNits = nits * peakGain;
    } else {
        // Hybrid Luminance + MaxRGB mapping preserves vivid cyan/azure/gold HDR highlights
        // while strictly bounding peak channel at uTargetPeakNits (no hard white clipping).
        float peakBlend = smoothstep(0.35 * target, 0.90 * target, peakIn);
        float hybridGain = mix(mix(peakGain, lumaGain, 0.28), peakGain, peakBlend);
        float safeMaxGain = target / peakIn;
        mappedNits = nits * min(hybridGain, safeMaxGain);
    }

    // Perceptual highlight roll-off desaturation factor: active ONLY when highlights are actually compressed
    float compFactor = clamp((effectiveSrcMax - target) / target, 0.0, 1.0);
    float mappedMax = max(max(mappedNits.r, mappedNits.g), mappedNits.b);
    float hiDesat = smoothstep(0.86 * target, target, mappedMax) * 0.14 * compFactor;

    if (uOutputHdr10 == 1) {
        // Bit-exact HDR10 PQ passthrough when no highlight compression or contrast/saturation edit is active
        if (hiDesat <= 1e-4 && abs(uContrast - 1.0) <= 1e-4 && abs(uSaturation - 1.0) <= 1e-4) {
            return pqOetf(clamp(mappedNits / 10000.0, 0.0, 1.0));
        }
        vec3 hdrNorm2020 = clamp(mappedNits / target, 0.0, 1.0);
        vec3 lab = bt2020ToOklab(hdrNorm2020);
        lab.x = applyOklabContrast(lab.x, uContrast);
        lab.yz *= max(uSaturation, 0.0) * (1.0 - hiDesat);
        vec3 adj2020 = clamp(oklabToBt2020(lab), 0.0, 1.0);
        return pqOetf(clamp(adj2020 * (target / 10000.0), 0.0, 1.0));
    } else {
        vec3 sdrLinear2020 = clamp(mappedNits / target, 0.0, 1.0);
        vec3 lab = bt2020ToOklab(sdrLinear2020);
        lab.x = applyOklabContrast(lab.x, uContrast);
        lab.yz *= max(uSaturation, 0.0) * (1.0 - hiDesat);
        vec3 sdrLinear709 = gamutMapOklabToBt709(lab);

        // Pure Display Inverse-EOTF (BT.1886 / gamma 2.22, strictly decoupled from uBrightnessBoost)
        const float gammaExp = 1.0 / 2.22;
        vec3 safeSdr = max(clamp(sdrLinear709, 0.0, 1.0), vec3(1e-7));
        return pow(safeSdr, vec3(gammaExp)) * step(vec3(1e-6), sdrLinear709);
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
        float(pix.x) * (1.0 / 64.0),
        float(pix.y) * (1.0 / 32.0),
        float(uSliceZ) * (1.0 / 32.0)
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
uniform highp vec2 uDitherOffset;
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
    highp vec3 ch = clamp((uSwapChroma == 1) ? vec3(rawYuv.r, rawYuv.b, rawYuv.g) : rawYuv, 0.0, 1.0);
    highp vec3 uvw = ch * vec3(64.0 / 65.0, 32.0 / 33.0, 32.0 / 33.0)
                     + vec3(0.5 / 65.0, 0.5 / 33.0, 0.5 / 33.0);
    mediump vec3 rgb = texture(uBakedLutTex, uvw).rgb;
    highp float ign = fract(52.9829189 * fract(dot(gl_FragCoord.xy + uDitherOffset, vec2(0.06711056, 0.00583715))));
    highp float tpdf = (ign < 0.5)
        ? (sqrt(max(2.0 * ign, 0.0)) - 1.0)
        : (1.0 - sqrt(max(2.0 - 2.0 * ign, 0.0)));
    mediump float dither = tpdf * uDitherScale;
    mediump vec3 ditherMask = step(vec3(0.0005), rgb);
    return clamp(rgb + dither * ditherMask, 0.0, 1.0);
}
"""

        private const val PROBE_FRAGMENT_SHADER_EXT_YUV = """#version 300 es
#extension GL_EXT_YUV_target : require
precision mediump float;

in highp vec2 vTexCoord;
layout(location = 0) out mediump vec4 fragColor;
uniform __samplerExternal2DY2YEXT uFrameTex;
uniform int uSwapChroma;
uniform highp vec2 uProbeStep;

mediump vec2 samplePqPeakAndLuma(highp vec2 uv) {
    mediump vec3 raw = texture(uFrameTex, uv).rgb;
    mediump vec3 yuv = (uSwapChroma == 1) ? vec3(raw.r, raw.b, raw.g) : raw;
    mediump float y = clamp((yuv.r - 64.0 / 1023.0) * (1023.0 / 876.0), 0.0, 1.0);
    mediump float cb = (yuv.g - 0.5) * (1023.0 / 896.0);
    mediump float cr = (yuv.b - 0.5) * (1023.0 / 896.0);
    mediump float r = y + 1.4746 * cr;
    mediump float g = y - 0.164553 * cb - 0.571353 * cr;
    mediump float b = y + 1.8814 * cb;
    mediump float mx = clamp(max(r, max(g, b)), 0.0, 1.0);
    return vec2(mx, y);
}

void main() {
    mediump vec2 s0 = samplePqPeakAndLuma(vTexCoord + vec2(-uProbeStep.x, -uProbeStep.y));
    mediump vec2 s1 = samplePqPeakAndLuma(vTexCoord + vec2( uProbeStep.x, -uProbeStep.y));
    mediump vec2 s2 = samplePqPeakAndLuma(vTexCoord + vec2(-uProbeStep.x,  uProbeStep.y));
    mediump vec2 s3 = samplePqPeakAndLuma(vTexCoord + vec2( uProbeStep.x,  uProbeStep.y));
    mediump float maxPq = max(max(s0.x, s1.x), max(s2.x, s3.x));
    mediump float avgPq = 0.25 * (s0.y + s1.y + s2.y + s3.y);
    fragColor = vec4(maxPq, avgPq, 0.0, 1.0);
}
"""

        private const val PROBE_FRAGMENT_SHADER_OES_FALLBACK = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;

in highp vec2 vTexCoord;
layout(location = 0) out mediump vec4 fragColor;
uniform samplerExternalOES uFrameTex;
uniform int uSwapChroma;
uniform highp vec2 uProbeStep;

mediump vec2 samplePqPeakAndLuma(highp vec2 uv) {
    mediump vec3 rgb = clamp(texture(uFrameTex, uv).rgb, 0.0, 1.0);
    mediump float mx = max(rgb.r, max(rgb.g, rgb.b));
    mediump float luma = dot(rgb, vec3(0.2627, 0.6780, 0.0593));
    return vec2(mx, luma);
}

void main() {
    mediump vec2 s0 = samplePqPeakAndLuma(vTexCoord + vec2(-uProbeStep.x, -uProbeStep.y));
    mediump vec2 s1 = samplePqPeakAndLuma(vTexCoord + vec2( uProbeStep.x, -uProbeStep.y));
    mediump vec2 s2 = samplePqPeakAndLuma(vTexCoord + vec2(-uProbeStep.x,  uProbeStep.y));
    mediump vec2 s3 = samplePqPeakAndLuma(vTexCoord + vec2( uProbeStep.x,  uProbeStep.y));
    mediump float maxPq = max(max(s0.x, s1.x), max(s2.x, s3.x));
    mediump float avgPq = 0.25 * (s0.y + s1.y + s2.y + s3.y);
    fragColor = vec4(maxPq, avgPq, 0.0, 1.0);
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
