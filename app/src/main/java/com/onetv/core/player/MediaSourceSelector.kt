package com.onetv.core.player

import com.onetv.core.player.dv.HardwareCapabilities
import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.MediaSourceVersion
import com.onetv.model.PlayerSettings

/**
 * Display-aware default media source picker.
 *
 * Mirrors how flagship streaming clients (e.g. Bilibili / Netflix / Apple TV) match multi-version
 * streams to the connected TV:
 * - On an SDR-only display under AUTO_ADAPTIVE mode, if the server provides a studio-graded native
 *   SDR master in the same resolution tier as the highest available version (e.g. 4K SDR alongside
 *   4K HDR10), prefer the native SDR master (highest bitrate) so the viewer gets true per-shot
 *   Rec.709 grading with zero tone-mapping loss.
 * - Never downgrades resolution (e.g. will NOT pick 1080p SDR over 4K HDR10 — 4K HDR10 runs our
 *   GPU 3D-LUT + CAS pipeline instead).
 * - On HDR-capable TVs, or when the user explicitly overrides color mode, preserves server order.
 */
object MediaSourceSelector {

    fun pickBestDefaultSourceIndex(
        sources: List<MediaSourceVersion>,
        caps: HardwareCapabilities,
        settings: PlayerSettings
    ): Int {
        if (sources.size <= 1) return 0

        val isSdrOnlyDisplay = !caps.displaySupportsHdr10 &&
            !caps.displaySupportsHlg &&
            !caps.displaySupportsDolbyVision

        if (!isSdrOnlyDisplay || settings.dvColorMode != DvColorMode.AUTO_ADAPTIVE) {
            return 0
        }

        val maxHeight = sources.maxOf { effectiveVerticalRes(it) }
        val minSameTierHeight = if (maxHeight > 0) (maxHeight * 0.85).toInt() else 0

        var bestSdrIdx = -1
        var bestSdrScore = -1L
        sources.forEachIndexed { idx, src ->
            if (src.videoSpec.dynamicRange != DynamicRangeType.SDR) return@forEachIndexed
            val height = effectiveVerticalRes(src)
            if (maxHeight > 0 && height < minSameTierHeight) return@forEachIndexed
            val bitrate = src.bitrateBps.takeIf { it > 0L } ?: src.videoSpec.bitrateBps
            val score = (height.toLong() shl 32) + bitrate.coerceAtLeast(0L)
            if (score > bestSdrScore) {
                bestSdrScore = score
                bestSdrIdx = idx
            }
        }

        return if (bestSdrIdx >= 0) bestSdrIdx else 0
    }

    fun pickBestDefaultSource(
        sources: List<MediaSourceVersion>,
        caps: HardwareCapabilities,
        settings: PlayerSettings
    ): MediaSourceVersion? {
        if (sources.isEmpty()) return null
        return sources.getOrNull(pickBestDefaultSourceIndex(sources, caps, settings))
            ?: sources.firstOrNull()
    }

    private fun effectiveVerticalRes(src: MediaSourceVersion): Int {
        val h = src.videoSpec.height
        val w = src.videoSpec.width
        // Account for cinemascope crops (e.g. 3840x1608 is still 4K / 2160p tier!)
        return when {
            w >= 3400 || h >= 1900 -> 2160
            w >= 1700 || h >= 960 -> 1080
            w >= 1150 || h >= 660 -> 720
            else -> h.coerceAtLeast(0)
        }
    }
}
