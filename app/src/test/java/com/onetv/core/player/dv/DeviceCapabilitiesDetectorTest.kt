package com.onetv.core.player.dv

import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.PlayerSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCapabilitiesDetectorTest {

    @Test
    fun hk1RboxUncertifiedAmlogicIsBlockedEvenWhenEfuseUnreadable() {
        val uncertified = DeviceCapabilitiesDetector.classifyUncertifiedAmlogic(
            modelUpper = "AMLOGIC HK1RBOX-X4 AH212 AH212 AMLOGIC",
            isAmlogic = true,
            displaySupportsDv = true,
            hasDvDecoders = true,
            efuseProbe = DeviceCapabilitiesDetector.EfuseProbeResult.UNREADABLE_OR_ABSENT
        )
        assertTrue(uncertified)
    }

    @Test
    fun certifiedAmlogicDvBoxesAreNotFalseFlaggedWhenSelinuxBlocksEfuse() {
        val models = listOf(
            "GOOGLE CHROMECAST SABRINA AMLOGIC",
            "XIAOMI MDZ-28-AA S905X4 AMLOGIC",
            "SEI ROBOTICS HOMATICS BOX R 4K PLUS SEI804 S905X4-K",
            "UGOOS AM6B PLUS S922X-J AMLOGIC"
        )
        for (model in models) {
            val uncertified = DeviceCapabilitiesDetector.classifyUncertifiedAmlogic(
                modelUpper = model,
                isAmlogic = true,
                displaySupportsDv = true,
                hasDvDecoders = true,
                efuseProbe = DeviceCapabilitiesDetector.EfuseProbeResult.UNREADABLE_OR_ABSENT
            )
            assertFalse("Certified box $model must retain native DV", uncertified)
        }
    }

    @Test
    fun certifiedBoxSelectsNativeDvAndP7ToP81Conversion() {
        val certifiedCaps = HardwareCapabilities(
            isAmlogicSoC = true,
            isS905x3OrUncertifiedAmlogic = false,
            supportsOpenGlEs3 = true,
            displaySupportsDolbyVision = true,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = true,
            codecSupportsHwDvP7 = false,
            codecSupportsHwDvP8 = true
        )
        val settings = PlayerSettings(dvColorMode = DvColorMode.AUTO_ADAPTIVE)
        assertEquals(
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, certifiedCaps, settings)
        )
        assertEquals(
            DvPipelineStrategy.DV_P7_TO_P81_CONVERSION,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P7, 7, certifiedCaps, settings)
        )
    }

    @Test
    fun legacyMali450Gles2BoxNeverSelectsGlRendererStrategy() {
        val gles2Caps = HardwareCapabilities(
            isAmlogicSoC = false,
            supportsOpenGlEs3 = false,
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = false
        )
        val autoSettings = PlayerSettings(dvColorMode = DvColorMode.AUTO_ADAPTIVE)
        val forcedSdrSettings = PlayerSettings(dvColorMode = DvColorMode.FORCE_SDR_TONEMAP)

        val dvP5Auto = DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, gles2Caps, autoSettings)
        val hdr10Auto = DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, gles2Caps, autoSettings)
        val dvP5Forced = DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, gles2Caps, forcedSdrSettings)

        assertFalse("GLES 2.0 device must never request GLES 3.0 renderer for DV P5", dvP5Auto.requiresGlRenderer)
        assertFalse("GLES 2.0 device must never request GLES 3.0 renderer for HDR10", hdr10Auto.requiresGlRenderer)
        assertFalse("GLES 2.0 device must guard even manual FORCE_SDR_TONEMAP", dvP5Forced.requiresGlRenderer)
    }

    @Test
    fun rockchipOrMediaTekOnSdrTvUsesGpuTonemapWhenGles3Available() {
        val rkSdrCaps = HardwareCapabilities(
            isAmlogicSoC = false,
            supportsOpenGlEs3 = true,
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = false
        )
        val settings = PlayerSettings(dvColorMode = DvColorMode.AUTO_ADAPTIVE)
        assertEquals(
            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, rkSdrCaps, settings)
        )
        assertEquals(
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, rkSdrCaps, settings)
        )
    }
}
