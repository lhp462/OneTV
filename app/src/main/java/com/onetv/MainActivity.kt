package com.onetv

import android.annotation.SuppressLint
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.KeyEvent
import android.view.WindowManager
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.onetv.core.player.DisplayRefreshRateManager
import com.onetv.ui.MainViewModel
import com.onetv.ui.NavTab
import com.onetv.ui.ScreenRoute
import com.onetv.ui.common.calculateOverscanPadding
import com.onetv.ui.modals.QrQuickConnectModal
import com.onetv.ui.modals.ServerSwitcherModal
import com.onetv.ui.screens.AdaptiveVideoPlayerScreen
import com.onetv.ui.screens.DecoderSettingsScreen
import com.onetv.ui.screens.GlobalSearchScreen
import com.onetv.ui.screens.HomeDashboardScreen
import com.onetv.ui.screens.ItemDetailScreen
import com.onetv.ui.screens.LibrariesOverviewScreen
import com.onetv.ui.screens.LibraryCatalogGridScreen
import com.onetv.ui.screens.OneTvTopNavBar
import com.onetv.ui.screens.SourcesManagementScreen
import com.onetv.ui.theme.OneTvColors
import com.onetv.ui.theme.OneTvTheme
import com.onetv.ui.theme.BrowsingStyle
import com.onetv.ui.theme.LocalBrowsingStyle
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private var displayListenerRegistered = false
    private val displayRefreshListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) {
                publishCurrentDisplayRefreshTelemetry()
            }
        }
    }

    private fun publishCurrentDisplayRefreshTelemetry() {
        val fps = viewModel.playerController.uiState.value.frameRate
            .takeIf { it > 0f } ?: viewModel.playerController.sessionBridge.mediaHintFrameRate
        val status = DisplayRefreshRateManager.queryCurrentStatus(this, fps)
        viewModel.playerController.sessionBridge.updateTelemetry {
            it.copy(
                displayRefreshRateHz = status.activeRefreshRateHz,
                displaySameResModeCount = status.supportedSameResModeCount
            )
        }
    }

    private val videoStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.onLocalStoragePermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyImmersiveStickyFullscreen()

        // Manage window flags & runtime permissions in Activity lifecycleScope (zero root Compose recomposition!)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(
                        viewModel.currentRoute.map { it is ScreenRoute.Player }.distinctUntilChanged(),
                        viewModel.playerController.uiState.map { it.isPlaying }.distinctUntilChanged()
                    ) { inPlayer, isPlaying -> inPlayer && isPlaying }
                        .distinctUntilChanged()
                        .collect { keepScreenOn ->
                            // OLED burn-in protection: hold FLAG_KEEP_SCREEN_ON ONLY during active playback
                            if (keepScreenOn) {
                                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            } else {
                                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                            }
                        }
                }
                launch {
                    viewModel.localStoragePermissionEvents.collect {
                        videoStoragePermissionLauncher.launch(MainViewModel.requiredLocalVideoPermission())
                    }
                }
                launch {
                    combine(
                        viewModel.currentRoute,
                        viewModel.playerController.uiState.map { it.frameRate }.distinctUntilChanged(),
                        viewModel.settingsStore.settings.map { it.autoFrameRateMode }.distinctUntilChanged()
                    ) { route, detectedFps, afrMode ->
                        Triple(route as? ScreenRoute.Player, detectedFps, afrMode)
                    }.collect { (playerRoute, detectedFps, afrMode) ->
                        if (playerRoute != null) {
                            val effectiveFps = detectedFps.takeIf { it > 0f }
                                ?: playerRoute.selectedSource.videoSpec.frameRate
                            val status = DisplayRefreshRateManager.applyForPlayback(
                                activity = this@MainActivity,
                                videoFps = effectiveFps,
                                afrMode = afrMode
                            )
                            viewModel.playerController.sessionBridge.updateTelemetry {
                                it.copy(
                                    displayRefreshRateHz = status.activeRefreshRateHz,
                                    displaySameResModeCount = status.supportedSameResModeCount
                                )
                            }
                        } else {
                            DisplayRefreshRateManager.restoreDefault(this@MainActivity)
                        }
                    }
                }
            }
        }

        handleExternalVideoIntent(intent)

        setContent {
            OneTvTheme {
                OneTvRootApp(
                    viewModel = viewModel,
                    onExitApp = { finish() }
                )
            }
        }
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        return try {
            super.dispatchKeyEvent(event)
        } catch (e: IllegalStateException) {
            // Belt-and-suspenders TV guard against transient detached LayoutCoordinates during rapid D-pad mashing
            if (e.message?.contains("isAttached") == true) {
                Log.w("OneTV", "Ignored transient detached-coordinate focus race on key=${event.keyCode}", e)
                true
            } else {
                throw e
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!displayListenerRegistered) {
            runCatching {
                val dm = getSystemService(DISPLAY_SERVICE) as? DisplayManager
                dm?.registerDisplayListener(displayRefreshListener, Handler(Looper.getMainLooper()))
                displayListenerRegistered = true
            }
        }
        publishCurrentDisplayRefreshTelemetry()
    }

    override fun onResume() {
        super.onResume()
        applyImmersiveStickyFullscreen()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        if (displayListenerRegistered) {
            runCatching {
                val dm = getSystemService(DISPLAY_SERVICE) as? DisplayManager
                dm?.unregisterDisplayListener(displayRefreshListener)
            }
            displayListenerRegistered = false
        }
        DisplayRefreshRateManager.restoreDefault(this)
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
        setIntent(intent)
        handleExternalVideoIntent(intent)
    }

    private fun handleExternalVideoIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_VIEW) {
            val uri = intent.data ?: return
            val title = intent.getStringExtra("title")
                ?: intent.getStringExtra(Intent.EXTRA_TITLE)
                ?: uri.lastPathSegment
                ?: "外部视频"
            // Consume once so config change / recreation never replays the external intent
            intent.action = null
            intent.data = null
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
    val showServerSwitcher by viewModel.showServerSwitcher.collectAsState()
    val showQrModal by viewModel.showQrModal.collectAsState()
    val overscanPct by remember(viewModel) {
        viewModel.settingsStore.settings.map { it.overscanMarginPercent.coerceIn(0, 8) }.distinctUntilChanged()
    }.collectAsState(initial = 0)

    val style by remember(viewModel) {
        viewModel.settingsStore.settings.map {
            BrowsingStyle(it.smoothUi, it.largeUiText, it.densePosters, it.dynamicBackdrop)
        }.distinctUntilChanged()
    }.collectAsState(initial = BrowsingStyle())
    val density = LocalDensity.current
    val browsingDensity = remember(density, style.largeText) {
        if (style.largeText) Density(density.density, density.fontScale * 1.1f) else density
    }
    val cfg = LocalConfiguration.current
    val (overscanHorizDp, overscanVertDp) = calculateOverscanPadding(
        overscanPercent = overscanPct,
        screenWidthDp = cfg.screenWidthDp,
        screenHeightDp = cfg.screenHeightDp
    )

    var rootExitConfirmVisible by remember { mutableStateOf(false) }
    var lastRootExitBackMs by remember { mutableLongStateOf(0L) }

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
        CompositionLocalProvider(
            LocalBrowsingStyle provides style,
            LocalDensity provides if (route is ScreenRoute.Player) density else browsingDensity
        ) {
            when (val r = route) {
                is ScreenRoute.Player -> {
                    AdaptiveVideoPlayerScreen(viewModel = viewModel, route = r)
                }

                is ScreenRoute.ItemDetail -> {
                    ItemDetailScreen(viewModel = viewModel)
                }

                is ScreenRoute.LibraryCatalog -> {
                    LibraryCatalogHost(viewModel = viewModel, library = r.library)
                }

                is ScreenRoute.MainTab -> {
                    MainTabHost(viewModel = viewModel, tab = r.tab)
                }
            }
        }

        // Isolated modal & toast hosts so latency/toast/update ticks NEVER recompose active screens!
        ServerSwitcherHost(viewModel = viewModel, visible = showServerSwitcher)

        if (showQrModal) {
            Dialog(
                onDismissRequest = { viewModel.setQrModalVisible(false) },
                properties = DialogProperties(usePlatformDefaultWidth = false)
            ) {
                QrQuickConnectModal(
                    viewModel = viewModel,
                    onDismiss = { viewModel.setQrModalVisible(false) }
                )
            }
        }

        ToastAndExitPromptHost(
            viewModel = viewModel,
            isPlayerRoute = route is ScreenRoute.Player,
            rootExitConfirmVisible = rootExitConfirmVisible,
            modifier = Modifier.fillMaxSize()
        )
    }
}

@Composable
private fun LibraryCatalogHost(
    viewModel: MainViewModel,
    library: com.onetv.model.MediaLibraryView
) {
    val servers by viewModel.settingsStore.servers.collectAsState()
    val selectedScope by viewModel.selectedServerScope.collectAsState()
    val hasUpdate by remember(viewModel) {
        viewModel.updateState.map { it.hasUpdate }.distinctUntilChanged()
    }.collectAsState(initial = false)

    val topNavFocus = remember { FocusRequester() }
    val contentEntryFocus = remember { FocusRequester() }
    var topNavHasFocus by remember { mutableStateOf(false) }
    Box(modifier = Modifier.fillMaxSize()) {
        LibraryCatalogGridScreen(
            viewModel = viewModel,
            library = library,
            topBarPadding = 84.dp,
            topNavFocusRequester = topNavFocus,
            contentEntryFocusRequester = contentEntryFocus,
            topNavHasFocus = topNavHasFocus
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
                    library,
                    viewModel.activeCatalogSort.value,
                    viewModel.activeCatalogFilter.value,
                    viewModel.activeCatalogSortOrder.value
                )
            },
            hasAppUpdate = hasUpdate,
            activeTabFocusRequester = topNavFocus,
            contentEntryFocusRequester = contentEntryFocus,
            onFocusPresenceChanged = { topNavHasFocus = it }
        )
    }
}

@Composable
private fun MainTabHost(
    viewModel: MainViewModel,
    tab: NavTab
) {
    val servers by viewModel.settingsStore.servers.collectAsState()
    val selectedScope by viewModel.selectedServerScope.collectAsState()
    val hasUpdate by remember(viewModel) {
        viewModel.updateState.map { it.hasUpdate }.distinctUntilChanged()
    }.collectAsState(initial = false)

    val topNavFocus = remember { FocusRequester() }
    val contentEntryFocus = remember(tab) { FocusRequester() }
    var topNavHasFocus by remember { mutableStateOf(false) }

    Box(modifier = Modifier.fillMaxSize()) {
        when (tab) {
            NavTab.HOME -> {
                val homeState by viewModel.homeState.collectAsState()
                val isHomeLoading by viewModel.isHomeLoading.collectAsState()
                HomeDashboardScreen(
                    viewModel = viewModel,
                    dashboard = homeState,
                    isLoading = isHomeLoading,
                    topNavFocusRequester = topNavFocus,
                    contentEntryFocusRequester = contentEntryFocus,
                    topNavHasFocus = topNavHasFocus
                )
            }
            NavTab.LIBRARIES -> {
                val homeState by viewModel.homeState.collectAsState()
                LibrariesOverviewScreen(
                    viewModel = viewModel,
                    dashboard = homeState,
                    topNavFocusRequester = topNavFocus,
                    contentEntryFocusRequester = contentEntryFocus,
                    topNavHasFocus = topNavHasFocus
                )
            }
            NavTab.SEARCH -> GlobalSearchScreen(
                viewModel = viewModel,
                topNavFocusRequester = topNavFocus,
                contentEntryFocusRequester = contentEntryFocus,
                topNavHasFocus = topNavHasFocus
            )
            NavTab.SOURCES -> SourcesManagementScreen(
                viewModel = viewModel,
                topNavFocusRequester = topNavFocus,
                contentEntryFocusRequester = contentEntryFocus,
                topNavHasFocus = topNavHasFocus
            )
            NavTab.SETTINGS -> DecoderSettingsScreen(
                viewModel = viewModel,
                topNavFocusRequester = topNavFocus,
                contentEntryFocusRequester = contentEntryFocus,
                topNavHasFocus = topNavHasFocus
            )
        }

        OneTvTopNavBar(
            selectedTab = tab,
            servers = servers,
            selectedScope = selectedScope,
            onSelectTab = { viewModel.switchMainTab(it) },
            onOpenServerSwitcher = { viewModel.setServerSwitcherVisible(true) },
            onOpenQrModal = { viewModel.setQrModalVisible(true) },
            onRefresh = { viewModel.refreshHome() },
            hasAppUpdate = hasUpdate,
            activeTabFocusRequester = topNavFocus,
            contentEntryFocusRequester = contentEntryFocus,
            onFocusPresenceChanged = { topNavHasFocus = it }
        )
    }
}

@Composable
private fun ServerSwitcherHost(
    viewModel: MainViewModel,
    visible: Boolean
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut()
    ) {
        val servers by viewModel.settingsStore.servers.collectAsState()
        val selectedScope by viewModel.selectedServerScope.collectAsState()
        val latencies by viewModel.serverLatenciesMs.collectAsState()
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
}

@Composable
private fun ToastAndExitPromptHost(
    viewModel: MainViewModel,
    isPlayerRoute: Boolean,
    rootExitConfirmVisible: Boolean,
    modifier: Modifier = Modifier
) {
    val toast by viewModel.toastMessage.collectAsState()
    val preparing by viewModel.preparingPlayback.collectAsState()
    var showPreparation by remember { mutableStateOf(false) }
    BackHandler(enabled = preparing && !isPlayerRoute) { viewModel.cancelPlaybackRequest() }
    LaunchedEffect(preparing) {
        showPreparation = false
        if (preparing) {
            delay(350)
            showPreparation = true
        }
    }

    LaunchedEffect(toast) {
        if (toast != null) {
            delay(3000L)
            viewModel.clearToast()
        }
    }

    val activePrompt = when {
        showPreparation && preparing -> if (isPlayerRoute) "正在切换片源…" else "正在获取片源 · 返回取消"
        rootExitConfirmVisible -> "再按一次返回键退出应用"
        else -> toast
    }
    val promptInPlayer = isPlayerRoute && !rootExitConfirmVisible

    Box(modifier = modifier) {
        AnimatedVisibility(
            visible = activePrompt != null,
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
                    text = activePrompt.orEmpty(),
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
