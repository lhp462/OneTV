package com.onetv.core.player

import com.onetv.core.player.dv.HardwareCapabilities
import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.MediaSourceVersion
import com.onetv.model.PlayerSettings
import com.onetv.model.VideoStreamSpec
import org.junit.Assert.assertEquals
import org.junit.Test

class MediaSourceSelectorTest {

    private val sdrOnlyTv = HardwareCapabilities(
        displaySupportsHdr10 = false,
        displaySupportsHlg = false,
        displaySupportsDolbyVision = false,
        deviceModelTag = "HK1RBOX-X4 (Android 11)"
    )

    private val hdrTv = HardwareCapabilities(
        displaySupportsHdr10 = true,
        displaySupportsHlg = true,
        displaySupportsDolbyVision = false,
        deviceModelTag = "HK1RBOX-X4 (Android 11)"
    )

    private fun src(
        id: String,
        w: Int,
        h: Int,
        range: DynamicRangeType,
        bitrateMbps: Double
    ): MediaSourceVersion {
        val bps = (bitrateMbps * 1_000_000.0).toLong()
        return MediaSourceVersion(
            id = id,
            name = id,
            streamUrl = "https://example.invalid/$id",
            bitrateBps = bps,
            videoSpec = VideoStreamSpec(
                width = w,
                height = h,
                dynamicRange = range,
                bitrateBps = bps
            )
        )
    }

    @Test
    fun sdrTvPrefersSameResolution4kSdrOver4kHdr10() {
        val sources = listOf(
            src("fanren-4k-hdr10", 3840, 2160, DynamicRangeType.HDR10, 9.03),
            src("fanren-4k-sdr", 3840, 2160, DynamicRangeType.SDR, 10.61)
        )
        assertEquals(
            1,
            MediaSourceSelector.pickBestDefaultSourceIndex(sources, sdrOnlyTv, PlayerSettings())
        )
    }

    @Test
    fun sdrTvNeverDowngrades4kHdr10To1080pSdr() {
        val sources = listOf(
            src("movie-1080p-sdr", 1920, 800, DynamicRangeType.SDR, 4.0),
            src("movie-4k-hdr10", 3840, 1608, DynamicRangeType.HDR10, 14.5)
        )
        assertEquals(
            0,
            MediaSourceSelector.pickBestDefaultSourceIndex(sources, sdrOnlyTv, PlayerSettings())
        )
        val reversed = sources.reversed()
        assertEquals(
            0,
            MediaSourceSelector.pickBestDefaultSourceIndex(reversed, sdrOnlyTv, PlayerSettings())
        )
    }

    @Test
    fun sdrTvMatchesCinemascope4kSdrAgainst4kHdr10AndPicksHighestBitrateSdr() {
        val sources = listOf(
            src("scope-4k-hdr10", 3840, 1608, DynamicRangeType.HDR10, 12.0),
            src("scope-4k-sdr-low", 3840, 1608, DynamicRangeType.SDR, 6.5),
            src("scope-4k-sdr-high", 3840, 1608, DynamicRangeType.SDR, 11.2)
        )
        assertEquals(
            2,
            MediaSourceSelector.pickBestDefaultSourceIndex(sources, sdrOnlyTv, PlayerSettings())
        )
    }

    @Test
    fun hdrTvKeepsServerPreferredHdr10Order() {
        val sources = listOf(
            src("fanren-4k-hdr10", 3840, 2160, DynamicRangeType.HDR10, 9.03),
            src("fanren-4k-sdr", 3840, 2160, DynamicRangeType.SDR, 10.61)
        )
        assertEquals(
            0,
            MediaSourceSelector.pickBestDefaultSourceIndex(sources, hdrTv, PlayerSettings())
        )
    }

    @Test
    fun manualForceSdrTonemapModePreservesServerOrder() {
        val sources = listOf(
            src("fanren-4k-hdr10", 3840, 2160, DynamicRangeType.HDR10, 9.03),
            src("fanren-4k-sdr", 3840, 2160, DynamicRangeType.SDR, 10.61)
        )
        assertEquals(
            0,
            MediaSourceSelector.pickBestDefaultSourceIndex(
                sources,
                sdrOnlyTv,
                PlayerSettings(dvColorMode = DvColorMode.FORCE_SDR_TONEMAP)
            )
        )
    }
}
