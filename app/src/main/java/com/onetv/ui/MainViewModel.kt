package com.onetv.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.onetv.BuildConfig
import com.onetv.OneTvApp
import com.onetv.core.player.AdaptivePlayerController
import com.onetv.core.player.PlaybackPolicy
import com.onetv.core.player.MediaSourceSelector
import com.onetv.core.portal.LanConfigPortalServer
import com.onetv.core.update.AppUpdateManager
import com.onetv.core.update.AppUpdateParser
import com.onetv.core.update.AppUpdateUiState
import com.onetv.core.update.InstallLaunchResult
import com.onetv.core.update.UpdateStatus
import com.onetv.data.remote.SmartFilenameParser
import com.onetv.data.repo.CatalogSortHelper
import com.onetv.data.repo.HomeDashboardData
import com.onetv.data.repo.MediaRepository
import com.onetv.data.store.SettingsStore
import com.onetv.model.MediaItemModel
import com.onetv.model.MediaItemType
import com.onetv.model.MediaLibraryView
import com.onetv.model.MediaServerConfig
import com.onetv.model.MediaSourceVersion
import com.onetv.model.PerSeriesSkipConfig
import com.onetv.model.PlayerSettings
import com.onetv.model.SERVER_SCOPE_ALL
import com.onetv.model.ServerType
import com.onetv.ui.common.formatEpisodeCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

enum class CatalogFailure { REFRESH, APPEND }

enum class NavTab(val label: String) {
    HOME("主页"),
    LIBRARIES("资源库"),
    SEARCH("搜索"),
    SOURCES("服务器"),
    SETTINGS("设置")
}

sealed interface ScreenRoute {
    data class MainTab(val tab: NavTab) : ScreenRoute
    data class LibraryCatalog(val library: MediaLibraryView) : ScreenRoute
    data class ItemDetail(val item: MediaItemModel) : ScreenRoute

    @Immutable
    data class Player(
        val item: MediaItemModel,
        val selectedSource: MediaSourceVersion,
        val persistedStreamUrl: String = selectedSource.streamUrl,
        val episodePlaylist: List<MediaItemModel> = emptyList(),
        val currentEpisodeIndex: Int = -1,
        val lookupMs: Long = 0L,
        val resolveMs: Long = 0L,
        val requestStartedMs: Long = 0L
    ) : ScreenRoute
}

@Immutable
data class DetailScreenState(
    val isLoading: Boolean = false,
    val isSeasonLoading: Boolean = false,
    val item: MediaItemModel? = null,
    val seasons: List<MediaItemModel> = emptyList(),
    val selectedSeasonId: String? = null,
    val episodes: List<MediaItemModel> = emptyList(),
    val selectedSourceIndex: Int = 0,
    val resumeTargetEpisode: MediaItemModel? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    val settingsStore = SettingsStore(application)
    val repository = MediaRepository(application, settingsStore)
    val playerController = AdaptivePlayerController(application, settingsStore.settings.value)

    private val routeStack = ArrayDeque<ScreenRoute>().apply {
        addLast(ScreenRoute.MainTab(NavTab.HOME))
    }

    private val _currentRoute = MutableStateFlow<ScreenRoute>(ScreenRoute.MainTab(NavTab.HOME))
    val currentRoute: StateFlow<ScreenRoute> = _currentRoute.asStateFlow()

    private val _selectedServerScope = MutableStateFlow(settingsStore.settings.value.selectedServerScope)
    val selectedServerScope: StateFlow<String> = _selectedServerScope.asStateFlow()

    private val _homeState = MutableStateFlow(HomeDashboardData())
    val homeState: StateFlow<HomeDashboardData> = _homeState.asStateFlow()

    private val _isHomeLoading = MutableStateFlow(true)
    val isHomeLoading: StateFlow<Boolean> = _isHomeLoading.asStateFlow()

    // Dedicated Watch History & Server Filter for Resource Library (资源库) tab
    private val _resourceServerFilterId = MutableStateFlow<String?>(null)
    val resourceServerFilterId: StateFlow<String?> = _resourceServerFilterId.asStateFlow()

    private val _resourceWatchHistory = MutableStateFlow<List<MediaItemModel>>(emptyList())
    val resourceWatchHistory: StateFlow<List<MediaItemModel>> = _resourceWatchHistory.asStateFlow()

    private val _serverLatenciesMs = MutableStateFlow<Map<String, Long?>>(emptyMap())
    val serverLatenciesMs: StateFlow<Map<String, Long?>> = _serverLatenciesMs.asStateFlow()

    private val _libraryCatalogItems = MutableStateFlow<List<MediaItemModel>>(emptyList())
    val libraryCatalogItems: StateFlow<List<MediaItemModel>> = _libraryCatalogItems.asStateFlow()

    private val _libraryCatalogTotalCount = MutableStateFlow(0)
    val libraryCatalogTotalCount: StateFlow<Int> = _libraryCatalogTotalCount.asStateFlow()

    private val _libraryCatalogHasMore = MutableStateFlow(false)
    val libraryCatalogHasMore: StateFlow<Boolean> = _libraryCatalogHasMore.asStateFlow()

    private val _isCatalogLoadingMore = MutableStateFlow(false)
    val isCatalogLoadingMore: StateFlow<Boolean> = _isCatalogLoadingMore.asStateFlow()

    private val _activeCatalogSort = MutableStateFlow(CatalogSortHelper.SORT_DATE_CREATED)
    val activeCatalogSort: StateFlow<String> = _activeCatalogSort.asStateFlow()

    private val _activeCatalogSortOrder = MutableStateFlow(CatalogSortHelper.ORDER_DESC)
    val activeCatalogSortOrder: StateFlow<String> = _activeCatalogSortOrder.asStateFlow()

    private val _activeCatalogFilter = MutableStateFlow("ALL")
    val activeCatalogFilter: StateFlow<String> = _activeCatalogFilter.asStateFlow()

    private var activeCatalogLibrary: MediaLibraryView? = null
    private var catalogLoadJob: Job? = null
    private var catalogLoadMoreJob: Job? = null
    private var refreshHomeJob: Job? = null
    private var openDetailJob: Job? = null
    private var seasonLoadJob: Job? = null
    private var resourceHistoryJob: Job? = null
    private var libraryHistoryJob: Job? = null
    private var playlistUpgradeJob: Job? = null
    private var instantSearchJob: Job? = null
    private var startPlaybackJob: Job? = null
    private val _preparingPlayback = MutableStateFlow(false)
    val preparingPlayback = _preparingPlayback.asStateFlow()

    fun cancelPlaybackRequest() {
        startPlaybackJob?.cancel()
        startPlaybackJob = null
        _preparingPlayback.value = false
    }

    private var allowAutoAdvance = true
    private var lastReportedStoppedItemId: String? = null

    // Cache recent DetailScreenStates so navigating Detail A -> Search(Cast) -> Detail B -> Back -> Back restores Detail A cleanly
    private val detailStateCache = object : LinkedHashMap<String, DetailScreenState>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DetailScreenState>?): Boolean = size > 6
    }

    // Remember per-row horizontal scroll state on HomeDashboardScreen across back navigation
    val savedHomeRowScrolls = HashMap<String, Pair<Int, Int>>()

    private val _localStoragePermissionEvents = Channel<Unit>(Channel.BUFFERED)
    val localStoragePermissionEvents: Flow<Unit> = _localStoragePermissionEvents.receiveAsFlow()
    private var localPermissionPromptedThisSession = false

    private val _libraryWatchHistory = MutableStateFlow<List<MediaItemModel>>(emptyList())
    val libraryWatchHistory: StateFlow<List<MediaItemModel>> = _libraryWatchHistory.asStateFlow()

    private val _catalogError = MutableStateFlow<CatalogFailure?>(null)
    val catalogError = _catalogError.asStateFlow()
    private val _isCatalogLoading = MutableStateFlow(false)
    val isCatalogLoading: StateFlow<Boolean> = _isCatalogLoading.asStateFlow()

    // Per-screen scroll & focus memory so pressing Back from DetailScreen lands right where you were!
    var savedHomeScrollIndex: Int = 0
    var savedHomeScrollOffset: Int = 0
    var savedHomeFocusKey: String? = null
    data class HistoryFocus(val server: String, val item: String, val series: String?, val first: Int, val offset: Int)
    var historyFocus: HistoryFocus? = null
    var savedCatalogScrollIndex: Int = 0
    var savedCatalogScrollOffset: Int = 0
    var savedCatalogFocusKey: String? = null
    var savedSearchScrollIndex: Int = 0
    var savedSearchScrollOffset: Int = 0
    var savedSearchFocusKey: String? = null

    val recentSearches: StateFlow<List<String>> = settingsStore.recentSearches
    val indexedMediaCount: StateFlow<Int> = repository.searchIndex.totalIndexedCount

    private val _detailState = MutableStateFlow(DetailScreenState())
    val detailState: StateFlow<DetailScreenState> = _detailState.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _searchServerFilterId = MutableStateFlow<String?>(null)
    val searchServerFilterId: StateFlow<String?> = _searchServerFilterId.asStateFlow()

    private val _searchResults = MutableStateFlow<List<MediaItemModel>>(emptyList())
    val searchResults: StateFlow<List<MediaItemModel>> = _searchResults.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _portalUrl = MutableStateFlow("")
    val portalUrl: StateFlow<String> = _portalUrl.asStateFlow()

    private val _portalQrBitmap = MutableStateFlow<Bitmap?>(null)
    val portalQrBitmap: StateFlow<Bitmap?> = _portalQrBitmap.asStateFlow()

    private val _showServerSwitcher = MutableStateFlow(false)
    val showServerSwitcher: StateFlow<Boolean> = _showServerSwitcher.asStateFlow()

    private val _showQrModal = MutableStateFlow(false)
    val showQrModal: StateFlow<Boolean> = _showQrModal.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private val updateManager by lazy { AppUpdateManager(application) }
    private val _updateState = MutableStateFlow(AppUpdateUiState())
    val updateState: StateFlow<AppUpdateUiState> = _updateState.asStateFlow()
    private var updateCheckJob: Job? = null
    private var updateDownloadJob: Job? = null

    private var portalServer: LanConfigPortalServer? = null
    private var pairingJob: Job? = null
    private fun newPortal(): LanConfigPortalServer {
        lateinit var server: LanConfigPortalServer
        fun paired() = portalServer === server && server.isActive()
        server = LanConfigPortalServer(
            settingsStore = settingsStore,
            embyClient = repository.embyClient,
            onRemotePlayUrlPushed = { title, url ->
                withContext(Dispatchers.Main.immediate) {
                    if (!paired()) return@withContext false
                    setQrModalVisible(false)
                    playDirectUrl(title, url)
                    true
                }
            },
            onRemoteSubtitleAirdropped = { bytes, fileName ->
                withContext(Dispatchers.Main.immediate) {
                    _currentRoute.value is ScreenRoute.Player &&
                        playerController.injectAirdroppedSubtitle(bytes, fileName, ::paired).also {
                            if (it) {
                                setQrModalVisible(false)
                                showToast("已收到空投字幕：$fileName")
                            }
                        }
                }
            },
            onServersModified = {
                viewModelScope.launch {
                    refreshHome()
                    showToast("媒体服务器已同步")
                }
            }
        )
        return server
    }

    init {
        playerController.onAutoRecoveryNotice = { notice ->
            showToast(notice)
        }
        // Avoid competing with the first composition and the cached dashboard decode.
        viewModelScope.launch {
            delay(4_000L)
            withContext(Dispatchers.IO) { updateManager.cleanupStaleApks() }
            if (_updateState.value.status == UpdateStatus.IDLE) checkForUpdates(userInitiated = false)
        }
        viewModelScope.launch {
            val cached = withContext(Dispatchers.IO) { repository.loadCachedHomeDashboard() }
            if (refreshHomeJob != null) return@launch
            if (cached != null && cached.scopeId == _selectedServerScope.value) {
                _isHomeLoading.value = false
                _homeState.value = cached
                if (cached.resumeItems.isNotEmpty()) {
                    _resourceWatchHistory.value = cached.resumeItems
                }
                refreshHome(silent = true)
            } else {
                refreshHome(silent = false)
            }
        }
    }

    fun showToast(msg: String) {
        _toastMessage.value = msg
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    fun checkForUpdates(userInitiated: Boolean = true) {
        val currentStatus = _updateState.value.status
        if (currentStatus == UpdateStatus.DOWNLOADING || currentStatus == UpdateStatus.CHECKING) return
        updateCheckJob?.cancel()
        updateCheckJob = viewModelScope.launch {
            _updateState.update { it.copy(status = UpdateStatus.CHECKING, errorMessage = null) }
            val result = updateManager.fetchLatestRelease(
                currentVersion = BuildConfig.VERSION_NAME,
                forceRefresh = userInitiated
            )
            val nowMs = System.currentTimeMillis()
            result.onSuccess { release ->
                if (release != null && AppUpdateParser.isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) {
                    val alreadyPath = updateManager.cachedApk(release)?.absolutePath
                    _updateState.update { cur ->
                        if (cur.status == UpdateStatus.DOWNLOADING) cur else cur.copy(
                            status = if (alreadyPath != null) UpdateStatus.READY_TO_INSTALL else UpdateStatus.AVAILABLE,
                            latestRelease = release,
                            totalBytes = release.apkSizeBytes,
                            downloadedApkPath = alreadyPath,
                            errorMessage = null,
                            lastCheckedAtMs = nowMs
                        )
                    }
                    if (!userInitiated) {
                        showToast("发现新版本 ${release.tagName}，可前往「设置 → 应用更新」升级")
                    } else {
                        showToast("发现新版本 ${release.tagName}")
                    }
                } else {
                    _updateState.update { cur ->
                        if (cur.status == UpdateStatus.DOWNLOADING) cur else cur.copy(
                            status = UpdateStatus.UP_TO_DATE,
                            latestRelease = release ?: cur.latestRelease,
                            downloadedApkPath = null,
                            errorMessage = null,
                            lastCheckedAtMs = nowMs
                        )
                    }
                    if (userInitiated) {
                        showToast("当前已是最新版本 v${BuildConfig.VERSION_NAME}")
                    }
                }
            }.onFailure { err ->
                val msg = err.localizedMessage?.take(120) ?: "网络连接失败"
                _updateState.update { cur ->
                    if (cur.status == UpdateStatus.DOWNLOADING) cur else cur.copy(
                        status = if (userInitiated) UpdateStatus.ERROR else UpdateStatus.IDLE,
                        errorMessage = if (userInitiated) "检查更新失败：$msg" else null,
                        lastCheckedAtMs = nowMs
                    )
                }
                if (userInitiated) {
                    showToast("检查更新失败，请检查网络连接")
                }
            }
        }
    }

    fun startDownloadOrInstallUpdate() {
        val state = _updateState.value
        val release = state.latestRelease ?: return
        if (state.status == UpdateStatus.DOWNLOADING || state.status == UpdateStatus.CHECKING ||
            !AppUpdateParser.isNewerVersion(release.versionName, BuildConfig.VERSION_NAME)) return

        updateDownloadJob?.cancel()
        updateDownloadJob = viewModelScope.launch {
            _updateState.update {
                it.copy(
                    status = UpdateStatus.DOWNLOADING,
                    downloadProgress = 0f,
                    downloadedBytes = 0L,
                    totalBytes = release.apkSizeBytes,
                    errorMessage = null
                )
            }
            val requestJob = currentCoroutineContext()[Job]!!
            val dlResult = updateManager.downloadReleaseApk(release) { downloaded, total ->
                if (!requestJob.isActive) return@downloadReleaseApk
                val frac = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                _updateState.update { cur ->
                    if (cur.status != UpdateStatus.DOWNLOADING) cur else cur.copy(
                        downloadProgress = frac,
                        downloadedBytes = downloaded,
                        totalBytes = total
                    )
                }
            }
            currentCoroutineContext().ensureActive()
            dlResult.onSuccess { apkFile ->
                val apkLen = withContext(Dispatchers.IO) { apkFile.length() }
                _updateState.update {
                    it.copy(
                        status = UpdateStatus.READY_TO_INSTALL,
                        downloadProgress = 1f,
                        downloadedBytes = apkLen,
                        totalBytes = apkLen,
                        downloadedApkPath = apkFile.absolutePath,
                        errorMessage = null
                    )
                }
                triggerInstallFile(apkFile)
            }.onFailure { err ->
                if (err is kotlinx.coroutines.CancellationException) {
                    _updateState.update {
                        it.copy(
                            status = UpdateStatus.AVAILABLE,
                            downloadProgress = 0f,
                            downloadedBytes = 0L,
                            errorMessage = null
                        )
                    }
                } else {
                    val msg = err.localizedMessage?.take(120) ?: "下载中断"
                    _updateState.update {
                        it.copy(
                            status = UpdateStatus.ERROR,
                            errorMessage = "下载失败：$msg"
                        )
                    }
                    showToast("更新包下载失败：$msg")
                }
            }
        }
    }

    fun cancelDownloadUpdate() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        val cur = _updateState.value
        if (cur.status == UpdateStatus.DOWNLOADING) {
            _updateState.value = cur.copy(
                status = if (cur.latestRelease != null) UpdateStatus.AVAILABLE else UpdateStatus.IDLE,
                downloadProgress = 0f,
                downloadedBytes = 0L
            )
            showToast("已取消下载")
        }
    }

    private fun triggerInstallFile(apkFile: java.io.File) {
        when (updateManager.launchApkInstaller(apkFile)) {
            InstallLaunchResult.LAUNCHED ->
                showToast("正在拉起系统安装界面，请按遥控器确认更新")
            InstallLaunchResult.NEEDS_UNKNOWN_SOURCE_PERMISSION ->
                showToast("请先允许 OneTV 安装未知来源应用，授权后返回再点击「立即安装」")
            InstallLaunchResult.FAILED ->
                showToast("无法拉起系统安装器，请检查盒子权限设置")
        }
    }

    fun onAppForegrounded() {
        allowAutoAdvance = true
        playerController.refreshDisplayCapabilitiesAsync()
        if (_currentRoute.value is ScreenRoute.Player) {
            repository.isVideoPlaybackActive = true
            playerController.resumeFromBackgroundIfNeeded()
        }
    }

    fun onAppBackgrounded() {
        cancelPlaybackRequest()
        playlistUpgradeJob?.cancel()
        allowAutoAdvance = false
        repository.isVideoPlaybackActive = false
        setQrModalVisible(false)
        val current = _currentRoute.value
        if (current is ScreenRoute.Player) {
            val dur = playerController.timelineState.value.durationMs
            val pos = playerController.suspendForBackground()
            if (dur > 0L) {
                viewModelScope.launch {
                    repository.reportProgress(
                        item = current.item,
                        sourceId = current.selectedSource.id,
                        streamUrl = current.persistedStreamUrl,
                        positionMs = pos,
                        durationMs = dur,
                        isPaused = true
                    )
                }
            }
        }
    }

    fun setServerSwitcherVisible(visible: Boolean) {
        _showServerSwitcher.value = visible
        if (visible) {
            pingAllServers()
        }
    }

    fun setQrModalVisible(visible: Boolean) {
        if (visible == _showQrModal.value) return
        _showQrModal.value = visible
        pairingJob?.cancel()
        closePortal()
        if (visible) startPortal()
    }

    fun pingAllServers() {
        viewModelScope.launch {
            _serverLatenciesMs.value = repository.pingAllEmbyServers()
        }
    }

    private fun closePortal() {
        portalServer?.let { server ->
            server.revoke()
            viewModelScope.launch(Dispatchers.IO) { runCatching { server.stop() } }
        }
        portalServer = null
        _portalUrl.value = ""
        _portalQrBitmap.value = null
    }

    private fun startPortal() {
        val server = newPortal()
        portalServer = server
        pairingJob = viewModelScope.launch {
            try {
                val (url, bmp) = withContext(Dispatchers.IO) {
                    val resolvedUrl = server.startIfNeeded()
                    val qr = LanConfigPortalServer.generateQrBitmap(resolvedUrl, 420)
                    resolvedUrl to qr
                }
                _portalQrBitmap.value = bmp
                val address = url.substringBefore('#')
                while (true) {
                    val remaining = server.remainingMs()
                    if (remaining <= 0L) break
                    val seconds = (remaining + 999L) / 1000L
                    val countdown = "%d:%02d".format(seconds / 60L, seconds % 60L)
                    _portalUrl.value = "$address · 配对剩余 $countdown"
                    delay(minOf(remaining, 1000L))
                }
                setQrModalVisible(false)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                setQrModalVisible(false)
                showToast("无法开启局域网快配：${e.message}")
            }
        }
    }

    fun switchMainTab(tab: NavTab) {
        historyFocus = null
        cancelPlaybackRequest()
        repository.isVideoPlaybackActive = false
        routeStack.clear()
        val route = ScreenRoute.MainTab(tab)
        routeStack.addLast(route)
        _currentRoute.value = route
        when (tab) {
            NavTab.LIBRARIES -> refreshResourceWatchHistory(_resourceServerFilterId.value)
            NavTab.SOURCES -> {
                pingAllServers()
            }
            else -> Unit
        }
    }

    fun navigateTo(route: ScreenRoute) {
        setQrModalVisible(false)
        val enteringPlayer = route is ScreenRoute.Player
        if (!enteringPlayer) cancelPlaybackRequest()
        repository.isVideoPlaybackActive = enteringPlayer
        if (enteringPlayer) {
            OneTvApp.prepareImageCacheForPlayback(getApplication())
        }
        routeStack.addLast(route)
        _currentRoute.value = route
    }

    fun navigateBack(): Boolean {
        if (_showServerSwitcher.value) {
            _showServerSwitcher.value = false
            return true
        }
        if (_showQrModal.value) {
            setQrModalVisible(false)
            return true
        }
        val current = _currentRoute.value
        cancelPlaybackRequest()
        val nextRouteAfterPop = if (routeStack.size > 1) routeStack[routeStack.size - 2] else null
        if (current is ScreenRoute.Player) {
            playlistUpgradeJob?.cancel()
            repository.isVideoPlaybackActive = false
            val dur = playerController.timelineState.value.durationMs
            val pos = playerController.stopAndSnapshotPosition()
            val alreadyStoppedDuringSwitch = pos == 0L && dur == 0L && lastReportedStoppedItemId == current.item.id
            if (!alreadyStoppedDuringSwitch) {
                lastReportedStoppedItemId = current.item.id
                val nowMs = System.currentTimeMillis()
                val effDurMs = if (dur > 0L) dur else current.item.durationMs
                val pct = if (effDurMs > 0L) {
                    (pos.coerceAtLeast(0L).toFloat() * 100f / effDurMs.toFloat()).coerceIn(0f, 100f)
                } else current.item.playedPercentage
                val nearFinished = PlaybackPolicy.nearEnd(pos, effDurMs)
                val updatedSeed = current.item.copy(
                    playbackPositionTicks = pos.coerceAtLeast(0L) * 10_000L,
                    runtimeTicks = if (dur > 0L) dur * 10_000L else current.item.runtimeTicks,
                    playedPercentage = pct,
                    isPlayed = current.item.isPlayed || nearFinished,
                    lastPlayedEpochMs = nowMs
                )

                // Optimistically sync DetailScreen immediately (0ms lag, zero stale episode flash!)
                if (nextRouteAfterPop is ScreenRoute.ItemDetail) {
                    val curDetail = _detailState.value
                    val detailItem = curDetail.item
                    if (detailItem != null) {
                        if (detailItem.id == updatedSeed.id) {
                            _detailState.value = curDetail.copy(item = updatedSeed)
                        } else if (detailItem.type == MediaItemType.SERIES && updatedSeed.seriesId == detailItem.id) {
                            val patchedEps = curDetail.episodes.map { ep ->
                                if (ep.id == updatedSeed.id) {
                                    ep.copy(
                                        playbackPositionTicks = updatedSeed.playbackPositionTicks,
                                        runtimeTicks = updatedSeed.runtimeTicks.takeIf { it > 0L } ?: ep.runtimeTicks,
                                        playedPercentage = updatedSeed.playedPercentage,
                                        isPlayed = ep.isPlayed || nearFinished,
                                        lastPlayedEpochMs = nowMs
                                    )
                                } else ep
                            }
                            val epIdx = patchedEps.indexOfFirst { it.id == updatedSeed.id }
                            val nextTarget = when {
                                epIdx >= 0 && nearFinished && epIdx + 1 < patchedEps.size -> patchedEps[epIdx + 1]
                                epIdx >= 0 -> patchedEps[epIdx]
                                else -> updatedSeed
                            }
                            _detailState.value = curDetail.copy(
                                episodes = patchedEps,
                                resumeTargetEpisode = nextTarget
                            )
                        }
                    }
                }

                val stopReportJob = viewModelScope.launch {
                    repository.reportStop(
                        item = current.item,
                        sourceId = current.selectedSource.id,
                        streamUrl = current.persistedStreamUrl,
                        positionMs = pos,
                        durationMs = dur
                    )
                    // refreshHome(silent = true) already synchronizes _resourceWatchHistory when scope matches!
                    refreshHome(silent = true)
                }
                if (nextRouteAfterPop is ScreenRoute.ItemDetail) {
                    openDetailJob?.cancel()
                    openDetailJob = viewModelScope.launch {
                        stopReportJob.join()
                        if (_currentRoute.value is ScreenRoute.ItemDetail) {
                            loadItemDetailInternal(updatedSeed, showSpinner = false)
                        }
                    }
                }
            }
        }
        if (routeStack.size > 1) {
            if (current is ScreenRoute.LibraryCatalog) {
                catalogLoadJob?.cancel()
                catalogLoadMoreJob?.cancel()
                repository.clearLocalCatalog()
            }
            routeStack.removeLast()
            val prev = routeStack.last()
            _currentRoute.value = prev
            // Restore previous DetailScreen state if returning to a different ItemDetail (e.g. Detail A -> Search -> Detail B -> Back -> Back)
            if (prev is ScreenRoute.ItemDetail && current !is ScreenRoute.Player) {
                val targetId = prev.item.seriesId?.takeIf { prev.item.type == MediaItemType.EPISODE } ?: prev.item.id
                val cur = _detailState.value.item
                if (cur?.serverId != prev.item.serverId || (cur.id != targetId && cur.id != prev.item.id)) {
                    val cached = detailStateCache["${prev.item.serverId}::$targetId"]
                        ?: detailStateCache["${prev.item.serverId}::${prev.item.id}"]
                    if (cached != null) {
                        _detailState.value = cached
                    } else {
                        openDetailJob?.cancel()
                        openDetailJob = viewModelScope.launch {
                            loadItemDetailInternal(prev.item, showSpinner = true)
                        }
                    }
                }
            }
            return true
        }
        return false
    }

    fun selectServerScope(scopeId: String) {
        cancelPlaybackRequest()
        _selectedServerScope.value = scopeId
        settingsStore.updateSettings { it.copy(selectedServerScope = scopeId) }
        _showServerSwitcher.value = false
        refreshHome()
    }

    fun selectResourceServerFilter(serverId: String?) {
        historyFocus = null
        _resourceServerFilterId.value = serverId
        refreshResourceWatchHistory(serverId)
    }

    fun refreshResourceWatchHistory(filterServerId: String? = _resourceServerFilterId.value) {
        resourceHistoryJob?.cancel()
        resourceHistoryJob = viewModelScope.launch {
            _resourceWatchHistory.value = repository.loadUnifiedWatchHistoryForServers(filterServerId)
        }
    }

    fun clearLocalWatchHistory() {
        settingsStore.clearWatchHistory()
        refreshResourceWatchHistory(_resourceServerFilterId.value)
        refreshHome(silent = true)
        showToast("已清空本机播放记录")
    }

    fun hasLocalVideoStoragePermission(): Boolean {
        val perm = requiredLocalVideoPermission()
        return ContextCompat.checkSelfPermission(getApplication(), perm) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestLocalStoragePermissionIfNeeded(forcePrompt: Boolean) {
        if (hasLocalVideoStoragePermission()) return
        if (!forcePrompt && localPermissionPromptedThisSession) return
        localPermissionPromptedThisSession = true
        _localStoragePermissionEvents.trySend(Unit)
    }

    fun onLocalStoragePermissionResult(granted: Boolean) {
        if (granted) {
            showToast("已授权本地存储，正在扫描视频...")
            refreshHome()
        } else {
            showToast("未授予本地视频读取权限，可在电视系统设置中开启")
        }
    }

    fun refreshHome(silent: Boolean = false) {
        refreshHomeJob?.cancel()
        refreshHomeJob = viewModelScope.launch {
            if (settingsStore.servers.value.any { it.type == ServerType.LOCAL }) {
                requestLocalStoragePermissionIfNeeded(forcePrompt = false)
            }
            val scope = _selectedServerScope.value
            if (_homeState.value.scopeId != scope) {
                _homeState.value = HomeDashboardData(scopeId = scope, serverGroups = _homeState.value.serverGroups)
                savedHomeFocusKey = null
                savedHomeRowScrolls.clear()
            }
            val prev = _homeState.value
            val hasSnapshot = prev.heroItems.isNotEmpty() || prev.libraryRows.isNotEmpty() || prev.resumeItems.isNotEmpty()
            _isHomeLoading.value = !silent || !hasSnapshot
            val fetched = repository.loadHomeDashboard(scope, emitPartials = !hasSnapshot) { partial ->
                if (!hasSnapshot && (partial.heroItems.isNotEmpty() || partial.resumeItems.isNotEmpty() ||
                    partial.nextUpItems.isNotEmpty() || partial.libraryRows.isNotEmpty())) {
                    withContext(Dispatchers.Main.immediate) {
                        _homeState.value = partial
                        _isHomeLoading.value = false
                    }
                }
            }
            val activeServerIds = settingsStore.servers.value.mapTo(HashSet()) { it.id }
            val preservePrevRows = prev.scopeId == fetched.scopeId &&
                fetched.libraryRows.isEmpty() &&
                prev.libraryRows.isNotEmpty() &&
                prev.libraryRows.all { it.library.serverId in activeServerIds }
            val dashboard = if (preservePrevRows) {
                fetched.copy(
                    libraryViews = fetched.libraryViews.ifEmpty { prev.libraryViews },
                    libraryRows = prev.libraryRows,
                    serverGroups = fetched.serverGroups.map { grp ->
                        if (grp.libraries.isNotEmpty()) grp
                        else {
                            val oldLibs = prev.serverGroups.firstOrNull { it.server.id == grp.server.id }?.libraries.orEmpty()
                            if (oldLibs.isNotEmpty()) grp.copy(libraries = oldLibs) else grp
                        }
                    }
                )
            } else {
                fetched
            }
            _selectedServerScope.value = dashboard.scopeId
            _homeState.value = dashboard
            _isHomeLoading.value = false
            repository.saveCachedHomeDashboard(dashboard)
            val latencies = dashboard.serverGroups
                .mapNotNull { g -> g.latencyMs?.let { g.server.id to it } }
                .toMap()
            if (latencies.isNotEmpty()) {
                _serverLatenciesMs.value = _serverLatenciesMs.value + latencies
            }
            // Avoid duplicate startup Emby watch-history network requests when Home scope already fetched all servers!
            val resFilter = _resourceServerFilterId.value
            if ((resFilter == null && (dashboard.scopeId == SERVER_SCOPE_ALL ||
                    activeServerIds.singleOrNull() == dashboard.scopeId)) ||
                (resFilter != null && dashboard.scopeId == resFilter)
            ) {
                resourceHistoryJob?.cancel()
                _resourceWatchHistory.value = dashboard.resumeItems
            } else {
                refreshResourceWatchHistory(resFilter)
            }
        }
    }

    fun openLibraryCatalog(
        library: MediaLibraryView,
        sortBy: String = CatalogSortHelper.SORT_DATE_CREATED,
        sortOrder: String = CatalogSortHelper.defaultOrderFor(sortBy)
    ) {
        val sameLib = activeCatalogLibrary?.id == library.id && activeCatalogLibrary?.serverId == library.serverId
        if (!sameLib) {
            clearCatalogResults()
            _libraryWatchHistory.value = emptyList()
            savedCatalogScrollIndex = 0
            savedCatalogScrollOffset = 0
            savedCatalogFocusKey = null
            _activeCatalogSort.value = sortBy
            _activeCatalogSortOrder.value = CatalogSortHelper.normalizeOrder(sortOrder)
            _activeCatalogFilter.value = "ALL"
        }
        activeCatalogLibrary = library
        navigateTo(ScreenRoute.LibraryCatalog(library))
        libraryHistoryJob?.cancel()
        libraryHistoryJob = viewModelScope.launch {
            val history = repository.loadLibraryWatchHistory(library)
            currentCoroutineContext().ensureActive()
            _libraryWatchHistory.value = history
        }
        reloadLibraryCatalog(library, _activeCatalogSort.value, _activeCatalogFilter.value, _activeCatalogSortOrder.value)
    }

    fun selectOrToggleCatalogSort(library: MediaLibraryView, sortKey: String) {
        val nextOrder = CatalogSortHelper.resolveNextSortOrder(
            currentSortKey = _activeCatalogSort.value,
            currentOrder = _activeCatalogSortOrder.value,
            targetSortKey = sortKey
        )
        reloadLibraryCatalog(library, sortKey, _activeCatalogFilter.value, nextOrder)
    }

    fun reloadLibraryCatalog(
        library: MediaLibraryView,
        sortKey: String,
        filterKey: String = _activeCatalogFilter.value,
        sortOrder: String = _activeCatalogSortOrder.value
    ) {
        val normalizedOrder = CatalogSortHelper.normalizeOrder(sortOrder)
        val sameQuery = activeCatalogLibrary?.let { it.serverId == library.serverId && it.id == library.id } == true &&
            _activeCatalogSort.value == sortKey && _activeCatalogSortOrder.value == normalizedOrder &&
            _activeCatalogFilter.value == filterKey
        activeCatalogLibrary = library
        _activeCatalogSort.value = sortKey
        _activeCatalogSortOrder.value = normalizedOrder
        _activeCatalogFilter.value = filterKey
        catalogLoadJob?.cancel()
        catalogLoadMoreJob?.cancel()
        _catalogError.value = null
        _isCatalogLoading.value = true
        _isCatalogLoadingMore.value = false
        if (!sameQuery) clearCatalogResults()
        catalogLoadJob = viewModelScope.launch {
            val page = if (sortKey == CatalogSortHelper.SORT_RECENT_PLAYED) {
                val pending = libraryHistoryJob
                val history = if (pending != null && !pending.isCancelled && (!sameQuery || pending.isActive)) {
                    pending.join()
                    _libraryWatchHistory.value
                } else {
                    val updated = repository.loadLibraryWatchHistory(library)
                    currentCoroutineContext().ensureActive()
                    _libraryWatchHistory.value = updated
                    updated
                }
                history to history.size
            } else {
                repository.loadLibraryCatalogPaged(library, sortKey, normalizedOrder, filterKey)
            }
            currentCoroutineContext().ensureActive()
            if (page == null) {
                _catalogError.value = CatalogFailure.REFRESH
            } else {
                val (items, total) = page
                catalogOffset = items.size
                _libraryCatalogItems.value = items.distinctBy { it.serverId to it.id }
                _libraryCatalogTotalCount.value = total.coerceAtLeast(items.size)
                _libraryCatalogHasMore.value = items.isNotEmpty() && items.size < total
            }
            _isCatalogLoading.value = false
        }
    }

    // The server counts raw rows, even if two adjacent pages contain the same card.
    private var catalogOffset = 0

    private fun clearCatalogResults() {
        catalogOffset = 0
        _libraryCatalogItems.value = emptyList()
        _libraryCatalogTotalCount.value = 0
        _libraryCatalogHasMore.value = false
    }

    fun loadNextLibraryCatalogPage() {
        val library = activeCatalogLibrary ?: return
        if (_isCatalogLoading.value || _isCatalogLoadingMore.value || !_libraryCatalogHasMore.value) return
        val previous = _libraryCatalogItems.value
        _isCatalogLoadingMore.value = true
        _catalogError.value = null
        catalogLoadMoreJob = viewModelScope.launch {
            val page = repository.loadLibraryCatalogPaged(
                library, _activeCatalogSort.value, _activeCatalogSortOrder.value, _activeCatalogFilter.value,
                startIndex = catalogOffset
            )
            currentCoroutineContext().ensureActive()
            if (page == null) {
                _catalogError.value = CatalogFailure.APPEND
            } else {
                val (next, total) = page
                val merged = withContext(Dispatchers.Default) {
                    (previous + next).distinctBy { it.serverId to it.id }
                }
                _libraryCatalogItems.value = merged
                _libraryCatalogTotalCount.value = total.coerceAtLeast(merged.size)
                catalogOffset += next.size
                _libraryCatalogHasMore.value = next.isNotEmpty() && catalogOffset < total
            }
            _isCatalogLoadingMore.value = false
        }
    }

    private fun mergeWithLocalProgress(
        item: MediaItemModel,
        fallback: MediaItemModel? = null
    ): MediaItemModel {
        var result = item
        if (fallback != null && fallback.id == item.id && fallback.playbackPositionTicks > result.playbackPositionTicks) {
            val pct = if (result.runtimeTicks > 0L) {
                (fallback.playbackPositionTicks.toFloat() * 100f / result.runtimeTicks.toFloat()).coerceIn(0f, 100f)
            } else fallback.playedPercentage
            result = result.copy(
                playbackPositionTicks = fallback.playbackPositionTicks,
                playedPercentage = pct,
                lastPlayedEpochMs = maxOf(result.lastPlayedEpochMs, fallback.lastPlayedEpochMs)
            )
        }
        val loc = settingsStore.history.value.firstOrNull {
            it.serverId == item.serverId && it.itemId == item.id
        }
        if (loc != null && loc.updatedAtEpochMs > result.lastPlayedEpochMs && loc.positionMs > 0L) {
            val durMs = maxOf(loc.durationMs, result.durationMs)
            val pct = if (durMs > 0L) {
                (loc.positionMs.toFloat() * 100f / durMs.toFloat()).coerceIn(0f, 100f)
            } else result.playedPercentage
            result = result.copy(
                playbackPositionTicks = loc.positionMs * 10_000L,
                playedPercentage = pct,
                lastPlayedEpochMs = loc.updatedAtEpochMs
            )
        }
        return result
    }

    private fun isFinishedOrNearEnd(ep: MediaItemModel): Boolean {
        if (PlaybackPolicy.nearEnd(ep.resumePositionMs, ep.durationMs)) return true
        if (ep.isPlayed && ep.resumePositionMs <= 5_000L) return true
        return false
    }

    private fun publishDetailState(state: DetailScreenState) {
        _detailState.value = state
        state.item?.id?.takeIf { it.isNotBlank() }?.let { id ->
            if (!state.isSeasonLoading) detailStateCache["${state.item.serverId}::$id"] = state
        }
    }

    fun openItemDetail(item: MediaItemModel) {
        navigateTo(ScreenRoute.ItemDetail(item))
        openDetailJob?.cancel()
        seasonLoadJob?.cancel()
        openDetailJob = viewModelScope.launch {
            loadItemDetailInternal(item, showSpinner = true)
        }
    }

    private suspend fun loadItemDetailInternal(item: MediaItemModel, showSpinner: Boolean) {
        if (showSpinner) {
            _detailState.value = DetailScreenState(isLoading = true, item = item)
        }

        // Case 1: Opening an EPISODE (e.g. from Watch History / Continue Watching / NextUp / Search) ->
        // Resolve its parent TV Series, auto-select the episode's season, and set resumeTargetEpisode!
        if (item.type == MediaItemType.EPISODE && !item.seriesId.isNullOrBlank()) {
            val epDetail = mergeWithLocalProgress(repository.loadItemDetail(item), item)
            val seriesStub = item.copy(
                id = item.seriesId,
                title = item.seriesName?.takeIf { it.isNotBlank() } ?: item.title,
                type = MediaItemType.SERIES
            )
            val seriesDetail = repository.loadItemDetail(seriesStub)
            if (seriesDetail.type == MediaItemType.SERIES) {
                val seasons = repository.loadSeasons(seriesDetail)
                val matchedSeason = seasons.firstOrNull {
                    !epDetail.seasonId.isNullOrBlank() && it.id == epDetail.seasonId
                } ?: seasons.firstOrNull {
                    epDetail.parentIndexNumber != null && it.indexNumber == epDetail.parentIndexNumber
                } ?: seasons.firstOrNull { (it.indexNumber ?: 1) > 0 } ?: seasons.firstOrNull()

                val rawEpisodes = repository.loadEpisodes(seriesDetail.id, seriesDetail.serverId, matchedSeason?.id)
                val episodes = rawEpisodes.map { ep ->
                    if (ep.id == epDetail.id) mergeWithLocalProgress(ep, epDetail) else mergeWithLocalProgress(ep)
                }

                val epIdxInSeason = episodes.indexOfFirst { it.id == epDetail.id }
                val targetEp = when {
                    epIdxInSeason >= 0 && isFinishedOrNearEnd(episodes[epIdxInSeason]) && epIdxInSeason + 1 < episodes.size ->
                        episodes[epIdxInSeason + 1]
                    epIdxInSeason >= 0 -> episodes[epIdxInSeason]
                    else -> epDetail
                }

                publishDetailState(
                    DetailScreenState(
                        isLoading = false,
                        item = seriesDetail,
                        seasons = seasons,
                        selectedSeasonId = matchedSeason?.id,
                        episodes = episodes,
                        selectedSourceIndex = 0,
                        resumeTargetEpisode = targetEp
                    )
                )
                return
            } else {
                publishDetailState(
                    DetailScreenState(
                        isLoading = false,
                        item = epDetail,
                        selectedSourceIndex = pickDefaultSourceIndex(epDetail.mediaSources)
                    )
                )
                return
            }
        }

        val detailed = mergeWithLocalProgress(repository.loadItemDetail(item), item)
        if (detailed.type == MediaItemType.SERIES) {
            val seasons = repository.loadSeasons(detailed)
            val localLatest = settingsStore.history.value
                .filter { it.serverId == detailed.serverId && it.seriesId == detailed.id }
                .maxByOrNull { it.updatedAtEpochMs }
            val remoteLatest = (_homeState.value.resumeItems + _resourceWatchHistory.value)
                .filter { it.serverId == detailed.serverId && it.seriesId == detailed.id }
                .maxByOrNull { it.lastPlayedEpochMs }

            val latestEpId: String?
            val latestSeasonNum: Int?
            val latestSeasonId: String?
            if (localLatest != null && (remoteLatest == null || localLatest.updatedAtEpochMs >= remoteLatest.lastPlayedEpochMs)) {
                latestEpId = localLatest.itemId
                latestSeasonNum = localLatest.parentIndexNumber
                latestSeasonId = null
            } else if (remoteLatest != null) {
                latestEpId = remoteLatest.id
                latestSeasonNum = remoteLatest.parentIndexNumber
                latestSeasonId = remoteLatest.seasonId
            } else {
                latestEpId = null
                latestSeasonNum = null
                latestSeasonId = null
            }

            val selectedSeason = seasons.firstOrNull { !latestSeasonId.isNullOrBlank() && it.id == latestSeasonId }
                ?: seasons.firstOrNull { latestSeasonNum != null && it.indexNumber == latestSeasonNum }
                ?: seasons.firstOrNull { (it.indexNumber ?: 1) > 0 }
                ?: seasons.firstOrNull()

            val episodes = repository.loadEpisodes(detailed.id, detailed.serverId, selectedSeason?.id)
                .map { mergeWithLocalProgress(it) }

            val matchedIdx = if (latestEpId != null) episodes.indexOfFirst { it.id == latestEpId } else -1
            val targetEp = when {
                matchedIdx >= 0 && isFinishedOrNearEnd(episodes[matchedIdx]) && matchedIdx + 1 < episodes.size ->
                    episodes[matchedIdx + 1]
                matchedIdx >= 0 -> episodes[matchedIdx]
                else -> episodes.firstOrNull { it.resumePositionMs > 5_000L && !isFinishedOrNearEnd(it) }
                    ?: episodes.firstOrNull { !it.isPlayed }
                    ?: episodes.firstOrNull()
            }

            publishDetailState(
                DetailScreenState(
                    isLoading = false,
                    item = detailed,
                    seasons = seasons,
                    selectedSeasonId = selectedSeason?.id,
                    episodes = episodes,
                    selectedSourceIndex = 0,
                    resumeTargetEpisode = targetEp
                )
            )
        } else {
            publishDetailState(
                DetailScreenState(
                    isLoading = false,
                    item = detailed,
                    selectedSourceIndex = pickDefaultSourceIndex(detailed.mediaSources)
                )
            )
        }
    }

    fun selectSeasonInDetail(seasonId: String) {
        val current = _detailState.value
        val series = current.item ?: return
        if (current.selectedSeasonId == seasonId && current.episodes.isNotEmpty()) return
        cancelPlaybackRequest()
        openDetailJob?.cancel()
        publishDetailState(current.copy(
            selectedSeasonId = seasonId, episodes = emptyList(), resumeTargetEpisode = null,
            isSeasonLoading = true
        ))
        seasonLoadJob?.cancel()
        seasonLoadJob = viewModelScope.launch {
            val eps = repository.loadEpisodes(series.id, series.serverId, seasonId)
                .map { mergeWithLocalProgress(it) }
            val latest = _detailState.value
            currentCoroutineContext().ensureActive()
            if (latest.item?.id == series.id && latest.item.serverId == series.serverId && latest.selectedSeasonId == seasonId) {
                val target = eps.firstOrNull { it.resumePositionMs > 5_000L && !isFinishedOrNearEnd(it) }
                    ?: eps.firstOrNull { !it.isPlayed } ?: eps.firstOrNull()
                publishDetailState(latest.copy(episodes = eps, resumeTargetEpisode = target, isSeasonLoading = false))
            }
        }
    }

    fun selectMediaSourceInDetail(index: Int) {
        publishDetailState(_detailState.value.copy(selectedSourceIndex = index))
    }

    fun toggleDetailFavorite() {
        val item = _detailState.value.item ?: return
        viewModelScope.launch {
            if (repository.toggleFavorite(item)) {
                val cur = _detailState.value
                if (cur.item?.id == item.id) {
                    publishDetailState(cur.copy(item = cur.item.copy(isFavorite = !item.isFavorite)))
                }
            }
        }
    }

    fun toggleDetailPlayed() {
        val item = _detailState.value.item ?: return
        viewModelScope.launch {
            if (repository.togglePlayed(item)) {
                val cur = _detailState.value
                if (cur.item?.id == item.id) {
                    publishDetailState(cur.copy(item = cur.item.copy(isPlayed = !item.isPlayed)))
                }
            }
        }
    }

    fun saveSeriesSkip(seriesId: String, introSec: Int, outroSec: Int) {
        settingsStore.upsertSeriesSkip(
            PerSeriesSkipConfig(
                seriesId = seriesId,
                introSkipSec = introSec.coerceIn(0, 600),
                outroSkipSec = outroSec.coerceIn(0, 600)
            )
        )
        showToast("已保存片头片尾设置")
    }

    fun pickDefaultSourceIndex(sources: List<MediaSourceVersion>): Int {
        return MediaSourceSelector.pickBestDefaultSourceIndex(
            sources = sources,
            caps = playerController.currentHardwareCaps(),
            settings = settingsStore.settings.value
        )
    }

    fun startPlayback(
        item: MediaItemModel,
        sourceIndex: Int = -1,
        episodePlaylist: List<MediaItemModel> = emptyList(),
        fromBeginning: Boolean = false,
        overrideStartPositionMs: Long? = null
    ) {
        cancelPlaybackRequest()
        playlistUpgradeJob?.cancel()
        val requestedAt = android.os.SystemClock.elapsedRealtime()
        _preparingPlayback.value = true
        startPlaybackJob = viewModelScope.launch {
            try {
                startPlaybackInternal(item, sourceIndex, episodePlaylist, fromBeginning, overrideStartPositionMs, requestedAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                showToast("获取片源失败，请重试")
            } finally {
                if (currentCoroutineContext()[Job]?.isActive == true) _preparingPlayback.value = false
            }
        }
    }

    fun switchPlaybackSourceVersion(sourceIndex: Int) {
        val current = _currentRoute.value as? ScreenRoute.Player ?: return
        val curPos = playerController.timelineState.value.positionMs.coerceAtLeast(0L)
        startPlayback(
            item = current.item,
            sourceIndex = sourceIndex,
            episodePlaylist = current.episodePlaylist,
            fromBeginning = false,
            overrideStartPositionMs = curPos
        )
    }

    private suspend fun startPlaybackInternal(
        item: MediaItemModel,
        sourceIndex: Int,
        episodePlaylist: List<MediaItemModel>,
        fromBeginning: Boolean,
        overrideStartPositionMs: Long? = null,
        requestedAt: Long
    ) {
        val rawLoaded = if (item.mediaSources.isEmpty() ||
            (item.serverType in listOf(ServerType.EMBY, ServerType.JELLYFIN) &&
                item.mediaSources.firstOrNull()?.httpHeaders.isNullOrEmpty())
        ) {
            repository.loadItemDetail(item)
        } else {
            item
        }
        val fullItem = if (fromBeginning) {
            rawLoaded
        } else {
            mergeWithLocalProgress(rawLoaded, item)
        }

        if (fullItem.type == MediaItemType.SERIES) {
            val allEps = repository.loadEpisodes(fullItem.id, fullItem.serverId, null, lightweight = true)
                .let { list -> list.filter { (it.parentIndexNumber ?: 1) > 0 }.ifEmpty { list } }
                .map { mergeWithLocalProgress(it) }
            val eps = allEps.ifEmpty {
                _detailState.value.episodes.takeIf { _detailState.value.item?.id == fullItem.id }.orEmpty()
            }
            val targetEp = eps.filter { it.resumePositionMs > 5_000L && !isFinishedOrNearEnd(it) }
                .maxByOrNull { it.lastPlayedEpochMs }
                ?: eps.firstOrNull { !it.isPlayed }
                ?: eps.firstOrNull()
            if (targetEp != null) {
                startPlaybackInternal(targetEp, -1, eps, fromBeginning, requestedAt = requestedAt)
            } else {
                showToast("暂无可播放剧集")
            }
            return
        }

        val resolvedSourceIndex = if (sourceIndex >= 0) {
            sourceIndex
        } else {
            pickDefaultSourceIndex(fullItem.mediaSources)
        }
        val rawSource = fullItem.mediaSources.getOrNull(resolvedSourceIndex)
            ?: fullItem.mediaSources.firstOrNull()
            ?: fullItem.directPath?.let { directUrl ->
                MediaSourceVersion(
                    id = fullItem.id,
                    name = fullItem.title,
                    streamUrl = directUrl,
                    videoSpec = fullItem.videoSpec
                )
            }

        if (rawSource == null || rawSource.streamUrl.isBlank()) {
            showToast("未获取到有效播放地址")
            return
        }
        // Resolve port-independent SMB logical URIs (and legacy cached loopback URLs) onto active SMB proxy
        val resolvingAt = android.os.SystemClock.elapsedRealtime()
        val source = withContext(Dispatchers.IO) { repository.resolvePlayableSource(rawSource, fullItem.serverId) }
        currentCoroutineContext().ensureActive()
        val readyAt = android.os.SystemClock.elapsedRealtime()
        _preparingPlayback.value = false
        val persistedStreamUrl = rawSource.streamUrl
        lastReportedStoppedItemId = null

        var activePlaylist = episodePlaylist
        var activeEpIdx = activePlaylist.indexOfFirst { it.id == fullItem.id }
        val playerRoute = ScreenRoute.Player(
            item = fullItem,
            selectedSource = source,
            persistedStreamUrl = persistedStreamUrl,
            episodePlaylist = activePlaylist,
            currentEpisodeIndex = activeEpIdx,
            lookupMs = resolvingAt - requestedAt,
            resolveMs = readyAt - resolvingAt,
            requestStartedMs = requestedAt
        )

        if (_currentRoute.value is ScreenRoute.Player && routeStack.isNotEmpty()) {
            routeStack.removeLast()
        }
        navigateTo(playerRoute)

        // Non-blocking background upgrade to full-series ordered playlist (enables instant 0ms video start + cross-season 上一集/下一集/自动下一集!)
        val needsFullSeriesUpgrade = fullItem.type == MediaItemType.EPISODE &&
            !fullItem.seriesId.isNullOrBlank() &&
            fullItem.serverType in listOf(ServerType.EMBY, ServerType.JELLYFIN) &&
            !(activePlaylist.size > 1 &&
                activePlaylist.any { it.id == fullItem.id } &&
                activePlaylist.mapNotNull { it.parentIndexNumber }.distinct().size > 1)

        if (needsFullSeriesUpgrade) {
            playlistUpgradeJob?.cancel()
            playlistUpgradeJob = viewModelScope.launch {
                val allSeriesEps = repository.loadEpisodes(
                    seriesId = fullItem.seriesId!!,
                    serverId = fullItem.serverId,
                    seasonId = null,
                    lightweight = true
                )
                val orderedRegular = if ((fullItem.parentIndexNumber ?: 1) == 0) {
                    allSeriesEps
                } else {
                    allSeriesEps.filter { (it.parentIndexNumber ?: 1) > 0 }.ifEmpty { allSeriesEps }
                }
                val newIdx = orderedRegular.indexOfFirst { it.id == fullItem.id }
                if (newIdx >= 0 && orderedRegular.size >= activePlaylist.size) {
                    activePlaylist = orderedRegular
                    activeEpIdx = newIdx
                    val curRoute = _currentRoute.value
                    if (curRoute is ScreenRoute.Player && curRoute.item.id == fullItem.id) {
                        val updatedRoute = curRoute.copy(
                            episodePlaylist = orderedRegular,
                            currentEpisodeIndex = newIdx
                        )
                        if (routeStack.isNotEmpty() && routeStack.last() is ScreenRoute.Player) {
                            routeStack.removeLast()
                            routeStack.addLast(updatedRoute)
                        }
                        _currentRoute.value = updatedRoute
                    }
                }
            }
        }

        val settings = settingsStore.settings.value
        val seriesKey = fullItem.seriesId ?: fullItem.id
        val skipCfg = settingsStore.skipConfigs.value[seriesKey]
        val introSec = skipCfg?.introSkipSec ?: settings.defaultIntroSkipSec
        val outroSec = skipCfg?.outroSkipSec ?: settings.defaultOutroSkipSec
        val rawResumeMs = fullItem.resumePositionMs
        val startPos = when {
            overrideStartPositionMs != null -> overrideStartPositionMs.coerceAtLeast(0L)
            fromBeginning -> 0L
            PlaybackPolicy.nearEnd(rawResumeMs, fullItem.durationMs) -> 0L
            else -> rawResumeMs
        }

        playerController.onPeriodicProgressReport = { posMs, durMs, isPaused ->
            viewModelScope.launch {
                repository.reportProgress(
                    item = fullItem,
                    sourceId = source.id,
                    streamUrl = persistedStreamUrl,
                    positionMs = posMs,
                    durationMs = durMs,
                    isPaused = isPaused
                )
            }
        }

        val canAdvance = {
            allowAutoAdvance && _currentRoute.value is ScreenRoute.Player && !_preparingPlayback.value &&
                settingsStore.settings.value.autoPlayNextEpisode && activeEpIdx >= 0 &&
                activeEpIdx + 1 < activePlaylist.size
        }
        playerController.canAutoAdvance = canAdvance
        playerController.onEpisodeEndedOrOutroReached = {
            // Queue the stop before the next start, without blocking media preparation on the server.
            viewModelScope.launch {
                val completedDur = playerController.timelineState.value.durationMs.coerceAtLeast(fullItem.durationMs)
                if (completedDur > 0L) {
                    repository.reportStop(
                        item = fullItem.copy(isPlayed = true),
                        sourceId = source.id,
                        streamUrl = persistedStreamUrl,
                        positionMs = completedDur,
                        durationMs = completedDur
                    )
                }
            }
            if (!playerController.autoNextCancelledForSession && canAdvance()) {
                val nextEp = activePlaylist[activeEpIdx + 1]
                val epCode = formatEpisodeCode(nextEp, activeEpIdx + 2)
                val label = listOf(epCode, nextEp.title).filter { it.isNotBlank() }.joinToString(" ")
                showToast("本集已播完，正在自动播放下一集：$label")
                startPlayback(nextEp, -1, activePlaylist, fromBeginning = true)
            }
        }
        viewModelScope.launch { repository.reportStart(fullItem, source.id, persistedStreamUrl, startPos) }
        playerController.playMedia(
            streamUrl = source.streamUrl,
            headers = source.httpHeaders,
            startPositionMs = startPos,
            hintDynamicRange = source.videoSpec.dynamicRange,
            hintDvProfile = source.videoSpec.dvProfile,
            hintFrameRate = source.videoSpec.frameRate,
            externalSubtitles = source.subtitleStreams,
            chapters = fullItem.chapters,
            introSkipSec = introSec,
            outroSkipSec = outroSec
        )
    }

    fun playPreviousEpisode() {
        val current = _currentRoute.value as? ScreenRoute.Player ?: return
        val idx = current.currentEpisodeIndex
        if (idx <= 0 || current.episodePlaylist.isEmpty()) {
            showToast("当前已是第一集")
            return
        }
        val dur = playerController.timelineState.value.durationMs
        val pos = playerController.stopAndSnapshotPosition()
        if (!(pos == 0L && dur == 0L && lastReportedStoppedItemId == current.item.id)) {
            lastReportedStoppedItemId = current.item.id
            viewModelScope.launch {
                repository.reportStop(
                    item = current.item,
                    sourceId = current.selectedSource.id,
                    streamUrl = current.persistedStreamUrl,
                    positionMs = pos,
                    durationMs = dur
                )
            }
        }
        val prevEp = current.episodePlaylist[idx - 1]
        val epCode = formatEpisodeCode(prevEp, idx)
        val label = listOf(epCode, prevEp.title).filter { it.isNotBlank() }.joinToString(" ")
        showToast("正在播放上一集：$label")
        startPlayback(prevEp, -1, current.episodePlaylist, fromBeginning = false)
    }

    fun playNextEpisode() {
        val current = _currentRoute.value as? ScreenRoute.Player ?: return
        val idx = current.currentEpisodeIndex
        if (idx < 0 || idx + 1 >= current.episodePlaylist.size) {
            showToast("当前已是最后一集")
            return
        }
        val dur = playerController.timelineState.value.durationMs
        val pos = playerController.stopAndSnapshotPosition()
        if (!(pos == 0L && dur == 0L && lastReportedStoppedItemId == current.item.id)) {
            lastReportedStoppedItemId = current.item.id
            viewModelScope.launch {
                repository.reportStop(
                    item = current.item,
                    sourceId = current.selectedSource.id,
                    streamUrl = current.persistedStreamUrl,
                    positionMs = pos,
                    durationMs = dur
                )
            }
        }
        val nextEp = current.episodePlaylist[idx + 1]
        val epCode = formatEpisodeCode(nextEp, idx + 2)
        val label = listOf(epCode, nextEp.title).filter { it.isNotBlank() }.joinToString(" ")
        showToast("正在播放下一集：$label")
        startPlayback(nextEp, -1, current.episodePlaylist, fromBeginning = false)
    }

    fun selectEpisodeFromPlayer(targetEp: MediaItemModel) {
        val current = _currentRoute.value as? ScreenRoute.Player ?: return
        if (targetEp.id == current.item.id) return
        val dur = playerController.timelineState.value.durationMs
        val pos = playerController.stopAndSnapshotPosition()
        if (!(pos == 0L && dur == 0L && lastReportedStoppedItemId == current.item.id)) {
            lastReportedStoppedItemId = current.item.id
            viewModelScope.launch {
                repository.reportStop(
                    item = current.item,
                    sourceId = current.selectedSource.id,
                    streamUrl = current.persistedStreamUrl,
                    positionMs = pos,
                    durationMs = dur
                )
            }
        }
        val epCode = formatEpisodeCode(targetEp)
        val label = listOf(epCode, targetEp.title).filter { it.isNotBlank() }.joinToString(" ")
        showToast("正在切换剧集：$label")
        startPlayback(targetEp, -1, current.episodePlaylist, fromBeginning = false)
    }

    fun playDirectUrl(title: String, url: String) {
        val parsed = SmartFilenameParser.parse(url.substringAfterLast('/'))
        val itemId = "direct_${url.hashCode()}"
        val src = MediaSourceVersion(
            id = itemId,
            name = title.ifBlank { parsed.cleanTitle },
            streamUrl = url,
            videoSpec = parsed.videoSpec
        )
        val item = MediaItemModel(
            id = itemId,
            serverId = "direct",
            serverName = "直链播放",
            serverType = ServerType.LOCAL,
            title = title.ifBlank { parsed.cleanTitle.ifBlank { "直链视频" } },
            type = MediaItemType.VIDEO_FILE,
            videoSpec = parsed.videoSpec,
            mediaSources = listOf(src),
            directPath = url
        )
        startPlayback(item, 0)
    }

    private var searchJob: Job? = null

    private fun resetSearch(q: String, filter: String?) {
        instantSearchJob?.cancel()
        searchJob?.cancel()
        _searchQuery.value = q
        _searchServerFilterId.value = filter
        _searchResults.value = emptyList()
        _isSearching.value = q.isNotBlank()
        savedSearchScrollIndex = 0
        savedSearchScrollOffset = 0
        savedSearchFocusKey = null
    }

    fun updateSearchQuery(q: String, serverFilterId: String? = _searchServerFilterId.value) {
        resetSearch(q, serverFilterId)
        val trimmed = q.trim()
        if (trimmed.isEmpty()) return
        val instant = viewModelScope.launch {
            val hits = withContext(Dispatchers.Default) { repository.instantLocalSearch(trimmed, serverFilterId) }
            if (hits.isNotEmpty() && _searchResults.value.isEmpty()) _searchResults.value = hits
        }
        instantSearchJob = instant
        searchJob = viewModelScope.launch {
            delay(240L)
            val hits = repository.globalSearch(trimmed, serverFilterId) { partial ->
                withContext(Dispatchers.Main.immediate) {
                    currentCoroutineContext().ensureActive()
                    mergeSearchHits(partial)
                }
            }
            currentCoroutineContext().ensureActive()
            instant.cancel()
            mergeSearchHits(hits)
            _isSearching.value = false
        }
    }

    private fun mergeSearchHits(hits: List<MediaItemModel>) {
        // Update richer metadata in place so a focused card never moves between responses.
        val merged = _searchResults.value.associateByTo(LinkedHashMap()) { it.serverId to it.id }
        for (hit in hits) merged[hit.serverId to hit.id] = hit
        _searchResults.value = merged.values.take(60)
    }

    fun openSearchResult(item: MediaItemModel) {
        settingsStore.recordSearchQuery(_searchQuery.value.trim())
        openItemDetail(item)
    }

    fun clearRecentSearches() {
        settingsStore.clearRecentSearches()
    }

    fun searchByPerson(personName: String, personId: String = "", preferredServerId: String? = null) {
        val cleanName = personName.trim()
        if (cleanName.isEmpty()) return
        resetSearch(cleanName, null)
        settingsStore.recordSearchQuery(cleanName)
        navigateTo(ScreenRoute.MainTab(NavTab.SEARCH))
        searchJob = viewModelScope.launch {
            _isSearching.value = true
            val personHits = repository.searchByPerson(cleanName, personId, preferredServerId)
            val hits = personHits.ifEmpty { repository.globalSearch(cleanName, null) }
            currentCoroutineContext().ensureActive()
            _searchResults.value = hits
            _isSearching.value = false
        }
    }

    fun saveEmbyOrJellyfinServer(
        existingId: String? = null,
        type: ServerType,
        remarkName: String,
        url: String,
        username: String,
        password: String,
        onComplete: (Result<MediaServerConfig>) -> Unit
    ) {
        viewModelScope.launch {
            val existing = existingId?.let { id -> settingsStore.servers.value.firstOrNull { it.id == id } }
            // Keep existing token when editing remark or URL without changing username or re-typing password
            val sameUsername = username.isBlank() || username.trim().equals(existing?.username, ignoreCase = true)
            if (existing != null && password.isBlank() && sameUsername && existing.accessToken.isNotBlank()) {
                val normalizedUrl = url.trim().trimEnd('/').let { raw ->
                    if (raw.isBlank()) existing.baseUrl
                    else if (!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) "http://$raw"
                    else raw
                }
                val updated = existing.copy(
                    name = remarkName.ifBlank { existing.name },
                    type = type,
                    baseUrl = normalizedUrl,
                    username = username.trim().ifBlank { existing.username }
                )
                val urlChanged = !normalizedUrl.equals(existing.baseUrl, ignoreCase = true)
                if (urlChanged && repository.embyClient.pingLatencyMs(updated) == null) {
                    onComplete(Result.failure(IllegalStateException("连接新地址失败，请检查地址或重新输入密码登录")))
                    return@launch
                }
                settingsStore.upsertServer(updated)
                refreshHome()
                onComplete(Result.success(updated))
                return@launch
            }

            val authRes = repository.embyClient.authenticate(url, username, password, type)
            authRes.fold(
                onSuccess = { auth ->
                    val cfg = MediaServerConfig(
                        id = existing?.id ?: UUID.randomUUID().toString(),
                        name = remarkName.ifBlank { auth.serverName },
                        type = type,
                        baseUrl = auth.resolvedBaseUrl,
                        username = username.trim(),
                        password = "",
                        accessToken = auth.accessToken,
                        userId = auth.userId,
                        deviceId = auth.deviceId,
                        isDefaultHome = existing?.isDefaultHome ?: settingsStore.servers.value.isEmpty(),
                        hiddenLibraryIds = existing?.hiddenLibraryIds.orEmpty(),
                        sortOrder = existing?.sortOrder ?: settingsStore.servers.value.size
                    )
                    settingsStore.upsertServer(cfg)
                    if (settingsStore.servers.value.size > 1) {
                        _selectedServerScope.value = SERVER_SCOPE_ALL
                    } else {
                        _selectedServerScope.value = cfg.id
                    }
                    refreshHome()
                    onComplete(Result.success(cfg))
                },
                onFailure = { err ->
                    onComplete(Result.failure(err))
                }
            )
        }
    }

    fun saveWebDavOrSmbOrLocalServer(config: MediaServerConfig) {
        viewModelScope.launch {
            settingsStore.upsertServer(config)
            if (config.type == ServerType.LOCAL) {
                requestLocalStoragePermissionIfNeeded(forcePrompt = true)
            } else if (config.type == ServerType.WEBDAV || config.type == ServerType.SMB) {
                showToast("正在扫描 ${config.name} ...")
                try {
                    repository.rescanRemoteSource(config)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    showToast("已保存配置，扫描失败，请检查连接与目录权限")
                    refreshHome()
                    return@launch
                }
            }
            refreshHome()
            showToast("已保存：${config.name}")
        }
    }

    fun moveServerOrder(serverId: String, direction: Int) {
        settingsStore.moveServer(serverId, direction)
        refreshHome(silent = true)
    }

    fun removeServer(serverId: String) {
        settingsStore.removeServer(serverId)
        repository.removeServerData(serverId)
        if (_selectedServerScope.value == serverId) {
            _selectedServerScope.value = SERVER_SCOPE_ALL
            settingsStore.updateSettings { it.copy(selectedServerScope = SERVER_SCOPE_ALL) }
        }
        if (_resourceServerFilterId.value == serverId) {
            _resourceServerFilterId.value = null
        }
        if (_searchQuery.value.isNotBlank() || _searchServerFilterId.value == serverId) {
            updateSearchQuery(_searchQuery.value, _searchServerFilterId.value?.takeUnless { it == serverId })
        }
        refreshHome()
    }

    fun updatePlayerSettings(
        restartIfNeeded: Boolean = false,
        transform: (PlayerSettings) -> PlayerSettings
    ) {
        settingsStore.updateSettings(transform)
        playerController.applyUpdatedSettingsLive(settingsStore.settings.value, restartIfNeeded)
    }

    override fun onCleared() {
        refreshHomeJob?.cancel()
        openDetailJob?.cancel()
        seasonLoadJob?.cancel()
        resourceHistoryJob?.cancel()
        libraryHistoryJob?.cancel()
        playlistUpgradeJob?.cancel()
        instantSearchJob?.cancel()
        searchJob?.cancel()
        startPlaybackJob?.cancel()
        catalogLoadJob?.cancel()
        catalogLoadMoreJob?.cancel()
        updateCheckJob?.cancel()
        updateDownloadJob?.cancel()
        pairingJob?.cancel()
        portalServer?.let { server ->
            server.revoke()
            runCatching { server.stop() }
        }
        portalServer = null
        repository.close()
        playerController.release()
        settingsStore.flush(800L)
        super.onCleared()
    }

    companion object {
        fun requiredLocalVideoPermission(): String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_VIDEO
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
    }
}
