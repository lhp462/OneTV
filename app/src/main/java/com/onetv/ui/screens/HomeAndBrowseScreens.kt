package com.onetv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed as rowItemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.onetv.data.repo.CatalogSortHelper
import com.onetv.data.repo.HomeDashboardData
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaLibraryView
import com.onetv.model.MediaServerConfig
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.model.ServerType
import com.onetv.ui.MainViewModel
import com.onetv.ui.CatalogFailure
import com.onetv.ui.NavTab
import com.onetv.ui.common.AppIcons
import com.onetv.ui.common.CatalogFilterOption
import com.onetv.ui.common.CatalogSortOption
import com.onetv.ui.components.LiveWallClockText
import com.onetv.ui.components.MediaSpecBadgesRow
import com.onetv.ui.components.SpecBadgePill
import com.onetv.ui.components.TvConfirmDialog
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.TvFocusableBox
import com.onetv.ui.components.TvLandscapeCard
import com.onetv.ui.components.TvLibraryCoverCard
import com.onetv.ui.components.TvPosterCard
import com.onetv.ui.components.TvShimmerBlock
import com.onetv.ui.components.tvHorizontalScrollEdgeFade
import com.onetv.ui.components.tvTopScrollEdgeFade
import com.onetv.ui.theme.OneTvColors
import com.onetv.ui.theme.LocalBrowsingStyle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

fun Modifier.escapeUpToTopNav(
    focusManager: FocusManager,
    topNavFocusRequester: FocusRequester?
): Modifier = this.onKeyEvent { event ->
    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionUp) {
        val moved = focusManager.moveFocus(FocusDirection.Up)
        if (!moved && topNavFocusRequester != null) {
            runCatching { topNavFocusRequester.requestFocus() }
        }
        true
    } else {
        false
    }
}

fun requestFocusSafely(requester: FocusRequester?): Boolean {
    if (requester == null) return false
    return runCatching { requester.requestFocus() }.getOrDefault(false)
}

// Lazy items can be composed before their focus node is placed. Retry within a bounded frame window.
internal suspend fun focusWhenPlaced(requester: FocusRequester?, canFocus: () -> Boolean = { true }): Boolean {
    repeat(6) {
        withFrameNanos { }
        if (!canFocus()) return false
        if (requestFocusSafely(requester)) return true
    }
    return false
}

/**
 * Floating translucent tvOS / Infuse style top navigation bar.
 * Sits cleanly over full-bleed cinema backdrops without cutting off the top of the screen.
 */
@Composable
fun OneTvTopNavBar(
    selectedTab: NavTab?,
    servers: List<MediaServerConfig>,
    selectedScope: String,
    onSelectTab: (NavTab) -> Unit,
    onOpenServerSwitcher: () -> Unit,
    onOpenQrModal: () -> Unit,
    onRefresh: () -> Unit,
    hasAppUpdate: Boolean = false,
    activeTabFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null,
    onFocusPresenceChanged: ((Boolean) -> Unit)? = null
) {
    val focusManager = LocalFocusManager.current
    val compactNav = LocalConfiguration.current.screenWidthDp < 960
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .onFocusChanged { onFocusPresenceChanged?.invoke(it.hasFocus) }
            .background(
                Brush.verticalGradient(
                    0.0f to Color(0xCC09090B),
                    0.68f to Color(0x5509090B),
                    1.0f to Color.Transparent
                )
            )
            .padding(horizontal = if (compactNav) 24.dp else 48.dp, vertical = 20.dp)
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                    if (!requestFocusSafely(contentEntryFocusRequester)) {
                        focusManager.moveFocus(FocusDirection.Down)
                    }
                    true
                } else {
                    false
                }
            },
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left: Minimalist Brand Wordmark + Multi-Server Switcher Pill
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compactNav) 8.dp else 14.dp)
        ) {
            if (!compactNav) {
                Text(
                    text = "OneTV",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp
                )
            }

            val scopeLabel = when {
                servers.isEmpty() -> "添加媒体源"
                selectedScope == SERVER_SCOPE_ALL && servers.size > 1 -> "全部服务器 (${servers.size})"
                else -> servers.firstOrNull { it.id == selectedScope }?.name
                    ?: servers.first().name
            }

            TvFocusableBox(
                onClick = onOpenServerSwitcher,
                shape = RoundedCornerShape(50),
                focusScale = 1.04f,
                backgroundColor = Color(0x22FFFFFF),
                focusedBackgroundColor = OneTvColors.FocusFill,
                unfocusedBorderColor = Color(0x1CFFFFFF),
                focusedBorderWidth = 0.dp,
                contentPadding = PaddingValues(horizontal = if (compactNav) 10.dp else 13.dp, vertical = 6.dp),
                modifier = Modifier.widthIn(max = if (compactNav) 168.dp else 240.dp)
            ) { isFocused ->
                val fg = if (isFocused) OneTvColors.FocusInk else Color(0xFFE4E4E7)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (servers.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (isFocused) OneTvColors.FocusInk else OneTvColors.StatusOnline
                                )
                        )
                    }
                    Text(
                        text = scopeLabel,
                        color = fg,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Icon(
                        imageVector = Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(15.dp)
                    )
                }
            }
        }

        // Center: Floating Smoked-Glass Segmented Capsule
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .background(Color(0xA6141418))
                .border(1.dp, Color(0x1CFFFFFF), RoundedCornerShape(50))
                .padding(horizontal = 5.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (compactNav) 2.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val effectiveSelectedTab = selectedTab ?: NavTab.HOME
            NavTab.entries.forEach { tab ->
                val selected = effectiveSelectedTab == tab
                TvFocusableBox(
                    onClick = { onSelectTab(tab) },
                    focusRequester = if (selected) activeTabFocusRequester else null,
                    shape = RoundedCornerShape(50),
                    focusScale = 1.03f,
                    backgroundColor = if (selected) Color(0x28FFFFFF) else Color.Transparent,
                    focusedBackgroundColor = OneTvColors.FocusFill,
                    unfocusedBorderColor = Color.Transparent,
                    focusedBorderWidth = 0.dp,
                    contentPadding = PaddingValues(horizontal = if (compactNav) 12.dp else 18.dp, vertical = 7.dp)
                ) { isFocused ->
                    val tint = when {
                        isFocused -> OneTvColors.FocusInk
                        selected -> Color.White
                        else -> OneTvColors.TextSecondary
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Text(
                            text = tab.label,
                            color = tint,
                            fontSize = 13.sp,
                            fontWeight = if (selected || isFocused) FontWeight.SemiBold else FontWeight.Normal
                        )
                        if (tab == NavTab.SETTINGS && hasAppUpdate) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (isFocused) OneTvColors.FocusInk else OneTvColors.AccentGold)
                            )
                        }
                    }
                }
            }
        }

        // Right: QR Quick-Setup + Refresh + Clean Wall Clock
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (compactNav) 6.dp else 10.dp)
        ) {
            TvFocusableBox(
                onClick = onOpenQrModal,
                shape = CircleShape,
                backgroundColor = Color(0x1EFFFFFF),
                focusedBackgroundColor = OneTvColors.FocusFill,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderWidth = 0.dp,
                contentPadding = PaddingValues(8.dp)
            ) { isFocused ->
                Icon(
                    imageVector = AppIcons.QrCode2,
                    contentDescription = "手机扫码快配",
                    tint = if (isFocused) OneTvColors.FocusInk else Color(0xFFE4E4E7),
                    modifier = Modifier.size(16.dp)
                )
            }

            TvFocusableBox(
                onClick = onRefresh,
                shape = CircleShape,
                backgroundColor = Color(0x1EFFFFFF),
                focusedBackgroundColor = OneTvColors.FocusFill,
                unfocusedBorderColor = Color.Transparent,
                focusedBorderWidth = 0.dp,
                contentPadding = PaddingValues(8.dp)
            ) { isFocused ->
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = "刷新",
                    tint = if (isFocused) OneTvColors.FocusInk else Color(0xFFE4E4E7),
                    modifier = Modifier.size(16.dp)
                )
            }

            if (!compactNav) {
                Spacer(Modifier.width(4.dp))
                LiveWallClockText(color = Color(0xFFE4E4E7), fontSizeSp = 14)
            }
        }
    }
}

@Composable
private fun AmbientCinemaBackdrop(targetUrl: String?) {
    val appCtx = LocalContext.current.applicationContext
    var settledUrl by remember { mutableStateOf(targetUrl) }

    // Debounce rapid D-Pad focus sweeps (260ms) so holding Left/Right never floods Coil or stalls Mali GPU!
    LaunchedEffect(targetUrl) {
        if (settledUrl == null) {
            settledUrl = targetUrl
        } else if (targetUrl != settledUrl) {
            delay(260L)
            settledUrl = targetUrl
        }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .fillMaxHeight(0.74f)
    ) {
        Crossfade(
            targetState = settledUrl,
            animationSpec = tween(if (LocalBrowsingStyle.current.smooth) 160 else 520),
            label = "cinemaStageBackdrop"
        ) { bgUrl ->
            if (!bgUrl.isNullOrBlank()) {
                val req = remember(bgUrl) {
                    ImageRequest.Builder(appCtx)
                        .data(bgUrl)
                        .size(1280, 720)
                        .allowRgb565(true)
                        .build()
                }
                AsyncImage(
                    model = req,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Left-to-right editorial vignette for crisp typography legibility
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.horizontalGradient(
                        0.0f to Color(0xEB09090B),
                        0.46f to Color(0x9E09090B),
                        0.82f to Color(0x2609090B),
                        1.0f to Color(0x1009090B)
                    )
                )
        )
        // Bottom melt into deep obsidian canvas
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.0f to Color(0x3809090B),
                        0.52f to Color(0x4009090B),
                        0.82f to Color(0xDB09090B),
                        1.0f to OneTvColors.BackgroundDeep
                    )
                )
        )
    }
}

@Composable
fun HomeDashboardScreen(
    viewModel: MainViewModel,
    dashboard: HomeDashboardData,
    isLoading: Boolean,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null,
    topNavHasFocus: Boolean = false
) {
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val servers by viewModel.settingsStore.servers.collectAsState()
    val preferences by viewModel.settingsStore.settings.collectAsState()
    val heroItems = if (preferences.resumeFirst && dashboard.resumeItems.isNotEmpty()) emptyList() else dashboard.heroItems
    val isMultiServer = servers.size > 1
    var ambientBackdropUrl by remember(dashboard.scopeId) { mutableStateOf<String?>(null) }
    var heroIndex by remember { mutableIntStateOf(0) }
    var heroManualTick by remember { mutableIntStateOf(0) }
    var heroFocused by remember(dashboard.scopeId) { mutableStateOf(false) }
    var focusedHero by remember(dashboard.scopeId) { mutableStateOf<MediaItemModel?>(null) }
    val visibleHero = focusedHero?.takeIf { heroFocused && servers.any { server -> server.id == it.serverId } }
        ?: heroItems.getOrNull(heroIndex) ?: heroItems.firstOrNull()
    val showingSwitcher by viewModel.showServerSwitcher.collectAsState()
    val showingQr by viewModel.showQrModal.collectAsState()
    val navFocused by rememberUpdatedState(topNavHasFocus)
    var moved by remember(dashboard.scopeId) { mutableStateOf(false) }
    var resetToTopTick by remember { mutableIntStateOf(0) }
    val localPlayFocus = remember { FocusRequester() }
    val initialPlayFocus = contentEntryFocusRequester ?: localPlayFocus
    val savedItemFocus = remember { FocusRequester() }
    var savedFocusKey by remember(dashboard.scopeId) { mutableStateOf(viewModel.savedHomeFocusKey) }
    var requestedInitialFocus by remember(dashboard.scopeId) { mutableStateOf(false) }

    val homeListState = rememberLazyListState(
        initialFirstVisibleItemIndex = viewModel.savedHomeScrollIndex,
        initialFirstVisibleItemScrollOffset = viewModel.savedHomeScrollOffset
    )

    BackHandler(enabled = !topNavHasFocus && topNavFocusRequester != null) {
        ambientBackdropUrl = null
        viewModel.savedHomeScrollIndex = 0
        viewModel.savedHomeScrollOffset = 0
        viewModel.savedHomeFocusKey = null
        viewModel.savedHomeRowScrolls.clear()
        resetToTopTick += 1
        coroutineScope.launch {
            runCatching { homeListState.scrollToItem(0, 0) }
            withFrameNanos { }
            requestFocusSafely(topNavFocusRequester)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.savedHomeScrollIndex = homeListState.firstVisibleItemIndex
            viewModel.savedHomeScrollOffset = homeListState.firstVisibleItemScrollOffset
        }
    }

    val hasContent = heroItems.isNotEmpty() || dashboard.resumeItems.isNotEmpty() ||
        dashboard.nextUpItems.isNotEmpty() || dashboard.libraryRows.isNotEmpty()
    LaunchedEffect(hasContent, dashboard.scopeId, showingSwitcher, showingQr) {
        if (!hasContent || requestedInitialFocus || showingSwitcher || showingQr || moved || navFocused) return@LaunchedEffect
        val canFocus = { !moved && !navFocused }
        val restored = savedFocusKey != null && focusWhenPlaced(savedItemFocus, canFocus)
        if (!restored && canFocus() && savedFocusKey != null) homeListState.scrollToItem(0)
        if (restored || focusWhenPlaced(initialPlayFocus, canFocus) || (canFocus() && requestFocusSafely(topNavFocusRequester))) {
            requestedInitialFocus = true
            savedFocusKey = null
            viewModel.savedHomeFocusKey = null
        }
    }

    LaunchedEffect(heroItems, heroManualTick, heroFocused, showingSwitcher, showingQr) {
        if (heroIndex >= heroItems.size) heroIndex = 0
        if (heroFocused || showingSwitcher || showingQr) return@LaunchedEffect
        if (heroItems.size > 1) {
            while (true) {
                delay(12_000L)
                if (homeListState.firstVisibleItemIndex == 0 && ambientBackdropUrl == null) {
                    heroIndex = (heroIndex + 1) % heroItems.size
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) moved = true; false }
            .escapeUpToTopNav(focusManager, topNavFocusRequester)
    ) {
        // Full-bleed edge-to-edge top cinema stage (debounced & RGB565 memory-capped in isolated composable!)
        val stageBackdrop = ambientBackdropUrl
            ?: visibleHero?.backdropUrl ?: visibleHero?.posterUrl
        if (LocalBrowsingStyle.current.dynamicBackdrop) AmbientCinemaBackdrop(targetUrl = stageBackdrop)

        if (servers.isEmpty() && dashboard.resumeItems.isEmpty()) {
            MinimalWelcomeStage(viewModel, initialPlayFocus)
        } else if (isLoading && !hasContent) {
            HomeDashboardSkeleton()
        } else if (!hasContent) {
            val offline = dashboard.failedServerIds.isNotEmpty()
            LaunchedEffect(offline) { focusWhenPlaced(initialPlayFocus) { !navFocused } }
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(if (offline) "暂时无法连接媒体源" else "媒体库暂无影片", color = Color.White, fontSize = 22.sp)
                Text(if (offline) "请检查网络或服务器状态" else "可以刷新媒体库或切换到其他来源",
                    color = OneTvColors.TextSecondary, fontSize = 15.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TvActionButton(if (offline) "重试" else "刷新", isPrimary = true, focusRequester = initialPlayFocus,
                        onClick = { moved = false; requestedInitialFocus = false; viewModel.refreshHome() })
                    TvActionButton("切换媒体源", onClick = { viewModel.setServerSwitcherVisible(true) })
                }
            }
        } else {
            val attachEntryToResume = heroItems.isEmpty() && dashboard.resumeItems.isNotEmpty()
            val attachEntryToFirstRow = heroItems.isEmpty() && dashboard.resumeItems.isEmpty() && dashboard.nextUpItems.isEmpty()
            LazyColumn(
                state = homeListState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 74.dp)
                    .tvTopScrollEdgeFade(homeListState, fadeHeight = 28.dp),
                contentPadding = PaddingValues(top = 12.dp, bottom = 56.dp),
                verticalArrangement = Arrangement.spacedBy(30.dp)
            ) {
                // 1. Open Full-Bleed Hero Stage (NO artificial border box!)
                if (heroItems.isNotEmpty()) {
                    val hero = visibleHero ?: heroItems.first()
                    val safeIdx = heroItems.indexOfFirst { it.serverId == hero.serverId && it.id == hero.id }
                        .coerceAtLeast(0)
                    item(key = "hero_stage", contentType = "hero") {
                        OpenHeroCinemaStage(
                            item = hero,
                            showServerName = isMultiServer,
                            currentIndex = safeIdx,
                            totalCount = heroItems.size,
                            playFocusRequester = initialPlayFocus,
                            onHeroFocused = { focused ->
                                heroFocused = focused
                                focusedHero = if (focused) hero else null
                                if (focused) ambientBackdropUrl = null
                            },
                            onPlay = {
                                viewModel.savedHomeFocusKey = null
                                viewModel.startPlayback(hero)
                            },
                            onDetail = {
                                viewModel.savedHomeFocusKey = null
                                viewModel.openItemDetail(hero)
                            },
                            onSelectHeroIndex = { idx ->
                                val wrapped = (idx + heroItems.size) % heroItems.size
                                focusedHero = heroItems[wrapped]
                                heroIndex = wrapped
                                heroManualTick += 1
                                ambientBackdropUrl = null
                            }
                        )
                    }
                }

                // 2. Continue Watching / Playback Records (Merged across all Emby servers + Local)
                if (dashboard.resumeItems.isNotEmpty()) {
                    item(key = "resume_shelf", contentType = "landscape_shelf") {
                        val rowKey = "resume_shelf"
                        val savedPos = viewModel.savedHomeRowScrolls[rowKey]
                        val rowState = rememberLazyListState(savedPos?.first ?: 0, savedPos?.second ?: 0)
                        LaunchedEffect(resetToTopTick) {
                            if (resetToTopTick > 0) runCatching { rowState.scrollToItem(0, 0) }
                        }
                        DisposableEffect(rowKey) {
                            onDispose {
                                val saveIdx = rowState.firstVisibleItemIndex
                                val saveOff = if (saveIdx == 0 && rowState.firstVisibleItemScrollOffset < 20) {
                                    0
                                } else {
                                    rowState.firstVisibleItemScrollOffset
                                }
                                viewModel.savedHomeRowScrolls[rowKey] = saveIdx to saveOff
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionHeader(
                                title = "继续观看",
                                trailingText = "全部记录",
                                onTrailingClick = { viewModel.switchMainTab(NavTab.LIBRARIES) }
                            )
                            LazyRow(
                                state = rowState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 38.dp)
                                    .tvHorizontalScrollEdgeFade(rowState, fadeWidth = 22.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                rowItemsIndexed(
                                    items = dashboard.resumeItems,
                                    key = { _, it -> "resume_${it.serverId}_${it.id}" },
                                    contentType = { _, _ -> "landscape_card" }
                                ) { idx, item ->
                                    val cardKey = "resume_${item.serverId}_${item.id}"
                                    val cardFocusReq = when {
                                        savedFocusKey == cardKey -> savedItemFocus
                                        attachEntryToResume && idx == 0 -> initialPlayFocus
                                        else -> null
                                    }
                                    TvLandscapeCard(
                                        item = item,
                                        focusRequester = cardFocusReq,
                                        showServerTag = isMultiServer,
                                        onClick = {
                                            viewModel.savedHomeFocusKey = cardKey
                                            viewModel.openItemDetail(item)
                                        },
                                        onFocused = { ambientBackdropUrl = item.backdropUrl ?: item.thumbUrl }
                                    )
                                }
                            }
                        }
                    }
                }

                // 3. Next Up Episodes
                if (dashboard.nextUpItems.isNotEmpty()) {
                    item(key = "next_up_shelf", contentType = "landscape_shelf") {
                        val rowKey = "next_up_shelf"
                        val savedPos = viewModel.savedHomeRowScrolls[rowKey]
                        val rowState = rememberLazyListState(savedPos?.first ?: 0, savedPos?.second ?: 0)
                        LaunchedEffect(resetToTopTick) {
                            if (resetToTopTick > 0) runCatching { rowState.scrollToItem(0, 0) }
                        }
                        DisposableEffect(rowKey) {
                            onDispose {
                                val saveIdx = rowState.firstVisibleItemIndex
                                val saveOff = if (saveIdx == 0 && rowState.firstVisibleItemScrollOffset < 20) {
                                    0
                                } else {
                                    rowState.firstVisibleItemScrollOffset
                                }
                                viewModel.savedHomeRowScrolls[rowKey] = saveIdx to saveOff
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            SectionHeader(title = "待看新集")
                            LazyRow(
                                state = rowState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 38.dp)
                                    .tvHorizontalScrollEdgeFade(rowState, fadeWidth = 22.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(18.dp)
                            ) {
                                items(
                                    items = dashboard.nextUpItems,
                                    key = { "next_${it.serverId}_${it.id}" },
                                    contentType = { "landscape_card" }
                                ) { item ->
                                    val cardKey = "next_${item.serverId}_${item.id}"
                                    TvLandscapeCard(
                                        item = item,
                                        focusRequester = when {
                                            savedFocusKey == cardKey -> savedItemFocus
                                            heroItems.isEmpty() && dashboard.resumeItems.isEmpty() &&
                                                item == dashboard.nextUpItems.firstOrNull() -> initialPlayFocus
                                            else -> null
                                        },
                                        showServerTag = isMultiServer,
                                        onClick = {
                                            viewModel.savedHomeFocusKey = cardKey
                                            viewModel.openItemDetail(item)
                                        },
                                        onFocused = { ambientBackdropUrl = item.backdropUrl ?: item.thumbUrl }
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. Each Library Poster Shelf
                items(
                    items = dashboard.libraryRows,
                    key = { "row_${it.library.serverId}_${it.library.id}" },
                    contentType = { "poster_shelf" }
                ) { row ->
                    val rowKey = "row_${row.library.serverId}_${row.library.id}"
                    val savedPos = viewModel.savedHomeRowScrolls[rowKey]
                    val rowState = rememberLazyListState(savedPos?.first ?: 0, savedPos?.second ?: 0)
                    LaunchedEffect(resetToTopTick) {
                        if (resetToTopTick > 0) runCatching { rowState.scrollToItem(0, 0) }
                    }
                    DisposableEffect(rowKey) {
                        onDispose {
                            val saveIdx = rowState.firstVisibleItemIndex
                            val saveOff = if (saveIdx == 0 && rowState.firstVisibleItemScrollOffset < 20) {
                                0
                            } else {
                                rowState.firstVisibleItemScrollOffset
                            }
                            viewModel.savedHomeRowScrolls[rowKey] = saveIdx to saveOff
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        val rowTitle = if (row.showServerBadge && row.library.serverName.isNotBlank()) {
                            "${row.library.name} · ${row.library.serverName}"
                        } else {
                            row.library.name
                        }
                        SectionHeader(
                            title = rowTitle,
                            trailingText = "浏览全部",
                            onTrailingClick = { viewModel.openLibraryCatalog(row.library) }
                        )

                        LazyRow(
                            state = rowState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 38.dp)
                                .tvHorizontalScrollEdgeFade(rowState, fadeWidth = 22.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp)
                        ) {
                            val isFirstShelf = attachEntryToFirstRow && dashboard.libraryRows.firstOrNull()?.library?.id == row.library.id
                            rowItemsIndexed(
                                items = row.items,
                                key = { _, it -> "${row.library.serverId}_${row.library.id}_${it.id}" },
                                contentType = { _, _ -> "poster_card" }
                            ) { idx, media ->
                                val cardKey = "${row.library.serverId}_${row.library.id}_${media.id}"
                                val cardFocusReq = when {
                                    savedFocusKey == cardKey -> savedItemFocus
                                    isFirstShelf && idx == 0 -> initialPlayFocus
                                    else -> null
                                }
                                TvPosterCard(
                                    item = media,
                                    focusRequester = cardFocusReq,
                                    showServerTag = row.showServerBadge,
                                    onClick = {
                                        viewModel.savedHomeFocusKey = cardKey
                                        viewModel.openItemDetail(media)
                                    },
                                    onFocused = { ambientBackdropUrl = media.backdropUrl ?: media.posterUrl }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenHeroCinemaStage(
    item: MediaItemModel,
    showServerName: Boolean,
    currentIndex: Int,
    totalCount: Int,
    playFocusRequester: FocusRequester,
    onHeroFocused: (Boolean) -> Unit,
    onPlay: () -> Unit,
    onDetail: () -> Unit,
    onSelectHeroIndex: (Int) -> Unit
) {
    val appCtx = LocalContext.current.applicationContext
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(292.dp)
            .padding(horizontal = 48.dp)
            .onFocusChanged { onHeroFocused(it.hasFocus) },
        verticalArrangement = Arrangement.Bottom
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
                    .height(68.dp)
                    .fillMaxWidth(0.42f)
            )
        } else {
            Text(
                text = item.title,
                color = Color.White,
                fontSize = 36.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(0.68f)
            )
        }

        Spacer(Modifier.height(10.dp))

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val metaText = buildList {
                item.productionYear?.let { add(it.toString()) }
                item.communityRating?.takeIf { it > 0f }?.let { add("★ ${String.format("%.1f", it)}") }
                if (item.runtimeMinutes > 0) add("${item.runtimeMinutes} 分钟")
                item.officialRating?.takeIf { it.isNotBlank() }?.let { add(it) }
                if (item.genres.isNotEmpty()) add(item.genres.take(3).joinToString(" / "))
            }.joinToString("  ·  ")

            if (metaText.isNotBlank()) {
                Text(
                    text = metaText,
                    color = Color(0xFFD4D4D8),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            MediaSpecBadgesRow(
                videoSpec = item.videoSpec,
                audioSpec = item.primaryAudioSpec,
                serverName = if (showServerName) item.serverName else ""
            )
        }

        Spacer(Modifier.height(8.dp))

        if (item.overview.isNotBlank()) {
            Text(
                text = item.overview,
                color = OneTvColors.TextSecondary,
                fontSize = 13.sp,
                lineHeight = 20.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(0.54f)
            )
            Spacer(Modifier.height(18.dp))
        } else {
            Spacer(Modifier.height(14.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvActionButton(
                    text = if (item.resumePositionMs > 5_000L) "继续播放" else "播放",
                    icon = Icons.Default.PlayArrow,
                    isPrimary = true,
                    focusRequester = playFocusRequester,
                    onClick = onPlay
                )
                TvActionButton(
                    text = "详情",
                    onClick = onDetail
                )
            }

            if (totalCount > 1) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    TvFocusableBox(
                        onClick = { onSelectHeroIndex(currentIndex - 1) },
                        shape = CircleShape,
                        backgroundColor = Color(0x22FFFFFF),
                        focusedBackgroundColor = OneTvColors.FocusFill,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderWidth = 0.dp,
                        contentPadding = PaddingValues(6.dp)
                    ) { isFocused ->
                        Icon(
                            imageVector = AppIcons.ChevronLeft,
                            contentDescription = "上一部",
                            tint = if (isFocused) OneTvColors.FocusInk else Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.animateContentSize()
                    ) {
                        for (idx in 0 until totalCount) {
                            val active = idx == currentIndex
                            Box(
                                modifier = Modifier
                                    .height(5.dp)
                                    .width(if (active) 18.dp else 5.dp)
                                    .clip(RoundedCornerShape(50))
                                    .background(if (active) Color.White else Color(0x48FFFFFF))
                            )
                        }
                    }

                    TvFocusableBox(
                        onClick = { onSelectHeroIndex(currentIndex + 1) },
                        shape = CircleShape,
                        backgroundColor = Color(0x22FFFFFF),
                        focusedBackgroundColor = OneTvColors.FocusFill,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderWidth = 0.dp,
                        contentPadding = PaddingValues(6.dp)
                    ) { isFocused ->
                        Icon(
                            imageVector = AppIcons.ChevronRight,
                            contentDescription = "下一部",
                            tint = if (isFocused) OneTvColors.FocusInk else Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MinimalWelcomeStage(
    viewModel: MainViewModel,
    entryFocusRequester: FocusRequester? = null
) {
    val localFocus = remember { FocusRequester() }
    val primaryFocus = entryFocusRequester ?: localFocus

    LaunchedEffect(Unit) {
        focusWhenPlaced(primaryFocus)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 64.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(0.58f),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "开始构建你的私人影院",
                color = Color.White,
                fontSize = 34.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "连接多个 Emby / Jellyfin 服务器、WebDAV 或局域网共享，自动同步观看进度与海报墙。",
                color = OneTvColors.TextSecondary,
                fontSize = 14.sp,
                lineHeight = 22.sp
            )
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TvActionButton(
                    text = "手机扫码添加",
                    icon = AppIcons.QrCode2,
                    isPrimary = true,
                    focusRequester = primaryFocus,
                    onClick = { viewModel.setQrModalVisible(true) }
                )
                TvActionButton(
                    text = "手动添加服务器",
                    icon = Icons.Default.Add,
                    onClick = { viewModel.switchMainTab(NavTab.SOURCES) }
                )
                TvActionButton(
                    text = "浏览本机存储",
                    icon = AppIcons.Folder,
                    onClick = {
                        viewModel.saveWebDavOrSmbOrLocalServer(
                            MediaServerConfig(
                                id = "local_usb_storage",
                                name = "本地与 USB 存储",
                                type = ServerType.LOCAL,
                                baseUrl = "local://",
                                isDefaultHome = true
                            )
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun HomeDashboardSkeleton() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 120.dp, start = 48.dp, end = 48.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        TvShimmerBlock(
            modifier = Modifier
                .fillMaxWidth(0.45f)
                .height(44.dp),
            shape = RoundedCornerShape(10.dp)
        )
        TvShimmerBlock(
            modifier = Modifier
                .fillMaxWidth(0.55f)
                .height(60.dp),
            shape = RoundedCornerShape(10.dp)
        )
        Spacer(Modifier.height(24.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            repeat(6) {
                TvShimmerBlock(
                    modifier = Modifier
                        .width(152.dp)
                        .aspectRatio(2f / 3f),
                    shape = RoundedCornerShape(12.dp)
                )
            }
        }
    }
}

/**
 * 资源库 (Resource Library) Screen:
 * 1. Multi-Emby filter bar (全部服务器 / Server A / Server B ...)
 * 2. Prominent Watch History & Continue Watching shelf ("播放记录") right at the top!
 * 3. All configured Emby / Jellyfin / WebDAV / SMB libraries grouped cleanly by server with 16:9 artwork cards.
 */
@Composable
fun LibrariesOverviewScreen(
    viewModel: MainViewModel,
    dashboard: HomeDashboardData,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null,
    topNavHasFocus: Boolean = false
) {
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val servers by viewModel.settingsStore.servers.collectAsState()
    val filterServerId by viewModel.resourceServerFilterId.collectAsState()
    val watchHistory by viewModel.resourceWatchHistory.collectAsState()
    val latencies by viewModel.serverLatenciesMs.collectAsState()
    val fallbackEntryFocus = remember { FocusRequester() }
    val entryFocus = contentEntryFocusRequester ?: fallbackEntryFocus
    var resetToTopTick by remember { mutableIntStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) {
        TvConfirmDialog("清空本机播放记录？", "将清空本机所有来源的播放记录。服务器上的记录仍可能在列表中显示。",
            "确认清空", onDismiss = { confirmClear = false }) { viewModel.clearLocalWatchHistory() }
    }

    val displayedGroups = remember(dashboard.serverGroups, filterServerId) {
        if (filterServerId == null) {
            dashboard.serverGroups
        } else {
            dashboard.serverGroups.filter { it.server.id == filterServerId }
        }
    }

    val firstNonEmptyLibGroupId = remember(displayedGroups) {
        displayedGroups.firstOrNull { it.libraries.isNotEmpty() }?.server?.id
    }
    val entryOnHistory = watchHistory.isNotEmpty()
    val entryOnFirstLibrary = !entryOnHistory && firstNonEmptyLibGroupId != null
    val entryOnEmptyScanBtn = !entryOnHistory && !entryOnFirstLibrary && servers.isEmpty()
    val entryOnAddServerBtn = !entryOnHistory && !entryOnFirstLibrary && servers.isNotEmpty()

    val librariesListState = rememberLazyListState()
    val returning = remember(filterServerId) { viewModel.historyFocus }
    val restoredFocus = remember { FocusRequester() }
    val restoreIndex = remember(watchHistory, returning) {
        if (returning == null) -1 else {
            val exact = watchHistory.indexOfFirst { it.serverId == returning.server && it.id == returning.item }
            if (exact >= 0 || returning.series.isNullOrBlank()) exact else watchHistory.indexOfFirst {
                it.serverId == returning.server && it.seriesId == returning.series
            }
        }
    }
    var restorePending by remember(returning) { mutableStateOf(returning != null) }
    LaunchedEffect(Unit) { viewModel.historyFocus = null }


    BackHandler(enabled = !topNavHasFocus && topNavFocusRequester != null) {
        resetToTopTick += 1
        coroutineScope.launch {
            runCatching { librariesListState.scrollToItem(0, 0) }
            withFrameNanos { }
            requestFocusSafely(topNavFocusRequester)
        }
    }

    LazyColumn(
        state = librariesListState,
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(top = 74.dp)
            .tvTopScrollEdgeFade(librariesListState, fadeHeight = 26.dp)
            .escapeUpToTopNav(focusManager, topNavFocusRequester),
        contentPadding = PaddingValues(top = 14.dp, bottom = 56.dp),
        verticalArrangement = Arrangement.spacedBy(28.dp)
    ) {
        // Multi-Server Filter Bar + Quick Add Server button
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (servers.size > 1) 42.dp else 48.dp,
                        end = 48.dp
                    )
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                            if (!focusManager.moveFocus(FocusDirection.Down)) {
                                requestFocusSafely(entryFocus)
                            }
                            true
                        } else false
                    },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (servers.size > 1) {
                    val serverFilterRowState = rememberLazyListState()
                    LazyRow(
                        state = serverFilterRowState,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 14.dp)
                            .tvHorizontalScrollEdgeFade(serverFilterRowState, fadeWidth = 14.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        item {
                            TvActionButton(
                                text = "全部服务器 (${servers.size})",
                                compact = true,
                                isSelected = filterServerId == null,
                                onClick = { viewModel.selectResourceServerFilter(null) }
                            )
                        }
                        items(servers, key = { "res_flt_${it.id}" }) { srv ->
                            TvActionButton(
                                text = srv.name,
                                compact = true,
                                isSelected = filterServerId == srv.id,
                                onClick = { viewModel.selectResourceServerFilter(srv.id) }
                            )
                        }
                    }
                } else {
                    Text(
                        text = "资源库与观看记录",
                        color = Color.White,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                }

                TvActionButton(
                    text = "添加服务器",
                    icon = Icons.Default.Add,
                    focusRequester = if (entryOnAddServerBtn) entryFocus else null,
                    compact = true,
                    onClick = { viewModel.switchMainTab(NavTab.SOURCES) }
                )
            }
        }

        // 1. Unified Watch History & Continue Watching in Resource Library ("播放记录")
        item {
            Column(
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                        if (!focusManager.moveFocus(FocusDirection.Down) && entryOnHistory) {
                            requestFocusSafely(entryFocus)
                        }
                        true
                    } else false
                }
            ) {
                SectionHeader(
                    title = "播放记录",
                    subtitle = if (watchHistory.isNotEmpty()) "${watchHistory.size} 条最近观看" else null,
                    trailingText = if (watchHistory.isNotEmpty()) "清空本机记录" else null,
                    onTrailingClick = if (watchHistory.isNotEmpty()) {
                        { confirmClear = true }
                    } else null
                )

                if (watchHistory.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .padding(horizontal = 48.dp)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0x12FFFFFF))
                            .padding(horizontal = 22.dp, vertical = 18.dp)
                    ) {
                        Text(
                            text = "暂无最近播放记录。您在任意 Emby 服务器、WebDAV 或本机观看过的影片都会自动同步在此，方便随时续播。",
                            color = OneTvColors.TextMuted,
                            fontSize = 13.sp
                        )
                    }
                } else {
                    val historyRowState = rememberLazyListState(
                        initialFirstVisibleItemIndex = if (restorePending) returning?.first?.coerceAtMost(watchHistory.lastIndex) ?: 0 else 0,
                        initialFirstVisibleItemScrollOffset = if (restorePending) returning?.offset ?: 0 else 0
                    )
                    LaunchedEffect(restoreIndex) {
                        if (restorePending) {
                            val target = restoreIndex.coerceAtLeast(0)
                            if (historyRowState.layoutInfo.visibleItemsInfo.none { it.index == target }) {
                                historyRowState.scrollToItem(target)
                            }
                            focusWhenPlaced(if (target == 0) entryFocus else restoredFocus)
                            restorePending = false
                        }
                    }
                    LaunchedEffect(resetToTopTick) {
                        if (resetToTopTick > 0) runCatching { historyRowState.scrollToItem(0, 0) }
                    }
                    LazyRow(
                        state = historyRowState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 38.dp)
                            .tvHorizontalScrollEdgeFade(historyRowState, fadeWidth = 22.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(18.dp)
                    ) {
                        rowItemsIndexed(
                            items = watchHistory,
                            key = { _, it -> "res_hist_${it.serverId}_${it.id}" }
                        ) { idx, item ->
                            TvLandscapeCard(
                                item = item,
                                focusRequester = when (idx) {
                                    0 -> entryFocus
                                    restoreIndex -> restoredFocus
                                    else -> null
                                },
                                showServerTag = servers.size > 1,
                                onClick = {
                                    viewModel.historyFocus = MainViewModel.HistoryFocus(
                                        item.serverId, item.id, item.seriesId,
                                        historyRowState.firstVisibleItemIndex, historyRowState.firstVisibleItemScrollOffset
                                    )
                                    viewModel.openItemDetail(item)
                                }
                            )
                        }
                    }
                }
            }
        }

        // 2. Multi-Server Library Groups
        if (servers.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .padding(horizontal = 48.dp)
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0x12FFFFFF))
                        .padding(28.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("尚未挂载媒体服务器", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            Text("支持同时挂载多个 Emby / Jellyfin 服务器并聚合显示", color = OneTvColors.TextMuted, fontSize = 12.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            TvActionButton(
                                text = "手机扫码快配",
                                icon = AppIcons.QrCode2,
                                focusRequester = if (entryOnEmptyScanBtn) entryFocus else null,
                                isPrimary = true,
                                compact = true,
                                onClick = { viewModel.setQrModalVisible(true) }
                            )
                            TvActionButton(
                                text = "手动配置",
                                compact = true,
                                onClick = { viewModel.switchMainTab(NavTab.SOURCES) }
                            )
                        }
                    }
                }
            }
        } else {
            items(displayedGroups, key = { "srv_grp_${it.server.id}" }) { group ->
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
                                text = group.server.name,
                                color = Color.White,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            SpecBadgePill(group.server.type.displayLabel, OneTvColors.TextSecondary)
                            val ping = latencies[group.server.id] ?: group.latencyMs
                            if (ping != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(6.dp)
                                            .clip(CircleShape)
                                            .background(OneTvColors.StatusOnline)
                                    )
                                    Text(
                                        text = "${ping}ms",
                                        color = OneTvColors.TextMuted,
                                        fontSize = 11.sp
                                    )
                                }
                            }
                        }

                        if (servers.size > 1) {
                            TvActionButton(
                                text = "设为主页视图",
                                compact = true,
                                onClick = {
                                    viewModel.selectServerScope(group.server.id)
                                    viewModel.switchMainTab(NavTab.HOME)
                                }
                            )
                        }
                    }

                    if (group.libraries.isEmpty()) {
                        Text(
                            text = "正在同步或该服务器暂无可见媒体库",
                            color = OneTvColors.TextMuted,
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 48.dp)
                        )
                    } else {
                        val isEntryGroup = entryOnFirstLibrary && group.server.id == firstNonEmptyLibGroupId
                        val libRowState = rememberLazyListState()
                        LaunchedEffect(resetToTopTick) {
                            if (resetToTopTick > 0) runCatching { libRowState.scrollToItem(0, 0) }
                        }
                        LazyRow(
                            state = libRowState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 38.dp)
                                .tvHorizontalScrollEdgeFade(libRowState, fadeWidth = 22.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(18.dp)
                        ) {
                            rowItemsIndexed(group.libraries, key = { _, it -> "${group.server.id}_${it.id}" }) { idx, lib ->
                                TvLibraryCoverCard(
                                    library = lib,
                                    focusRequester = if (isEntryGroup && idx == 0) entryFocus else null,
                                    showServerBadge = false,
                                    onClick = { viewModel.openLibraryCatalog(lib) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LibraryCatalogGridScreen(
    viewModel: MainViewModel,
    library: MediaLibraryView,
    topBarPadding: Dp = 84.dp,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null,
    topNavHasFocus: Boolean = false
) {
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val items by viewModel.libraryCatalogItems.collectAsState()
    val totalCount by viewModel.libraryCatalogTotalCount.collectAsState()
    val hasMore by viewModel.libraryCatalogHasMore.collectAsState()
    val isLoadingMore by viewModel.isCatalogLoadingMore.collectAsState()
    val failure by viewModel.catalogError.collectAsState()
    val navFocused by rememberUpdatedState(topNavHasFocus)
    var userMoved by remember { mutableStateOf(false) }
    val libHistory by viewModel.libraryWatchHistory.collectAsState()
    val isLoading by viewModel.isCatalogLoading.collectAsState()
    val activeSort by viewModel.activeCatalogSort.collectAsState()
    val activeSortOrder by viewModel.activeCatalogSortOrder.collectAsState()
    val activeFilter by viewModel.activeCatalogFilter.collectAsState()

    val localCardFocus = remember { FocusRequester() }
    val localBackFocus = remember { FocusRequester() }
    val firstCardFocus = if (items.isNotEmpty()) (contentEntryFocusRequester ?: localCardFocus) else localCardFocus
    val savedCardFocus = remember { FocusRequester() }
    val filterFirstFocus = remember { FocusRequester() }
    var pendingRestoreFocusKey by remember { mutableStateOf(viewModel.savedCatalogFocusKey) }
    var restoredInitialFocus by remember { mutableStateOf(false) }
    val backBtnFocus = if (items.isEmpty()) (contentEntryFocusRequester ?: localBackFocus) else localBackFocus
    val showFilterRow = activeSort != CatalogSortHelper.SORT_RECENT_PLAYED

    val gridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = viewModel.savedCatalogScrollIndex,
        initialFirstVisibleItemScrollOffset = viewModel.savedCatalogScrollOffset
    )
    val isCatalogScrolled by remember(gridState) {
        derivedStateOf {
            gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 0
        }
    }

    // When scrolled down in a long catalog grid, 1st Back jumps straight to Top Nav Bar and resets scroll to top!
    BackHandler(enabled = !topNavHasFocus && isCatalogScrolled && topNavFocusRequester != null) {
        pendingRestoreFocusKey = null
        viewModel.savedCatalogScrollIndex = 0
        viewModel.savedCatalogScrollOffset = 0
        viewModel.savedCatalogFocusKey = null
        coroutineScope.launch {
            runCatching { gridState.scrollToItem(0, 0) }
            withFrameNanos { }
            requestFocusSafely(topNavFocusRequester)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.savedCatalogScrollIndex = gridState.firstVisibleItemIndex
            viewModel.savedCatalogScrollOffset = gridState.firstVisibleItemScrollOffset
        }
    }

    // Reset grid scroll to top whenever user explicitly switches sort, sort order, or filter!
    var initializedSortFilter by remember { mutableStateOf(false) }
    LaunchedEffect(activeSort, activeSortOrder, activeFilter) {
        if (initializedSortFilter) {
            pendingRestoreFocusKey = null
            runCatching { gridState.scrollToItem(0) }
        } else {
            initializedSortFilter = true
        }
    }

    // Infinite scroll: emit itemCount when eligible (not Boolean) so consecutive page appends never stall!
    val currentItemCount by rememberUpdatedState(items.size)
    val currentHasMore by rememberUpdatedState(hasMore && failure == null)
    val currentIsLoading by rememberUpdatedState(isLoading)
    val currentIsLoadingMore by rememberUpdatedState(isLoadingMore)
    LaunchedEffect(gridState) {
        snapshotFlow {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            val ready = currentHasMore &&
                !currentIsLoading &&
                !currentIsLoadingMore &&
                currentItemCount > 0 &&
                lastVisible >= currentItemCount - 12
            if (ready) currentItemCount else -1
        }
            .distinctUntilChanged()
            .collect { triggerCount ->
                if (triggerCount > 0) {
                    viewModel.loadNextLibraryCatalogPage()
                }
            }
    }

    LaunchedEffect(items.isNotEmpty(), pendingRestoreFocusKey) {
        if (items.isEmpty() || restoredInitialFocus || navFocused || userMoved) return@LaunchedEffect
        val canFocus = { !userMoved && !navFocused }
        val target = pendingRestoreFocusKey?.let { key -> items.indexOfFirst { "${it.serverId}_${it.id}" == key } } ?: -1
        if (target >= 0 && gridState.layoutInfo.visibleItemsInfo.none { it.index == target }) {
            gridState.scrollToItem(target)
        }
        val restored = target >= 0 && focusWhenPlaced(savedCardFocus, canFocus)
        if (!restored && canFocus()) gridState.scrollToItem(0)
        if (restored || focusWhenPlaced(firstCardFocus, canFocus) || (canFocus() && requestFocusSafely(backBtnFocus))) {
            restoredInitialFocus = true
            pendingRestoreFocusKey = null
            viewModel.savedCatalogFocusKey = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(top = topBarPadding)
            .onPreviewKeyEvent { if (it.type == KeyEventType.KeyDown) userMoved = true; false }
            .escapeUpToTopNav(focusManager, topNavFocusRequester)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 48.dp, end = 40.dp, top = 6.dp, bottom = 6.dp)
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                        if (!focusManager.moveFocus(FocusDirection.Down)) {
                            if (showFilterRow && requestFocusSafely(filterFirstFocus)) {
                                // Landed cleanly on filter bar
                            } else if (items.isNotEmpty()) {
                                requestFocusSafely(firstCardFocus)
                            }
                        }
                        true
                    } else false
                },
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TvActionButton(
                    text = "← 返回",
                    focusRequester = backBtnFocus,
                    compact = true,
                    onClick = { viewModel.navigateBack() }
                )
                Text(
                    text = library.name,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                if (library.serverName.isNotBlank()) {
                    SpecBadgePill(library.serverName, OneTvColors.TextSecondary)
                }
                val countLabel = if (totalCount > items.size && activeSort != CatalogSortHelper.SORT_RECENT_PLAYED) {
                    "已载入 ${items.size} / 共 $totalCount 部"
                } else {
                    "${items.size} 部"
                }
                Text(
                    text = countLabel,
                    color = OneTvColors.TextMuted,
                    fontSize = 12.sp
                )
            }

            val isAsc = activeSortOrder == CatalogSortHelper.ORDER_ASC
            val sortRowState = rememberLazyListState()
            LazyRow(
                state = sortRowState,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .tvHorizontalScrollEdgeFade(sortRowState, fadeWidth = 14.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                items(CatalogSortOption.entries, key = { it.queryKey }) { option ->
                    val isActive = activeSort == option.queryKey
                    val label = when (option) {
                        CatalogSortOption.DATE_CREATED -> if (isActive) {
                            if (isAsc) "最早添加 ↑" else "最新添加 ↓"
                        } else option.label
                        CatalogSortOption.RECENT_PLAYED -> "${option.label} (${libHistory.size})"
                        CatalogSortOption.COMMUNITY_RATING -> if (isActive) {
                            if (isAsc) "评分 ↑" else "高分优先 ↓"
                        } else option.label
                        CatalogSortOption.PRODUCTION_YEAR -> if (isActive) {
                            if (isAsc) "年份 ↑" else "年份 ↓"
                        } else option.label
                        CatalogSortOption.SORT_NAME -> if (isActive) {
                            if (isAsc) "名称 A-Z" else "名称 Z-A"
                        } else option.label
                    }
                    TvActionButton(
                        text = label,
                        compact = true,
                        isSelected = isActive,
                        onClick = {
                            viewModel.savedCatalogScrollIndex = 0
                            viewModel.savedCatalogScrollOffset = 0
                            viewModel.savedCatalogFocusKey = null
                            viewModel.selectOrToggleCatalogSort(library, option.queryKey)
                        }
                    )
                }
            }
        }

        if (showFilterRow) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 48.dp, end = 48.dp, bottom = 6.dp)
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionDown) {
                            if (!focusManager.moveFocus(FocusDirection.Down) && items.isNotEmpty()) {
                                requestFocusSafely(firstCardFocus)
                            }
                            true
                        } else false
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("筛选", color = OneTvColors.TextMuted, fontSize = 12.sp)
                CatalogFilterOption.entries.forEachIndexed { idx, opt ->
                    TvActionButton(
                        text = opt.label,
                        focusRequester = if (idx == 0) filterFirstFocus else null,
                        compact = true,
                        isSelected = activeFilter == opt.queryKey,
                        onClick = {
                            viewModel.savedCatalogScrollIndex = 0
                            viewModel.savedCatalogScrollOffset = 0
                            viewModel.savedCatalogFocusKey = null
                            viewModel.reloadLibraryCatalog(library, activeSort, opt.queryKey, activeSortOrder)
                        }
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))

        if (failure == CatalogFailure.REFRESH) {
            val retry = remember { FocusRequester() }
            LaunchedEffect(Unit) { if (items.isEmpty()) focusWhenPlaced(retry) { !navFocused && !userMoved } }
            Row(Modifier.fillMaxWidth().padding(horizontal = 48.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("媒体库加载失败，请检查连接", color = OneTvColors.TextSecondary, fontSize = 15.sp)
                TvActionButton("重试", focusRequester = retry, onClick = {
                    userMoved = false
                    restoredInitialFocus = false
                    viewModel.reloadLibraryCatalog(library, activeSort, activeFilter, activeSortOrder)
                })
            }
        }
        if (failure != null && items.isEmpty()) return@Column
        if (isLoading && items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.size(34.dp))
            }
        } else if (items.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = if (activeSort == CatalogSortHelper.SORT_RECENT_PLAYED) "该媒体库暂无播放记录" else "暂无符合条件的影片内容",
                    color = OneTvColors.TextMuted,
                    fontSize = 14.sp
                )
            }
        } else {
            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Adaptive(minSize = if (LocalBrowsingStyle.current.dense) 122.dp else 148.dp),
                contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 84.dp),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 38.dp)
            ) {
                itemsIndexed(
                    items = items,
                    key = { _, it -> "${it.serverId}_${it.id}" },
                    contentType = { _, _ -> "poster_card" }
                ) { index, media ->
                    val cardKey = "${media.serverId}_${media.id}"
                    val cardFocusReq = when {
                        pendingRestoreFocusKey == cardKey -> savedCardFocus
                        index == 0 -> firstCardFocus
                        else -> null
                    }
                    TvPosterCard(
                        item = media,
                        focusRequester = cardFocusReq,
                        onClick = {
                            viewModel.savedCatalogFocusKey = cardKey
                            viewModel.openItemDetail(media)
                        }
                    )
                }

                if (failure == CatalogFailure.APPEND) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        TvActionButton("加载失败 · 重试下一页", onClick = viewModel::loadNextLibraryCatalogPage)
                    }
                } else if (isLoadingMore) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 16.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CircularProgressIndicator(
                                color = Color.White,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "正在加载更多影片...",
                                color = OneTvColors.TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun GlobalSearchScreen(
    viewModel: MainViewModel,
    topNavFocusRequester: FocusRequester? = null,
    contentEntryFocusRequester: FocusRequester? = null,
    topNavHasFocus: Boolean = false
) {
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val query by viewModel.searchQuery.collectAsState()
    val serverFilterId by viewModel.searchServerFilterId.collectAsState()
    val servers by viewModel.settingsStore.servers.collectAsState()
    val results by viewModel.searchResults.collectAsState()
    val recentSearches by viewModel.recentSearches.collectAsState()
    val indexedCount by viewModel.indexedMediaCount.collectAsState()
    val isSearching by viewModel.isSearching.collectAsState()
    var confirmClear by remember { mutableStateOf(false) }
    if (confirmClear) {
        TvConfirmDialog("清空搜索记录？", "将删除本机保存的全部搜索词。", "确认清空",
            onDismiss = { confirmClear = false }) { viewModel.clearRecentSearches() }
    }
    var showSystemInput by remember { mutableStateOf(false) }
    val localKeyAFocus = remember { FocusRequester() }
    val keyAFocus = contentEntryFocusRequester ?: localKeyAFocus
    val systemInputFocus = remember { FocusRequester() }
    val firstResultFocus = remember { FocusRequester() }
    val savedResultFocus = remember { FocusRequester() }
    var pendingSearchRestoreKey by remember { mutableStateOf(viewModel.savedSearchFocusKey) }
    val narrow = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 900
    var resultsOpen by remember { mutableStateOf(pendingSearchRestoreKey != null || query.isNotBlank()) }
    var restorePad by remember { mutableStateOf(false) }
    val backToPad = keyAFocus

    val searchGridState = rememberLazyGridState(
        initialFirstVisibleItemIndex = viewModel.savedSearchScrollIndex,
        initialFirstVisibleItemScrollOffset = viewModel.savedSearchScrollOffset
    )

    BackHandler(enabled = !topNavHasFocus && topNavFocusRequester != null) {
        pendingSearchRestoreKey = null
        viewModel.savedSearchScrollIndex = 0
        viewModel.savedSearchScrollOffset = 0
        viewModel.savedSearchFocusKey = null
        coroutineScope.launch {
            runCatching { searchGridState.scrollToItem(0, 0) }
            withFrameNanos { }
            requestFocusSafely(topNavFocusRequester)
        }
    }

    BackHandler(enabled = narrow && resultsOpen) { resultsOpen = false; restorePad = true }
    LaunchedEffect(narrow, resultsOpen) {
        if (narrow && resultsOpen) requestFocusSafely(backToPad)
        else if (narrow && restorePad) { requestFocusSafely(keyAFocus); restorePad = false }
    }

    BackHandler(enabled = showSystemInput) {
        showSystemInput = false
        requestFocusSafely(keyAFocus)
    }

    LaunchedEffect(showSystemInput) {
        if (showSystemInput) {
            focusWhenPlaced(systemInputFocus)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.savedSearchScrollIndex = searchGridState.firstVisibleItemIndex
            viewModel.savedSearchScrollOffset = searchGridState.firstVisibleItemScrollOffset
        }
    }

    val navFocused by rememberUpdatedState(topNavHasFocus)
    LaunchedEffect(query, serverFilterId) {
        if (pendingSearchRestoreKey == null) searchGridState.requestScrollToItem(0)
    }
    LaunchedEffect(results, resultsOpen) {
        val key = pendingSearchRestoreKey ?: return@LaunchedEffect
        if (results.isEmpty() || (narrow && !resultsOpen) || navFocused) return@LaunchedEffect
        val target = results.indexOfFirst { "${it.serverId}_${it.id}" == key }
        if (target >= 0 && searchGridState.layoutInfo.visibleItemsInfo.none { it.index == target }) {
            searchGridState.scrollToItem(target)
        }
        if (target < 0 || !focusWhenPlaced(savedResultFocus) { !navFocused }) {
            if (navFocused) return@LaunchedEffect
            searchGridState.scrollToItem(0)
            focusWhenPlaced(firstResultFocus) { !navFocused }
        }
        pendingSearchRestoreKey = null
        viewModel.savedSearchFocusKey = null
    }

    val keysRows = remember {
        listOf(
            listOf("A", "B", "C", "D", "E", "F", "G"),
            listOf("H", "I", "J", "K", "L", "M", "N"),
            listOf("O", "P", "Q", "R", "S", "T", "U"),
            listOf("V", "W", "X", "Y", "Z", "0", "1"),
            listOf("2", "3", "4", "5", "6", "7", "8", "9")
        )
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .padding(
                top = 84.dp,
                start = if (narrow) 38.dp else 48.dp,
                end = 38.dp,
                bottom = 12.dp
            )
            .escapeUpToTopNav(focusManager, topNavFocusRequester),
        horizontalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        // Left: Clean TV Remote Alphanumeric Pad
        if (!narrow || !resultsOpen) Column(
            modifier = Modifier
                .then(if (narrow) Modifier.fillMaxWidth() else Modifier.width(308.dp))
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF121216))
                .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(18.dp))
                .padding(20.dp)
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionRight) {
                        val hasRightTarget = results.isNotEmpty() || (query.isBlank() && recentSearches.isNotEmpty())
                        if (!focusManager.moveFocus(FocusDirection.Right) && hasRightTarget) {
                            requestFocusSafely(firstResultFocus)
                        }
                        true
                    } else false
                },
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF1A1A20))
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                Text(
                    text = query.ifBlank { "输入片名或首字母..." },
                    color = if (query.isBlank()) OneTvColors.TextMuted else Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (narrow) TvActionButton("查看结果 (${results.size})", compact = true, onClick = { showSystemInput = false; resultsOpen = true })
                TvActionButton(
                    text = "空格",
                    icon = AppIcons.SpaceBar,
                    compact = true,
                    onClick = { viewModel.updateSearchQuery("$query ") }
                )
                TvActionButton(
                    text = "退格",
                    icon = AppIcons.Backspace,
                    compact = true,
                    onClick = {
                        if (query.isNotEmpty()) viewModel.updateSearchQuery(query.dropLast(1))
                    }
                )
                TvActionButton(
                    text = "清空",
                    icon = AppIcons.DeleteSweep,
                    compact = true,
                    onClick = { viewModel.updateSearchQuery("") }
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                keysRows.forEach { row ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        row.forEach { ch ->
                            TvFocusableBox(
                                onClick = { viewModel.updateSearchQuery(query + ch) },
                                focusRequester = if (ch == "A") keyAFocus else null,
                                shape = RoundedCornerShape(8.dp),
                                focusScale = 1.08f,
                                backgroundColor = Color(0x16FFFFFF),
                                focusedBackgroundColor = OneTvColors.FocusFill,
                                unfocusedBorderColor = Color.Transparent,
                                focusedBorderWidth = 0.dp,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(36.dp)
                            ) { isFocused ->
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = ch,
                                        color = if (isFocused) OneTvColors.FocusInk else Color.White,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            TvActionButton(
                text = if (showSystemInput) "收起中文输入法" else "唤起系统中文输入",
                icon = AppIcons.Keyboard,
                compact = true,
                onClick = { showSystemInput = !showSystemInput }
            )
            if (showSystemInput) {
                OutlinedTextField(
                    value = query,
                    onValueChange = {
                        pendingSearchRestoreKey = null
                        viewModel.updateSearchQuery(it)
                    },
                    singleLine = true,
                    placeholder = { Text("输入中文片名", fontSize = 12.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.White,
                        unfocusedBorderColor = OneTvColors.GlassBorder,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(systemInputFocus)
                )
            }
        }

        // Right: Multi-Emby Search Results
        if (!narrow || resultsOpen) Column(
            modifier = Modifier
                .weight(1f)
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.DirectionLeft) {
                        if (!focusManager.moveFocus(FocusDirection.Left)) {
                            requestFocusSafely(keyAFocus)
                        }
                        true
                    } else false
                }
        ) {
            if (narrow) {
                TvActionButton(
                    text = "返回搜索",
                    compact = true,
                    focusRequester = backToPad,
                    modifier = Modifier.padding(horizontal = 10.dp),
                    onClick = { resultsOpen = false; restorePad = true }
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = when {
                        isSearching && results.isNotEmpty() -> "已找到 ${results.size} 部 · 继续搜索中"
                        isSearching -> "正在搜索…"
                        else -> "搜索结果 (${results.size})"
                    },
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold
                )

                if (servers.size > 1) {
                    val searchServerRowState = rememberLazyListState()
                    LazyRow(
                        state = searchServerRowState,
                        modifier = Modifier.tvHorizontalScrollEdgeFade(searchServerRowState, fadeWidth = 12.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        item {
                            TvActionButton(
                                text = "全部",
                                compact = true,
                                isSelected = serverFilterId == null,
                                onClick = { viewModel.updateSearchQuery(query, null) }
                            )
                        }
                        items(servers, key = { "srch_${it.id}" }) { srv ->
                            TvActionButton(
                                text = srv.name,
                                compact = true,
                                isSelected = serverFilterId == srv.id,
                                onClick = { viewModel.updateSearchQuery(query, srv.id) }
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            if (query.isBlank()) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(18.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        val idxText = if (indexedCount > 0) {
                            "已建立本地索引 $indexedCount 部 · 支持中文拼音首字母（如 WBSYS）与英文单词首字母秒搜"
                        } else {
                            "正在后台构建拼音与首字母检索索引..."
                        }
                        SpecBadgePill(
                            text = if (indexedCount > 0) "索引就绪" else "索引构建中",
                            accentColor = if (indexedCount > 0) OneTvColors.StatusOnline else OneTvColors.AccentGold,
                            filled = true
                        )
                        Text(
                            text = idxText,
                            color = OneTvColors.TextSecondary,
                            fontSize = 12.sp
                        )
                    }

                    if (recentSearches.isNotEmpty()) {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = AppIcons.History,
                                        contentDescription = null,
                                        tint = OneTvColors.TextSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = "最近搜索",
                                        color = Color.White,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                                TvActionButton(
                                    text = "清空历史",
                                    compact = true,
                                    onClick = { confirmClear = true }
                                )
                            }
                            val recentRowState = rememberLazyListState()
                            LazyRow(
                                state = recentRowState,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .tvHorizontalScrollEdgeFade(recentRowState, fadeWidth = 16.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItemsIndexed(recentSearches, key = { _, term -> "recent_$term" }) { idx, term ->
                                    TvActionButton(
                                        text = term,
                                        focusRequester = if (idx == 0) firstResultFocus else null,
                                        compact = true,
                                        onClick = { viewModel.updateSearchQuery(term) }
                                    )
                                }
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color(0x10FFFFFF))
                                .padding(24.dp)
                        ) {
                            Text(
                                text = "在左侧输入拼音首字母（如输入 WBSYS 找《我不是药神》）或英文首字母（如 LOTR / DH），支持多台 Emby 服务器聚合瞬时检索。",
                                color = OneTvColors.TextMuted,
                                fontSize = 13.sp,
                                lineHeight = 20.sp
                            )
                        }
                    }
                }
            } else if (results.isEmpty() && !isSearching) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("未找到匹配的影视内容", color = OneTvColors.TextMuted, fontSize = 14.sp)
                }
            } else {
                LazyVerticalGrid(
                    state = searchGridState,
                    columns = GridCells.Adaptive(minSize = if (LocalBrowsingStyle.current.dense) 122.dp else 148.dp),
                    contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 10.dp, bottom = 84.dp),
                    horizontalArrangement = Arrangement.spacedBy(18.dp),
                    verticalArrangement = Arrangement.spacedBy(18.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    itemsIndexed(
                        items = results,
                        key = { _, it -> "${it.serverId}_${it.id}" },
                        contentType = { _, _ -> "poster_card" }
                    ) { idx, item ->
                        val cardKey = "${item.serverId}_${item.id}"
                        val cardFocusReq = when {
                            pendingSearchRestoreKey == cardKey -> savedResultFocus
                            idx == 0 -> firstResultFocus
                            else -> null
                        }
                        TvPosterCard(
                            item = item,
                            focusRequester = cardFocusReq,
                            showServerTag = servers.size > 1,
                            onClick = {
                                viewModel.savedSearchFocusKey = cardKey
                                viewModel.openSearchResult(item)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String? = null,
    trailingText: String? = null,
    onTrailingClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                color = Color.White,
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = OneTvColors.TextMuted,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(bottom = 2.dp)
                )
            }
        }

        if (trailingText != null && onTrailingClick != null) {
            TvActionButton(
                text = trailingText,
                compact = true,
                onClick = onTrailingClick
            )
        }
    }
}
