package com.onetv.core.player.dv

import androidx.compose.runtime.Immutable
import com.onetv.model.DynamicRangeType
import com.onetv.model.PlayerSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs

@Immutable
data class ActiveDvTelemetry(
    val streamDetectedRange: DynamicRangeType = DynamicRangeType.SDR,
    val detectedDvProfile: Int? = null,
    val detectedDvCompatId: Int? = null,
    val activeStrategy: DvPipelineStrategy = DvPipelineStrategy.STANDARD_PASSTHROUGH,
    val parsedRpuFrames: Long = 0L,
    val currentSceneMaxNits: Float = 0f,
    val currentSceneAvgNits: Float = 0f,
    val hdr10MaxCllNits: Float = 0f,
    val hdr10MaxFallNits: Float = 0f,
    val hdr10MasteringMaxNits: Float = 0f,
    val displayRefreshRateHz: Float = 0f,
    val displaySameResModeCount: Int = 1,
    val glExtYuvTargetActive: Boolean = false,
    val gl10BitHdrSurfaceActive: Boolean = false,
    val glLutFormatTag: String = "RGB10_A2",
    val glCasActiveTag: String = "",
    val hdr10DynamicPeakActive: Boolean = false,
    val rustNativeCoreActive: Boolean = NativeDoviBridge.isNativeAvailable,
    val videoMimeIn: String = "",
    val videoMimeOut: String = "",
    val decoderName: String = "",
    val audioDecoderName: String = "",
    val audioOutputSummary: String = ""
)

/**
 * Thread-safe bridge connecting the Media3 Extractor thread (reading up to 90s ahead),
 * the OpenGL Renderer thread (consuming exact PTS-matched RPU LUTs & matrices), and the Compose OSD UI.
 */
class DoviSessionBridge(
    @Volatile var hardwareCaps: HardwareCapabilities,
    @Volatile var playerSettings: PlayerSettings
) {
    @Volatile
    var mediaHintDynamicRange: DynamicRangeType = DynamicRangeType.SDR

    @Volatile
    var mediaHintDvProfile: Int? = null

    @Volatile
    var mediaHintFrameRate: Float = 0f

    @Volatile
    var hdr10StaticMeta: Hdr10StaticMetadata? = null

    private val _telemetry = MutableStateFlow(ActiveDvTelemetry())
    val telemetry: StateFlow<ActiveDvTelemetry> = _telemetry.asStateFlow()

    // 8,192-slot ring buffer (~341 seconds at 24fps, ~136 seconds at 60fps).
    // Prevents ExoPlayer's 50s–90s read-ahead buffer from ever overwriting the currently displayed frame's RPU!
    private val ringCapacity = 8192
    private val ringBuffer = arrayOfNulls<DoviFrameMetadata>(ringCapacity)
    private var ringWriteIdx = 0
    private var ringPopulatedCount = 0
    private var lastReadCursor = -1
    private val ringLock = Any()

    fun resetForNewMedia(hintRange: DynamicRangeType, hintDvProfile: Int?, hintFrameRate: Float = 0f) {
        mediaHintDynamicRange = hintRange
        mediaHintDvProfile = hintDvProfile
        mediaHintFrameRate = hintFrameRate
        hdr10StaticMeta = null
        synchronized(ringLock) {
            ringBuffer.fill(null)
            ringWriteIdx = 0
            ringPopulatedCount = 0
            lastReadCursor = -1
        }
        val initialStrategy = DeviceCapabilitiesDetector.selectStrategy(
            dynamicRange = hintRange,
            dvProfile = hintDvProfile,
            caps = hardwareCaps,
            settings = playerSettings,
            frameRate = hintFrameRate
        )
        val prev = _telemetry.value
        _telemetry.value = ActiveDvTelemetry(
            streamDetectedRange = hintRange,
            detectedDvProfile = hintDvProfile,
            activeStrategy = initialStrategy,
            displayRefreshRateHz = prev.displayRefreshRateHz,
            displaySameResModeCount = prev.displaySameResModeCount
        )
    }

    fun onExtractorSeek() {
        clearRingBuffer()
    }

    fun clearRingBuffer() {
        synchronized(ringLock) {
            ringBuffer.fill(null)
            ringWriteIdx = 0
            ringPopulatedCount = 0
            lastReadCursor = -1
        }
    }

    @Volatile
    private var lastDisplayedLumReportMs: Long = 0L

    fun reportDisplayedSceneLuminance(
        maxNits: Float,
        avgNits: Float,
        fromGpuPeakDetector: Boolean = false
    ) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastDisplayedLumReportMs < 500L) return
        lastDisplayedLumReportMs = now
        val cur = _telemetry.value
        if (abs(cur.currentSceneMaxNits - maxNits) >= 1f ||
            abs(cur.currentSceneAvgNits - avgNits) >= 1f ||
            cur.hdr10DynamicPeakActive != fromGpuPeakDetector
        ) {
            updateTelemetry {
                it.copy(
                    currentSceneMaxNits = maxNits,
                    currentSceneAvgNits = avgNits,
                    hdr10DynamicPeakActive = fromGpuPeakDetector
                )
            }
        }
    }

    fun updateHdr10StaticMetadata(meta: Hdr10StaticMetadata?) {
        if (meta == null || !meta.hasValidData) return
        val merged = hdr10StaticMeta?.mergeWith(meta) ?: meta
        hdr10StaticMeta = merged
        updateTelemetry { cur ->
            cur.copy(
                hdr10MaxCllNits = merged.maxCllNits,
                hdr10MaxFallNits = merged.maxFallNits,
                hdr10MasteringMaxNits = merged.maxMasteringNits
            )
        }
    }

    fun updateTelemetry(transform: (ActiveDvTelemetry) -> ActiveDvTelemetry) {
        _telemetry.update(transform)
    }

    fun pushFrameMetadata(metadata: DoviFrameMetadata, totalParsedCount: Long) {
        synchronized(ringLock) {
            ringBuffer[ringWriteIdx] = metadata
            ringWriteIdx = (ringWriteIdx + 1) and (ringCapacity - 1)
            if (ringPopulatedCount < ringCapacity) ringPopulatedCount++
        }
        if ((metadata.l6MaxMasteringNits > 0f || metadata.l6MaxCllNits > 0f) &&
            (hdr10StaticMeta == null || hdr10StaticMeta?.maxCllNits == 0f)
        ) {
            updateHdr10StaticMetadata(
                Hdr10StaticMetadata(
                    maxMasteringNits = metadata.l6MaxMasteringNits,
                    maxCllNits = metadata.l6MaxCllNits,
                    maxFallNits = metadata.l6MaxFallNits
                )
            )
        }
        if (totalParsedCount == 1L || totalParsedCount % 48L == 0L) {
            updateTelemetry { cur ->
                cur.copy(
                    parsedRpuFrames = totalParsedCount,
                    currentSceneMaxNits = if (cur.currentSceneMaxNits <= 0f) metadata.effectiveMaxNits else cur.currentSceneMaxNits,
                    currentSceneAvgNits = if (cur.currentSceneAvgNits <= 0f) metadata.effectiveAvgNits else cur.currentSceneAvgNits
                )
            }
        }
    }

    /**
     * Retrieves the exact RPU metadata matching [presentationTimeUs] (within 120ms),
     * or the nearest preceding frame (`entry.ptsUs <= presentationTimeUs`) — NEVER jumping 50s into the future!
     * Uses an O(1) sliding read cursor around the previously matched slot during normal playback.
     */
    fun findMetadataForPts(presentationTimeUs: Long): DoviFrameMetadata? {
        synchronized(ringLock) {
            if (ringPopulatedCount == 0) return null

            // O(1) Fast Path: probe a small sliding window [-4..+18] around the last matched slot!
            if (lastReadCursor >= 0) {
                var fastBest: DoviFrameMetadata? = null
                var fastBestIdx = -1
                var fastBestDelta = Long.MAX_VALUE
                for (offset in -4..18) {
                    val slot = (lastReadCursor + offset) and (ringCapacity - 1)
                    val entry = ringBuffer[slot] ?: continue
                    val delta = abs(entry.ptsUs - presentationTimeUs)
                    if (delta < fastBestDelta) {
                        fastBestDelta = delta
                        fastBest = entry
                        fastBestIdx = slot
                        if (delta == 0L) {
                            lastReadCursor = slot
                            return entry
                        }
                    }
                }
                if (fastBest != null && fastBestDelta <= 45_000L) {
                    lastReadCursor = fastBestIdx
                    return fastBest
                }
            }

            var bestMatch: DoviFrameMetadata? = null
            var bestMatchIdx = -1
            var bestDelta = Long.MAX_VALUE
            var closestPreceding: DoviFrameMetadata? = null
            var closestPrecedingIdx = -1
            var precedingDelta = Long.MAX_VALUE
            var earliest: DoviFrameMetadata? = null
            var earliestIdx = -1

            val limit = ringPopulatedCount
            var idx = (ringWriteIdx - 1) and (ringCapacity - 1)
            for (step in 0 until limit) {
                val slot = idx
                val entry = ringBuffer[slot]
                idx = (idx - 1) and (ringCapacity - 1)
                if (entry == null) continue

                if (earliest == null || entry.ptsUs < earliest.ptsUs) {
                    earliest = entry
                    earliestIdx = slot
                }
                val delta = abs(entry.ptsUs - presentationTimeUs)
                if (delta < bestDelta) {
                    bestDelta = delta
                    bestMatch = entry
                    bestMatchIdx = slot
                    if (delta == 0L) {
                        lastReadCursor = slot
                        return entry
                    }
                }
                if (entry.ptsUs <= presentationTimeUs) {
                    val backDelta = presentationTimeUs - entry.ptsUs
                    if (backDelta < precedingDelta) {
                        precedingDelta = backDelta
                        closestPreceding = entry
                        closestPrecedingIdx = slot
                    }
                    // Ring is pushed in decode/extractor order (~monotonic within 8 frames of B-frame reorder):
                    // once we are > 500ms behind presentationTimeUs and already have a < 60ms match, stop scanning!
                    if (backDelta > 500_000L && bestDelta <= 60_000L) {
                        lastReadCursor = bestMatchIdx
                        return bestMatch
                    }
                }
            }

            return when {
                bestMatch != null && bestDelta <= 120_000L -> {
                    lastReadCursor = bestMatchIdx
                    bestMatch
                }
                closestPreceding != null -> {
                    lastReadCursor = closestPrecedingIdx
                    closestPreceding
                }
                else -> {
                    lastReadCursor = earliestIdx
                    earliest
                }
            }
        }
    }
}
