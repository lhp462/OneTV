package com.onetv.ui.screens

import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.text.Cue
import com.onetv.core.player.AdaptivePlayerController
import com.onetv.core.player.DisplayRefreshRateMatcher
import com.onetv.core.player.PlaybackUiState
import com.onetv.core.player.dv.AdaptiveDvGlSurfaceView
import com.onetv.core.player.dv.DvPipelineStrategy
import com.onetv.model.AudioPassthroughMode
import com.onetv.model.AutoFrameRateMode
import com.onetv.model.DetailEnhancementLevel
import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.MediaItemModel
import com.onetv.model.VideoAspectMode
import com.onetv.ui.MainViewModel
import com.onetv.ui.ScreenRoute
import com.onetv.ui.common.AppIcons
import com.onetv.ui.common.UiPresets
import com.onetv.ui.common.calculateOverscanPadding
import com.onetv.ui.common.formatEpisodeCode
import com.onetv.ui.components.LiveWallClockText
import com.onetv.ui.components.SpecBadgePill
import com.onetv.ui.components.TvActionButton
import com.onetv.ui.components.formatDurationMs
import com.onetv.ui.components.tvHorizontalScrollEdgeFade
import com.onetv.ui.theme.OneTvColors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SCRUB_AUTO_COMMIT_DELAY_MS = 2000L

private enum class OsdDrawerTab(val label: String) {
    DOVI_COLOR("杜比色彩"),
    AUDIO("音轨"),
    SUBTITLE("字幕"),
    SPEED_ASPECT("倍速画面"),
    CHAPTERS("章节"),
    VERSIONS("版本"),
    EPISODES("选集")
}

private fun formatNetworkSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return ""
    val mb = bytesPerSec / (1024.0 * 1024.0)
    return if (mb >= 1.0) {
        String.format("%.1f MB/s", mb)
    } else {
        val kb = (bytesPerSec / 1024L).coerceAtLeast(1L)
        "${kb} KB/s"
    }
}

@Composable
fun AdaptiveVideoPlayerScreen(
    viewModel: MainViewModel,
    route: ScreenRoute.Player
) {
    val controller = viewModel.playerController
    val uiState by controller.uiState.collectAsState()
    val activeStrategy by remember(controller) {
        controller.sessionBridge.telemetry.map { it.activeStrategy }.distinctUntilChanged()
    }.collectAsState(initial = DvPipelineStrategy.STANDARD_PASSTHROUGH)
    val streamDetectedRange by remember(controller) {
        controller.sessionBridge.telemetry.map { it.streamDetectedRange }.distinctUntilChanged()
    }.collectAsState(initial = route.selectedSource.videoSpec.dynamicRange)
    val gl10BitHdrActive by remember(controller) {
        controller.sessionBridge.telemetry.map { it.gl10BitHdrSurfaceActive }.distinctUntilChanged()
    }.collectAsState(initial = false)
    val settings by viewModel.settingsStore.settings.collectAsState()
    val isNativeHdrOutput = (!activeStrategy.requiresGlRenderer && streamDetectedRange != DynamicRangeType.SDR) ||
        gl10BitHdrActive
    val cfg = LocalConfiguration.current
    val (overscanHorizDp, overscanVertDp) = calculateOverscanPadding(
        overscanPercent = settings.overscanMarginPercent,
        screenWidthDp = cfg.screenWidthDp,
        screenHeightDp = cfg.screenHeightDp
    )

    var osdVisible by remember { mutableStateOf(false) }
    var activeDrawer by remember { mutableStateOf<OsdDrawerTab?>(null) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var fullDiagnostics by remember { mutableStateOf(false) }
    fun cycleDiagnostics() {
        when {
            !showDiagnostics -> { showDiagnostics = true; fullDiagnostics = false }
            !fullDiagnostics -> fullDiagnostics = true
            else -> showDiagnostics = false
        }
    }
    var osdInteractionTick by remember { mutableLongStateOf(0L) }
    var hasEverStartedPlaying by remember(route.item.id, route.selectedSource.id) { mutableStateOf(false) }
    var pauseCleanScreenMode by remember(route.item.id, route.selectedSource.id) { mutableStateOf(false) }

    LaunchedEffect(uiState.isPlaying) {
        if (uiState.isPlaying) {
            hasEverStartedPlaying = true
            pauseCleanScreenMode = false
        } else {
            controller.setTemporarySpeedBoost(false)
        }
    }

    // Debounced accelerating remote scrubbing state (glides smoothly without HTTP/decoder thrash!)
    var seekHudVisible by remember { mutableStateOf(false) }
    var scrubPending by remember { mutableStateOf(false) }
    var scrubBasePosMs by remember { mutableLongStateOf(0L) }
    var scrubTargetPosMs by remember { mutableLongStateOf(0L) }
    var scrubStepCount by remember { mutableIntStateOf(0) }
    var seekHudTick by remember { mutableLongStateOf(0L) }

    // Hold Center/OK key for instant 2.0x speed boost (release to restore!)
    var centerKeyHeld by remember { mutableStateOf(false) }
    var centerKeyDownUptimeMs by remember { mutableLongStateOf(0L) }
    var centerKeyPressTick by remember { mutableLongStateOf(0L) }
    var centerLongPressConsumed by remember { mutableStateOf(false) }
    var centerScrubConfirmConsumed by remember { mutableStateOf(false) }
    var osdBarScrubbing by remember { mutableStateOf(false) }
    DisposableEffect(controller, scrubPending, osdBarScrubbing) {
        controller.isScrubbing = scrubPending || osdBarScrubbing
        onDispose { controller.isScrubbing = false }
    }
    var osdBarCancelTick by remember { mutableLongStateOf(0L) }

    // Double-press Back exit guard + initial resume banner + end-of-episode countdown dismiss state
    var exitConfirmVisible by remember { mutableStateOf(false) }
    var lastExitBackAttemptMs by remember { mutableLongStateOf(0L) }
    var nextUpDismissed by remember(route.item.id, route.selectedSource.id) { mutableStateOf(false) }
    var nextUpActiveNow by remember(route.item.id, route.selectedSource.id) { mutableStateOf(false) }
    var resumeHintText by remember(route.item.id, route.selectedSource.id) {
        val rMs = route.item.resumePositionMs
        mutableStateOf(if (rMs > 10_000L) "已从 ${formatDurationMs(rMs)} 继续播放" else null)
    }

    val rootFocusRequester = remember { FocusRequester() }
    val playPauseFocusRequester = remember { FocusRequester() }
    val drawerButtonFocusRequesters = remember { OsdDrawerTab.entries.associateWith { FocusRequester() } }
    val drawerFirstItemFocus = remember { FocusRequester() }

    var lastOpenedDrawer by remember { mutableStateOf<OsdDrawerTab?>(null) }

    LaunchedEffect(activeDrawer) {
        if (activeDrawer != null) {
            lastOpenedDrawer = activeDrawer
            focusWhenPlaced(drawerFirstItemFocus)
        } else if (lastOpenedDrawer != null && osdVisible) {
            val returnTarget = drawerButtonFocusRequesters[lastOpenedDrawer] ?: playPauseFocusRequester
            lastOpenedDrawer = null
            if (!focusWhenPlaced(returnTarget)) {
                requestFocusSafely(playPauseFocusRequester)
            }
        }
    }

    val useGlRenderer = activeStrategy.requiresGlRenderer
    val wantHdr10GlSurface = activeStrategy == DvPipelineStrategy.DV_P5_GPU_RESHAPE_TO_HDR10

    LaunchedEffect(resumeHintText) {
        if (resumeHintText != null) {
            delay(4200L)
            resumeHintText = null
        }
    }

    LaunchedEffect(exitConfirmVisible, lastExitBackAttemptMs) {
        if (exitConfirmVisible) {
            delay(2500L)
            exitConfirmVisible = false
        }
    }

    LaunchedEffect(osdVisible) {
        if (osdVisible) {
            // Clear any held 2.0x boost state immediately if OSD opens mid-hold!
            if (centerKeyHeld || centerLongPressConsumed || uiState.isTempBoost2x) {
                centerKeyHeld = false
                centerLongPressConsumed = false
                controller.setTemporarySpeedBoost(false)
            }
            if (scrubPending) {
                scrubPending = false
                scrubStepCount = 0
            }
            seekHudVisible = false
        } else {
            osdBarScrubbing = false
        }
        if (osdVisible) {
            val target = activeDrawer?.let { drawerFirstItemFocus } ?: playPauseFocusRequester
            focusWhenPlaced(target)
        } else {
            focusWhenPlaced(rootFocusRequester)
        }
    }

    LaunchedEffect(osdVisible, activeDrawer, osdInteractionTick, uiState.isPlaying, osdBarScrubbing) {
        if (osdVisible && activeDrawer == null && uiState.isPlaying && !osdBarScrubbing) {
            delay(5500L)
            osdVisible = false
        }
    }

    // 1. Commit ONE clean seek 2.0s after user stops pressing Left/Right (or immediately on OK/Enter)
    LaunchedEffect(seekHudTick, scrubPending) {
        if (scrubPending) {
            delay(SCRUB_AUTO_COMMIT_DELAY_MS)
            if (scrubPending) {
                controller.seekTo(scrubTargetPosMs)
                scrubPending = false
                scrubStepCount = 0
            }
        }
    }

    // 2. Auto-hide Scrub HUD cleanly after scrubbing settles (separate effect so scrubPending -> false won't cancel hide!)
    LaunchedEffect(seekHudVisible, scrubPending, seekHudTick) {
        if (seekHudVisible && !scrubPending) {
            delay(900L)
            seekHudVisible = false
        }
    }

    // Fallback timer for remotes that don't emit key repeat events while holding OK (only while playing!)
    LaunchedEffect(centerKeyHeld, centerKeyPressTick, uiState.isPlaying) {
        if (centerKeyHeld && !osdVisible && uiState.isPlaying) {
            delay(360L)
            if (centerKeyHeld && !osdVisible && uiState.isPlaying) {
                centerLongPressConsumed = true
                controller.setTemporarySpeedBoost(true)
            }
        }
    }

    // Clear transient scrub/drawer/hold state whenever switching episodes or media sources
    LaunchedEffect(route.item.id, route.selectedSource.id) {
        scrubPending = false
        scrubStepCount = 0
        seekHudVisible = false
        activeDrawer = null
        osdBarScrubbing = false
        centerKeyHeld = false
        centerLongPressConsumed = false
        centerScrubConfirmConsumed = false
        controller.setTemporarySpeedBoost(false)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                centerKeyHeld = false
                centerLongPressConsumed = false
                centerScrubConfirmConsumed = false
                controller.setTemporarySpeedBoost(false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.setTemporarySpeedBoost(false)
        }
    }

    fun triggerSmoothScrub(direction: Int) {
        val tl = controller.timelineState.value
        val dur = tl.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
        if (!scrubPending) {
            scrubBasePosMs = tl.positionMs.coerceAtLeast(0L)
            scrubTargetPosMs = scrubBasePosMs
            scrubStepCount = 0
        }
        scrubStepCount += 1
        val stepMs = when {
            scrubStepCount <= 4 -> 10_000L
            scrubStepCount <= 12 -> 20_000L
            else -> 45_000L
        }
        scrubTargetPosMs = (scrubTargetPosMs + direction * stepMs).coerceIn(0L, dur)
        scrubPending = true
        seekHudVisible = true
        seekHudTick += 1L
    }

    fun handlePlayerBack() {
        val isPausedAfterStart = hasEverStartedPlaying && !uiState.isPlaying && !uiState.isBuffering
        when {
            activeDrawer != null -> {
                val returnBtn = drawerButtonFocusRequesters[activeDrawer] ?: playPauseFocusRequester
                activeDrawer = null
                requestFocusSafely(returnBtn)
            }
            osdVisible && osdBarScrubbing -> {
                // Cancel pending OSD seekbar drag cleanly without seeking or dismissing OSD
                osdBarCancelTick += 1L
                osdBarScrubbing = false
                osdInteractionTick = System.currentTimeMillis()
            }
            osdVisible -> {
                osdVisible = false
                if (isPausedAfterStart) {
                    // Dismissing OSD while paused reveals a 100% unobstructed paused frame
                    pauseCleanScreenMode = true
                    seekHudVisible = false
                    showDiagnostics = false
                    resumeHintText = null
                    exitConfirmVisible = false
                }
            }
            scrubPending -> {
                // Cancel pending fullscreen scrub cleanly without jumping
                scrubPending = false
                scrubStepCount = 0
                seekHudVisible = false
            }
            isPausedAfterStart && (!pauseCleanScreenMode || seekHudVisible || showDiagnostics || resumeHintText != null) -> {
                // First Back while paused clears every overlay so the paused frame has zero obstruction
                pauseCleanScreenMode = true
                scrubPending = false
                scrubStepCount = 0
                seekHudVisible = false
                showDiagnostics = false
                resumeHintText = null
                exitConfirmVisible = false
            }
            seekHudVisible -> {
                scrubPending = false
                scrubStepCount = 0
                seekHudVisible = false
            }
            nextUpActiveNow && !nextUpDismissed -> {
                nextUpDismissed = true
                nextUpActiveNow = false
                controller.autoNextCancelledForSession = true
                viewModel.showToast("已取消本集自动连播下一集")
            }
            else -> {
                val now = System.currentTimeMillis()
                if (exitConfirmVisible && now - lastExitBackAttemptMs <= 2500L) {
                    exitConfirmVisible = false
                    viewModel.navigateBack()
                } else {
                    lastExitBackAttemptMs = now
                    exitConfirmVisible = true
                }
            }
        }
    }

    BackHandler {
        handlePlayerBack()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = {
                        osdInteractionTick = System.currentTimeMillis()
                        if (osdVisible && activeDrawer != null) {
                            activeDrawer = null
                        } else {
                            osdVisible = !osdVisible
                        }
                    }
                )
            }
            .focusRequester(rootFocusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                val isCenterKey = event.key == Key.DirectionCenter ||
                    event.key == Key.Enter ||
                    event.key == Key.NumPadEnter ||
                    event.key == Key.ButtonA

                if (!osdVisible && isCenterKey) {
                    if (event.type == KeyEventType.KeyDown) {
                        val rep = event.nativeKeyEvent.repeatCount
                        if (scrubPending) {
                            if (rep == 0) {
                                // Pressing OK while scrubbing immediately confirms & jumps to the target position
                                controller.seekTo(scrubTargetPosMs)
                                scrubPending = false
                                scrubStepCount = 0
                                centerScrubConfirmConsumed = true
                                centerKeyHeld = false
                                centerLongPressConsumed = false
                            }
                            return@onPreviewKeyEvent true
                        }
                        if (rep == 0) {
                            centerScrubConfirmConsumed = false
                            centerKeyHeld = true
                            centerKeyDownUptimeMs = SystemClock.uptimeMillis()
                            centerLongPressConsumed = false
                            centerKeyPressTick += 1L
                        } else if (rep >= 1 && !centerLongPressConsumed && uiState.isPlaying &&
                            (SystemClock.uptimeMillis() - centerKeyDownUptimeMs) >= 360L
                        ) {
                            centerLongPressConsumed = true
                            controller.setTemporarySpeedBoost(true)
                        }
                        return@onPreviewKeyEvent true
                    } else if (event.type == KeyEventType.KeyUp) {
                        if (event.nativeKeyEvent.isCanceled) {
                            centerKeyHeld = false
                            centerLongPressConsumed = false
                            centerScrubConfirmConsumed = false
                            controller.setTemporarySpeedBoost(false)
                            return@onPreviewKeyEvent true
                        }
                        if (centerScrubConfirmConsumed) {
                            centerScrubConfirmConsumed = false
                            centerKeyHeld = false
                            centerLongPressConsumed = false
                            return@onPreviewKeyEvent true
                        }
                        val wasBoosted = centerLongPressConsumed || uiState.isTempBoost2x
                        centerKeyHeld = false
                        centerLongPressConsumed = false
                        if (wasBoosted) {
                            controller.setTemporarySpeedBoost(false)
                        } else {
                            // Short-press OK immediately toggles Play / Pause!
                            controller.togglePlayPause()
                        }
                        return@onPreviewKeyEvent true
                    }
                }

                if (event.type == KeyEventType.KeyDown) {
                    osdInteractionTick = System.currentTimeMillis()
                    when (event.key) {
                        Key.Menu, Key.Info -> {
                            if (event.nativeKeyEvent.repeatCount == 0) cycleDiagnostics()
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaAudioTrack -> {
                            osdVisible = true
                            activeDrawer = OsdDrawerTab.AUDIO
                            return@onPreviewKeyEvent true
                        }
                        Key.Captions -> {
                            osdVisible = true
                            activeDrawer = OsdDrawerTab.SUBTITLE
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaPlayPause -> {
                            controller.togglePlayPause()
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaPlay -> {
                            controller.play()
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaPause -> {
                            controller.pause()
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaStop -> {
                            viewModel.navigateBack()
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaNext, Key.ChannelUp, Key.PageUp -> {
                            if (route.episodePlaylist.size > 1 && route.currentEpisodeIndex >= 0) {
                                osdVisible = false
                                viewModel.playNextEpisode()
                                return@onPreviewKeyEvent true
                            }
                        }
                        Key.MediaPrevious, Key.ChannelDown, Key.PageDown -> {
                            if (route.episodePlaylist.size > 1 && route.currentEpisodeIndex >= 0) {
                                osdVisible = false
                                viewModel.playPreviousEpisode()
                                return@onPreviewKeyEvent true
                            }
                        }
                        Key.MediaFastForward -> {
                            if (osdVisible) controller.seekBy(15_000L) else triggerSmoothScrub(1)
                            return@onPreviewKeyEvent true
                        }
                        Key.MediaRewind -> {
                            if (osdVisible) controller.seekBy(-15_000L) else triggerSmoothScrub(-1)
                            return@onPreviewKeyEvent true
                        }
                        Key.Spacebar -> {
                            if (!osdVisible) {
                                controller.togglePlayPause()
                                return@onPreviewKeyEvent true
                            }
                        }
                        Key.Escape -> {
                            handlePlayerBack()
                            return@onPreviewKeyEvent true
                        }
                    }

                    if (!osdVisible) {
                        when (event.key) {
                            Key.DirectionLeft -> {
                                triggerSmoothScrub(-1)
                                return@onPreviewKeyEvent true
                            }
                            Key.DirectionRight -> {
                                triggerSmoothScrub(1)
                                return@onPreviewKeyEvent true
                            }
                            Key.DirectionDown -> {
                                // Press Down to summon OSD settings dock!
                                osdInteractionTick = System.currentTimeMillis()
                                osdVisible = true
                                return@onPreviewKeyEvent true
                            }
                            Key.DirectionUp -> {
                                when {
                                    nextUpActiveNow && !nextUpDismissed -> {
                                        nextUpDismissed = true
                                        nextUpActiveNow = false
                                        viewModel.playNextEpisode()
                                    }
                                    uiState.activeIntroPromptEndMs != null -> {
                                        controller.skipActiveIntroPrompt()
                                    }
                                    else -> {
                                        osdInteractionTick = System.currentTimeMillis()
                                        osdVisible = true
                                    }
                                }
                                return@onPreviewKeyEvent true
                            }
                        }
                    }
                }
                false
            }
    ) {
        // 1. Adaptive Video Output Surface (Thread-Safe Main-Thread Marshaled!)
        if (useGlRenderer) {
            androidx.compose.runtime.key(wantHdr10GlSurface) {
                var glSurfaceRef by remember(wantHdr10GlSurface) { mutableStateOf<AdaptiveDvGlSurfaceView?>(null) }
                val lifecycleOwner = LocalLifecycleOwner.current

                DisposableEffect(wantHdr10GlSurface, lifecycleOwner, glSurfaceRef) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_PAUSE -> glSurfaceRef?.onPause()
                            Lifecycle.Event.ON_RESUME -> glSurfaceRef?.onResume()
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                DisposableEffect(wantHdr10GlSurface) {
                    onDispose {
                        controller.setGlFramePtsListener(null)
                        glSurfaceRef = null
                    }
                }

                LaunchedEffect(uiState.videoWidth, uiState.videoHeight, uiState.aspectMode, glSurfaceRef) {
                    glSurfaceRef?.updateVideoDimensions(
                        uiState.videoWidth,
                        uiState.videoHeight,
                        uiState.aspectMode
                    )
                }

                LaunchedEffect(uiState.frameRate, settings.autoFrameRateMode, glSurfaceRef) {
                    val effectiveFps = uiState.frameRate.takeIf { it > 0f }
                        ?: route.selectedSource.videoSpec.frameRate
                    if (effectiveFps > 0f) {
                        glSurfaceRef?.setVideoFrameRate(effectiveFps, settings.autoFrameRateMode)
                    }
                }

                // Trigger GL re-render ONLY when visual color-pipeline settings change (not subtitle/overscan)
                LaunchedEffect(
                    settings.toneExposureGain,
                    settings.tonemapCurve,
                    settings.sdrTargetPeakNits,
                    settings.detailEnhancement,
                    settings.swapUvChroma,
                    settings.gpuSamplerMode,
                    settings.maliPerformanceCap1080p,
                    glSurfaceRef
                ) {
                    glSurfaceRef?.requestRender()
                }

                AndroidView(
                    factory = { ctx ->
                        AdaptiveDvGlSurfaceView(
                            context = ctx,
                            sessionBridge = controller.sessionBridge,
                            wantHdr10Surface = wantHdr10GlSurface,
                            onDecoderSurfaceReady = { surf ->
                                controller.attachSurface(surf)
                            },
                            onDecoderSurfaceDestroyed = { oldSurf ->
                                controller.clearSurface(oldSurf)
                            }
                        ).also { view ->
                            glSurfaceRef = view
                            controller.setGlFramePtsListener { ptsUs, relNs -> view.notifyFramePts(ptsUs, relNs) }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds(),
                contentAlignment = Alignment.Center
            ) {
                val containerW = maxWidth
                val containerH = maxHeight
                val surfaceAspectModifier = when (uiState.aspectMode) {
                    VideoAspectMode.STRETCH -> Modifier.fillMaxSize()
                    VideoAspectMode.ZOOM -> {
                        if (uiState.videoWidth > 0 && uiState.videoHeight > 0 && containerH.value > 0f) {
                            val videoAr = uiState.videoWidth.toFloat() / uiState.videoHeight.toFloat()
                            val screenAr = containerW.value / containerH.value
                            if (videoAr > screenAr) {
                                // Wider video (e.g. 2.39:1 on 16:9): scale up height to fill and crop left/right cleanly
                                Modifier.requiredSize(width = containerH * videoAr, height = containerH)
                            } else {
                                // Taller video (e.g. 4:3 on 16:9): scale up width to fill and crop top/bottom cleanly
                                Modifier.requiredSize(width = containerW, height = containerW / videoAr)
                            }
                        } else {
                            Modifier.fillMaxSize()
                        }
                    }
                    VideoAspectMode.RATIO_16_9 -> Modifier.aspectRatio(16f / 9f)
                    VideoAspectMode.RATIO_21_9 -> Modifier.aspectRatio(21f / 9f)
                    VideoAspectMode.FIT -> {
                        if (uiState.videoWidth > 0 && uiState.videoHeight > 0) {
                            Modifier.aspectRatio(uiState.videoWidth.toFloat() / uiState.videoHeight.toFloat())
                        } else {
                            Modifier.fillMaxSize()
                        }
                    }
                }

                var surfaceViewRef by remember { mutableStateOf<SurfaceView?>(null) }
                LaunchedEffect(uiState.frameRate, settings.autoFrameRateMode, surfaceViewRef) {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        val surf = surfaceViewRef?.holder?.surface
                        if (surf != null && surf.isValid) {
                            val effectiveFps = uiState.frameRate.takeIf { it > 0f }
                                ?: route.selectedSource.videoSpec.frameRate
                            runCatching {
                                if (settings.autoFrameRateMode == AutoFrameRateMode.ALWAYS && effectiveFps in 15f..240f) {
                                    surf.setFrameRate(
                                        effectiveFps,
                                        android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                                        android.view.Surface.CHANGE_FRAME_RATE_ALWAYS
                                    )
                                } else if (settings.autoFrameRateMode == AutoFrameRateMode.OFF) {
                                    surf.setFrameRate(
                                        0f,
                                        android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                                        android.view.Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS
                                    )
                                }
                            }
                        }
                    }
                }

                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            surfaceViewRef = this
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) {
                                    controller.setGlFramePtsListener(null)
                                    controller.attachSurface(holder.surface)
                                }

                                override fun surfaceChanged(
                                    holder: SurfaceHolder,
                                    format: Int,
                                    width: Int,
                                    height: Int
                                ) = Unit

                                override fun surfaceDestroyed(holder: SurfaceHolder) {
                                    controller.clearSurface(holder.surface)
                                }
                            })
                        }
                    },
                    modifier = surfaceAspectModifier
                )
            }
        }

        // 2. Isolated Cinema-Grade Subtitle Overlay (automatic HDR dimming + accurate PGS positioning; hidden in paused clean view)
        if (!uiState.subtitlesDisabled && !pauseCleanScreenMode) {
            PlayerSubtitleOverlay(
                controller = controller,
                subtitleSizeSp = settings.subtitleSizeSp,
                bottomMarginPercent = settings.subtitleBottomMarginPercent,
                bgOpacity = settings.subtitleBgOpacity,
                colorHex = settings.subtitleColorHex,
                isNativeHdrOutput = isNativeHdrOutput,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = overscanHorizDp, vertical = overscanVertDp)
            )
        }

        // 3. Isolated Buffering Spinner + Real-Time Network Speed Indicator
        if (uiState.isBuffering) {
            PlayerBufferingOverlay(
                controller = controller,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        // 3a. Minimal Paused Play Icon (no text caption; press Back to dismiss completely for unobstructed frame viewing)
        AnimatedVisibility(
            visible = hasEverStartedPlaying &&
                !uiState.isPlaying &&
                !uiState.isBuffering &&
                !osdVisible &&
                !pauseCleanScreenMode &&
                !seekHudVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center)
        ) {
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(Color(0xC0121216))
                    .border(1.5.dp, Color(0x55FFFFFF), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.PlayArrow,
                    contentDescription = "已暂停",
                    tint = Color.White,
                    modifier = Modifier.size(38.dp)
                )
            }
        }

        // 3b. Floating 2.0x Hold-Boost Pill
        AnimatedVisibility(
            visible = uiState.isTempBoost2x,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 28.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xE6141418))
                    .border(1.dp, OneTvColors.AccentGold, RoundedCornerShape(50))
                    .padding(horizontal = 20.dp, vertical = 8.dp)
            ) {
                Text(
                    text = "⚡ 2.0x 倍速快看中 · 松开确定键恢复",
                    color = OneTvColors.AccentGold,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // 3c. Bottom-Center High-Visibility Exit Confirmation & Resume Hint Pill
        val bottomBannerMsg = when {
            exitConfirmVisible -> "再按一次返回键退出播放"
            resumeHintText != null && !osdVisible && !pauseCleanScreenMode && !seekHudVisible -> resumeHintText
            else -> null
        }
        AnimatedVisibility(
            visible = bottomBannerMsg != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 60.dp)
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xF218181E))
                    .border(1.5.dp, Color(0x55FFFFFF), RoundedCornerShape(50))
                    .padding(horizontal = 26.dp, vertical = 11.dp)
            ) {
                Text(
                    text = bottomBannerMsg.orEmpty(),
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        if (uiState.errorMessage != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xE07F1D1D))
                    .padding(horizontal = 22.dp, vertical = 10.dp)
            ) {
                Text(text = uiState.errorMessage!!, color = Color.White, fontSize = 13.sp)
            }
        }

        // 4. Smooth Accelerating Scrub HUD (2s idle auto-commit or instant OK confirm)
        AnimatedVisibility(
            visible = seekHudVisible && !osdVisible,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 54.dp)
        ) {
            val timeline by controller.timelineState.collectAsState()
            val displayPos = if (scrubPending) scrubTargetPosMs else timeline.positionMs
            val deltaSec = ((displayPos - scrubBasePosMs) / 1000L)
            val sign = if (deltaSec >= 0) "+" else ""
            val frac = if (timeline.durationMs > 0L) {
                (displayPos.toFloat() / timeline.durationMs.toFloat()).coerceIn(0f, 1f)
            } else 0f
            val actualFrac = if (timeline.durationMs > 0L) {
                (timeline.positionMs.toFloat() / timeline.durationMs.toFloat()).coerceIn(0f, 1f)
            } else 0f

            Column(
                modifier = Modifier
                    .width(404.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xEB121216))
                    .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(16.dp))
                    .padding(horizontal = 22.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "${sign}${deltaSec}s",
                        color = if (scrubPending) OneTvColors.AccentGold else Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${formatDurationMs(displayPos)} / ${formatDurationMs(timeline.durationMs)}",
                        color = OneTvColors.TextSecondary,
                        fontSize = 13.sp
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(5.dp)
                        .clip(RoundedCornerShape(3.dp))
                        .background(Color(0x38FFFFFF))
                ) {
                    if (scrubPending) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(actualFrac)
                                .fillMaxHeight()
                                .background(Color(0x55FFFFFF))
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(frac)
                            .fillMaxHeight()
                            .background(OneTvColors.AccentGold)
                    )
                }
                Text(
                    text = if (scrubPending) {
                        "按确定键立即跳转 · 停顿 2 秒自动跳转 · 返回取消"
                    } else {
                        "已跳转至 ${formatDurationMs(displayPos)}"
                    },
                    color = if (scrubPending) OneTvColors.TextSecondary else OneTvColors.TextMuted,
                    fontSize = 11.sp
                )
            }
        }

        // 5. Skip Intro Pill
        if (uiState.activeIntroPromptEndMs != null && !osdVisible && !pauseCleanScreenMode) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 48.dp + overscanHorizDp, bottom = 54.dp + overscanVertDp)
                    .clip(RoundedCornerShape(50))
                    .background(Color(0xE8F4F4F5))
                    .padding(horizontal = 20.dp, vertical = 10.dp)
            ) {
                Text(
                    text = "按上键跳过片头",
                    color = OneTvColors.FocusInk,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // 5b. End-of-Episode Next-Up Countdown Card (isolated timeline subscriber -> zero full-screen recomposition!)
        val nextEpisodeInPlaylist = if (route.currentEpisodeIndex >= 0 &&
            route.currentEpisodeIndex + 1 < route.episodePlaylist.size
        ) {
            route.episodePlaylist[route.currentEpisodeIndex + 1]
        } else null
        if (nextEpisodeInPlaylist != null && settings.autoPlayNextEpisode && !osdVisible &&
            !nextUpDismissed && !pauseCleanScreenMode && uiState.isPlaying && !scrubPending && !osdBarScrubbing) {
            PlayerNextEpisodeCountdownOverlay(
                controller = controller,
                nextEpisode = nextEpisodeInPlaylist,
                onVisibleChanged = { visible -> nextUpActiveNow = visible },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 48.dp + overscanHorizDp, bottom = 54.dp + overscanVertDp)
            )
        }

        // 6. Isolated Real-Time Decoder Stats Overlay (glides cleanly below top title header while OSD is open)
        val diagTopPad by animateDpAsState(
            targetValue = if (osdVisible) 104.dp else 28.dp,
            label = "diagTopPad"
        )
        AnimatedVisibility(
            visible = showDiagnostics,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 48.dp + overscanHorizDp, top = diagTopPad + overscanVertDp)
        ) {
            PlayerDiagnosticsOverlay(
                route = route,
                detailed = fullDiagnostics,
                controller = controller,
                uiState = uiState,
                toneExposureGain = settings.toneExposureGain,
                useGlRenderer = useGlRenderer
            )
        }

        // 7. Cinema OSD Console (isolated leaf collectors -> 0 full-OSD recompositions per 2Hz timeline / 60Hz RPU tick!)
        AnimatedVisibility(
            visible = osdVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0.0f to Color(0xCC09090B),
                            0.24f to Color.Transparent,
                            0.60f to Color.Transparent,
                            1.0f to Color(0xEB09090B)
                        )
                    )
            ) {
                // Top Header (reads only distinct streamDetectedRange & activeStrategy; wall clock isolated to 1-minute ticks!)
                Row(
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .padding(
                            horizontal = 48.dp + overscanHorizDp,
                            vertical = 28.dp + overscanVertDp
                        ),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val titleStr = remember(route.item.id, route.item.title, route.item.seriesName, route.item.parentIndexNumber, route.item.indexNumber) {
                            if (route.item.seriesName != null && route.item.indexNumber != null) {
                                "${route.item.seriesName} · ${formatEpisodeCode(route.item)} ${route.item.title}"
                            } else {
                                route.item.title
                            }
                        }
                        Text(
                            text = titleStr,
                            color = Color.White,
                            fontSize = 22.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            if (route.item.serverName.isNotBlank()) {
                                SpecBadgePill(route.item.serverName, Color.White, filled = true)
                            }
                            SpecBadgePill(streamDetectedRange.badge, OneTvColors.AccentGold, filled = true)
                            SpecBadgePill(activeStrategy.title, Color(0xFFE4E4E7))
                            Text(
                                text = route.selectedSource.name,
                                color = OneTvColors.TextMuted,
                                fontSize = 12.sp
                            )
                        }
                    }

                    OsdWallClockPill(controller = controller)
                }

                // Bottom Control Dock
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(
                            horizontal = 48.dp + overscanHorizDp,
                            vertical = 28.dp + overscanVertDp
                        ),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    AnimatedContent(
                        targetState = activeDrawer,
                        transitionSpec = {
                            (fadeIn() + slideInVertically { it / 4 }) togetherWith
                                (fadeOut() + slideOutVertically { it / 4 })
                        },
                        label = "osdDrawerAnim"
                    ) { drawer ->
                        if (drawer != null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(Color(0xF2141418))
                                    .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(18.dp))
                                    .padding(20.dp)
                            ) {
                                when (drawer) {
                                    OsdDrawerTab.DOVI_COLOR -> DoviColorDrawerContent(viewModel, drawerFirstItemFocus)
                                    OsdDrawerTab.AUDIO -> AudioDrawerContent(viewModel, drawerFirstItemFocus)
                                    OsdDrawerTab.SUBTITLE -> SubtitleDrawerContent(viewModel, drawerFirstItemFocus)
                                    OsdDrawerTab.SPEED_ASPECT -> SpeedAndAspectDrawerContent(viewModel, drawerFirstItemFocus)
                                    OsdDrawerTab.CHAPTERS -> ChaptersDrawerContent(route, drawerFirstItemFocus) { posMs ->
                                        controller.seekTo(posMs)
                                        activeDrawer = null
                                    }
                                    OsdDrawerTab.VERSIONS -> VersionsDrawerContent(viewModel, route, drawerFirstItemFocus) {
                                        activeDrawer = null
                                    }
                                    OsdDrawerTab.EPISODES -> EpisodesDrawerContent(viewModel, route, drawerFirstItemFocus) {
                                        activeDrawer = null
                                        osdVisible = false
                                    }
                                }
                            }
                        }
                    }

                    OsdSeekBarHost(
                        controller = controller,
                        cancelScrubTick = osdBarCancelTick,
                        onScrubStateChanged = { scrubbing -> osdBarScrubbing = scrubbing },
                        onScrubActivity = { osdInteractionTick = System.currentTimeMillis() },
                        onSeekTo = { targetMs ->
                            osdBarScrubbing = false
                            osdInteractionTick = System.currentTimeMillis()
                            controller.seekTo(targetMs)
                        },
                        onTogglePlay = { controller.togglePlayPause() }
                    )

                    val isSeriesEpisode = route.episodePlaylist.size > 1 && route.currentEpisodeIndex >= 0

                    val dockRowState = rememberLazyListState()
                    LazyRow(
                        state = dockRowState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .tvHorizontalScrollEdgeFade(dockRowState, fadeWidth = 16.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item(key = "dock_play_pause") {
                            TvActionButton(
                                text = if (uiState.isPlaying) "暂停" else "播放",
                                icon = if (uiState.isPlaying) AppIcons.Pause else Icons.Default.PlayArrow,
                                isPrimary = true,
                                compact = isSeriesEpisode,
                                focusRequester = playPauseFocusRequester,
                                onClick = { controller.togglePlayPause() }
                            )
                        }
                        if (isSeriesEpisode) {
                            item(key = "dock_prev_ep") {
                                TvActionButton(
                                    text = "上一集",
                                    icon = AppIcons.SkipPrevious,
                                    compact = true,
                                    onClick = {
                                        osdInteractionTick = System.currentTimeMillis()
                                        if (route.currentEpisodeIndex > 0) osdVisible = false
                                        viewModel.playPreviousEpisode()
                                    }
                                )
                            }
                            item(key = "dock_next_ep") {
                                TvActionButton(
                                    text = "下一集",
                                    icon = AppIcons.SkipNext,
                                    compact = true,
                                    onClick = {
                                        osdInteractionTick = System.currentTimeMillis()
                                        if (route.currentEpisodeIndex + 1 < route.episodePlaylist.size) osdVisible = false
                                        viewModel.playNextEpisode()
                                    }
                                )
                            }
                        } else {
                            item(key = "dock_rew") {
                                TvActionButton(
                                    text = "-15s",
                                    icon = AppIcons.FastRewind,
                                    compact = true,
                                    onClick = { controller.seekBy(-15_000L) }
                                )
                            }
                            item(key = "dock_ff") {
                                TvActionButton(
                                    text = "+15s",
                                    icon = AppIcons.FastForward,
                                    compact = true,
                                    onClick = { controller.seekBy(15_000L) }
                                )
                            }
                        }
                        item(key = "dock_replay") {
                            TvActionButton(
                                text = "从头",
                                icon = AppIcons.Replay,
                                compact = true,
                                onClick = {
                                    controller.seekTo(0L)
                                    osdVisible = false
                                }
                            )
                        }
                        if (isSeriesEpisode) {
                            item(key = "dock_episodes") {
                                TvActionButton(
                                    text = "选集",
                                    compact = true,
                                    focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.EPISODES],
                                    isSelected = activeDrawer == OsdDrawerTab.EPISODES,
                                    onClick = {
                                        activeDrawer = if (activeDrawer == OsdDrawerTab.EPISODES) null else OsdDrawerTab.EPISODES
                                    }
                                )
                            }
                        }
                        item(key = "dock_color") {
                            TvActionButton(
                                text = "色彩",
                                icon = AppIcons.ColorLens,
                                compact = true,
                                focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.DOVI_COLOR],
                                isSelected = activeDrawer == OsdDrawerTab.DOVI_COLOR,
                                onClick = {
                                    activeDrawer = if (activeDrawer == OsdDrawerTab.DOVI_COLOR) null else OsdDrawerTab.DOVI_COLOR
                                }
                            )
                        }
                        item(key = "dock_audio") {
                            TvActionButton(
                                text = "音轨",
                                icon = AppIcons.GraphicEq,
                                compact = true,
                                focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.AUDIO],
                                isSelected = activeDrawer == OsdDrawerTab.AUDIO,
                                onClick = {
                                    activeDrawer = if (activeDrawer == OsdDrawerTab.AUDIO) null else OsdDrawerTab.AUDIO
                                }
                            )
                        }
                        item(key = "dock_sub") {
                            TvActionButton(
                                text = "字幕",
                                icon = AppIcons.ClosedCaption,
                                compact = true,
                                focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.SUBTITLE],
                                isSelected = activeDrawer == OsdDrawerTab.SUBTITLE,
                                onClick = {
                                    activeDrawer = if (activeDrawer == OsdDrawerTab.SUBTITLE) null else OsdDrawerTab.SUBTITLE
                                }
                            )
                        }
                        item(key = "dock_speed") {
                            TvActionButton(
                                text = if (uiState.playbackSpeed == 1.0f) "倍速画面" else "${uiState.playbackSpeed}x",
                                icon = AppIcons.Speed,
                                compact = true,
                                focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.SPEED_ASPECT],
                                isSelected = activeDrawer == OsdDrawerTab.SPEED_ASPECT,
                                onClick = {
                                    activeDrawer = if (activeDrawer == OsdDrawerTab.SPEED_ASPECT) null else OsdDrawerTab.SPEED_ASPECT
                                }
                            )
                        }
                        if (route.item.chapters.isNotEmpty()) {
                            item(key = "dock_chapters") {
                                TvActionButton(
                                    text = "章节",
                                    compact = true,
                                    focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.CHAPTERS],
                                    isSelected = activeDrawer == OsdDrawerTab.CHAPTERS,
                                    onClick = {
                                        activeDrawer = if (activeDrawer == OsdDrawerTab.CHAPTERS) null else OsdDrawerTab.CHAPTERS
                                    }
                                )
                            }
                        }
                        if (route.item.mediaSources.size > 1) {
                            item(key = "dock_versions") {
                                TvActionButton(
                                    text = "版本",
                                    compact = true,
                                    focusRequester = drawerButtonFocusRequesters[OsdDrawerTab.VERSIONS],
                                    isSelected = activeDrawer == OsdDrawerTab.VERSIONS,
                                    onClick = {
                                        activeDrawer = if (activeDrawer == OsdDrawerTab.VERSIONS) null else OsdDrawerTab.VERSIONS
                                    }
                                )
                            }
                        }
                        item(key = "dock_diag") {
                            TvActionButton(
                                text = when { !showDiagnostics -> "信息"; !fullDiagnostics -> "详细信息"; else -> "关闭信息" },
                                icon = AppIcons.BugReport,
                                compact = true,
                                isSelected = showDiagnostics,
                                onClick = { cycleDiagnostics() }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OsdWallClockPill(controller: AdaptivePlayerController) {
    // Quantize remaining duration to minutes so this pill recomposes at most ONCE per minute!
    val remainMinutes by remember(controller) {
        controller.timelineState
            .map { ((it.durationMs - it.positionMs).coerceAtLeast(0L)) / 60_000L }
            .distinctUntilChanged()
    }.collectAsState(initial = 0L)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x99141418))
            .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(50))
            .padding(horizontal = 16.dp, vertical = 7.dp)
    ) {
        LiveWallClockText(
            remainingDurationMs = remainMinutes * 60_000L,
            color = Color(0xFFE4E4E7),
            fontSizeSp = 13
        )
    }
}

@Composable
private fun OsdSeekBarHost(
    controller: AdaptivePlayerController,
    cancelScrubTick: Long,
    onScrubStateChanged: (Boolean) -> Unit,
    onScrubActivity: () -> Unit,
    onSeekTo: (Long) -> Unit,
    onTogglePlay: () -> Unit
) {
    val timeline by controller.timelineState.collectAsState()
    TvInteractiveSeekBar(
        positionMs = timeline.positionMs,
        bufferedPositionMs = timeline.bufferedPositionMs,
        durationMs = timeline.durationMs,
        cancelScrubTick = cancelScrubTick,
        onScrubStateChanged = onScrubStateChanged,
        onScrubActivity = onScrubActivity,
        onSeekTo = onSeekTo,
        onTogglePlay = onTogglePlay
    )
}

@Composable
private fun TvInteractiveSeekBar(
    positionMs: Long,
    bufferedPositionMs: Long,
    durationMs: Long,
    cancelScrubTick: Long = 0L,
    onScrubStateChanged: (Boolean) -> Unit = {},
    onScrubActivity: () -> Unit = {},
    onSeekTo: (Long) -> Unit,
    onTogglePlay: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val isFocused by interaction.collectIsFocusedAsState()
    val barHeight by animateDpAsState(
        targetValue = if (isFocused) 8.dp else 5.dp,
        label = "seekBarHeight"
    )
    var trackWidthPx by remember { mutableIntStateOf(1) }

    // Debounced SeekBar scrubbing: preview target glides immediately, then commits after 2s idle or on OK press!
    var isScrubbingBar by remember { mutableStateOf(false) }
    var barPreviewPosMs by remember { mutableLongStateOf(positionMs) }
    var barStepCount by remember { mutableIntStateOf(0) }
    var barScrubTick by remember { mutableLongStateOf(0L) }

    LaunchedEffect(cancelScrubTick) {
        if (cancelScrubTick > 0L && isScrubbingBar) {
            isScrubbingBar = false
            barStepCount = 0
            onScrubStateChanged(false)
        }
    }

    LaunchedEffect(isFocused) {
        if (!isFocused && isScrubbingBar) {
            isScrubbingBar = false
            barStepCount = 0
            onScrubStateChanged(false)
        }
    }

    LaunchedEffect(isScrubbingBar, barScrubTick) {
        if (isScrubbingBar) {
            delay(SCRUB_AUTO_COMMIT_DELAY_MS)
            if (isScrubbingBar) {
                isScrubbingBar = false
                barStepCount = 0
                onScrubStateChanged(false)
                onSeekTo(barPreviewPosMs)
            }
        }
    }

    val effectivePosMs = if (isScrubbingBar) barPreviewPosMs else positionMs

    val progress = if (durationMs > 0L) {
        (effectivePosMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val actualProgress = if (durationMs > 0L) {
        (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    val buffered = if (durationMs > 0L) {
        (bufferedPositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(22.dp)
                .onSizeChanged { trackWidthPx = it.width.coerceAtLeast(1) }
                .pointerInput(durationMs) {
                    detectTapGestures { offset ->
                        if (durationMs > 0L && trackWidthPx > 0) {
                            val frac = (offset.x / trackWidthPx.toFloat()).coerceIn(0f, 1f)
                            if (isScrubbingBar) {
                                isScrubbingBar = false
                                barStepCount = 0
                                onScrubStateChanged(false)
                            }
                            onScrubActivity()
                            onSeekTo((durationMs * frac).toLong())
                        }
                    }
                }
                .onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown) {
                        val maxDur = durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE
                        when (event.key) {
                            Key.DirectionLeft, Key.DirectionRight -> {
                                val dir = if (event.key == Key.DirectionRight) 1 else -1
                                if (!isScrubbingBar) {
                                    barPreviewPosMs = positionMs
                                    barStepCount = 0
                                }
                                barStepCount += 1
                                val step = when {
                                    barStepCount <= 4 -> 15_000L
                                    barStepCount <= 12 -> 30_000L
                                    else -> 60_000L
                                }
                                barPreviewPosMs = (barPreviewPosMs + dir * step).coerceIn(0L, maxDur)
                                isScrubbingBar = true
                                barScrubTick += 1L
                                onScrubStateChanged(true)
                                onScrubActivity()
                                true
                            }
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter, Key.ButtonA -> {
                                if (event.nativeKeyEvent.repeatCount > 0) return@onKeyEvent true
                                if (isScrubbingBar) {
                                    isScrubbingBar = false
                                    barStepCount = 0
                                    onScrubStateChanged(false)
                                    onSeekTo(barPreviewPosMs)
                                } else {
                                    onTogglePlay()
                                }
                                true
                            }
                            else -> false
                        }
                    } else false
                }
                .focusable(interactionSource = interaction),
            contentAlignment = Alignment.CenterStart
        ) {
            // Single-pass Canvas track/buffered/actual/progress/thumb draw (0 child Box layout churn!)
            val trackBgColor = if (isFocused) Color(0x55FFFFFF) else Color(0x32FFFFFF)
            val activeColor = when {
                isScrubbingBar -> OneTvColors.AccentGold
                isFocused -> Color.White
                else -> OneTvColors.AccentGold
            }
            val thumbColor = if (isScrubbingBar) OneTvColors.AccentGold else Color.White
            val thumbRadiusDp = if (isFocused) 8.dp else 5.dp

            Canvas(modifier = Modifier.fillMaxSize()) {
                val h = barHeight.toPx()
                val cy = size.height / 2f
                val top = cy - h / 2f
                val corner = CornerRadius(h / 2f, h / 2f)

                // Background track
                drawRoundRect(
                    color = trackBgColor,
                    topLeft = Offset(0f, top),
                    size = Size(size.width, h),
                    cornerRadius = corner
                )
                // Buffered range ahead of current playback position (back-buffer is 0, so past frames are evicted)
                val bufferStart = actualProgress.coerceIn(0f, 1f)
                if (buffered > bufferStart) {
                    val startX = size.width * bufferStart
                    drawRoundRect(
                        color = Color(0x44FFFFFF),
                        topLeft = Offset(startX, top),
                        size = Size(size.width * (buffered - bufferStart), h),
                        cornerRadius = corner
                    )
                }
                // Actual playback position ghost while scrubbing
                if (isScrubbingBar && actualProgress > 0f) {
                    drawRoundRect(
                        color = Color(0x38FFFFFF),
                        topLeft = Offset(0f, top),
                        size = Size(size.width * actualProgress, h),
                        cornerRadius = corner
                    )
                }
                // Active progress fill
                if (progress > 0f) {
                    drawRoundRect(
                        color = activeColor,
                        topLeft = Offset(0f, top),
                        size = Size(size.width * progress, h),
                        cornerRadius = corner
                    )
                }
                // Thumb circle
                val r = thumbRadiusDp.toPx()
                val cx = (size.width * progress).coerceIn(r, (size.width - r).coerceAtLeast(r))
                drawCircle(color = thumbColor, radius = r, center = Offset(cx, cy))
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            val leftHint = when {
                isScrubbingBar -> "跳转至 ${formatDurationMs(effectivePosMs)}  (按确定键立即跳转 · 停顿 2 秒自动跳转 · 返回取消)"
                isFocused -> "${formatDurationMs(effectivePosMs)}  (左右键拖动进度 · 确定键暂停/继续)"
                else -> formatDurationMs(effectivePosMs)
            }
            Text(
                text = leftHint,
                color = when {
                    isScrubbingBar -> OneTvColors.AccentGold
                    isFocused -> Color.White
                    else -> OneTvColors.TextSecondary
                },
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                text = "-${formatDurationMs((durationMs - effectivePosMs).coerceAtLeast(0L))} / ${formatDurationMs(durationMs)}",
                color = OneTvColors.TextSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun DoviColorDrawerContent(
    viewModel: MainViewModel,
    firstFocusRequester: FocusRequester? = null
) {
    val settings by viewModel.settingsStore.settings.collectAsState()
    val activeStrategy by remember(viewModel) {
        viewModel.playerController.sessionBridge.telemetry
            .map { it.activeStrategy }
            .distinctUntilChanged()
    }.collectAsState(initial = DvPipelineStrategy.STANDARD_PASSTHROUGH)
    val isGpuPipeline = activeStrategy.requiresGlRenderer

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "杜比与画质模式",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "当前管线：${activeStrategy.title}",
                color = OneTvColors.AccentGold,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
        }

        val colorModeRowState = rememberLazyListState()
        LazyRow(
            state = colorModeRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(colorModeRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "color_label") {
                Text("色彩策略", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            itemsIndexed(UiPresets.CORE_DV_MODES, key = { _, pair -> pair.first.name }) { idx, (mode, label) ->
                val selected = settings.dvColorMode == mode ||
                    (mode == DvColorMode.AUTO_ADAPTIVE && settings.dvColorMode !in listOf(DvColorMode.FORCE_SDR_TONEMAP, DvColorMode.FORCE_BASE_HEVC))
                TvActionButton(
                    text = label,
                    focusRequester = if (idx == 0) firstFocusRequester else null,
                    compact = true,
                    isSelected = selected,
                    onClick = {
                        viewModel.updatePlayerSettings(restartIfNeeded = true) {
                            it.copy(dvColorMode = mode)
                        }
                    }
                )
            }
        }

        if (isGpuPipeline) {
            val expRowState = rememberLazyListState()
            LazyRow(
                state = expRowState,
                modifier = Modifier
                    .fillMaxWidth()
                    .tvHorizontalScrollEdgeFade(expRowState, fadeWidth = 16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "exp_label") {
                    Text(
                        text = "画面曝光 ${(settings.toneExposureGain * 100).roundToInt()}%",
                        color = OneTvColors.TextMuted,
                        fontSize = 12.sp
                    )
                }
                itemsIndexed(UiPresets.EXPOSURE_PRESETS, key = { _, p -> p.second }) { _, (value, label) ->
                    TvActionButton(
                        text = label,
                        compact = true,
                        isSelected = abs(settings.toneExposureGain - value) < 0.04f,
                        onClick = {
                            viewModel.updatePlayerSettings { it.copy(toneExposureGain = value) }
                        }
                    )
                }
                item(key = "exp_minus") {
                    TvActionButton("-5%", compact = true, onClick = {
                        viewModel.updatePlayerSettings {
                            it.copy(toneExposureGain = (it.toneExposureGain - 0.05f).coerceIn(0.75f, 1.45f))
                        }
                    })
                }
                item(key = "exp_plus") {
                    TvActionButton("+5%", compact = true, onClick = {
                        viewModel.updatePlayerSettings {
                            it.copy(toneExposureGain = (it.toneExposureGain + 0.05f).coerceIn(0.75f, 1.45f))
                        }
                    })
                }
            }

            val casRowState = rememberLazyListState()
            LazyRow(
                state = casRowState,
                modifier = Modifier
                    .fillMaxWidth()
                    .tvHorizontalScrollEdgeFade(casRowState, fadeWidth = 16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "cas_label") {
                    Text("细节锐化 (CAS)", color = OneTvColors.TextMuted, fontSize = 12.sp)
                }
                itemsIndexed(DetailEnhancementLevel.entries, key = { _, lvl -> lvl.name }) { _, lvl ->
                    TvActionButton(
                        text = lvl.label,
                        compact = true,
                        isSelected = settings.detailEnhancement == lvl,
                        onClick = {
                            viewModel.updatePlayerSettings { it.copy(detailEnhancement = lvl) }
                        }
                    )
                }
            }
        } else {
            Text(
                text = "当前为电视原生硬件直通输出，色域与高光由电视原厂引擎自动校准；GPU 采样与 BT.2390 曲线已全自动接管。",
                color = OneTvColors.TextMuted,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun AudioDrawerContent(
    viewModel: MainViewModel,
    firstFocusRequester: FocusRequester? = null
) {
    val controller = viewModel.playerController
    val uiState by controller.uiState.collectAsState()
    val settings by viewModel.settingsStore.settings.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("音轨、输出与音画同步", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (uiState.audioTracks.isEmpty()) {
            Text("当前片源仅包含默认音轨", color = OneTvColors.TextMuted, fontSize = 13.sp)
        } else {
            val audioTrackRowState = rememberLazyListState()
            LazyRow(
                state = audioTrackRowState,
                modifier = Modifier
                    .fillMaxWidth()
                    .tvHorizontalScrollEdgeFade(audioTrackRowState, fadeWidth = 16.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                itemsIndexed(
                    items = uiState.audioTracks,
                    key = { _, it -> "${it.groupIndex}_${it.trackIndex}_${it.id}" }
                ) { idx, track ->
                    TvActionButton(
                        text = track.label,
                        focusRequester = if (idx == 0) firstFocusRequester else null,
                        compact = true,
                        isSelected = track.isSelected,
                        onClick = { controller.selectAudioTrack(track) }
                    )
                }
            }
        }

        val audioOutRowState = rememberLazyListState()
        LazyRow(
            state = audioOutRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(audioOutRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "audio_out_label") {
                Text("输出模式", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            itemsIndexed(UiPresets.CORE_AUDIO_MODES, key = { _, m -> m.name }) { idx, mode ->
                val selected = settings.audioOutputMode == mode ||
                    (mode == AudioPassthroughMode.AUTO_HDMI && settings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
                TvActionButton(
                    text = mode.label,
                    focusRequester = if (uiState.audioTracks.isEmpty() && idx == 0) firstFocusRequester else null,
                    compact = true,
                    isSelected = selected,
                    onClick = {
                        viewModel.updatePlayerSettings(restartIfNeeded = true) {
                            it.copy(audioOutputMode = mode)
                        }
                    }
                )
            }
        }

        val audioSyncRowState = rememberLazyListState()
        LazyRow(
            state = audioSyncRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(audioSyncRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "sync_label") {
                val delaySign = if (settings.audioDelayMs > 0) "+" else ""
                Text("音画同步 ${delaySign}${settings.audioDelayMs}ms", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            item(key = "sync_minus") {
                TvActionButton("提前50ms", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(audioDelayMs = (it.audioDelayMs - 50).coerceIn(-500, 500))
                    }
                })
            }
            item(key = "sync_reset") {
                TvActionButton("重置", compact = true, isSelected = settings.audioDelayMs == 0, onClick = {
                    viewModel.updatePlayerSettings { it.copy(audioDelayMs = 0) }
                })
            }
            item(key = "sync_plus") {
                TvActionButton("延后50ms", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(audioDelayMs = (it.audioDelayMs + 50).coerceIn(-500, 500))
                    }
                })
            }
            item(key = "boost_label") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(8.dp))
                    Text("人声增强", color = OneTvColors.TextMuted, fontSize = 12.sp)
                }
            }
            itemsIndexed(UiPresets.AUDIO_BOOST_PRESETS, key = { _, p -> p.first }) { _, (pct, label) ->
                TvActionButton(
                    text = label,
                    compact = true,
                    isSelected = abs(settings.audioBoostPercent - pct) <= 20,
                    onClick = {
                        viewModel.updatePlayerSettings { it.copy(audioBoostPercent = pct) }
                    }
                )
            }
        }
    }
}

@Composable
private fun SubtitleDrawerContent(
    viewModel: MainViewModel,
    firstFocusRequester: FocusRequester? = null
) {
    val controller = viewModel.playerController
    val uiState by controller.uiState.collectAsState()
    val settings by viewModel.settingsStore.settings.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("字幕选择与同步调节", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        TvActionButton("扫码空投字幕", compact = true, onClick = { viewModel.setQrModalVisible(true) })
        val subTrackRowState = rememberLazyListState()
        LazyRow(
            state = subTrackRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(subTrackRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "sub_off") {
                TvActionButton(
                    text = "关闭字幕",
                    focusRequester = if (uiState.subtitleTracks.isEmpty()) firstFocusRequester else null,
                    compact = true,
                    isSelected = uiState.subtitlesDisabled,
                    onClick = { controller.selectSubtitleTrack(null) }
                )
            }
            itemsIndexed(
                items = uiState.subtitleTracks,
                key = { _, it -> "${it.groupIndex}_${it.trackIndex}_${it.id}" }
            ) { idx, sub ->
                TvActionButton(
                    text = sub.label,
                    focusRequester = if (idx == 0) firstFocusRequester else null,
                    compact = true,
                    isSelected = sub.isSelected && !uiState.subtitlesDisabled,
                    onClick = { controller.selectSubtitleTrack(sub) }
                )
            }
        }

        val subStyleRowState = rememberLazyListState()
        LazyRow(
            state = subStyleRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(subStyleRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "sub_size_label") {
                Text("字号 ${settings.subtitleSizeSp.toInt()}", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            item(key = "sub_size_dec") {
                TvActionButton("A-", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(subtitleSizeSp = (it.subtitleSizeSp - 2f).coerceAtLeast(18f))
                    }
                })
            }
            item(key = "sub_size_inc") {
                TvActionButton("A+", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(subtitleSizeSp = (it.subtitleSizeSp + 2f).coerceAtMost(44f))
                    }
                })
            }
            item(key = "sub_pos_label") {
                Text("高度", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            item(key = "sub_pos_down") {
                TvActionButton("下移", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(subtitleBottomMarginPercent = (it.subtitleBottomMarginPercent - 2).coerceAtLeast(2))
                    }
                })
            }
            item(key = "sub_pos_up") {
                TvActionButton("上移", compact = true, onClick = {
                    viewModel.updatePlayerSettings {
                        it.copy(subtitleBottomMarginPercent = (it.subtitleBottomMarginPercent + 2).coerceAtMost(24))
                    }
                })
            }
            itemsIndexed(UiPresets.SUBTITLE_COLOR_PRESETS, key = { _, p -> p.first }) { _, (hex, label) ->
                TvActionButton(
                    text = label,
                    compact = true,
                    isSelected = settings.subtitleColorHex == hex,
                    onClick = {
                        viewModel.updatePlayerSettings { it.copy(subtitleColorHex = hex) }
                    }
                )
            }
            item(key = "sub_off_label") {
                val subSecStr = String.format("%+.1fs", uiState.subtitleOffsetMs / 1000.0)
                Text("偏移 $subSecStr", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            item(key = "sub_off_dec") {
                TvActionButton("-0.5s", compact = true, onClick = { controller.adjustSubtitleOffset(-500L) })
            }
            item(key = "sub_off_zero") {
                TvActionButton("归零", compact = true, isSelected = uiState.subtitleOffsetMs == 0L, onClick = {
                    controller.resetSubtitleOffset()
                })
            }
            item(key = "sub_off_inc") {
                TvActionButton("+0.5s", compact = true, onClick = { controller.adjustSubtitleOffset(500L) })
            }
        }
    }
}

@Composable
private fun SpeedAndAspectDrawerContent(
    viewModel: MainViewModel,
    firstFocusRequester: FocusRequester? = null
) {
    val controller = viewModel.playerController
    val uiState by controller.uiState.collectAsState()
    val settings by viewModel.settingsStore.settings.collectAsState()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val speedRowState = rememberLazyListState()
        LazyRow(
            state = speedRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(speedRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "spd_label") {
                Text("倍速", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            itemsIndexed(UiPresets.PLAYBACK_SPEED_PRESETS, key = { _, s -> s }) { idx, spd ->
                TvActionButton(
                    text = "${spd}x",
                    focusRequester = if (idx == 1) firstFocusRequester else null,
                    compact = true,
                    isSelected = uiState.playbackSpeed == spd,
                    onClick = { controller.setPlaybackSpeed(spd) }
                )
            }
        }

        val arRowState = rememberLazyListState()
        LazyRow(
            state = arRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(arRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "ar_label") {
                Text("比例", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            itemsIndexed(VideoAspectMode.entries, key = { _, m -> m.name }) { _, mode ->
                TvActionButton(
                    text = mode.label,
                    compact = true,
                    isSelected = uiState.aspectMode == mode,
                    onClick = { controller.setAspectMode(mode) }
                )
            }
        }

        val afrRowState = rememberLazyListState()
        LazyRow(
            state = afrRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(afrRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item(key = "afr_label") {
                Text("刷新率匹配", color = OneTvColors.TextMuted, fontSize = 12.sp)
            }
            itemsIndexed(AutoFrameRateMode.entries, key = { _, m -> m.name }) { _, mode ->
                TvActionButton(
                    text = mode.label,
                    compact = true,
                    isSelected = settings.autoFrameRateMode == mode,
                    onClick = {
                        viewModel.updatePlayerSettings { it.copy(autoFrameRateMode = mode) }
                    }
                )
            }
        }
    }
}

@Composable
private fun ChaptersDrawerContent(
    route: ScreenRoute.Player,
    firstFocusRequester: FocusRequester? = null,
    onJumpToMs: (Long) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("章节快速跳转", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        val chapterRowState = rememberLazyListState()
        LazyRow(
            state = chapterRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(chapterRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(
                items = route.item.chapters,
                key = { idx, ch -> "${idx}_${ch.startPositionMs}" }
            ) { idx, ch ->
                val chTitle = ch.name.ifBlank { "章节 ${idx + 1}" }
                TvActionButton(
                    text = "$chTitle · ${formatDurationMs(ch.startPositionMs)}",
                    focusRequester = if (idx == 0) firstFocusRequester else null,
                    compact = true,
                    onClick = { onJumpToMs(ch.startPositionMs) }
                )
            }
        }
    }
}

@Composable
private fun VersionsDrawerContent(
    viewModel: MainViewModel,
    route: ScreenRoute.Player,
    firstFocusRequester: FocusRequester? = null,
    onSelected: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("切换片源版本", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        val versionRowState = rememberLazyListState()
        LazyRow(
            state = versionRowState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(versionRowState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(
                items = route.item.mediaSources,
                key = { idx, src -> "${idx}_${src.id}" }
            ) { idx, src ->
                val mbpsTag = (src.bitrateBps.takeIf { it > 0L } ?: src.videoSpec.bitrateBps)
                    .takeIf { it > 0L }
                    ?.let { String.format("%.1f Mbps", it / 1_000_000.0) }
                    .orEmpty()
                val badge = listOf(src.videoSpec.resolutionBadge, src.videoSpec.dynamicRange.badge, mbpsTag)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                val label = if (badge.isNotBlank()) "${src.name} ($badge)" else src.name
                TvActionButton(
                    text = label,
                    focusRequester = if (idx == 0) firstFocusRequester else null,
                    compact = true,
                    isSelected = src.id == route.selectedSource.id,
                    onClick = {
                        onSelected()
                        viewModel.switchPlaybackSourceVersion(idx)
                    }
                )
            }
        }
    }
}

@Composable
private fun EpisodesDrawerContent(
    viewModel: MainViewModel,
    route: ScreenRoute.Player,
    firstFocusRequester: FocusRequester? = null,
    onSelected: () -> Unit
) {
    val settings by viewModel.settingsStore.settings.collectAsState()
    val listState = rememberLazyListState()
    val focusIdx = route.currentEpisodeIndex.coerceIn(0, (route.episodePlaylist.size - 1).coerceAtLeast(0))
    val hasMultipleSeasons = remember(route.episodePlaylist) {
        route.episodePlaylist.mapNotNull { it.parentIndexNumber }.distinct().size > 1
    }

    LaunchedEffect(route.item.id, route.episodePlaylist.size) {
        if (focusIdx > 0) {
            runCatching { listState.scrollToItem((focusIdx - 1).coerceAtLeast(0)) }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "快速选集 (${focusIdx + 1}/${route.episodePlaylist.size})",
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            TvActionButton(
                text = if (settings.autoPlayNextEpisode) "播完自动下一集：开" else "播完自动下一集：关",
                compact = true,
                isSelected = settings.autoPlayNextEpisode,
                onClick = {
                    viewModel.updatePlayerSettings { it.copy(autoPlayNextEpisode = !it.autoPlayNextEpisode) }
                }
            )
        }
        LazyRow(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .tvHorizontalScrollEdgeFade(listState, fadeWidth = 16.dp),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            itemsIndexed(route.episodePlaylist, key = { _, it -> it.id }) { idx, ep ->
                val epLabel = when {
                    hasMultipleSeasons && ep.parentIndexNumber != null && ep.indexNumber != null ->
                        "S${ep.parentIndexNumber}E${ep.indexNumber} · ${ep.title}"
                    ep.indexNumber != null ->
                        "第${ep.indexNumber}集 · ${ep.title}"
                    else -> ep.title
                }
                TvActionButton(
                    text = epLabel,
                    focusRequester = if (idx == focusIdx) firstFocusRequester else null,
                    compact = true,
                    isSelected = ep.id == route.item.id,
                    onClick = {
                        onSelected()
                        viewModel.selectEpisodeFromPlayer(ep)
                    }
                )
            }
        }
    }
}

@Composable
private fun PlayerSubtitleOverlay(
    controller: AdaptivePlayerController,
    subtitleSizeSp: Float,
    bottomMarginPercent: Int,
    bgOpacity: Float,
    colorHex: Long,
    isNativeHdrOutput: Boolean,
    modifier: Modifier = Modifier
) {
    val activeCues by controller.activeCues.collectAsState()
    if (activeCues.isEmpty()) return

    val bottomFraction = (bottomMarginPercent / 100f).coerceIn(0.02f, 0.30f)
    // Automatic eye-comfort HDR/DoVi subtitle dimming: prevents pure-white text & Blu-ray PGS bitmaps
    // from blasting at peak HDR luminance on OLED & high-nit Mini-LED TVs in dark rooms.
    val effectiveTextColor = remember(colorHex, isNativeHdrOutput) {
        val base = Color(colorHex)
        if (isNativeHdrOutput) {
            Color(
                red = base.red * 0.74f,
                green = base.green * 0.74f,
                blue = base.blue * 0.74f,
                alpha = base.alpha
            )
        } else base
    }
    val hdrBitmapFilter = remember(isNativeHdrOutput) {
        if (isNativeHdrOutput) {
            ColorFilter.colorMatrix(ColorMatrix().apply { setToScale(0.70f, 0.70f, 0.70f, 1.0f) })
        } else null
    }
    val subTextStyle = remember(subtitleSizeSp, effectiveTextColor) {
        TextStyle(
            color = effectiveTextColor,
            fontSize = subtitleSizeSp.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            shadow = Shadow(
                color = Color(0xEE000000),
                offset = Offset(0f, 2f),
                blurRadius = 6f
            )
        )
    }

    val bitmapCues = activeCues.filter { it.bitmap != null }
    val textCues = activeCues.filter { it.bitmap == null && !it.text?.toString()?.trim().isNullOrEmpty() }

    BoxWithConstraints(modifier = modifier) {
        val containerW = maxWidth
        val containerH = maxHeight

        // 1. Accurate authored positioning for PGS / VobSub graphic subtitles (top notes stay top, dialogue stays bottom)
        bitmapCues.forEach { cue ->
            val bmp = cue.bitmap ?: return@forEach
            val imgBmp = remember(bmp) { bmp.asImageBitmap() }
            val hasCoords = cue.position != Cue.DIMEN_UNSET &&
                cue.line != Cue.DIMEN_UNSET &&
                cue.size != Cue.DIMEN_UNSET &&
                cue.size > 0f
            if (hasCoords) {
                val widthDp = containerW * cue.size.coerceIn(0.05f, 1.0f)
                val heightDp = if (cue.bitmapHeight != Cue.DIMEN_UNSET && cue.bitmapHeight > 0f) {
                    containerH * cue.bitmapHeight.coerceIn(0.02f, 1.0f)
                } else {
                    widthDp * (bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat())
                }
                val rawX = containerW * cue.position.coerceIn(0f, 1f)
                val anchoredX = when (cue.positionAnchor) {
                    Cue.ANCHOR_TYPE_MIDDLE -> rawX - widthDp / 2f
                    Cue.ANCHOR_TYPE_END -> rawX - widthDp
                    else -> rawX
                }
                val rawY = containerH * cue.line.coerceIn(0f, 1f)
                val anchoredY = when (cue.lineAnchor) {
                    Cue.ANCHOR_TYPE_MIDDLE -> rawY - heightDp / 2f
                    Cue.ANCHOR_TYPE_END -> rawY - heightDp
                    else -> rawY
                }
                val clampedX = anchoredX.coerceIn(0.dp, (containerW - widthDp).coerceAtLeast(0.dp))
                val clampedY = anchoredY.coerceIn(0.dp, (containerH - heightDp).coerceAtLeast(0.dp))
                Image(
                    bitmap = imgBmp,
                    contentDescription = null,
                    colorFilter = hdrBitmapFilter,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .offset(x = clampedX, y = clampedY)
                        .width(widthDp)
                        .height(heightDp)
                )
            } else {
                Image(
                    bitmap = imgBmp,
                    contentDescription = null,
                    colorFilter = hdrBitmapFilter,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = containerH * bottomFraction)
                        .fillMaxWidth(0.65f)
                )
            }
        }

        // 2. Crisp bottom-centered text subtitles (SRT / ASS / VTT / TTML)
        if (textCues.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(0.86f)
                    .padding(bottom = containerH * bottomFraction),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                textCues.forEach { cue ->
                    val txt = cue.text?.toString()?.trim().orEmpty()
                    if (txt.isNotEmpty()) {
                        val bgAlpha = bgOpacity.coerceIn(0f, 0.85f)
                        Box(
                            modifier = if (bgAlpha > 0.02f) {
                                Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color.Black.copy(alpha = bgAlpha))
                                    .padding(horizontal = 16.dp, vertical = 5.dp)
                            } else {
                                Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
                            }
                        ) {
                            Text(text = txt, style = subTextStyle)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerBufferingOverlay(
    controller: AdaptivePlayerController,
    modifier: Modifier = Modifier
) {
    val speedBytes by controller.networkSpeedBytesPerSec.collectAsState()
    val speedStr = formatNetworkSpeed(speedBytes)
    val timings by controller.timings.collectAsState()
    val startup by controller.startupMs.collectAsState()
    val timeline by controller.timelineState.collectAsState()
    val buffered = (timeline.bufferedPositionMs - timeline.positionMs).coerceAtLeast(0) / 1000
    var elapsed by remember(controller.prepareStartedMs) { mutableLongStateOf(0L) }
    LaunchedEffect(controller.prepareStartedMs) {
        val since = android.os.SystemClock.elapsedRealtime()
        while (true) {
            delay(1000L)
            elapsed = (android.os.SystemClock.elapsedRealtime() - since) / 1000
        }
    }
    val stage = when {
        startup != null -> "正在缓冲"
        timings.decoder != null -> "等待首帧"
        timings.firstRead != null -> "准备解码"
        timings.headers != null -> "等待媒体数据"
        else -> "正在打开媒体"
    }
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xCC09090B))
            .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 24.dp, vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        CircularProgressIndicator(color = Color.White, modifier = Modifier.size(34.dp), strokeWidth = 3.dp)
        Text(
            text = "$stage · 已等 $elapsed 秒 · 已缓冲 $buffered 秒" + if (speedStr.isEmpty()) "" else " · $speedStr",
            color = Color(0xFFE4E4E7),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun PlayerNextEpisodeCountdownOverlay(
    controller: AdaptivePlayerController,
    nextEpisode: MediaItemModel,
    onVisibleChanged: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    // Map timeline to countdown integer ONLY in final 12.5s -> ZERO recompositions for 99.5% of episode!
    val countdownSec by remember(controller, nextEpisode.id) {
        controller.timelineState
            .map { tl ->
                val rem = controller.nextEpisodeAt(tl.durationMs) - tl.positionMs
                if (tl.durationMs > 90_000L && rem in 1_000L..12_500L) {
                    ((rem + 500L) / 1000L).toInt().coerceAtLeast(1)
                } else {
                    null
                }
            }
            .distinctUntilChanged()
    }.collectAsState(initial = null)
    val shouldShow = countdownSec != null

    DisposableEffect(shouldShow) {
        onVisibleChanged(shouldShow)
        onDispose { onVisibleChanged(false) }
    }

    AnimatedVisibility(
        visible = shouldShow,
        enter = fadeIn() + slideInVertically { it / 3 },
        exit = fadeOut(),
        modifier = modifier
    ) {
        val remainSec = countdownSec ?: 1
        val epTag = formatEpisodeCode(nextEpisode).ifBlank { "下一集" }
        Column(
            modifier = Modifier
                .width(330.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xEB121216))
                .border(1.5.dp, OneTvColors.AccentGold.copy(alpha = 0.85f), RoundedCornerShape(16.dp))
                .padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "即将自动播放下一集",
                    color = OneTvColors.AccentGold,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = "${remainSec}s",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            }
            Text(
                text = "$epTag · ${nextEpisode.title}",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1
            )
            Text(
                text = "按上键立即播放  ·  按返回键取消连播",
                color = OneTvColors.TextSecondary,
                fontSize = 11.sp
            )
        }
    }
}

@Composable
private fun PlayerDiagnosticsOverlay(
    route: ScreenRoute.Player,
    detailed: Boolean,
    controller: AdaptivePlayerController,
    uiState: PlaybackUiState,
    toneExposureGain: Float,
    useGlRenderer: Boolean
) {
    val telemetry by controller.sessionBridge.telemetry.collectAsState()
    val netBytes by controller.networkSpeedBytesPerSec.collectAsState()
    val droppedFrames by controller.droppedFrames.collectAsState()
    val startupMs by controller.startupMs.collectAsState()
    val rebuffers by controller.rebuffers.collectAsState()
    val netSpeed = formatNetworkSpeed(netBytes)
    Column(
        modifier = Modifier
            .width(if (detailed) 480.dp else 360.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xE8101014))
            .border(1.dp, OneTvColors.GlassBorder, RoundedCornerShape(14.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = "播放诊断信息",
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold
        )
        val start = controller.prepareStartedMs
        val total = startupMs?.takeIf { route.requestStartedMs in 1L..start }?.let { start + it - route.requestStartedMs }
        val firstFrame = total?.let { "$it ms" } ?: "等待首帧"
        val fps = uiState.frameRate.takeIf { it > 0f } ?: controller.sessionBridge.mediaHintFrameRate
        if (!detailed) {
            DiagLine("视频", "${uiState.videoWidth} × ${uiState.videoHeight} · %.2f fps".format(java.util.Locale.ROOT, fps))
            DiagLine("画质", telemetry.activeStrategy.title)
            DiagLine("解码器", telemetry.decoderName.ifBlank { "正在准备" })
            DiagLine("网速 / 丢帧", "${netSpeed.ifEmpty { "—" }} · $droppedFrames 帧")
            DiagLine("启动 / 缓冲", "$firstFrame · $rebuffers 次")
            return@Column
        }
        DiagLine("取源 / 解析", "${route.lookupMs} ms · ${route.resolveMs} ms")
        DiagLine("请求到首帧", firstFrame)
        val metrics by controller.timings.collectAsState()
        val timeline by controller.timelineState.collectAsState()
        val buffer = (timeline.bufferedPositionMs - timeline.positionMs).coerceAtLeast(0L) / 1000L
        fun ms(value: Long?) = value?.let { "$it ms" } ?: "—"
        val connect = if (metrics.reused) "复用" else ms(metrics.connect)
        DiagLine("DNS / 建连", "${ms(metrics.dns)} · $connect")
        DiagLine("响应头 / 首次读取", "${ms(metrics.headers)} · ${ms(metrics.firstRead)}")
        DiagLine("解码初始化 / 缓冲", "${ms(metrics.decoder)} · $buffer 秒 · 重连 ${metrics.retries} 次")
        DiagLine("色彩管线", "${telemetry.activeStrategy.title} (曝光 ${(toneExposureGain * 100).roundToInt()}%)")
        DiagLine(
            "片源动态范围",
            "${telemetry.streamDetectedRange.badge} (Profile=${telemetry.detectedDvProfile ?: "-"}, Compat=${telemetry.detectedDvCompatId ?: "-"})"
        )
        DiagLine("码流重映射", "${telemetry.videoMimeIn} → ${telemetry.videoMimeOut}")
        DiagLine("视频解码器", telemetry.decoderName.ifBlank { "正在初始化" })
        DiagLine("音频解码器", telemetry.audioDecoderName.ifBlank { "PCM / 直通" })
        if (telemetry.audioOutputSummary.isNotBlank()) {
            DiagLine("音频输出", telemetry.audioOutputSummary)
        }
        DiagLine(
            "渲染输出",
            if (useGlRenderer) {
                val casTag = telemetry.glCasActiveTag.ifBlank {
                    controller.sessionBridge.playerSettings.detailEnhancement.label
                }
                val samplerTag = if (telemetry.glExtYuvTargetActive) "EXT_YUV" else "OES逆矩阵(画质降级)"
                val lutTag = if (telemetry.glLutFormatTag == "8bit") "8bit(降级)" else telemetry.glLutFormatTag
                "GLES30 65×33 3D-LUT ($lutTag · $samplerTag · CAS=$casTag)"
            } else {
                "Hardware Overlay (SurfaceView 直通)"
            }
        )
        DiagLine(
            "原生加速引擎",
            if (telemetry.rustNativeCoreActive) "Rust Native (SIMD / RPU / FIR / 拼音)" else "Kotlin 引擎"
        )
        if (telemetry.parsedRpuFrames > 0L) {
            DiagLine(
                "RPU 动态元数据",
                "${telemetry.parsedRpuFrames} 帧 | L1 Max=${telemetry.currentSceneMaxNits.toInt()} · Avg=${telemetry.currentSceneAvgNits.toInt()} nits"
            )
        } else if (telemetry.hdr10DynamicPeakActive && telemetry.currentSceneMaxNits > 0f) {
            val cllSuffix = if (telemetry.hdr10MaxCllNits > 0f) " | MaxCLL=${telemetry.hdr10MaxCllNits.toInt()}" else ""
            DiagLine(
                "HDR10 动态峰值",
                "GPU P99.5=${telemetry.currentSceneMaxNits.toInt()} · APL=${telemetry.currentSceneAvgNits.toInt()} nits$cllSuffix"
            )
        } else if (telemetry.hdr10MaxCllNits > 0f || telemetry.hdr10MasteringMaxNits > 0f) {
            val cllStr = if (telemetry.hdr10MaxCllNits > 0f) "${telemetry.hdr10MaxCllNits.toInt()}" else "-"
            val fallStr = if (telemetry.hdr10MaxFallNits > 0f) "${telemetry.hdr10MaxFallNits.toInt()}" else "-"
            val mdcvStr = if (telemetry.hdr10MasteringMaxNits > 0f) "${telemetry.hdr10MasteringMaxNits.toInt()}" else "-"
            DiagLine(
                "HDR10 静态元数据",
                "MaxCLL $cllStr · MaxFALL $fallStr · MDCV $mdcvStr nits"
            )
        } else {
            DiagLine(
                "动态/静态元数据",
                "无 RPU/SEI 元数据（默认 850 nits 曲线）"
            )
        }
        val mbps = if (uiState.videoBitrateBps > 0) {
            String.format("%.1f Mbps", uiState.videoBitrateBps / 1_000_000.0)
        } else "自适应"
        val speedSuffix = if (netSpeed.isNotEmpty()) " | 网速 $netSpeed" else ""
        val effectiveFps = uiState.frameRate.takeIf { it > 0f } ?: controller.sessionBridge.mediaHintFrameRate
        DiagLine(
            "视频流统计",
            "${uiState.videoWidth}x${uiState.videoHeight} @ ${String.format("%.2f", effectiveFps)}fps | $mbps | 丢帧 $droppedFrames$speedSuffix"
        )
        if (telemetry.displayRefreshRateHz > 0f) {
            DiagLine(
                "屏幕刷新率",
                DisplayRefreshRateMatcher.formatHudSummary(
                    videoFps = effectiveFps,
                    displayHz = telemetry.displayRefreshRateHz,
                    sameResModeCount = telemetry.displaySameResModeCount,
                    afrMode = controller.sessionBridge.playerSettings.autoFrameRateMode
                )
            )
        }
        DiagLine("首帧 / 播放中缓冲", "${startupMs?.let { "${it} ms" } ?: "等待首帧"} · $rebuffers 次")
    }
}

@Composable
private fun DiagLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            color = OneTvColors.TextSecondary,
            fontSize = 12.sp,
            modifier = Modifier.width(108.dp)
        )
        Text(
            text = value,
            color = Color(0xFFE4E4E7),
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End
        )
    }
}
