package com.onetv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.onetv.model.MediaItemType
import com.onetv.ui.MainViewModel
import com.onetv.ui.common.AppIcons
import com.onetv.ui.common.formatEpisodeCode
import com.onetv.ui.components.LiveWallClockText
import com.onetv.ui.components.MediaSpecBadgesRow
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.TvFocusableBox
import com.onetv.ui.components.TvLandscapeCard
import com.onetv.ui.components.TvShimmerBlock
import com.onetv.ui.components.bringCardIntoViewOnFocus
import com.onetv.ui.components.formatDurationMs
import com.onetv.ui.components.tvHorizontalScrollEdgeFade
import com.onetv.ui.theme.OneTvColors
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import kotlinx.coroutines.launch

@Composable
fun ItemDetailScreen(viewModel: MainViewModel) {
    val state by viewModel.detailState.collectAsState()
    val servers by viewModel.settingsStore.servers.collectAsState()
    val settings by viewModel.settingsStore.settings.collectAsState()
    val skipConfigs by viewModel.settingsStore.skipConfigs.collectAsState()
    val item = state.item
    var showSkipEditor by remember(item?.id) { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val playButtonFocus = remember { FocusRequester() }
    val backButtonFocus = remember { FocusRequester() }
    val skipEditorFirstFocus = remember { FocusRequester() }
    val targetEpisodeFocus = remember { FocusRequester() }

    val isLoadingParentSeries = item != null && state.isLoading &&
        item.type == MediaItemType.EPISODE && !item.seriesId.isNullOrBlank()
    val isShowingSkeleton = item == null || isLoadingParentSeries

    BackHandler(enabled = showSkipEditor) {
        showSkipEditor = false
        requestFocusSafely(playButtonFocus)
    }

    LaunchedEffect(item?.id, isShowingSkeleton) {
        if (!isShowingSkeleton) {
            focusWhenPlaced(playButtonFocus)
        }
    }

    LaunchedEffect(showSkipEditor) {
        if (showSkipEditor) {
            focusWhenPlaced(skipEditorFirstFocus)
        }
    }

    if (item == null || isLoadingParentSeries) {
        DetailScreenSkeleton()
        return
    }

    val appCtx = LocalContext.current.applicationContext
    val isNarrowScreen = LocalConfiguration.current.screenWidthDp < 780
    val selectedSource = item.mediaSources.getOrNull(state.selectedSourceIndex)
        ?: item.mediaSources.firstOrNull()
    val seriesTargetEp = remember(item.type, state.resumeTargetEpisode, state.episodes) {
        if (item.type == MediaItemType.SERIES) {
            state.resumeTargetEpisode
                ?: state.episodes.firstOrNull { it.resumePositionMs > 5_000L }
                ?: state.episodes.firstOrNull { !it.isPlayed }
                ?: state.episodes.firstOrNull()
        } else null
    }
    val seriesPreferredSource = remember(seriesTargetEp?.id, seriesTargetEp?.mediaSources, settings.dvColorMode) {
        val epSources = seriesTargetEp?.mediaSources.orEmpty()
        if (epSources.isEmpty()) null else epSources.getOrNull(viewModel.pickDefaultSourceIndex(epSources))
    }
    val watchedCountInSeason = remember(state.episodes) { state.episodes.count { it.isPlayed } }
    val epPosInSeason = remember(state.episodes, seriesTargetEp?.id) {
        seriesTargetEp?.id?.let { tid -> state.episodes.indexOfFirst { it.id == tid } } ?: -1
    }
    val activeVideoSpec = selectedSource?.videoSpec
        ?: seriesPreferredSource?.videoSpec
        ?: seriesTargetEp?.videoSpec
        ?: item.videoSpec
    val activeAudioSpec = selectedSource?.audioStreams?.firstOrNull()
        ?: seriesPreferredSource?.audioStreams?.firstOrNull()
        ?: seriesTargetEp?.primaryAudioSpec
        ?: item.primaryAudioSpec
    val remainingMs = if (seriesTargetEp != null && seriesTargetEp.durationMs > 0L) {
        (seriesTargetEp.durationMs - seriesTargetEp.resumePositionMs).coerceAtLeast(0L)
    } else {
        (item.durationMs - item.resumePositionMs).coerceAtLeast(0L)
    }

    Box(modifier = Modifier.fillMaxSize().background(OneTvColors.BackgroundDeep)) {
        val backdrop = item.backdropUrl ?: item.posterUrl
        if (!backdrop.isNullOrBlank()) {
            val backdropReq = remember(backdrop) {
                ImageRequest.Builder(appCtx)
                    .data(backdrop)
                    .size(1280, 720)
                    .allowRgb565(true)
                    .build()
            }
            AsyncImage(
                model = backdropReq,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.42f,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0.0f to Color(0xF509090B),
                        0.55f to Color(0xDC09090B),
                        1.0f to Color(0x9909090B)
                    )
                )
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color(0x4009090B),
                        0.65f to Color(0xCC09090B),
                        1.0f to OneTvColors.BackgroundDeep
                    )
                )
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(26.dp)
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 48.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        TvActionButton(
                            text = "← 返回",
                            focusRequester = backButtonFocus,
                            compact = true,
                            onClick = { viewModel.navigateBack() },
                            modifier = Modifier.onKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                                    requestFocusSafely(playButtonFocus)
                                    true
                                } else false
                            }
                        )
                        if (state.isLoading) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    LiveWallClockText(
                        remainingDurationMs = remainingMs,
                        color = OneTvColors.TextSecondary,
                        fontSizeSp = 13
                    )
                }
            }

            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 48.dp, end = 40.dp),
                    horizontalArrangement = Arrangement.spacedBy(26.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Box(
                        modifier = Modifier
                            .width(if (isNarrowScreen) 140.dp else 200.dp)
                            .aspectRatio(2f / 3f)
                            .clip(RoundedCornerShape(14.dp))
                            .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(14.dp))
                            .background(OneTvColors.BackgroundElevated)
                    ) {
                        if (!item.posterUrl.isNullOrBlank()) {
                            val posterReq = remember(item.posterUrl) {
                                ImageRequest.Builder(appCtx)
                                    .data(item.posterUrl)
                                    .size(400, 600)
                                    .allowRgb565(true)
                                    .build()
                            }
                            AsyncImage(
                                model = posterReq,
                                contentDescription = item.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        }
                    }

                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                        var logoFailed by remember(item.logoUrl) { mutableStateOf(false) }
                        if (!item.logoUrl.isNullOrBlank() && !logoFailed) {
                            val logoReq = remember(item.logoUrl) {
                                ImageRequest.Builder(appCtx)
                                    .data(item.logoUrl)
                                    .size(640, 180)
                                    .build()
                            }
                            AsyncImage(
                                model = logoReq,
                                onError = { logoFailed = true },
                                contentDescription = item.title,
                                contentScale = ContentScale.Fit,
                                alignment = Alignment.CenterStart,
                                modifier = Modifier
                                    .height(64.dp)
                                    .fillMaxWidth(0.48f)
                            )
                        } else {
                            Text(
                                text = item.title,
                                color = Color.White,
                                fontSize = 34.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        if (item.originalTitle.isNotBlank() && item.originalTitle != item.title) {
                            Text(
                                text = item.originalTitle,
                                color = OneTvColors.TextMuted,
                                fontSize = 13.sp
                            )
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                            val metaParts = buildList {
                                item.productionYear?.let { add(it.toString()) }
                                item.communityRating?.takeIf { it > 0f }?.let { add("★ ${String.format("%.1f", it)}") }
                                if (item.runtimeMinutes > 0) add("${item.runtimeMinutes} 分钟")
                                item.officialRating?.takeIf { it.isNotBlank() }?.let { add(it) }
                                if (item.genres.isNotEmpty()) add(item.genres.take(4).joinToString(" / "))
                            }
                            if (metaParts.isNotEmpty()) {
                                Text(
                                    text = metaParts.joinToString("  ·  "),
                                    color = Color(0xFFD4D4D8),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                            }

                            MediaSpecBadgesRow(
                                videoSpec = activeVideoSpec,
                                audioSpec = activeAudioSpec,
                                serverName = if (servers.size > 1) item.serverName else ""
                            )
                        }

                        if (item.tagline.isNotBlank()) {
                            Text(
                                text = item.tagline,
                                color = OneTvColors.TextSecondary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                        }

                        if (item.overview.isNotBlank()) {
                            var expanded by remember(item.id) { mutableStateOf(false) }
                            var truncated by remember(item.overview) { mutableStateOf(false) }
                            Text(
                                text = item.overview,
                                color = OneTvColors.TextSecondary,
                                fontSize = 14.sp,
                                lineHeight = 22.sp,
                                maxLines = if (expanded) Int.MAX_VALUE else 3,
                                onTextLayout = { if (!expanded) truncated = it.hasVisualOverflow },
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.fillMaxWidth(0.95f)
                            )
                            if (truncated || expanded) {
                                TvActionButton(if (expanded) "收起简介" else "展开简介", compact = true,
                                    onClick = { expanded = !expanded })
                            }
                        }

                        // High-visibility Currently-Watching Episode Status Strip for TV Series
                        val epCode = seriesTargetEp?.let { ep ->
                            val showSeason = state.seasons.size > 1 || (ep.parentIndexNumber ?: 1) > 1
                            formatEpisodeCode(ep, includeSeason = showSeason)
                        }.orEmpty()
                        val hasSeriesMidProgress = seriesTargetEp != null &&
                            seriesTargetEp.resumePositionMs > 5_000L &&
                            (seriesTargetEp.durationMs <= 0L || seriesTargetEp.resumePositionMs < seriesTargetEp.durationMs - 15_000L)

                        if (item.type == MediaItemType.SERIES && seriesTargetEp != null) {
                            val seasonPrefix = seriesTargetEp.parentIndexNumber
                                ?.takeIf { state.seasons.size > 1 || it > 1 }
                                ?.let { "第${it}季 · " }
                                .orEmpty()
                            val epNumLabel = seriesTargetEp.indexNumber?.let { "第 $it 集" } ?: epCode.ifBlank { "当前集" }
                            val epTitleClean = seriesTargetEp.title
                                .takeIf { it.isNotBlank() && it != epNumLabel && it != "第${seriesTargetEp.indexNumber}集" }
                                ?.let { "「$it」" }
                                .orEmpty()
                            val progressFrac = when {
                                seriesTargetEp.durationMs > 0L && seriesTargetEp.resumePositionMs > 0L ->
                                    (seriesTargetEp.resumePositionMs.toFloat() / seriesTargetEp.durationMs.toFloat()).coerceIn(0f, 1f)
                                seriesTargetEp.playedPercentage > 0f -> (seriesTargetEp.playedPercentage / 100f).coerceIn(0f, 1f)
                                else -> 0f
                            }
                            val statusMeta = when {
                                hasSeriesMidProgress && seriesTargetEp.durationMs > 0L ->
                                    "已看 ${formatDurationMs(seriesTargetEp.resumePositionMs)} / ${formatDurationMs(seriesTargetEp.durationMs)} (${(progressFrac * 100).toInt()}%)"
                                hasSeriesMidProgress ->
                                    "已看至 ${formatDurationMs(seriesTargetEp.resumePositionMs)}"
                                epPosInSeason >= 0 && state.episodes.isNotEmpty() ->
                                    "本季第 ${epPosInSeason + 1}/${state.episodes.size} 集 · 已看 $watchedCountInSeason 集"
                                seriesTargetEp.runtimeMinutes > 0 ->
                                    "时长 ${seriesTargetEp.runtimeMinutes} 分钟"
                                else -> ""
                            }

                            Column(
                                modifier = Modifier
                                    .fillMaxWidth(0.92f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xCC181612))
                                    .border(1.dp, OneTvColors.AccentGold.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(7.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(5.dp))
                                                .background(OneTvColors.AccentGold)
                                                .padding(horizontal = 8.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = if (hasSeriesMidProgress) "当前在看" else "当前待看",
                                                color = OneTvColors.FocusInk,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                        Text(
                                            text = "$seasonPrefix$epNumLabel$epTitleClean",
                                            color = Color.White,
                                            fontSize = 14.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    if (statusMeta.isNotBlank()) {
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = statusMeta,
                                            color = OneTvColors.AccentGold,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1
                                        )
                                    }
                                }
                                if (hasSeriesMidProgress && progressFrac > 0.01f) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(Color(0x30FFFFFF))
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(progressFrac)
                                                .fillMaxHeight()
                                                .background(OneTvColors.AccentGold)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(4.dp))

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.horizontalScroll(rememberScrollState()).padding(6.dp).onKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
                                    if (!focusManager.moveFocus(FocusDirection.Up)) {
                                        requestFocusSafely(backButtonFocus)
                                    }
                                    true
                                } else false
                            }
                        ) {
                            val playText = when {
                                state.isSeasonLoading -> "正在加载剧集…"
                                item.type == MediaItemType.SERIES && state.selectedSeasonId != null && seriesTargetEp == null -> "重试加载本季"
                                item.type == MediaItemType.SERIES && hasSeriesMidProgress -> {
                                    val prefix = if (epCode.isNotBlank()) "继续播放 $epCode" else "继续播放"
                                    "$prefix · ${formatDurationMs(seriesTargetEp?.resumePositionMs ?: 0L)}"
                                }
                                item.type == MediaItemType.SERIES && epCode.isNotBlank() -> "播放 $epCode"
                                item.type == MediaItemType.SERIES -> "播放"
                                item.resumePositionMs > 5_000L -> "继续播放 ${formatDurationMs(item.resumePositionMs)}"
                                else -> "播放"
                            }
                            TvActionButton(
                                text = playText,
                                icon = Icons.Default.PlayArrow,
                                isPrimary = true,
                                focusRequester = playButtonFocus,
                                onClick = {
                                    if (state.isSeasonLoading) return@TvActionButton
                                if (item.type == MediaItemType.SERIES && state.selectedSeasonId != null && seriesTargetEp == null) {
                                    viewModel.selectSeasonInDetail(state.selectedSeasonId!!)
                                } else if (item.type == MediaItemType.SERIES && seriesTargetEp != null) {
                                        viewModel.startPlayback(
                                            item = seriesTargetEp,
                                            sourceIndex = -1,
                                            episodePlaylist = state.episodes,
                                            fromBeginning = !hasSeriesMidProgress
                                        )
                                    } else {
                                        viewModel.startPlayback(
                                            item = item,
                                            sourceIndex = state.selectedSourceIndex,
                                            episodePlaylist = state.episodes
                                        )
                                    }
                                }
                            )

                            if (item.type == MediaItemType.SERIES && hasSeriesMidProgress) {
                                TvActionButton(
                                    text = "本集从头",
                                    icon = AppIcons.Replay,
                                    onClick = {
                                        viewModel.startPlayback(
                                            item = seriesTargetEp ?: item,
                                            sourceIndex = -1,
                                            episodePlaylist = state.episodes,
                                            fromBeginning = true
                                        )
                                    }
                                )
                            } else if (item.resumePositionMs > 5_000L && item.type != MediaItemType.SERIES) {
                                TvActionButton(
                                    text = "从头播放",
                                    icon = AppIcons.Replay,
                                    onClick = {
                                        viewModel.startPlayback(
                                            item = item,
                                            sourceIndex = state.selectedSourceIndex,
                                            episodePlaylist = state.episodes,
                                            fromBeginning = true
                                        )
                                    }
                                )
                            }

                            TvActionButton(
                                text = if (item.isFavorite) "已收藏" else "收藏",
                                icon = if (item.isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                isSelected = item.isFavorite,
                                onClick = { viewModel.toggleDetailFavorite() }
                            )

                            TvActionButton(
                                text = if (item.isPlayed) "已看" else "标记已看",
                                icon = Icons.Default.CheckCircle,
                                isSelected = item.isPlayed,
                                onClick = { viewModel.toggleDetailPlayed() }
                            )

                            TvActionButton(
                                text = "片头片尾",
                                icon = AppIcons.SkipNext,
                                isSelected = showSkipEditor,
                                onClick = { showSkipEditor = !showSkipEditor }
                            )
                        }
                        }

                        if (item.mediaSources.size > 1) {
                            Spacer(Modifier.height(4.dp))
                            val sourceRowState = rememberLazyListState()
                            LazyRow(
                                state = sourceRowState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvHorizontalScrollEdgeFade(sourceRowState, fadeWidth = 18.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                itemsIndexed(item.mediaSources, key = { idx, src -> "${idx}_${src.id}" }) { idx, src ->
                                    val sizeGb = if (src.sizeBytes > 0) {
                                        String.format(" · %.1f GB", src.sizeBytes / 1_073_741_824.0)
                                    } else ""
                                    TvActionButton(
                                        text = "${src.name} (${src.videoSpec.dynamicRange.badge}$sizeGb)",
                                        compact = true,
                                        isSelected = idx == state.selectedSourceIndex,
                                        onClick = { viewModel.selectMediaSourceInDetail(idx) }
                                    )
                                }
                            }
                        }

                        if (showSkipEditor) {
                            val seriesKey = item.seriesId ?: item.id
                            val existing = skipConfigs[seriesKey]
                            var introSec by remember(seriesKey, showSkipEditor) { mutableIntStateOf(existing?.introSkipSec ?: 0) }
                            var outroSec by remember(seriesKey, showSkipEditor) { mutableIntStateOf(existing?.outroSkipSec ?: 0) }

                            Row(
                                modifier = Modifier
                                    .padding(horizontal = 8.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Color(0xFF16161A))
                                    .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(12.dp))
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("片头 ${introSec}s", color = Color.White, fontSize = 13.sp)
                                TvActionButton("-10s", focusRequester = skipEditorFirstFocus, compact = true, onClick = { introSec = (introSec - 10).coerceAtLeast(0) })
                                TvActionButton("+10s", compact = true, onClick = { introSec = (introSec + 10).coerceAtMost(300) })
                                Spacer(Modifier.width(6.dp))
                                Text("片尾 ${outroSec}s", color = Color.White, fontSize = 13.sp)
                                TvActionButton("-10s", compact = true, onClick = { outroSec = (outroSec - 10).coerceAtLeast(0) })
                                TvActionButton("+10s", compact = true, onClick = { outroSec = (outroSec + 10).coerceAtMost(300) })
                                TvActionButton(
                                    text = "保存",
                                    isPrimary = true,
                                    compact = true,
                                    onClick = {
                                        viewModel.saveSeriesSkip(seriesKey, introSec, outroSec)
                                        showSkipEditor = false
                                        requestFocusSafely(playButtonFocus)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            if (item.type == MediaItemType.SERIES) {
                if (state.seasons.isNotEmpty()) {
                    item {
                        val seasonRowState = rememberLazyListState()
                        LazyRow(
                            state = seasonRowState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 40.dp)
                                .tvHorizontalScrollEdgeFade(seasonRowState, fadeWidth = 18.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(state.seasons, key = { it.id }) { season ->
                                val isWatchingSeason = seriesTargetEp != null && (
                                    (!seriesTargetEp.seasonId.isNullOrBlank() && seriesTargetEp.seasonId == season.id) ||
                                        (seriesTargetEp.parentIndexNumber != null && season.indexNumber == seriesTargetEp.parentIndexNumber)
                                    )
                                val seasonLabel = if (state.seasons.size > 1 && isWatchingSeason) {
                                    "${season.title} · 在看"
                                } else {
                                    season.title
                                }
                                TvActionButton(
                                    text = seasonLabel,
                                    compact = true,
                                    isSelected = season.id == state.selectedSeasonId,
                                    onClick = { viewModel.selectSeasonInDetail(season.id) }
                                )
                            }
                        }
                    }
                }

                if (state.isSeasonLoading) {
                item {
                    Row(Modifier.padding(horizontal = 48.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        repeat(3) { TvShimmerBlock(Modifier.weight(1f).height(110.dp)) }
                    }
                }
            } else if (state.episodes.isEmpty() && state.selectedSeasonId != null) {
                item { TvActionButton("未获取到剧集 · 重试", modifier = Modifier.padding(horizontal = 48.dp),
                    onClick = { viewModel.selectSeasonInDetail(state.selectedSeasonId!!) }) }
            } else if (state.episodes.isNotEmpty()) {
                    item {
                        val episodeListState = rememberLazyListState()
                        val targetEpId = seriesTargetEp?.id
                        val targetIdx = remember(state.episodes, targetEpId) {
                            if (targetEpId != null) state.episodes.indexOfFirst { it.id == targetEpId } else -1
                        }
                        val watchedCount = remember(state.episodes) {
                            state.episodes.count { it.isPlayed }
                        }
                        LaunchedEffect(state.selectedSeasonId, state.episodes.size, targetEpId) {
                            runCatching {
                                if (targetIdx >= 0) {
                                    episodeListState.scrollToItem((targetIdx - 1).coerceAtLeast(0))
                                } else {
                                    episodeListState.scrollToItem(0)
                                }
                            }
                        }

                        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 48.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Text(
                                        text = "剧集 (${state.episodes.size})",
                                        color = Color.White,
                                        fontSize = 18.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    if (watchedCount > 0) {
                                        Text(
                                            text = "已看 $watchedCount/${state.episodes.size} 集",
                                            color = OneTvColors.TextSecondary,
                                            fontSize = 12.sp
                                        )
                                    }
                                    if (seriesTargetEp != null) {
                                        val curEpShort = when {
                                            seriesTargetEp.parentIndexNumber != null && seriesTargetEp.indexNumber != null &&
                                                (state.seasons.size > 1 || seriesTargetEp.parentIndexNumber > 1) ->
                                                "S${seriesTargetEp.parentIndexNumber}E${seriesTargetEp.indexNumber}"
                                            seriesTargetEp.indexNumber != null -> "第 ${seriesTargetEp.indexNumber} 集"
                                            else -> seriesTargetEp.title
                                        }
                                        val curProg = if (seriesTargetEp.resumePositionMs > 5_000L) {
                                            " · 已看 ${formatDurationMs(seriesTargetEp.resumePositionMs)}"
                                        } else ""
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(50))
                                                .background(OneTvColors.AccentGold.copy(alpha = 0.22f))
                                                .border(1.dp, OneTvColors.AccentGold.copy(alpha = 0.7f), RoundedCornerShape(50))
                                                .padding(horizontal = 10.dp, vertical = 3.dp)
                                        ) {
                                            Text(
                                                text = "当前所在：$curEpShort$curProg",
                                                color = OneTvColors.AccentGold,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                        }
                                    }
                                }

                                if (targetIdx >= 0 && state.episodes.size > 3) {
                                    TvActionButton(
                                        text = "定位当前集",
                                        icon = AppIcons.MyLocation,
                                        compact = true,
                                        onClick = {
                                            coroutineScope.launch {
                                                runCatching {
                                                    episodeListState.animateScrollToItem((targetIdx - 1).coerceAtLeast(0))
                                                }
                                                focusWhenPlaced(targetEpisodeFocus)
                                            }
                                        }
                                    )
                                }
                            }
                            val jumpTargets = remember(state.episodes) {
                                if (state.episodes.size <= 30) emptyMap() else
                                    (state.episodes.indices step 20).associate { state.episodes[it].id to FocusRequester() }
                            }
                            if (jumpTargets.isNotEmpty()) {
                                LazyRow(contentPadding = PaddingValues(horizontal = 48.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    items((state.episodes.size + 19) / 20) { group ->
                                        val first = group * 20
                                        val last = minOf(first + 19, state.episodes.lastIndex)
                                        val start = state.episodes[first]
                                        val from = start.indexNumber ?: (first + 1)
                                        val to = state.episodes[last].indexNumber ?: (last + 1)
                                        TvActionButton("$from–$to 集", compact = true, isSelected = targetIdx in first..last,
                                            onClick = {
                                                coroutineScope.launch {
                                                    episodeListState.scrollToItem(first)
                                                    val focus = if (first == targetIdx) targetEpisodeFocus else jumpTargets.getValue(start.id)
                                                    focusWhenPlaced(focus)
                                                }
                                            })
                                    }
                                }
                            }
                            LazyRow(
                                state = episodeListState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 38.dp)
                                    .tvHorizontalScrollEdgeFade(episodeListState, fadeWidth = 22.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                items(state.episodes, key = { it.id }, contentType = { "episode_card" }) { ep ->
                                    val isCurrentTarget = targetEpId != null && ep.id == targetEpId
                                    val epNumTag = when {
                                        ep.indexNumber != null && state.seasons.size > 1 && ep.parentIndexNumber != null ->
                                            "S${ep.parentIndexNumber}E${String.format("%02d", ep.indexNumber)}"
                                        ep.indexNumber != null -> "第 ${ep.indexNumber} 集"
                                        else -> ""
                                    }
                                    val epCleanTitle = ep.title
                                        .takeIf { it.isNotBlank() && it != "第${ep.indexNumber}集" && it != "第 ${ep.indexNumber} 集" }
                                    val cardTitle = when {
                                        epNumTag.isNotBlank() && epCleanTitle != null -> "$epNumTag · $epCleanTitle"
                                        epNumTag.isNotBlank() -> epNumTag
                                        else -> ep.title
                                    }
                                    val highlightLabel = if (ep.resumePositionMs > 5_000L) "当前在看" else "当前待看"
                                    TvLandscapeCard(
                                        item = ep,
                                        focusRequester = if (isCurrentTarget) targetEpisodeFocus else jumpTargets[ep.id],
                                        showServerTag = false,
                                        isHighlighted = isCurrentTarget,
                                        episodeCodeOverride = epNumTag,
                                        highlightBadgeText = highlightLabel,
                                        titleOverride = cardTitle,
                                        subtitleOverride = ep.overview.ifBlank { "${ep.runtimeMinutes} 分钟" },
                                        onClick = {
                                            viewModel.startPlayback(
                                                item = ep,
                                                sourceIndex = -1,
                                                episodePlaylist = state.episodes
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (item.people.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.padding(horizontal = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("演职员", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                            Text("点击任意影人可查看其参演作品", color = OneTvColors.TextMuted, fontSize = 12.sp)
                        }
                        val castRowState = rememberLazyListState()
                        LazyRow(
                            state = castRowState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 38.dp)
                                .tvHorizontalScrollEdgeFade(castRowState, fadeWidth = 22.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            itemsIndexed(
                                items = item.people,
                                key = { idx, p -> "${idx}_${p.id}_${p.type}" },
                                contentType = { _, _ -> "cast_member" }
                            ) { _, person ->
                                var castFocused by remember { mutableStateOf(false) }
                                TvFocusableBox(
                                    onClick = { viewModel.searchByPerson(person.name, person.id, item.serverId) },
                                    onFocusStateChanged = { castFocused = it },
                                    shape = RoundedCornerShape(14.dp),
                                    backgroundColor = Color(0x10FFFFFF),
                                    focusedBackgroundColor = Color(0x24FFFFFF),
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedBorderColor = Color.White,
                                    contentPadding = PaddingValues(12.dp),
                                    modifier = Modifier
                                        .width(120.dp)
                                        .bringCardIntoViewOnFocus(
                                            cardFocused = castFocused,
                                            extraTopDp = 8.dp,
                                            extraBottomDp = 8.dp,
                                            extraHorizontalDp = 34.dp
                                        )
                                ) { isFocused ->
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(72.dp)
                                                .clip(CircleShape)
                                                .background(Color(0xFF1F1F25)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (!person.imageUrl.isNullOrBlank()) {
                                                val avatarReq = remember(person.imageUrl) {
                                                    ImageRequest.Builder(appCtx)
                                                        .data(person.imageUrl)
                                                        .size(160, 160)
                                                        .allowRgb565(true)
                                                        .build()
                                                }
                                                AsyncImage(
                                                    model = avatarReq,
                                                    contentDescription = person.name,
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            } else {
                                                Icon(
                                                    imageVector = Icons.Default.Person,
                                                    contentDescription = null,
                                                    tint = OneTvColors.TextMuted,
                                                    modifier = Modifier.size(30.dp)
                                                )
                                            }
                                        }
                                        Spacer(Modifier.height(8.dp))
                                        Text(
                                            text = person.name,
                                            color = Color.White,
                                            fontSize = 12.sp,
                                            fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = if (isFocused) "查看全部作品" else person.role.ifBlank { person.type },
                                            color = if (isFocused) OneTvColors.AccentGold else OneTvColors.TextMuted,
                                            fontSize = 11.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailScreenSkeleton() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(horizontal = 48.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.spacedBy(26.dp)
    ) {
        TvShimmerBlock(modifier = Modifier.width(86.dp).height(34.dp), shape = RoundedCornerShape(50))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(34.dp),
            verticalAlignment = Alignment.Top
        ) {
            TvShimmerBlock(modifier = Modifier.width(200.dp).aspectRatio(2f / 3f), shape = RoundedCornerShape(14.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                TvShimmerBlock(modifier = Modifier.width(260.dp).height(44.dp), shape = RoundedCornerShape(8.dp))
                TvShimmerBlock(modifier = Modifier.width(360.dp).height(18.dp), shape = RoundedCornerShape(6.dp))
                TvShimmerBlock(modifier = Modifier.fillMaxWidth(0.85f).height(64.dp), shape = RoundedCornerShape(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvShimmerBlock(modifier = Modifier.width(160.dp).height(42.dp), shape = RoundedCornerShape(50))
                    TvShimmerBlock(modifier = Modifier.width(110.dp).height(42.dp), shape = RoundedCornerShape(50))
                    TvShimmerBlock(modifier = Modifier.width(96.dp).height(42.dp), shape = RoundedCornerShape(50))
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            repeat(4) {
                TvShimmerBlock(modifier = Modifier.width(256.dp).aspectRatio(16f / 9f), shape = RoundedCornerShape(12.dp))
            }
        }
    }
}
