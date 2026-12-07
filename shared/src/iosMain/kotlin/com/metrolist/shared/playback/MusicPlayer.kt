package com.metrolist.shared.playback

import androidx.compose.runtime.snapshotFlow
import coil3.BitmapImage
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.maxBitmapSize
import coil3.size.Precision
import coil3.size.Size
import com.metrolist.shared.api.artwork.AnimatedArtworkService
import com.metrolist.shared.api.artwork.CanvasContentSource
import com.metrolist.shared.api.artwork.isEnabled
import com.metrolist.shared.listentogether.PlaybackReadiness
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.artworkExplicitness
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.storage.IosPlaybackCache
import com.metrolist.shared.storage.IosPlaybackCapture
import com.metrolist.shared.ui.playback.preferredPlaybackDurationMs
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.utils.normalizePlaybackTempo
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.withFreshClientPlaybackNonce
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.readValue
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.encodeUtf8
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.IRect
import org.jetbrains.skia.Image
import org.jetbrains.skia.impl.use
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryPlayback
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionOptionKey
import platform.AVFAudio.AVAudioSessionInterruptionOptionShouldResume
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeEnded
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionPortAirPlay
import platform.AVFAudio.AVAudioSessionPortCarAudio
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionRouteChangeReasonOldDeviceUnavailable
import platform.AVFAudio.IOBufferDuration
import platform.AVFAudio.currentRoute
import platform.AVFAudio.outputVolume
import platform.AVFAudio.sampleRate
import platform.AVFAudio.setActive
import platform.AVFoundation.AVAsset
import platform.AVFoundation.AVAudioTimePitchAlgorithmSpectral
import platform.AVFoundation.AVPlayer
import platform.AVFoundation.AVPlayerActionAtItemEndAdvance
import platform.AVFoundation.AVPlayerActionAtItemEndPause
import platform.AVFoundation.AVPlayerItem
import platform.AVFoundation.AVPlayerItemDidPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeErrorKey
import platform.AVFoundation.AVPlayerItemFailedToPlayToEndTimeNotification
import platform.AVFoundation.AVPlayerItemNewAccessLogEntryNotification
import platform.AVFoundation.AVPlayerItemNewErrorLogEntryNotification
import platform.AVFoundation.AVPlayerItemStatusFailed
import platform.AVFoundation.AVPlayerItemStatusReadyToPlay
import platform.AVFoundation.AVPlayerItemTimeJumpedNotification
import platform.AVFoundation.AVPlayerTimeControlStatusPlaying
import platform.AVFoundation.AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
import platform.AVFoundation.AVQueuePlayer
import platform.AVFoundation.AVURLAsset
import platform.AVFoundation.CMTimeRangeValue
import platform.AVFoundation.actionAtItemEnd
import platform.AVFoundation.addPeriodicTimeObserverForInterval
import platform.AVFoundation.audioTimePitchAlgorithm
import platform.AVFoundation.automaticallyWaitsToMinimizeStalling
import platform.AVFoundation.currentItem
import platform.AVFoundation.currentTime
import platform.AVFoundation.duration
import platform.AVFoundation.error
import platform.AVFoundation.forwardPlaybackEndTime
import platform.AVFoundation.loadedTimeRanges
import platform.AVFoundation.pause
import platform.AVFoundation.play
import platform.AVFoundation.prerollAtRate
import platform.AVFoundation.rate
import platform.AVFoundation.reasonForWaitingToPlay
import platform.AVFoundation.removeTimeObserver
import platform.AVFoundation.replaceCurrentItemWithPlayerItem
import platform.AVFoundation.seekToTime
import platform.AVFoundation.status
import platform.AVFoundation.timeControlStatus
import platform.AVFoundation.volume
import platform.CoreGraphics.CGSizeMake
import platform.CoreMedia.CMTimeGetSeconds
import platform.CoreMedia.CMTimeMake
import platform.CoreMedia.CMTimeMakeWithSeconds
import platform.CoreMedia.CMTimeRangeGetEnd
import platform.CoreMedia.kCMTimeInvalid
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSURL
import platform.Foundation.NSURLErrorDomain
import platform.Foundation.NSURLErrorFileDoesNotExist
import platform.Foundation.NSURLErrorNoPermissionsToReadFile
import platform.Foundation.NSURLErrorTimedOut
import platform.Foundation.NSUnderlyingErrorKey
import platform.Foundation.NSValue
import platform.Foundation.create
import platform.MediaPlayer.MPChangePlaybackPositionCommandEvent
import platform.MediaPlayer.MPMediaItemArtwork
import platform.MediaPlayer.MPMediaItemPropertyAlbumTitle
import platform.MediaPlayer.MPMediaItemPropertyArtist
import platform.MediaPlayer.MPMediaItemPropertyArtwork
import platform.MediaPlayer.MPMediaItemPropertyPlaybackDuration
import platform.MediaPlayer.MPMediaItemPropertyTitle
import platform.MediaPlayer.MPNowPlayingInfoCenter
import platform.MediaPlayer.MPNowPlayingInfoPropertyElapsedPlaybackTime
import platform.MediaPlayer.MPNowPlayingInfoPropertyMediaType
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackQueueCount
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackQueueIndex
import platform.MediaPlayer.MPNowPlayingInfoPropertyPlaybackRate
import platform.MediaPlayer.MPRemoteCommand
import platform.MediaPlayer.MPRemoteCommandCenter
import platform.MediaPlayer.MPRemoteCommandHandlerStatusCommandFailed
import platform.MediaPlayer.MPRemoteCommandHandlerStatusSuccess
import platform.UIKit.UIImage
import platform.darwin.NSObjectProtocol
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.time.TimeSource

private const val ENGINE_SAMPLE_MS = 1_000L
private const val ENGINE_UI_SAMPLE_MS = 250L

// The next song must be mixed in this long before the point where the engine waits for it.
private const val ENGINE_NEXT_DEADLINE_MS = 5_000L

internal sealed interface IosPlaybackOverlapEvent {
    val outgoing: Pair<Long, SongItem>
    val incoming: Pair<Long, SongItem>

    data class Started(
        override val outgoing: Pair<Long, SongItem>,
        override val incoming: Pair<Long, SongItem>,
    ) : IosPlaybackOverlapEvent

    data class Finished(
        override val outgoing: Pair<Long, SongItem>,
        override val incoming: Pair<Long, SongItem>,
    ) : IosPlaybackOverlapEvent

    data class Cancelled(
        override val outgoing: Pair<Long, SongItem>,
        override val incoming: Pair<Long, SongItem>,
        val resumed: Pair<Long, SongItem>,
    ) : IosPlaybackOverlapEvent
}

@OptIn(ExperimentalForeignApi::class)
class MusicPlayer internal constructor(
    initialPlayer: AVPlayer? = null,
    private val activateAudioSession: () -> Unit = { AVAudioSession.sharedInstance().setActive(true, error = null) },
    private val outputVolume: () -> Float,
    private val animatedArtworkService: AnimatedArtworkService = AnimatedArtworkService(GlobalYouTube.client),
) {
    constructor(
        animatedArtworkService: AnimatedArtworkService = AnimatedArtworkService(GlobalYouTube.client),
    ) : this(
        outputVolume = { AVAudioSession.sharedInstance().outputVolume },
        animatedArtworkService = animatedArtworkService,
    )

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var playbackReporter = YouTubePlaybackReporter(scope, GlobalYouTubeRepository.instance)

    private var player: AVPlayer = initialPlayer ?: newPlayer()
    internal var playbackCache: IosPlaybackCache? = null
    internal var onRemotePlay: (() -> Boolean)? = null
    internal var onRemotePause: (() -> Boolean)? = null
    internal val sabrPreparationFailures = MutableSharedFlow<IosAudioCaptureFailure>(extraBufferCapacity = 8)
    private val playbackCommandEvents = MutableStateFlow(0L)
    internal val playbackCommands = playbackCommandEvents.asStateFlow()
    internal var audioCaptureFailure: IosAudioCaptureFailure? = null
        private set
    private var playbackCapture: IosPlaybackCapture? = null
        set(value) {
            if (field !== value) playbackCache?.release(field)
            field = value
        }
    private var preparedPlayback: PreparedPlayback? = null
    private var crossfadeStartMs: Long? = null
    private var crossfadeEndMs: Long? = null
    private var crossfadeAwaitingIncoming = false
    private var crossfadeOutgoingInstance: Pair<Long, SongItem>? = null
    private var crossfadeIncomingInstance: Pair<Long, SongItem>? = null
    private var crossfadePlaybackReporter: YouTubePlaybackReporter? = null
    private val crossfadeReportingActiveFlow = MutableStateFlow(false)
    internal val isCrossfadeReportingActive: StateFlow<Boolean> = crossfadeReportingActiveFlow.asStateFlow()
    private val crossfadeCacheInstanceFlow = MutableStateFlow<Pair<Long, SongItem>?>(null)
    internal val crossfadeCacheInstance: StateFlow<Pair<Long, SongItem>?> = crossfadeCacheInstanceFlow.asStateFlow()
    private val crossfadeReportingEvents = MutableSharedFlow<IosPlaybackOverlapEvent>(extraBufferCapacity = 8)
    internal val playbackOverlapEvents: SharedFlow<IosPlaybackOverlapEvent> = crossfadeReportingEvents.asSharedFlow()
    private val completedPlaybackInstanceEvents = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    internal val completedPlaybackInstances: SharedFlow<Long> = completedPlaybackInstanceEvents.asSharedFlow()
    private var silenceAnalysisJob: Job? = null
    private var silenceMapSongId: String? = null
    private var silenceMapPlaybackInstanceId: Long? = null
    private var silenceIntervals: List<SilenceInterval> = emptyList()
    private var lastSilenceSkipEndMs = 0L
    private var nextPlaybackInstanceId = 0L
    private var playbackInstanceId = 0L
    private val sampleChanges = Channel<Unit>(Channel.CONFLATED)
    private var playbackObservation: IosPlaybackObservation? = null
    private var loadedRangesDirty = true
    private var loadedRanges = emptyList<Pair<Long, Long>>()
    private var uiObserving = false
    private var isPositionSeekPending = false
    private var volumeObservation: IosKeyValueObservation? = null
    private var stopAfterSongFade = false
    internal val sleepTimerProgress = MutableSharedFlow<Pair<Long, Long>>(replay = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    internal fun setUiObserving(observing: Boolean) {
        uiObserving = observing
        sampleChanges.trySend(Unit)
    }

    internal fun setStopAfterSongFade(enabled: Boolean) {
        if (stopAfterSongFade == enabled) return
        stopAfterSongFade = enabled
        sampleChanges.trySend(Unit)
    }

    internal fun currentPositionMs(): Long = nativePositionMs().coerceAtMost(_duration.value.takeIf { it > 0L } ?: Long.MAX_VALUE)

    private fun nativePositionMs(): Long {
        if (engineActive) {
            val output = IosBufferedAudio.output
            return if (engineLoaded && output != null) (output.currentSeconds() * 1000).roundToLong() else _currentPosition.value
        }
        if (isResourceReloadSeekPending || isPositionSeekPending || player.currentItem == null) {
            return _currentPosition.value
        }
        val seconds = CMTimeGetSeconds(player.currentTime())
        return if (seconds.isFinite() && seconds >= 0.0) {
            (seconds * 1000).roundToLong()
        } else {
            _currentPosition.value
        }
    }

    internal var failedPlaybackCategory = PlaybackFailureCategory.UNKNOWN
        private set
    internal var failedPlaybackWanted = false
        private set

    internal var wantsPlayback = false
        private set(value) {
            field = value
            sampleChanges.trySend(Unit)
        }
    private var wasPlayingBeforeInterruption = false
    private var pendingInterruptionRecovery = false
    private val pauseOnMute = PauseOnMuteController()
    private val itemStateObserverTokens = mutableListOf<NSObjectProtocol>()
    private var endObserverToken: NSObjectProtocol? = null
    private var failObserverToken: NSObjectProtocol? = null
    private var interruptionObserverToken: NSObjectProtocol? = null
    private var routeChangeObserverToken: NSObjectProtocol? = null
    private var outputRendersAhead = false
    private var engineActive = false
    private var engineLoaded = false
    private var engineFinishing = false
    private var engineLastRendering: Boolean? = null
    private var engineStartPositionMs = 0L
    private var engineFailedInstanceId = 0L
    private var nextEngineTrackId = 0L
    private var engineCurrent: EngineTrack? = null
    private var engineNext: EngineNext? = null
    private var engineLoadJob: Job? = null
    private var engineTicker: Job? = null
    internal val rendersAheadOutput: Boolean get() = outputRendersAhead
    private var currentMixer: IosCrossfadeMixer? = null
    private var renderedCrossfadePrepared: PreparedPlayback? = null
    private var renderedCrossfadeJob: Job? = null
    private var queuedHandover: QueuedHandover? = null
    private var retiredPreparedPlayer: AVPlayer? = null
    private var handoverStallWatch: TimeSource.Monotonic.ValueTimeMark? = null
    private val remoteTargets = mutableListOf<Pair<MPRemoteCommand, Any>>()
    private var publishedDurationMs = -1L
    private var metadataDurationSeconds: Long? = null
    private var artworkJob: Job? = null
    private var animatedArtworkJob: Job? = null
    private var hasActiveNowPlayingSession = false
    private var nowPlayingArtwork: MPMediaItemArtwork? = null
    private var nowPlayingArtworkImage: UIImage? = null
    private var nowPlayingAnimatedArtwork: Map<String, Any> = emptyMap()
    private var activeAnimatedArtworkIds: Set<String> = emptySet()
    private var animatedArtworkAlbumId: String? = null
    private var animatedArtworkSettingsKey: List<Any>? = null
    private var didEmitEof = false
    private var pendingEofPlaybackInstanceId: Long? = null
    private var isQueueTransitionPending = false
    private var resourceReloadGeneration = 0L
    private var isResourceReloadSeekPending = false
    private var audioProcessingReady = true
    private var audioTapInstalled = false
    private var audioTapGain = MutableStateFlow(1f)
    private val activePitchAvailability = MutableStateFlow(MutableStateFlow(false))

    @OptIn(ExperimentalCoroutinesApi::class)
    val isPitchProcessingAvailable: StateFlow<Boolean> =
        activePitchAvailability
            .flatMapLatest {
                it
            }.stateIn(scope, SharingStarted.Eagerly, false)

    private data class PreparedPlayback(
        val song: SongItem,
        var resource: PlaybackResource,
        val player: AVPlayer,
        val item: AVPlayerItem,
        val asset: AVAsset,
        val queueIndex: Int,
        val capture: IosPlaybackCapture? = null,
        var audioProcessingReady: Boolean = true,
        var audioTapInstalled: Boolean = false,
        val audioTapGain: MutableStateFlow<Float> = MutableStateFlow(1f),
        val pitchAvailability: MutableStateFlow<Boolean> = MutableStateFlow(canUseIosAudioProcessingTap(resource, resource.url)),
        var observations: List<IosKeyValueObservation> = emptyList(),
        var positionObserver: Any? = null,
        val mixer: IosCrossfadeMixer = IosCrossfadeMixer(),
    ) {
        fun closeObservations() {
            observations.forEach { it.close() }
            observations = emptyList()
            positionObserver?.let(player::removeTimeObserver)
            positionObserver = null
        }
    }

    // The rest of the next song, queued behind the current song whose end already carries its opening.
    private class QueuedHandover(
        val prepared: PreparedPlayback,
        val item: AVPlayerItem,
        val mixer: IosCrossfadeMixer,
        val audioTapInstalled: Boolean,
        val outgoingItem: AVPlayerItem,
        val outgoingMixer: IosCrossfadeMixer,
        val mix: IosCrossfadeMix,
    ) {
        val fadeStartSeconds: Double get() = mix.startFrame.toDouble() / mix.sampleRate
        val startTime get() = CMTimeMake(mix.frames.toLong(), mix.sampleRate)
        var startChecked = false
    }

    private data class ResourceReloadFallback(
        val item: AVPlayerItem,
        val resource: PlaybackResource?,
        val metadataDurationSeconds: Long?,
        val durationMs: Long,
        val audioTapInstalled: Boolean,
        val audioTapGain: MutableStateFlow<Float>,
        val pitchAvailability: MutableStateFlow<Boolean>,
        val capture: IosPlaybackCapture?,
        val mixer: IosCrossfadeMixer?,
    )

    private var resourceReloadFallback: ResourceReloadFallback? = null
        set(value) {
            if (field !== value) playbackCache?.release(field?.capture)
            field = value
        }

    private val _currentSong = MutableStateFlow<SongItem?>(null)
    val currentSong: StateFlow<SongItem?> = _currentSong.asStateFlow()
    private val playbackInstanceFlow = MutableStateFlow<Pair<Long, SongItem>?>(null)
    internal val playbackInstance: StateFlow<Pair<Long, SongItem>?> = playbackInstanceFlow.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _isWaitingToPlay = MutableStateFlow(false)
    val isWaitingToPlay: StateFlow<Boolean> = _isWaitingToPlay.asStateFlow()

    private val _volume = MutableStateFlow(1f)
    val volume: StateFlow<Float> = _volume.asStateFlow()
    private var sleepTimerGain: Float = 1f

    fun setSleepTimerGain(gain: Float) {
        sleepTimerGain = gain.coerceIn(0f, 1f)
        applyPlaybackVolume()
    }

    private val _playbackSpeed = MutableStateFlow(normalizePlaybackTempo(Settings.shared.playbackSpeed) ?: 1f)
    val playbackSpeed: StateFlow<Float> = _playbackSpeed.asStateFlow()
    private val _playbackPitch = MutableStateFlow(normalizePlaybackTempo(Settings.shared.playbackPitch) ?: 1f)
    val playbackPitch: StateFlow<Float> = _playbackPitch.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _bufferedPosition = MutableStateFlow(0L)
    val bufferedPosition: StateFlow<Long> = _bufferedPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _currentPlaybackResource = MutableStateFlow<PlaybackResource?>(null)
    val currentPlaybackResource: StateFlow<PlaybackResource?> = _currentPlaybackResource.asStateFlow()

    private val transitionRequestsFlow = MutableSharedFlow<SongItem>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val transitionRequests: SharedFlow<SongItem> = transitionRequestsFlow.asSharedFlow()

    private val _queuePlaybackRequests =
        MutableSharedFlow<QueuePlaybackRequest>(
            replay = 0,
            extraBufferCapacity = 64,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val queuePlaybackRequests: SharedFlow<QueuePlaybackRequest> = _queuePlaybackRequests.asSharedFlow()

    private val nextTrackRequestFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val nextTrackRequests: SharedFlow<Unit> = nextTrackRequestFlow.asSharedFlow()
    private val previousTrackRequestFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val previousTrackRequests: SharedFlow<Unit> = previousTrackRequestFlow.asSharedFlow()
    private val seekRequestFlow =
        MutableSharedFlow<Pair<Long, Boolean>>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal val seekRequests: SharedFlow<Pair<Long, Boolean>> = seekRequestFlow.asSharedFlow()

    private var _latestQueuePlaybackRequestId: Long = 0L
    val latestQueuePlaybackRequestId: Long
        get() = _latestQueuePlaybackRequestId

    private val _onEOF =
        MutableSharedFlow<Long>(
            replay = 0,
            extraBufferCapacity = 1,
            onBufferOverflow = BufferOverflow.DROP_OLDEST,
        )
    val onEOF: SharedFlow<Long> = _onEOF.asSharedFlow()

    internal var isListenTogetherGuest: () -> Boolean = { false }
    internal var isListenTogetherActive: () -> Boolean = { false }
    private val readinessFlow = MutableStateFlow(PlaybackReadiness.IDLE)
    internal val readiness: StateFlow<PlaybackReadiness> = readinessFlow.asStateFlow()

    private val _loadError = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = _loadError.asStateFlow()

    private val queue = MusicQueue()
    val songQueue: StateFlow<List<SongItem>> = queue.songs
    val currentMediaItemIndex: StateFlow<Int> = queue.currentIndex

    var videoEnabled: Boolean = false
    var videoFrameListener: ((Any) -> Unit)? = null

    val isShuffleEnabled: Boolean
        get() = queue.isShuffled

    init {
        configureAudioSession(activate = false)
        observeAudioSessionNotifications()
        configureRemoteCommands()

        scope.launch {
            snapshotFlow { Settings.shared.audioNormalization to Settings.shared.loudnessLevel }.distinctUntilChanged().collect {
                applyPlaybackVolume()
            }
        }
        scope.launch {
            snapshotFlow { Triple(Settings.shared.crossfadeEnabled, Settings.shared.crossfadeDuration, Settings.shared.crossfadeGapless) }
                .distinctUntilChanged()
                .collect { (enabled, _, _) ->
                    if (!enabled) cancelActiveCrossfade()
                    sampleChanges.trySend(Unit)
                }
        }
        scope.launch {
            combine(
                snapshotFlow { Settings.shared.pauseOnMute },
                _isPlaying,
                pauseOnMute.isPausedByMute,
            ) { enabled, playing, pausedByMute ->
                enabled to (playing || pausedByMute)
            }.distinctUntilChanged().collectLatest { (enabled, active) ->
                if (!enabled) {
                    pauseOnMute.reset()
                } else if (active) {
                    val observation =
                        IosKeyValueObservation(AVAudioSession.sharedInstance(), listOf("outputVolume"), scope) {
                            outputVolumeChanged()
                        }
                    volumeObservation = observation
                    try {
                        pauseOnMute.reset(muted = outputVolume() <= 0f)
                        awaitCancellation()
                    } finally {
                        observation.close()
                        if (volumeObservation === observation) volumeObservation = null
                    }
                }
            }
        }
        scope.launch {
            snapshotFlow { Settings.shared.skipSilence }.distinctUntilChanged().collect { enabled ->
                if (enabled) {
                    val song = _currentSong.value
                    val resource = _currentPlaybackResource.value
                    if (song != null && resource != null) startSilenceAnalysis(song, resource)
                } else {
                    silenceAnalysisJob?.cancel()
                    silenceAnalysisJob = null
                    silenceMapSongId = null
                    silenceMapPlaybackInstanceId = null
                    silenceIntervals = emptyList()
                }
                sampleChanges.trySend(Unit)
            }
        }
        scope.launch {
            combine(songQueue, currentMediaItemIndex) { _, _ -> Unit }.collect { sampleChanges.trySend(Unit) }
        }
        scope.launch {
            var initialized = false
            combine(
                snapshotFlow { nowPlayingAnimatedArtworkSettingsKey() },
                PlaybackNetworkStateStore.state,
            ) { key, network -> key to Settings.shared.isAnimatedArtworkAllowedOnNetwork(network) }
                .distinctUntilChanged()
                .collect { (_, allowed) ->
                    if (!initialized) {
                        initialized = true
                        return@collect
                    }
                    if (!hasActiveNowPlayingSession) return@collect
                    val song = _currentSong.value ?: return@collect
                    if (!allowed || !isNowPlayingAnimatedArtworkEnabled()) {
                        clearNowPlayingAnimatedArtwork(updateInfo = true)
                    } else {
                        loadNowPlayingAnimatedArtwork(song, forceReload = true)
                    }
                }
        }
        scope.launch {
            var lastPublishedRendering: Boolean? = null
            for (signal in sampleChanges) {
                if (_currentSong.value == null) continue
                if (engineActive) {
                    sampleEngine()
                    continue
                }
                queuedHandover?.let { handover ->
                    when (player.currentItem) {
                        handover.item -> {
                            notifyPlaybackEnded()
                        }

                        // The queued item failed, so the queue ran out; change songs without the mixed handover.
                        null -> {
                            cancelRenderedCrossfade(flush = false)
                            notifyPlaybackEnded()
                        }

                        else -> {
                            Unit
                        }
                    }
                }
                val activePlayer = player
                handoverStallWatch?.let { watch ->
                    if (watch.elapsedNow().inWholeMilliseconds > RENDERED_CROSSFADE_STALL_WATCH_MS) {
                        handoverStallWatch = null
                    } else if (activePlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate) {
                        handoverStallWatch = null
                        PlaybackEventLog.info(
                            PlaybackEventKind.PLAYER,
                            "Playback waited after the crossfade",
                            _currentSong.value?.id,
                            details =
                                mapOf(
                                    "afterMs" to watch.elapsedNow().inWholeMilliseconds.toString(),
                                    "reason" to (activePlayer.reasonForWaitingToPlay ?: "none"),
                                ),
                        )
                    }
                }
                val isRendering = activePlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying
                _isWaitingToPlay.value = activePlayer.timeControlStatus == AVPlayerTimeControlStatusWaitingToPlayAtSpecifiedRate
                val rawCurrentSec = CMTimeGetSeconds(activePlayer.currentTime())
                val currentSec = if (rawCurrentSec.isFinite() && rawCurrentSec >= 0.0) rawCurrentSec else null
                val currentItem = activePlayer.currentItem
                if (currentItem != null) {
                    if (currentItem.status == AVPlayerItemStatusFailed) {
                        handlePlaybackFailed()
                    } else {
                        readinessFlow.value =
                            if (currentItem.status ==
                                AVPlayerItemStatusReadyToPlay
                            ) {
                                PlaybackReadiness.READY
                            } else {
                                PlaybackReadiness.BUFFERING
                            }
                        if (currentItem.status == AVPlayerItemStatusReadyToPlay && isRendering) resourceReloadFallback = null
                        val durSec = CMTimeGetSeconds(currentItem.duration)
                        val actualDurMs = if (durSec.isFinite() && durSec > 0) (durSec * 1000).toLong() else 0L
                        val durationMs = updatePlaybackDuration(actualDurMs)
                        val nativeEndMs = correctedNativeDurationMs(durationMs, actualDurMs)
                        val currentMs = currentSec?.let { (it * 1000).roundToLong() } ?: 0L
                        if (loadedRangesDirty) {
                            loadedRangesDirty = false
                            loadedRanges =
                                currentItem.loadedTimeRanges.mapNotNull { value ->
                                    val range = (value as? NSValue)?.CMTimeRangeValue ?: return@mapNotNull null
                                    val start = range.useContents { CMTimeGetSeconds(start.readValue()) }
                                    val end = CMTimeGetSeconds(CMTimeRangeGetEnd(range))
                                    if (start.isFinite() && end.isFinite() && start >= 0.0 && end >= start) {
                                        (start * 1000).toLong() to (end * 1000).toLong()
                                    } else {
                                        null
                                    }
                                }
                        }
                        _bufferedPosition.value = loadedPlaybackBufferEndMs(currentMs, durationMs, loadedRanges)
                        if (currentSec != null && !isResourceReloadSeekPending && !isPositionSeekPending) {
                            _currentPosition.value = currentMs.coerceAtMost(_duration.value.takeIf { it > 0L } ?: Long.MAX_VALUE)
                            skipDetectedSilence(currentMs)
                            if (!isPositionSeekPending) updatePreparedPlayback(currentMs, nativeEndMs.takeIf { it > 0L } ?: durationMs)
                            if (player == activePlayer && nativeEndMs != actualDurMs && currentMs >= nativeEndMs) {
                                notifyPlaybackEnded()
                            }
                        }
                    }
                }

                val currentlyRendering =
                    if (player == activePlayer) isRendering else player.timeControlStatus == AVPlayerTimeControlStatusPlaying
                if (lastPublishedRendering != currentlyRendering) {
                    lastPublishedRendering = currentlyRendering
                    if (wantsPlayback || !currentlyRendering) updateNowPlayingInfo()
                }

                val overlap = crossfadeIncomingInstance?.takeIf { crossfadeReportingActiveFlow.value }
                val overlapPlayer = preparedPlayback?.takeIf { overlap != null }?.player
                val overlapPositionSeconds = overlapPlayer?.let { CMTimeGetSeconds(it.currentTime()) }
                if (overlap != null && overlapPlayer != null) {
                    playbackReporter.onPlaybackSample(
                        playbackInstanceId = requireNotNull(crossfadeOutgoingInstance).first,
                        resource = _currentPlaybackResource.value,
                        positionMs = _currentPosition.value,
                        isRendering = currentlyRendering,
                        wantsPlayback = wantsPlayback,
                        playbackSpeed = _playbackSpeed.value,
                    )
                    requireNotNull(crossfadePlaybackReporter).onPlaybackSample(
                        playbackInstanceId = overlap.first,
                        resource = preparedPlayback?.resource,
                        positionMs =
                            overlapPositionSeconds
                                ?.takeIf { it.isFinite() && it >= 0.0 }
                                ?.let { (it * 1000).toLong() }
                                ?: 0L,
                        isRendering = overlapPlayer.timeControlStatus == AVPlayerTimeControlStatusPlaying,
                        wantsPlayback = wantsPlayback,
                        playbackSpeed = _playbackSpeed.value,
                    )
                } else {
                    playbackReporter.onPlaybackSample(
                        playbackInstanceId = playbackInstanceId,
                        resource = _currentPlaybackResource.value,
                        positionMs = _currentPosition.value,
                        isRendering = currentlyRendering,
                        wantsPlayback = wantsPlayback,
                        playbackSpeed = _playbackSpeed.value,
                    )
                }
                sleepTimerProgress.tryEmit(_currentPosition.value to _duration.value)
                updatePlaybackObservation()
            }
        }
    }

    // A queue player can continue gaplessly into a queued item, which routes that render ahead need for crossfades.
    private fun newPlayer(): AVPlayer =
        AVQueuePlayer().apply {
            automaticallyWaitsToMinimizeStalling = true
            actionAtItemEnd = AVPlayerActionAtItemEndPause
        }

    internal fun updatePlaybackDuration(nativeDurationMs: Long): Long {
        val durationMs = preferredPlaybackDurationMs(metadataDurationSeconds, nativeDurationMs)
        if (durationMs <= 0L) return durationMs
        _duration.value = durationMs
        if (publishedDurationMs != durationMs) updateNowPlayingInfo()
        if (metadataDurationSeconds == null && nativeDurationMs > 0L && !isQueueTransitionPending &&
            queue.currentItem()?.id == _currentSong.value?.id
        ) {
            queue.updateCurrentDuration((durationMs + 999L) / 1000L)?.let { updatedSong ->
                _currentSong.value = updatedSong
                playbackInstanceFlow.value =
                    playbackInstanceFlow.value?.let { instance ->
                        if (instance.second.id == updatedSong.id) instance.first to updatedSong else instance
                    }
            }
        }
        return durationMs
    }

    private fun configureAudioSession(activate: Boolean = true) {
        val _ =
            runCatching {
                val session = AVAudioSession.sharedInstance()
                // Reapplying the category to an active session can reconfigure the audio route on resume.
                if (session.category != AVAudioSessionCategoryPlayback) {
                    session.setCategory(AVAudioSessionCategoryPlayback, error = null)
                }
                if (activate) {
                    activateAudioSession()
                    logAudioSession("iOS audio session activated")
                }
            }
    }

    private fun logAudioSession(
        message: String,
        reason: String? = null,
    ) {
        val session = AVAudioSession.sharedInstance()
        PlaybackEventLog.info(
            PlaybackEventKind.PLAYER,
            message,
            details =
                buildMap {
                    put("category", session.category.orEmpty())
                    put("mode", session.mode.orEmpty())
                    put("categoryOptions", session.categoryOptions.toString())
                    put(
                        "outputPorts",
                        session.currentRoute.outputs
                            .filterIsInstance<AVAudioSessionPortDescription>()
                            .joinToString(",") { it.portType.orEmpty() },
                    )
                    put(
                        "inputPorts",
                        session.currentRoute.inputs
                            .filterIsInstance<AVAudioSessionPortDescription>()
                            .joinToString(",") { it.portType.orEmpty() },
                    )
                    put("sessionSampleRate", session.sampleRate.toString())
                    put("ioBufferDuration", session.IOBufferDuration.toString())
                    reason?.let { put("routeChangeReason", it) }
                },
        )
    }

    private fun observeAudioSessionNotifications() {
        val center = NSNotificationCenter.defaultCenter
        outputRendersAhead = currentOutputRendersAhead()
        interruptionObserverToken =
            center.addObserverForName(
                name = AVAudioSessionInterruptionNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { notification ->
                val userInfo = notification?.userInfo ?: return@addObserverForName
                val typeNumber = userInfo[AVAudioSessionInterruptionTypeKey] as? NSNumber ?: return@addObserverForName
                if (typeNumber.unsignedLongValue == AVAudioSessionInterruptionTypeBegan) {
                    val pausedPending = onRemotePause?.invoke() == true
                    if (wantsPlayback) {
                        pause()
                        wasPlayingBeforeInterruption = true
                    } else if (pausedPending) {
                        wasPlayingBeforeInterruption = true
                        pendingInterruptionRecovery = true
                    }
                } else if (typeNumber.unsignedLongValue == AVAudioSessionInterruptionTypeEnded) {
                    val optionsNumber = userInfo[AVAudioSessionInterruptionOptionKey] as? NSNumber
                    val options = optionsNumber?.unsignedLongValue ?: 0UL
                    val shouldResume = (options and AVAudioSessionInterruptionOptionShouldResume) != 0UL
                    if (wasPlayingBeforeInterruption) {
                        wasPlayingBeforeInterruption = false
                        pendingInterruptionRecovery = false
                        if (shouldResume && onRemotePlay?.invoke() != true) {
                            resume()
                        }
                    }
                }
            }

        routeChangeObserverToken =
            center.addObserverForName(
                name = AVAudioSessionRouteChangeNotification,
                `object` = null,
                queue = NSOperationQueue.mainQueue,
            ) { notification ->
                val userInfo = notification?.userInfo ?: return@addObserverForName
                val reasonNumber = userInfo[AVAudioSessionRouteChangeReasonKey] as? NSNumber ?: return@addObserverForName
                logAudioSession("iOS audio route changed", reasonNumber.unsignedLongValue.toString())
                val rendersAhead = currentOutputRendersAhead()
                if (rendersAhead != outputRendersAhead) {
                    outputRendersAhead = rendersAhead
                    if (rendersAhead) cancelActiveCrossfade() else cancelRenderedCrossfade(flush = true)
                    switchPlaybackOutputPath()
                }
                sampleChanges.trySend(Unit)
                if (reasonNumber.unsignedLongValue == AVAudioSessionRouteChangeReasonOldDeviceUnavailable) {
                    wasPlayingBeforeInterruption = false
                    pendingInterruptionRecovery = false
                    val _ = onRemotePause?.invoke()
                    if (wantsPlayback) {
                        pause()
                    }
                }
            }
    }

    fun play(
        song: SongItem,
        url: String,
    ) {
        play(song, url, emptyMap(), resource = null)
    }

    private fun play(
        song: SongItem,
        url: String,
        headers: Map<String, String>,
        resource: PlaybackResource?,
        preservePlaybackInstance: Boolean = false,
        startPlaying: Boolean = true,
        startPositionMs: Long = 0L,
    ): Boolean {
        pauseOnMute.cancelResume()
        val wasPlaying = wantsPlayback
        val positionMs = if (preservePlaybackInstance) currentPositionMs() else startPositionMs.coerceAtLeast(0L)
        // A song moving between AVPlayer and the engine keeps the next song it had prepared.
        val nextHandoff =
            if (preservePlaybackInstance) {
                engineNext?.let { Triple(it.song, it.resource, it.queueIndex) }
                    ?: preparedPlayback?.let { Triple(it.song, it.resource, it.queueIndex) }
            } else {
                null
            }
        stopBufferedEngine()
        if (!preservePlaybackInstance) _loadError.value = null

        val nsUrl =
            NSURL.URLWithString(url) ?: run {
                if (!preservePlaybackInstance) _loadError.value = "invalid-playback-url"
                return false
            }
        if (preservePlaybackInstance) _loadError.value = null
        audioCaptureFailure = null
        cancelRenderedCrossfade(flush = false)
        releaseRetiredPreparedPlayer()
        val reusablePrepared =
            preparedPlayback?.takeIf {
                !preservePlaybackInstance && it.song.id == song.id && it.resource.url == url &&
                    it.resource.headers == headers
            }

        if (!preservePlaybackInstance) {
            silenceAnalysisJob?.cancel()
            silenceAnalysisJob = null
            silenceMapSongId = null
            silenceMapPlaybackInstanceId = null
            silenceIntervals = emptyList()
            resourceReloadGeneration++
            isResourceReloadSeekPending = false
            resourceReloadFallback = null
            if (reusablePrepared != null) {
                reusablePrepared.closeObservations()
                reusablePrepared.player.pause()
                preparedPlayback = null
                crossfadeStartMs = null
                crossfadeEndMs = null
                crossfadeAwaitingIncoming = false
            } else {
                cancelPreparedPlayback()
            }
            finishPlaybackReporting()
            cleanupItemObservers()
            playbackInstanceId = ++nextPlaybackInstanceId
            playbackInstanceFlow.value = playbackInstanceId to song
            _currentPosition.value = positionMs
        } else {
            if (resourceReloadFallback == null) {
                player.currentItem?.let { previousItem ->
                    resourceReloadFallback =
                        ResourceReloadFallback(
                            item = previousItem,
                            resource = _currentPlaybackResource.value,
                            metadataDurationSeconds = metadataDurationSeconds,
                            durationMs = _duration.value,
                            audioTapInstalled = audioTapInstalled,
                            audioTapGain = audioTapGain,
                            pitchAvailability = activePitchAvailability.value,
                            capture = playbackCapture?.also { it.users++ },
                            mixer = currentMixer,
                        )
                }
            }
            cleanupItemObservers()
            isResourceReloadSeekPending = false
        }
        readinessFlow.value = PlaybackReadiness.BUFFERING
        _currentPlaybackResource.value = resource
        _currentSong.value = song
        metadataDurationSeconds = song.duration?.takeIf { it > 0L } ?: resource?.durationSeconds?.takeIf { it > 0L }
        _duration.value = preferredPlaybackDurationMs(metadataDurationSeconds, nativeDurationMs = 0L)
        _bufferedPosition.value = 0L
        publishedDurationMs = -1L
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        if (!preservePlaybackInstance) {
            if (!(pendingInterruptionRecovery && !startPlaying && isQueueTransitionPending)) {
                pendingInterruptionRecovery = false
                wasPlayingBeforeInterruption = false
            }
            loadNowPlayingArtwork(song)
        }

        val capture = if (reusablePrepared != null) reusablePrepared.capture else resource?.let { playbackCache?.acquire(it) }
        if (resource != null && resource.requiresIosAudioCapture && capture == null) {
            audioCaptureFailure = IosAudioCaptureFailure(resource, if (preservePlaybackInstance) wasPlaying else startPlaying)
            val fallback = resourceReloadFallback
            if (preservePlaybackInstance && fallback != null) {
                if (resource.isSabr) sabrPreparationFailures.tryEmit(checkNotNull(audioCaptureFailure))
                restoreReloadFallback(fallback)
            } else {
                _loadError.value = "unsupported-audio-representation"
            }
            return false
        }
        if (resource != null && canUseBufferedEngine(resource)) {
            reusablePrepared?.player?.replaceCurrentItemWithPlayerItem(null)
            if (preparedPlayback != null) cancelPreparedPlayback()
            player.pause()
            player.replaceCurrentItemWithPlayerItem(null)
            resourceReloadFallback = null
            if (playbackCapture === capture) playbackCache?.release(capture) else playbackCapture = capture
            audioTapInstalled = false
            audioTapGain = MutableStateFlow(1f)
            activePitchAvailability.value = MutableStateFlow(false)
            audioProcessingReady = true
            currentMixer = null
            startSilenceAnalysis(song, resource)
            if (preservePlaybackInstance) {
                playbackReporter.onPlaybackRecovered(
                    previousPlaybackInstanceId = playbackInstanceId,
                    playbackInstanceId = playbackInstanceId,
                    positionMs = positionMs,
                    format = resource.itag,
                )
            } else {
                isQueueTransitionPending = false
                pendingInterruptionRecovery = false
                wantsPlayback = startPlaying
                _isPlaying.value = startPlaying
            }
            _currentPosition.value = positionMs
            startEngineTrack(song, resource, capture, positionMs)
            nextHandoff?.let { (nextSong, nextResource, queueIndex) -> prepareNext(nextSong, nextResource, queueIndex) }
            updateNowPlayingInfo()
            return true
        }
        val asset =
            reusablePrepared?.asset ?: capture?.asset ?: AVURLAsset(
                uRL = nsUrl,
                options = headers.takeIf { it.isNotEmpty() }?.let { mapOf("AVURLAssetHTTPHeaderFieldsKey" to it) },
            )
        val playerItem = reusablePrepared?.item ?: AVPlayerItem(asset = asset)
        playerItem.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmSpectral
        if (reusablePrepared != null) {
            val previousPlayer = player
            previousPlayer.pause()
            previousPlayer.replaceCurrentItemWithPlayerItem(null)
            player = reusablePrepared.player
            preparedPlayback = null
            val generation = resourceReloadGeneration
            isPositionSeekPending = true
            player.seekToTime(
                CMTimeMakeWithSeconds(0.0, 600),
                toleranceBefore = CMTimeMakeWithSeconds(0.0, 600),
                toleranceAfter = CMTimeMakeWithSeconds(0.0, 600),
            ) {
                if (generation == resourceReloadGeneration) {
                    isPositionSeekPending = false
                    sampleChanges.trySend(Unit)
                }
            }
        } else {
            player.actionAtItemEnd = AVPlayerActionAtItemEndPause
            player.replaceCurrentItemWithPlayerItem(playerItem)
        }
        if (playbackCapture === capture) playbackCache?.release(capture) else playbackCapture = capture
        audioTapInstalled = reusablePrepared?.audioTapInstalled ?: false
        audioTapGain = reusablePrepared?.audioTapGain ?: MutableStateFlow(1f)
        activePitchAvailability.value = reusablePrepared?.pitchAvailability ?: MutableStateFlow(canUseIosAudioProcessingTap(resource, url))
        audioProcessingReady = reusablePrepared?.audioProcessingReady ?: !canUseIosAudioProcessingTap(resource, url)
        val mixer = reusablePrepared?.mixer ?: IosCrossfadeMixer()
        currentMixer = mixer
        if (reusablePrepared == null && !audioProcessingReady) {
            installIosAudioProcessingTap(
                scope,
                asset,
                playerItem,
                audioTapGain,
                playbackPitch,
                activePitchAvailability.value,
                mixer,
            ) { installed ->
                scope.launch(Dispatchers.Main.immediate) {
                    // currentItem may return a different Kotlin wrapper, so compare the native items.
                    if (player.currentItem != playerItem) return@launch
                    audioTapInstalled = installed
                    audioProcessingReady = true
                    applyPlaybackVolume()
                    if (wantsPlayback && !isResourceReloadSeekPending) {
                        configureAudioSession()
                        player.play()
                        if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
                    }
                }
            }
        }
        observePlayerItem(playerItem)
        resource?.let { startSilenceAnalysis(song, it) }
        if (preservePlaybackInstance) {
            playbackReporter.onPlaybackRecovered(
                previousPlaybackInstanceId = playbackInstanceId,
                playbackInstanceId = playbackInstanceId,
                positionMs = positionMs,
                format = resource?.itag,
            )
        }
        if (!preservePlaybackInstance) {
            isQueueTransitionPending = false
            pendingInterruptionRecovery = false
        }
        applyPlaybackVolume()
        if (!preservePlaybackInstance) {
            wantsPlayback = startPlaying
            _isPlaying.value = startPlaying
        }
        if (preservePlaybackInstance || positionMs > 0L) {
            val generation = ++resourceReloadGeneration
            val instanceId = playbackInstanceId
            if (positionMs > 0L) {
                isResourceReloadSeekPending = true
                player.pause()
                val targetTime = CMTimeMakeWithSeconds(positionMs.toDouble() / 1000.0, 600)
                val zeroCMTime = CMTimeMakeWithSeconds(0.0, 600)
                player.seekToTime(targetTime, toleranceBefore = zeroCMTime, toleranceAfter = zeroCMTime) {
                    if (generation == resourceReloadGeneration) {
                        isResourceReloadSeekPending = false
                        sampleChanges.trySend(Unit)
                        if (wantsPlayback && playbackInstanceId == instanceId && audioProcessingReady) {
                            configureAudioSession()
                            player.play()
                            if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
                        }
                    }
                }
            } else if (wasPlaying && audioProcessingReady) {
                configureAudioSession()
                player.play()
                if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
            } else {
                player.pause()
            }
            _currentPosition.value = positionMs
        } else {
            if (startPlaying && audioProcessingReady) {
                configureAudioSession()
                player.play()
                if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
            } else {
                player.pause()
            }
            wantsPlayback = startPlaying
            _isPlaying.value = startPlaying
        }
        nextHandoff?.let { (nextSong, nextResource, queueIndex) -> prepareNext(nextSong, nextResource, queueIndex) }
        updateNowPlayingInfo()
        return true
    }

    internal fun replacePlaybackResource(
        song: SongItem,
        resource: PlaybackResource,
    ): Boolean {
        if (_currentSong.value?.id != song.id || playbackInstanceId == 0L) return false
        cancelActiveCrossfade()
        return play(song, resource.url, resource.headers, resource, preservePlaybackInstance = true)
    }

    internal suspend fun replacePlaybackResourceInBackground(
        song: SongItem,
        resource: PlaybackResource,
        shouldCommit: () -> Boolean,
    ): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (!shouldCommit() || _currentSong.value?.id != song.id) return@withContext false
            val source = player
            val instance = playbackInstanceId
            val prepared = createPreparedPlayback(song, resource, queue.currentIndex.value) ?: return@withContext false
            var committed = false

            fun isCurrent() = shouldCommit() && player === source && playbackInstanceId == instance
            try {
                withTimeoutOrNull(if (resource.isSabr) IOS_SABR_PREPARATION_TIMEOUT_MS else 5_000L) {
                    while (isCurrent() && (prepared.item.status != AVPlayerItemStatusReadyToPlay || !prepared.audioProcessingReady)) {
                        if (prepared.item.status == AVPlayerItemStatusFailed) {
                            return@withTimeoutOrNull false
                        }
                        delay(20L)
                    }
                    var stalled = false

                    fun advancing() = wantsPlayback && !stalled
                    while (isCurrent()) {
                        val playing = advancing()
                        val targetMs = currentPositionMs() + if (playing) 1_000L else 0L
                        val sought =
                            suspendCancellableCoroutine<Boolean> { continuation ->
                                val time = CMTimeMakeWithSeconds(targetMs.toDouble() / 1000.0, 600)
                                val zero = CMTimeMakeWithSeconds(0.0, 600)
                                prepared.player.seekToTime(time, toleranceBefore = zero, toleranceAfter = zero) { finished ->
                                    if (continuation.isActive) continuation.resume(finished)
                                }
                            }
                        if (!sought || !isCurrent()) return@withTimeoutOrNull false
                        val ready =
                            suspendCancellableCoroutine<Boolean> { continuation ->
                                prepared.player.prerollAtRate(_playbackSpeed.value) { finished ->
                                    if (continuation.isActive) continuation.resume(finished)
                                }
                            }
                        if (!ready) return@withTimeoutOrNull false
                        var lastPositionMs = currentPositionMs()
                        var lastProgress = TimeSource.Monotonic.markNow()
                        while (isCurrent() && playing == advancing() && lastPositionMs < targetMs - 20L) {
                            delay(10L)
                            val positionMs = currentPositionMs()
                            if (positionMs != lastPositionMs) {
                                lastPositionMs = positionMs
                                lastProgress = TimeSource.Monotonic.markNow()
                            } else if (lastProgress.elapsedNow() >= WARM_REPLACEMENT_STALL) {
                                stalled = true
                            }
                        }
                        if (!isCurrent()) return@withTimeoutOrNull false
                        if (playing != advancing() || abs(currentPositionMs() - targetMs) > 100L) continue

                        cancelPreparedPlayback()
                        cleanupItemObservers()
                        prepared.closeObservations()
                        source.pause()
                        player = prepared.player
                        if (playbackCapture ===
                            prepared.capture
                        ) {
                            playbackCache?.release(prepared.capture)
                        } else {
                            playbackCapture = prepared.capture
                        }
                        audioProcessingReady = prepared.audioProcessingReady
                        audioTapInstalled = prepared.audioTapInstalled
                        audioTapGain = prepared.audioTapGain
                        activePitchAvailability.value = prepared.pitchAvailability
                        currentMixer = prepared.mixer
                        resourceReloadGeneration++
                        isResourceReloadSeekPending = false
                        resourceReloadFallback = null
                        _currentPosition.value = targetMs
                        _currentPlaybackResource.value = resource
                        _loadError.value = null
                        metadataDurationSeconds = song.duration?.takeIf { it > 0L } ?: resource.durationSeconds?.takeIf { it > 0L }
                        observePlayerItem(prepared.item)
                        playbackReporter.onPlaybackRecovered(instance, instance, targetMs, format = resource.itag)
                        applyPlaybackVolume()
                        if (wantsPlayback) {
                            player.play()
                            if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
                        }
                        source.replaceCurrentItemWithPlayerItem(null)
                        committed = true
                        updateNowPlayingInfo()
                        return@withTimeoutOrNull true
                    }
                    false
                } ?: false
            } finally {
                if (!committed) {
                    if (resource.isSabr && isCurrent() && currentCoroutineContext().isActive) {
                        sabrPreparationFailures.tryEmit(IosAudioCaptureFailure(resource, wantsPlayback, prepared.capture?.failure))
                    }
                    prepared.closeObservations()
                    prepared.player.pause()
                    prepared.player.replaceCurrentItemWithPlayerItem(null)
                    playbackCache?.release(prepared.capture)
                }
            }
        }

    fun play(
        song: SongItem,
        resource: PlaybackResource,
        startPlaying: Boolean = true,
        startPositionMs: Long = 0L,
    ) {
        play(song, resource.url, resource.headers, resource, startPlaying = startPlaying, startPositionMs = startPositionMs)
    }

    fun pause() {
        playbackCommandEvents.update { it + 1 }
        failedPlaybackWanted = false
        _currentPosition.value = currentPositionMs()
        pauseOnMute.cancelResume()
        wasPlayingBeforeInterruption = false
        pendingInterruptionRecovery = false
        cancelActiveCrossfade()
        player.pause()
        if (engineActive) IosBufferedAudio.output?.pause()
        wantsPlayback = false
        _isPlaying.value = false
        playbackReporter.onPlaybackSample(
            playbackInstanceId = playbackInstanceId,
            resource = _currentPlaybackResource.value,
            positionMs = _currentPosition.value,
            isRendering = false,
            wantsPlayback = false,
            playbackSpeed = _playbackSpeed.value,
        )
        updateNowPlayingInfo()
    }

    internal fun suspendForQueueTransition(nextVideoId: String? = null) {
        if (preparedPlayback?.song?.id != nextVideoId) cancelPreparedPlayback()
        if (_currentSong.value?.id != nextVideoId) {
            resourceReloadFallback = null
            if (_currentPlaybackResource.value?.isSabr == true) playbackCapture = null
        }
        pendingEofPlaybackInstanceId = null
        isQueueTransitionPending = true
        pause()
    }

    internal fun cancelQueueTransition() {
        isQueueTransitionPending = false
        pendingInterruptionRecovery = false
    }

    fun resume() {
        playbackCommandEvents.update { it + 1 }
        pauseOnMute.cancelResume()
        if (isQueueTransitionPending) return
        wasPlayingBeforeInterruption = false
        pendingInterruptionRecovery = false
        if (engineActive) {
            val output = IosBufferedAudio.output
            // The engine has nothing left once the last song ended.
            if (_loadError.value != null || output == null || (engineLoaded && output.currentTrackId() < 0L)) {
                _currentSong.value?.let { emitQueuePlayback(it) }
                return
            }
            configureAudioSession()
            if (engineLoaded) output.play()
            wantsPlayback = true
            _isPlaying.value = true
            updateNowPlayingInfo()
            return
        }
        // A queue player that continued into a handed-over song has no item left once that song ends.
        if (_currentPlaybackResource.value == null || _loadError.value != null || player.currentItem == null) {
            _currentSong.value?.let { emitQueuePlayback(it) }
            return
        }
        if (isResourceReloadSeekPending || !audioProcessingReady) {
            wantsPlayback = true
            _isPlaying.value = true
            updateNowPlayingInfo()
            return
        }
        configureAudioSession()
        player.play()
        if (_playbackSpeed.value != 1f) {
            player.rate = _playbackSpeed.value
        }
        wantsPlayback = true
        _isPlaying.value = true
        updateNowPlayingInfo()
    }

    internal fun outputVolumeChanged() {
        if (Settings.shared.pauseOnMute && (_isPlaying.value || pauseOnMute.isPausedByMute.value)) {
            pauseOnMute.onVolumeChanged(
                muted = outputVolume() <= 0f,
                enabled = Settings.shared.pauseOnMute,
                playing = _isPlaying.value,
                pause = ::pause,
                resume = ::resume,
            )
        }
    }

    fun stop() {
        stopBufferedEngine()
        pendingEofPlaybackInstanceId = null
        didEmitEof = false
        pauseOnMute.cancelResume()
        readinessFlow.value = PlaybackReadiness.IDLE
        isQueueTransitionPending = false
        wasPlayingBeforeInterruption = false
        pendingInterruptionRecovery = false
        cancelPreparedPlayback()
        releaseRetiredPreparedPlayer()
        silenceAnalysisJob?.cancel()
        silenceAnalysisJob = null
        silenceMapSongId = null
        silenceMapPlaybackInstanceId = null
        silenceIntervals = emptyList()
        resourceReloadGeneration++
        isResourceReloadSeekPending = false
        resourceReloadFallback = null
        finishPlaybackReporting()
        cleanupItemObservers()
        player.replaceCurrentItemWithPlayerItem(null)
        playbackCapture = null
        _currentPlaybackResource.value = null
        player.pause()
        wantsPlayback = false
        _isPlaying.value = false
        _currentPosition.value = 0L
        hasActiveNowPlayingSession = false
        artworkJob?.cancel()
        artworkJob = null
        nowPlayingArtwork = null
        nowPlayingArtworkImage = null
        clearNowPlayingAnimatedArtwork(updateInfo = false)
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
    }

    fun seekTo(position: Long) {
        playbackCommandEvents.update { it + 1 }
        _currentPosition.value = currentPositionMs()
        sampleChanges.trySend(Unit)
        cancelActiveCrossfade()
        if (engineActive) {
            seekBufferedEngine(position)
            return
        }
        lastSilenceSkipEndMs = 0L
        val resumeAfterReloadSeek = isResourceReloadSeekPending && wantsPlayback
        val seekGeneration = ++resourceReloadGeneration
        val seekPlaybackInstanceId = playbackInstanceId
        isResourceReloadSeekPending = false
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        playbackReporter.onSeek(
            playbackInstanceId = playbackInstanceId,
            fromPositionMs = _currentPosition.value,
            toPositionMs = position,
            continuePlaying = wantsPlayback,
        )
        isPositionSeekPending = true
        val seconds = position.toDouble() / 1000.0
        val targetTime = CMTimeMakeWithSeconds(seconds, 600)
        val zeroCMTime = CMTimeMakeWithSeconds(0.0, 600)
        player.seekToTime(
            targetTime,
            toleranceBefore = zeroCMTime,
            toleranceAfter = zeroCMTime,
        ) { _ ->
            if (seekGeneration == resourceReloadGeneration && seekPlaybackInstanceId == playbackInstanceId) {
                isPositionSeekPending = false
                sampleChanges.trySend(Unit)
                if (resumeAfterReloadSeek && wantsPlayback) {
                    configureAudioSession()
                    player.play()
                }
                if (wantsPlayback && _playbackSpeed.value != 1f) {
                    player.rate = _playbackSpeed.value
                }
            }
        }
        _currentPosition.value = position
        updateNowPlayingInfo()
    }

    fun setVolume(level: Int) {
        _volume.value = level.coerceIn(0, 100).toFloat() / 100f
        applyPlaybackVolume()
    }

    private fun applyPlaybackVolume(positionMs: Long = nativePositionMs()) {
        if (engineActive) {
            // Each song's normalization is part of its mixed audio.
            IosBufferedAudio.output?.setVolume(playbackOutputGain(_volume.value, sleepTimerGain, 1f))
            return
        }
        val normalizationEnabled = Settings.shared.audioNormalization
        val level = Settings.shared.loudnessLevel
        val resource = _currentPlaybackResource.value
        val nextResource = preparedPlayback?.resource
        val currentNormalizationGain =
            playbackNormalizationGain(resource?.loudnessDb, normalizationEnabled, level, resource?.perceptualLoudnessDb)
        val nextNormalizationGain =
            playbackNormalizationGain(nextResource?.loudnessDb, normalizationEnabled, level, nextResource?.perceptualLoudnessDb)
        audioTapGain.value = currentNormalizationGain.coerceAtLeast(1f)
        preparedPlayback?.audioTapGain?.value = nextNormalizationGain.coerceAtLeast(1f)
        // A mixed opening shares the current song's player volume, which already carries its normalization cut.
        currentMixer?.incomingGain = nextNormalizationGain / (currentNormalizationGain.coerceAtMost(1f).takeIf { it > 0f } ?: 1f)
        val progress =
            if (crossfadeStartMs != null && crossfadeEndMs != null) {
                playbackCrossfadeProgress(crossfadeStartMs!!, crossfadeEndMs!!, positionMs)
            } else {
                0f
            }
        val (outgoingGain, incomingGain) = playbackCrossfadeGains(progress)
        val outputGain =
            playbackOutputGain(
                _volume.value,
                sleepTimerGain,
                outgoingGain,
                if (audioTapInstalled) currentNormalizationGain.coerceAtMost(1f) else currentNormalizationGain,
            )
        // Routes that render ahead may discard buffered audio on a volume change, so leave an unchanged volume alone.
        if (player.volume != outputGain) player.volume = outputGain
        val incomingNormalizationGain =
            if (preparedPlayback?.audioTapInstalled ==
                true
            ) {
                nextNormalizationGain.coerceAtMost(1f)
            } else {
                nextNormalizationGain
            }
        preparedPlayback?.player?.volume =
            playbackOutputGain(
                _volume.value,
                sleepTimerGain,
                incomingGain,
                incomingNormalizationGain,
            )
    }

    private fun isNextQueueIndex(index: Int): Boolean {
        val currentIndex = queue.currentIndex.value
        return index == currentIndex + 1 || (index == 0 && currentIndex == queue.songs.value.lastIndex)
    }

    internal fun prepareNext(
        song: SongItem,
        resource: PlaybackResource,
        queueIndex: Int,
    ) {
        if (isListenTogetherActive()) return
        if (queue.songs.value
                .getOrNull(queueIndex)
                ?.id != song.id || !isNextQueueIndex(queueIndex)
        ) {
            return
        }
        if (engineActive) {
            prepareEngineNext(song, resource, queueIndex)
            return
        }
        preparedPlayback?.takeIf { it.song.id == song.id && it.queueIndex == queueIndex }?.let { prepared ->
            // A re-resolved stream gets a fresh URL; replacing the incoming player mid-crossfade cuts the transition.
            if (prepared.resource.url == resource.url || crossfadeStartMs != null || crossfadeAwaitingIncoming) return
        }
        cancelPreparedPlayback()
        preparedPlayback = createPreparedPlayback(song, resource, queueIndex)
    }

    private fun createPreparedPlayback(
        song: SongItem,
        resource: PlaybackResource,
        queueIndex: Int,
    ): PreparedPlayback? {
        val url = NSURL.URLWithString(resource.url) ?: return null
        val capture = playbackCache?.acquire(resource)
        if (resource.requiresIosAudioCapture && capture == null) {
            if (resource.isSabr) sabrPreparationFailures.tryEmit(IosAudioCaptureFailure(resource, wantsPlayback))
            return null
        }
        val asset =
            capture?.asset ?: AVURLAsset(
                uRL = url,
                options =
                    resource.headers.takeIf { it.isNotEmpty() }?.let {
                        mapOf("AVURLAssetHTTPHeaderFieldsKey" to it)
                    },
            )
        val item = AVPlayerItem(asset = asset)
        item.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmSpectral
        val nextPlayer =
            newPlayer().apply {
                replaceCurrentItemWithPlayerItem(item)
                volume = 0f
            }
        val prepared =
            PreparedPlayback(
                song,
                resource,
                nextPlayer,
                item,
                asset,
                queueIndex,
                capture = capture,
                audioProcessingReady = !canUseIosAudioProcessingTap(resource, resource.url),
            )
        prepared.observations =
            listOf(
                IosKeyValueObservation(nextPlayer, listOf("timeControlStatus", "rate"), scope) { sampleChanges.trySend(Unit) },
                IosKeyValueObservation(item, listOf("status", "duration"), scope) { sampleChanges.trySend(Unit) },
            )
        prepared.positionObserver =
            nextPlayer.addPeriodicTimeObserverForInterval(CMTimeMakeWithSeconds(1.0, 1000), null) {
                if (preparedPlayback === prepared && crossfadeReportingActiveFlow.value) sampleChanges.trySend(Unit)
            }
        sampleChanges.trySend(Unit)
        if (!prepared.audioProcessingReady) {
            installIosAudioProcessingTap(
                scope,
                asset,
                item,
                prepared.audioTapGain,
                playbackPitch,
                prepared.pitchAvailability,
                prepared.mixer,
            ) { installed ->
                scope.launch(Dispatchers.Main.immediate) {
                    prepared.audioTapInstalled = installed
                    prepared.audioProcessingReady = true
                    applyPlaybackVolume()
                    if (preparedPlayback === prepared) {
                        sampleChanges.trySend(Unit)
                    }
                    if (player.currentItem == item) {
                        audioTapInstalled = installed
                        audioProcessingReady = true
                        applyPlaybackVolume()
                        if (wantsPlayback && !isResourceReloadSeekPending) {
                            configureAudioSession()
                            player.play()
                            if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
                        }
                    }
                }
            }
        }
        return prepared
    }

    internal fun cancelCrossfadeTransition() {
        cancelPreparedPlayback()
    }

    private fun beginCrossfadeReporting(prepared: PreparedPlayback) {
        if (crossfadeReportingActiveFlow.value) return
        val outgoingSong = _currentSong.value ?: return
        val outgoing =
            playbackInstanceFlow.value?.takeIf { it.first == playbackInstanceId }
                ?: (playbackInstanceId to outgoingSong)
        val incoming = ++nextPlaybackInstanceId to prepared.song
        crossfadeOutgoingInstance = outgoing
        crossfadeIncomingInstance = incoming
        crossfadeCacheInstanceFlow.value = outgoing
        crossfadePlaybackReporter = YouTubePlaybackReporter(scope, GlobalYouTubeRepository.instance)
        playbackInstanceId = incoming.first
        crossfadeReportingActiveFlow.value = true
        crossfadeReportingEvents.tryEmit(IosPlaybackOverlapEvent.Started(outgoing, incoming))
        playbackInstanceFlow.value = incoming
        sampleChanges.trySend(Unit)
    }

    private fun cancelCrossfadeReporting(prepared: PreparedPlayback) {
        val incoming = crossfadeIncomingInstance ?: return
        val outgoing = crossfadeOutgoingInstance ?: return
        val seconds = CMTimeGetSeconds(prepared.player.currentTime())
        val positionMs = if (seconds.isFinite() && seconds >= 0.0) (seconds * 1000).toLong() else 0L
        crossfadePlaybackReporter?.onPlaybackStopped(incoming.first, positionMs)
        prepared.resource = prepared.resource.withFreshClientPlaybackNonce()
        prepared.capture?.bind(prepared.resource)
        crossfadePlaybackReporter = null
        val resumed = outgoing
        playbackInstanceId = resumed.first
        crossfadeOutgoingInstance = null
        crossfadeIncomingInstance = null
        crossfadeReportingEvents.tryEmit(IosPlaybackOverlapEvent.Cancelled(outgoing, incoming, resumed))
        playbackInstanceFlow.value = resumed
        crossfadeReportingActiveFlow.value = false
        crossfadeCacheInstanceFlow.value = null
    }

    private fun cancelActiveCrossfade() {
        val prepared = preparedPlayback ?: return
        if (crossfadeStartMs == null && !crossfadeAwaitingIncoming) return
        cancelCrossfadeReporting(prepared)
        prepared.player.pause()
        prepared.player.seekToTime(
            CMTimeMakeWithSeconds(0.0, 600),
            toleranceBefore = CMTimeMakeWithSeconds(0.0, 600),
            toleranceAfter = CMTimeMakeWithSeconds(0.0, 600),
        )
        crossfadeStartMs = null
        crossfadeEndMs = null
        crossfadeAwaitingIncoming = false
        applyPlaybackVolume()
        sampleChanges.trySend(Unit)
    }

    private fun cancelPreparedPlayback() {
        cancelEngineNext(force = false)
        cancelRenderedCrossfade(flush = true)
        preparedPlayback?.let { prepared ->
            prepared.closeObservations()
            cancelCrossfadeReporting(prepared)
            prepared.player.pause()
            prepared.player.replaceCurrentItemWithPlayerItem(null)
            playbackCache?.release(prepared.capture)
        }
        preparedPlayback = null
        crossfadeStartMs = null
        crossfadeEndMs = null
        crossfadeAwaitingIncoming = false
        applyPlaybackVolume()
        sampleChanges.trySend(Unit)
    }

    private fun prepareRenderedCrossfade(
        prepared: PreparedPlayback,
        durationMs: Long,
    ) {
        queuedHandover?.let { handover ->
            // An item may ignore a seek made before it was attached; it must continue where the mixed opening ends.
            if (!handover.startChecked && handover.item.status == AVPlayerItemStatusReadyToPlay && player.currentItem != handover.item) {
                handover.startChecked = true
                val startTime = handover.startTime
                val queuedSeconds = CMTimeGetSeconds(handover.item.currentTime())
                if (abs(queuedSeconds - CMTimeGetSeconds(startTime)) > RENDERED_CROSSFADE_START_TOLERANCE_SECONDS) {
                    PlaybackEventLog.info(
                        PlaybackEventKind.PLAYER,
                        "Queued song start corrected",
                        handover.prepared.song.id,
                        details =
                            mapOf(
                                "queuedMs" to crossfadeLogMs(queuedSeconds),
                                "expectedMs" to crossfadeLogMs(CMTimeGetSeconds(startTime)),
                            ),
                    )
                    val zero = CMTimeMakeWithSeconds(0.0, 600)
                    handover.item.seekToTime(startTime, toleranceBefore = zero, toleranceAfter = zero)
                }
            }
            return
        }
        if (renderedCrossfadePrepared === prepared) return
        val queuePlayer = player as? AVQueuePlayer ?: return
        val outgoingItem = queuePlayer.currentItem ?: return
        val mixer = currentMixer ?: return
        val sampleRate = mixer.sampleRate
        val channels = mixer.channelCount
        if (sampleRate <= 0 || channels <= 0) return
        val fadeMs = crossfadeDurationMs(prepared, durationMs)
        if (fadeMs < MINIMUM_RENDERED_CROSSFADE_MS) return
        renderedCrossfadePrepared = prepared
        renderedCrossfadeJob =
            scope.launch {
                val frames = (fadeMs * sampleRate / 1000L).toInt()
                val opening =
                    decodeIosAudioOpening(prepared.resource, prepared.capture, frames, sampleRate, channels) ?: run {
                        PlaybackEventLog.warn(PlaybackEventKind.PLAYER, "Crossfade opening could not be decoded", prepared.song.id)
                        return@launch
                    }
                if (!isRenderedCrossfadeCurrent(prepared, queuePlayer, outgoingItem, mixer)) {
                    // Plan again with whatever is current now.
                    if (renderedCrossfadePrepared === prepared) renderedCrossfadePrepared = null
                    return@launch
                }
                val mix = IosCrossfadeMix(0L, frames, sampleRate, channels, opening)
                startRenderedCrossfade(prepared, queuePlayer, outgoingItem, mixer, mix)
            }
    }

    private fun isRenderedCrossfadeCurrent(
        prepared: PreparedPlayback,
        queuePlayer: AVQueuePlayer,
        outgoingItem: AVPlayerItem,
        mixer: IosCrossfadeMixer,
    ): Boolean =
        outputRendersAhead && preparedPlayback === prepared && renderedCrossfadePrepared === prepared && player === queuePlayer &&
            currentMixer === mixer && queuePlayer.currentItem == outgoingItem

    private fun startRenderedCrossfade(
        prepared: PreparedPlayback,
        queuePlayer: AVQueuePlayer,
        outgoingItem: AVPlayerItem,
        mixer: IosCrossfadeMixer,
        opening: IosCrossfadeMix,
    ) {
        val sampleRate = opening.sampleRate
        val positionSeconds = CMTimeGetSeconds(queuePlayer.currentTime())
        val endMs = playbackEndMs()
        if (!positionSeconds.isFinite() || endMs <= 0L) return
        val endFrame = endMs * sampleRate / 1000L
        // Leave time to render the mixed ending again before it is heard.
        val earliestStartFrame = ((positionSeconds + RENDERED_CROSSFADE_LEAD_SECONDS) * sampleRate).roundToLong()
        val startFrame = maxOf(endFrame - opening.frames, earliestStartFrame)
        val frames = (endFrame - startFrame).toInt()
        if (frames * 1000L < MINIMUM_RENDERED_CROSSFADE_MS * sampleRate) {
            PlaybackEventLog.info(PlaybackEventKind.PLAYER, "Crossfade skipped too close to the end", prepared.song.id)
            return
        }
        val mix = IosCrossfadeMix(startFrame, frames, sampleRate, opening.channels, opening.samples)
        val item = AVPlayerItem(asset = prepared.asset)
        item.audioTimePitchAlgorithm = AVAudioTimePitchAlgorithmSpectral
        val zero = CMTimeMakeWithSeconds(0.0, 600)
        // Set the start before the item joins the queue, while it has no player to preroll it.
        item.seekToTime(CMTimeMake(frames.toLong(), sampleRate), toleranceBefore = zero, toleranceAfter = zero)
        val incomingMixer = IosCrossfadeMixer()
        if (!canUseIosAudioProcessingTap(prepared.resource, prepared.resource.url)) {
            queueRenderedHandover(prepared, queuePlayer, outgoingItem, mixer, mix, item, incomingMixer, audioTapInstalled = false)
            return
        }
        installIosAudioProcessingTap(
            scope,
            prepared.asset,
            item,
            prepared.audioTapGain,
            playbackPitch,
            prepared.pitchAvailability,
            incomingMixer,
        ) { installed ->
            scope.launch(Dispatchers.Main.immediate) {
                queueRenderedHandover(prepared, queuePlayer, outgoingItem, mixer, mix, item, incomingMixer, installed)
            }
        }
    }

    private fun queueRenderedHandover(
        prepared: PreparedPlayback,
        queuePlayer: AVQueuePlayer,
        outgoingItem: AVPlayerItem,
        mixer: IosCrossfadeMixer,
        mix: IosCrossfadeMix,
        item: AVPlayerItem,
        incomingMixer: IosCrossfadeMixer,
        audioTapInstalled: Boolean,
    ) {
        if (!isRenderedCrossfadeCurrent(prepared, queuePlayer, outgoingItem, mixer) || queuedHandover != null) return
        if (!queuePlayer.canInsertItem(item, afterItem = outgoingItem)) return
        val handover =
            QueuedHandover(
                prepared,
                item,
                incomingMixer,
                audioTapInstalled,
                outgoingItem,
                mixer,
                mix,
            )
        val renderedEndSeconds = mixer.renderedEndSeconds
        val positionSeconds = CMTimeGetSeconds(queuePlayer.currentTime())
        queuedHandover = handover
        mixer.mix = mix
        applyPlaybackVolume()
        // Ending the current song exactly where the mix ends lets the queued song continue its opening seamlessly.
        outgoingItem.forwardPlaybackEndTime = CMTimeMake(mix.startFrame + mix.frames, mix.sampleRate)
        queuePlayer.actionAtItemEnd = AVPlayerActionAtItemEndAdvance
        queuePlayer.insertItem(item, afterItem = outgoingItem)
        val flushed = mixer.renderedEndSeconds >= handover.fadeStartSeconds
        if (flushed) flushRenderedAudio()
        PlaybackEventLog.info(
            PlaybackEventKind.PLAYER,
            "Crossfade mixed into the current song",
            prepared.song.id,
            details =
                mapOf(
                    "positionMs" to crossfadeLogMs(positionSeconds),
                    "renderedMs" to crossfadeLogMs(renderedEndSeconds),
                    "fadeStartMs" to crossfadeLogMs(handover.fadeStartSeconds),
                    "mixMs" to crossfadeLogMs(mix.frames.toDouble() / mix.sampleRate),
                    "rerendered" to flushed.toString(),
                    "incomingTap" to audioTapInstalled.toString(),
                    "outgoingMixer" to mixer.id.toString(),
                    "incomingMixer" to incomingMixer.id.toString(),
                ),
        )
    }

    private fun cancelRenderedCrossfade(flush: Boolean) {
        renderedCrossfadeJob?.cancel()
        renderedCrossfadeJob = null
        renderedCrossfadePrepared = null
        val handover = queuedHandover ?: return
        queuedHandover = null
        PlaybackEventLog.info(PlaybackEventKind.PLAYER, "Crossfade mix cancelled", handover.prepared.song.id)
        handover.outgoingMixer.mix = null
        handover.outgoingItem.forwardPlaybackEndTime = kCMTimeInvalid.readValue()
        (player as? AVQueuePlayer)?.let { queuePlayer ->
            if (queuePlayer.currentItem != handover.item) queuePlayer.removeItem(handover.item)
            queuePlayer.actionAtItemEnd = AVPlayerActionAtItemEndPause
        }
        val outgoingRendered = handover.outgoingMixer.renderedEndSeconds >= handover.fadeStartSeconds
        if (flush && player.currentItem == handover.outgoingItem && outgoingRendered) {
            flushRenderedAudio()
        }
    }

    private fun releaseRetiredPreparedPlayer() {
        val retired = retiredPreparedPlayer ?: return
        retiredPreparedPlayer = null
        retired.pause()
        retired.replaceCurrentItemWithPlayerItem(null)
    }

    // Buffered engine: routes that render ahead hear one continuous stream, with the next song mixed into it.

    private class EngineTrack(
        val id: Long,
        val file: IosLocalAudioFile?,
    )

    private class EngineNext(
        val id: Long,
        val song: SongItem,
        val resource: PlaybackResource,
        val queueIndex: Int,
        val capture: IosPlaybackCapture?,
    ) {
        var file: IosLocalAudioFile? = null
        var queued = false
        var job: Job? = null
    }

    private fun canUseBufferedEngine(resource: PlaybackResource?): Boolean =
        outputRendersAhead && IosBufferedAudio.output != null && resource != null && !isListenTogetherActive() &&
            engineFailedInstanceId != playbackInstanceId

    private fun engineHoldSeconds(): Double =
        if (Settings.shared.crossfadeEnabled) {
            Settings.shared.crossfadeDuration
                .toDouble()
                .coerceIn(0.0, 15.0)
        } else {
            0.0
        }

    private fun engineGain(resource: PlaybackResource): Float =
        playbackNormalizationGain(
            resource.loudnessDb,
            Settings.shared.audioNormalization,
            Settings.shared.loudnessLevel,
            resource.perceptualLoudnessDb,
        )

    private fun startEngineTrack(
        song: SongItem,
        resource: PlaybackResource,
        capture: IosPlaybackCapture?,
        positionMs: Long,
    ) {
        val output = IosBufferedAudio.output ?: return
        engineLoadJob?.cancel()
        cancelEngineNext(force = true)
        engineCurrent?.file?.discard()
        val trackId = ++nextEngineTrackId
        engineCurrent = EngineTrack(trackId, null)
        engineActive = true
        engineLoaded = false
        engineFinishing = false
        engineStartPositionMs = positionMs
        output.setListener(engineListener)
        output.pause()
        startEngineTicker()
        engineLoadJob =
            scope.launch {
                val file = iosLocalAudioFile(resource, capture)
                if (engineCurrent?.id != trackId) {
                    file?.discard()
                    return@launch
                }
                val error =
                    if (file == null) {
                        "No local audio"
                    } else {
                        output.load(trackId, file.path, engineStartPositionMs / 1000.0, engineGain(resource), engineHoldSeconds())
                    }
                if (error != null) {
                    file?.discard()
                    leaveBufferedEngine(song, resource, error)
                    return@launch
                }
                engineCurrent = EngineTrack(trackId, file)
                engineLoaded = true
                readinessFlow.value = PlaybackReadiness.READY
                applyPlaybackVolume()
                if (wantsPlayback) {
                    configureAudioSession()
                    output.play()
                }
                engineNext?.takeIf { it.file != null && !it.queued }?.let(::queueEngineNext)
                updateNowPlayingInfo()
                sampleChanges.trySend(Unit)
            }
    }

    /** Plays the current song through AVPlayer again, at the engine's position. */
    private fun leaveBufferedEngine(
        song: SongItem,
        resource: PlaybackResource,
        reason: String,
    ) {
        PlaybackEventLog.info(PlaybackEventKind.PLAYER, "Buffered engine unavailable", song.id, details = mapOf("reason" to reason))
        engineFailedInstanceId = playbackInstanceId
        play(song, resource.url, resource.headers, resource, preservePlaybackInstance = true)
    }

    private fun stopBufferedEngine() {
        if (!engineActive) return
        val positionMs = nativePositionMs()
        engineActive = false
        engineLoaded = false
        engineLoadJob?.cancel()
        engineLoadJob = null
        engineTicker?.cancel()
        engineTicker = null
        cancelEngineNext(force = true)
        IosBufferedAudio.output?.stop()
        engineCurrent?.file?.discard()
        engineCurrent = null
        _currentPosition.value = positionMs
    }

    private fun startEngineTicker() {
        if (engineTicker?.isActive == true) return
        engineTicker =
            scope.launch {
                while (isActive) {
                    delay(if (uiObserving) ENGINE_UI_SAMPLE_MS else ENGINE_SAMPLE_MS)
                    sampleChanges.trySend(Unit)
                }
            }
    }

    private fun prepareEngineNext(
        song: SongItem,
        resource: PlaybackResource,
        queueIndex: Int,
    ) {
        engineNext?.let { next ->
            if (next.song.id == song.id && next.queueIndex == queueIndex) return
            if (!cancelEngineNext(force = false)) return
        }
        val capture = playbackCache?.acquire(resource)
        if (resource.requiresIosAudioCapture && capture == null) return
        val next = EngineNext(++nextEngineTrackId, song, resource, queueIndex, capture)
        engineNext = next
        next.job =
            scope.launch {
                val file = iosLocalAudioFile(resource, capture)
                if (engineNext !== next) {
                    file?.discard()
                    return@launch
                }
                if (file == null) {
                    cancelEngineNext(force = true)
                    return@launch
                }
                next.file = file
                if (engineLoaded) queueEngineNext(next)
            }
    }

    private fun queueEngineNext(next: EngineNext) {
        val output = IosBufferedAudio.output ?: return
        val path = next.file?.path ?: return
        val overlapMs =
            playbackCrossfadeDurationMs(
                enabled = Settings.shared.crossfadeEnabled,
                preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
                sameAlbum = songsShareAlbum(_currentSong.value, next.song),
                configuredDurationMs = (Settings.shared.crossfadeDuration * 1000f).toLong(),
                outgoingDurationMs = _duration.value,
                incomingDurationMs = next.song.duration?.times(1000L) ?: next.resource.durationSeconds?.times(1000L) ?: Long.MAX_VALUE,
            )
        next.queued = output.queueNext(next.id, path, overlapMs / 1000.0, engineGain(next.resource))
        PlaybackEventLog.info(
            PlaybackEventKind.PLAYER,
            if (next.queued) "Next song mixed into the stream" else "Next song came too late to mix",
            next.song.id,
            details = mapOf("overlapMs" to overlapMs.toString()),
        )
        if (!next.queued) {
            cancelEngineNext(force = true)
            engineFinishing = true
            output.finishWithoutNext()
        }
    }

    /** Returns false when the engine already plays into the queued song, which then stays. */
    private fun cancelEngineNext(force: Boolean): Boolean {
        val next = engineNext ?: return true
        if (next.queued && IosBufferedAudio.output?.cancelNext() == false && !force) return false
        next.job?.cancel()
        next.file?.discard()
        playbackCache?.release(next.capture)
        engineNext = null
        return true
    }

    private fun sampleEngine() {
        val output = IosBufferedAudio.output ?: return
        val isRendering = engineLoaded && output.isPlaying()
        _isWaitingToPlay.value = wantsPlayback && !engineLoaded
        if (engineLoaded) {
            val durationMs = updatePlaybackDuration((output.durationSeconds() * 1000).toLong())
            val positionMs = (output.currentSeconds() * 1000).roundToLong().coerceAtMost(durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
            _currentPosition.value = positionMs
            _bufferedPosition.value = durationMs
            skipDetectedSilence(positionMs)
            // Without a next song ready shortly before the mixing point, let this one play out to its end.
            val holdPointMs = durationMs - (engineHoldSeconds() * 1000).toLong()
            if (durationMs > 0L && !engineFinishing && engineNext?.queued != true && positionMs >= holdPointMs - ENGINE_NEXT_DEADLINE_MS) {
                engineFinishing = true
                output.finishWithoutNext()
            }
        }
        if (engineLastRendering != isRendering) {
            engineLastRendering = isRendering
            if (wantsPlayback || !isRendering) updateNowPlayingInfo()
        }
        playbackReporter.onPlaybackSample(
            playbackInstanceId = playbackInstanceId,
            resource = _currentPlaybackResource.value,
            positionMs = _currentPosition.value,
            isRendering = isRendering,
            wantsPlayback = wantsPlayback,
            playbackSpeed = _playbackSpeed.value,
        )
        sleepTimerProgress.tryEmit(_currentPosition.value to _duration.value)
    }

    private val engineListener =
        object : IosBufferedAudioListener {
            override fun onTrackStarted(trackId: Long) {
                val next = engineNext?.takeIf { it.id == trackId } ?: return
                engineNext = null
                finishEngineTransition(next)
            }

            override fun onTrackFinished(trackId: Long) {
                if (!engineActive || engineCurrent?.id != trackId) return
                cancelEngineNext(force = true)
                _currentPosition.value = _duration.value
                notifyPlaybackEnded()
            }

            override fun onTrackFailed(
                trackId: Long,
                message: String,
            ) {
                if (!engineActive) return
                if (engineNext?.id == trackId) {
                    cancelEngineNext(force = false)
                    return
                }
                val song = _currentSong.value ?: return
                val resource = _currentPlaybackResource.value ?: return
                if (engineCurrent?.id == trackId) leaveBufferedEngine(song, resource, message)
            }
        }

    private fun finishEngineTransition(next: EngineNext) {
        val output = IosBufferedAudio.output ?: return
        val transitionedSong =
            if (queue.songs.value
                    .getOrNull(next.queueIndex)
                    ?.id == next.song.id && isNextQueueIndex(next.queueIndex)
            ) {
                queue.skipTo(next.queueIndex)
            } else {
                null
            }
        _currentPosition.value = _duration.value
        if (transitionedSong == null) {
            // The song already plays, but the queue no longer follows it; end here so the queue picks what is next.
            output.pause()
            next.file?.discard()
            playbackCache?.release(next.capture)
            engineCurrent = EngineTrack(next.id, null)
            notifyPlaybackEnded()
            return
        }
        val isSameSongOccurrence = _currentSong.value?.id == next.song.id
        completedPlaybackInstanceEvents.tryEmit(playbackInstanceId)
        playbackReporter.onPlaybackEnded(playbackInstanceId, _currentPosition.value)
        engineCurrent?.file?.discard()
        engineCurrent = EngineTrack(next.id, next.file)
        engineFinishing = false
        if (playbackCapture === next.capture) playbackCache?.release(next.capture) else playbackCapture = next.capture
        _currentPlaybackResource.value = next.resource
        _currentSong.value = transitionedSong
        metadataDurationSeconds = transitionedSong.duration?.takeIf { it > 0L } ?: next.resource.durationSeconds?.takeIf { it > 0L }
        playbackInstanceId = ++nextPlaybackInstanceId
        playbackInstanceFlow.value = playbackInstanceId to transitionedSong
        _currentPosition.value = (output.currentSeconds() * 1000).roundToLong()
        _duration.value = preferredPlaybackDurationMs(metadataDurationSeconds, (output.durationSeconds() * 1000).toLong())
        _bufferedPosition.value = _duration.value
        publishedDurationMs = -1L
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        _loadError.value = null
        wasPlayingBeforeInterruption = false
        resourceReloadGeneration++
        isResourceReloadSeekPending = false
        resourceReloadFallback = null
        lastSilenceSkipEndMs = 0L
        _isPlaying.value = wantsPlayback
        startSilenceAnalysis(transitionedSong, next.resource)
        applyPlaybackVolume()
        loadNowPlayingArtwork(transitionedSong)
        updateNowPlayingInfo()
        PlaybackEventLog.info(
            PlaybackEventKind.PLAYER,
            "Engine continued into the next song",
            next.song.id,
            details = mapOf("positionMs" to _currentPosition.value.toString()),
        )
        if (isSameSongOccurrence) transitionRequestsFlow.tryEmit(transitionedSong)
    }

    /** Moves the playing song between AVPlayer and the engine when the route starts or stops rendering ahead. */
    private fun switchPlaybackOutputPath() {
        val song = _currentSong.value ?: return
        val resource = _currentPlaybackResource.value ?: return
        if (playbackInstanceId == 0L || _loadError.value != null || isQueueTransitionPending) return
        if (engineActive == canUseBufferedEngine(resource)) return
        play(song, resource.url, resource.headers, resource, preservePlaybackInstance = true)
    }

    private fun seekBufferedEngine(position: Long) {
        val output = IosBufferedAudio.output ?: return
        playbackReporter.onSeek(
            playbackInstanceId = playbackInstanceId,
            fromPositionMs = _currentPosition.value,
            toPositionMs = position,
            continuePlaying = wantsPlayback,
        )
        lastSilenceSkipEndMs = 0L
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        engineFinishing = false
        if (engineLoaded) {
            output.seek(position / 1000.0)?.let { error ->
                PlaybackEventLog.info(PlaybackEventKind.PLAYER, "Engine seek failed", _currentSong.value?.id, details = mapOf("reason" to error))
            }
            // A seek drops the mixed-in next song; it is mixed in again from its file.
            engineNext?.let { next ->
                next.queued = false
                if (next.file != null) queueEngineNext(next)
            }
        } else {
            engineStartPositionMs = position
        }
        _currentPosition.value = position
        sampleChanges.trySend(Unit)
        updateNowPlayingInfo()
    }

    // A seek to the current time discards audio the route already buffered, so the tap renders it again.
    private fun flushRenderedAudio() {
        val zero = CMTimeMakeWithSeconds(0.0, 600)
        player.seekToTime(player.currentTime(), toleranceBefore = zero, toleranceAfter = zero) { _ -> sampleChanges.trySend(Unit) }
    }

    // CarPlay and AirPlay render each player far ahead into a buffer that carries one stream at a time, so a second
    // player started for a crossfade replaces the first instead of mixing with it. Those routes mix in the audio tap.
    private fun currentOutputRendersAhead(): Boolean =
        AVAudioSession
            .sharedInstance()
            .currentRoute.outputs
            .filterIsInstance<AVAudioSessionPortDescription>()
            .any { it.portType == AVAudioSessionPortCarAudio || it.portType == AVAudioSessionPortAirPlay }

    private fun preparedFadeDurationMs(
        prepared: PreparedPlayback,
        durationMs: Long,
    ): Long = if (outputRendersAhead) 0L else crossfadeDurationMs(prepared, durationMs)

    private fun crossfadeDurationMs(
        prepared: PreparedPlayback,
        durationMs: Long,
    ): Long {
        val incomingDuration = CMTimeGetSeconds(prepared.item.duration)
        val knownIncomingDurationMs =
            if (!incomingDuration.isFinite() || incomingDuration <= 0.0) {
                prepared.song.duration?.times(1000L) ?: prepared.resource.durationSeconds?.times(1000L) ?: Long.MAX_VALUE
            } else {
                (incomingDuration * 1000).toLong()
            }
        return playbackCrossfadeDurationMs(
            enabled = Settings.shared.crossfadeEnabled,
            preserveSameAlbumGapless = Settings.shared.crossfadeGapless,
            sameAlbum = songsShareAlbum(_currentSong.value, prepared.song),
            configuredDurationMs = (Settings.shared.crossfadeDuration * 1000f).toLong(),
            outgoingDurationMs = durationMs,
            incomingDurationMs = knownIncomingDurationMs,
        )
    }

    private fun playbackEndMs(): Long {
        val seconds = player.currentItem?.let { CMTimeGetSeconds(it.duration) }
        val nativeMs = seconds?.takeIf { it.isFinite() && it > 0.0 }?.let { (it * 1000).toLong() } ?: 0L
        return correctedNativeDurationMs(_duration.value, nativeMs).takeIf { it > 0L } ?: _duration.value
    }

    private fun updatePlaybackObservation() {
        val positionMs = nativePositionMs()
        val endMs = playbackEndMs()
        val fadeDurationMs = preparedPlayback?.let { preparedFadeDurationMs(it, endMs) } ?: 0L
        val boundary =
            if (wantsPlayback && !isPositionSeekPending && !isResourceReloadSeekPending) {
                nextIosPlaybackBoundaryMs(
                    positionMs,
                    endMs,
                    fadeDurationMs,
                    silenceIntervals.takeIf { Settings.shared.skipSilence && !isListenTogetherActive() }.orEmpty(),
                    lastSilenceSkipEndMs,
                    preparationDurationMs = _duration.value,
                )
            } else {
                null
            }
        val sleepFadeStart = (_duration.value - 60_000L).coerceAtLeast(1L).takeIf { stopAfterSongFade && _duration.value > 0L }
        val nextBoundary = listOfNotNull(boundary, sleepFadeStart?.takeIf { wantsPlayback && it > positionMs }).minOrNull()
        playbackObservation?.update(
            iosPlaybackSampleIntervalMs(uiObserving),
            nextBoundary,
            fadeIntervalMs =
                when {
                    !wantsPlayback || isPositionSeekPending || isResourceReloadSeekPending -> null
                    crossfadeStartMs != null -> 20L
                    sleepFadeStart != null && positionMs >= sleepFadeStart -> 100L
                    else -> null
                },
        )
    }

    private fun updateFade() {
        if (!wantsPlayback || isPositionSeekPending || isResourceReloadSeekPending) return
        val positionMs = nativePositionMs()
        val previousPlayer = player
        val wasCrossfading = crossfadeStartMs != null
        if (wasCrossfading) updatePreparedPlayback(positionMs, playbackEndMs())
        if (stopAfterSongFade) sleepTimerProgress.tryEmit(positionMs to _duration.value)
        if (previousPlayer != player || (wasCrossfading && crossfadeStartMs == null)) sampleChanges.trySend(Unit)
    }

    private fun updatePreparedPlayback(
        positionMs: Long,
        durationMs: Long,
    ) {
        val prepared = preparedPlayback ?: return
        if (prepared.item.status == AVPlayerItemStatusFailed && prepared.resource.isSabr) {
            sabrPreparationFailures.tryEmit(IosAudioCaptureFailure(prepared.resource, wantsPlayback, prepared.capture?.failure))
            prepared.capture?.markFailed()
        }
        if (prepared.item.status == AVPlayerItemStatusFailed || queue.songs.value
                .getOrNull(prepared.queueIndex)
                ?.id != prepared.song.id ||
            !isNextQueueIndex(prepared.queueIndex)
        ) {
            cancelPreparedPlayback()
            return
        }
        if (!wantsPlayback || durationMs <= 0L) return
        if (!prepared.audioProcessingReady) {
            if (crossfadeStartMs != null) {
                cancelCrossfadeReporting(prepared)
                crossfadeStartMs = null
                crossfadeEndMs = null
                crossfadeAwaitingIncoming = true
                applyPlaybackVolume()
            }
            return
        }
        if (prepared.item.status != AVPlayerItemStatusReadyToPlay) {
            if (crossfadeStartMs != null) {
                cancelCrossfadeReporting(prepared)
                crossfadeStartMs = null
                crossfadeEndMs = null
                crossfadeAwaitingIncoming = true
                applyPlaybackVolume()
            }
            return
        }
        if (crossfadeStartMs != null && prepared.player.timeControlStatus != AVPlayerTimeControlStatusPlaying) {
            cancelCrossfadeReporting(prepared)
            prepared.player.play()
            crossfadeStartMs = null
            crossfadeEndMs = null
            crossfadeAwaitingIncoming = true
            applyPlaybackVolume()
            return
        }
        if (outputRendersAhead) {
            prepareRenderedCrossfade(prepared, durationMs)
            return
        }
        if (crossfadeStartMs == null) {
            val fadeDuration = preparedFadeDurationMs(prepared, durationMs)
            if (fadeDuration == 0L && crossfadeAwaitingIncoming) {
                cancelActiveCrossfade()
                return
            }
            if (durationMs - positionMs in 1L..fadeDuration && positionMs > 0L) {
                if (!crossfadeAwaitingIncoming) {
                    crossfadeAwaitingIncoming = true
                    prepared.player.play()
                    if (_playbackSpeed.value != 1f) prepared.player.rate = _playbackSpeed.value
                }
                if (shouldStartPlaybackCrossfade(
                        currentPositionMs = positionMs,
                        durationMs = durationMs,
                        fadeDurationMs = fadeDuration,
                        incomingIsRendering = prepared.player.timeControlStatus == AVPlayerTimeControlStatusPlaying,
                    )
                ) {
                    crossfadeStartMs = positionMs
                    crossfadeEndMs = durationMs
                    crossfadeAwaitingIncoming = false
                }
            }
        }
        val startMs = crossfadeStartMs
        val endMs = crossfadeEndMs
        if (startMs != null && endMs != null) {
            val progress = playbackCrossfadeProgress(startMs, endMs, positionMs)
            applyPlaybackVolume(positionMs)
            if (progress > 0f && prepared.player.timeControlStatus == AVPlayerTimeControlStatusPlaying) {
                beginCrossfadeReporting(prepared)
            }
            if (progress >= 1f) finishPreparedPlaybackTransition(requireIncomingPlaying = true)
        }
    }

    private fun finishPreparedPlaybackTransition(
        requireIncomingPlaying: Boolean = false,
        handover: QueuedHandover? = null,
    ): Boolean {
        val prepared = handover?.prepared ?: preparedPlayback ?: return false
        if (handover == null &&
            (
                prepared.item.status != AVPlayerItemStatusReadyToPlay ||
                    (requireIncomingPlaying && prepared.player.timeControlStatus != AVPlayerTimeControlStatusPlaying)
            )
        ) {
            cancelPreparedPlayback()
            return false
        }
        if (queue.songs.value
                .getOrNull(prepared.queueIndex)
                ?.id != prepared.song.id || !isNextQueueIndex(prepared.queueIndex)
        ) {
            // The queued song already plays, but the queue no longer follows it; end here so the queue picks what is next.
            if (handover != null) player.pause()
            cancelPreparedPlayback()
            return false
        }
        // The queue player has already moved on, so the finished song's position is its end.
        _currentPosition.value = if (handover != null) _duration.value else currentPositionMs()
        val oldPlayer = player
        prepared.closeObservations()
        val isSameSongOccurrence = _currentSong.value?.id == prepared.song.id
        val outgoingInstance = crossfadeOutgoingInstance
        val incomingInstance = crossfadeIncomingInstance
        val transitionedSong = queue.skipTo(prepared.queueIndex) ?: return false
        if (incomingInstance == null) {
            completedPlaybackInstanceEvents.tryEmit(playbackInstanceId)
            playbackReporter.onPlaybackEnded(playbackInstanceId, _currentPosition.value)
        } else {
            val outgoing = requireNotNull(outgoingInstance)
            val incomingReporter = requireNotNull(crossfadePlaybackReporter)
            val incomingSeconds = CMTimeGetSeconds(prepared.player.currentTime())
            incomingReporter.onPlaybackSample(
                playbackInstanceId = incomingInstance.first,
                resource = prepared.resource,
                positionMs = if (incomingSeconds.isFinite() && incomingSeconds >= 0.0) (incomingSeconds * 1000).toLong() else 0L,
                isRendering = prepared.player.timeControlStatus == AVPlayerTimeControlStatusPlaying,
                wantsPlayback = wantsPlayback,
                playbackSpeed = _playbackSpeed.value,
            )
            playbackReporter.onPlaybackEnded(outgoing.first, _currentPosition.value)
            playbackReporter = incomingReporter
            crossfadePlaybackReporter = null
        }
        cleanupItemObservers()
        releaseRetiredPreparedPlayer()
        if (handover == null) {
            oldPlayer.pause()
            oldPlayer.replaceCurrentItemWithPlayerItem(null)
        } else {
            queuedHandover = null
            renderedCrossfadeJob = null
            renderedCrossfadePrepared = null
            // Changing the queue player's end action or releasing another item of this song's asset here may make a
            // route that renders ahead discard the audio it already buffered. Both wait until another song plays.
            if (prepared.player.rate != 0f) prepared.player.pause()
            retiredPreparedPlayer = prepared.player
        }
        val incomingWasPlaying = crossfadeStartMs != null
        if (handover == null) player = prepared.player
        if (playbackCapture === prepared.capture) playbackCache?.release(prepared.capture) else playbackCapture = prepared.capture
        audioProcessingReady = handover != null || prepared.audioProcessingReady
        audioTapInstalled = handover?.audioTapInstalled ?: prepared.audioTapInstalled
        currentMixer = handover?.mixer ?: prepared.mixer
        audioTapGain = prepared.audioTapGain
        activePitchAvailability.value = prepared.pitchAvailability
        preparedPlayback = null
        crossfadeStartMs = null
        crossfadeEndMs = null
        crossfadeAwaitingIncoming = false
        _currentPlaybackResource.value = prepared.resource
        _currentSong.value = transitionedSong
        metadataDurationSeconds = transitionedSong.duration?.takeIf { it > 0L } ?: prepared.resource.durationSeconds?.takeIf { it > 0L }
        if (incomingInstance != null) {
            playbackInstanceId = incomingInstance.first
            crossfadeOutgoingInstance = null
            crossfadeIncomingInstance = null
            crossfadeReportingEvents.tryEmit(IosPlaybackOverlapEvent.Finished(outgoingInstance ?: incomingInstance, incomingInstance))
            playbackInstanceFlow.value = incomingInstance.first to transitionedSong
            crossfadeReportingActiveFlow.value = false
            crossfadeCacheInstanceFlow.value = null
        } else {
            playbackInstanceId = ++nextPlaybackInstanceId
            playbackInstanceFlow.value = playbackInstanceId to transitionedSong
        }
        val incomingItem = handover?.item ?: prepared.item
        val incomingSeconds = CMTimeGetSeconds(player.currentTime())
        if (handover != null) {
            PlaybackEventLog.info(
                PlaybackEventKind.PLAYER,
                "Crossfade continued into the queued song",
                prepared.song.id,
                details =
                    mapOf(
                        "expectedMs" to crossfadeLogMs(CMTimeGetSeconds(handover.startTime)),
                        "actualMs" to crossfadeLogMs(incomingSeconds),
                        "incomingRenderedMs" to crossfadeLogMs(handover.mixer.renderedEndSeconds),
                        "incomingMixer" to handover.mixer.id.toString(),
                    ),
            )
            handoverStallWatch = TimeSource.Monotonic.markNow()
        }
        _currentPosition.value = if (!incomingSeconds.isNaN() && incomingSeconds > 0.0) (incomingSeconds * 1000).toLong() else 0L
        _duration.value =
            preferredPlaybackDurationMs(
                metadataDurationSeconds,
                (CMTimeGetSeconds(incomingItem.duration).takeIf { it.isFinite() && it > 0.0 }?.times(1000))?.toLong() ?: 0L,
            )
        _bufferedPosition.value = _duration.value
        publishedDurationMs = -1L
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        _loadError.value = null
        wasPlayingBeforeInterruption = false
        resourceReloadGeneration++
        isResourceReloadSeekPending = false
        resourceReloadFallback = null
        observePlayerItem(incomingItem)
        if (handover == null && !incomingWasPlaying && wantsPlayback && audioProcessingReady) {
            configureAudioSession()
            player.play()
            if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
        }
        _isPlaying.value = wantsPlayback
        startSilenceAnalysis(transitionedSong, prepared.resource)
        applyPlaybackVolume()
        loadNowPlayingArtwork(transitionedSong)
        updateNowPlayingInfo()
        if (isSameSongOccurrence && incomingInstance == null) transitionRequestsFlow.tryEmit(transitionedSong)
        return true
    }

    internal fun analyzeSilenceFromCache(
        song: SongItem,
        resource: PlaybackResource,
    ) {
        if (_currentSong.value?.id == song.id) startSilenceAnalysis(song, resource)
    }

    private fun startSilenceAnalysis(
        song: SongItem,
        resource: PlaybackResource,
    ) {
        val analysisPlaybackInstanceId = playbackInstanceIdForCurrentPlayer(playbackInstanceId, crossfadeOutgoingInstance?.first)
        if (silenceMapSongId == song.id && silenceMapPlaybackInstanceId == analysisPlaybackInstanceId && silenceAnalysisJob != null) return
        silenceAnalysisJob?.cancel()
        silenceAnalysisJob = null
        silenceMapSongId = null
        silenceMapPlaybackInstanceId = null
        silenceIntervals = emptyList()
        if (!Settings.shared.skipSilence || !resource.url.startsWith("file:", ignoreCase = true)) return
        silenceMapSongId = song.id
        silenceMapPlaybackInstanceId = analysisPlaybackInstanceId
        lastSilenceSkipEndMs = 0L
        silenceAnalysisJob =
            scope.launch {
                val intervals = analyzeIosSilenceMap(resource.url)
                if (playbackInstanceIdForCurrentPlayer(
                        playbackInstanceId,
                        crossfadeOutgoingInstance?.first,
                    ) == analysisPlaybackInstanceId &&
                    _currentSong.value?.id == song.id
                ) {
                    silenceIntervals = intervals
                    sampleChanges.trySend(Unit)
                }
            }
    }

    private fun skipDetectedSilence(positionMs: Long) {
        val currentPlayerInstanceId = playbackInstanceIdForCurrentPlayer(playbackInstanceId, crossfadeOutgoingInstance?.first)
        if (isListenTogetherActive() || !wantsPlayback || !Settings.shared.skipSilence || silenceMapSongId != _currentSong.value?.id ||
            silenceMapPlaybackInstanceId != currentPlayerInstanceId
        ) {
            return
        }
        val silence =
            silenceIntervals.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs && it.endMs > lastSilenceSkipEndMs }
                ?: return
        if (silence.endMs - positionMs < 100L) return
        // Skipping into a mixed ending would drop part of the next song's opening.
        if (queuedHandover?.let { silence.endMs > it.fadeStartSeconds * 1000.0 } == true) return
        lastSilenceSkipEndMs = silence.endMs
        playbackReporter.onSeek(currentPlayerInstanceId, positionMs, silence.endMs, continuePlaying = wantsPlayback)
        val target = CMTimeMakeWithSeconds(silence.endMs.toDouble() / 1000.0, 600)
        val zero = CMTimeMakeWithSeconds(0.0, 600)
        val generation = ++resourceReloadGeneration
        isPositionSeekPending = true
        player.seekToTime(target, toleranceBefore = zero, toleranceAfter = zero) {
            if (generation == resourceReloadGeneration) {
                isPositionSeekPending = false
                sampleChanges.trySend(Unit)
            }
        }
        _currentPosition.value = silence.endMs
    }

    fun playbackSpeed(): Float = _playbackSpeed.value

    fun setPlaybackSpeed(speed: Float) {
        val clamped = normalizePlaybackTempo(speed) ?: return
        _playbackSpeed.value = clamped
        if (_isPlaying.value && !isResourceReloadSeekPending) player.rate = clamped
        if (crossfadeStartMs != null) preparedPlayback?.player?.rate = clamped
        updateNowPlayingInfo()
    }

    fun setPlaybackPitch(pitch: Float) {
        _playbackPitch.value = normalizePlaybackTempo(pitch) ?: return
    }

    fun setQueue(
        songs: List<SongItem>,
        startIndex: Int = 0,
        startPlaying: Boolean = false,
    ) {
        restoreQueue(MusicQueueSnapshot(songs, songs, startIndex, isShuffled = false))
        if (startPlaying && startIndex in songs.indices) {
            emitQueuePlayback(songs[startIndex])
        }
    }

    internal fun queueSnapshot(): MusicQueueSnapshot = queue.snapshot()

    internal fun <T> editQueue(edit: MusicQueue.() -> T): T = queue.edit().also { updateNowPlayingInfo() }

    internal fun restoreQueue(snapshot: MusicQueueSnapshot) {
        queue.restore(snapshot)
        queue.currentItem()?.let { song ->
            _currentSong.value = song
            metadataDurationSeconds = song.duration?.takeIf { it > 0L }
            val durationMs = preferredPlaybackDurationMs(metadataDurationSeconds, nativeDurationMs = 0L)
            _duration.value = durationMs
            loadNowPlayingArtwork(song)
            updateNowPlayingInfo()
        }
    }

    fun addToQueue(
        song: SongItem,
        playNext: Boolean = false,
    ) {
        if (playNext) {
            queue.playNext(song, Settings.shared.preventDuplicateTracksInQueue)
        } else {
            queue.addToQueue(song, Settings.shared.preventDuplicateTracksInQueue)
        }
    }

    fun removeQueueItem(index: Int) {
        removeQueueItems(setOf(index))
    }

    internal fun removeQueueItems(indices: Set<Int>): QueueRemoval? {
        val removal = queue.removeAt(indices - queue.currentIndex.value) ?: return null
        updateNowPlayingInfo()
        return removal
    }

    internal fun restoreQueueItems(removals: List<QueueRemoval>) {
        queue.restore(removals)
        updateNowPlayingInfo()
    }

    fun moveQueueItem(
        from: Int,
        to: Int,
    ) {
        queue.move(from, to)
    }

    fun replaceUpcomingQueue(songs: List<SongItem>) {
        queue.replaceUpcomingQueue(songs)
    }

    fun syncQueue(
        songs: List<SongItem>,
        index: Int,
    ) {
        editQueue { syncQueue(songs, index, Settings.shared.persistentShuffleAcrossQueues, Settings.shared.useLegacyShuffle) }
    }

    fun skipToNext() {
        nextTrackRequestFlow.tryEmit(Unit)
    }

    fun skipToPrevious() {
        previousTrackRequestFlow.tryEmit(Unit)
    }

    fun skipToQueueItem(index: Int) {
        queue.skipTo(index)?.let { song ->
            emitQueuePlayback(song)
        }
    }

    fun toggleShuffle(): Boolean {
        queue.toggleShuffle(legacyShuffle = Settings.shared.useLegacyShuffle)
        updateNowPlayingInfo()
        return queue.isShuffled
    }

    fun restoreShuffleMode(enabled: Boolean) {
        queue.restoreShuffleMode(enabled)
    }

    fun setPreferredDevice(device: Any?) {}

    fun getAudioSessionId(): Int = 0

    fun release() {
        stopBufferedEngine()
        IosBufferedAudio.output?.setListener(null)
        volumeObservation?.close()
        volumeObservation = null
        cancelPreparedPlayback()
        releaseRetiredPreparedPlayer()
        silenceAnalysisJob?.cancel()
        silenceAnalysisJob = null
        resourceReloadGeneration++
        isResourceReloadSeekPending = false
        resourceReloadFallback = null
        finishPlaybackReporting()
        cleanupItemObservers()
        interruptionObserverToken?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        interruptionObserverToken = null
        routeChangeObserverToken?.let { NSNotificationCenter.defaultCenter.removeObserver(it) }
        routeChangeObserverToken = null
        player.replaceCurrentItemWithPlayerItem(null)
        playbackCapture = null
        player.pause()
        remoteTargets.forEach { (command, target) -> command.removeTarget(target) }
        remoteTargets.clear()
        hasActiveNowPlayingSession = false
        artworkJob?.cancel()
        artworkJob = null
        nowPlayingArtwork = null
        nowPlayingArtworkImage = null
        clearNowPlayingAnimatedArtwork(updateInfo = false)
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo = null
        scope.cancel()
    }

    private fun restoreReloadFallback(fallback: ResourceReloadFallback) {
        cancelRenderedCrossfade(flush = false)
        fallback.capture?.let { it.users++ }
        if (playbackCapture === fallback.capture) playbackCache?.release(fallback.capture) else playbackCapture = fallback.capture
        resourceReloadFallback = null
        val positionMs = _currentPosition.value.coerceAtMost(fallback.durationMs.takeIf { it > 0L } ?: Long.MAX_VALUE)
        player.pause()
        cleanupItemObservers()
        player.actionAtItemEnd = AVPlayerActionAtItemEndPause
        player.replaceCurrentItemWithPlayerItem(fallback.item)
        observePlayerItem(fallback.item)
        currentMixer = fallback.mixer
        audioTapInstalled = fallback.audioTapInstalled
        audioTapGain = fallback.audioTapGain
        activePitchAvailability.value = fallback.pitchAvailability
        _currentPlaybackResource.value = fallback.resource
        metadataDurationSeconds = fallback.metadataDurationSeconds
        _duration.value = fallback.durationMs
        _bufferedPosition.value = fallback.durationMs
        _currentPosition.value = positionMs
        didEmitEof = false
        pendingEofPlaybackInstanceId = null
        val instanceId = playbackInstanceId
        val generation = ++resourceReloadGeneration
        if (positionMs > 0L) {
            isResourceReloadSeekPending = true
            val targetTime = CMTimeMakeWithSeconds(positionMs.toDouble() / 1000.0, 600)
            val zeroCMTime = CMTimeMakeWithSeconds(0.0, 600)
            player.seekToTime(targetTime, toleranceBefore = zeroCMTime, toleranceAfter = zeroCMTime) {
                if (generation == resourceReloadGeneration) {
                    isResourceReloadSeekPending = false
                    sampleChanges.trySend(Unit)
                    if (wantsPlayback && playbackInstanceId == instanceId) {
                        configureAudioSession()
                        player.play()
                        if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
                    }
                }
            }
        } else {
            isResourceReloadSeekPending = false
            if (wantsPlayback) {
                configureAudioSession()
                player.play()
                if (_playbackSpeed.value != 1f) player.rate = _playbackSpeed.value
            }
        }
        playbackReporter.onPlaybackRecovered(
            previousPlaybackInstanceId = instanceId,
            playbackInstanceId = instanceId,
            positionMs = positionMs,
            format = fallback.resource?.itag,
        )
        applyPlaybackVolume()
        updateNowPlayingInfo()
    }

    private fun observePlayerItem(playerItem: AVPlayerItem) {
        playbackObservation =
            IosPlaybackObservation(
                player,
                playerItem,
                scope,
                onSample = { sampleChanges.trySend(Unit) },
                onItemChange = { key ->
                    if (key == "loadedTimeRanges") loadedRangesDirty = true
                    sampleChanges.trySend(Unit)
                },
                onFade = { updateFade() },
            )
        // Objective-C getters can return different Kotlin wrappers for the same native item.
        listOf(
            AVPlayerItemNewAccessLogEntryNotification,
            AVPlayerItemNewErrorLogEntryNotification,
            AVPlayerItemTimeJumpedNotification,
        ).forEach { name ->
            itemStateObserverTokens +=
                NSNotificationCenter.defaultCenter.addObserverForName(
                    name = name,
                    `object` = playerItem,
                    queue = NSOperationQueue.mainQueue,
                ) { if (player.currentItem == playerItem) sampleChanges.trySend(Unit) }
        }
        sampleChanges.trySend(Unit)
        endObserverToken =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemDidPlayToEndTimeNotification,
                `object` = playerItem,
                queue = NSOperationQueue.mainQueue,
            ) { _ ->
                // The queue player may already have moved on to a queued handover item, or past a handed-over song
                // to no item at all.
                val currentItem = player.currentItem
                val handoverItem = queuedHandover?.item
                if (currentItem == null) _currentPosition.value = _duration.value
                if (currentItem == playerItem || currentItem == null || (handoverItem != null && currentItem == handoverItem)) {
                    notifyPlaybackEnded()
                }
            }
        failObserverToken =
            NSNotificationCenter.defaultCenter.addObserverForName(
                name = AVPlayerItemFailedToPlayToEndTimeNotification,
                `object` = playerItem,
                queue = NSOperationQueue.mainQueue,
            ) { notification ->
                if (player.currentItem == playerItem) {
                    handlePlaybackFailed(
                        notification?.userInfo?.get(AVPlayerItemFailedToPlayToEndTimeErrorKey) as? NSError ?: playerItem.error,
                    )
                }
            }
    }

    internal fun handlePlaybackFailed(error: NSError? = player.currentItem?.error) {
        if (_loadError.value == null) {
            failedPlaybackWanted = wantsPlayback
            failedPlaybackCategory = iosNativePlaybackFailureCategory(error)
            val failedResource = _currentPlaybackResource.value
            playbackCapture?.let { capture ->
                capture.markFailed()
                val song = _currentSong.value
                val resource = _currentPlaybackResource.value
                if (resource != null && resource.requiresIosAudioCapture) {
                    audioCaptureFailure = IosAudioCaptureFailure(resource, wantsPlayback, capture.failure)
                } else if (resourceReloadFallback == null && playbackInstanceId > 0L && song != null && resource != null) {
                    if (play(song, resource.url, resource.headers, resource, preservePlaybackInstance = true)) {
                        resourceReloadFallback = null
                        return
                    }
                }
            }
            resourceReloadFallback?.let { fallback ->
                if (failedResource?.isSabr == true) {
                    sabrPreparationFailures.tryEmit(IosAudioCaptureFailure(failedResource, wantsPlayback, audioCaptureFailure?.cause))
                }
                restoreReloadFallback(fallback)
                Logger.w("IosMusicPlayer", "Audio quality replacement failed; restored previous stream")
                return
            }
            PlaybackEventLog.error(
                kind = PlaybackEventKind.PLAYER,
                message = "AVPlayer playback failed",
                videoId = failedResource?.videoId,
                clientName = failedResource?.clientName,
                details =
                    buildMap {
                        error?.let {
                            it.domain?.let { domain -> put("errorDomain", domain) }
                            put("errorCode", it.code.toString())
                        }
                    },
            )
            _loadError.value =
                generateSequence(error) { it.userInfo[NSUnderlyingErrorKey] as? NSError }
                    .take(4)
                    .joinToString(prefix = "playback-failed", separator = "") { " ${it.domain}:${it.code}" }
            readinessFlow.value = PlaybackReadiness.FAILED
            cancelPreparedPlayback()
            player.pause()
            wantsPlayback = false
            _isPlaying.value = false
            finishPlaybackReporting()
            updateNowPlayingInfo()
        }
    }

    internal fun notifyPlaybackEnded() {
        queuedHandover?.let { handover ->
            if (player.currentItem == handover.item && finishPreparedPlaybackTransition(handover = handover)) return
            // Until its end time the current song keeps playing the mixed opening; the queue then continues on its own.
            if (queuedHandover != null) return
        }
        if (didEmitEof || !wantsPlayback) return
        _currentPosition.value = currentPositionMs()
        if (outputRendersAhead && Settings.shared.crossfadeEnabled) {
            val prepared = preparedPlayback
            PlaybackEventLog.info(
                PlaybackEventKind.PLAYER,
                "Song ended without a mixed crossfade",
                _currentSong.value?.id,
                details =
                    mapOf(
                        "nextPrepared" to (prepared != null).toString(),
                        "nextReady" to (prepared?.item?.status == AVPlayerItemStatusReadyToPlay).toString(),
                        "nextTapReady" to (prepared?.audioProcessingReady == true).toString(),
                        "openingPending" to (renderedCrossfadeJob?.isActive == true).toString(),
                        "mixerReady" to ((currentMixer?.sampleRate ?: 0) > 0).toString(),
                    ),
            )
        }
        val crossfadeWasPending = crossfadeStartMs != null || crossfadeAwaitingIncoming
        preparedPlayback
            ?.takeIf {
                it.item.status == AVPlayerItemStatusReadyToPlay && queue.songs.value
                    .getOrNull(it.queueIndex)
                    ?.id == it.song.id &&
                    isNextQueueIndex(it.queueIndex) &&
                    (!crossfadeWasPending || it.player.timeControlStatus == AVPlayerTimeControlStatusPlaying)
            }?.let {
                if (finishPreparedPlaybackTransition(requireIncomingPlaying = crossfadeWasPending)) return
            }
        if (crossfadeWasPending) cancelPreparedPlayback()
        resourceReloadFallback = null
        didEmitEof = true
        val endedPlaybackInstanceId = playbackInstanceId
        pendingEofPlaybackInstanceId = endedPlaybackInstanceId
        readinessFlow.value = PlaybackReadiness.IDLE
        playbackReporter.onPlaybackEnded(playbackInstanceId, _currentPosition.value)
        playbackInstanceId = 0L
        playbackInstanceFlow.value = null
        wantsPlayback = false
        _isPlaying.value = false
        updateNowPlayingInfo()
        _onEOF.tryEmit(endedPlaybackInstanceId)
    }

    internal fun consumePendingEof(playbackInstanceId: Long): Boolean {
        if (pendingEofPlaybackInstanceId != playbackInstanceId) return false
        pendingEofPlaybackInstanceId = null
        return true
    }

    private fun configureRemoteCommands() {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        register(center.playCommand) {
            if (isListenTogetherGuest()) return@register MPRemoteCommandHandlerStatusCommandFailed
            Settings.shared.pendingContinuePlayback = false
            pendingInterruptionRecovery = false
            if (onRemotePlay?.invoke() != true) resume()
            MPRemoteCommandHandlerStatusSuccess
        }
        register(center.pauseCommand) {
            if (isListenTogetherGuest()) return@register MPRemoteCommandHandlerStatusCommandFailed
            Settings.shared.pendingContinuePlayback = false
            wasPlayingBeforeInterruption = false
            pendingInterruptionRecovery = false
            val _ = onRemotePause?.invoke()
            pause()
            MPRemoteCommandHandlerStatusSuccess
        }
        register(center.togglePlayPauseCommand) {
            if (isListenTogetherGuest()) return@register MPRemoteCommandHandlerStatusCommandFailed
            Settings.shared.pendingContinuePlayback = false
            if (_isPlaying.value) {
                wasPlayingBeforeInterruption = false
                pendingInterruptionRecovery = false
                val _ = onRemotePause?.invoke()
                pause()
            } else if (onRemotePause?.invoke() == true) {
                wasPlayingBeforeInterruption = false
                pendingInterruptionRecovery = false
            } else {
                pendingInterruptionRecovery = false
                if (onRemotePlay?.invoke() != true) resume()
            }
            MPRemoteCommandHandlerStatusSuccess
        }
        register(center.nextTrackCommand) { handleRemoteSkip(next = true) }
        register(center.previousTrackCommand) { handleRemoteSkip(next = false) }
        updateRemoteSkipAvailability(canSkipNext = false, canSkipPrevious = false)
        center.skipForwardCommand.enabled = false
        center.skipBackwardCommand.enabled = false
        register(center.changePlaybackPositionCommand) { event ->
            if (isListenTogetherGuest()) return@register MPRemoteCommandHandlerStatusCommandFailed
            val position =
                (event as? MPChangePlaybackPositionCommandEvent)?.positionTime
                    ?: return@register MPRemoteCommandHandlerStatusCommandFailed
            requestSeek((position * 1000).toLong())
            MPRemoteCommandHandlerStatusSuccess
        }
    }

    internal fun updateRemotePlaybackLock() {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        val enabled = !isListenTogetherGuest()
        center.playCommand.enabled = enabled
        center.pauseCommand.enabled = enabled
        center.togglePlayPauseCommand.enabled = enabled
        center.changePlaybackPositionCommand.enabled = enabled
    }

    internal fun requestSeek(
        positionMs: Long,
        relative: Boolean = false,
    ) {
        if (isListenTogetherGuest()) return
        seekRequestFlow.tryEmit(positionMs to relative)
    }

    internal fun updateRemoteSkipAvailability(
        canSkipNext: Boolean,
        canSkipPrevious: Boolean,
    ) {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        center.nextTrackCommand.enabled = canSkipNext
        center.previousTrackCommand.enabled = canSkipPrevious
    }

    internal fun handleRemoteSkip(next: Boolean): Long {
        val center = MPRemoteCommandCenter.sharedCommandCenter()
        val command = if (next) center.nextTrackCommand else center.previousTrackCommand
        if (isListenTogetherGuest() || !command.enabled) return MPRemoteCommandHandlerStatusCommandFailed
        if (next) skipToNext() else skipToPrevious()
        return MPRemoteCommandHandlerStatusSuccess
    }

    private fun register(
        command: MPRemoteCommand,
        handler: (Any?) -> Long,
    ) {
        command.enabled = true
        remoteTargets += command to command.addTargetWithHandler(handler)
    }

    private fun isOutputRendering(): Boolean =
        if (engineActive) {
            engineLoaded && IosBufferedAudio.output?.isPlaying() == true
        } else {
            player.timeControlStatus == AVPlayerTimeControlStatusPlaying
        }

    private fun updateNowPlayingInfo() {
        val song = _currentSong.value ?: return
        publishedDurationMs = _duration.value
        val queueList = queue.songs.value
        val queueIndex = queue.currentIndex.value
        MPNowPlayingInfoCenter.defaultCenter().nowPlayingInfo =
            mutableMapOf<Any?, Any?>(
                MPMediaItemPropertyTitle to song.title,
                MPMediaItemPropertyArtist to song.artists.joinToString { it.name },
                MPMediaItemPropertyPlaybackDuration to _duration.value / 1000.0,
                MPNowPlayingInfoPropertyElapsedPlaybackTime to currentPositionMs() / 1000.0,
                MPNowPlayingInfoPropertyPlaybackRate to
                    if (_isPlaying.value && isOutputRendering()) _playbackSpeed.value else 0f,
                MPNowPlayingInfoPropertyMediaType to 1L,
                MPNowPlayingInfoPropertyPlaybackQueueIndex to if (queueIndex >= 0) queueIndex else 0,
                MPNowPlayingInfoPropertyPlaybackQueueCount to queueList.size,
            ).apply {
                song.album?.name?.let { put(MPMediaItemPropertyAlbumTitle, it) }
                nowPlayingArtwork?.let { put(MPMediaItemPropertyArtwork, it) }
                nowPlayingAnimatedArtwork.forEach { (key, value) -> put(key, value) }
            }
    }

    @OptIn(BetaInteropApi::class)
    private fun loadNowPlayingArtwork(song: SongItem) {
        hasActiveNowPlayingSession = true
        artworkJob?.cancel()
        nowPlayingArtwork = null
        nowPlayingArtworkImage = null
        loadNowPlayingAnimatedArtwork(song)
        val artworkUrl = song.thumbnail ?: return
        artworkJob =
            scope.launch {
                val context = PlatformContext.INSTANCE
                val request =
                    ImageRequest
                        .Builder(context)
                        .data(artworkUrl)
                        .size(600, 600)
                        .maxBitmapSize(Size(600, 600))
                        .precision(Precision.EXACT)
                        .build()
                val bitmap =
                    ((SingletonImageLoader.get(context).execute(request) as? SuccessResult)?.image as? BitmapImage)?.bitmap
                        ?: return@launch
                val image =
                    withContext(Dispatchers.Default) {
                        Image.makeFromBitmap(squareArtwork(bitmap)).use { skiaImage ->
                            skiaImage.encodeToData()?.use { data ->
                                data.bytes.usePinned { bytes ->
                                    UIImage.imageWithData(NSData.create(bytes.addressOf(0), data.size.toULong()))
                                }
                            }
                        }
                    } ?: return@launch
                if (_currentSong.value?.id != song.id) return@launch
                nowPlayingArtworkImage = image
                nowPlayingArtwork = MPMediaItemArtwork(CGSizeMake(600.0, 600.0)) { image }
                updateNowPlayingInfo()
            }
    }

    // Music video thumbnails are 16:9. The app crops them to square covers, and CarPlay and the lock screen need the same crop.
    private fun squareArtwork(bitmap: Bitmap): Bitmap {
        val side = minOf(bitmap.width, bitmap.height)
        if (side <= 0 || bitmap.width == bitmap.height) return bitmap
        val square = Bitmap()
        val subset = IRect.makeXYWH((bitmap.width - side) / 2, (bitmap.height - side) / 2, side, side)
        return if (bitmap.extractSubset(square, subset)) square else bitmap
    }

    private fun nowPlayingAnimatedArtworkSettingsKey(): List<Any> =
        listOf(
            Settings.shared.isCanvasEnabled,
            Settings.shared.enableAnimatedCovers,
            Settings.shared.canvasEnabledSources,
            Settings.shared.animatedCoverResolution,
            Settings.shared.disableAnimatedArtworkOnMobileData,
        )

    private fun isNowPlayingAnimatedArtworkEnabled(): Boolean =
        Settings.shared.isAnimatedArtworkAllowedOnNetwork() &&
            CanvasContentSource.APPLE_MUSIC in CanvasContentSource.parseEnabled(Settings.shared.canvasEnabledSources) &&
            CanvasContentSource.APPLE_MUSIC.isEnabled(Settings.shared.isCanvasEnabled, Settings.shared.enableAnimatedCovers)

    private fun clearNowPlayingAnimatedArtwork(updateInfo: Boolean) {
        animatedArtworkJob?.cancel()
        animatedArtworkJob = null
        val hadEntries = nowPlayingAnimatedArtwork.isNotEmpty()
        nowPlayingAnimatedArtwork = emptyMap()
        activeAnimatedArtworkIds = emptySet()
        animatedArtworkAlbumId = null
        animatedArtworkSettingsKey = null
        IosNowPlayingAnimatedArtworkCache.updateActiveArtworkIds(emptySet())
        if (updateInfo && hadEntries) updateNowPlayingInfo()
    }

    private fun loadNowPlayingAnimatedArtwork(
        song: SongItem,
        forceReload: Boolean = false,
    ) {
        if (!IosNowPlayingAnimatedArtworkBridge.isSupported) return
        if (!isNowPlayingAnimatedArtworkEnabled()) {
            clearNowPlayingAnimatedArtwork(updateInfo = true)
            return
        }
        val settingsKey = nowPlayingAnimatedArtworkSettingsKey()
        val albumId = song.album?.id?.takeIf(String::isNotBlank)
        if (!forceReload &&
            albumId != null &&
            albumId == animatedArtworkAlbumId &&
            animatedArtworkSettingsKey == settingsKey &&
            nowPlayingAnimatedArtwork.isNotEmpty()
        ) {
            return
        }
        val artist = song.artists.joinToString(", ") { it.name }.trim()
        if (artist.isBlank()) {
            clearNowPlayingAnimatedArtwork(updateInfo = true)
            return
        }
        clearNowPlayingAnimatedArtwork(updateInfo = true)
        animatedArtworkSettingsKey = settingsKey
        animatedArtworkJob =
            scope.launch {
                val result =
                    try {
                        withContext(Dispatchers.IO) {
                            animatedArtworkService.fetchAnimatedCover(
                                title = song.title,
                                artist = artist,
                                album = song.album?.name,
                                explicit = song.artworkExplicitness,
                            )
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        null
                    }
                if (!hasActiveNowPlayingSession || _currentSong.value?.id != song.id || !isNowPlayingAnimatedArtworkEnabled()) return@launch
                if (result == null) {
                    clearNowPlayingAnimatedArtwork(updateInfo = true)
                    return@launch
                }
                val squareUrl = result.url.takeUnless { result.squareIsTallFallback }
                val tallUrl = result.tallUrl
                val squareId = squareUrl?.let { "1x1:${it.encodeUtf8().sha256().hex()}" }
                val tallId = tallUrl?.let { "3x4:${it.encodeUtf8().sha256().hex()}" }
                val newActiveIds = setOfNotNull(squareId, tallId)
                if (newActiveIds.isEmpty()) {
                    clearNowPlayingAnimatedArtwork(updateInfo = true)
                    return@launch
                }
                if (newActiveIds == activeAnimatedArtworkIds && nowPlayingAnimatedArtwork.isNotEmpty()) {
                    animatedArtworkAlbumId = albumId
                    return@launch
                }
                val (squarePreview, tallPreview) =
                    withTimeoutOrNull(4_000L) {
                        coroutineScope {
                            val squareDeferred =
                                result.previewImageUrl?.takeIf { squareUrl != null }?.let { url ->
                                    async(Dispatchers.IO) {
                                        runCatching { preloadIosAnimatedArtworkPreviewImage(url, 768, 768) }.getOrNull()
                                    }
                                }
                            val tallDeferred =
                                result.tallPreviewImageUrl?.takeIf { tallUrl != null }?.let { url ->
                                    async(Dispatchers.IO) {
                                        runCatching { preloadIosAnimatedArtworkPreviewImage(url, 768, 1024) }.getOrNull()
                                    }
                                }
                            squareDeferred?.await() to tallDeferred?.await()
                        }
                    } ?: (null to null)
                if (!hasActiveNowPlayingSession || _currentSong.value?.id != song.id || !isNowPlayingAnimatedArtworkEnabled()) return@launch
                val spec =
                    IosNowPlayingAnimatedArtworkSpec(
                        squareArtworkId = squareId,
                        squareVideoUrl = squareUrl,
                        squarePreviewImageUrl = result.previewImageUrl.takeIf { squareUrl != null },
                        squarePreviewImage = squarePreview,
                        tallArtworkId = tallId,
                        tallVideoUrl = tallUrl,
                        tallPreviewImageUrl = result.tallPreviewImageUrl.takeIf { tallUrl != null },
                        tallPreviewImage = tallPreview,
                    )
                val entries = IosNowPlayingAnimatedArtworkBridge.createEntries(spec, nowPlayingArtworkImage)
                if (entries.isEmpty()) {
                    clearNowPlayingAnimatedArtwork(updateInfo = true)
                    return@launch
                }
                activeAnimatedArtworkIds = newActiveIds
                animatedArtworkAlbumId = albumId
                IosNowPlayingAnimatedArtworkCache.updateActiveArtworkIds(newActiveIds)
                nowPlayingAnimatedArtwork = entries
                updateNowPlayingInfo()
            }
    }

    private fun emitQueuePlayback(song: SongItem) {
        suspendForQueueTransition()
        _latestQueuePlaybackRequestId++
        _queuePlaybackRequests.tryEmit(
            QueuePlaybackRequest(
                requestId = _latestQueuePlaybackRequestId,
                song = song,
            ),
        )
    }

    private fun finishPlaybackReporting() {
        _currentPosition.value = currentPositionMs()
        if (playbackInstanceId > 0L) {
            playbackReporter.onPlaybackStopped(playbackInstanceId, _currentPosition.value)
            playbackInstanceId = 0L
        }
        playbackInstanceFlow.value = null
    }

    private fun cleanupItemObservers() {
        playbackObservation?.close()
        playbackObservation = null
        isPositionSeekPending = false
        loadedRangesDirty = true
        loadedRanges = emptyList()
        itemStateObserverTokens.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        itemStateObserverTokens.clear()
        endObserverToken?.let {
            NSNotificationCenter.defaultCenter.removeObserver(it)
            endObserverToken = null
        }
        failObserverToken?.let {
            NSNotificationCenter.defaultCenter.removeObserver(it)
            failObserverToken = null
        }
    }
}

internal fun iosNativePlaybackFailureCategory(error: NSError?): PlaybackFailureCategory {
    val networkError =
        generateSequence(error) { it.userInfo[NSUnderlyingErrorKey] as? NSError }
            .take(4)
            .firstOrNull { it.domain == NSURLErrorDomain }
            ?: return PlaybackFailureCategory.UNKNOWN
    return when (networkError.code) {
        NSURLErrorTimedOut -> PlaybackFailureCategory.TIMEOUT
        NSURLErrorFileDoesNotExist, NSURLErrorNoPermissionsToReadFile -> PlaybackFailureCategory.UNAVAILABLE
        else -> PlaybackFailureCategory.NETWORK
    }
}
