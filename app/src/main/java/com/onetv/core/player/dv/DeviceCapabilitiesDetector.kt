package com.onetv.core.player.dv

import android.app.ActivityManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Display
import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.PlayerSettings
import java.io.File

data class HardwareCapabilities(
    val deviceModelTag: String = "",
    val isAmlogicSoC: Boolean = false,
    val isS905x3OrUncertifiedAmlogic: Boolean = false,
    val supportsOpenGlEs3: Boolean = true,
    val glOsdSupportsTrueHdr10Output: Boolean = true,
    val displaySupportsDolbyVision: Boolean = false,
    val displaySupportsHdr10: Boolean = false,
    val displaySupportsHdr10Plus: Boolean = false,
    val displaySupportsHlg: Boolean = false,
    val displayMaxLuminanceNits: Float = 300f,
    val displayMaxLuminanceReported: Boolean = false,
    val displayMinLuminanceNits: Float = 0.05f,
    val codecSupportsHwDvP5: Boolean = false,
    val codecSupportsHwDvP7: Boolean = false,
    val codecSupportsHwDvP8: Boolean = false,
    val codecSupportsHwDvAv1: Boolean = false,
    val codecSupportsHwHevcMain10: Boolean = false,
    val codecSupportsHwAv1: Boolean = false,
    val supportsSeamlessFrameRate: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
    val ignoredFakeDvDecoders: List<String> = emptyList(),
    val dvHardwareDecoderNames: List<String> = emptyList(),
    val hevcHardwareDecoderNames: List<String> = emptyList(),
    val hdmiPassthroughEncodings: Set<Int> = emptySet(),
    val rawCodecSupportsHwDvP5: Boolean = codecSupportsHwDvP5,
    val rawCodecSupportsHwDvP7: Boolean = codecSupportsHwDvP7,
    val rawCodecSupportsHwDvP8: Boolean = codecSupportsHwDvP8,
    val rawCodecSupportsHwDvAv1: Boolean = codecSupportsHwDvAv1,
    val rawDvHardwareDecoderNames: List<String> = dvHardwareDecoderNames
) {
    val summaryText: String
        get() {
            val disp = buildList {
                if (displaySupportsDolbyVision) add("DoVi")
                if (displaySupportsHdr10Plus) add("HDR10+")
                if (displaySupportsHdr10) add("HDR10")
                if (displaySupportsHlg) add("HLG")
                if (isEmpty()) add("SDR")
            }.joinToString(" / ")
            val dec = buildList {
                if (codecSupportsHwDvP5) add("DV-P5")
                if (codecSupportsHwDvP7) add("DV-P7")
                if (codecSupportsHwDvP8) add("DV-P8")
                if (codecSupportsHwHevcMain10) add("HEVC 10bit")
                if (codecSupportsHwAv1) add("AV1")
            }.joinToString(" · ").ifBlank { "基础解码" }
            val glTag = if (supportsOpenGlEs3) "GLES3" else "GLES2"
            return "$deviceModelTag  ·  显示输出 $disp (${displayMaxLuminanceNits.toInt()} nits)  ·  硬解 $dec · $glTag"
        }
}

enum class DvPipelineStrategy(val title: String, val requiresGlRenderer: Boolean) {
    STANDARD_PASSTHROUGH("硬解直通", false),
    NATIVE_DV_PASSTHROUGH("杜比视界直通", false),
    DV_P7_TO_P81_CONVERSION("P7 转 P8.1 直通", false),
    BASE_LAYER_HDR10_PASSTHROUGH("HDR10 硬解直通", false),
    HDR10_TO_SDR_SHADER("BT.2390 动态映射 SDR", true),
    DV_P5_GPU_RESHAPE_TO_HDR10("DoVi P5 重塑 → HDR10", true),
    DV_P5_GPU_RESHAPE_TO_SDR("DoVi P5 重塑 → SDR", true)
}

object DeviceCapabilitiesDetector {

    @Suppress("DEPRECATION")
    fun detect(context: Context): HardwareCapabilities {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val hdrCaps = defaultDisplay?.hdrCapabilities
        val hdrTypes = hdrCaps?.supportedHdrTypes?.toSet() ?: emptySet()

        val displaySupportsDv = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in hdrTypes
        val displaySupportsHdr10 = Display.HdrCapabilities.HDR_TYPE_HDR10 in hdrTypes
        val displaySupportsHlg = Display.HdrCapabilities.HDR_TYPE_HLG in hdrTypes
        val displaySupportsHdr10Plus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in hdrTypes
        } else false

        val rawMaxNits = hdrCaps?.desiredMaxLuminance ?: -1f
        val maxNitsReported = rawMaxNits in 100f..10000f
        val maxNits = if (maxNitsReported) {
            rawMaxNits
        } else if (displaySupportsHdr10 || displaySupportsDv) {
            1000f
        } else {
            250f
        }
        val minNits = (hdrCaps?.desiredMinLuminance ?: 0.05f).coerceAtLeast(0.001f)

        val modelUpper = "${Build.MANUFACTURER} ${Build.MODEL} ${Build.DEVICE} ${Build.BOARD} ${Build.HARDWARE}".uppercase()
        var hasAmlogicCodec = false
        var rawHwDvP5 = false
        var rawHwDvP7 = false
        var rawHwDvP8 = false
        var rawHwDvAv1 = false
        var hwHevc10 = false
        var hwAv1 = false
        val dvDecoders = mutableListOf<String>()
        val hevcDecoders = mutableListOf<String>()

        runCatching {
            val codecList = MediaCodecList(MediaCodecList.ALL_CODECS)
            for (info in codecList.codecInfos) {
                if (info.isEncoder) continue
                if (isSoftwareCodec(info)) continue
                if (info.name.contains("amlogic", ignoreCase = true)) {
                    hasAmlogicCodec = true
                }
                // Skip DRM-only .secure codecs: clear local/NAS/Emby playback cannot initialize secure MediaCodecs!
                if (info.name.endsWith(".secure", ignoreCase = true)) continue

                for (type in info.supportedTypes) {
                    when (type.lowercase()) {
                        MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> {
                            dvDecoders += info.name
                            val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull()
                            val profileLevels = caps?.profileLevels ?: emptyArray()
                            if (profileLevels.isEmpty()) {
                                rawHwDvP5 = true
                                rawHwDvP8 = true
                            } else {
                                for (pl in profileLevels) {
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn) {
                                        rawHwDvP5 = true
                                    }
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt) {
                                        rawHwDvP8 = true
                                    }
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb ||
                                        pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtr
                                    ) {
                                        rawHwDvP7 = true
                                    }
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                        pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvav110
                                    ) {
                                        rawHwDvAv1 = true
                                    }
                                }
                            }
                            if (info.name.contains("av1", ignoreCase = true) ||
                                info.name.contains("dvav1", ignoreCase = true)
                            ) {
                                rawHwDvAv1 = true
                            }
                        }

                        MediaFormat.MIMETYPE_VIDEO_HEVC -> {
                            if (!info.name.endsWith(".secure", ignoreCase = true)) {
                                hevcDecoders += info.name
                            }
                            val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull()
                            val profileLevels = caps?.profileLevels ?: emptyArray()
                            if (profileLevels.isEmpty()) {
                                hwHevc10 = true
                            } else {
                                for (pl in profileLevels) {
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                        pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                        pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                                    ) {
                                        hwHevc10 = true
                                    }
                                }
                            }
                        }

                        "video/av01" -> {
                            hwAv1 = true
                        }
                    }
                }
            }
        }

        val isAmlogic = hasAmlogicCodec ||
            "AMLOGIC" in modelUpper ||
            "FRANKLIN" in modelUpper ||
            "SM1" in modelUpper ||
            "SC2" in modelUpper ||
            "AH212" in modelUpper ||
            "G12A" in modelUpper ||
            "G12B" in modelUpper ||
            "S905" in modelUpper ||
            "S922" in modelUpper ||
            "S928" in modelUpper

        val supportsGles30 = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val reqVer = am?.deviceConfigurationInfo?.reqGlEsVersion ?: 0x30000
            reqVer >= 0x30000
        }.getOrDefault(true)

        val distinctDvDecoders = dvDecoders.distinct()
        val isUncertifiedAmlogic = classifyUncertifiedAmlogic(
            modelUpper = modelUpper,
            isAmlogic = isAmlogic,
            displaySupportsDv = displaySupportsDv,
            hasDvDecoders = distinctDvDecoders.isNotEmpty(),
            efuseProbe = probeAmlogicDolbyVisionEfuse()
        )

        val ignoredFakeDv = if (isUncertifiedAmlogic && distinctDvDecoders.isNotEmpty()) {
            distinctDvDecoders
        } else emptyList()

        val effectiveDvP5 = if (isUncertifiedAmlogic) false else rawHwDvP5
        val effectiveDvP7 = if (isUncertifiedAmlogic) false else rawHwDvP7
        val effectiveDvP8 = if (isUncertifiedAmlogic) false else rawHwDvP8

        // On Amlogic Android 9–12 boxes (HK1 RBOX S905X3 / X4), SurfaceView (/dev/amvideo) triggers
        // native 10-bit HDMI HDR10 output, whereas OpenGL GLSurfaceView composites onto the 8-bit sRGB OSD plane.
        val glOsdSupportsHdr10 = supportsGles30 && !isAmlogic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

        val passthroughEncodings = queryHdmiAudioEncodings(context)

        return HardwareCapabilities(
            deviceModelTag = "${Build.MODEL} (Android ${Build.VERSION.RELEASE})",
            isAmlogicSoC = isAmlogic,
            isS905x3OrUncertifiedAmlogic = isUncertifiedAmlogic,
            supportsOpenGlEs3 = supportsGles30,
            glOsdSupportsTrueHdr10Output = glOsdSupportsHdr10,
            displaySupportsDolbyVision = displaySupportsDv,
            displaySupportsHdr10 = displaySupportsHdr10,
            displaySupportsHdr10Plus = displaySupportsHdr10Plus,
            displaySupportsHlg = displaySupportsHlg,
            displayMaxLuminanceNits = maxNits,
            displayMaxLuminanceReported = maxNitsReported,
            displayMinLuminanceNits = minNits,
            codecSupportsHwDvP5 = effectiveDvP5,
            codecSupportsHwDvP7 = effectiveDvP7,
            codecSupportsHwDvP8 = effectiveDvP8,
            codecSupportsHwDvAv1 = if (isUncertifiedAmlogic) false else rawHwDvAv1,
            codecSupportsHwHevcMain10 = hwHevc10,
            codecSupportsHwAv1 = hwAv1,
            supportsSeamlessFrameRate = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R,
            ignoredFakeDvDecoders = ignoredFakeDv,
            dvHardwareDecoderNames = if (isUncertifiedAmlogic) emptyList() else distinctDvDecoders,
            hevcHardwareDecoderNames = hevcDecoders.distinct(),
            hdmiPassthroughEncodings = passthroughEncodings,
            rawCodecSupportsHwDvP5 = rawHwDvP5,
            rawCodecSupportsHwDvP7 = rawHwDvP7,
            rawCodecSupportsHwDvP8 = rawHwDvP8,
            rawCodecSupportsHwDvAv1 = rawHwDvAv1,
            rawDvHardwareDecoderNames = distinctDvDecoders
        )
    }

    /**
     * Fast (<1ms) hot-plug refresh of Display HDR/DoVi and HDMI audio capabilities without re-scanning MediaCodecList.
     * Ensures moving a TV box between an SDR TV and an HDR/Dolby Vision TV immediately adapts without restarting the app.
     */
    @Suppress("DEPRECATION")
    fun refreshDisplayAndAudioCaps(context: Context, current: HardwareCapabilities): HardwareCapabilities {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
        val hdrCaps = defaultDisplay?.hdrCapabilities
        val hdrTypes = hdrCaps?.supportedHdrTypes?.toSet() ?: emptySet()

        val displaySupportsDv = Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in hdrTypes
        val displaySupportsHdr10 = Display.HdrCapabilities.HDR_TYPE_HDR10 in hdrTypes
        val displaySupportsHlg = Display.HdrCapabilities.HDR_TYPE_HLG in hdrTypes
        val displaySupportsHdr10Plus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in hdrTypes
        } else false

        val rawMaxNits = hdrCaps?.desiredMaxLuminance ?: -1f
        val maxNitsReported = rawMaxNits in 100f..10000f
        val maxNits = if (maxNitsReported) {
            rawMaxNits
        } else if (displaySupportsHdr10 || displaySupportsDv) {
            1000f
        } else {
            250f
        }
        val minNits = (hdrCaps?.desiredMinLuminance ?: 0.05f).coerceAtLeast(0.001f)

        val modelUpper = "${Build.MANUFACTURER} ${Build.MODEL} ${Build.DEVICE} ${Build.BOARD} ${Build.HARDWARE}".uppercase()
        val isUncertifiedAmlogic = classifyUncertifiedAmlogic(
            modelUpper = modelUpper,
            isAmlogic = current.isAmlogicSoC,
            displaySupportsDv = displaySupportsDv,
            hasDvDecoders = current.rawDvHardwareDecoderNames.isNotEmpty(),
            efuseProbe = probeAmlogicDolbyVisionEfuse()
        )
        val passthroughEncodings = queryHdmiAudioEncodings(context)

        return current.copy(
            isS905x3OrUncertifiedAmlogic = isUncertifiedAmlogic,
            displaySupportsDolbyVision = displaySupportsDv,
            displaySupportsHdr10 = displaySupportsHdr10,
            displaySupportsHdr10Plus = displaySupportsHdr10Plus,
            displaySupportsHlg = displaySupportsHlg,
            displayMaxLuminanceNits = maxNits,
            displayMaxLuminanceReported = maxNitsReported,
            displayMinLuminanceNits = minNits,
            codecSupportsHwDvP5 = if (isUncertifiedAmlogic) false else current.rawCodecSupportsHwDvP5,
            codecSupportsHwDvP7 = if (isUncertifiedAmlogic) false else current.rawCodecSupportsHwDvP7,
            codecSupportsHwDvP8 = if (isUncertifiedAmlogic) false else current.rawCodecSupportsHwDvP8,
            codecSupportsHwDvAv1 = if (isUncertifiedAmlogic) false else current.rawCodecSupportsHwDvAv1,
            ignoredFakeDvDecoders = if (isUncertifiedAmlogic) current.rawDvHardwareDecoderNames else emptyList(),
            dvHardwareDecoderNames = if (isUncertifiedAmlogic) emptyList() else current.rawDvHardwareDecoderNames,
            hdmiPassthroughEncodings = passthroughEncodings
        )
    }

    internal enum class EfuseProbeResult {
        LICENSED,
        UNLICENSED,
        UNREADABLE_OR_ABSENT
    }

    internal fun classifyUncertifiedAmlogic(
        modelUpper: String,
        isAmlogic: Boolean,
        displaySupportsDv: Boolean,
        hasDvDecoders: Boolean,
        efuseProbe: EfuseProbeResult
    ): Boolean {
        if (!isAmlogic) return false
        if (efuseProbe == EfuseProbeResult.LICENSED) return false
        if (efuseProbe == EfuseProbeResult.UNLICENSED) return true

        val isKnownCertifiedDvModel = listOf(
            "S905X3-B", "S905X4-J", "S905X4-K", "S922X-J", "S928X-J", "S928X-K",
            "AM6B", "AM6+", "HOMATICS", "SEI804", "DUNE", "NOKIA 8010",
            "CHROMECAST", "SABRINA", "BOREAL", "MDZ-28", "AFTGAZL", "AFTKRT",
            "ONN 4K PRO", "STREAMER"
        ).any { it in modelUpper }
        if (isKnownCertifiedDvModel) return false

        val isKnownUncertifiedWhiteLabel = listOf(
            "HK1", "RBOX", "AH212", "AP222", "X96", "TX3", "H96", "T95",
            "VONTAR", "TANIX", "MXQ", "TRANSPEED", "DQ08", "X88"
        ).any { it in modelUpper }
        if (isKnownUncertifiedWhiteLabel) return true

        // On Android 11/12 certified Amlogic boxes (e.g. Xiaomi Box S 2nd Gen, Chromecast 4K),
        // SELinux blocks reading /sys/class/amdolby_vision/support_info. Only block DV decoders
        // when the connected display does not advertise Dolby Vision anyway.
        return !displaySupportsDv && hasDvDecoders
    }

    private fun probeAmlogicDolbyVisionEfuse(): EfuseProbeResult = runCatching {
        val node = File("/sys/class/amdolby_vision/support_info")
        if (!node.exists() || !node.canRead()) return EfuseProbeResult.UNREADABLE_OR_ABSENT
        val txt = node.readText().trim()
        val num = txt.filter { it.isDigit() }.toIntOrNull() ?: return EfuseProbeResult.UNREADABLE_OR_ABSENT
        if (num > 0) EfuseProbeResult.LICENSED else EfuseProbeResult.UNLICENSED
    }.getOrDefault(EfuseProbeResult.UNREADABLE_OR_ABSENT)

    private fun queryHdmiAudioEncodings(context: Context): Set<Int> {
        val passthroughEncodings = mutableSetOf<Int>()
        runCatching {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val outputs = audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS) ?: emptyArray()
            for (dev in outputs) {
                if (dev.type == AudioDeviceInfo.TYPE_HDMI ||
                    dev.type == AudioDeviceInfo.TYPE_HDMI_ARC ||
                    (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dev.type == AudioDeviceInfo.TYPE_HDMI_EARC)
                ) {
                    passthroughEncodings.addAll(dev.encodings.toList())
                }
            }
        }
        return passthroughEncodings
    }

    private fun isSoftwareCodec(info: MediaCodecInfo): Boolean {
        val name = info.name.lowercase()
        return name.startsWith("omx.google.") ||
            name.startsWith("c2.android.") ||
            name.startsWith("c2.google.") ||
            name.contains(".sw.") ||
            name.contains("ffmpeg") ||
            name.contains("dav1d")
    }

    fun selectStrategy(
        dynamicRange: DynamicRangeType,
        dvProfile: Int?,
        caps: HardwareCapabilities,
        settings: PlayerSettings,
        frameRate: Float = 0f
    ): DvPipelineStrategy {
        val isDv = dynamicRange in setOf(
            DynamicRangeType.DOLBY_VISION,
            DynamicRangeType.DOLBY_VISION_P5,
            DynamicRangeType.DOLBY_VISION_P7,
            DynamicRangeType.DOLBY_VISION_P8
        ) || dvProfile != null

        val chosen = selectRawStrategy(dynamicRange, dvProfile, isDv, caps, settings, frameRate)
        // Guard for legacy Mali-450 / GLES 2.0-only boxes: never instantiate GLES 3.0 shader pipeline
        if (!caps.supportsOpenGlEs3 && chosen.requiresGlRenderer) {
            return if (isDv) DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
            else DvPipelineStrategy.STANDARD_PASSTHROUGH
        }
        return chosen
    }

    private fun selectRawStrategy(
        dynamicRange: DynamicRangeType,
        dvProfile: Int?,
        isDv: Boolean,
        caps: HardwareCapabilities,
        settings: PlayerSettings,
        frameRate: Float = 0f
    ): DvPipelineStrategy {
        val resolvedProfile = dvProfile ?: when (dynamicRange) {
            DynamicRangeType.DOLBY_VISION_P5 -> 5
            DynamicRangeType.DOLBY_VISION_P7 -> 7
            DynamicRangeType.DOLBY_VISION_P8 -> 8
            else -> null
        }

        when (settings.dvColorMode) {
            DvColorMode.FORCE_NATIVE_DV -> {
                return if (isDv) DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                else DvPipelineStrategy.STANDARD_PASSTHROUGH
            }

            DvColorMode.FORCE_BASE_HEVC -> {
                return if (isDv) DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
                else DvPipelineStrategy.STANDARD_PASSTHROUGH
            }

            DvColorMode.FORCE_P7_TO_P81 -> {
                if (resolvedProfile == 7) return DvPipelineStrategy.DV_P7_TO_P81_CONVERSION
            }

            DvColorMode.FORCE_SDR_TONEMAP -> {
                return when {
                    resolvedProfile == 5 || (isDv && resolvedProfile == null) ->
                        DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR
                    isDv || dynamicRange == DynamicRangeType.HDR10 ||
                        dynamicRange == DynamicRangeType.HDR10_PLUS ||
                        dynamicRange == DynamicRangeType.HLG ->
                        DvPipelineStrategy.HDR10_TO_SDR_SHADER
                    else -> DvPipelineStrategy.STANDARD_PASSTHROUGH
                }
            }

            DvColorMode.FORCE_HDR10_OUTPUT -> {
                return when {
                    resolvedProfile == 5 || (isDv && resolvedProfile == null) ->
                        DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10
                    isDv -> DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
                    else -> DvPipelineStrategy.STANDARD_PASSTHROUGH
                }
            }

            DvColorMode.AUTO_ADAPTIVE -> Unit
        }

        // On SDR-only TVs, Amlogic S905X3/X4 stock kernel hdr10_tmo_alg crushes shadows & midtones on dark-graded
        // 4K HDR10/HLG anime & movies. Route <=35fps content to OneTV's GLES 3.0 3D-LUT BT.2390 SDR tone-mapper
        // (~37% Mali-G31 load, 0 dropped frames) while keeping >35fps (50/60fps) on hardware passthrough for lock-60fps.
        val isSdrOnlyDisplay = !caps.displaySupportsHdr10 && !caps.displaySupportsHlg
        val preferGpuSdrOnSdrTv = isSdrOnlyDisplay && (!caps.isAmlogicSoC || frameRate <= 35f)

        if (!isDv) {
            val isHdr = dynamicRange in setOf(
                DynamicRangeType.HDR10,
                DynamicRangeType.HDR10_PLUS,
                DynamicRangeType.HLG
            )
            return if (isHdr && preferGpuSdrOnSdrTv) {
                DvPipelineStrategy.HDR10_TO_SDR_SHADER
            } else {
                DvPipelineStrategy.STANDARD_PASSTHROUGH
            }
        }

        return when (resolvedProfile) {
            5 -> {
                if (caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP5) {
                    DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                } else if (caps.displaySupportsHdr10 && caps.glOsdSupportsTrueHdr10Output) {
                    DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10
                } else {
                    DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR
                }
            }

            7 -> {
                when {
                    // MediaTek / MStar TVs (e.g. TCL/FFALCON MT5879/MT9652, Sony, Hisense) expose
                    // OMX.MS.DOLBY_VISION.DVHE.DTR, yet single-track MKV P7 FEL remuxes frequently
                    // stall or drop out of DV on DVHE.DTR; real-time Rust P7 -> P8.1 RPU conversion
                    // feeds their native DVHE.ST decoder cleanly while preserving full dynamic DoVi.
                    caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP8 && isMediaTekMstarDvDtr(caps) ->
                        DvPipelineStrategy.DV_P7_TO_P81_CONVERSION
                    caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP7 ->
                        DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                    caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP8 ->
                        DvPipelineStrategy.DV_P7_TO_P81_CONVERSION
                    caps.displaySupportsHdr10 || (caps.isAmlogicSoC && !preferGpuSdrOnSdrTv) ->
                        DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
                    else ->
                        DvPipelineStrategy.HDR10_TO_SDR_SHADER
                }
            }

            8 -> {
                when {
                    caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP8 ->
                        DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                    caps.displaySupportsHdr10 || (caps.isAmlogicSoC && !preferGpuSdrOnSdrTv) ->
                        DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
                    else ->
                        DvPipelineStrategy.HDR10_TO_SDR_SHADER
                }
            }

            10 -> {
                // Dolby Vision Profile 10 (AV1): never route into HEVC Profile 5 IPTPQc2 shader!
                when {
                    caps.displaySupportsDolbyVision && caps.codecSupportsHwDvAv1 ->
                        DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                    caps.displaySupportsHdr10 || caps.displaySupportsHlg || (caps.isAmlogicSoC && !preferGpuSdrOnSdrTv) ->
                        DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH
                    else ->
                        DvPipelineStrategy.HDR10_TO_SDR_SHADER
                }
            }

            else -> {
                if (caps.displaySupportsDolbyVision && caps.codecSupportsHwDvP5) {
                    DvPipelineStrategy.NATIVE_DV_PASSTHROUGH
                } else if (caps.displaySupportsHdr10 && caps.glOsdSupportsTrueHdr10Output) {
                    DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10
                } else {
                    DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR
                }
            }
        }
    }

    private fun isMediaTekMstarDvDtr(caps: HardwareCapabilities): Boolean {
        return caps.dvHardwareDecoderNames.any { name ->
            val lower = name.lowercase()
            lower.contains("omx.ms.dolby_vision.dvhe.dtr") ||
                lower.contains("omx.mtk.dolby_vision") ||
                lower.contains("c2.mtk.dolby_vision")
        }
    }

    /**
     * Multi-stage automatic fallback when a hardware Dolby Vision or GPU shader pipeline fails
     * during decoder init or frame decoding. Returns the next safer DvColorMode override and
     * user-friendly explanation, or null when only software video decode remains.
     */
    fun selectFallbackDvMode(
        currentStrategy: DvPipelineStrategy,
        detectedProfile: Int?,
        caps: HardwareCapabilities
    ): Pair<DvColorMode, String>? {
        return when (currentStrategy) {
            DvPipelineStrategy.NATIVE_DV_PASSTHROUGH -> when {
                detectedProfile == 7 && caps.codecSupportsHwDvP8 ->
                    DvColorMode.FORCE_P7_TO_P81 to "原生 P7 硬解异常，已自动切换为 P7→P8.1 杜比直通"
                detectedProfile == 5 && caps.supportsOpenGlEs3 ->
                    DvColorMode.FORCE_SDR_TONEMAP to "原生杜比 P5 硬解异常，已自动切换为 GPU 3D-LUT 重塑"
                else ->
                    DvColorMode.FORCE_BASE_HEVC to "原生杜比硬解异常，已自动回落为标准 HDR10 基础层硬解"
            }

            DvPipelineStrategy.DV_P7_TO_P81_CONVERSION ->
                DvColorMode.FORCE_BASE_HEVC to "杜比 P8.1 硬解异常，已自动回落为标准 HDR10 基础层硬解"

            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10,
            DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_SDR -> {
                // For Profile 5 (IPTPQc2), dropping the GPU shader to BASE_LAYER_HDR10 outputs raw green/purple!
                // Return null so AdaptivePlayerController falls back to software HEVC decode while keeping GPU 3D-LUT reshape.
                if (detectedProfile == 5) null
                else DvColorMode.FORCE_BASE_HEVC to "GPU 色彩管线异常，已自动切换为标准硬解直通"
            }

            DvPipelineStrategy.HDR10_TO_SDR_SHADER ->
                DvColorMode.FORCE_BASE_HEVC to "GPU 色彩管线异常，已自动切换为标准硬解直通"

            DvPipelineStrategy.BASE_LAYER_HDR10_PASSTHROUGH,
            DvPipelineStrategy.STANDARD_PASSTHROUGH -> null
        }
    }

    fun hasDolbyAtmosPassthrough(caps: HardwareCapabilities): Boolean {
        return AudioFormat.ENCODING_DOLBY_TRUEHD in caps.hdmiPassthroughEncodings ||
            AudioFormat.ENCODING_E_AC3_JOC in caps.hdmiPassthroughEncodings
    }
}
