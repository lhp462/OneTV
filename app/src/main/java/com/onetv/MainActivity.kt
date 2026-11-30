package com.onetv

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.onetv.model.MediaServerConfig
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.ui.MainViewModel
import com.onetv.ui.NavTab
import com.onetv.ui.ScreenRoute
import com.onetv.ui.components.SpecBadgePill
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.TvFocusableBox
import com.onetv.ui.screens.AdaptiveVideoPlayerScreen
import com.onetv.ui.screens.OneTvTopNavBar
import com.onetv.ui.screens.DecoderSettingsScreen
import com.onetv.ui.screens.GlobalSearchScreen
import com.onetv.ui.screens.HomeDashboardScreen
import com.onetv.ui.screens.ItemDetailScreen
import com.onetv.ui.screens.LibrariesOverviewScreen
import com.onetv.ui.screens.LibraryCatalogGridScreen
import com.onetv.ui.screens.SourcesManagementScreen
import com.onetv.ui.theme.OneTvColors
import com.onetv.ui.theme.OneTvTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val videoStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onLocalStoragePermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyImmersiveStickyFullscreen()

        setContent {
            val route by viewModel.currentRoute.collectAsState()
            val playerUiState by viewModel.playerController.uiState.collectAsState()
            val storagePermReqId by viewModel.localStoragePermissionRequestId.collectAsState()
            val keepScreenOn = route is ScreenRoute.Player && playerUiState.isPlaying

            LaunchedEffect(storagePermReqId) {
                if (storagePermReqId > 0) {
                    videoStoragePermissionLauncher.launch(MainViewModel.requiredLocalVideoPermission())
                }
            }

            // OLED burn-in protection: hold FLAG_KEEP_SCREEN_ON only during active video playback,
            // allowing TV screensaver / auto-dim when idle on menus or left paused!
            LaunchedEffect(keepScreenOn) {
                if (keepScreenOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }

            LaunchedEffect(Unit) {
                handleExternalVideoIntent(intent)
            }
            OneTvTheme {
                OneTvRootApp(
                    viewModel = viewModel,
                    onExitApp = { finish() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveStickyFullscreen()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackgrounded()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveStickyFullscreen()
        }
    }

    private fun applyImmersiveStickyFullscreen() {
        runCatching {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleExternalVideoIntent(intent)
    }

    private fun handleExternalVideoIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            val title = intent.getStringExtra("title")
                ?: intent.getStringExtra(Intent.EXTRA_TITLE)
                ?: uri.lastPathSegment
                ?: "外部视频"
            viewModel.playDirectUrl(title, uri.toString())
        }
    }
}

@Composable
private fun OneTvRootApp(
    viewModel: MainViewModel,
    onExitApp: () -> Unit
) {
    val route by viewModel.currentRoute.collectAsState()
    val servers by viewModel.settingsStore.servers.collectAsState()
    val selectedScope by viewModel.selectedServerScope.collectAsState()
    val latencies by viewModel.serverLatenciesMs.collectAsState()
    val homeState by viewModel.homeState.collectAsState()
    val isHomeLoading by viewModel.isHomeLoading.collectAsState()
    val showServerSwitcher by viewModel.showServerSwitcher.collectAsState()
    val showQrModal by viewModel.showQrModal.collectAsState()
    val toast by viewModel.toastMessage.collectAsState()
    val updateState by viewModel.updateState.collectAsState()
    val settings by viewModel.settingsStore.settings.collectAsState()
    val overscanPct = settings.overscanMarginPercent.coerceIn(0, 8)
    val overscanHorizDp = (overscanPct * 4.8f).dp
    val overscanVertDp = (overscanPct * 2.7f).dp

    var rootExitConfirmVisible by remember { mutableStateOf(false) }
    var lastRootExitBackMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(3000L)
            viewModel.clearToast()
        }
    }

    LaunchedEffect(rootExitConfirmVisible, lastRootExitBackMs) {
        if (rootExitConfirmVisible) {
            delay(2500L)
            rootExitConfirmVisible = false
        }
    }

    BackHandler(enabled = route !is ScreenRoute.Player || showServerSwitcher || showQrModal) {
        if (viewModel.navigateBack()) {
            rootExitConfirmVisible = false
        } else {
            val now = System.currentTimeMillis()
            if (rootExitConfirmVisible && now - lastRootExitBackMs <= 2500L) {
                rootExitConfirmVisible = false
                onExitApp()
            } else {
                lastRootExitBackMs = now
                rootExitConfirmVisible = true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OneTvColors.BackgroundDeep)
            .let { mod ->
                if (route !is ScreenRoute.Player && overscanPct > 0) {
                    mod.padding(horizontal = overscanHorizDp, vertical = overscanVertDp)
                } else mod
            }
    ) {
        when (val r = route) {
            is ScreenRoute.Player -> {
                AdaptiveVideoPlayerScreen(viewModel = viewModel, route = r)
            }

            is ScreenRoute.ItemDetail -> {
                ItemDetailScreen(viewModel = viewModel)
            }

            is ScreenRoute.LibraryCatalog -> {
                val topNavFocus = remember { FocusRequester() }
                val contentEntryFocus = remember { FocusRequester() }
                Box(modifier = Modifier.fillMaxSize()) {
                    LibraryCatalogGridScreen(
                        viewModel = viewModel,
                        library = r.library,
                        topBarPadding = 84.dp,
                        topNavFocusRequester = topNavFocus,
                        contentEntryFocusRequester = contentEntryFocus
                    )
                    OneTvTopNavBar(
                        selectedTab = NavTab.LIBRARIES,
                        servers = servers,
                        selectedScope = selectedScope,
                        onSelectTab = { viewModel.switchMainTab(it) },
                        onOpenServerSwitcher = { viewModel.setServerSwitcherVisible(true) },
                        onOpenQrModal = { viewModel.setQrModalVisible(true) },
                        onRefresh = {
                            viewModel.reloadLibraryCatalog(
                                r.library,
                                viewModel.activeCatalogSort.value,
                                viewModel.activeCatalogFilter.value
                            )
                        },
                        hasAppUpdate = updateState.hasUpdate,
                        activeTabFocusRequester = topNavFocus,
                        contentEntryFocusRequester = contentEntryFocus
                    )
                }
            }

            is ScreenRoute.MainTab -> {
                val topNavFocus = remember { FocusRequester() }
                val contentEntryFocus = remember(r.tab) { FocusRequester() }
                Box(modifier = Modifier.fillMaxSize()) {
                    // Full-bleed screen content beneath floating translucent navigation bar
                    when (r.tab) {
                        NavTab.HOME -> HomeDashboardScreen(
                            viewModel = viewModel,
                            dashboard = homeState,
                            isLoading = isHomeLoading,
                            topNavFocusRequester = topNavFocus,
                            contentEntryFocusRequester = contentEntryFocus
                        )
                        NavTab.LIBRARIES -> LibrariesOverviewScreen(
                            viewModel = viewModel,
                            dashboard = homeState,
                            topNavFocusRequester = topNavFocus,
                            contentEntryFocusRequester = contentEntryFocus
                        )
                        NavTab.SEARCH -> GlobalSearchScreen(
                            viewModel = viewModel,
                            topNavFocusRequester = topNavFocus,
                            contentEntryFocusRequester = contentEntryFocus
                        )
                        NavTab.SOURCES -> SourcesManagementScreen(
                            viewModel = viewModel,
                            topNavFocusRequester = topNavFocus,
                            contentEntryFocusRequester = contentEntryFocus
                        )
                        NavTab.SETTINGS -> DecoderSettingsScreen(
                            viewModel = viewModel,
                            topNavFocusRequester = topNavFocus,
                            contentEntryFocusRequester = contentEntryFocus
                        )
                    }

                    OneTvTopNavBar(
                        selectedTab = r.tab,
                        servers = servers,
                        selectedScope = selectedScope,
                        onSelectTab = { viewModel.switchMainTab(it) },
                        onOpenServerSwitcher = { viewModel.setServerSwitcherVisible(true) },
                        onOpenQrModal = { viewModel.setQrModalVisible(true) },
                        onRefresh = { viewModel.refreshHome() },
                        hasAppUpdate = updateState.hasUpdate,
                        activeTabFocusRequester = topNavFocus,
                        contentEntryFocusRequester = contentEntryFocus
                    )
                }
            }
        }

        // Multi-Emby Quick Switcher Overlay
        AnimatedVisibility(
            visible = showServerSwitcher,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            ServerSwitcherModal(
                servers = servers,
                selectedScope = selectedScope,
                latenciesMs = latencies,
                onSelectScope = { scope -> viewModel.selectServerScope(scope) },
                onManageServers = {
                    viewModel.setServerSwitcherVisible(false)
                    viewModel.switchMainTab(NavTab.SOURCES)
                },
                onDismiss = { viewModel.setServerSwitcherVisible(false) }
            )
        }

        // Phone Scan Quick-Setup & Subtitle Airdrop Modal
        AnimatedVisibility(
            visible = showQrModal,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            QrQuickConnectModal(
                viewModel = viewModel,
                onDismiss = { viewModel.setQrModalVisible(false) }
            )
        }

        // High-Visibility Confirmation / Toast Pill (Top-Center during playback so OSD dock is never obscured, Bottom-Center elsewhere)
        val activeBottomPrompt = if (rootExitConfirmVisible) "再按一次返回键退出应用" else toast
        val promptInPlayer = route is ScreenRoute.Player && !rootExitConfirmVisible
        AnimatedVisibility(
            visible = activeBottomPrompt != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = if (promptInPlayer) {
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp)
            } else {
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 58.dp)
            }
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xF218181E))
                    .border(1.5.dp, Color(0x55FFFFFF), RoundedCornerShape(50))
                    .padding(horizontal = 26.dp, vertical = 11.dp)
            ) {
                Text(
                    text = activeBottomPrompt.orEmpty(),
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun ServerSwitcherModal(
    servers: List<MediaServerConfig>,
    selectedScope: String,
    latenciesMs: Map<String, Long?>,
    onSelectScope: (String) -> Unit,
    onManageServers: () -> Unit,
    onDismiss: () -> Unit
) {
    val firstFocus = remember { FocusRequester() }
    val manageFocus = remember { FocusRequester() }
    LaunchedEffect(servers.isEmpty()) {
        delay(60L)
        if (servers.isEmpty()) {
            runCatching { manageFocus.requestFocus() }
        } else {
            runCatching { firstFocus.requestFocus() }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xB8000000))
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .width(520.dp)
                .focusProperties { exit = { FocusRequester.Cancel } }
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xF5141418))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(20.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "切换媒体服务器",
                        color = Color.White,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "支持多 Emby 聚合浏览或单独进入指定服务器",
                        color = OneTvColors.TextMuted,
                        fontSize = 12.sp
                    )
                }
                TvActionButton(
                    text = "管理 / 添加",
                    icon = Icons.Default.Add,
                    focusRequester = manageFocus,
                    compact = true,
                    onClick = onManageServers
                )
            }

            if (servers.isEmpty()) {
                Text(
                    text = "尚未添加任何媒体服务器，请点击右上角「管理 / 添加」或使用手机扫码添加。",
                    color = OneTvColors.TextSecondary,
                    fontSize = 13.sp,
                    modifier = Modifier.padding(vertical = 12.dp)
                )
            } else {
                LazyColumn(
                    modifier = Modifier.heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (servers.size > 1) {
                        item(key = SERVER_SCOPE_ALL) {
                            val isAllSelected = selectedScope == SERVER_SCOPE_ALL
                            ServerChoiceRow(
                                title = "全部服务器聚合 (${servers.size})",
                                subtitle = "合并展示所有 Emby / 媒体源的播放记录与最新入库",
                                badge = "聚合",
                                latencyMs = null,
                                isSelected = isAllSelected,
                                focusRequester = firstFocus,
                                onClick = { onSelectScope(SERVER_SCOPE_ALL) }
                            )
                        }
                    }

                    items(servers, key = { it.id }) { srv ->
                        val selected = selectedScope == srv.id
                        val hostInfo = buildList {
                            add(srv.baseUrl.removePrefix("http://").removePrefix("https://"))
                            if (srv.username.isNotBlank()) add(srv.username)
                        }.joinToString(" · ")
                        ServerChoiceRow(
                            title = srv.name,
                            subtitle = hostInfo,
                            badge = srv.type.displayLabel,
                            latencyMs = latenciesMs[srv.id],
                            isSelected = selected,
                            focusRequester = if (servers.size == 1) firstFocus else null,
                            onClick = { onSelectScope(srv.id) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ServerChoiceRow(
    title: String,
    subtitle: String,
    badge: String,
    latencyMs: Long?,
    isSelected: Boolean,
    focusRequester: FocusRequester?,
    onClick: () -> Unit
) {
    TvFocusableBox(
        onClick = onClick,
        focusRequester = focusRequester,
        shape = RoundedCornerShape(12.dp),
        focusScale = 1.02f,
        backgroundColor = if (isSelected) Color(0x24FFFFFF) else Color(0x10FFFFFF),
        focusedBackgroundColor = OneTvColors.FocusFill,
        unfocusedBorderColor = if (isSelected) Color(0x40FFFFFF) else Color(0x12FFFFFF),
        focusedBorderWidth = 0.dp,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        modifier = Modifier.fillMaxWidth()
    ) { isFocused ->
        val primaryColor = if (isFocused) OneTvColors.FocusInk else Color.White
        val subColor = if (isFocused) Color(0xFF52525B) else OneTvColors.TextMuted

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    imageVector = Icons.Default.Dns,
                    contentDescription = null,
                    tint = primaryColor,
                    modifier = Modifier.size(18.dp)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = title,
                            color = primaryColor,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!isFocused) {
                            SpecBadgePill(badge, OneTvColors.TextSecondary)
                        }
                    }
                    Text(
                        text = subtitle,
                        color = subColor,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (latencyMs != null) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    if (latencyMs < 250L) OneTvColors.StatusOnline else OneTvColors.AccentGold
                                )
                        )
                        Text(
                            text = "${latencyMs}ms",
                            color = subColor,
                            fontSize = 11.sp
                        )
                    }
                }
                if (isSelected) {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        tint = primaryColor,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun QrQuickConnectModal(
    viewModel: MainViewModel,
    onDismiss: () -> Unit
) {
    val portalUrl by viewModel.portalUrl.collectAsState()
    val qrBitmap by viewModel.portalQrBitmap.collectAsState()
    val closeFocus = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        delay(60L)
        runCatching { closeFocus.requestFocus() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xB8000000))
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.key) {
                        Key.Escape -> {
                            onDismiss()
                            return@onPreviewKeyEvent true
                        }
                        Key.DirectionUp, Key.DirectionDown, Key.DirectionLeft, Key.DirectionRight -> {
                            // Keep focus locked on the modal's Close button so D-Pad never leaks to background screen
                            runCatching { closeFocus.requestFocus() }
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                false
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onDismiss
            ),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .width(660.dp)
                .focusProperties { exit = { FocusRequester.Cancel } }
                .clip(RoundedCornerShape(22.dp))
                .background(Color(0xF5141418))
                .border(1.dp, Color(0x24FFFFFF), RoundedCornerShape(22.dp))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {}
                )
                .padding(28.dp),
            horizontalArrangement = Arrangement.spacedBy(28.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(196.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color.White)
                    .padding(10.dp),
                contentAlignment = Alignment.Center
            ) {
                if (qrBitmap != null) {
                    Image(
                        bitmap = qrBitmap!!.asImageBitmap(),
                        contentDescription = "扫码快配",
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "手机扫码快配与空投",
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = portalUrl.ifBlank { "正在获取局域网地址..." },
                    color = OneTvColors.AccentGold,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "手机连接同一 Wi-Fi 后扫码，可在网页端快速录入多个 Emby / Jellyfin / WebDAV 账号、推送 4K 视频直链或上传外挂字幕。",
                    color = OneTvColors.TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 20.sp
                )
                Spacer(Modifier.height(4.dp))
                TvActionButton(
                    text = "关闭",
                    focusRequester = closeFocus,
                    compact = true,
                    onClick = onDismiss
                )
            }
        }
    }
}
