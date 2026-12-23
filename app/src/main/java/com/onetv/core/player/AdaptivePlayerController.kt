@file:androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])

package com.onetv.core.player

import android.app.ActivityManager
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import androidx.media3.exoplayer.video.VideoRendererEventListener
import androidx.media3.session.MediaSession
import androidx.compose.runtime.Immutable
import com.onetv.BuildConfig
import com.onetv.OneTvApp
import com.onetv.core.player.dv.DeviceCapabilitiesDetector
import com.onetv.core.player.dv.DoviAdaptiveExtractorsFactory
import com.onetv.core.player.dv.DoviSessionBridge
import com.onetv.core.player.dv.HardwareCapabilities
import com.onetv.model.AudioPassthroughMode
import com.onetv.model.AutoFrameRateMode
import com.onetv.model.ChapterMarker
import com.onetv.model.DvColorMode
import com.onetv.model.DynamicRangeType
import com.onetv.model.ExternalSubtitleStream
import com.onetv.model.PlayerSettings
import com.onetv.model.VideoAspectMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ln

@Immutable
data class TrackChoice(
    val groupIndex: Int,
    val trackIndex: Int,
    val id: String,
    val label: String,
    val language: String,
    val codec: String,
    val isSelected: Boolean
)

@Immutable
data class PlaybackTimelineState(
    val positionMs: Long = 0L,
    val bufferedPositionMs: Long = 0L,
    val durationMs: Long = 0L
)

@Immutable
data class PlaybackUiState(
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val frameRate: Float = 0f,
    val videoBitrateBps: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val isTempBoost2x: Boolean = false,
    val aspectMode: VideoAspectMode = VideoAspectMode.FIT,
    val subtitleOffsetMs: Long = 0L,
    val audioTracks: List<TrackChoice> = emptyList(),
    val subtitleTracks: List<TrackChoice> = emptyList(),
    val subtitlesDisabled: Boolean = false,
    val activeIntroPromptEndMs: Long? = null,
    val errorMessage: String? = null
)

class AdaptivePlayerController(
    private val context: Context,
    initialSettings: PlayerSettings
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val capsLock = Any()

    @Volatile
    private var hardwareCapsInitialized: Boolean = false

    @Volatile
    var hardwareCaps: HardwareCapabilities = HardwareCapabilities(deviceModelTag = "${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
        private set

    private val _hardwareCapsFlow = MutableStateFlow(hardwareCaps)
    val hardwareCapsFlow: StateFlow<HardwareCapabilities> = _hardwareCapsFlow.asStateFlow()

    val sessionBridge = DoviSessionBridge(hardwareCaps, initialSettings)

    private fun ensureHardwareCapsLoadedSync() {
        if (hardwareCapsInitialized) return
        synchronized(capsLock) {
            if (hardwareCapsInitialized) return
            runCatching {
                val detected = DeviceCapabilitiesDetector.detect(context)
                hardwareCaps = detected
                sessionBridge.hardwareCaps = detected
                _hardwareCapsFlow.value = detected
                hardwareCapsInitialized = true
            }
        }
    }

    fun currentHardwareCaps(): HardwareCapabilities {
        ensureHardwareCapsLoadedSync()
        return hardwareCaps
    }

    fun refreshDisplayCapabilitiesAsync() {
        scope.launch(Dispatchers.IO) {
            refreshDisplayCapabilities()
        }
    }

    fun refreshDisplayCapabilities() {
        synchronized(capsLock) {
            runCatching {
                val updated = if (!hardwareCapsInitialized) {
                    DeviceCapabilitiesDetector.detect(context)
                } else {
                    DeviceCapabilitiesDetector.refreshDisplayAndAudioCaps(context, hardwareCaps)
                }
                hardwareCaps = updated
                sessionBridge.hardwareCaps = updated
                _hardwareCapsFlow.value = updated
                hardwareCapsInitialized = true
            }
        }
    }

    // Share OneTvApp's unified OkHttp ConnectionPool (no leaked OkHttpClient thread pools!)
    private val httpClient: OkHttpClient = OneTvApp.sharedOkHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val windowBytesCounter = AtomicLong(0L)
    private val _timings = MutableStateFlow(StartupTimings())
    internal val timings = _timings.asStateFlow()
    @Volatile private var startupProbe: StartupProbe? = null
    private var pendingSeek = false
    private fun bandwidthTransferListener(probe: StartupProbe) = object : TransferListener {
        override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (isNetwork && bytesTransferred > 0) {
                probe.onRead()
                windowBytesCounter.addAndGet(bytesTransferred.toLong())
            }
        }
        override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
    }

    @Volatile
    private var currentRequestHeaders: Map<String, String> = emptyMap()

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _timelineState = MutableStateFlow(PlaybackTimelineState())
    val timelineState: StateFlow<PlaybackTimelineState> = _timelineState.asStateFlow()

    // Isolated high-frequency flows so 1s bandwidth ticks, dropped frames, and subtitle cues
    // NEVER recompose the full PlayerScreen or AndroidView!
    private val _networkSpeedBytesPerSec = MutableStateFlow(0L)
    val networkSpeedBytesPerSec: StateFlow<Long> = _networkSpeedBytesPerSec.asStateFlow()

    private val _droppedFrames = MutableStateFlow(0)
    val droppedFrames: StateFlow<Int> = _droppedFrames.asStateFlow()

    private val _activeCues = MutableStateFlow<List<Cue>>(emptyList())
    val activeCues: StateFlow<List<Cue>> = _activeCues.asStateFlow()

    @Volatile
    var autoNextCancelledForSession: Boolean = false

    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    @Volatile
    private var activeVideoSurface: Surface? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var lastAppliedBoostSessionId: Int = C.AUDIO_SESSION_ID_UNSET
    private var lastAppliedBoostPercent: Int = 100
    private var suspendedForBackground: Boolean = false
    private var backgroundResumePositionMs: Long = 0L
    private var pendingInitialSyncSeekMs: Long? = null
    private var precomputedIntroStartMs: Long = -1L
    private var precomputedIntroEndMs: Long = -1L
    private val sessionWork = PlaybackSessionWork(scope)
    var prepareStartedMs = 0L
        private set
    private val _startupMs = MutableStateFlow<Long?>(null)
    val startupMs = _startupMs.asStateFlow()
    private val _rebuffers = MutableStateFlow(0)
    val rebuffers = _rebuffers.asStateFlow()
    @Volatile
    private var framePtsCallback: ((Long, Long) -> Unit)? = null

    @Volatile
    private var userSavedSettings: PlayerSettings = initialSettings
    @Volatile
    private var audioDelayUs: Long = initialSettings.audioDelayMs.toLong() * 1000L
    @Volatile
    private var subtitleOffsetUs: Long = 0L
    @Volatile
    private var isAudioPassthroughActive: Boolean = false
    @Volatile
    private var sessionDvModeOverride: DvColorMode? = null
    @Volatile
    private var sessionForceSoftwareVideo: Boolean = false
    @Volatile
    private var sessionForceStereoPcmForBt: Boolean = false
    private var videoFallbackCount: Int = 0
    private var networkRetryCount: Int = 0
    private var lastKnownPositionMs: Long = 0L

    private var currentChapters: List<ChapterMarker> = emptyList()
    private var customIntroSkipSec: Int = 0
    private var customOutroSkipSec: Int = 0
    private var autoSkippedIntroThisSession = false
    private var triggeredOutroNextThisSession = false
    var canAutoAdvance: (() -> Boolean)? = null
    var isScrubbing = false
    fun nextEpisodeAt(durationMs: Long) = PlaybackPolicy.nextAt(durationMs, customOutroSkipSec)
    var onEpisodeEndedOrOutroReached: (() -> Unit)? = null
    var onPeriodicProgressReport: ((positionMs: Long, durationMs: Long, isPaused: Boolean) -> Unit)? = null
    var onAutoRecoveryNotice: ((notice: String) -> Unit)? = null
    private var autoAudioFallbackTriggeredThisSession = false

    private val audioManager: AudioManager? = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            refreshDisplayCapabilitiesAsync()
            val btAdded = addedDevices.any { it.isSink && isBluetoothOutputDevice(it) }
            if (btAdded && !sessionForceStereoPcmForBt) {
                val mode = userSavedSettings.audioOutputMode
                if (mode == AudioPassthroughMode.AUTO_HDMI || mode == AudioPassthroughMode.FORCE_PASSTHROUGH) {
                    sessionForceStereoPcmForBt = true
                    if (currentStreamUrl.isNotBlank() && exoPlayer != null) {
                        restartCurrentMediaForRecovery("检测到蓝牙音频设备，已自动切换立体声 PCM 防静音")
                    }
                }
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            refreshDisplayCapabilitiesAsync()
            if (sessionForceStereoPcmForBt && !hasActiveBluetoothAudioSink()) {
                sessionForceStereoPcmForBt = false
                if (currentStreamUrl.isNotBlank() && exoPlayer != null) {
                    restartCurrentMediaForRecovery("已恢复电视音频输出")
                }
            }
        }
    }

    init {
        // The first onResume starts capability detection. Avoid a second scan during cold launch.
        runCatching {
            audioManager?.registerAudioDeviceCallback(audioDeviceCallback, mainHandler)
        }
        sessionForceStereoPcmForBt = hasActiveBluetoothAudioSink() &&
            (initialSettings.audioOutputMode == AudioPassthroughMode.AUTO_HDMI ||
                initialSettings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
    }

    private fun isBluetoothOutputDevice(dev: AudioDeviceInfo): Boolean {
        if (dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
            return true
        }
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && (
            dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
            )
    }

    private fun hasActiveBluetoothAudioSink(): Boolean = runCatching {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            ?.any { isBluetoothOutputDevice(it) } == true
    }.getOrDefault(false)

    private fun toExoFrameRateStrategy(mode: AutoFrameRateMode): Int {
        return when (mode) {
            AutoFrameRateMode.OFF -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            AutoFrameRateMode.SEAMLESS,
            AutoFrameRateMode.ALWAYS -> C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_ONLY_IF_SEAMLESS
        }
    }

    private fun resolveEffectiveSettings(base: PlayerSettings = userSavedSettings): PlayerSettings {
        val btSafeAudio = if (sessionForceStereoPcmForBt &&
            (base.audioOutputMode == AudioPassthroughMode.AUTO_HDMI ||
                base.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
        ) {
            AudioPassthroughMode.PCM_DECODE
        } else {
            base.audioOutputMode
        }
        return base.copy(
            dvColorMode = sessionDvModeOverride ?: base.dvColorMode,
            preferHardwareDecode = base.preferHardwareDecode && !sessionForceSoftwareVideo,
            audioOutputMode = if (autoAudioFallbackTriggeredThisSession) AudioPassthroughMode.PCM_DECODE else btSafeAudio
        )
    }

    private var currentStreamUrl: String = ""
    private var pipelineKey: PlaybackPipelineKey? = null
    private var subtitleFiles = java.util.concurrent.ConcurrentHashMap<ExternalSubtitleStream, Uri>()
    private var currentStartPositionMs: Long = 0L
    private var currentHintRange: DynamicRangeType = DynamicRangeType.SDR
    private var currentHintDvProfile: Int? = null
    private var currentHintFrameRate: Float = 0f
    private var currentExternalSubs: List<ExternalSubtitleStream> = emptyList()
    private val airdroppedSubUris = mutableListOf<MediaItem.SubtitleConfiguration>()
    private var prepareMediaJob: Job? = null

    private inline fun runOnMain(crossinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    fun setGlFramePtsListener(listener: ((Long, Long) -> Unit)?) {
        framePtsCallback = listener
    }

    fun attachSurface(surface: Surface?) {
        runOnMain {
            activeVideoSurface = surface
            runCatching {
                if (surface != null && surface.isValid) {
                    exoPlayer?.setVideoSurface(surface)
                } else if (surface == null) {
                    exoPlayer?.clearVideoSurface()
                }
            }
        }
    }

    fun clearSurface(surface: Surface?) {
        runOnMain {
            runCatching {
                if (surface != null) {
                    if (activeVideoSurface === surface) {
                        activeVideoSurface = null
                    }
                    exoPlayer?.clearVideoSurface(surface)
                } else if (activeVideoSurface == null) {
                    exoPlayer?.clearVideoSurface()
                }
            }
        }
    }

    private fun rebuildExoPlayerOnMain(settings: PlayerSettings) {
        pipelineKey = settings.pipelineKey()
        val resumePos = exoPlayer?.currentPosition?.takeIf { it > 0L }
            ?: lastKnownPositionMs.takeIf { it > 0L }
            ?: currentStartPositionMs
        runCatching { mediaSession?.release() }
        mediaSession = null
        val previous = exoPlayer
        exoPlayer = null
        previous?.release()
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        lastAppliedBoostSessionId = C.AUDIO_SESSION_ID_UNSET
        lastAppliedBoostPercent = 100
        isAudioPassthroughActive = false

        sessionBridge.playerSettings = settings
        audioDelayUs = settings.audioDelayMs.toLong() * 1000L

        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildVideoRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: MediaCodecSelector,
                enableDecoderFallback: Boolean,
                eventHandler: Handler,
                eventListener: VideoRendererEventListener,
                allowedVideoJoiningTimeMs: Long,
                out: java.util.ArrayList<Renderer>
            ) {
                // Multi-SoC TV box safe hardware video renderer (Amlogic / Rockchip / Allwinner / HiSilicon / Realtek / MediaTek / MStar):
                // 1. Enables PlaceholderSurface setOutputSurface workaround so GLSurfaceView <-> SurfaceView switches never stall
                // 2. Forces clean decoder re-initialization instead of buggy vendor OMX port flush reuse across episodes
                // 3. Applies real-time A/V sync offset (works uniformly for PCM, Bluetooth, AND TrueHD/Atmos/DTS-HD bitstream passthrough!)
                val tvSafeVideoRenderer = object : MediaCodecVideoRenderer(
                    context,
                    codecAdapterFactory,
                    mediaCodecSelector,
                    allowedVideoJoiningTimeMs,
                    enableDecoderFallback,
                    eventHandler,
                    eventListener,
                    MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY
                ) {
                    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
                        val shiftUs = audioDelayUs
                        val adjustedPos = if (shiftUs == 0L) positionUs else (positionUs + shiftUs).coerceAtLeast(0L)
                        super.render(adjustedPos, elapsedRealtimeUs)
                    }

                    override fun codecNeedsSetOutputSurfaceWorkaround(name: String): Boolean {
                        if (isVendorTvHardwareVideoCodec(name)) {
                            return true
                        }
                        return super.codecNeedsSetOutputSurfaceWorkaround(name)
                    }

                    override fun canReuseCodec(
                        codecInfo: MediaCodecInfo,
                        oldFormat: Format,
                        newFormat: Format
                    ): DecoderReuseEvaluation {
                        if (isVendorTvHardwareVideoCodec(codecInfo.name)) {
                            return DecoderReuseEvaluation(
                                codecInfo.name,
                                oldFormat,
                                newFormat,
                                DecoderReuseEvaluation.REUSE_RESULT_NO,
                                DecoderReuseEvaluation.DISCARD_REASON_WORKAROUND
                            )
                        }
                        return super.canReuseCodec(codecInfo, oldFormat, newFormat)
                    }
                }
                out.add(tvSafeVideoRenderer)
            }

            override fun buildTextRenderers(
                context: Context,
                output: TextOutput,
                outputLooper: Looper,
                extensionRendererMode: Int,
                out: java.util.ArrayList<Renderer>
            ) {
                val baseTextRenderers = java.util.ArrayList<Renderer>()
                super.buildTextRenderers(context, output, outputLooper, extensionRendererMode, baseTextRenderers)
                for (r in baseTextRenderers) {
                    out.add(TimeOffsetRenderer(r) { audioDelayUs - subtitleOffsetUs })
                }
            }

            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                // CRITICAL Media3 1.9.0 fix:
                // DefaultAudioSink.Builder(context) silently IGNORES setAudioCapabilities(...) and falls back
                // to AudioCapabilitiesReceiver(context), letting TV HDMI EDID hijack PCM mode into silent bitstream passthrough.
                // Using the no-arg Builder() strictly enforces our explicit AudioCapabilities!
                return when (settings.audioOutputMode) {
                    AudioPassthroughMode.PCM_DECODE -> {
                        val stereoPcmCaps = AudioCapabilities(
                            intArrayOf(AudioFormat.ENCODING_PCM_16BIT),
                            2
                        )
                        DefaultAudioSink.Builder()
                            .setAudioCapabilities(stereoPcmCaps)
                            .setAudioProcessors(arrayOf(SafeStereoDownmixAudioProcessor(preserveMultichannel = false)))
                            .setEnableFloatOutput(false)
                            .setEnableAudioTrackPlaybackParams(false)
                            .build()
                    }
                    AudioPassthroughMode.PCM_MULTICHANNEL -> {
                        val multiPcmCaps = AudioCapabilities(
                            intArrayOf(AudioFormat.ENCODING_PCM_16BIT),
                            8
                        )
                        DefaultAudioSink.Builder()
                            .setAudioCapabilities(multiPcmCaps)
                            .setAudioProcessors(arrayOf(SafeStereoDownmixAudioProcessor(preserveMultichannel = true)))
                            .setEnableFloatOutput(false)
                            .setEnableAudioTrackPlaybackParams(false)
                            .build()
                    }
                    AudioPassthroughMode.FORCE_PASSTHROUGH -> {
                        val encList = mutableListOf(
                            AudioFormat.ENCODING_PCM_16BIT,
                            AudioFormat.ENCODING_IEC61937,
                            AudioFormat.ENCODING_AC3,
                            AudioFormat.ENCODING_E_AC3,
                            AudioFormat.ENCODING_E_AC3_JOC,
                            AudioFormat.ENCODING_DOLBY_TRUEHD,
                            AudioFormat.ENCODING_DTS,
                            AudioFormat.ENCODING_DTS_HD
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            encList += AudioFormat.ENCODING_AC4
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            encList += AudioFormat.ENCODING_DTS_UHD_P2
                        }
                        val passthroughCaps = AudioCapabilities(encList.toIntArray(), 8)
                        DefaultAudioSink.Builder()
                            .setAudioCapabilities(passthroughCaps)
                            .setEnableFloatOutput(false)
                            .setEnableAudioTrackPlaybackParams(false)
                            .build()
                    }
                    AudioPassthroughMode.AUTO_HDMI -> {
                        // Protect HDMI ARC receivers from silent 7.1 or >48kHz PCM fallback:
                        // DefaultAudioSink ONLY invokes AudioProcessors for PCM tracks, never passthrough bitstreams!
                        val hasMultichannelPcm = AudioFormat.ENCODING_PCM_16BIT in hardwareCaps.hdmiPassthroughEncodings &&
                            DeviceCapabilitiesDetector.hasDolbyAtmosPassthrough(hardwareCaps)
                        DefaultAudioSink.Builder(context)
                            .setAudioProcessors(arrayOf(SafeStereoDownmixAudioProcessor(preserveMultichannel = hasMultichannelPcm)))
                            .setEnableFloatOutput(false)
                            .setEnableAudioTrackPlaybackParams(false)
                            .build()
                    }
                }
            }
        }.apply {
            val isPcmMode = settings.audioOutputMode == AudioPassthroughMode.PCM_DECODE ||
                settings.audioOutputMode == AudioPassthroughMode.PCM_MULTICHANNEL
            val extMode = if (isPcmMode) {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
            } else {
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            }
            setExtensionRendererMode(extMode)
            setEnableDecoderFallback(true)
            setMediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
                var list = MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType,
                    requiresSecureDecoder,
                    requiresTunnelingDecoder
                )
                if (hardwareCaps.isS905x3OrUncertifiedAmlogic &&
                    settings.dvColorMode != DvColorMode.FORCE_NATIVE_DV &&
                    mimeType.equals(MimeTypes.VIDEO_DOLBY_VISION, ignoreCase = true)
                ) {
                    list = list.filterNot {
                        it.name.contains("dolbyvision", ignoreCase = true) ||
                            it.name.contains("dolby-vision", ignoreCase = true) ||
                            it.name.contains("dolby_vision", ignoreCase = true) ||
                            it.name.contains("dvhe", ignoreCase = true)
                    }
                }
                if (!requiresSecureDecoder) {
                    list = list.sortedBy { it.name.endsWith(".secure", ignoreCase = true) }
                }
                if (isPcmMode && mimeType.startsWith("audio/", ignoreCase = true)) {
                    // On Xiaomi TV / MediaTek / Amlogic TV ROMs, vendor hardware audio codecs (OMX.MTK.*,
                    // OMX.amlogic.*, c2.dolby.*) often output silence to third-party players; prefer AOSP software decoders
                    // whenever FfmpegAudioRenderer delegates an audio codec (e.g. Opus / Vorbis).
                    list.sortedByDescending { info ->
                        info.softwareOnly ||
                            info.name.startsWith("c2.android.", ignoreCase = true) ||
                            info.name.startsWith("OMX.google.", ignoreCase = true)
                    }
                } else if (!settings.preferHardwareDecode && mimeType.startsWith("video/", ignoreCase = true)) {
                    val swFirst = list.sortedByDescending { it.softwareOnly }
                    swFirst.ifEmpty { list }
                } else {
                    list
                }
            }
        }

        val targetBufferBytes = computeSafeVideoBufferBytes()
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                12_000,
                settings.bufferMaxMs.coerceIn(20_000, 60_000),
                800,
                2_000
            )
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            // Never retain 5s+ keyframe back-buffer under byte-cap mode (prevents 4K Remux buffer deadlock on 2GB TVs!)
            .setBackBuffer(0, false)
            .build()

        val player = ExoPlayer.Builder(context, renderersFactory)
            .setLooper(Looper.getMainLooper())
            .setLoadControl(loadControl)
            // Snap to sync keyframes instead of SeekParameters.EXACT so 4K HEVC/DoVi seeks decode 1 keyframe
            // immediately instead of skipping 80-240 decode-only frames (which stalls Rockchip OMX HEVC decoders!).
            .setSeekParameters(SeekParameters.PREVIOUS_SYNC)
            .setVideoChangeFrameRateStrategy(toExoFrameRateStrategy(settings.autoFrameRateMode))
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .build()

        val currentUi = _uiState.value
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setPreferredTextLanguages("zh", "chi", "zho", "chs", "zh-CN", "zh-Hans")
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, currentUi.subtitlesDisabled)
            .build()
        if (currentUi.playbackSpeed != 1.0f) {
            if (settings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH) {
                _uiState.update { it.copy(playbackSpeed = 1.0f, isTempBoost2x = false) }
            } else {
                player.playbackParameters = PlaybackParameters(currentUi.playbackSpeed)
            }
        }

        // Runs on ExoPlayer's playback thread — use atomic StateFlow.update, never touch exoPlayer instance here!
        player.setVideoFrameMetadataListener(
            VideoFrameMetadataListener { presentationTimeUs, releaseTimeNs, format, _ ->
                framePtsCallback?.invoke(presentationTimeUs, releaseTimeNs)
                if (format.bitrate > 0 || format.frameRate > 0f) {
                    val newBitrate = format.bitrate.toLong()
                    val newFps = format.frameRate
                    val cur = _uiState.value
                    if ((newBitrate > 0 && cur.videoBitrateBps != newBitrate) ||
                        (newFps > 0f && cur.frameRate != newFps)
                    ) {
                        _uiState.update { state ->
                            state.copy(
                                videoBitrateBps = if (newBitrate > 0) newBitrate else state.videoBitrateBps,
                                frameRate = if (newFps > 0f) newFps else state.frameRate
                            )
                        }
                    }
                }
            }
        )

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                if (exoPlayer !== player) return
                _timings.update { if (it.decoder == null) it.copy(decoder = initializationDurationMs) else it }
                sessionBridge.updateTelemetry { it.copy(decoderName = decoderName) }
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                sessionBridge.updateTelemetry { it.copy(audioDecoderName = decoderName) }
            }

            override fun onAudioTrackInitialized(
                eventTime: AnalyticsListener.EventTime,
                audioTrackConfig: AudioSink.AudioTrackConfig
            ) {
                if (exoPlayer !== player) return
                isAudioPassthroughActive = audioTrackConfig.encoding != AudioFormat.ENCODING_PCM_16BIT &&
                    audioTrackConfig.encoding != AudioFormat.ENCODING_PCM_FLOAT
                if (isAudioPassthroughActive) {
                    applyAudioBoost(C.AUDIO_SESSION_ID_UNSET, 100)
                    if (player.playbackParameters.speed != 1.0f || _uiState.value.playbackSpeed != 1.0f) {
                        player.playbackParameters = PlaybackParameters.DEFAULT
                        _uiState.update { it.copy(playbackSpeed = 1.0f, isTempBoost2x = false) }
                    }
                } else {
                    applyAudioBoost(player.audioSessionId, userSavedSettings.audioBoostPercent)
                }
                val summary = formatAudioTrackConfigSummary(audioTrackConfig)
                sessionBridge.updateTelemetry { it.copy(audioOutputSummary = summary) }
            }

            override fun onAudioSinkError(
                eventTime: AnalyticsListener.EventTime,
                audioSinkError: Exception
            ) {
                if (exoPlayer !== player || currentStreamUrl.isBlank()) return
                val msg = audioSinkError.localizedMessage ?: audioSinkError.javaClass.simpleName
                sessionBridge.updateTelemetry { it.copy(audioOutputSummary = "输出异常: $msg") }
                maybeRecoverToSafeStereoPcm("AudioSink 异常")
            }

            override fun onAudioCodecError(
                eventTime: AnalyticsListener.EventTime,
                audioCodecError: Exception
            ) {
                if (exoPlayer !== player || currentStreamUrl.isBlank()) return
                val msg = audioCodecError.localizedMessage ?: audioCodecError.javaClass.simpleName
                sessionBridge.updateTelemetry { it.copy(audioOutputSummary = "解码异常: $msg") }
                maybeRecoverToSafeStereoPcm("音频解码异常")
            }

            override fun onDroppedVideoFrames(
                eventTime: AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long
            ) {
                _droppedFrames.update { it + droppedFrames }
            }

            override fun onAudioSessionIdChanged(
                eventTime: AnalyticsListener.EventTime,
                audioSessionId: Int
            ) {
                if (exoPlayer === player) applyAudioBoost(audioSessionId, userSavedSettings.audioBoostPercent)
            }
        })

        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (exoPlayer === player && currentStreamUrl.isNotBlank()) {
                    networkRetryCount = 0
                    if (_startupMs.value == null) {
                        _startupMs.value = android.os.SystemClock.elapsedRealtime() - prepareStartedMs
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                _uiState.update { it.copy(isPlaying = isPlaying) }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (exoPlayer !== player || currentStreamUrl.isBlank()) return
                _uiState.update { it.copy(isBuffering = playbackState == Player.STATE_BUFFERING) }
                if (playbackState == Player.STATE_BUFFERING && _startupMs.value != null && player.playWhenReady && !pendingSeek) {
                    _rebuffers.value++
                }
                if (playbackState == Player.STATE_READY) pendingSeek = false
                _timelineState.update { it.copy(durationMs = player.duration.coerceAtLeast(0L)) }
                if (playbackState == Player.STATE_ENDED && !triggeredOutroNextThisSession) {
                    triggeredOutroNextThisSession = true
                    runOnMain { onEpisodeEndedOrOutroReached?.invoke() }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                _uiState.update {
                    it.copy(videoWidth = videoSize.width, videoHeight = videoSize.height)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (exoPlayer !== player) return
                refreshTrackLists(tracks, player)
                if (!tracks.isEmpty) {
                    val initialSyncMs = pendingInitialSyncSeekMs
                    if (initialSyncMs != null) {
                        pendingInitialSyncSeekMs = null
                        if (player.isCurrentMediaItemSeekable) {
                            // Media3's handlePeriodPrepared() does not apply SeekParameters to an initial
                            // startPositionMs set before prepare(). Re-issuing seekTo once tracks/SeekMap
                            // are prepared snaps to the preceding sync keyframe (0 decode-only skip frames!).
                            player.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
                            player.seekTo(initialSyncMs)
                        }
                    }
                }
            }

            override fun onCues(cueGroup: CueGroup) {
                val filterTop = sessionBridge.playerSettings.filterPgsTopSubtitles
                val filteredCues = if (filterTop) {
                    cueGroup.cues.filter { cue ->
                        cue.line == Cue.DIMEN_UNSET || cue.line >= 0.55f || cue.bitmap == null
                    }
                } else {
                    cueGroup.cues
                }
                _activeCues.value = filteredCues
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exoPlayer !== player || currentStreamUrl.isBlank()) return
                val isAudioInitOrWriteErr = error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
                if (isAudioInitOrWriteErr && maybeRecoverToSafeStereoPcm("电视不支持当前音频输出模式")) {
                    return
                }
                if (maybeRecoverVideoOrNetworkError(error)) {
                    return
                }
                _uiState.update {
                    it.copy(errorMessage = "${error.errorCodeName}: ${error.localizedMessage ?: "播放异常"}")
                }
            }
        })

        player.volume = 1.0f
        activeVideoSurface?.takeIf { it.isValid }?.let { surf ->
            player.setVideoSurface(surf)
        }
        exoPlayer = player
        mediaSession = runCatching {
            MediaSession.Builder(context, player)
                .setId("onetv_media_session_${System.nanoTime()}")
                .build()
        }.getOrNull()
        currentStartPositionMs = resumePos
    }

    private fun maybeRecoverVideoOrNetworkError(error: PlaybackException): Boolean {
        val code = error.errorCode
        val isVideoDecoderError = code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED ||
            code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ||
            code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED ||
            code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED

        if (isVideoDecoderError && videoFallbackCount < 3 && currentStreamUrl.isNotBlank()) {
            val telemetry = sessionBridge.telemetry.value
            val dvFallback = DeviceCapabilitiesDetector.selectFallbackDvMode(
                currentStrategy = telemetry.activeStrategy,
                detectedProfile = telemetry.detectedDvProfile,
                caps = hardwareCaps
            )
            if (dvFallback != null) {
                videoFallbackCount++
                sessionDvModeOverride = dvFallback.first
                restartCurrentMediaForRecovery(dvFallback.second)
                return true
            }
            if (!sessionForceSoftwareVideo) {
                videoFallbackCount++
                sessionForceSoftwareVideo = true
                restartCurrentMediaForRecovery("硬件解码异常，已自动切换软件解码继续播放")
                return true
            }
        }

        val isTransientNetworkError = code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            code == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            code == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ||
            code == PlaybackException.ERROR_CODE_IO_UNSPECIFIED

        if (isTransientNetworkError && networkRetryCount < 3 && currentStreamUrl.isNotBlank()) {
            networkRetryCount++
            _timings.update { it.copy(retries = it.retries + 1) }
            val attempt = networkRetryCount
            val backoffMs = when (attempt) {
                1 -> 1200L
                2 -> 2500L
                else -> 4000L
            }
            val resumeAt = exoPlayer?.currentPosition?.takeIf { it > 0L } ?: lastKnownPositionMs
            onAutoRecoveryNotice?.invoke("网络波动，正在自动重连 ($attempt/3)...")
            sessionWork.retry {
                delay(backoffMs)
                if (currentStreamUrl.isNotBlank()) {
                    playMediaInternal(
                        streamUrl = currentStreamUrl,
                        headers = currentRequestHeaders,
                        startPositionMs = resumeAt,
                        hintDynamicRange = currentHintRange,
                        hintDvProfile = currentHintDvProfile,
                        externalSubtitles = currentExternalSubs,
                        chapters = currentChapters,
                        introSkipSec = customIntroSkipSec,
                        outroSkipSec = customOutroSkipSec,
                        preserveSessionFallback = true
                    )
                }
            }
            return true
        }

        return false
    }

    private fun restartCurrentMediaForRecovery(notice: String) {
        runOnMain {
            if (currentStreamUrl.isBlank()) return@runOnMain
            val resumePlaying = exoPlayer?.playWhenReady == true
            val resumeAt = exoPlayer?.currentPosition?.takeIf { it > 0L } ?: lastKnownPositionMs
            val effective = resolveEffectiveSettings()
            rebuildExoPlayerOnMain(effective)
            playMediaInternal(
                streamUrl = currentStreamUrl,
                headers = currentRequestHeaders,
                startPositionMs = resumeAt,
                hintDynamicRange = currentHintRange,
                hintDvProfile = currentHintDvProfile,
                externalSubtitles = currentExternalSubs,
                chapters = currentChapters,
                introSkipSec = customIntroSkipSec,
                outroSkipSec = customOutroSkipSec,
                preserveSessionFallback = true,
                resumePlaying = resumePlaying
            )
            onAutoRecoveryNotice?.invoke(notice)
        }
    }

    private fun maybeRecoverToSafeStereoPcm(reason: String): Boolean {
        if (autoAudioFallbackTriggeredThisSession) return false
        val curSettings = resolveEffectiveSettings()
        if (curSettings.audioOutputMode == AudioPassthroughMode.PCM_DECODE) return false
        autoAudioFallbackTriggeredThisSession = true
        restartCurrentMediaForRecovery("$reason，本次播放已切换为立体声 PCM")
        return true
    }

    private fun formatAudioTrackConfigSummary(cfg: AudioSink.AudioTrackConfig): String {
        val chCount = Integer.bitCount(cfg.channelConfig)
        val chLabel = when (chCount) {
            1 -> "1.0ch"
            2 -> "2.0ch"
            6 -> "5.1ch"
            8 -> "7.1ch"
            else -> "${chCount}ch"
        }
        val encLabel = when (cfg.encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "PCM 16-bit"
            AudioFormat.ENCODING_PCM_FLOAT -> "PCM Float"
            AudioFormat.ENCODING_AC3 -> "AC3 直通"
            AudioFormat.ENCODING_E_AC3 -> "E-AC3 直通"
            AudioFormat.ENCODING_E_AC3_JOC -> "Atmos 直通"
            AudioFormat.ENCODING_DOLBY_TRUEHD -> "TrueHD 直通"
            AudioFormat.ENCODING_DTS -> "DTS 直通"
            AudioFormat.ENCODING_DTS_HD -> "DTS-HD 直通"
            else -> "Enc=${cfg.encoding}"
        }
        val khz = if (cfg.sampleRate % 1000 == 0) {
            "${cfg.sampleRate / 1000}kHz"
        } else {
            String.format("%.1fkHz", cfg.sampleRate / 1000.0)
        }
        return "$encLabel · $chLabel · $khz"
    }

    fun playMedia(
        streamUrl: String,
        headers: Map<String, String> = emptyMap(),
        startPositionMs: Long = 0L,
        hintDynamicRange: DynamicRangeType = DynamicRangeType.SDR,
        hintDvProfile: Int? = null,
        hintFrameRate: Float = 0f,
        externalSubtitles: List<ExternalSubtitleStream> = emptyList(),
        chapters: List<ChapterMarker> = emptyList(),
        introSkipSec: Int = 0,
        outroSkipSec: Int = 0
    ) {
        playMediaInternal(
            streamUrl = streamUrl,
            headers = headers,
            startPositionMs = startPositionMs,
            hintDynamicRange = hintDynamicRange,
            hintDvProfile = hintDvProfile,
            hintFrameRate = hintFrameRate,
            externalSubtitles = externalSubtitles,
            chapters = chapters,
            introSkipSec = introSkipSec,
            outroSkipSec = outroSkipSec,
            preserveSessionFallback = false
        )
    }

    private fun playMediaInternal(
        streamUrl: String,
        headers: Map<String, String>,
        startPositionMs: Long,
        hintDynamicRange: DynamicRangeType,
        hintDvProfile: Int?,
        hintFrameRate: Float = currentHintFrameRate,
        externalSubtitles: List<ExternalSubtitleStream>,
        chapters: List<ChapterMarker>,
        introSkipSec: Int,
        outroSkipSec: Int,
        preserveSessionFallback: Boolean,
        resumePlaying: Boolean = if (preserveSessionFallback) exoPlayer?.playWhenReady == true else true
    ) {
        runOnMain {
            prepareMediaJob?.cancel()
            prepareMediaJob = null
            pendingInitialSyncSeekMs = null
            // Always re-arm sessionWork (even on preserveSessionFallback/background resume after sessionWork.stop())
            sessionWork.begin()
            pendingSeek = false
            currentStreamUrl = streamUrl
            currentRequestHeaders = headers
            currentStartPositionMs = startPositionMs
            lastKnownPositionMs = startPositionMs
            currentHintRange = hintDynamicRange
            currentHintDvProfile = hintDvProfile
            currentHintFrameRate = hintFrameRate
            currentExternalSubs = externalSubtitles
            currentChapters = chapters
            val introStartChapter = chapters.firstOrNull {
                it.markerType.equals("IntroStart", true) ||
                    it.name.contains("Intro", true) ||
                    it.name.contains("片头")
            }
            val introEndChapter = chapters.firstOrNull {
                it.markerType.equals("IntroEnd", true)
            }
            if (introStartChapter != null && introEndChapter != null && introEndChapter.startPositionMs > introStartChapter.startPositionMs) {
                precomputedIntroStartMs = introStartChapter.startPositionMs
                precomputedIntroEndMs = introEndChapter.startPositionMs
            } else {
                precomputedIntroStartMs = -1L
                precomputedIntroEndMs = -1L
            }
            customIntroSkipSec = introSkipSec
            customOutroSkipSec = outroSkipSec
            suspendedForBackground = false
            if (!preserveSessionFallback) {
                prepareStartedMs = android.os.SystemClock.elapsedRealtime()
                startupProbe = null
                _timings.value = StartupTimings()
                lateinit var probe: StartupProbe
                probe = StartupProbe(prepareStartedMs) { update ->
                    _timings.update { if (startupProbe === probe) update(it) else it }
                }
                startupProbe = probe
                _startupMs.value = null
                _rebuffers.value = 0
                subtitleFiles = java.util.concurrent.ConcurrentHashMap()
                airdroppedSubUris.clear()
                autoSkippedIntroThisSession = false
                triggeredOutroNextThisSession = false
                autoAudioFallbackTriggeredThisSession = false
                autoNextCancelledForSession = false
                sessionDvModeOverride = null
                sessionForceSoftwareVideo = false
                videoFallbackCount = 0
                networkRetryCount = 0
                subtitleOffsetUs = 0L
                sessionForceStereoPcmForBt = hasActiveBluetoothAudioSink() &&
                    (userSavedSettings.audioOutputMode == AudioPassthroughMode.AUTO_HDMI ||
                        userSavedSettings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
                _uiState.update { it.copy(subtitleOffsetMs = 0L, isTempBoost2x = false) }
            }
            _droppedFrames.value = 0
            _networkSpeedBytesPerSec.value = 0L
            _activeCues.value = emptyList()

            _uiState.update {
                it.copy(
                    frameRate = hintFrameRate.takeIf { f -> f > 0f } ?: 0f,
                    videoBitrateBps = 0L,
                    errorMessage = null,
                    activeIntroPromptEndMs = null
                )
            }

            ensureHardwareCapsLoadedSync()
            refreshDisplayCapabilitiesAsync()
            val effectiveSettings = resolveEffectiveSettings()
            sessionBridge.playerSettings = effectiveSettings
            sessionBridge.resetForNewMedia(hintDynamicRange, hintDvProfile, hintFrameRate)

            if (exoPlayer == null || pipelineKey != effectiveSettings.pipelineKey()) {
                rebuildExoPlayerOnMain(effectiveSettings)
            } else if (!preserveSessionFallback) {
                // Clear per-track overrides from the previous movie/episode when reusing ExoPlayer
                exoPlayer?.let { p ->
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .build()
                }
            }

            val airdroppedSnapshot = airdroppedSubUris.toList()
            prepareMediaJob = scope.launch {
                val normalizedSubs = mutableListOf<MediaItem.SubtitleConfiguration>()
                normalizedSubs.addAll(airdroppedSnapshot)

                val lazySubs = mutableMapOf<Uri, ExternalSubtitleStream>()
                for ((index, ext) in externalSubtitles.withIndex()) {
                    val lazyUri = Uri.parse("onetv-sub://track/$index")
                    lazySubs[lazyUri] = ext
                    val subMime = SubtitleCharsetHelper.inferSubtitleMimeType(ext.codec)
                    normalizedSubs += MediaItem.SubtitleConfiguration.Builder(lazyUri)
                        .setMimeType(subMime)
                        .setLanguage(ext.language.ifBlank { "zh" })
                        .setLabel(ext.title.ifBlank { "外挂字幕 (${ext.language})" })
                        .setSelectionFlags(if (normalizedSubs.isEmpty()) C.SELECTION_FLAG_DEFAULT else 0)
                        .build()
                }

                if (!isActive) return@launch
                val player = exoPlayer ?: return@launch

                val probe = startupProbe ?: return@launch
                val mediaClient = httpClient.newBuilder().eventListenerFactory(probe).build()
                val okHttpFactory = OkHttpDataSource.Factory(mediaClient)
                    .setUserAgent("OneTV/${BuildConfig.VERSION_NAME} (AndroidTV; AdaptiveDoVi)")
                    .setDefaultRequestProperties(headers)
                    .setTransferListener(bandwidthTransferListener(probe))
                val dataSourceFactory = DefaultDataSource.Factory(context, okHttpFactory)
                // Media3 resolves a sidecar on its loader thread only when that track is selected.
                val sessionFiles = subtitleFiles
                val lazyFactory = ResolvingDataSource.Factory(dataSourceFactory) { spec ->
                    val sub = lazySubs[spec.uri] ?: return@Factory spec
                    val cached = sessionFiles[sub]?.takeIf { uri ->
                        uri.scheme != "file" || java.io.File(uri.path.orEmpty()).isFile
                    }
                    val local = cached ?: SubtitleCharsetHelper.fetchSubtitleUri(
                        context, httpClient, sub.url, headers, sub.codec
                    )?.also { sessionFiles[sub] = it }
                    if (local == null) runOnMain {
                        if (currentStreamUrl.isNotBlank() && subtitleFiles === sessionFiles) {
                            onAutoRecoveryNotice?.invoke("外挂字幕加载失败，可切换其他字幕轨")
                        }
                    }
                    spec.withUri(local ?: Uri.parse("data:text/plain;base64,"))
                }
                val mediaSourceFactory = DefaultMediaSourceFactory(
                    lazyFactory,
                    DoviAdaptiveExtractorsFactory(sessionBridge)
                )

                val mediaItem = MediaItem.Builder()
                    .setUri(streamUrl)
                    .setSubtitleConfigurations(normalizedSubs)
                    .build()

                player.setMediaSource(mediaSourceFactory.createMediaSource(mediaItem))
                player.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
                val initialSeekTargetMs = when {
                    startPositionMs > 1000L -> startPositionMs
                    introSkipSec > 0 && sessionBridge.playerSettings.autoSkipIntro -> {
                        autoSkippedIntroThisSession = true
                        introSkipSec * 1000L
                    }
                    else -> 0L
                }
                pendingInitialSyncSeekMs = initialSeekTargetMs.takeIf { it > 1000L }
                if (initialSeekTargetMs > 1000L) {
                    player.seekTo(initialSeekTargetMs)
                }
                player.prepare()
                player.playWhenReady = resumePlaying
                startPositionTicker()
            }
        }
    }

    fun pauseAndSnapshotPosition(): Long {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val p = exoPlayer ?: return _timelineState.value.positionMs
            val pos = p.currentPosition.coerceAtLeast(0L)
            p.pause()
            if (_uiState.value.isTempBoost2x) {
                setTemporarySpeedBoost(false)
            }
            return pos
        }
        val snap = _timelineState.value.positionMs
        runOnMain {
            exoPlayer?.pause()
            if (_uiState.value.isTempBoost2x) setTemporarySpeedBoost(false)
        }
        return snap
    }

    /**
     * Releases the 4K hardware MediaCodec & 40-80MB buffers when OneTV moves to the background
     * so single-decoder TV SoCs (Amlogic/Rockchip/MTK) don't fail or LMK-kill OneTV.
     */
    fun suspendForBackground(): Long {
        var snap = _timelineState.value.positionMs
        runOnMain {
            if (currentStreamUrl.isBlank()) return@runOnMain
            snap = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: lastKnownPositionMs
            lastKnownPositionMs = snap
            backgroundResumePositionMs = snap
            suspendedForBackground = true
            sessionWork.stop()
            prepareMediaJob?.cancel()
            prepareMediaJob = null
            pendingInitialSyncSeekMs = null
            runCatching { mediaSession?.release() }
            mediaSession = null
            runCatching { loudnessEnhancer?.release() }
            loudnessEnhancer = null
            lastAppliedBoostSessionId = C.AUDIO_SESSION_ID_UNSET
            lastAppliedBoostPercent = 100
            exoPlayer?.release()
            exoPlayer = null
            sessionBridge.clearRingBuffer()
            _uiState.update { it.copy(isPlaying = false, isBuffering = false, isTempBoost2x = false) }
        }
        return snap
    }

    fun resumeFromBackgroundIfNeeded() {
        runOnMain {
            if (!suspendedForBackground || currentStreamUrl.isBlank()) return@runOnMain
            suspendedForBackground = false
            playMediaInternal(
                streamUrl = currentStreamUrl,
                headers = currentRequestHeaders,
                startPositionMs = backgroundResumePositionMs,
                hintDynamicRange = currentHintRange,
                hintDvProfile = currentHintDvProfile,
                externalSubtitles = currentExternalSubs,
                chapters = currentChapters,
                introSkipSec = customIntroSkipSec,
                outroSkipSec = customOutroSkipSec,
                preserveSessionFallback = true,
                resumePlaying = false
            )
        }
    }

    fun stopAndSnapshotPosition(): Long {
        var snap = _timelineState.value.positionMs
        runOnMain {
            snap = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: lastKnownPositionMs.coerceAtLeast(snap)
            suspendedForBackground = false
            currentStreamUrl = ""
            subtitleFiles = java.util.concurrent.ConcurrentHashMap()
            currentRequestHeaders = emptyMap()
            currentExternalSubs = emptyList()
            currentChapters = emptyList()
            precomputedIntroStartMs = -1L
            precomputedIntroEndMs = -1L
            airdroppedSubUris.clear()
            onEpisodeEndedOrOutroReached = null
            canAutoAdvance = null
            isScrubbing = false
            onPeriodicProgressReport = null
            sessionWork.stop()
            prepareMediaJob?.cancel()
            prepareMediaJob = null
            pendingInitialSyncSeekMs = null
            exoPlayer?.stop()
            exoPlayer?.playWhenReady = false
            exoPlayer?.clearMediaItems()
            runCatching { loudnessEnhancer?.release() }
            loudnessEnhancer = null
            lastAppliedBoostSessionId = C.AUDIO_SESSION_ID_UNSET
            lastAppliedBoostPercent = 100
            sessionBridge.clearRingBuffer()
            currentStartPositionMs = 0L
            lastKnownPositionMs = 0L
            _timelineState.value = PlaybackTimelineState()
            _networkSpeedBytesPerSec.value = 0L
            _activeCues.value = emptyList()
            _uiState.update { it.copy(isPlaying = false, isBuffering = false, isTempBoost2x = false) }
        }
        return snap
    }

    fun applyUpdatedSettingsLive(newSettings: PlayerSettings, restartPipelineIfNeeded: Boolean) {
        runOnMain {
            val oldSettings = userSavedSettings
            userSavedSettings = newSettings
            audioDelayUs = newSettings.audioDelayMs.toLong() * 1000L
            if (oldSettings.dvColorMode != newSettings.dvColorMode) {
                sessionDvModeOverride = null
                videoFallbackCount = 0
            }
            if (oldSettings.preferHardwareDecode != newSettings.preferHardwareDecode && newSettings.preferHardwareDecode) {
                sessionForceSoftwareVideo = false
            }
            if (oldSettings.audioOutputMode != newSettings.audioOutputMode) {
                autoAudioFallbackTriggeredThisSession = false
                sessionForceStereoPcmForBt = hasActiveBluetoothAudioSink() &&
                    (newSettings.audioOutputMode == AudioPassthroughMode.AUTO_HDMI ||
                        newSettings.audioOutputMode == AudioPassthroughMode.FORCE_PASSTHROUGH)
            }

            val effective = resolveEffectiveSettings(newSettings)
            sessionBridge.playerSettings = effective
            exoPlayer?.videoChangeFrameRateStrategy = toExoFrameRateStrategy(effective.autoFrameRateMode)
            exoPlayer?.audioSessionId?.let { applyAudioBoost(it, effective.audioBoostPercent) }

            val pipelineChanged = pipelineKey != effective.pipelineKey()

            if (restartPipelineIfNeeded && pipelineChanged && currentStreamUrl.isNotBlank()) {
                val pos = exoPlayer?.currentPosition ?: lastKnownPositionMs
                val resumePlaying = exoPlayer?.playWhenReady == true
                rebuildExoPlayerOnMain(effective)
                playMediaInternal(
                    streamUrl = currentStreamUrl,
                    headers = currentRequestHeaders,
                    startPositionMs = pos,
                    hintDynamicRange = currentHintRange,
                    hintDvProfile = currentHintDvProfile,
                    externalSubtitles = currentExternalSubs,
                    chapters = currentChapters,
                    introSkipSec = customIntroSkipSec,
                    outroSkipSec = customOutroSkipSec,
                    preserveSessionFallback = true,
                    resumePlaying = resumePlaying
                )
            }
        }
    }

    suspend fun injectAirdroppedSubtitle(rawBytes: ByteArray, fileName: String, paired: () -> Boolean): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (currentStreamUrl.isBlank() || !paired()) return@withContext false
            val session = subtitleFiles
            val ext = fileName.substringAfterLast('.', "srt")
            val uri = withContext(Dispatchers.IO) { SubtitleCharsetHelper.normalizeBytesToTempFile(context, rawBytes, ext) }
            if (session !== subtitleFiles || !paired()) return@withContext false
            val subCfg = MediaItem.SubtitleConfiguration.Builder(uri)
                .setMimeType(SubtitleCharsetHelper.inferSubtitleMimeType(ext))
                .setLanguage("zh")
                .setLabel("手机空投: $fileName")
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            airdroppedSubUris.add(0, subCfg)
            if (currentStreamUrl.isNotBlank()) {
                // Re-enable text track and clear prior override so airdropped subtitle renders immediately!
                exoPlayer?.let { p ->
                    p.trackSelectionParameters = p.trackSelectionParameters
                        .buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .build()
                }
                _uiState.update { it.copy(subtitlesDisabled = false) }
                val pos = exoPlayer?.currentPosition ?: lastKnownPositionMs
                playMediaInternal(
                    streamUrl = currentStreamUrl,
                    headers = currentRequestHeaders,
                    startPositionMs = pos,
                    hintDynamicRange = currentHintRange,
                    hintDvProfile = currentHintDvProfile,
                    externalSubtitles = currentExternalSubs,
                    chapters = currentChapters,
                    introSkipSec = customIntroSkipSec,
                    outroSkipSec = customOutroSkipSec,
                    preserveSessionFallback = true
                )
            }
            true
        }

    private fun computeSafeVideoBufferBytes(): Int {
        val totalMemMb = runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            mi.totalMem / (1024L * 1024L)
        }.getOrDefault(2048L)
        // Strict byte cap prevents 4K Remux / 4K60 streams from hoarding 200-500MB in Dalvik LOS
        // and triggering 500ms+ ART GC pauses that drop 60fps frames or cause OOM on 2GB TV boxes.
        return when {
            totalMemMb <= 1536L -> 24 * 1024 * 1024
            totalMemMb <= 2560L -> 40 * 1024 * 1024
            totalMemMb <= 4608L -> 56 * 1024 * 1024
            else -> 80 * 1024 * 1024
        }
    }

    private fun isVendorTvHardwareVideoCodec(name: String): Boolean {
        val lower = name.lowercase()
        if (lower.startsWith("omx.google.") || lower.startsWith("c2.android.") || lower.contains(".sw.")) {
            return false
        }
        return lower.contains("amlogic") ||
            lower.startsWith("omx.rk.") ||
            lower.startsWith("c2.rk.") ||
            lower.contains("rockchip") ||
            lower.startsWith("omx.allwinner.") ||
            lower.startsWith("c2.allwinner.") ||
            lower.startsWith("omx.hisi.") ||
            lower.startsWith("c2.hisi.") ||
            lower.startsWith("omx.realtek.") ||
            lower.startsWith("c2.realtek.") ||
            lower.startsWith("omx.mtk.") ||
            lower.startsWith("c2.mtk.") ||
            lower.startsWith("omx.ms.") ||
            lower.startsWith("c2.ms.") ||
            lower.contains("mstar") ||
            lower.contains("mediatek")
    }

    fun play() {
        runOnMain { exoPlayer?.play() }
    }

    fun pause() {
        runOnMain { exoPlayer?.pause() }
    }

    fun togglePlayPause() {
        runOnMain {
            val p = exoPlayer ?: return@runOnMain
            if (p.playWhenReady) p.pause() else p.play()
        }
    }

    fun seekBy(deltaMs: Long) {
        runOnMain {
            val p = exoPlayer ?: return@runOnMain
            pendingInitialSyncSeekMs = null
            val dur = p.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            val curPos = p.currentPosition.coerceAtLeast(0L)
            val curBuf = p.bufferedPosition.coerceAtLeast(0L)
            val target = (curPos + deltaMs).coerceIn(0L, dur)
            val inCurrentBuffer = target in curPos..curBuf
            p.setSeekParameters(selectFastSeekParameters(curPos, target, p.duration.coerceAtLeast(0L)))
            pendingSeek = true
            p.seekTo(target)
            pendingSeek = p.playbackState == Player.STATE_BUFFERING
            _timelineState.update {
                it.copy(
                    positionMs = target,
                    bufferedPositionMs = if (inCurrentBuffer) curBuf else target
                )
            }
        }
    }

    fun seekTo(positionMs: Long) {
        runOnMain {
            val p = exoPlayer ?: return@runOnMain
            pendingInitialSyncSeekMs = null
            val dur = p.duration.coerceAtLeast(0L)
            val curPos = p.currentPosition.coerceAtLeast(0L)
            val curBuf = p.bufferedPosition.coerceAtLeast(0L)
            val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
            val inCurrentBuffer = clamped in curPos..curBuf
            p.setSeekParameters(selectFastSeekParameters(curPos, clamped, dur))
            pendingSeek = true
            p.seekTo(clamped)
            pendingSeek = p.playbackState == Player.STATE_BUFFERING
            _timelineState.update {
                it.copy(
                    positionMs = clamped,
                    bufferedPositionMs = if (inCurrentBuffer) curBuf else clamped
                )
            }
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        runOnMain {
            val clamped = speed.coerceIn(0.5f, 3.0f)
            if (isAudioPassthroughActive && clamped != 1.0f) {
                onAutoRecoveryNotice?.invoke("源码直通模式不支持倍速，请切回「电视扬声器」模式使用倍速")
                return@runOnMain
            }
            exoPlayer?.playbackParameters = PlaybackParameters(clamped)
            _uiState.update { it.copy(playbackSpeed = clamped, isTempBoost2x = false) }
        }
    }

    fun setTemporarySpeedBoost(active: Boolean) {
        runOnMain {
            val cur = _uiState.value
            if (active && !cur.isTempBoost2x) {
                if (isAudioPassthroughActive) {
                    onAutoRecoveryNotice?.invoke("源码直通模式不支持 2.0x 快看")
                    return@runOnMain
                }
                exoPlayer?.playbackParameters = PlaybackParameters(2.0f)
                _uiState.update { it.copy(isTempBoost2x = true) }
            } else if (!active && cur.isTempBoost2x) {
                exoPlayer?.playbackParameters = PlaybackParameters(cur.playbackSpeed)
                _uiState.update { it.copy(isTempBoost2x = false) }
            }
        }
    }

    fun setAspectMode(mode: VideoAspectMode) {
        _uiState.update { it.copy(aspectMode = mode) }
    }

    fun adjustSubtitleOffset(deltaMs: Long) {
        val prev = _uiState.value.subtitleOffsetMs
        val next = (prev + deltaMs).coerceIn(-15_000L, 15_000L)
        subtitleOffsetUs = next * 1000L
        _uiState.update { it.copy(subtitleOffsetMs = next) }
        // Media3 TextRenderer discards past cues monotonically: when delaying subs (next > prev),
        // adjusted time moves backward, so trigger a micro-reseek at currentPosition to reload cues cleanly!
        if (next > prev) {
            runOnMain {
                val p = exoPlayer ?: return@runOnMain
                if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
                    p.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
                    p.seekTo(p.currentPosition.coerceAtLeast(0L))
                }
            }
        }
    }

    fun resetSubtitleOffset() {
        val prev = _uiState.value.subtitleOffsetMs
        subtitleOffsetUs = 0L
        _uiState.update { it.copy(subtitleOffsetMs = 0L) }
        if (prev < 0L) {
            runOnMain {
                val p = exoPlayer ?: return@runOnMain
                if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
                    p.setSeekParameters(SeekParameters.PREVIOUS_SYNC)
                    p.seekTo(p.currentPosition.coerceAtLeast(0L))
                }
            }
        }
    }

    fun selectAudioTrack(choice: TrackChoice) {
        runOnMain {
            val p = exoPlayer ?: return@runOnMain
            val group = p.currentTracks.groups.getOrNull(choice.groupIndex) ?: return@runOnMain
            p.trackSelectionParameters = p.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, choice.trackIndex))
                .build()
        }
    }

    fun selectSubtitleTrack(choice: TrackChoice?) {
        runOnMain {
            val p = exoPlayer ?: return@runOnMain
            if (choice == null) {
                p.trackSelectionParameters = p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .build()
                _activeCues.value = emptyList()
                _uiState.update { it.copy(subtitlesDisabled = true) }
            } else {
                val group = p.currentTracks.groups.getOrNull(choice.groupIndex) ?: return@runOnMain
                p.trackSelectionParameters = p.trackSelectionParameters
                    .buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                    .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, choice.trackIndex))
                    .build()
                _uiState.update { it.copy(subtitlesDisabled = false) }
            }
        }
    }

    fun skipActiveIntroPrompt() {
        val target = _uiState.value.activeIntroPromptEndMs ?: return
        seekTo(target)
        _uiState.update { it.copy(activeIntroPromptEndMs = null) }
    }

    private fun refreshTrackLists(tracks: Tracks, player: ExoPlayer) {
        val audios = mutableListOf<TrackChoice>()
        val subs = mutableListOf<TrackChoice>()

        tracks.groups.forEachIndexed { gIdx, group ->
            for (tIdx in 0 until group.length) {
                val fmt: Format = group.getTrackFormat(tIdx)
                val selected = group.isTrackSelected(tIdx)
                when (group.type) {
                    C.TRACK_TYPE_AUDIO -> {
                        val lang = fmt.language.orEmpty().uppercase().ifBlank { "默认" }
                        val ch = if (fmt.channelCount > 0) "${fmt.channelCount}ch" else ""
                        val codec = fmt.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty()
                        val title = listOf(fmt.label.orEmpty(), lang, codec, ch)
                            .filter { it.isNotBlank() }
                            .distinct()
                            .joinToString(" · ")
                        audios += TrackChoice(
                            groupIndex = gIdx,
                            trackIndex = tIdx,
                            id = fmt.id ?: "$gIdx-$tIdx",
                            label = title,
                            language = lang,
                            codec = codec,
                            isSelected = selected
                        )
                    }

                    C.TRACK_TYPE_TEXT -> {
                        val lang = fmt.language.orEmpty().uppercase().ifBlank { "字幕" }
                        val codec = fmt.sampleMimeType?.substringAfter('/')?.uppercase().orEmpty()
                        val title = listOf(fmt.label.orEmpty(), lang, codec)
                            .filter { it.isNotBlank() }
                            .distinct()
                            .joinToString(" · ")
                        subs += TrackChoice(
                            groupIndex = gIdx,
                            trackIndex = tIdx,
                            id = fmt.id ?: "$gIdx-$tIdx",
                            label = title,
                            language = lang,
                            codec = codec,
                            isSelected = selected
                        )
                    }
                }
            }
        }

        val textDisabled = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        _uiState.update {
            it.copy(
                audioTracks = audios,
                subtitleTracks = subs,
                subtitlesDisabled = textDisabled
            )
        }
    }

    private fun applyAudioBoost(audioSessionId: Int, boostPercent: Int) {
        val effectivePercent = if (isAudioPassthroughActive) 100 else boostPercent
        if (audioSessionId == lastAppliedBoostSessionId && effectivePercent == lastAppliedBoostPercent) {
            return
        }
        runCatching {
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            lastAppliedBoostSessionId = audioSessionId
            lastAppliedBoostPercent = effectivePercent
            if (audioSessionId != C.AUDIO_SESSION_ID_UNSET && effectivePercent > 100) {
                val enhancer = LoudnessEnhancer(audioSessionId)
                val gainMb = (2000.0 * (ln(effectivePercent / 100.0) / ln(10.0))).toInt().coerceIn(0, 2000)
                enhancer.setTargetGain(gainMb)
                enhancer.enabled = true
                loudnessEnhancer = enhancer
            }
        }
    }

    private fun startPositionTicker() {
        sessionWork.prepared {
            var tickCount = 0
            var wasPaused = false
            var lastBwSampleMs = android.os.SystemClock.elapsedRealtime()
            var stalledBufPosMs = -1L
            var stalledBufTicks = 0
            var lastRecoveryAtPosMs = -1L
            while (isActive) {
                val p = exoPlayer
                if (p != null) {
                    val pos = p.currentPosition.coerceAtLeast(0L)
                    if (pos > 0L) lastKnownPositionMs = pos
                    val dur = p.duration.coerceAtLeast(0L)

                    var resolvedIntroEndMs = when {
                        precomputedIntroStartMs >= 0L && precomputedIntroEndMs > precomputedIntroStartMs ->
                            if (pos in precomputedIntroStartMs..(precomputedIntroEndMs - 1500L)) precomputedIntroEndMs else null
                        customIntroSkipSec > 0 && pos < customIntroSkipSec * 1000L ->
                            customIntroSkipSec * 1000L
                        else -> null
                    }

                    if (resolvedIntroEndMs != null &&
                        sessionBridge.playerSettings.autoSkipIntro &&
                        !autoSkippedIntroThisSession
                    ) {
                        autoSkippedIntroThisSession = true
                        pendingInitialSyncSeekMs = null
                        p.setSeekParameters(SeekParameters.CLOSEST_SYNC)
                        p.seekTo(resolvedIntroEndMs)
                        resolvedIntroEndMs = null
                    }

                    // Safety net: if a vendor HW decoder stalls in STATE_BUFFERING for >=5s despite >=8s
                    // already buffered in RAM (e.g. non-indexed stream or decode-only output deadlock),
                    // nudge once to the nearest clean sync keyframe so playback never hangs indefinitely.
                    val isStalledWithFullBuffer = p.playbackState == Player.STATE_BUFFERING &&
                        p.playWhenReady &&
                        p.totalBufferedDuration >= 8_000L &&
                        p.isCurrentMediaItemSeekable
                    if (isStalledWithFullBuffer) {
                        if (pos == stalledBufPosMs) {
                            stalledBufTicks++
                        } else {
                            stalledBufPosMs = pos
                            stalledBufTicks = 1
                        }
                        if (stalledBufTicks >= 10 && lastRecoveryAtPosMs != pos) {
                            lastRecoveryAtPosMs = pos
                            stalledBufTicks = 0
                            val nearEnd = dur > 0L && pos >= dur - 10_000L
                            val nudgeTarget = if (nearEnd) {
                                pos
                            } else {
                                (pos + 2_000L).coerceAtMost(dur.takeIf { it > 0L } ?: Long.MAX_VALUE)
                            }
                            p.setSeekParameters(if (nearEnd) SeekParameters.PREVIOUS_SYNC else SeekParameters.NEXT_SYNC)
                            p.seekTo(nudgeTarget)
                        }
                    } else {
                        stalledBufPosMs = -1L
                        stalledBufTicks = 0
                        if (p.playbackState == Player.STATE_READY) {
                            lastRecoveryAtPosMs = -1L
                        }
                    }

                    if (!triggeredOutroNextThisSession && customOutroSkipSec > 0 &&
                        PlaybackPolicy.skipOutro(pos, dur, customOutroSkipSec, p.isPlaying, isScrubbing,
                            autoNextCancelledForSession, canAutoAdvance?.invoke() == true)
                    ) {
                        triggeredOutroNextThisSession = true
                        onEpisodeEndedOrOutroReached?.invoke()
                    }

                    _timelineState.value = PlaybackTimelineState(
                        positionMs = pos,
                        bufferedPositionMs = p.bufferedPosition.coerceAtLeast(0L),
                        durationMs = dur
                    )
                    if (_uiState.value.activeIntroPromptEndMs != resolvedIntroEndMs) {
                        _uiState.update { it.copy(activeIntroPromptEndMs = resolvedIntroEndMs) }
                    }

                    tickCount++
                    if (tickCount % 2 == 0) {
                        val nowMs = android.os.SystemClock.elapsedRealtime()
                        val elapsedMs = (nowMs - lastBwSampleMs).coerceAtLeast(250L)
                        lastBwSampleMs = nowMs
                        val deltaBytes = windowBytesCounter.getAndSet(0L)
                        val bytesPerSec = (deltaBytes * 1000L) / elapsedMs
                        val curSpeed = _networkSpeedBytesPerSec.value
                        val smoothedSpeed = if (bytesPerSec == 0L && curSpeed < 32_768L) {
                            0L
                        } else if (curSpeed == 0L) {
                            bytesPerSec
                        } else {
                            ((curSpeed * 4L + bytesPerSec * 6L) / 10L)
                        }
                        if (smoothedSpeed != curSpeed) {
                            _networkSpeedBytesPerSec.value = smoothedSpeed
                        }
                    }
                    val paused = !p.playWhenReady
                    if (!triggeredOutroNextThisSession && dur > 0L &&
                        (tickCount % 10 == 0 || (paused && !wasPaused))) {
                        onPeriodicProgressReport?.invoke(pos, dur, paused)
                    }
                    wasPaused = paused
                }
                delay(500L)
            }
        }
    }

    fun release() {
        runOnMain {
            val p = exoPlayer
            if (p != null && p.duration > 0L) {
                onPeriodicProgressReport?.invoke(p.currentPosition, p.duration, true)
            }
            prepareMediaJob?.cancel()
            prepareMediaJob = null
            pendingInitialSyncSeekMs = null
            sessionWork.stop()
            scope.cancel()
            runCatching { audioManager?.unregisterAudioDeviceCallback(audioDeviceCallback) }
            runCatching { mediaSession?.release() }
            mediaSession = null
            runCatching { loudnessEnhancer?.release() }
            loudnessEnhancer = null
            exoPlayer?.release()
            exoPlayer = null
        }
    }
}

/**
 * Chooses keyframe-aligned [SeekParameters] for fast, deadlock-free seeking on TV box hardware decoders.
 *
 * Avoids [SeekParameters.EXACT], which forces decoding and skipping dozens/hundreds of decode-only
 * frames between the preceding IDR keyframe and the exact target timestamp — causing multi-second
 * stalls on 4K HEVC Remuxes and triggering a permanent output stall on Rockchip OMX HEVC decoders
 * when skipping >14 decode-only frames in a row.
 */
internal fun selectFastSeekParameters(
    currentPosMs: Long,
    targetPosMs: Long,
    durationMs: Long
): SeekParameters {
    if (targetPosMs <= 1_000L) return SeekParameters.PREVIOUS_SYNC
    if (durationMs > 0L && targetPosMs >= durationMs - 10_000L) return SeekParameters.PREVIOUS_SYNC
    val delta = targetPosMs - currentPosMs
    return when {
        delta in 1L..20_000L -> SeekParameters.NEXT_SYNC
        delta in -20_000L..0L -> SeekParameters.PREVIOUS_SYNC
        else -> SeekParameters.CLOSEST_SYNC
    }
}

/**
 * Lightweight delegating Renderer that shifts playback timestamps seen by Media3's TextRenderer
 * in real time, enabling zero-latency subtitle sync offset (-15s..+15s) and keeping subtitles
 * locked to video when A/V audio delay compensation is active.
 */
private class TimeOffsetRenderer(
    private val delegate: Renderer,
    private val shiftUsProvider: () -> Long
) : Renderer by delegate {
    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        val shift = shiftUsProvider()
        val adjusted = if (shift == 0L) positionUs else (positionUs + shift).coerceAtLeast(0L)
        delegate.render(adjusted, elapsedRealtimeUs)
    }
}
