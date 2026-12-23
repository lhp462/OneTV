package com.onetv.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

const val SERVER_SCOPE_ALL = "__ALL__"

@Serializable
enum class ServerType(val displayLabel: String) {
    EMBY("Emby"),
    JELLYFIN("Jellyfin"),
    WEBDAV("WebDAV"),
    SMB("SMB"),
    LOCAL("本地存储")
}

@Immutable
@Serializable
data class MediaServerConfig(
    val id: String,
    val name: String,
    val type: ServerType,
    val baseUrl: String,
    val username: String = "",
    val password: String = "",
    val accessToken: String = "",
    val userId: String = "",
    val deviceId: String = "onetv-android-tv",
    val shareName: String = "",
    val rootPath: String = "/",
    val isDefaultHome: Boolean = false,
    val hiddenLibraryIds: List<String> = emptyList(),
    val sortOrder: Int = 0
) {
    fun withoutSecrets(): MediaServerConfig = copy(password = "", accessToken = "")
}

@Immutable
@Serializable
data class MediaLibraryView(
    val id: String,
    val serverId: String,
    val serverName: String,
    val serverType: ServerType,
    val name: String,
    val collectionType: String = "mixed",
    val imageUrl: String? = null,
    val backdropUrl: String? = null,
    val itemCount: Int = 0
)

@Serializable
enum class MediaItemType {
    MOVIE,
    SERIES,
    SEASON,
    EPISODE,
    BOXSET,
    FOLDER,
    VIDEO_FILE
}

@Serializable
enum class DynamicRangeType(val badge: String) {
    DOLBY_VISION_P5("DoVi P5"),
    DOLBY_VISION_P7("DoVi P7"),
    DOLBY_VISION_P8("DoVi P8"),
    DOLBY_VISION("DoVi"),
    HDR10_PLUS("HDR10+"),
    HDR10("HDR10"),
    HLG("HLG"),
    SDR("SDR")
}

@Immutable
@Serializable
data class VideoStreamSpec(
    val width: Int = 0,
    val height: Int = 0,
    val codec: String = "",
    val profile: String = "",
    val dynamicRange: DynamicRangeType = DynamicRangeType.SDR,
    val dvProfile: Int? = null,
    val dvLevel: Int? = null,
    val dvBlCompatId: Int? = null,
    val bitDepth: Int = 8,
    val bitrateBps: Long = 0L,
    val frameRate: Float = 0f,
    val container: String = "",
    val colorSpace: String = "",
    val colorTransfer: String = "",
    val colorPrimaries: String = ""
) {
    val resolutionBadge: String
        get() = when {
            width >= 7600 || height >= 4300 -> "8K"
            width >= 3800 || height >= 2100 -> "4K"
            width >= 2500 || height >= 1400 -> "2K"
            width >= 1900 || height >= 1000 -> "1080P"
            width >= 1200 || height >= 700 -> "720P"
            width > 0 -> "${height}P"
            else -> ""
        }

    val codecBadge: String
        get() = when (codec.lowercase()) {
            "hevc", "h265" -> "HEVC"
            "av1" -> "AV1"
            "h264", "avc" -> "AVC"
            "vp9" -> "VP9"
            else -> codec.uppercase()
        }

    companion object {
        val EMPTY = VideoStreamSpec()
    }
}

@Immutable
@Serializable
data class AudioStreamSpec(
    val index: Int = 0,
    val title: String = "",
    val language: String = "",
    val codec: String = "",
    val profile: String = "",
    val channels: Int = 2,
    val channelLayout: String = "",
    val sampleRate: Int = 48000,
    val bitrateBps: Long = 0L,
    val isDefault: Boolean = false
) {
    val displayBadge: String
        get() {
            val lowerProfile = profile.lowercase()
            val lowerTitle = title.lowercase()
            val lowerCodec = codec.lowercase()
            val atmos = "atmos" in lowerProfile || "atmos" in lowerTitle || "joc" in lowerProfile
            val base = when {
                lowerCodec == "truehd" && atmos -> "TrueHD Atmos"
                lowerCodec == "truehd" -> "TrueHD"
                (lowerCodec == "eac3" || lowerCodec == "ec-3") && atmos -> "Atmos"
                lowerCodec == "eac3" || lowerCodec == "ec-3" -> "DD+"
                lowerCodec == "ac3" -> "AC3"
                lowerCodec.startsWith("dts") && "ma" in lowerProfile -> "DTS-HD"
                lowerCodec.startsWith("dts") && "x" in lowerProfile -> "DTS:X"
                lowerCodec.startsWith("dts") -> "DTS"
                lowerCodec == "flac" -> "FLAC"
                lowerCodec == "aac" -> "AAC"
                else -> codec.uppercase()
            }
            val ch = when (channels) {
                8 -> "7.1"
                6 -> "5.1"
                2 -> "2.0"
                1 -> "1.0"
                else -> if (channels > 0) "${channels}ch" else ""
            }
            return when {
                base.isNotEmpty() && ch.isNotEmpty() -> "$base $ch"
                base.isNotEmpty() -> base
                else -> ch
            }
        }
}

@Immutable
@Serializable
data class ExternalSubtitleStream(
    val index: Int = -1,
    val title: String,
    val language: String = "zh",
    val codec: String = "srt",
    val url: String,
    val isExternal: Boolean = true,
    val isForced: Boolean = false
)

@Immutable
@Serializable
data class MediaSourceVersion(
    val id: String,
    val name: String,
    val path: String = "",
    val streamUrl: String,
    val container: String = "mkv",
    val sizeBytes: Long = 0L,
    val bitrateBps: Long = 0L,
    val httpHeaders: Map<String, String> = emptyMap(),
    val videoSpec: VideoStreamSpec = VideoStreamSpec.EMPTY,
    val audioStreams: List<AudioStreamSpec> = emptyList(),
    val subtitleStreams: List<ExternalSubtitleStream> = emptyList()
)

@Immutable
@Serializable
data class CastMemberModel(
    val id: String = "",
    val name: String,
    val role: String = "",
    val type: String = "Actor",
    val imageUrl: String? = null
)

@Immutable
@Serializable
data class ChapterMarker(
    val name: String,
    val startPositionMs: Long,
    val markerType: String = "Chapter"
)

@Immutable
@Serializable
data class MediaItemModel(
    val id: String,
    val serverId: String,
    val serverName: String = "",
    val serverType: ServerType,
    val title: String,
    val originalTitle: String = "",
    val type: MediaItemType,
    val overview: String = "",
    val tagline: String = "",
    val productionYear: Int? = null,
    val communityRating: Float? = null,
    val officialRating: String? = null,
    val genres: List<String> = emptyList(),
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val thumbUrl: String? = null,
    val runtimeTicks: Long = 0L,
    val playbackPositionTicks: Long = 0L,
    val playedPercentage: Float = 0f,
    val lastPlayedEpochMs: Long = 0L,
    val dateAddedEpochMs: Long = 0L,
    val isPlayed: Boolean = false,
    val isFavorite: Boolean = false,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonId: String? = null,
    val seasonName: String? = null,
    val parentIndexNumber: Int? = null,
    val indexNumber: Int? = null,
    val videoSpec: VideoStreamSpec = VideoStreamSpec.EMPTY,
    val primaryAudioSpec: AudioStreamSpec? = null,
    val mediaSources: List<MediaSourceVersion> = emptyList(),
    val people: List<CastMemberModel> = emptyList(),
    val chapters: List<ChapterMarker> = emptyList(),
    val directPath: String? = null
) {
    val runtimeMinutes: Int
        get() = (runtimeTicks / 600_000_000L).toInt()

    val resumePositionMs: Long
        get() = playbackPositionTicks / 10_000L

    val durationMs: Long
        get() = runtimeTicks / 10_000L
}

@Serializable
enum class DvColorMode(val label: String, val description: String) {
    AUTO_ADAPTIVE(
        "自动适配",
        "自动识别设备能力：P7/P8 提取 HDR10 硬解直通，P5 经 GPU RPU 重塑输出，杜绝画面泛绿"
    ),
    FORCE_SDR_TONEMAP(
        "映射至 SDR",
        "统一通过 GPU RPU 重塑与 BT.2390 动态色调映射输出标准 BT.709 色彩"
    ),
    FORCE_HDR10_OUTPUT(
        "映射至 HDR10",
        "将杜比视界片源统一转换为标准 10-bit HDR10 输出"
    ),
    FORCE_P7_TO_P81(
        "原盘 P7 转 P8.1",
        "实时剥离蓝光原盘 EL 增强层并重写为 Profile 8.1"
    ),
    FORCE_BASE_HEVC(
        "仅解基础层",
        "剥离杜比动态元数据，仅以标准 HEVC 硬解输出"
    ),
    FORCE_NATIVE_DV(
        "原生杜比直通",
        "仅适用于具备正版杜比授权芯片的电视与盒子"
    )
}

@Serializable
enum class TonemapCurve(val label: String, val shaderId: Int) {
    BT2390_EETF("BT.2390 标准", 0),
    HABLE_FILMIC("Hable 胶片", 1),
    MOBIUS("Mobius 柔和高光", 2),
    REINHARD("Reinhard 通透", 3)
}

@Serializable
enum class AudioPassthroughMode(val label: String) {
    PCM_DECODE("电视扬声器 (PCM 2.0)"),
    PCM_MULTICHANNEL("多声道 PCM (5.1/7.1)"),
    AUTO_HDMI("回音壁 / 功放源码直通"),
    FORCE_PASSTHROUGH("强制源码直通")
}

@Serializable
enum class VideoAspectMode(val label: String) {
    FIT("原始比例"),
    ZOOM("裁剪铺满"),
    STRETCH("拉伸全屏"),
    RATIO_16_9("16:9"),
    RATIO_21_9("21:9")
}

@Immutable
@Serializable
data class PerSeriesSkipConfig(
    val seriesId: String,
    val introSkipSec: Int = 0,
    val outroSkipSec: Int = 0
)

@Serializable
enum class GpuSamplerMode(val label: String) {
    AUTO("自动"),
    EXT_YUV_RAW("EXT_YUV 原始采样"),
    OES_INVERSE_CSC("OES 逆矩阵兼容")
}

@Serializable
enum class DetailEnhancementLevel(val label: String, val casStrength: Float) {
    OFF("关闭", 0.0f),
    STANDARD("标准", 0.060f),
    VIVID("清晰", 0.095f)
}

@Serializable
enum class AutoFrameRateMode(val label: String) {
    SEAMLESS("自动无缝"),
    ALWAYS("强制匹配"),
    OFF("关闭")
}

@Immutable
@Serializable
data class PlayerSettings(
    val selectedServerScope: String = SERVER_SCOPE_ALL,
    val dvColorMode: DvColorMode = DvColorMode.AUTO_ADAPTIVE,
    val tonemapCurve: TonemapCurve = TonemapCurve.BT2390_EETF,
    val gpuSamplerMode: GpuSamplerMode = GpuSamplerMode.AUTO,
    val swapUvChroma: Boolean = false,
    val maliPerformanceCap1080p: Boolean = true,
    val toneExposureGain: Float = 1.00f,
    val sdrTargetPeakNits: Float = 203f,
    /** 0f = 自动跟随显示面板 EDID 峰值（钳位至 400..4000 nits，无上报时默认 1000 nits） */
    val hdrTargetPeakNits: Float = 0f,
    val saturation: Float = 1.0f,
    val contrast: Float = 1.0f,
    val detailEnhancement: DetailEnhancementLevel = DetailEnhancementLevel.STANDARD,
    val autoFrameRateMode: AutoFrameRateMode = AutoFrameRateMode.SEAMLESS,
    val preferHardwareDecode: Boolean = true,
    val audioOutputMode: AudioPassthroughMode = AudioPassthroughMode.PCM_DECODE,
    val audioBoostPercent: Int = 100,
    val audioDelayMs: Int = 0,
    val overscanMarginPercent: Int = 0,
    val smoothUi: Boolean = false,
    val largeUiText: Boolean = false,
    val densePosters: Boolean = false,
    val dynamicBackdrop: Boolean = true,
    val subtitleSizeSp: Float = 26f,
    val subtitleBottomMarginPercent: Int = 8,
    val subtitleBgOpacity: Float = 0.45f,
    val subtitleColorHex: Long = 0xFFFFFFFFL,
    val filterPgsTopSubtitles: Boolean = false,
    val autoSkipIntro: Boolean = true,
    val autoPlayNextEpisode: Boolean = true,
    val resumeFirst: Boolean = false,
    val defaultIntroSkipSec: Int = 0,
    val defaultOutroSkipSec: Int = 0,
    val glassUiEnabled: Boolean = true,
    val tmdbApiKey: String = "",
    val bufferMaxMs: Int = 50_000
)

@Immutable
@Serializable
data class LocalWatchHistoryEntry(
    val itemId: String,
    val serverId: String,
    val serverName: String = "",
    val serverType: ServerType = ServerType.EMBY,
    val itemType: MediaItemType = MediaItemType.MOVIE,
    val title: String,
    val subtitle: String = "",
    val seriesId: String? = null,
    val seriesName: String? = null,
    val parentIndexNumber: Int? = null,
    val indexNumber: Int? = null,
    val dynamicRange: DynamicRangeType = DynamicRangeType.SDR,
    val posterUrl: String? = null,
    val backdropUrl: String? = null,
    val thumbUrl: String? = null,
    val streamUrl: String = "",
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtEpochMs: Long
)
