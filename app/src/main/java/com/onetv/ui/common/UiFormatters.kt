package com.onetv.ui.common

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.onetv.model.AudioPassthroughMode
import com.onetv.model.DvColorMode
import com.onetv.model.MediaItemModel

enum class CatalogSortOption(val queryKey: String, val label: String) {
    DATE_CREATED("DateCreated,SortName", "最新添加"),
    RECENT_PLAYED("RECENT_PLAYED", "播放记录"),
    COMMUNITY_RATING("CommunityRating,DateCreated", "高分优先"),
    PRODUCTION_YEAR("ProductionYear,SortName", "按年份"),
    SORT_NAME("SortName", "名称 A-Z")
}

enum class CatalogFilterOption(val queryKey: String, val label: String) {
    ALL("ALL", "全部"),
    UNPLAYED("UNPLAYED", "未观看"),
    UHD_4K("4K", "4K 超清"),
    FAVORITE("FAVORITE", "已收藏")
}

object UiPresets {
    val CORE_DV_MODES: List<Pair<DvColorMode, String>> = listOf(
        DvColorMode.AUTO_ADAPTIVE to "自动适配（推荐）",
        DvColorMode.FORCE_SDR_TONEMAP to "SDR 柔和映射",
        DvColorMode.FORCE_BASE_HEVC to "仅解基础层 HDR10"
    )

    val CORE_AUDIO_MODES: List<AudioPassthroughMode> = listOf(
        AudioPassthroughMode.PCM_DECODE,
        AudioPassthroughMode.AUTO_HDMI,
        AudioPassthroughMode.PCM_MULTICHANNEL
    )

    val EXPOSURE_PRESETS: List<Pair<Float, String>> = listOf(
        0.88f to "柔和暗房",
        1.00f to "标准自然",
        1.15f to "客厅提亮"
    )

    val EXPOSURE_PRESETS_DETAILED: List<Pair<Float, String>> = listOf(
        0.88f to "柔和暗房 (88%)",
        1.00f to "标准自然 (100%)",
        1.15f to "客厅提亮 (115%)"
    )

    val SDR_TARGET_NITS_PRESETS: List<Float> = listOf(160f, 203f, 250f)

    val OVERSCAN_OPTIONS: List<Pair<Int, String>> = listOf(
        0 to "0% 关闭",
        2 to "2% 轻微",
        4 to "4% 标准",
        6 to "6% 宽边距"
    )

    val SUBTITLE_COLOR_PRESETS: List<Pair<Long, String>> = listOf(
        0xFFFFFFFFL to "柔和白",
        0xFFFFE082L to "暖黄"
    )

    val AUDIO_BOOST_PRESETS: List<Pair<Int, String>> = listOf(
        100 to "关闭",
        140 to "适中",
        200 to "强效"
    )

    val PLAYBACK_SPEED_PRESETS: List<Float> = listOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 2.5f)
}

/**
 * Formats an episode label consistently across ViewModel, Player OSD, DetailScreen, and cards.
 */
fun formatEpisodeCode(
    ep: MediaItemModel,
    fallbackIndex: Int? = null,
    includeSeason: Boolean = true,
    zeroPadEpisode: Boolean = false
): String {
    val epNum = ep.indexNumber ?: fallbackIndex
    val sNum = ep.parentIndexNumber
    return when {
        includeSeason && sNum != null && epNum != null -> {
            if (zeroPadEpisode) "S${sNum}E${String.format("%02d", epNum)}" else "S${sNum}E${epNum}"
        }
        epNum != null -> "第${epNum}集"
        else -> ""
    }
}

/**
 * Computes TV overscan safe-area padding proportional to the actual display logical dp size
 * (each side receives `percent / 2` of the screen dimension).
 */
fun calculateOverscanPadding(
    overscanPercent: Int,
    screenWidthDp: Int,
    screenHeightDp: Int
): Pair<Dp, Dp> {
    val pct = overscanPercent.coerceIn(0, 8)
    if (pct == 0) return 0.dp to 0.dp
    val w = screenWidthDp.coerceAtLeast(320)
    val h = screenHeightDp.coerceAtLeast(240)
    val horiz = (w * (pct / 200f)).dp
    val vert = (h * (pct / 200f)).dp
    return horiz to vert
}
