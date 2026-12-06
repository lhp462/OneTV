package com.onetv.core.player

import android.app.Activity
import android.os.Build
import android.view.Display
import com.onetv.model.AutoFrameRateMode
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure value representation of an Android `Display.Mode` for unit-testable refresh-rate matching.
 */
data class DisplayModeCandidate(
    val modeId: Int,
    val physicalWidth: Int,
    val physicalHeight: Int,
    val refreshRate: Float
)

data class DisplayRefreshStatus(
    val activeRefreshRateHz: Float = 60f,
    val supportedSameResModeCount: Int = 1,
    val matchedMultiplier: Int = 0,
    val switchedByApp: Boolean = false
)

/**
 * Universal refresh-rate matcher inspired by Kodi / Jellyfin Android TV / Nova / Media3.
 *
 * Key properties:
 * 1. Never changes physical resolution (avoids UI/OSD scaling glitches & HDMI re-layout).
 * 2. Matches exact integer multiples (e.g. 25fps -> 100Hz/50Hz, 24fps -> 120Hz/48Hz/24Hz,
 *    23.976fps -> 119.88Hz/23.976Hz, 60fps -> 120Hz/60Hz).
 * 3. Prefers keeping the active mode if it is ALREADY an exact integer multiple (0ms blackout).
 * 4. On modern 100Hz/120Hz/144Hz displays, prefers the highest exact integer multiple so video
 *    has zero cadence judder while Compose OSD/subtitles stay silky at 100–120Hz+.
 * 5. In [AutoFrameRateMode.SEAMLESS], restricts switching to the active mode's seamless
 *    `alternativeRefreshRates` group (guaranteed zero HDMI blackout).
 */
object DisplayRefreshRateMatcher {

    private const val EXACT_ERR_TOLERANCE = 0.0015f     // <= 0.15%: true integer multiple (e.g. 23.976 vs 23.976)
    private const val NEAR_EXACT_ERR_TOLERANCE = 0.0022f // <= 0.22%: 23.976 on 24/120Hz (1000/1001 = 0.1% diff)

    fun normalizeVideoFps(rawFps: Float): Float {
        if (rawFps !in 15f..240f) return 0f
        return when {
            abs(rawFps - 23.976f) <= 0.02f -> 23.976f
            abs(rawFps - 24.0f) <= 0.02f -> 24.0f
            abs(rawFps - 25.0f) <= 0.02f -> 25.0f
            abs(rawFps - 29.97f) <= 0.02f -> 29.97f
            abs(rawFps - 30.0f) <= 0.02f -> 30.0f
            abs(rawFps - 48.0f) <= 0.03f -> 48.0f
            abs(rawFps - 50.0f) <= 0.03f -> 50.0f
            abs(rawFps - 59.94f) <= 0.04f -> 59.94f
            abs(rawFps - 60.0f) <= 0.04f -> 60.0f
            abs(rawFps - 120.0f) <= 0.08f -> 120.0f
            else -> rawFps
        }
    }

    /**
     * Returns the integer cadence multiplier `k >= 1` if [displayHz] is an exact or near-exact
     * integer multiple of [videoFps] (e.g. 50Hz / 25fps = 2, 120Hz / 24fps = 5), or `0` if juddered.
     */
    fun integerMultiplierOrZero(videoFps: Float, displayHz: Float): Int {
        val fps = normalizeVideoFps(videoFps)
        if (fps <= 0f || displayHz < 20f) return 0
        val k = (displayHz / fps).roundToInt().coerceAtLeast(1)
        val err = abs(displayHz - k * fps) / (k * fps)
        return if (err <= NEAR_EXACT_ERR_TOLERANCE) k else 0
    }

    /**
     * Selects the best target [DisplayModeCandidate] to switch to, or `null` when no mode change
     * is needed (already optimal, disabled, single-mode firmware, or no qualifying match).
     */
    fun selectBestMode(
        videoFps: Float,
        activeMode: DisplayModeCandidate,
        supportedModes: List<DisplayModeCandidate>,
        afrMode: AutoFrameRateMode,
        seamlessRefreshRates: List<Float> = emptyList()
    ): DisplayModeCandidate? {
        if (afrMode == AutoFrameRateMode.OFF) return null
        val fps = normalizeVideoFps(videoFps)
        if (fps <= 0f) return null

        val sameResModes = supportedModes.filter {
            it.physicalWidth == activeMode.physicalWidth &&
                it.physicalHeight == activeMode.physicalHeight &&
                it.refreshRate >= 20f
        }
        if (sameResModes.size <= 1) return null

        val activeTier = matchTier(fps, activeMode.refreshRate)
        if (activeTier == 1) {
            // Current display refresh rate is ALREADY an exact integer multiple (e.g. 120Hz for 24fps,
            // 50Hz for 25fps) — keep it with zero flicker!
            return null
        }

        val candidates = if (afrMode == AutoFrameRateMode.SEAMLESS) {
            if (seamlessRefreshRates.isEmpty()) return null
            sameResModes.filter { mode ->
                mode.modeId != activeMode.modeId &&
                    seamlessRefreshRates.any { abs(it - mode.refreshRate) <= 0.05f }
            }
        } else {
            sameResModes.filter { it.modeId != activeMode.modeId }
        }
        if (candidates.isEmpty()) return null

        fun isSeamless(hz: Float): Boolean =
            seamlessRefreshRates.any { abs(it - hz) <= 0.05f }

        val ranked = candidates
            .mapNotNull { mode ->
                val tier = matchTier(fps, mode.refreshRate)
                if (tier == 0) return@mapNotNull null
                // Do not switch from a Tier-2 active mode to another Tier-2 mode unless strictly seamless & better
                if (activeTier == 2 && tier == 2) return@mapNotNull null
                val k = (mode.refreshRate / fps).roundToInt().coerceAtLeast(1)
                val relErr = abs(mode.refreshRate - k * fps) / (k * fps)
                Triple(mode, tier, relErr)
            }
            .sortedWith(
                compareBy<Triple<DisplayModeCandidate, Int, Float>>(
                    { it.second },                                      // 1. Tier 1 (exact) before Tier 2 (near-exact)
                    { if (isSeamless(it.first.refreshRate)) 0 else 1 }, // 2. Prefer seamless zero-blackout switch
                    { -it.first.refreshRate },                          // 3. Prefer higher integer multiple (120 > 100 > 60 > 50 > 24)
                    { it.third }                                        // 4. Tightest fractional accuracy
                )
            )

        return ranked.firstOrNull()?.first
    }

    /**
     * Produces a clear Chinese cadence summary for the player diagnostic HUD.
     */
    fun formatHudSummary(
        videoFps: Float,
        displayHz: Float,
        sameResModeCount: Int,
        afrMode: AutoFrameRateMode
    ): String {
        val hzText = String.format(java.util.Locale.ROOT, "%.2f Hz", displayHz)
        val fps = normalizeVideoFps(videoFps)
        if (fps <= 0f) return hzText
        val k = integerMultiplierOrZero(fps, displayHz)
        return when {
            k > 0 -> "$hzText (${k}× 整倍锁帧)"
            sameResModeCount <= 1 -> "$hzText (非整倍 · 固件仅暴露单刷新率)"
            afrMode == AutoFrameRateMode.SEAMLESS -> "$hzText (非整倍 · 可切「强制匹配」)"
            afrMode == AutoFrameRateMode.OFF -> "$hzText (未开启刷新率匹配)"
            else -> "$hzText (电视无整倍刷新率)"
        }
    }

    private fun matchTier(fps: Float, displayHz: Float): Int {
        val k = (displayHz / fps).roundToInt().coerceAtLeast(1)
        val err = abs(displayHz - k * fps) / (k * fps)
        return when {
            err <= EXACT_ERR_TOLERANCE -> 1
            err <= NEAR_EXACT_ERR_TOLERANCE -> 2
            else -> 0
        }
    }
}

/**
 * Applies and restores Android `Window.LayoutParams.preferredDisplayModeId` cleanly on Android TV
 * and high-refresh-rate devices (API 26–36).
 */
object DisplayRefreshRateManager {

    private var lastAppliedModeId: Int = 0

    fun queryCurrentStatus(activity: Activity, videoFps: Float): DisplayRefreshStatus {
        val display = currentDisplay(activity) ?: return DisplayRefreshStatus()
        val active = display.mode ?: return DisplayRefreshStatus()
        val sameResCount = display.supportedModes.count {
            it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight
        }.coerceAtLeast(1)
        val k = DisplayRefreshRateMatcher.integerMultiplierOrZero(videoFps, active.refreshRate)
        return DisplayRefreshStatus(
            activeRefreshRateHz = active.refreshRate,
            supportedSameResModeCount = sameResCount,
            matchedMultiplier = k,
            switchedByApp = lastAppliedModeId != 0
        )
    }

    fun applyForPlayback(
        activity: Activity,
        videoFps: Float,
        afrMode: AutoFrameRateMode
    ): DisplayRefreshStatus {
        val display = currentDisplay(activity) ?: return DisplayRefreshStatus()
        val active = display.mode ?: return DisplayRefreshStatus()
        val activeCandidate = DisplayModeCandidate(
            modeId = active.modeId,
            physicalWidth = active.physicalWidth,
            physicalHeight = active.physicalHeight,
            refreshRate = active.refreshRate
        )
        val supported = display.supportedModes.map {
            DisplayModeCandidate(
                modeId = it.modeId,
                physicalWidth = it.physicalWidth,
                physicalHeight = it.physicalHeight,
                refreshRate = it.refreshRate
            )
        }
        val seamlessRates: List<Float> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { active.alternativeRefreshRates.toList() }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val target = DisplayRefreshRateMatcher.selectBestMode(
            videoFps = videoFps,
            activeMode = activeCandidate,
            supportedModes = supported,
            afrMode = afrMode,
            seamlessRefreshRates = seamlessRates
        )

        if (target != null && target.modeId != lastAppliedModeId) {
            runCatching {
                val attrs = activity.window.attributes
                if (attrs.preferredDisplayModeId != target.modeId) {
                    attrs.preferredDisplayModeId = target.modeId
                    activity.window.attributes = attrs
                }
                lastAppliedModeId = target.modeId
            }
        } else if (afrMode == AutoFrameRateMode.OFF && lastAppliedModeId != 0) {
            restoreDefault(activity)
        }

        val effectiveHz = target?.refreshRate ?: active.refreshRate
        val sameResCount = supported.count {
            it.physicalWidth == active.physicalWidth && it.physicalHeight == active.physicalHeight
        }.coerceAtLeast(1)
        return DisplayRefreshStatus(
            activeRefreshRateHz = effectiveHz,
            supportedSameResModeCount = sameResCount,
            matchedMultiplier = DisplayRefreshRateMatcher.integerMultiplierOrZero(videoFps, effectiveHz),
            switchedByApp = target != null || lastAppliedModeId != 0
        )
    }

    fun restoreDefault(activity: Activity) {
        if (lastAppliedModeId == 0) return
        runCatching {
            val attrs = activity.window.attributes
            if (attrs.preferredDisplayModeId != 0) {
                attrs.preferredDisplayModeId = 0
                activity.window.attributes = attrs
            }
        }
        lastAppliedModeId = 0
    }

    @Suppress("DEPRECATION")
    private fun currentDisplay(activity: Activity): Display? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display
            } else {
                activity.windowManager.defaultDisplay
            }
        }.getOrNull()
    }
}
