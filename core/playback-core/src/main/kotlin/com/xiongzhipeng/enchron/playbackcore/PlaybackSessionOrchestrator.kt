package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max

data class VideoSampleProviderInfo(
    val providerKind: String = "FFmpeg",
    val containerFormat: String = "unknown",
    val durationSeconds: Double = 0.0,
    val nominalFrameRate: Double = 30.0,
    val codecName: String = "h264",
    val codecTag: String = "avc1",
    val isMVHEVC: Boolean = false,
    val dimensions: String = "640x360",
    val colorPrimaries: String = "ITU_R_709",
    val transferFunction: String = "ITU_R_709",
    val yCbCrMatrix: String = "ITU_R_709",
    val range: String = "video",
    val seekability: ObservedStringFact = ObservedStringFact.known("providerRebuild"),
    val selectedRawTrackMapping: ObservedStringFact = ObservedStringFact.known("video.0"),
    val timebase: ObservedStringFact = ObservedStringFact.known("1/600"),
    val codecConfigurationSummary: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NONE),
    val formatSignaling: VideoFormatSignalingSummary = VideoFormatSignalingSummary(provenance = "provider")
)

data class AudioSampleProviderInfo(
    val providerKind: String = "FFmpegAudio",
    val streamIndex: Int = 1,
    val codecName: String = "aac",
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2
)

data class AudioSamplePacket(
    val presentationTimeSeconds: Double = 0.0,
    val durationSeconds: Double = 0.5,
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
    val sampleCount: Int = 24_000,
    val bitsPerChannel: Int = 32,
    val bytesPerFrame: Int = 8,
    val framesPerPacket: Int = 1,
    val formatID: String = "lpcm",
    val formatFlags: Long = 41L,
    val isFloatPCM: Boolean = true,
    val isInterleaved: Boolean = true,
    val magicCookieSize: Int = 0,
    val magicCookieHash: String = "none",
    val trueHDDecoderInputPacketCount: Long? = null,
    val trueHDDecoderBatchCount: Long? = null,
    val trueHDAggregatedDecoderBatchCount: Long? = null,
    val trueHDOutputSampleBufferCount: Long? = null,
    val trueHDLastDecoderBatchInputPacketCount: Int? = null
)

sealed class VideoSampleProviderEvent {
    data class Sample(
        val packet: CompressedVideoSamplePacket,
        val isMarkerOnly: Boolean = false
    ) : VideoSampleProviderEvent()
    data object FormatChanged : VideoSampleProviderEvent()
    data object Flush : VideoSampleProviderEvent()
    data object End : VideoSampleProviderEvent()
}

interface VideoSampleProviderPort {
    val info: VideoSampleProviderInfo
    suspend fun prepare(
        locator: String,
        sourceInformation: MediaSourceInformation?,
        startTimeSeconds: Double
    )
    fun start()
    suspend fun nextEvent(): VideoSampleProviderEvent
    fun cancel()
}

interface AudioSampleProviderPort {
    val info: AudioSampleProviderInfo?
    suspend fun probeTracks(locator: String): List<PlaybackAudioTrack>
    suspend fun tracks(
        locator: String,
        description: PlaybackSourceDescription?
    ): List<PlaybackAudioTrack> {
        return description?.audioTracks ?: probeTracks(locator)
    }
    suspend fun prepare(locator: String, startTimeSeconds: Double, streamIndex: Int?)
    suspend fun copyNextSample(): AudioSamplePacket?
    fun cancel()
}

class NoAudioSampleProviderPort : AudioSampleProviderPort {
    override val info: AudioSampleProviderInfo? = null
    override suspend fun probeTracks(locator: String): List<PlaybackAudioTrack> = emptyList()
    override suspend fun prepare(locator: String, startTimeSeconds: Double, streamIndex: Int?) {}
    override suspend fun copyNextSample(): AudioSamplePacket? = null
    override fun cancel() {}
}

fun interface MediaSourceInformationLoaderPort {
    suspend fun load(locator: String): MediaSourceInformation
}

sealed class RendererEnqueueOutcome {
    data object Accepted : RendererEnqueueOutcome()
    data class AcceptedWithWarnings(val warnings: List<String>) : RendererEnqueueOutcome()
    data object CancelledByFlush : RendererEnqueueOutcome()
    data class RequiresFlush(val message: String) : RendererEnqueueOutcome()
}

interface VideoRendererSinkPort {
    fun enqueueImmediately(sample: CompressedVideoSamplePacket): RendererEnqueueOutcome
    suspend fun flush(removingDisplayedImage: Boolean)
    fun observeRenderingEventsAfterFinishedEnqueuing(handler: (RendererFailureFact) -> Unit) {}
    fun stopRenderingEventObservation() {}
}

interface AudioRendererSinkPort {
    fun enqueueImmediately(sample: AudioSamplePacket): RendererEnqueueOutcome
    fun flush()
    fun stopRenderingEventObservation() {}
}

interface RendererFailureMonitorPort {
    fun start(handler: (RendererFailureFact) -> Unit)
    fun stop()
}

class DefaultVideoRendererSink : VideoRendererSinkPort {
    private val lock = Any()
    private val samples = ArrayList<CompressedVideoSamplePacket>()
    var flushCount: Int = 0
        private set
    var lastFlushRemovedDisplayedImage: Boolean? = null
        private set

    val enqueuedCount: Int
        get() = synchronized(lock) { samples.size }

    val enqueuedSamples: List<CompressedVideoSamplePacket>
        get() = synchronized(lock) { ArrayList(samples) }

    override fun enqueueImmediately(sample: CompressedVideoSamplePacket): RendererEnqueueOutcome {
        synchronized(lock) { samples.add(sample) }
        return RendererEnqueueOutcome.Accepted
    }

    override suspend fun flush(removingDisplayedImage: Boolean) {
        synchronized(lock) {
            samples.clear()
            flushCount += 1
            lastFlushRemovedDisplayedImage = removingDisplayedImage
        }
    }
}

class DefaultAudioRendererSink : AudioRendererSinkPort {
    private val lock = Any()
    private val samples = ArrayList<AudioSamplePacket>()
    var flushCount: Int = 0
        private set

    val enqueuedSamples: List<AudioSamplePacket>
        get() = synchronized(lock) { ArrayList(samples) }

    override fun enqueueImmediately(sample: AudioSamplePacket): RendererEnqueueOutcome {
        synchronized(lock) { samples.add(sample) }
        return RendererEnqueueOutcome.Accepted
    }

    override fun flush() {
        synchronized(lock) {
            samples.clear()
            flushCount += 1
        }
    }
}

class DemuxSourceEpochTracker {
    private val lock = Any()
    private var openLocator: String? = null
    private var epochCounter: Long = 0L

    fun currentEpoch(): Long? = synchronized(lock) {
        if (openLocator == null) null else epochCounter
    }

    fun openSource(locator: String): Long = synchronized(lock) {
        if (openLocator != null) {
            if (openLocator != locator) throw FFmpegDemuxSessionError.SourceChanged
            return@synchronized epochCounter
        }
        epochCounter += 1L
        openLocator = locator
        epochCounter
    }

    fun rotateEpoch(): Long = synchronized(lock) {
        epochCounter += 1L
        epochCounter
    }

    fun requireEpoch(boundEpoch: Long) {
        val current = currentEpoch()
        if (current == null || current != boundEpoch) {
            throw FFmpegDemuxSessionError.EpochMoved
        }
    }

    fun isOpenFor(locator: String): Boolean = synchronized(lock) {
        openLocator != null && openLocator == locator
    }
}

class SampleReaderCancellationGuard<T> {
    private val lock = Any()
    private var isReading = false
    private var isCancelled = false
    private var isDestroyed = false
    private var destroyAction: (() -> Unit)? = null

    fun beginRead(): Boolean = synchronized(lock) {
        if (isCancelled || isDestroyed) return@synchronized false
        isReading = true
        true
    }

    fun endRead(): Boolean {
        val deferredDestroy: (() -> Unit)? = synchronized(lock) {
            isReading = false
            if (isCancelled && !isDestroyed) {
                isDestroyed = true
                destroyAction
            } else {
                null
            }
        }
        deferredDestroy?.invoke()
        return synchronized(lock) { !isCancelled }
    }

    fun cancel(onDestroy: () -> Unit) {
        val runNow: Boolean = synchronized(lock) {
            if (isCancelled) return
            isCancelled = true
            destroyAction = onDestroy
            if (!isReading && !isDestroyed) {
                isDestroyed = true
                true
            } else {
                false
            }
        }
        if (runNow) {
            onDestroy()
        }
    }
}

class PlaybackCoreSessionEngine(
    val traceID: String = UUID.randomUUID().toString(),
    private val provider: VideoSampleProviderPort,
    private val audioProvider: AudioSampleProviderPort = NoAudioSampleProviderPort(),
    private val subtitleProvider: SubtitleProviderPort = NoSubtitleProviderPort(),
    private val mediaSourceInformationLoader: MediaSourceInformationLoaderPort? = null,
    private val rendererSink: VideoRendererSinkPort = DefaultVideoRendererSink(),
    private val audioRendererSink: AudioRendererSinkPort = DefaultAudioRendererSink(),
    private val rendererFailureMonitor: RendererFailureMonitorPort? = null,
    private val firstVideoFrameDeadlineMs: Long = 10_000L,
    private val firstVideoFrameObservation: (() -> Boolean)? = null,
    private val videoPrerollDisplayObservation: (() -> Boolean)? = null,
    private val videoRendererReadyObservation: (() -> Boolean)? = null,
    private val videoRendererDroppedCountObservation: (() -> Int?)? = null,
    private val externalSubtitlePreparationDeadlineMs: Long = 10_000L,
    private val seekProgressStallTimeoutMs: Long = PlaybackBufferingPolicy.SEEK_PROGRESS_STALL_TIMEOUT_MS,
    private val platformName: String = "picoOS",
    private val hardwareDisplayFacts: FactAvailability = FactAvailability.UNKNOWN,
    private val ffmpegBuildConfiguration: String = PlaybackDiagnosticsStore.DEFAULT_FFMPEG_BUILD_CONFIGURATION
) {
    val debugStore = PlaybackDiagnosticsStore()
    val diagnostics = PlaybackDiagnostics()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()
    private val closeLock = Any()
    private val endStateLock = Any()
    private val rendererFailureLock = Any()
    private val rendererFlushLock = Any()
    private val timelineProgressRecoveryLock = Any()
    private val framesInFlightLock = Any()
    private val switchSinkLock = Any()
    private val wedgeRecoveryLock = Any()

    private val formatRewriter = VideoSampleFormatRewriter()
    private val videoFramesInFlight = RendererFramesInFlight()
    private val audioSpectrumAnalyzer = AudioSpectrumAnalyzer()
    private val audioSpectrumBuffer = AudioSpectrumFrameBuffer()

    val timelineProgressRecovery = PlaybackTimelineProgressRecovery()
    val deliveryContinuity = PlaybackDeliveryContinuity()

    var onStatusChange: ((PlaybackStatus) -> Unit)? = null
    var onDiagnosticsChange: ((PlaybackDiagnostics) -> Unit)? = null
    var onDeliveryContinuityChange: ((PlaybackDeliveryContinuityObservation) -> Unit)? = null
    var onAcceptedVideoFormatRevisionChange: ((Long) -> Unit)? = null
    var onSubtitleCuesChange: ((List<PlaybackSubtitleCue>) -> Unit)? = null
    var onSubtitleFrameChange: ((PlaybackSubtitleFrame?) -> Unit)? = null
    var onAudioSpectrumFrameChange: ((AudioSpectrumFrame) -> Unit)? = null

    private var switchSampleSink: PlaybackSwitchRendererSampleSink? = null
    private var rendererGraphIdentity = AtomicLong(1L)
    private var departingRendererIdentity: Long? = null

    @Volatile
    var graphRevision: Long = 1L
        private set

    @Volatile
    var streamEpoch: Long = 1L
        internal set

    @Volatile
    var audioStreamEpoch: Long = 1L
        internal set

    @Volatile
    var formatRevision: Long = 1L
        private set

    @Volatile
    var mediaKind: PlaybackMediaKind = PlaybackMediaKind.VIDEO
        private set

    @Volatile
    var readinessState: PlaybackReadinessState = PlaybackReadinessState.LOADING
        private set

    @Volatile
    var startStallLimitMs: Long = 30_000L

    @Volatile
    var sourceDescription: PlaybackSourceDescription? = null
        private set

    @Volatile
    var availableAudioTracks: List<PlaybackAudioTrack> = emptyList()
        private set

    @Volatile
    var selectedAudioStreamIndex: Int? = null
        private set

    @Volatile
    var hasAudio: Boolean = false
        internal set

    @Volatile
    var preferredPlaybackRate: Float = 1.0f
        private set

    @Volatile
    var timelineStartRate: Float = 1.0f
        internal set

    @Volatile
    var actualTimebaseRate: Float = 0.0f
        internal set

    @Volatile
    var synchronizerCurrentTimeSeconds: Double = 0.0
        internal set

    @Volatile
    var requestedTimelineStartSeconds: Double = Double.NaN
        private set

    @Volatile
    var hasStartedTimeline: Boolean = false
        private set

    @Volatile
    var isPrerolling: Boolean = false
        private set

    @Volatile
    var isClosed: Boolean = false
        private set

    @Volatile
    var isResetting: Boolean = false
        internal set

    @Volatile
    var isClosing: Boolean = false
        private set

    @Volatile
    var mediaSessionRecord: MediaSessionRecord? = null
        internal set

    @Volatile
    var activeFailureContext: PlaybackCoreActiveFailureContext? = null
        private set

    @Volatile
    var currentVolume: Float = 1.0f
        private set

    @Volatile
    var isMuted: Boolean = false
        private set

    @Volatile
    var effectiveStereoLayout: VideoStereoLayout = VideoStereoLayout.MONO
        private set

    @Volatile
    var effectiveProjectionKind: String? = null
        private set

    @Volatile
    var videoSampleDeliveryIsSuspended: Boolean = false
        private set

    @Volatile
    var displayedFrameObservationCount: Long = 0L
        private set

    @Volatile
    var flushCount: Long = 0L
        private set

    @Volatile
    var wedgeRecoveryAttempts: Int = 0

    @Volatile
    var displayStallWindowStartHostSeconds: Double? = null

    @Volatile
    var displayStallWindowDisplayedCount: Long = 0L

    @Volatile
    var displayStallWindowDroppedCount: Int? = null

    @Volatile
    var displayStallWindowAcceptedCount: Int = 0

    val wantsPlaybackStartOnReady: Boolean
        get() = timelineStartRate > 0.0f

    private var sourceLocator: String? = null
    private var sourceIsRemote: Boolean = false
    private var activeOperation: PlaybackOperationRecord? = null
    private var videoDeliveryJob: Job? = null
    private var audioDeliveryJob: Job? = null
    private var firstFrameDeadlineJob: Job? = null
    private var startGateWatchdogJob: Job? = null
    private var subtitleBeatJob: Job? = null
    private var videoDeliveryGeneration = AtomicLong(0L)
    private var hasStartedProvider = false
    private var hasRequestedVideoData = false
    private var pendingVideoSample: CompressedVideoSamplePacket? = null
    private var sourceEventSequence = AtomicLong(0L)
    private var acceptedInputCount = AtomicLong(0L)
    private var audioEnqueuedCount = AtomicLong(0L)
    private var audioEnqueuedFrameCount = AtomicLong(0L)
    private var lastAudioDeliveryEpoch: Long = 0L
    private var lastAudioDeliveryPts: Double = Double.NEGATIVE_INFINITY
    private var audioDeliveryMonotonic: Boolean = true
    private var audioDeliveryCount: Long = 0L

    private var desiredStereoOverride: VideoStereoLayout? = null
    private var desiredProjectionOverride: VideoProjectionOverride? = null
    private var desiredDynamicRangeOverride: VideoDynamicRangeOverride? = null
    private var pendingFormatOverrideWaiter: CompletableDeferred<Long>? = null
    private var pendingFormatOverrideTargetRevision: Long = 0L
    private var hasDeliveredFirstSample: Boolean = false
    private var sourceProjectionKind: String? = null

    private var acceptsRendererFailure: Boolean = true
    private var rendererFlushPending: Boolean = false
    private var videoRendererStatus: String = "unknown"
    private var videoRendererError: String? = null
    private var videoDeliveryFinished: Boolean = false
    private var wedgeRecoveryRequested: Boolean = false
    private var lastWedgeRecoveryHostSeconds: Double = Double.NEGATIVE_INFINITY
    private var videoDeliveryStartHostMs: Long = 0L
    private var prerollCoveringPts: Double? = null
    private var prerollFramesBeyondTarget: Int = 0
    private var pausedSeekAwaitsCoverage: Boolean = false
    private var decoderBootstrapComplete: Boolean = false
    private var decoderBootstrapTargetSeconds: Double? = null
    private var decoderBootstrapLastDtsSeconds: Double? = null
    private var decoderBootstrapImmediateCount: Long = 0L
    private var lastReportedDiagnosticsSecond: Int = Int.MIN_VALUE

    private var endRequiresAudio: Boolean = false
    private var endVideoProviderEnded: Boolean = false
    private var endAudioProviderEnded: Boolean = true
    private var endMaxVideoPts: Double? = null
    private var endMaxVideoPtsBeforeDuration: Double? = null
    private var endVideoPresentationEnd: Double? = null
    private var endAudioPresentationEnd: Double? = null
    private var endDidReportEnd: Boolean = false
    private var endIsClosed: Boolean = false
    private var closeCompletedDeferred = CompletableDeferred<Unit>()

    private var realityKitEntityIdentity: String? = null
    private var presentationViewIdentity: String? = null

    val subtitleCoordinator = SubtitleSessionCoordinator(
        debugStore = debugStore,
        mediaSessionID = traceID,
        subtitleProvider = subtitleProvider,
        currentTimeSecondsProvider = { currentTimeSeconds() },
        externalPreparationDeadlineMs = externalSubtitlePreparationDeadlineMs
    ).also { coord ->
        coord.onSubtitleCuesChange = { cues -> onSubtitleCuesChange?.invoke(cues) }
        coord.onSubtitleFrameChange = { frame -> onSubtitleFrameChange?.invoke(frame) }
    }

    val availableSubtitleTracks: List<PlaybackSubtitleTrack>
        get() = subtitleCoordinator.availableTracks

    val selectedSubtitleTrackID: String?
        get() = subtitleCoordinator.selectedTrackID

    val activeSubtitleCues: List<PlaybackSubtitleCue>
        get() = subtitleCoordinator.activeCues(currentTimeSeconds())

    val activeSubtitleFrame: PlaybackSubtitleFrame?
        get() = subtitleCoordinator.activeFrame

    val needsVideoRendererRecovery: Boolean
        get() = synchronized(rendererFlushLock) { rendererFlushPending }

    val videoLeadFrames: Int
        get() = RendererLeadBudget.frames(
            reorderDepth = diagnostics.videoReorderDepth,
            isRemoteSource = sourceIsRemote,
            secondsSinceDeliveryStart = if (videoDeliveryStartHostMs > 0L) {
                (System.currentTimeMillis() - videoDeliveryStartHostMs) / 1000.0
            } else {
                null
            },
            memoryPressure = RendererLeadBudget.MemoryPressure.NORMAL
        )

    val finalDisplayableVideoPresentationTimeSeconds: Double?
        get() = synchronized(endStateLock) {
            val dur = diagnostics.durationSeconds
            if (dur.isFinite() && dur > 0.0) {
                endMaxVideoPtsBeforeDuration
            } else {
                endMaxVideoPts
            }
        }

    fun debugSnapshot(): PlaybackDebugSnapshotV1 = debugStore.snapshot()

    fun setPlaybackSwitchRendererSampleSink(sink: PlaybackSwitchRendererSampleSink?) {
        synchronized(switchSinkLock) { switchSampleSink = sink }
    }

    fun currentPendingVideoSample(): CompressedVideoSamplePacket? = synchronized(stateLock) { pendingVideoSample }

    fun currentTimeSeconds(): Double = if (hasStartedTimeline) synchronizerCurrentTimeSeconds else 0.0

    fun currentRate(): Float {
        if (!hasStartedTimeline) return timelineStartRate
        return if (mediaSessionRecord?.lifecycle == PlaybackLifecycle.PLAYING) preferredPlaybackRate else 0.0f
    }

    fun setSynchronizerTimeForTesting(seconds: Double, rate: Float = actualTimebaseRate) {
        synchronizerCurrentTimeSeconds = seconds
        actualTimebaseRate = rate
        hasStartedTimeline = true
        subtitleCoordinator.recordState(seconds)
    }

    suspend fun prepare(
        locator: String,
        startTimeSeconds: Double = 0.0,
        startsPaused: Boolean = false,
        initialRate: Float? = null,
        initialAudioSelection: PlaybackInitialAudioSelection? = null,
        sourceTransport: PlaybackSourceTransport = PlaybackSourceTransport.LocalFile,
        provenance: String = "appOpen",
        accessRequirement: String = "appAdapterManaged"
    ) {
        sourceLocator = locator
        sourceIsRemote = sourceTransport.isRemote
        val resolvedRate = initialRate ?: if (startsPaused) 0.0f else 1.0f
        preferredPlaybackRate = if (resolvedRate > 0.0f) resolvedRate else 1.0f
        timelineStartRate = if (startsPaused) 0.0f else preferredPlaybackRate
        requestedTimelineStartSeconds = startTimeSeconds
        val summaryName = locator.substringAfterLast('/').ifBlank { locator }
        val record = MediaSessionRecord(
            mediaSessionID = traceID,
            source = MediaSourceRecord(locator, provenance, summaryName, accessRequirement),
            initialTimeSeconds = startTimeSeconds,
            startsPaused = startsPaused,
            initialRate = timelineStartRate,
            lifecycle = PlaybackLifecycle.OPENING
        )
        mediaSessionRecord = record
        debugStore.recordSession(record)
        debugStore.recordPlatform(platformName, hardwareDisplayFacts, ffmpegBuildConfiguration)

        val info = mediaSourceInformationLoader?.load(locator)
        val audioTracks = try {
            val desc = info?.let {
                PlaybackSourceDescription(
                    epoch = streamEpoch,
                    information = it,
                    audioTracks = it.playbackAudioTracks,
                    subtitleTracks = it.playbackSubtitleTracks
                )
            }
            audioProvider.tracks(locator, desc)
        } catch (t: Throwable) {
            diagnostics.audioRetired = true
            diagnostics.audioRetirementReason = t.message ?: t::class.simpleName
            recordFailureVideoContinues(
                t,
                PlaybackNode.PROVIDER_OPEN,
                "audioProvider.trackListFailed.videoContinues",
                "audioRetiredVideoContinues"
            )
            emptyList()
        }
        val subtitleTracks = try {
            val desc = info?.let {
                PlaybackSourceDescription(
                    epoch = streamEpoch,
                    information = it,
                    audioTracks = audioTracks,
                    subtitleTracks = it.playbackSubtitleTracks
                )
            }
            subtitleProvider.tracks(locator, desc)
        } catch (t: Throwable) {
            diagnostics.subtitlesRetired = true
            diagnostics.subtitleRetirementReason = t.message ?: t::class.simpleName
            recordFailureVideoContinues(
                t,
                PlaybackNode.PROVIDER_OPEN,
                "subtitleProvider.trackListFailed.videoContinues",
                "subtitlesRetiredVideoContinues"
            )
            emptyList()
        }
        if (info != null) {
            sourceDescription = PlaybackSourceDescription(
                epoch = streamEpoch,
                information = info,
                audioTracks = audioTracks,
                subtitleTracks = subtitleTracks
            )
            mediaKind = info.playbackMediaKind
            diagnostics.durationSeconds = info.durationSeconds
            diagnostics.dolbyVisionProfile = info.dolbyVisionProfile
            diagnostics.dolbyVisionCrossCompatibilityID = info.dolbyVisionCrossCompatibilityID
            diagnostics.dolbyVisionHasEnhancementLayer = info.dolbyVisionHasEnhancementLayer
            info.streams.firstOrNull { it.category == MediaSourceStreamCategory.VIDEO }?.video?.let { v ->
                diagnostics.videoReorderDepth = v.reorderDepth
                diagnostics.nominalFrameRate = v.nominalFrameRate
                diagnostics.videoPixelWidth = v.width
                diagnostics.videoPixelHeight = v.height
            }
        } else {
            mediaKind = PlaybackMediaKind.VIDEO
        }
        availableAudioTracks = audioTracks
        debugStore.recordAvailableAudioTracks(audioTracks)
        subtitleCoordinator.initializeTracks(locator, subtitleTracks)

        if (mediaKind == PlaybackMediaKind.VIDEO) {
            provider.prepare(locator, info, startTimeSeconds)
            val pInfo = provider.info
            if (diagnostics.durationSeconds <= 0.0) {
                diagnostics.durationSeconds = pInfo.durationSeconds
            }
            if (diagnostics.nominalFrameRate <= 0.0) {
                diagnostics.nominalFrameRate = pInfo.nominalFrameRate
            }
            sourceProjectionKind = pInfo.formatSignaling.projectionKind.value
            effectiveProjectionKind = sourceProjectionKind
            val openSnap = ProviderOpenSnapshot(
                mediaSessionID = traceID,
                sourceSummary = summaryName,
                providerKind = pInfo.providerKind,
                containerFormat = pInfo.containerFormat,
                durationSeconds = diagnostics.durationSeconds,
                seekability = pInfo.seekability,
                selectedRawTrackMapping = pInfo.selectedRawTrackMapping,
                codecName = pInfo.codecName,
                codecTag = pInfo.codecTag,
                isMVHEVC = pInfo.isMVHEVC,
                dimensions = pInfo.dimensions,
                nominalFrameRate = diagnostics.nominalFrameRate,
                timebase = pInfo.timebase,
                codecConfigurationSummary = pInfo.codecConfigurationSummary,
                formatSignaling = pInfo.formatSignaling
            )
            debugStore.recordProviderOpen(openSnap)
            debugStore.recordVideoTrack(
                VideoTrackRecord(
                    mediaSessionID = traceID,
                    videoTrackID = "$traceID.video.0",
                    rawSourceMapping = pInfo.selectedRawTrackMapping.value ?: "video.0",
                    codecName = pInfo.codecName,
                    sourceSnapshotID = openSnap.snapshotID,
                    dimensions = pInfo.dimensions,
                    nominalFrameRate = diagnostics.nominalFrameRate,
                    timebase = pInfo.timebase,
                    selected = true
                )
            )
        }

        val chosenAudioIndex = when {
            initialAudioSelection != null -> PlaybackAudioTrackMatcher.streamIndex(initialAudioSelection, audioTracks)
            else -> null
        }
        if (audioTracks.isNotEmpty() || mediaKind == PlaybackMediaKind.AUDIO_ONLY) {
            try {
                audioProvider.prepare(locator, startTimeSeconds, chosenAudioIndex)
                val aInfo = audioProvider.info
                if (aInfo != null) {
                    val resolvedStreamIndex = chosenAudioIndex ?: aInfo.streamIndex
                    hasAudio = true
                    selectedAudioStreamIndex = resolvedStreamIndex
                    debugStore.recordAudioTrack(
                        AudioTrackRecord(
                            mediaSessionID = traceID,
                            audioTrackID = "$traceID.audio.$resolvedStreamIndex",
                            rawStreamIndex = resolvedStreamIndex,
                            codecName = aInfo.codecName,
                            sampleRate = aInfo.sampleRate,
                            channelCount = aInfo.channelCount,
                            selected = true
                        )
                    )
                }
            } catch (t: Throwable) {
                hasAudio = false
                selectedAudioStreamIndex = null
                diagnostics.audioRetired = true
                diagnostics.audioRetirementReason = t.message ?: t::class.simpleName
                recordFailureVideoContinues(
                    t,
                    PlaybackNode.PROVIDER_OPEN,
                    "audioProvider.openFailed.videoContinues",
                    "audioRetiredVideoContinues"
                )
            }
        }
        resetEndState(requiresAudio = hasAudio)
        updateLifecycle(PlaybackLifecycle.READY)
        recordAudioRendererState()
        recordTimelineControlState()
        recordRendererState()
        rendererFailureMonitor?.start { fact -> publishRendererFailure(fact) }
    }

    fun start(armingFirstVideoFrameDeadline: Boolean = true) {
        if (isClosed) throw PlaybackControlError.MediaSessionClosed
        if (hasStartedProvider) return
        hasStartedProvider = true
        hasRequestedVideoData = true
        startSubtitleBeat()
        if (mediaKind == PlaybackMediaKind.AUDIO_ONLY) {
            hasStartedTimeline = true
            synchronizerCurrentTimeSeconds = requestedTimelineStartSeconds.takeIf { it.isFinite() } ?: 0.0
            actualTimebaseRate = timelineStartRate
            recordRendererState()
            startAudioDelivery()
            return
        }
        provider.start()
        if (hasAudio) {
            startAudioDelivery()
        }
        if (armingFirstVideoFrameDeadline && timelineStartRate > 0.0f) {
            armFirstVideoFrameDeadline()
        }
        startVideoDelivery()
        if (hasAudio && timelineStartRate > 0.0f) {
            armStartGateWatchdog()
        }
    }

    fun play(armingFirstVideoFrameDeadline: Boolean = true) {
        if (isClosed) throw PlaybackControlError.MediaSessionClosed
        timelineStartRate = preferredPlaybackRate
        if (!decoderBootstrapComplete && hasRequestedVideoData) {
            updateLifecycle(PlaybackLifecycle.PLAYING)
            return
        }
        val seq = debugStore.beginTimelineRateActivation(
            reason = PlaybackTimelineControlReason.PLAY,
            mediaTimeSeconds = synchronizerCurrentTimeSeconds,
            hostTimeSeconds = System.nanoTime() / 1e9,
            currentVideoDeliveryGeneration = videoDeliveryGeneration.get(),
            capturedVideoDeliveryGeneration = videoDeliveryGeneration.get(),
            currentState = currentTimelineControlState()
        )
        actualTimebaseRate = preferredPlaybackRate
        hasStartedTimeline = true
        isPrerolling = false
        debugStore.recordTimelineRateActivationReturned(seq)
        updateLifecycle(PlaybackLifecycle.PLAYING)
        onStatusChange?.invoke(PlaybackStatus.Playing)
        recordRendererState()
        if (armingFirstVideoFrameDeadline && mediaKind == PlaybackMediaKind.VIDEO) {
            armFirstVideoFrameDeadline()
        }
    }

    fun pause() {
        if (isClosed) throw PlaybackControlError.MediaSessionClosed
        cancelFirstVideoFrameDeadline()
        timelineStartRate = 0.0f
        setTimelineStopped(PlaybackTimelineControlReason.PAUSE)
        updateLifecycle(PlaybackLifecycle.PAUSED)
        onStatusChange?.invoke(PlaybackStatus.Paused)
        recordRendererState()
    }

    fun hush() {
        cancelFirstVideoFrameDeadline()
        timelineStartRate = 0.0f
        setTimelineStopped(PlaybackTimelineControlReason.CLOSE)
    }

    fun setRate(rate: Float) {
        if (isClosed) throw PlaybackControlError.MediaSessionClosed
        if (!rate.isFinite() || rate <= 0.0f) {
            debugStore.recordControlRejection(
                ControlRejectionRecord(
                    mediaSessionID = traceID,
                    kind = PlaybackOperationKind.SET_RATE,
                    reason = "invalidRate",
                    targetRate = rate
                )
            )
            debugStore.emit(
                mediaSessionID = traceID,
                kind = PlaybackArtifactEventName.controlRejected(PlaybackOperationKind.SET_RATE).rawValue,
                outcome = NodeOutcome.FAILED,
                details = mapOf("reason" to "invalidRate", "rate" to rate.toString())
            )
            throw PlaybackControlError.InvalidRate(rate)
        }
        preferredPlaybackRate = rate
        if (mediaSessionRecord?.lifecycle == PlaybackLifecycle.ENDED) {
            actualTimebaseRate = 0.0f
            recordRendererState()
            return
        }
        if (!hasStartedTimeline) throw PlaybackControlError.TimelineNotReady
        if (mediaSessionRecord?.lifecycle == PlaybackLifecycle.PLAYING) {
            timelineStartRate = rate
            actualTimebaseRate = rate
        }
        recordRendererState()
    }

    fun setVolume(volume: Float) {
        if (!volume.isFinite() || volume < 0.0f || volume > 1.0f) {
            throw PlaybackControlError.InvalidVolume(volume)
        }
        currentVolume = volume
        recordAudioRendererState()
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        recordAudioRendererState()
    }

    fun clampedSeekSeconds(requestedSeconds: Double): Double {
        if (!requestedSeconds.isFinite()) {
            throw PlaybackControlError.InvalidSeekTime(requestedSeconds)
        }
        val lower = max(0.0, requestedSeconds)
        val dur = diagnostics.durationSeconds
        return if (dur.isFinite() && dur > 0.0) minOf(lower, dur) else lower
    }

    suspend fun seek(
        targetSeconds: Double,
        startsPaused: Boolean,
        removingDisplayedImage: Boolean = true,
        requiresAudioTarget: Boolean = true,
        endsPlayback: Boolean = false
    ) {
        val locator = sourceLocator ?: return
        if (isClosed) return
        val target = clampedSeekSeconds(targetSeconds)
        val preservedRate = if (startsPaused) 0.0f else preferredPlaybackRate
        beginOperation(PlaybackOperationKind.SEEK, targetTimeSeconds = target)
        val subtitleSeekEpoch = subtitleCoordinator.beginTimelineDiscontinuity()
        debugStore.emit(
            mediaSessionID = traceID,
            kind = "control.seek.started",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("targetSeconds" to target.toString())
        )
        stopAudioDelivery()
        setTimelineStopped(PlaybackTimelineControlReason.SEEK)
        audioProvider.cancel()
        audioRendererSink.flush()
        resetEndState(requiresAudio = hasAudio)
        audioStreamEpoch += 1L

        val seeksToKnownEnd = endsPlayback ||
            (diagnostics.durationSeconds > 0.0 && abs(target - diagnostics.durationSeconds) <= 1.0 / 60_000.0)
        if (seeksToKnownEnd) {
            stopVideoDelivery()
            rendererSink.flush(removingDisplayedImage)
            flushCount += 1L
            streamEpoch += 1L
            discardVideoFramesInFlight()
            completeSeekAtEnd(target, subtitleSeekEpoch, explicitEndIntent = endsPlayback)
            return
        }

        try {
            stopVideoDelivery()
            isResetting = true
            provider.cancel()
            rendererSink.flush(removingDisplayedImage)
            flushCount += 1L
            streamEpoch += 1L
            discardVideoFramesInFlight()
            provider.prepare(locator, sourceDescription?.information, target)
            provider.start()
            if (hasAudio) {
                try {
                    audioProvider.prepare(locator, target, selectedAudioStreamIndex)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    recordFailure(t, PlaybackNode.PROVIDER_OPEN, "audioProvider.seekOpenFailed")
                    throw t
                }
            }
        } catch (t: Throwable) {
            isResetting = false
            if (t is CancellationException) {
                debugStore.emit(
                    mediaSessionID = traceID,
                    kind = "control.seek.superseded",
                    outcome = NodeOutcome.TERMINATED_BY_CLEANUP,
                    details = mapOf("targetSeconds" to target.toString())
                )
                finishActiveOperation(PlaybackOperationState.TERMINATED_BY_CLEANUP)
                throw CorePlaybackError.SeekSuperseded(target)
            }
            if (debugStore.snapshot().lastFailure?.recoverability != "notRecoverableWithinMediaSession") {
                recordFailure(t, PlaybackNode.PROVIDER_OPEN, "control.seek.failed")
            }
            finishActiveOperation(PlaybackOperationState.FAILED, t.message)
            onStatusChange?.invoke(PlaybackStatus.Failed(t.message ?: "Seek failed"))
            throw t
        }

        timelineStartRate = preservedRate
        requestedTimelineStartSeconds = target
        hasStartedTimeline = false
        prerollCoveringPts = null
        prerollFramesBeyondTarget = 0
        pausedSeekAwaitsCoverage = preservedRate == 0.0f
        isPrerolling = false
        isResetting = false
        decoderBootstrapComplete = false
        recordTimelineControlState()
        startVideoDelivery()
        if (hasAudio) {
            startAudioDelivery()
        }

        val expectedEpoch = streamEpoch
        val expectedAudioEpoch = audioStreamEpoch
        var lastProgressAtMs = System.currentTimeMillis()
        var lastSampleCount = debugStore.snapshot().sampleCount
        var lastAudioCount = debugStore.snapshot().audioSampleBufferCount
        try {
            while (true) {
                val snap = debugStore.snapshot()
                val audioReady = !requiresAudioTarget || !hasAudio || (
                    snap.lastAudioSample?.streamEpoch == expectedAudioEpoch &&
                        samplePresentationCoversTarget(
                            snap.lastAudioSample.presentationTimeSeconds,
                            snap.lastAudioSample.durationSeconds,
                            target
                        )
                    )
                val videoReady = snap.lastVideoSample?.let { sample ->
                    val input = snap.lastAcceptedRendererInput
                    sample.streamEpoch == expectedEpoch &&
                        samplePresentationCoversTarget(sample.presentationTimeSeconds, sample.durationSeconds, target) &&
                        input != null &&
                        input.streamEpoch == expectedEpoch &&
                        input.sourceEventID == sample.sourceEventID &&
                        input.outcome == RendererInputOutcome.ACCEPTED
                } == true
                if (videoReady && audioReady) {
                    if (preservedRate == 0.0f) {
                        val settled = settlePausedSeekPosition(target)
                        synchronizerCurrentTimeSeconds = settled
                        hasStartedTimeline = true
                        actualTimebaseRate = 0.0f
                        diagnostics.currentSeconds = settled
                        updateLifecycle(PlaybackLifecycle.PAUSED)
                        onStatusChange?.invoke(PlaybackStatus.Paused)
                    } else {
                        synchronizerCurrentTimeSeconds = target
                        hasStartedTimeline = true
                        val displayDeadline = System.currentTimeMillis() + seekProgressStallTimeoutMs
                        while (!videoPrerollDisplayIsReady() && System.currentTimeMillis() < displayDeadline) {
                            actualTimebaseRate = 0.0f
                            isPrerolling = true
                            delay(5L)
                        }
                        if (videoPrerollDisplayIsReady()) {
                            actualTimebaseRate = preservedRate
                            isPrerolling = false
                            updateLifecycle(PlaybackLifecycle.PLAYING)
                            onStatusChange?.invoke(PlaybackStatus.Playing)
                        } else {
                            actualTimebaseRate = 0.0f
                            isPrerolling = true
                        }
                    }
                    subtitleCoordinator.completeTimelineDiscontinuity(subtitleSeekEpoch, target)
                    finishActiveOperation(PlaybackOperationState.COMPLETED)
                    recordRendererState()
                    return
                }
                if (snap.lastMediaEvent?.kind == MediaEventKind.END && snap.lastMediaEvent.streamEpoch == expectedEpoch) {
                    val covers = acceptedVideoCoversTarget(target)
                    if (!covers) {
                        val deliveredEnd = synchronized(endStateLock) { endVideoPresentationEnd }
                        val err = CorePlaybackError.MediaInputTruncated(deliveredEnd, diagnostics.durationSeconds)
                        reportTruncatedInputEnd(deliveredEnd, diagnostics.durationSeconds)
                        subtitleCoordinator.completeTimelineDiscontinuity(subtitleSeekEpoch, target)
                        finishActiveOperation(PlaybackOperationState.FAILED, err.message)
                        throw err
                    }
                    if (audioReady || synchronized(endStateLock) { endAudioProviderEnded }) {
                        if (preservedRate == 0.0f) {
                            val settled = prerollCoveringPts ?: synchronized(endStateLock) { endMaxVideoPts } ?: target
                            synchronizerCurrentTimeSeconds = settled
                            hasStartedTimeline = true
                            actualTimebaseRate = 0.0f
                            diagnostics.currentSeconds = settled
                            updateLifecycle(PlaybackLifecycle.PAUSED)
                            onStatusChange?.invoke(PlaybackStatus.Paused)
                        } else {
                            completeSeekAtEnd(target, subtitleSeekEpoch, explicitEndIntent = false)
                            return
                        }
                        subtitleCoordinator.completeTimelineDiscontinuity(subtitleSeekEpoch, target)
                        finishActiveOperation(PlaybackOperationState.COMPLETED)
                        recordRendererState()
                        return
                    }
                }
                if (snap.lastError != null && snap.lastFailure?.recoverability != "audioRetiredVideoContinues") {
                    throw PlaybackProviderError.ffmpeg(snap.lastError)
                }
                val nowMs = System.currentTimeMillis()
                if (snap.sampleCount != lastSampleCount || snap.audioSampleBufferCount != lastAudioCount) {
                    lastSampleCount = snap.sampleCount
                    lastAudioCount = snap.audioSampleBufferCount
                    lastProgressAtMs = nowMs
                }
                if (nowMs - lastProgressAtMs >= seekProgressStallTimeoutMs) {
                    break
                }
                delay(10L)
            }
        } catch (ce: CancellationException) {
            debugStore.emit(
                mediaSessionID = traceID,
                kind = "control.seek.superseded",
                outcome = NodeOutcome.TERMINATED_BY_CLEANUP,
                details = mapOf("targetSeconds" to target.toString())
            )
            finishActiveOperation(PlaybackOperationState.TERMINATED_BY_CLEANUP)
            throw CorePlaybackError.SeekSuperseded(target)
        }
        val err = CorePlaybackError.SeekTimedOut(target)
        val progressAge = (System.currentTimeMillis() - lastProgressAtMs).toDouble()
        recordFailure(err, PlaybackNode.RENDERER_INPUT_COORDINATION, "control.seek.failed", progressAge)
        onStatusChange?.invoke(PlaybackStatus.Failed(err.message ?: "Seek timed out"))
        throw err
    }

    private suspend fun settlePausedSeekPosition(target: Double): Double {
        val requiredBeyond = RendererLeadBudget.outputLagFrames(diagnostics.videoReorderDepth)
        val deadline = System.currentTimeMillis() + 400L
        while (System.currentTimeMillis() < deadline) {
            if (prerollFramesBeyondTarget > requiredBeyond || videoDeliveryFinished) break
            delay(5L)
        }
        return prerollCoveringPts ?: target
    }

    private suspend fun completeSeekAtEnd(
        target: Double,
        subtitleSeekEpoch: Long,
        explicitEndIntent: Boolean = false
    ) {
        val endSeconds = if (diagnostics.durationSeconds > 0.0) {
            diagnostics.durationSeconds
        } else {
            synchronized(endStateLock) { endVideoPresentationEnd } ?: target
        }
        val deliveredEnd = synchronized(endStateLock) { endVideoPresentationEnd }
        val receipt = if (explicitEndIntent) {
            PlaybackEndReceipt.seekToEnd(endSeconds)
        } else {
            PlaybackEndReceipt.completion(
                reason = PlaybackEndReason.SEEK_TO_END,
                deliveredEndSeconds = deliveredEnd ?: target,
                declaredDurationSeconds = diagnostics.durationSeconds.takeIf { it > 0.0 }
            )
        }
        if (receipt != null) {
            timelineStartRate = 0.0f
            requestedTimelineStartSeconds = endSeconds
            synchronizerCurrentTimeSeconds = endSeconds
            hasStartedTimeline = true
            isPrerolling = false
            isResetting = false
            actualTimebaseRate = 0.0f
            diagnostics.currentSeconds = endSeconds
            synchronized(endStateLock) { endDidReportEnd = true }
            updateLifecycle(PlaybackLifecycle.ENDED)
            recordRendererState()
            onStatusChange?.invoke(PlaybackStatus.Ended(receipt))
            subtitleCoordinator.completeTimelineDiscontinuity(subtitleSeekEpoch, target)
            finishActiveOperation(PlaybackOperationState.COMPLETED)
        } else {
            reportTruncatedInputEnd(deliveredEnd, diagnostics.durationSeconds)
            subtitleCoordinator.completeTimelineDiscontinuity(subtitleSeekEpoch, target)
        }
    }

    fun restoreEndedPresentation(continuity: PlaybackEndedContinuity) {
        stopVideoDelivery()
        stopAudioDelivery()
        setTimelineStopped(PlaybackTimelineControlReason.RESTORE_ENDED_PRESENTATION)
        timelineStartRate = 0.0f
        requestedTimelineStartSeconds = continuity.logicalPositionSeconds
        synchronizerCurrentTimeSeconds = continuity.logicalPositionSeconds
        hasStartedTimeline = true
        synchronized(endStateLock) { endDidReportEnd = true }
        diagnostics.currentSeconds = continuity.logicalPositionSeconds
        updateLifecycle(PlaybackLifecycle.ENDED)
        recordRendererState()
    }

    suspend fun selectAudioTrack(streamIndex: Int) {
        val locator = sourceLocator ?: throw PlaybackControlError.NoActiveMediaSession
        if (availableAudioTracks.none { it.streamIndex == streamIndex }) {
            throw PlaybackControlError.InvalidAudioTrack(streamIndex)
        }
        if (streamIndex == selectedAudioStreamIndex) return
        val prevStream = selectedAudioStreamIndex
        val prevHadAudio = hasAudio
        val time = if (hasStartedTimeline || !requestedTimelineStartSeconds.isFinite()) {
            currentTimeSeconds()
        } else {
            requestedTimelineStartSeconds
        }
        val rateBefore = currentRate()
        stopAudioDelivery()
        audioProvider.cancel()
        audioRendererSink.flush()
        try {
            audioProvider.prepare(locator, time, streamIndex)
        } catch (t: Throwable) {
            runCatching { audioProvider.prepare(locator, time, prevStream) }
            hasAudio = prevHadAudio
            audioStreamEpoch += 1L
            if (hasRequestedVideoData && prevHadAudio) {
                startAudioDelivery()
            }
            recordAudioRendererState()
            debugStore.emit(
                mediaSessionID = traceID,
                kind = "control.audioTrack.failed",
                outcome = NodeOutcome.FAILED,
                details = mapOf("streamIndex" to streamIndex.toString(), "rollback" to "restored")
            )
            throw t
        }
        selectedAudioStreamIndex = streamIndex
        hasAudio = true
        diagnostics.audioRetired = false
        diagnostics.audioRetirementReason = null
        audioProvider.info?.let { info ->
            debugStore.recordAudioTrack(
                AudioTrackRecord(
                    mediaSessionID = traceID,
                    audioTrackID = "$traceID.audio.$streamIndex",
                    rawStreamIndex = streamIndex,
                    codecName = info.codecName,
                    sampleRate = info.sampleRate,
                    channelCount = info.channelCount,
                    selected = true
                )
            )
        }
        audioStreamEpoch += 1L
        if (hasRequestedVideoData) {
            if (rateBefore > 0.0f) {
                actualTimebaseRate = rateBefore
            }
            startAudioDelivery()
        }
        recordAudioRendererState()
        debugStore.emit(
            mediaSessionID = traceID,
            kind = "control.audioTrack.completed",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("streamIndex" to streamIndex.toString())
        )
    }

    suspend fun setStereoLayout(layout: VideoStereoLayout): Long {
        return setFormatOverrides(stereoLayout = layout, projection = desiredProjectionOverride, dynamicRange = desiredDynamicRangeOverride, flushOnAtomic = false)
    }

    suspend fun clearStereoLayoutOverride(): Long {
        return setFormatOverrides(stereoLayout = null, projection = desiredProjectionOverride, dynamicRange = desiredDynamicRangeOverride, flushOnAtomic = false)
    }

    suspend fun setProjectionOverride(projection: VideoProjectionOverride): Long {
        return setFormatOverrides(stereoLayout = desiredStereoOverride, projection = projection, dynamicRange = desiredDynamicRangeOverride, flushOnAtomic = false)
    }

    suspend fun clearProjectionOverride(): Long {
        return setFormatOverrides(stereoLayout = desiredStereoOverride, projection = null, dynamicRange = desiredDynamicRangeOverride, flushOnAtomic = false)
    }

    suspend fun setFormatOverrides(
        stereoLayout: VideoStereoLayout?,
        projection: VideoProjectionOverride?,
        dynamicRange: VideoDynamicRangeOverride? = null,
        flushOnAtomic: Boolean = (stereoLayout != null && projection != null)
    ): Long {
        if (isClosed) throw PlaybackControlError.MediaSessionClosed
        desiredStereoOverride = stereoLayout
        desiredProjectionOverride = projection
        desiredDynamicRangeOverride = dynamicRange
        effectiveStereoLayout = stereoLayout ?: VideoStereoLayout.MONO
        effectiveProjectionKind = projection?.wireProjectionKind ?: sourceProjectionKind
        debugStore.emit(
            mediaSessionID = traceID,
            kind = "control.stereo.started",
            outcome = NodeOutcome.SUCCEEDED
        )
        if (!hasDeliveredFirstSample) {
            return formatRevision
        }
        if (flushOnAtomic) {
            rendererSink.flush(removingDisplayedImage = false)
            flushCount += 1L
            streamEpoch += 1L
            recordRendererState()
        }
        val nextRev = synchronized(stateLock) {
            formatRevision += 1L
            val waiter = CompletableDeferred<Long>()
            pendingFormatOverrideTargetRevision = formatRevision
            pendingFormatOverrideWaiter = waiter
            formatRevision to waiter
        }
        val accepted = withTimeoutOrNull(2_000L) { nextRev.second.await() }
        if (accepted == null) {
            if (isClosed) throw PlaybackControlError.OpenTerminatedByCleanup
            return nextRev.first
        }
        return accepted
    }

    suspend fun suspendVideoSampleDelivery(flushingRenderer: Boolean = false) {
        cancelFirstVideoFrameDeadline()
        videoSampleDeliveryIsSuspended = true
        stopVideoDelivery()
        invalidateTimelineProgressRecovery()
        if (flushingRenderer) {
            rendererSink.flush(removingDisplayedImage = false)
            discardVideoFramesInFlight()
            flushCount += 1L
            recordRendererState()
        }
    }

    fun allowVideoSampleDeliveryRestart() {
        cancelFirstVideoFrameDeadline()
        videoSampleDeliveryIsSuspended = false
    }

    fun resumeVideoSampleDelivery() {
        if (!videoSampleDeliveryIsSuspended) return
        videoSampleDeliveryIsSuspended = false
        if (hasRequestedVideoData && !isClosed && !isResetting && !diagnostics.rendererFailedToDecode) {
            startVideoDelivery()
        }
    }

    suspend fun replaceVideoRendererGraph(): Long {
        if (isClosed || isClosing) throw PlaybackControlError.MediaSessionClosed
        suspendVideoSampleDelivery(flushingRenderer = false)
        val oldId = rendererGraphIdentity.get()
        departingRendererIdentity = oldId
        val newId = rendererGraphIdentity.incrementAndGet()
        graphRevision += 1L
        displayedFrameObservationCount = 0L
        recordRendererState()
        debugStore.emit(
            mediaSessionID = traceID,
            kind = "rendererGraph.replaced",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("graphRevision" to graphRevision.toString())
        )
        return newId
    }

    fun retireDepartingVideoRendererGraph() {
        if (departingRendererIdentity != null) {
            departingRendererIdentity = null
            debugStore.emit(
                mediaSessionID = traceID,
                kind = "rendererGraph.departingRetired",
                outcome = NodeOutcome.SUCCEEDED
            )
        }
    }

    fun takeDepartingVideoRenderer(): Long? {
        val current = departingRendererIdentity
        departingRendererIdentity = null
        return current
    }

    fun rendererGraphPlaybackObservation(): RendererGraphPlaybackObservation {
        return RendererGraphPlaybackObservation(
            graphRevision = graphRevision,
            acceptedInputCount = acceptedInputCount.get(),
            actualTimebaseRate = actualTimebaseRate,
            displayedFrameObservationCount = displayedFrameObservationCount
        )
    }

    fun recordRealityKitBinding(entityIdentity: String, active: Boolean) {
        synchronized(stateLock) {
            if (active && realityKitEntityIdentity != null && realityKitEntityIdentity != entityIdentity) {
                debugStore.recordStaleRejection()
                return
            }
            realityKitEntityIdentity = if (active) entityIdentity else null
        }
        debugStore.recordRealityKitBinding(
            RealityKitBindingRecord(
                mediaSessionID = traceID,
                bindingID = "$traceID.rk",
                graphID = "$traceID.rendererGraph",
                rendererIdentity = "renderer.${rendererGraphIdentity.get()}",
                entityIdentity = entityIdentity,
                active = active
            )
        )
    }

    fun recordPresentationBinding(realityViewIdentity: String, platform: String, attached: Boolean) {
        synchronized(stateLock) {
            if (attached && presentationViewIdentity != null && presentationViewIdentity != realityViewIdentity) {
                debugStore.recordStaleRejection()
                return
            }
            presentationViewIdentity = if (attached) realityViewIdentity else null
        }
        debugStore.recordPresentationBinding(
            PresentationBindingRecord(
                mediaSessionID = traceID,
                presentationBindingID = "$traceID.pres",
                realityViewIdentity = realityViewIdentity,
                entityAttached = attached,
                platform = platform,
                provenance = "test"
            )
        )
    }

    fun recordVideoPresentation(presentationTimeSeconds: Double, presentationEndSeconds: Double) {
        synchronized(endStateLock) {
            if (endMaxVideoPts == null || presentationTimeSeconds > endMaxVideoPts!!) {
                endMaxVideoPts = presentationTimeSeconds
            }
            val dur = diagnostics.durationSeconds
            if (!dur.isFinite() || dur <= 0.0 || presentationTimeSeconds < dur) {
                if (endMaxVideoPtsBeforeDuration == null || presentationTimeSeconds > endMaxVideoPtsBeforeDuration!!) {
                    endMaxVideoPtsBeforeDuration = presentationTimeSeconds
                }
            }
            if (endVideoPresentationEnd == null || presentationEndSeconds > endVideoPresentationEnd!!) {
                endVideoPresentationEnd = presentationEndSeconds
            }
        }
    }

    fun audioHasPrerolled(throughSeconds: Double, afterSeconds: Double): Boolean {
        return synchronized(endStateLock) {
            val end = endAudioPresentationEnd ?: return@synchronized false
            if (end >= throughSeconds) return@synchronized true
            endAudioProviderEnded && end > afterSeconds
        }
    }

    fun recordAudioDeliveryPresentationTime(ptsSeconds: Double): Pair<Boolean, Long> {
        synchronized(stateLock) {
            if (lastAudioDeliveryEpoch != audioStreamEpoch) {
                lastAudioDeliveryEpoch = audioStreamEpoch
                lastAudioDeliveryPts = Double.NEGATIVE_INFINITY
                audioDeliveryMonotonic = true
                audioDeliveryCount = 0L
            }
            audioDeliveryCount += 1L
            if (lastAudioDeliveryPts.isFinite() && ptsSeconds <= lastAudioDeliveryPts) {
                audioDeliveryMonotonic = false
            }
            lastAudioDeliveryPts = ptsSeconds
            return audioDeliveryMonotonic to audioDeliveryCount
        }
    }

    fun audioSampleFormatDetails(sample: AudioSamplePacket): Map<String, String> {
        return mapOf(
            "asbd.sampleRate" to sample.sampleRate.toDouble().toString(),
            "asbd.channelsPerFrame" to sample.channelCount.toString(),
            "asbd.bitsPerChannel" to sample.bitsPerChannel.toString(),
            "asbd.reserved" to "0",
            "magicCookieSize" to sample.magicCookieSize.toString(),
            "magicCookieHash" to sample.magicCookieHash,
            "duration.value" to (sample.durationSeconds * sample.sampleRate).toLong().toString(),
            "duration.timescale" to sample.sampleRate.toString()
        )
    }

    fun audioDeliveryObservation(
        sample: AudioSamplePacket,
        providerInfo: AudioSampleProviderInfo,
        timestampsMonotonic: Boolean,
        timestampObservationCount: Long
    ): AudioDeliveryObservation {
        return AudioDeliveryObservation(
            providerKind = providerInfo.providerKind,
            sourceCodecName = providerInfo.codecName,
            mediaSubtype = sample.formatID,
            formatID = sample.formatID,
            formatFlags = sample.formatFlags,
            sourceSampleRate = providerInfo.sampleRate,
            deliveredSampleRate = sample.sampleRate.toDouble(),
            sourceChannelCount = providerInfo.channelCount,
            deliveredChannelCount = sample.channelCount,
            bitsPerChannel = sample.bitsPerChannel,
            bytesPerFrame = sample.bytesPerFrame,
            framesPerPacket = sample.framesPerPacket,
            isFloatPCM = sample.isFloatPCM,
            isInterleaved = sample.isInterleaved,
            channelLayoutTag = null,
            presentationTimestampsMonotonic = timestampsMonotonic,
            timestampObservationCount = timestampObservationCount,
            trueHDDecoderInputPacketCount = sample.trueHDDecoderInputPacketCount,
            trueHDDecoderBatchCount = sample.trueHDDecoderBatchCount,
            trueHDAggregatedDecoderBatchCount = sample.trueHDAggregatedDecoderBatchCount,
            trueHDOutputSampleBufferCount = sample.trueHDOutputSampleBufferCount,
            trueHDLastDecoderBatchInputPacketCount = sample.trueHDLastDecoderBatchInputPacketCount
        )
    }

    fun beginRendererFlushRecovery(): Boolean {
        return synchronized(rendererFlushLock) {
            if (rendererFlushPending) false
            else {
                rendererFlushPending = true
                true
            }
        }
    }

    fun clearRendererFlushRecovery() {
        synchronized(rendererFlushLock) { rendererFlushPending = false }
    }

    fun publishRendererFailure(fact: RendererFailureFact) {
        if (fact.rendererKind == RendererFailureKind.VIDEO && fact.requiresFlushToResumeDecoding == true) {
            if (isClosed || isResetting || !beginRendererFlushRecovery()) return
            stopVideoDelivery()
            stopAudioDelivery()
            setTimelineStopped(PlaybackTimelineControlReason.RENDERER_FAILURE)
            cancelFirstVideoFrameDeadline()
            debugStore.emit(
                mediaSessionID = traceID,
                kind = "videoRenderer.flushRequired",
                outcome = NodeOutcome.SUCCEEDED,
                details = mapOf("error" to fact.message)
            )
            return
        }
        if (fact.rendererKind == RendererFailureKind.AUDIO) {
            val audioAvailable = hasAudio || audioProvider !is NoAudioSampleProviderPort
            if (!audioAvailable || !claimRendererFailure()) return
            rendererFailureMonitor?.stop()
            closeEndState()
            setTimelineStopped(PlaybackTimelineControlReason.RENDERER_FAILURE)
            stopAudioDelivery()
            stopVideoDelivery()
            val audioCause = RendererFailureClassifier.activeFailureCause(fact)
            if (activeFailureContext == null) {
                activeFailureContext = PlaybackCoreActiveFailureContext.Decoder(audioCause)
            }
            debugStore.recordFailure(
                PlaybackFailureRecord(
                    mediaSessionID = traceID,
                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                    stage = "audioRenderer.failed",
                    errorType = fact.errorType,
                    message = fact.message,
                    recoverability = "notRecoverableWithinMediaSession",
                    rendererKind = fact.rendererKind.rawValue,
                    requiresFlushToResumeDecoding = fact.requiresFlushToResumeDecoding
                )
            )
            updateLifecycle(PlaybackLifecycle.FAILED)
            onStatusChange?.invoke(PlaybackStatus.Failed(fact.message))
            return
        }
        if (!claimRendererFailure()) return
        rendererFailureMonitor?.stop()
        closeEndState()
        setTimelineStopped(PlaybackTimelineControlReason.RENDERER_FAILURE)
        stopVideoDelivery()
        stopAudioDelivery()
        provider.cancel()
        audioProvider.cancel()
        videoRendererStatus = "failed"
        videoRendererError = fact.message
        diagnostics.rendererFailedToDecode = true
        diagnostics.rendererStatus = "failed"
        diagnostics.rendererError = fact.message
        val cause = RendererFailureClassifier.activeFailureCause(fact)
        if (activeFailureContext == null) {
            activeFailureContext = PlaybackCoreActiveFailureContext.Decoder(cause)
        }
        val stage = PlaybackArtifactEventName.renderer(fact.rendererKind, warning = false).rawValue
        debugStore.recordFailure(
            PlaybackFailureRecord(
                mediaSessionID = traceID,
                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                stage = stage,
                errorType = fact.errorType,
                message = fact.message,
                recoverability = "notRecoverableWithinMediaSession",
                rendererKind = fact.rendererKind.rawValue,
                requiresFlushToResumeDecoding = fact.requiresFlushToResumeDecoding
            )
        )
        updateLifecycle(PlaybackLifecycle.FAILED)
        debugStore.emit(
            mediaSessionID = traceID,
            node = PlaybackNode.RENDERER_INPUT_COORDINATION,
            kind = stage,
            outcome = NodeOutcome.FAILED,
            details = mapOf(
                "error" to fact.message,
                "activeFailureCause" to cause.rawValue
            )
        )
        finishActiveOperation(PlaybackOperationState.FAILED, fact.message)
        onStatusChange?.invoke(PlaybackStatus.Failed(fact.message))
    }

    fun observeDisplayStallStatus(hostSeconds: Double) {
        val displayed = displayedFrameObservationCount
        val dropped = videoRendererDroppedCountObservation?.invoke() ?: diagnostics.rendererDroppedFrameCount
        val accepted = diagnostics.enqueuedSampleCount
        if (timelineStartRate <= 0.0f ||
            mediaKind != PlaybackMediaKind.VIDEO ||
            activeOperation?.kind == PlaybackOperationKind.SEEK ||
            dropped == null ||
            displayStallWindowStartHostSeconds == null ||
            displayed != displayStallWindowDisplayedCount
        ) {
            resetDisplayStallWindow(displayed, dropped, accepted, hostSeconds)
            return
        }
        val start = displayStallWindowStartHostSeconds ?: hostSeconds
        val baseDropped = displayStallWindowDroppedCount ?: dropped
        if (!isPrerolling &&
            actualTimebaseRate > 0.0f &&
            hostSeconds - start >= DISPLAY_STALL_WINDOW_SECONDS &&
            dropped - baseDropped >= DISPLAY_STALL_DROPPED_THRESHOLD
        ) {
            resetDisplayStallWindow(displayed, dropped, accepted, hostSeconds)
            beginDisplayStallRecovery()
            return
        }
        val baseAccepted = displayStallWindowAcceptedCount
        if ((actualTimebaseRate > 0.0f || isPrerolling) &&
            hostSeconds - start >= DECODER_WEDGE_WINDOW_SECONDS &&
            dropped - baseDropped <= 2 &&
            accepted - baseAccepted >= DECODER_WEDGE_ACCEPTED_THRESHOLD
        ) {
            resetDisplayStallWindow(displayed, dropped, accepted, hostSeconds)
            launchWedgeRecovery(hostSeconds)
        }
    }

    fun resetDisplayStallWindow(displayed: Long, dropped: Int?, accepted: Int, hostSeconds: Double) {
        displayStallWindowStartHostSeconds = hostSeconds
        displayStallWindowDisplayedCount = displayed
        displayStallWindowDroppedCount = dropped
        displayStallWindowAcceptedCount = accepted
    }

    fun launchWedgeRecovery(hostSeconds: Double) {
        val exhausted = synchronized(wedgeRecoveryLock) {
            if (isClosed || wedgeRecoveryRequested) return
            if (wedgeRecoveryAttempts >= DECODER_WEDGE_MAX_ATTEMPTS) {
                true
            } else {
                if (hostSeconds - lastWedgeRecoveryHostSeconds < DECODER_WEDGE_COOLDOWN_SECONDS) return
                wedgeRecoveryRequested = true
                wedgeRecoveryAttempts += 1
                lastWedgeRecoveryHostSeconds = hostSeconds
                false
            }
        }
        if (exhausted) {
            val err = CorePlaybackError.VideoDecoderStalled(wedgeRecoveryAttempts)
            recordFailure(err, PlaybackNode.RENDERER_INPUT_COORDINATION, "videoRenderer.decoderStallUnrecovered")
            onStatusChange?.invoke(PlaybackStatus.Failed(err.message ?: "Video decoder stalled"))
            return
        }
        debugStore.emit(
            mediaSessionID = traceID,
            node = PlaybackNode.RENDERER_INPUT_COORDINATION,
            kind = "timeline.decoderStallRecovery.started",
            outcome = NodeOutcome.SUCCEEDED
        )
        scope.launch { recoverWedgedDecoder() }
    }

    suspend fun recoverWedgedDecoder() {
        try {
            val anchor = currentTimeSeconds()
            seek(anchor, startsPaused = false, removingDisplayedImage = false)
        } finally {
            synchronized(wedgeRecoveryLock) { wedgeRecoveryRequested = false }
        }
    }

    fun invalidateTimelineProgressRecovery() {
        val cleared: PlaybackDeliveryContinuityObservation? = synchronized(timelineProgressRecoveryLock) {
            timelineProgressRecovery.invalidate()
            deliveryContinuity.invalidate()
        }
        if (cleared != null) {
            debugStore.recordDeliveryContinuity(cleared)
            onDeliveryContinuityChange?.invoke(cleared)
            debugStore.emit(
                mediaSessionID = traceID,
                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                kind = "deliveryContinuity.${cleared.phase.rawValue}",
                outcome = NodeOutcome.SUCCEEDED
            )
        }
    }

    fun discardVideoFramesInFlight() {
        synchronized(framesInFlightLock) { videoFramesInFlight.removeAll() }
    }

    fun close() {
        val startClose = synchronized(closeLock) {
            if (isClosing || isClosed) false
            else {
                isClosing = true
                true
            }
        }
        if (!startClose) return
        scope.launch { performClose() }
    }

    suspend fun closeAndWait() {
        close()
        closeCompletedDeferred.await()
    }

    private suspend fun performClose() {
        subtitleBeatJob?.cancel()
        subtitleBeatJob = null
        startGateWatchdogJob?.cancel()
        startGateWatchdogJob = null
        cancelFirstVideoFrameDeadline()
        rendererFailureMonitor?.stop()
        hush()
        if (activeOperation != null) {
            finishActiveOperation(PlaybackOperationState.TERMINATED_BY_CLEANUP)
        }
        beginOperation(PlaybackOperationKind.CLOSE)
        debugStore.emit(
            mediaSessionID = traceID,
            node = PlaybackNode.RENDERER_INPUT_COORDINATION,
            kind = "session.cleanup",
            outcome = NodeOutcome.TERMINATED_BY_CLEANUP
        )
        closeEndState()
        stopVideoDelivery()
        stopAudioDelivery()
        audioSpectrumAnalyzer.reset()
        audioSpectrumBuffer.reset()
        isClosed = true
        pendingFormatOverrideWaiter?.cancel(CancellationException("Session closed"))
        provider.cancel()
        debugStore.recordCleanupStep(PlaybackCleanupStep.VIDEO_PROVIDER_CANCELLED)
        audioProvider.cancel()
        debugStore.recordCleanupStep(PlaybackCleanupStep.AUDIO_PROVIDER_CANCELLED)
        subtitleCoordinator.closeAndWait()
        audioRendererSink.flush()
        debugStore.recordCleanupStep(PlaybackCleanupStep.AUDIO_RENDERER_FLUSHED)
        rendererSink.flush(removingDisplayedImage = true)
        discardVideoFramesInFlight()
        flushCount += 1L
        debugStore.recordCleanupStep(PlaybackCleanupStep.VIDEO_RENDERER_FLUSHED)
        recordRendererState()
        finishActiveOperation(PlaybackOperationState.COMPLETED)
        debugStore.recordSession(null)
        closeCompletedDeferred.complete(Unit)
        scope.cancel()
    }

    private fun startVideoDelivery() {
        if (mediaKind != PlaybackMediaKind.VIDEO || videoSampleDeliveryIsSuspended) return
        videoDeliveryFinished = false
        videoDeliveryStartHostMs = System.currentTimeMillis()
        val gen = videoDeliveryGeneration.incrementAndGet()
        videoDeliveryJob?.cancel()
        videoDeliveryJob = scope.launch { deliverVideoSamples(gen) }
    }

    private fun stopVideoDelivery() {
        videoDeliveryGeneration.incrementAndGet()
        videoDeliveryJob?.cancel()
        videoDeliveryJob = null
    }

    private fun startAudioDelivery() {
        if (!hasAudio) return
        audioDeliveryJob?.cancel()
        audioDeliveryJob = scope.launch { deliverAudioSamples() }
    }

    private fun stopAudioDelivery() {
        audioDeliveryJob?.cancel()
        audioDeliveryJob = null
    }

    private fun startSubtitleBeat() {
        subtitleBeatJob?.cancel()
        subtitleBeatJob = scope.launch {
            while (currentCoroutineContext().isActive && !isClosed) {
                delay(SubtitleOutcomeStateMachine.EVALUATION_BEAT_MS)
                subtitleCoordinator.publishSubtitleCues(currentTimeSeconds())
            }
        }
    }

    private fun armFirstVideoFrameDeadline() {
        firstFrameDeadlineJob?.cancel()
        firstFrameDeadlineJob = scope.launch {
            delay(firstVideoFrameDeadlineMs)
            if (isClosed || timelineStartRate <= 0.0f) return@launch
            val displayed = firstVideoFrameObservation?.invoke() ?: (displayedFrameObservationCount > 0L)
            if (displayed) return@launch
            val err = CorePlaybackError.FirstVideoFrameTimedOut(
                seconds = firstVideoFrameDeadlineMs / 1000.0,
                rendererError = videoRendererError
            )
            recordFailure(err, PlaybackNode.RENDERER_INPUT_COORDINATION, "videoRenderer.firstFrameTimedOut")
            onStatusChange?.invoke(PlaybackStatus.Failed(err.message ?: "First video frame timed out"))
        }
    }

    private fun cancelFirstVideoFrameDeadline() {
        firstFrameDeadlineJob?.cancel()
        firstFrameDeadlineJob = null
    }

    private fun armStartGateWatchdog() {
        startGateWatchdogJob?.cancel()
        startGateWatchdogJob = scope.launch {
            delay(startStallLimitMs)
            if (isClosed || videoDeliveryFinished || hasStartedTimeline) return@launch
            if (readinessState == PlaybackReadinessState.LOADING) {
                readinessState = PlaybackReadinessState.STALLED
                debugStore.recordReadinessState(readinessState)
                recordFailureVideoContinues(
                    CorePlaybackError.SourceStalled(requestedTimelineStartSeconds.takeIf { it.isFinite() } ?: 0.0),
                    PlaybackNode.RENDERER_INPUT_COORDINATION,
                    "startGate.failed.videoContinues",
                    "startGateStalled"
                )
            }
        }
    }

    private fun beginDisplayStallRecovery() {
        isPrerolling = true
        setTimelineStopped(PlaybackTimelineControlReason.DISPLAY_STALL_RECOVERY)
        val obs = deliveryContinuity.observeDeliveryLag(
            frozenMediaTime = MediaTime.fromSeconds(currentTimeSeconds()),
            mediaState = PlaybackDeliveryContinuityMediaState(
                requiredLanes = setOf(PlaybackDeliveryLane.VIDEO),
                providerEndedLanes = emptySet(),
                presentationEndByLane = mapOf(
                    PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(
                        synchronized(endStateLock) { endVideoPresentationEnd } ?: currentTimeSeconds()
                    )
                )
            ),
            rateApplicationGeneration = 1L,
            videoStreamEpoch = streamEpoch,
            audioStreamEpoch = audioStreamEpoch,
            requestedRate = timelineStartRate,
            detectionSource = PlaybackDeliveryContinuityDetectionSource.DISPLAY_STALL
        )
        if (obs != null) {
            debugStore.recordDeliveryContinuity(obs)
            onDeliveryContinuityChange?.invoke(obs)
        }
        scope.launch {
            while (isActive && !isClosed && isPrerolling) {
                if (videoPrerollDisplayIsReady()) {
                    isPrerolling = false
                    actualTimebaseRate = timelineStartRate
                    recordRendererState()
                    break
                }
                delay(15L)
            }
        }
    }

    private suspend fun deliverVideoSamples(generation: Long) {
        var sampleOrdinal = 0L
        try {
            while (currentCoroutineContext().isActive && !isClosed && videoDeliveryGeneration.get() == generation) {
                val event = provider.nextEvent()
                if (videoDeliveryGeneration.get() != generation || isClosed) return
                when (event) {
                    VideoSampleProviderEvent.FormatChanged -> {
                        formatRevision += 1L
                        rendererSink.flush(removingDisplayedImage = false)
                        flushCount += 1L
                        debugStore.recordMediaEvent(
                            MediaEventRecord(
                                eventID = "$traceID.event.${sourceEventSequence.incrementAndGet()}",
                                mediaSessionID = traceID,
                                videoTrackID = "$traceID.video.0",
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                kind = MediaEventKind.FORMAT_CHANGED,
                                providerProvenance = provider.info.providerKind
                            )
                        )
                        recordRendererState()
                    }
                    VideoSampleProviderEvent.Flush -> {
                        streamEpoch += 1L
                        rendererSink.flush(removingDisplayedImage = false)
                        flushCount += 1L
                        debugStore.recordMediaEvent(
                            MediaEventRecord(
                                eventID = "$traceID.event.${sourceEventSequence.incrementAndGet()}",
                                mediaSessionID = traceID,
                                videoTrackID = "$traceID.video.0",
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                kind = MediaEventKind.FLUSH,
                                providerProvenance = provider.info.providerKind
                            )
                        )
                        recordRendererState()
                    }
                    VideoSampleProviderEvent.End -> {
                        videoDeliveryFinished = true
                        synchronized(endStateLock) { endVideoProviderEnded = true }
                        debugStore.recordMediaEvent(
                            MediaEventRecord(
                                eventID = "$traceID.event.${sourceEventSequence.incrementAndGet()}",
                                mediaSessionID = traceID,
                                videoTrackID = "$traceID.video.0",
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                kind = MediaEventKind.END,
                                providerProvenance = provider.info.providerKind
                            )
                        )
                        evaluateEndIfReady()
                        return
                    }
                    is VideoSampleProviderEvent.Sample -> {
                        if (event.isMarkerOnly || event.packet.sampleCount <= 0) continue
                        sampleOrdinal += 1L
                        val target = requestedTimelineStartSeconds.takeIf { it.isFinite() } ?: 0.0
                        val pts = event.packet.presentationTimeSeconds
                        val dts = event.packet.decodeTimeSeconds ?: pts
                        val dur = event.packet.durationSeconds
                        val ptsEnd = pts + dur
                        var packet = event.packet
                        if (desiredStereoOverride != null || desiredProjectionOverride != null || desiredDynamicRangeOverride != null) {
                            packet = runCatching {
                                formatRewriter.rewrite(
                                    packet,
                                    stereoLayout = desiredStereoOverride,
                                    projection = desiredProjectionOverride,
                                    dynamicRange = desiredDynamicRangeOverride
                                )
                            }.getOrDefault(packet)
                        }
                        if (requestedTimelineStartSeconds.isFinite() && pts < target && ptsEnd < target) {
                            val updatedAttachments = if (packet.perSampleAttachments.isEmpty()) {
                                listOf(mapOf("DoNotDisplay" to "true"))
                            } else {
                                packet.perSampleAttachments.mapIndexed { idx, map ->
                                    if (idx == 0) map + ("DoNotDisplay" to "true") else map
                                }
                            }
                            packet = packet.copy(perSampleAttachments = updatedAttachments)
                        }
                        if (sampleOrdinal <= 64L) {
                            debugStore.emitIfObserved(
                                mediaSessionID = traceID,
                                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                kind = "playbackDelivery.stage.video.boundedLead.enter"
                            ) { mapOf("sampleOrdinal" to sampleOrdinal.toString()) }
                        }
                        while (currentCoroutineContext().isActive && !isClosed && videoDeliveryGeneration.get() == generation) {
                            val inFlight = synchronized(framesInFlightLock) {
                                videoFramesInFlight.count(currentTimeSeconds())
                            }
                            if (inFlight < videoLeadFrames) break
                            delay(5L)
                        }
                        if (sampleOrdinal <= 64L) {
                            debugStore.emitIfObserved(
                                mediaSessionID = traceID,
                                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                kind = "playbackDelivery.stage.video.boundedLead.returned"
                            ) { mapOf("sampleOrdinal" to sampleOrdinal.toString()) }
                        }
                        while (currentCoroutineContext().isActive && !isClosed && videoDeliveryGeneration.get() == generation) {
                            val ready = videoRendererReadyObservation?.invoke() ?: true
                            if (ready) break
                            synchronized(stateLock) { pendingVideoSample = packet }
                            delay(5L)
                        }
                        synchronized(stateLock) { pendingVideoSample = null }
                        if (videoDeliveryGeneration.get() != generation || isClosed) return

                        if (sampleOrdinal <= 64L) {
                            debugStore.emitIfObserved(
                                mediaSessionID = traceID,
                                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                kind = "playbackDelivery.stage.video.enqueueImmediately.enter"
                            ) { mapOf("sampleOrdinal" to sampleOrdinal.toString()) }
                        }
                        val outcome = rendererSink.enqueueImmediately(packet)
                        if (sampleOrdinal <= 64L) {
                            debugStore.emitIfObserved(
                                mediaSessionID = traceID,
                                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                kind = "playbackDelivery.stage.video.enqueueImmediately.returned"
                            ) { mapOf("sampleOrdinal" to sampleOrdinal.toString()) }
                            debugStore.emitIfObserved(
                                mediaSessionID = traceID,
                                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                kind = "playbackDelivery.stage.video.enqueueImmediately.outcome"
                            ) { mapOf("sampleOrdinal" to sampleOrdinal.toString()) }
                        }
                        when (outcome) {
                            RendererEnqueueOutcome.CancelledByFlush -> continue
                            is RendererEnqueueOutcome.RequiresFlush -> {
                                publishRendererFailure(
                                    RendererFailureFact(
                                        rendererKind = RendererFailureKind.VIDEO,
                                        errorType = "RequiresFlush",
                                        message = outcome.message,
                                        requiresFlushToResumeDecoding = true
                                    )
                                )
                                return
                            }
                            is RendererEnqueueOutcome.AcceptedWithWarnings -> {
                                videoRendererStatus = "readyWithDecodeFailures"
                                videoRendererError = outcome.warnings.firstOrNull()
                                diagnostics.rendererStatus = videoRendererStatus
                                diagnostics.rendererError = videoRendererError ?: "none"
                            }
                            RendererEnqueueOutcome.Accepted -> {
                                videoRendererStatus = "rendering"
                                diagnostics.rendererStatus = videoRendererStatus
                            }
                        }

                        hasDeliveredFirstSample = true
                        val eventId = "$traceID.event.${sourceEventSequence.incrementAndGet()}"
                        val fmt = packet.format
                        val signaling = VideoFormatSignalingSummary(
                            provenance = "CMFormatDescription.sampleDescription",
                            colorPrimaries = fmt?.colorPrimaries?.let { ObservedStringFact.known(it) }
                                ?: ObservedStringFact.unavailable(FactUnavailability.NONE),
                            transferFunction = fmt?.transferFunction?.let { ObservedStringFact.known(it) }
                                ?: ObservedStringFact.unavailable(FactUnavailability.NONE),
                            yCbCrMatrix = fmt?.yCbCrMatrix?.let { ObservedStringFact.known(it) }
                                ?: ObservedStringFact.unavailable(FactUnavailability.NONE),
                            range = fmt?.fullRangeVideo?.let { ObservedStringFact.known(if (it) "full" else "video") }
                                ?: ObservedStringFact.unavailable(FactUnavailability.UNKNOWN),
                            projectionKind = fmt?.projectionKind?.let { ObservedStringFact.known(it) }
                                ?: ObservedStringFact.unavailable(FactUnavailability.NONE),
                            viewPackingKind = fmt?.viewPackingKind?.let { ObservedStringFact.known(it) }
                                ?: ObservedStringFact.unavailable(FactUnavailability.NONE),
                            hasLeftStereoEyeView = fmt?.hasLeftStereoEyeView?.let { ObservedBooleanFact.known(it) }
                                ?: ObservedBooleanFact.unavailable(FactUnavailability.NONE),
                            hasRightStereoEyeView = fmt?.hasRightStereoEyeView?.let { ObservedBooleanFact.known(it) }
                                ?: ObservedBooleanFact.unavailable(FactUnavailability.NONE)
                        )
                        debugStore.recordMediaEvent(
                            MediaEventRecord(
                                eventID = eventId,
                                mediaSessionID = traceID,
                                videoTrackID = "$traceID.video.0",
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                kind = MediaEventKind.SAMPLE,
                                providerProvenance = provider.info.providerKind
                            )
                        )
                        debugStore.recordVideoSample(
                            VideoSampleRecord(
                                mediaSessionID = traceID,
                                videoTrackID = "$traceID.video.0",
                                sourceEventID = eventId,
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                inputKind = RendererInputKind.COMPRESSED,
                                presentationTimeSeconds = pts,
                                decodeTimeSeconds = event.packet.decodeTimeSeconds,
                                durationSeconds = dur,
                                mediaSubtype = fmt?.codecSubtype ?: "avc1",
                                dimensions = fmt?.let { "${it.width}x${it.height}" } ?: "unknown",
                                sampleCount = packet.sampleCount,
                                formatSignaling = signaling,
                                payloadOwnershipState = "retainedSamplePacket"
                            )
                        )
                        val timelineConfiguredBefore = true
                        diagnostics.timelineConfiguredBeforeFirstEnqueue = timelineConfiguredBefore
                        diagnostics.enqueuedSampleCount += 1
                        recordVideoPresentation(pts, ptsEnd)
                        synchronized(framesInFlightLock) { videoFramesInFlight.record(ptsEnd) }
                        if (pausedSeekAwaitsCoverage) {
                            recordPausedSeekCoverageCandidate(pts, target)
                        }
                        val accepted = acceptedInputCount.incrementAndGet()
                        debugStore.recordRendererInput(
                            RendererInputRecord(
                                mediaSessionID = traceID,
                                sourceEventID = eventId,
                                videoTrackID = "$traceID.video.0",
                                streamEpoch = streamEpoch,
                                formatRevision = formatRevision,
                                graphRevision = graphRevision,
                                inputKind = RendererInputKind.COMPRESSED,
                                timelineConfiguredBeforeFirstEnqueue = timelineConfiguredBefore,
                                action = "enqueue",
                                outcome = RendererInputOutcome.ACCEPTED,
                                formatSignaling = signaling
                            )
                        )
                        if (accepted == 1L) {
                            rendererSink.observeRenderingEventsAfterFinishedEnqueuing { fact ->
                                publishRendererFailure(fact)
                            }
                            emitSwitchSample(PlaybackSwitchSampleTrigger.FIRST_INPUT_ACCEPTED, accepted)
                        } else if (accepted % 30L == 0L) {
                            emitSwitchSample(PlaybackSwitchSampleTrigger.INPUT_ACCEPTED, accepted)
                        }
                        onAcceptedVideoFormatRevisionChange?.invoke(formatRevision)
                        val waiterToComplete = synchronized(stateLock) {
                            if (pendingFormatOverrideWaiter != null && formatRevision >= pendingFormatOverrideTargetRevision) {
                                val w = pendingFormatOverrideWaiter
                                pendingFormatOverrideWaiter = null
                                w to formatRevision
                            } else {
                                null
                            }
                        }
                        waiterToComplete?.first?.complete(waiterToComplete.second)

                        if (!decoderBootstrapComplete) {
                            decoderBootstrapTargetSeconds = target
                            decoderBootstrapLastDtsSeconds = dts
                            decoderBootstrapImmediateCount += 1L
                            if (dts >= target) {
                                decoderBootstrapComplete = true
                            }
                            debugStore.recordDecoderBootstrap(
                                DecoderBootstrapRecord(
                                    mediaSessionID = traceID,
                                    streamEpoch = streamEpoch,
                                    targetDecodeTimeSeconds = target,
                                    lastDecodeTimeSeconds = dts,
                                    immediateEnqueueCount = decoderBootstrapImmediateCount,
                                    targetRate = timelineStartRate,
                                    complete = decoderBootstrapComplete
                                )
                            )
                        }
                        if (decoderBootstrapComplete && !hasStartedTimeline) {
                            val canStartAudio = !hasAudio || synchronized(endStateLock) { endAudioPresentationEnd != null }
                            if (timelineStartRate == 0.0f) {
                                isPrerolling = true
                                synchronizerCurrentTimeSeconds = prerollCoveringPts ?: target
                                actualTimebaseRate = 0.0f
                                hasStartedTimeline = true
                                debugStore.emit(
                                    mediaSessionID = traceID,
                                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                    kind = "timeline.targetApplied",
                                    outcome = NodeOutcome.SUCCEEDED,
                                    details = mapOf("rate" to "0.0", "time" to synchronizerCurrentTimeSeconds.toString())
                                )
                                recordTimelineControlState()
                            } else if (canStartAudio && videoPrerollDisplayIsReady()) {
                                val startPos = target
                                synchronizerCurrentTimeSeconds = startPos
                                hasStartedTimeline = true
                                isPrerolling = false
                                actualTimebaseRate = timelineStartRate
                                readinessState = PlaybackReadinessState.PLAYABLE
                                debugStore.recordReadinessState(readinessState)
                                updateLifecycle(PlaybackLifecycle.PLAYING)
                                debugStore.emit(
                                    mediaSessionID = traceID,
                                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                    kind = "timeline.targetApplied",
                                    outcome = NodeOutcome.SUCCEEDED,
                                    details = mapOf("rate" to timelineStartRate.toString(), "time" to startPos.toString())
                                )
                                debugStore.emit(
                                    mediaSessionID = traceID,
                                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                                    kind = "audioRenderer.rateActivated",
                                    outcome = NodeOutcome.SUCCEEDED,
                                    details = mapOf(
                                        "reason" to "decoderBootstrap",
                                        "rate" to timelineStartRate.toString(),
                                        "timeSeconds" to startPos.toString(),
                                        "application" to "setRateAtHostTime",
                                        "immediateActualRate" to actualTimebaseRate.toString(),
                                        "immediateCurrentTimeSeconds" to startPos.toString()
                                    )
                                )
                                onStatusChange?.invoke(PlaybackStatus.Playing)
                                recordTimelineControlState()
                            } else {
                                isPrerolling = true
                            }
                        }
                        diagnostics.currentSeconds = reportedPositionSeconds(synchronizerCurrentTimeSeconds)
                        onDiagnosticsChange?.invoke(diagnostics)
                        recordRendererState()
                        observeDisplayStallStatus(System.nanoTime() / 1e9)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!isClosed) {
                recordFailure(t, PlaybackNode.VIDEO_SAMPLE_STREAM, "videoProvider.readFailed")
                onStatusChange?.invoke(PlaybackStatus.Failed(t.message ?: "Video read failed"))
            }
        }
    }

    private suspend fun deliverAudioSamples() {
        try {
            var firstSample = true
            while (currentCoroutineContext().isActive && !isClosed) {
                val sample = audioProvider.copyNextSample()
                if (sample == null) {
                    synchronized(endStateLock) { endAudioProviderEnded = true }
                    evaluateEndIfReady()
                    return
                }
                audioRendererSink.enqueueImmediately(sample)
                val enqCount = audioEnqueuedCount.incrementAndGet()
                val totalFrames = audioEnqueuedFrameCount.addAndGet(sample.sampleCount.toLong())
                val endSec = sample.presentationTimeSeconds + sample.durationSeconds
                synchronized(endStateLock) {
                    if (endAudioPresentationEnd == null || endSec > endAudioPresentationEnd!!) {
                        endAudioPresentationEnd = endSec
                    }
                }
                val (mono, obsCount) = recordAudioDeliveryPresentationTime(sample.presentationTimeSeconds)
                val aInfo = audioProvider.info ?: AudioSampleProviderInfo()
                debugStore.recordAudioSample(
                    AudioSampleRecord(
                        mediaSessionID = traceID,
                        audioTrackID = "$traceID.audio.${aInfo.streamIndex}",
                        streamEpoch = audioStreamEpoch,
                        rawStreamIndex = aInfo.streamIndex,
                        presentationTimeSeconds = sample.presentationTimeSeconds,
                        durationSeconds = sample.durationSeconds,
                        sampleRate = sample.sampleRate,
                        channelCount = sample.channelCount,
                        sampleCount = sample.sampleCount,
                        payloadOwnershipState = "retainedSamplePacket",
                        deliveryObservation = audioDeliveryObservation(sample, aInfo, mono, obsCount)
                    )
                )
                recordAudioRendererState(enqCount, totalFrames)
                if (firstSample) {
                    firstSample = false
                    debugStore.emit(
                        mediaSessionID = traceID,
                        node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                        kind = "audioRenderer.prerollCompleted",
                        outcome = NodeOutcome.SUCCEEDED
                    )
                }
                if (mediaKind == PlaybackMediaKind.VIDEO &&
                    decoderBootstrapComplete &&
                    !hasStartedTimeline &&
                    timelineStartRate > 0.0f &&
                    videoPrerollDisplayIsReady()
                ) {
                    val startPos = requestedTimelineStartSeconds.takeIf { it.isFinite() } ?: 0.0
                    synchronizerCurrentTimeSeconds = startPos
                    hasStartedTimeline = true
                    isPrerolling = false
                    actualTimebaseRate = timelineStartRate
                    readinessState = PlaybackReadinessState.PLAYABLE
                    debugStore.recordReadinessState(readinessState)
                    updateLifecycle(PlaybackLifecycle.PLAYING)
                    debugStore.emit(
                        mediaSessionID = traceID,
                        node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                        kind = "audioRenderer.rateActivated",
                        outcome = NodeOutcome.SUCCEEDED,
                        details = mapOf(
                            "reason" to "decoderBootstrap",
                            "rate" to timelineStartRate.toString(),
                            "timeSeconds" to startPos.toString(),
                            "application" to "setRateAtHostTime",
                            "immediateActualRate" to actualTimebaseRate.toString(),
                            "immediateCurrentTimeSeconds" to startPos.toString()
                        )
                    )
                    onStatusChange?.invoke(PlaybackStatus.Playing)
                    recordRendererState()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!isClosed) {
                recordFailure(t, PlaybackNode.PROVIDER_OPEN, "audioProvider.readFailed")
                onStatusChange?.invoke(PlaybackStatus.Failed(t.message ?: "Audio read failed"))
            }
        }
    }

    private fun evaluateEndIfReady() {
        val claim = synchronized(endStateLock) {
            if (endIsClosed || endDidReportEnd) return@synchronized PlaybackEndClaim.Pending
            if (mediaKind == PlaybackMediaKind.VIDEO && !endVideoProviderEnded) return@synchronized PlaybackEndClaim.Pending
            if (endRequiresAudio && !endAudioProviderEnded) return@synchronized PlaybackEndClaim.Pending
            val deliveredEnd = when {
                mediaKind == PlaybackMediaKind.AUDIO_ONLY -> endAudioPresentationEnd
                endRequiresAudio -> listOfNotNull(endVideoPresentationEnd, endAudioPresentationEnd).maxOrNull()
                else -> endVideoPresentationEnd
            }
            val dur = diagnostics.durationSeconds.takeIf { it.isFinite() && it > 0.0 }
            val receipt = PlaybackEndReceipt.completion(
                reason = PlaybackEndReason.NATURAL_COMPLETION,
                deliveredEndSeconds = deliveredEnd,
                declaredDurationSeconds = dur
            )
            if (receipt != null) {
                endDidReportEnd = true
                PlaybackEndClaim.Completed(receipt)
            } else {
                endDidReportEnd = true
                PlaybackEndClaim.Truncated(deliveredEnd, dur ?: 0.0)
            }
        }
        when (claim) {
            PlaybackEndClaim.Pending -> {}
            is PlaybackEndClaim.Completed -> {
                if (activeOperation?.kind != PlaybackOperationKind.SEEK) {
                    setTimelineStopped(PlaybackTimelineControlReason.PLAYBACK_ENDED)
                    updateLifecycle(PlaybackLifecycle.ENDED)
                    debugStore.emit(
                        mediaSessionID = traceID,
                        node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                        kind = "timeline.ended",
                        outcome = NodeOutcome.SUCCEEDED
                    )
                    onStatusChange?.invoke(PlaybackStatus.Ended(claim.receipt))
                }
            }
            is PlaybackEndClaim.Truncated -> {
                if (activeOperation?.kind != PlaybackOperationKind.SEEK) {
                    reportTruncatedInputEnd(claim.deliveredEndSeconds, claim.declaredDurationSeconds)
                }
            }
        }
    }

    private fun reportTruncatedInputEnd(deliveredEndSeconds: Double?, declaredDurationSeconds: Double) {
        val err = CorePlaybackError.MediaInputTruncated(deliveredEndSeconds, declaredDurationSeconds)
        setTimelineStopped(PlaybackTimelineControlReason.INPUT_TRUNCATED)
        recordFailure(err, PlaybackNode.MEDIA_EVENT_STREAM, "mediaInput.truncated")
        onStatusChange?.invoke(PlaybackStatus.Failed(err.message ?: "Media input truncated"))
    }

    private fun recordPausedSeekCoverageCandidate(pts: Double, target: Double) {
        if (pts <= target + PAUSED_SEEK_COVERAGE_TOLERANCE_SECONDS) {
            if (prerollCoveringPts == null || pts > prerollCoveringPts!!) {
                prerollCoveringPts = pts
            }
        } else {
            prerollFramesBeyondTarget += 1
        }
    }

    private fun acceptedVideoCoversTarget(target: Double): Boolean {
        val end = synchronized(endStateLock) { endVideoPresentationEnd } ?: return false
        return end >= target - PAUSED_SEEK_COVERAGE_TOLERANCE_SECONDS
    }

    private fun videoPrerollDisplayIsReady(): Boolean {
        return videoPrerollDisplayObservation?.invoke() ?: true
    }

    private fun reportedPositionSeconds(timelineSeconds: Double): Double {
        if (synchronized(endStateLock) { endDidReportEnd }) return timelineSeconds
        val op = activeOperation
        if (op != null && op.kind == PlaybackOperationKind.SEEK && op.targetTimeSeconds?.isFinite() == true) {
            return op.targetTimeSeconds
        }
        if ((isPrerolling || !hasStartedTimeline) && requestedTimelineStartSeconds.isFinite()) {
            return requestedTimelineStartSeconds
        }
        return timelineSeconds
    }

    private fun samplePresentationCoversTarget(pts: Double, dur: Double, target: Double): Boolean {
        if (!pts.isFinite() || !target.isFinite()) return false
        if (pts >= target) return true
        return dur.isFinite() && dur > 0.0 && pts + dur >= target
    }

    private fun emitSwitchSample(trigger: PlaybackSwitchSampleTrigger, accepted: Long) {
        val sink = synchronized(switchSinkLock) { switchSampleSink } ?: return
        sink.recordPlaybackSwitchRendererSample(
            PlaybackSwitchRendererSample(
                monotonicNanoseconds = System.nanoTime(),
                trigger = trigger,
                technicalSessionID = traceID,
                rendererIdentity = rendererGraphIdentity.get(),
                departingRendererIdentity = departingRendererIdentity,
                graphRevision = graphRevision,
                lifecycle = mediaSessionRecord?.lifecycle ?: PlaybackLifecycle.IDLE,
                acceptedInputCount = accepted,
                displayedFrameObservationCount = displayedFrameObservationCount,
                requestedRate = timelineStartRate,
                actualTimebaseRate = actualTimebaseRate,
                effectiveTimebaseRate = actualTimebaseRate,
                streamEpoch = streamEpoch,
                flushCount = flushCount
            )
        )
    }

    private fun setTimelineStopped(reason: PlaybackTimelineControlReason) {
        actualTimebaseRate = 0.0f
        debugStore.recordTimelineStop(
            reason = reason,
            mediaTimeSeconds = synchronizerCurrentTimeSeconds,
            currentVideoDeliveryGeneration = videoDeliveryGeneration.get(),
            capturedVideoDeliveryGeneration = videoDeliveryGeneration.get(),
            currentState = currentTimelineControlState()
        )
        recordRendererState()
    }

    private fun currentTimelineControlState(): PlaybackTimelineControlStateRecord {
        return PlaybackTimelineControlStateRecord(
            isPrerolling = isPrerolling,
            hasStartedTimeline = hasStartedTimeline,
            timelineStartRate = timelineStartRate,
            requestedTimelineStartSeconds = requestedTimelineStartSeconds.takeIf { it.isFinite() }
        )
    }

    private fun recordTimelineControlState() {
        debugStore.recordTimelineControlState(currentTimelineControlState())
    }

    private fun recordRendererState() {
        debugStore.recordRendererState(
            RendererStateRecord(
                mediaSessionID = traceID,
                graphID = "$traceID.rendererGraph",
                graphRevision = graphRevision,
                streamEpoch = streamEpoch,
                rendererIdentity = "renderer.${rendererGraphIdentity.get()}",
                synchronizerIdentity = "sync.$traceID",
                timelineConfigured = hasStartedTimeline || hasDeliveredFirstSample,
                currentTimeSeconds = synchronizerCurrentTimeSeconds,
                rate = actualTimebaseRate,
                actualTimebaseRate = actualTimebaseRate,
                effectiveTimebaseRate = actualTimebaseRate,
                rendererStatus = videoRendererStatus,
                rendererError = videoRendererError,
                displayedPixelBuffer = displayedFrameObservationCount > 0L,
                displayedFrameObservationCount = displayedFrameObservationCount,
                flushCount = flushCount
            )
        )
    }

    private fun recordAudioRendererState(
        enqueuedBuffers: Long = audioEnqueuedCount.get(),
        enqueuedFrames: Long = audioEnqueuedFrameCount.get()
    ) {
        debugStore.recordAudioRendererState(
            AudioRendererStateRecord(
                mediaSessionID = traceID,
                graphID = "$traceID.rendererGraph",
                rendererIdentity = "audioRenderer.$traceID",
                videoRendererIdentity = "renderer.${rendererGraphIdentity.get()}",
                synchronizerIdentity = "sync.$traceID",
                streamEpoch = audioStreamEpoch,
                enqueuedSampleBufferCount = enqueuedBuffers,
                enqueuedAudioFrameCount = enqueuedFrames,
                status = "unknown",
                volume = currentVolume,
                muted = isMuted,
                error = null
            )
        )
    }

    private fun beginOperation(kind: PlaybackOperationKind, targetTimeSeconds: Double? = null, targetRate: Float? = null) {
        val op = PlaybackOperationRecord(
            mediaSessionID = traceID,
            kind = kind,
            targetTimeSeconds = targetTimeSeconds,
            targetRate = targetRate
        )
        activeOperation = op
        debugStore.recordOperation(op)
        debugStore.emit(
            mediaSessionID = traceID,
            kind = PlaybackArtifactEventName.operationStarted(kind).rawValue,
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("operationID" to op.operationID)
        )
    }

    private fun finishActiveOperation(state: PlaybackOperationState, failure: String? = null) {
        val op = activeOperation ?: return
        activeOperation = null
        debugStore.recordOperation(op.finishing(state, failure))
        val nodeOutcome = when (state) {
            PlaybackOperationState.COMPLETED, PlaybackOperationState.RUNNING -> NodeOutcome.SUCCEEDED
            PlaybackOperationState.FAILED -> NodeOutcome.FAILED
            PlaybackOperationState.TERMINATED_BY_CLEANUP -> NodeOutcome.TERMINATED_BY_CLEANUP
        }
        debugStore.emit(
            mediaSessionID = traceID,
            kind = PlaybackArtifactEventName.operationFinished(op.kind, state).rawValue,
            outcome = nodeOutcome,
            details = mapOf("operationID" to op.operationID)
        )
    }

    private fun updateLifecycle(lifecycle: PlaybackLifecycle) {
        val rec = mediaSessionRecord ?: MediaSessionRecord(
            mediaSessionID = traceID,
            source = MediaSourceRecord(sourceLocator ?: "unknown", "session", "session", "local"),
            initialTimeSeconds = 0.0,
            startsPaused = false,
            lifecycle = lifecycle
        ).also { mediaSessionRecord = it }
        rec.lifecycle = lifecycle
        debugStore.recordSession(rec)
    }

    private fun recordFailure(
        error: Throwable,
        node: PlaybackNode,
        kind: String,
        progressAgeMilliseconds: Double? = null
    ) {
        val msg = error.message ?: error::class.simpleName ?: "Playback failure"
        debugStore.recordFailure(
            PlaybackFailureRecord(
                mediaSessionID = traceID,
                node = node,
                stage = kind,
                errorType = error::class.qualifiedName ?: "Throwable",
                message = msg,
                recoverability = "notRecoverableWithinMediaSession",
                progressAgeMilliseconds = progressAgeMilliseconds
            )
        )
        updateLifecycle(PlaybackLifecycle.FAILED)
        if (activeOperation != null) {
            finishActiveOperation(PlaybackOperationState.FAILED, msg)
        }
    }

    private fun recordFailureVideoContinues(
        error: Throwable,
        node: PlaybackNode,
        kind: String,
        recoverability: String
    ) {
        val msg = error.message ?: error::class.simpleName ?: "Non-fatal failure"
        debugStore.recordFailure(
            PlaybackFailureRecord(
                mediaSessionID = traceID,
                node = node,
                stage = kind,
                errorType = error::class.qualifiedName ?: "Throwable",
                message = msg,
                recoverability = recoverability
            ),
            recordsLastError = false
        )
        debugStore.emit(
            mediaSessionID = traceID,
            node = node,
            kind = kind,
            outcome = NodeOutcome.FAILED,
            details = mapOf("error" to msg, "videoContinues" to "true")
        )
    }

    private fun claimRendererFailure(): Boolean {
        return synchronized(rendererFailureLock) {
            if (!acceptsRendererFailure) false
            else {
                acceptsRendererFailure = false
                true
            }
        }
    }

    private fun resetEndState(requiresAudio: Boolean) {
        synchronized(endStateLock) {
            endRequiresAudio = requiresAudio
            endVideoProviderEnded = false
            endAudioProviderEnded = !requiresAudio
            endMaxVideoPts = null
            endMaxVideoPtsBeforeDuration = null
            endVideoPresentationEnd = null
            endAudioPresentationEnd = null
            endDidReportEnd = false
        }
    }

    private fun closeEndState() {
        synchronized(endStateLock) { endIsClosed = true }
    }

    companion object {
        const val PAUSED_SEEK_COVERAGE_TOLERANCE_SECONDS: Double = 0.001
        const val DISPLAY_STALL_WINDOW_SECONDS: Double = 2.0
        const val DISPLAY_STALL_DROPPED_THRESHOLD: Int = 10
        const val DECODER_WEDGE_WINDOW_SECONDS: Double = 5.0
        const val DECODER_WEDGE_ACCEPTED_THRESHOLD: Int = 10
        const val DECODER_WEDGE_MAX_ATTEMPTS: Int = 5
        const val DECODER_WEDGE_COOLDOWN_SECONDS: Double = 10.0
    }
}

class PlaybackCoreControllerEngine(
    private val sessionFactory: (String) -> PlaybackCoreSessionEngine,
    private val debugRecorderMode: PlaybackDebugRecorderMode = PlaybackDebugRecorderMode.DISABLED,
    private val pendingCleanupDeadlineMs: Long = 5_000L
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mediaSlot = MediaSessionState()
    private val seekGate = Mutex()

    var activeSession: PlaybackCoreSessionEngine? = null
        private set

    var status: PlaybackStatus = PlaybackStatus.Idle
        private set

    var selectedStereoLayout: VideoStereoLayout? = null
        private set

    var selectedProjectionOverride: VideoProjectionOverride? = null
        private set

    var selectedDynamicRangeOverride: VideoDynamicRangeOverride? = null
        private set

    var pendingCleanupAbandonmentCount: Int = 0
        private set

    val staleUpdateCount: Int
        get() = mediaSlot.staleUpdateCount

    val availableSubtitleTracks: List<PlaybackSubtitleTrack>
        get() = activeSession?.availableSubtitleTracks ?: emptyList()

    val selectedSubtitleTrackID: String?
        get() = activeSession?.selectedSubtitleTrackID

    val activeSubtitleCues: List<PlaybackSubtitleCue>
        get() = activeSession?.activeSubtitleCues ?: emptyList()

    val debugRecorderActive: Boolean
        get() = debugRecorderMode == PlaybackDebugRecorderMode.ENABLED && activeSession != null

    var onStatusChange: ((PlaybackStatus) -> Unit)? = null

    private var lastOpenedLocator: String? = null
    private var pendingCleanupDeferred: CompletableDeferred<Unit>? = null
    private var activeSeekJob: Job? = null
    private var seekGeneration = AtomicLong(0L)
    private var latestRequestedSeekSeconds: Double? = null
    private var formatOverrideGeneration = AtomicLong(0L)
    private var activeFormatOverrideJob: Job? = null

    suspend fun open(
        locator: String,
        startTimeSeconds: Double = 0.0,
        startsPaused: Boolean = false,
        initialRate: Float? = null,
        initialAudioSelection: PlaybackInitialAudioSelection? = null,
        sourceTransport: PlaybackSourceTransport = PlaybackSourceTransport.LocalFile,
        initialStereoLayout: VideoStereoLayout? = null,
        initialProjectionOverride: VideoProjectionOverride? = null,
        initialDynamicRangeOverride: VideoDynamicRangeOverride? = null
    ): PlaybackCoreSessionEngine {
        waitForPendingCleanup()
        val summary = locator.substringAfterLast('/').ifBlank { locator }
        val source = MediaSourceRecord(locator, "appOpen", summary, "appAdapterManaged")
        val sessionID = UUID.randomUUID().toString()
        when (val admission = mediaSlot.admitOpen(
            source = source,
            initialTimeSeconds = startTimeSeconds,
            startsPaused = startsPaused,
            initialRate = initialRate,
            mediaSessionID = sessionID
        )) {
            is OpenAdmission.Rejected -> {
                activeSession?.debugStore?.recordOpenRejection(admission.rejection)
                activeSession?.debugStore?.emit(
                    mediaSessionID = activeSession?.traceID,
                    node = PlaybackNode.MEDIA_SESSION_BINDING,
                    kind = "open.rejected",
                    outcome = NodeOutcome.FAILED,
                    details = mapOf("reason" to admission.rejection.reason)
                )
                throw PlaybackControlError.OpenRejected(admission.rejection)
            }
            is OpenAdmission.Accepted -> {}
        }
        lastOpenedLocator = locator
        setStatus(PlaybackStatus.Loading)
        val session = sessionFactory(sessionID)
        if (initialStereoLayout != null || initialProjectionOverride != null || initialDynamicRangeOverride != null) {
            session.setFormatOverrides(initialStereoLayout, initialProjectionOverride, initialDynamicRangeOverride)
        }
        activeSession = session
        session.onStatusChange = { newStatus ->
            if (activeSession === session) {
                setStatus(newStatus)
                if (newStatus is PlaybackStatus.Failed) {
                    handleUnrecoverableSessionFailure(session, sessionID)
                }
            }
        }
        try {
            session.prepare(
                locator = locator,
                startTimeSeconds = startTimeSeconds,
                startsPaused = startsPaused,
                initialRate = initialRate,
                initialAudioSelection = initialAudioSelection,
                sourceTransport = sourceTransport
            )
            if (activeSession !== session) throw PlaybackControlError.OpenTerminatedByCleanup
            selectedStereoLayout = initialStereoLayout
            selectedProjectionOverride = initialProjectionOverride
            selectedDynamicRangeOverride = initialDynamicRangeOverride
            return session
        } catch (t: Throwable) {
            if (activeSession === session) {
                session.closeAndWait()
                activeSession = null
                mediaSlot.release(sessionID)
                setStatus(PlaybackStatus.Failed(t.message ?: "Open failed"))
            }
            throw t
        }
    }

    suspend fun reopen(): PlaybackCoreSessionEngine {
        val locator = lastOpenedLocator ?: throw PlaybackControlError.NoActiveMediaSession
        return open(locator)
    }

    fun start() {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        session.start()
    }

    fun play() {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        session.play()
    }

    fun pause() {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        session.pause()
    }

    fun hush() {
        activeSession?.hush()
    }

    suspend fun seek(
        targetSeconds: Double,
        after: PlaybackAfterSeekBehavior = PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE,
        removingDisplayedImage: Boolean = true,
        requiresAudioTarget: Boolean = true
    ) {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        val clamped = session.clampedSeekSeconds(targetSeconds)
        val gen = seekGeneration.incrementAndGet()
        latestRequestedSeekSeconds = clamped
        activeSeekJob?.cancel()
        val paused = after.resolvesStartsPaused(status, session.wantsPlaybackStartOnReady)
        seekGate.withLock {
            if (seekGeneration.get() != gen) {
                throw PlaybackControlError.SeekSuperseded(clamped)
            }
            if (activeSession !== session) {
                throw PlaybackControlError.NoActiveMediaSession
            }
            val job = scope.launch {
                session.seek(
                    targetSeconds = clamped,
                    startsPaused = paused,
                    removingDisplayedImage = removingDisplayedImage,
                    requiresAudioTarget = requiresAudioTarget,
                    endsPlayback = after.endsPlayback
                )
            }
            activeSeekJob = job
            try {
                job.join()
                if (seekGeneration.get() != gen) {
                    throw PlaybackControlError.SeekSuperseded(clamped)
                }
            } finally {
                if (activeSeekJob === job) {
                    activeSeekJob = null
                }
                if (seekGeneration.get() == gen) {
                    latestRequestedSeekSeconds = null
                }
            }
        }
    }

    suspend fun seekBy(
        deltaSeconds: Double,
        after: PlaybackAfterSeekBehavior = PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE
    ) {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        val base = latestRequestedSeekSeconds ?: session.currentTimeSeconds()
        seek(base + deltaSeconds, after = after)
    }

    suspend fun stepFrame(direction: PlaybackFrameStepDirection): Double {
        return stepFrames(if (direction == PlaybackFrameStepDirection.FORWARD) 1 else -1)
    }

    suspend fun stepFrames(delta: Int): Double {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        if (delta == 0) return session.currentTimeSeconds()
        val fps = session.diagnostics.nominalFrameRate.takeIf { it > 0.0 } ?: 30.0
        val base = latestRequestedSeekSeconds ?: session.currentTimeSeconds()
        val target = session.clampedSeekSeconds(base + delta.toDouble() / fps)
        seek(target, after = PlaybackAfterSeekBehavior.PAUSE)
        return target
    }

    suspend fun setStereoLayout(layout: VideoStereoLayout): Long {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        val gen = formatOverrideGeneration.incrementAndGet()
        activeFormatOverrideJob?.cancel()
        val result = CompletableDeferred<Long>()
        val job = scope.launch {
            try {
                val rev = session.setStereoLayout(layout)
                if (activeSession === session && formatOverrideGeneration.get() == gen) {
                    selectedStereoLayout = layout
                    result.complete(rev)
                } else {
                    result.completeExceptionally(PlaybackControlError.OpenTerminatedByCleanup)
                }
            } catch (t: Throwable) {
                result.completeExceptionally(t)
            }
        }
        activeFormatOverrideJob = job
        return result.await()
    }

    suspend fun replaceVideoRendererGraph(): Long {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        return session.replaceVideoRendererGraph()
    }

    fun retireDepartingVideoRendererGraph() {
        activeSession?.retireDepartingVideoRendererGraph()
    }

    suspend fun playAndVerifyRendererGraphContinuity(timeoutMs: Long = 3_000L): RendererGraphPlaybackContinuity {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        val baseline = session.rendererGraphPlaybackObservation()
        play()
        if (activeSession !== session) throw PlaybackControlError.OpenTerminatedByCleanup
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (activeSession !== session) throw PlaybackControlError.OpenTerminatedByCleanup
            val result = RendererGraphPlaybackContinuity.evaluate(
                baseline = baseline,
                current = session.rendererGraphPlaybackObservation(),
                requiredGraphRevision = baseline.graphRevision
            )
            if (result == RendererGraphPlaybackContinuity.READY) return result
            if (session.currentRate() == 0.0f) return RendererGraphPlaybackContinuity.SUPERSEDED_BY_PAUSE
            delay(20L)
        }
        if (session.currentRate() == 0.0f) return RendererGraphPlaybackContinuity.SUPERSEDED_BY_PAUSE
        return RendererGraphPlaybackContinuity.evaluate(
            baseline = baseline,
            current = session.rendererGraphPlaybackObservation(),
            requiredGraphRevision = baseline.graphRevision
        )
    }

    suspend fun selectSubtitleTrack(trackID: String?) {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        session.subtitleCoordinator.selectTrack(trackID)
    }

    suspend fun addExternalSubtitleSource(source: PlaybackExternalSubtitleSource): List<PlaybackSubtitleTrack> {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        return session.subtitleCoordinator.addExternalSource(source)
    }

    fun removeExternalSubtitleSource(sourceID: String) {
        val session = activeSession ?: throw PlaybackControlError.NoActiveMediaSession
        session.subtitleCoordinator.removeExternalSource(sourceID)
    }

    fun retireActiveSessionForReplacement(): Job? {
        val session = activeSession ?: return null
        activeSession = null
        formatOverrideGeneration.incrementAndGet()
        activeFormatOverrideJob?.cancel()
        mediaSlot.release(session.traceID)
        return scope.launch { session.closeAndWait() }
    }

    fun close(clearSource: Boolean = true) {
        if (clearSource) lastOpenedLocator = null
        selectedStereoLayout = null
        selectedProjectionOverride = null
        selectedDynamicRangeOverride = null
        formatOverrideGeneration.incrementAndGet()
        activeFormatOverrideJob?.cancel()
        activeSeekJob?.cancel()
        val session = activeSession ?: return
        activeSession = null
        mediaSlot.release(session.traceID)
        val cleanup = CompletableDeferred<Unit>()
        pendingCleanupDeferred = cleanup
        scope.launch {
            try {
                session.closeAndWait()
            } finally {
                cleanup.complete(Unit)
                if (pendingCleanupDeferred === cleanup) {
                    pendingCleanupDeferred = null
                }
            }
        }
        setStatus(PlaybackStatus.Idle)
    }

    suspend fun closeAndWait() {
        close()
        pendingCleanupDeferred?.await()
    }

    private fun handleUnrecoverableSessionFailure(session: PlaybackCoreSessionEngine, sessionID: String) {
        if (activeSession !== session) return
        activeSession = null
        mediaSlot.release(sessionID)
        val cleanup = CompletableDeferred<Unit>()
        pendingCleanupDeferred = cleanup
        scope.launch {
            try {
                session.closeAndWait()
            } finally {
                cleanup.complete(Unit)
                if (pendingCleanupDeferred === cleanup) {
                    pendingCleanupDeferred = null
                }
            }
        }
    }

    private suspend fun waitForPendingCleanup() {
        val pending = pendingCleanupDeferred ?: return
        val completed = withTimeoutOrNull(pendingCleanupDeadlineMs) { pending.await() }
        if (completed == null) {
            pendingCleanupAbandonmentCount += 1
            if (pendingCleanupDeferred === pending) {
                pendingCleanupDeferred = null
            }
        }
    }

    private fun setStatus(newStatus: PlaybackStatus) {
        status = newStatus
        onStatusChange?.invoke(newStatus)
    }
}
