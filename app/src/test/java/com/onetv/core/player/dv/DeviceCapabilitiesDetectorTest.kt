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

    @Test
    fun tclMt5879MstarTvUsesNativeDvAndSafeP7ToP81() {
        val tclMt5879Caps = HardwareCapabilities(
            deviceModelTag = "tcl_mt5879_cn (Android 11)",
            isAmlogicSoC = false,
            isS905x3OrUncertifiedAmlogic = false,
            supportsOpenGlEs3 = true,
            glOsdSupportsTrueHdr10Output = false,
            displaySupportsDolbyVision = true,
            displaySupportsHdr10 = true,
            displaySupportsHdr10Plus = true,
            displaySupportsHlg = true,
            displayMaxLuminanceNits = 500f,
            codecSupportsHwDvP5 = true,
            codecSupportsHwDvP7 = true,
            codecSupportsHwDvP8 = true,
            codecSupportsHwHevcMain10 = true,
            codecSupportsHwAv1 = true,
            dvHardwareDecoderNames = listOf(
                "OMX.MS.DOLBY_VISION.DVHE.DTR.Decoder",
                "OMX.MS.DOLBY_VISION.DVHE.STN.Decoder",
                "OMX.MS.DOLBY_VISION.DVHE.ST.Decoder",
                "OMX.MS.DOLBY_VISION.Decoder"
            ),
            hevcHardwareDecoderNames = listOf("OMX.MS.HEVC.Decoder")
        )
        val autoSettings = PlayerSettings(dvColorMode = DvColorMode.AUTO_ADAPTIVE)
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.SDR, null, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10_PLUS, null, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P5, 5, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P8, 8, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.DV_P7_TO_P81_CONVERSION,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P7, 7, tclMt5879Caps, autoSettings)
        )
        assertEquals(
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(
                DynamicRangeType.DOLBY_VISION_P7,
                7,
                tclMt5879Caps,
                PlayerSettings(dvColorMode = DvColorMode.FORCE_NATIVE_DV)
            )
        )
    }

    @Test
    fun multiStageFallbackDegradesGracefullyWithoutCrashing() {
        val dvTvCaps = HardwareCapabilities(
            supportsOpenGlEs3 = true,
            displaySupportsDolbyVision = true,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = true,
            codecSupportsHwDvP7 = true,
            codecSupportsHwDvP8 = true
        )
        // Native P7 -> P7 to P8.1
        assertEquals(
            DvColorMode.FORCE_P7_TO_P81,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
                7,
                dvTvCaps
            )?.first
        )
        // P7 to P8.1 -> HDR10 Base Layer
        assertEquals(
            DvColorMode.FORCE_BASE_HEVC,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.DV_P7_TO_P81_CONVERSION,
                7,
                dvTvCaps
            )?.first
        )
        // Native P5 -> GPU 3D-LUT SDR Reshape
        assertEquals(
            DvColorMode.FORCE_SDR_TONEMAP,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
                5,
                dvTvCaps
            )?.first
        )
        // P5 GPU Shader -> null (triggers SW HEVC decode while keeping GPU 3D-LUT reshape, avoiding raw green IPTPQc2!)
        assertEquals(
            null,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR,
                5,
                dvTvCaps
            )
        )
        // HDR10 GPU Shader -> Base HEVC passthrough
        assertEquals(
            DvColorMode.FORCE_BASE_HEVC,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.HDR10_TO_SDR_SHADER,
                8,
                dvTvCaps
            )?.first
        )
        // Standard passthrough -> null (triggers next stage: software video decode fallback)
        assertEquals(
            null,
            DeviceCapabilitiesDetector.selectFallbackDvMode(
                DvPipelineStrategy.STANDARD_PASSTHROUGH,
                null,
                dvTvCaps
            )
        )
    }

    @Test
    fun profile10Av1RoutesToAv1CapableOrHdr10NeverProfile5Shader() {
        val hdr10NoAv1Dv = HardwareCapabilities(
            displaySupportsDolbyVision = true,
            displaySupportsHdr10 = true,
            codecSupportsHwDvP5 = true,
            codecSupportsHwDvAv1 = false,
            codecSupportsHwAv1 = true
        )
        assertEquals(
            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(
                DynamicRangeType.DOLBY_VISION,
                10,
                hdr10NoAv1Dv,
                PlayerSettings()
            )
        )
        val sdrNoAv1Dv = hdr10NoAv1Dv.copy(displaySupportsDolbyVision = false, displaySupportsHdr10 = false)
        assertEquals(
            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DeviceCapabilitiesDetector.selectStrategy(
                DynamicRangeType.DOLBY_VISION,
                10,
                sdrNoAv1Dv,
                PlayerSettings()
            )
        )
        val fullAv1Dv = hdr10NoAv1Dv.copy(codecSupportsHwDvAv1 = true)
        assertEquals(
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(
                DynamicRangeType.DOLBY_VISION,
                10,
                fullAv1Dv,
                PlayerSettings()
            )
        )
    }

    @Test
    fun amlogicOnSdrTvUsesGpuTonemapUpTo35FpsAndPassthroughAt60Fps() {
        val amlogicSdrTv = HardwareCapabilities(
            deviceModelTag = "HK1RBOX-X4 (Android 11)",
            isAmlogicSoC = true,
            isS905x3OrUncertifiedAmlogic = true,
            supportsOpenGlEs3 = true,
            displaySupportsDolbyVision = false,
            displaySupportsHdr10 = false,
            displaySupportsHlg = false,
            codecSupportsHwHevcMain10 = true
        )
        val auto = PlayerSettings(dvColorMode = DvColorMode.AUTO_ADAPTIVE)

        assertEquals(
            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, amlogicSdrTv, auto, frameRate = 25f)
        )
        assertEquals(
            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HLG, null, amlogicSdrTv, auto, frameRate = 24f)
        )
        assertEquals(
            DvPipelineStrategy.HDR10_TO_SDR_SHADER,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P8, 8, amlogicSdrTv, auto, frameRate = 24f)
        )
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, amlogicSdrTv, auto, frameRate = 60f)
        )
        assertEquals(
            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.DOLBY_VISION_P8, 8, amlogicSdrTv, auto, frameRate = 60f)
        )
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.SDR, null, amlogicSdrTv, auto, frameRate = 25f)
        )

        val amlogicHdrTv = amlogicSdrTv.copy(displaySupportsHdr10 = true)
        assertEquals(
            DvPipelineStrategy.STANDARD_PASSTHROUGH,
            DeviceCapabilitiesDetector.selectStrategy(DynamicRangeType.HDR10, null, amlogicHdrTv, auto, frameRate = 25f)
        )
    }
}
