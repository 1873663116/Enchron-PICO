package com.xiongzhipeng.enchron.playback

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Surface
import androidx.compose.runtime.Stable
import com.pico.spatial.core.ecs.Entity
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackEndReason
import com.xiongzhipeng.enchron.playbackcore.PlaybackFailureKind
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.PlaybackSeekAfterBehavior
import com.xiongzhipeng.enchron.playbackcore.PlaybackSessionController
import com.xiongzhipeng.enchron.playbackcore.PlaybackTrackDescriptor
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.SubtitleTrackOutcome
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoFrameThumbnailDecoder
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

fun interface PresentationTransitionObserver {
    fun onTransition(fromPresentation: String, toPresentation: String, stage: String, detail: String)
}

private enum class ProgressReportingPhase {
    IDLE,
    ARMED,
    ACTIVE,
    FINISHED
}

@Stable
class PlaybackRuntime internal constructor(
    context: Context? = null,
    storageDir: File? = null,
    deferStoreLoad: Boolean = false,
    private val onSaveArtworkBitmap: ((String, Bitmap) -> Unit)? = null,
    private val controller: PlaybackSessionController,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    constructor(
        context: Context? = null,
        storageDir: File? = null,
        deferStoreLoad: Boolean = false,
        onSaveArtworkBitmap: ((String, Bitmap) -> Unit)? = null
    ) : this(
        context = context,
        storageDir = storageDir,
        deferStoreLoad = deferStoreLoad,
        onSaveArtworkBitmap = onSaveArtworkBitmap,
        controller = PlaybackSessionController(containerContext = context)
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val viewingStateStore = ViewingStateStore(
        backingFile = storageDir?.let { File(it, "viewing_state.json") },
        deferInitialLoad = deferStoreLoad
    )
    val trackPreferenceStore = TrackPreferenceStore(
        backingFile = storageDir?.let { File(it, "track_preferences.json") },
        deferInitialLoad = deferStoreLoad
    )
    val formatPreferenceStore = FormatPreferenceStore(
        backingFile = storageDir?.let { File(it, "format_preferences.json") },
        deferInitialLoad = deferStoreLoad
    )

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    val playerWindowContainerSliceFlow: Flow<PlayerWindowContainerSlice> =
        _uiState.map { it.toPlayerWindowContainerSlice() }.distinctUntilChanged()

    val stageContainerSliceFlow: Flow<StageContainerSlice> =
        _uiState.map { it.toStageContainerSlice() }.distinctUntilChanged()

    val windowVideoSurfaceStateFlow: Flow<WindowVideoSurfaceState> =
        _uiState.map { it.toWindowVideoSurfaceState() }.distinctUntilChanged()

    val structuralChromeStateFlow: Flow<PlaybackUiState> =
        _uiState.map { it.structuralChromeSlice() }.distinctUntilChanged()

    val loadingSliceFlow: Flow<PlaybackLoadingSlice> =
        _uiState.map { it.toLoadingSlice() }.distinctUntilChanged()

    val timelineTickFlow: Flow<PlaybackTimelineTick> =
        _uiState.map { it.toTimelineTick() }.distinctUntilChanged()

    fun prewarmStores() {
        viewingStateStore.prewarm()
        trackPreferenceStore.prewarm()
        formatPreferenceStore.prewarm()
    }

    val subtitleFrame: StateFlow<SubtitleOverlayFrame?> = controller.subtitleFrame

    private val loadingLock = Any()
    private val openInFlight = AtomicBoolean(false)

    @Volatile
    var onFatalPlaybackFailure: ((PlaybackUserVisibleIssue) -> Unit)? = null
    private val loadingStateMachine = PlaybackLoadingStateMachine()
    private val seekIndicationController = PlaybackSeekIndicationController(loadingStateMachine, scope) {
        syncLoadingStateToUi()
    }
    private var runtimeGeneration: Long = 0L
    private var activeTechnicalSessionId: String? = null
    private var activeSeekToken: Long? = null
    private var activeStarvationIncidentId: Long? = null
    private var starvationIncidentSeq: Long = 0L
    private var lastHandledNaturalEndEpoch: Long = -1L

    fun currentPipelineSnapshot() = controller.liveSnapshot()

    private fun syncLoadingStateToUi() {
        val loadingState = synchronized(loadingLock) { loadingStateMachine.state }
        val stage = loadingState.stage
        val waiting = stage == PlaybackLoadingStage.OPENING
        _uiState.update { cur ->
            if (cur.loadingStage == stage && cur.isWaitingForData == waiting) {
                cur
            } else {
                cur.copy(loadingStage = stage, isWaitingForData = waiting)
            }
        }
    }

    private fun reconcileLoadingAndEndState(snap: PlaybackPipelineSnapshot): Pair<PlaybackLoadingStage?, Boolean> {
        return synchronized(loadingLock) {
            val gen = runtimeGeneration
            val techId = activeTechnicalSessionId
            if (techId != null) {
                when (snap.status) {
                    PlaybackPipelineStatus.FAILED,
                    PlaybackPipelineStatus.STOPPED,
                    PlaybackPipelineStatus.IDLE,
                    PlaybackPipelineStatus.ENDED -> {
                        activeSeekToken?.let { token ->
                            seekIndicationController.completeSeek(token, techId, gen)
                        }
                        activeSeekToken = null
                        activeStarvationIncidentId = null
                        loadingStateMachine.clearStage()
                    }
                    else -> {
                        if (!snap.isOpening && loadingStateMachine.state.stage == PlaybackLoadingStage.OPENING) {
                            loadingStateMachine.presentationBecameUsable(techId, gen)
                        }
                        if (!snap.isSeekInProgress && activeSeekToken != null) {
                            val token = activeSeekToken!!
                            activeSeekToken = null
                            seekIndicationController.completeSeek(token, techId, gen)
                        }
                        val lifecycle = when (snap.status) {
                            PlaybackPipelineStatus.RUNNING -> PlaybackProductLifecycle.PLAYING
                            PlaybackPipelineStatus.PAUSED -> PlaybackProductLifecycle.PAUSED
                            PlaybackPipelineStatus.STARVED,
                            PlaybackPipelineStatus.PREPARING,
                            PlaybackPipelineStatus.FLUSHING -> PlaybackProductLifecycle.PLAYING
                            PlaybackPipelineStatus.ENDED -> PlaybackProductLifecycle.ENDED
                            PlaybackPipelineStatus.FAILED -> PlaybackProductLifecycle.FAILED
                            PlaybackPipelineStatus.IDLE,
                            PlaybackPipelineStatus.STOPPED -> PlaybackProductLifecycle.IDLE
                        }
                        if (snap.isStarved) {
                            if (activeStarvationIncidentId == null) {
                                val incidentId = ++starvationIncidentSeq
                                activeStarvationIncidentId = incidentId
                                val source = if (snap.deliveryLagMs >= 500L) {
                                    PlaybackDeliveryDetectionSource.DELIVERY_LAG
                                } else {
                                    PlaybackDeliveryDetectionSource.HOST_WATCHDOG
                                }
                                loadingStateMachine.receive(
                                    PlaybackDeliveryContinuityObservation(
                                        phase = PlaybackDeliveryContinuityPhase.STARVED,
                                        evidence = PlaybackDeliveryContinuityEvidence(
                                            incidentId = incidentId,
                                            detectionSource = source
                                        )
                                    ),
                                    technicalSessionId = techId,
                                    runtimeGeneration = gen,
                                    lifecycle = lifecycle
                                )
                            }
                        } else if (activeStarvationIncidentId != null) {
                            val incidentId = activeStarvationIncidentId!!
                            activeStarvationIncidentId = null
                            loadingStateMachine.receive(
                                PlaybackDeliveryContinuityObservation(
                                    phase = PlaybackDeliveryContinuityPhase.RECOVERED,
                                    evidence = PlaybackDeliveryContinuityEvidence(incidentId = incidentId)
                                ),
                                technicalSessionId = techId,
                                runtimeGeneration = gen,
                                lifecycle = lifecycle
                            )
                        }
                        if (snap.status == PlaybackPipelineStatus.PAUSED) {
                            activeStarvationIncidentId = null
                            loadingStateMachine.clearTransientLoading()
                        }
                    }
                }
            }
            val current = loadingStateMachine.state
            current.stage to (current.stage == PlaybackLoadingStage.OPENING)
        }
    }

    private fun syncPipelineSnapshot() {
        val snap = controller.snapshot.value
        val (stage, waiting) = reconcileLoadingAndEndState(snap)
        val clearRecovery = snap.status != PlaybackPipelineStatus.ENDED && !snap.isSeekInProgress
        _uiState.update { cur ->
            cur.copy(
                pipeline = snap,
                loadingStage = stage,
                isWaitingForData = waiting,
                endedRecoveryInFlight = if (clearRecovery) false else cur.endedRecoveryInFlight
            )
        }
    }

    private val sessionLock = Any()
    private val actualPlaybackAccumulator = ActualPlaybackAccumulator()
    private var lastObservedStatus: PlaybackPipelineStatus = PlaybackPipelineStatus.IDLE
    private var reportingPhase: ProgressReportingPhase = ProgressReportingPhase.IDLE
    private var nextPeriodicReportSeconds: Double = PERIODIC_REPORT_INTERVAL_SECONDS
    private var launchConfigCompleted: Boolean = false
    private var endedPersistHandled: Boolean = false
    private var userSelectedSubtitleManually: Boolean = false
    private var lastObservedPositionUs: Long = 0L
    private var lastObservedDurationUs: Long = 0L
    private var lastAccumulatorPositionUs: Long = Long.MIN_VALUE
    private var lastViewingProgressPersistMs: Long = Long.MIN_VALUE
    private var lastViewingProgressItemId: String? = null
    private var lastViewingProgressPositionUs: Long = Long.MIN_VALUE
    private var lastViewingProgressPaused: Boolean = false
    private val externalSubtitleServerIndexes = HashMap<Int, Int>()
    private var externalSubtitleJob: Job? = null
    private val artworkCaptureMutex = Mutex()

    private var autoHideJob: Job? = null
    private var activeSurface: Surface? = null
    private var activeOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE
    private val surfaceGestureLock = Any()
    private val surfaceGestureGeneration = AtomicLong(1L)
    private var surfaceGestureTimerJob: Job? = null
    private val surfaceGestureClock: () -> Double = { System.nanoTime() / 1_000_000_000.0 }
    private val surfaceGestureRuntimeHost = object : GestureControllerRuntimeHost {
        override val observationGeneration: Long
            get() = surfaceGestureGeneration.get()
        override val isStreamingPlayback: Boolean
            get() = _uiState.value.externalSession != null
        override val productLifecycle: PlaybackProductLifecycle
            get() = _uiState.value.productLifecycle
        override val playbackPosition: PlaybackPosition
            get() {
                val snap = _uiState.value.pipeline
                return PlaybackPosition(
                    seconds = (snap.positionUs / 1_000_000.0).coerceAtLeast(0.0),
                    duration = (snap.durationUs / 1_000_000.0).coerceAtLeast(0.0)
                )
            }
        override val currentPlaybackRate: Double
            get() = _uiState.value.pipeline.playbackRate.toDouble()
        override val surfaceTransportIsSettled: Boolean
            get() {
                val status = _uiState.value.pipeline.status
                return status == PlaybackPipelineStatus.RUNNING ||
                    status == PlaybackPipelineStatus.PAUSED ||
                    status == PlaybackPipelineStatus.STARVED
            }

        override fun togglePlaybackFromSurfaceGesture() {
            val st = _uiState.value
            if (st.isPlaybackLocked) return
            if (st.pipeline.status != PlaybackPipelineStatus.RUNNING &&
                st.pipeline.status != PlaybackPipelineStatus.PAUSED &&
                st.pipeline.status != PlaybackPipelineStatus.STARVED
            ) return
            controller.togglePlayPause()
            syncPipelineSnapshot()
        }

        override fun setRateFromSurfaceGesture(rate: Double) {
            controller.setPlaybackRate(rate.toFloat())
            syncPipelineSnapshot()
        }

        override fun setSurfaceGestureSeekPreviewActive(active: Boolean) {
            if (!active) {
                _uiState.update { it.copy(surfaceGesturePreview = null) }
            }
        }

        override fun seekFromSurfaceGesture(targetSeconds: Double, wasPlaying: Boolean) {
            if (_uiState.value.isPlaybackLocked) return
            val targetUs = (targetSeconds * 1_000_000.0).toLong().coerceAtLeast(0L)
            seekTo(targetUs, event = PlaybackSeekEvent.SKIP, summonControls = false)
        }

        override fun discardSurfaceTransportIntent() {
            surfaceGestureTimerJob?.cancel()
            surfaceGestureTimerJob = null
        }
    }
    private val surfaceGestureSessionHost = object : GestureControllerSessionHost {
        override val playbackPresentation: PlaybackPresentation
            get() = _uiState.value.presentation
        override val playbackShortcutsEnabled: Boolean
            get() = _uiState.value.playbackShortcutsEnabled
        override val presentationTransition: PlaybackPresentationTransition?
            get() = null
        override val showControls: Boolean
            get() = _uiState.value.controlsVisible
        override val holdPlaybackSpeed: Double
            get() = _uiState.value.holdPlaybackSpeed.toDouble()
        override val windowSecondaryMenuIsPresented: Boolean
            get() = _uiState.value.activeMenu != PlayerMenuRoute.NONE

        override fun toggleControlsFromSurfaceGesture() {
            val current = _uiState.value
            if (current.controlsVisible && current.activeMenu != PlayerMenuRoute.NONE) {
                openMenu(PlayerMenuRoute.NONE)
                return
            }
            if (current.controlsVisible) {
                if (!current.isPlaybackLocked) {
                    hideControls()
                }
            } else {
                _uiState.update { it.copy(controlsVisible = true) }
                scheduleControlsAutoHide()
            }
        }
    }
    private val surfaceGestureController = PlaybackSurfaceGestureController(
        runtime = surfaceGestureRuntimeHost,
        session = surfaceGestureSessionHost,
        clockSeconds = surfaceGestureClock
    )

    init {
        scope.launch {
            controller.snapshot.collect { snap ->
                handlePipelineSnapshot(snap)
                val item = _uiState.value.currentItem
                val (stage, waiting) = reconcileLoadingAndEndState(snap)
                val clearRecovery = snap.status != PlaybackPipelineStatus.ENDED && !snap.isSeekInProgress
                if (snap.status == PlaybackPipelineStatus.ENDED) {
                    autoHideJob?.cancel()
                    if (snap.endReason == PlaybackEndReason.NATURAL_COMPLETION &&
                        snap.epoch != lastHandledNaturalEndEpoch
                    ) {
                        lastHandledNaturalEndEpoch = snap.epoch
                        if (item != null && snap.durationUs > 0L) {
                            viewingStateStore.recordCompleted(item.id, snap.durationUs)
                            item.onPlaybackProgress?.invoke(snap.durationUs, snap.durationUs, true)
                        }
                    }
                    _uiState.update { cur ->
                        cur.copy(
                            pipeline = snap,
                            controlsVisible = true,
                            loadingStage = stage,
                            isWaitingForData = waiting,
                            endedRecoveryInFlight = false
                        )
                    }
                } else {
                    if (item != null && snap.durationUs > 0L && snap.positionUs > 0L) {
                        val isPaused = snap.status == PlaybackPipelineStatus.PAUSED
                        val nowElapsedMs = elapsedRealtimeMs()
                        val shouldPersist = synchronized(sessionLock) {
                            val itemChanged = lastViewingProgressItemId != item.id
                            val due = if (isPaused) {
                                itemChanged ||
                                    !lastViewingProgressPaused ||
                                    snap.positionUs != lastViewingProgressPositionUs
                            } else {
                                itemChanged ||
                                    lastViewingProgressPersistMs == Long.MIN_VALUE ||
                                    (nowElapsedMs - lastViewingProgressPersistMs) >= VIEWING_PROGRESS_PERSIST_INTERVAL_MS
                            }
                            if (due) {
                                lastViewingProgressItemId = item.id
                                lastViewingProgressPersistMs = nowElapsedMs
                                lastViewingProgressPositionUs = snap.positionUs
                                lastViewingProgressPaused = isPaused
                                true
                            } else {
                                if (!isPaused) {
                                    lastViewingProgressPaused = false
                                }
                                false
                            }
                        }
                        if (shouldPersist) {
                            viewingStateStore.recordProgress(item.id, snap.positionUs, snap.durationUs)
                            if (item.progressReporter == null) {
                                item.onPlaybackProgress?.invoke(
                                    snap.positionUs,
                                    snap.durationUs,
                                    isPaused
                                )
                            }
                        }
                    }
                    if (snap.status == PlaybackPipelineStatus.FAILED && snap.failureKind != PlaybackFailureKind.NONE) {
                        val issue = issueForPipelineFailure(snap)
                        val wasActive = _uiState.value.isActive
                        _uiState.update { cur ->
                            cur.copy(
                                pipeline = snap,
                                controlsVisible = true,
                                loadingStage = stage,
                                isWaitingForData = waiting,
                                endedRecoveryInFlight = false,
                                activeIssue = issue
                            )
                        }
                        if (wasActive && !openInFlight.get()) {
                            stopPlayback(clearIssue = false)
                            onFatalPlaybackFailure?.invoke(issue)
                        }
                    } else {
                        _uiState.update { cur ->
                            val preserveFailedSnapshot = !cur.isActive &&
                                snap.status == PlaybackPipelineStatus.STOPPED &&
                                cur.pipeline.status == PlaybackPipelineStatus.FAILED &&
                                cur.activeIssue != null
                            cur.copy(
                                pipeline = if (preserveFailedSnapshot) cur.pipeline else snap,
                                loadingStage = stage,
                                isWaitingForData = waiting,
                                endedRecoveryInFlight = if (clearRecovery) false else cur.endedRecoveryInFlight
                            )
                        }
                    }
                }
            }
        }
    }

    fun enqueueAndPlay(
        items: List<PlaybackQueueItem>,
        startIndex: Int = 0,
        autoPlay: Boolean = true,
        preferredPresentation: PlaybackPresentation? = null
    ): Boolean {
        if (items.isEmpty() || startIndex !in items.indices) return false
        val wasActiveBeforeOpen = _uiState.value.isActive
        surfaceGestureGeneration.incrementAndGet()
        cancelSurfaceGesture()
        finalizeActiveSessionBeforeTransition()
        endExternalVideoSessionInternal()
        val item = items[startIndex]
        val resumeUs = when {
            item.startPositionUs != null -> item.startPositionUs.coerceAtLeast(0L)
            item.viewingStateAuthority == ViewingStateAuthority.MEDIA_SERVER -> item.resumePositionUs.coerceAtLeast(0L)
            item.resumePositionUs > 0L -> item.resumePositionUs
            else -> viewingStateStore.get(item.id)?.takeIf { !it.watched }?.positionUs ?: 0L
        }

        resetSessionTracking(item)

        val gen: Long
        val techId: String
        synchronized(loadingLock) {
            runtimeGeneration += 1L
            gen = runtimeGeneration
            techId = "session-$gen"
            activeTechnicalSessionId = techId
            activeSeekToken = null
            activeStarvationIncidentId = null
            lastHandledNaturalEndEpoch = -1L
            seekIndicationController.cancelAll()
            loadingStateMachine.beginOpening(
                runtimeGeneration = gen,
                requestId = item.id,
                technicalSessionId = techId
            )
        }
        _uiState.update {
            it.copy(
                loadingStage = PlaybackLoadingStage.OPENING,
                isWaitingForData = true,
                endedRecoveryInFlight = false
            )
        }

        val opened = try {
            openInFlight.set(true)
            when {
                item.originKind == MediaOriginKind.LOCAL_BLURAY && !item.localPath.isNullOrBlank() ->
                    controller.openBluRayPath(item.localPath, item.bluRayPlaylistId, autoPlay, resumeUs)
                item.byteSourceFactory != null ->
                    controller.openByteSource(item.byteSourceFactory.invoke(), autoPlay, resumeUs)
                !item.localPath.isNullOrBlank() ->
                    controller.openPath(item.localPath, autoPlay, resumeUs)
                else -> false
            }
        } finally {
            openInFlight.set(false)
        }
        if (!opened) {
            synchronized(loadingLock) {
                seekIndicationController.cancelAll()
                loadingStateMachine.clear()
                activeTechnicalSessionId = null
                activeSeekToken = null
                activeStarvationIncidentId = null
            }
            synchronized(sessionLock) {
                reportingPhase = ProgressReportingPhase.IDLE
                launchConfigCompleted = false
            }
            val failedSnap = controller.snapshot.value
            val issue = when (failedSnap.failureKind) {
                PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                PlaybackFailureKind.VIDEO_DECODE_FAILED,
                PlaybackFailureKind.VIDEO_DECODER_STALLED -> issueForPipelineFailure(failedSnap)
                PlaybackFailureKind.NONE -> PlaybackUserVisibleIssue.SourceUnavailable(
                    title = "Unable to open media",
                    detail = failedSnap.lastError ?: item.title
                )
            }
            _uiState.update { cur ->
                cur.copy(
                    loadingStage = null,
                    isWaitingForData = false,
                    endedRecoveryInFlight = false,
                    activeIssue = issue,
                    pipeline = failedSnap
                )
            }
            if (wasActiveBeforeOpen) {
                stopPlayback(clearIssue = false)
                onFatalPlaybackFailure?.invoke(issue)
            }
            return false
        }

        applySeriesTrackPreferences(item)
        formatPreferenceStore.get(item.id)?.let { saved ->
            val sourceFormat = controller.snapshot.value.metadata.pictureFormat
            controller.setPictureFormatOverride(saved.applyTo(sourceFormat))
        }
        val snap = controller.snapshot.value
        val (stage, waiting) = reconcileLoadingAndEndState(snap)
        synchronized(sessionLock) {
            launchConfigCompleted = true
            lastObservedPositionUs = snap.positionUs.coerceAtLeast(resumeUs)
            lastObservedDurationUs = snap.durationUs
        }
        val targetIsPanoramic = snap.pictureFormat.projectionKind.isPanoramic
        val targetPresentation = if (preferredPresentation != null) {
            resolveEpisodeSwitchPresentation(preferredPresentation, targetIsPanoramic)
        } else if (targetIsPanoramic) {
            PlaybackPresentation.PORTAL
        } else {
            PlaybackPresentation.WINDOW
        }
        _uiState.value = _uiState.value.copy(
            isActive = true,
            queue = items,
            currentQueueIndex = startIndex,
            presentation = targetPresentation,
            settledPresentation = targetPresentation,
            presentationTransition = null,
            visualCutoverMayBegin = true,
            sourceRendererMayRelease = false,
            targetRendererMayBind = true,
            controlsVisible = true,
            activeMenu = PlayerMenuRoute.NONE,
            externalSession = null,
            activeIssue = null,
            loadingStage = stage,
            isWaitingForData = waiting,
            endedRecoveryInFlight = false,
            pipeline = snap
        )
        startExternalSubtitlesIfPresent(item)
        maybeStartMediaServerReporting(item, snap)
        scheduleControlsAutoHide()
        return true
    }

    fun beginExternalVideoSession(
        descriptor: ExternalVideoSessionDescriptor,
        presentation: PlaybackPresentation = PlaybackPresentation.WINDOW
    ) {
        synchronized(loadingLock) {
            seekIndicationController.cancelAll()
            loadingStateMachine.clear()
            activeTechnicalSessionId = null
            activeSeekToken = null
            activeStarvationIncidentId = null
            lastHandledNaturalEndEpoch = -1L
        }
        controller.stop()
        _uiState.value = _uiState.value.copy(
            isActive = true,
            queue = listOf(
                PlaybackQueueItem(
                    id = descriptor.sessionId,
                    title = descriptor.title,
                    originKind = MediaOriginKind.MOONLIGHT_STREAM
                )
            ),
            currentQueueIndex = 0,
            presentation = presentation,
            settledPresentation = presentation,
            presentationTransition = null,
            visualCutoverMayBegin = true,
            sourceRendererMayRelease = false,
            targetRendererMayBind = true,
            controlsVisible = false,
            activeMenu = PlayerMenuRoute.NONE,
            externalSession = descriptor,
            activeIssue = null,
            loadingStage = null,
            isWaitingForData = false,
            endedRecoveryInFlight = false
        )
        val surface = activeSurface
        val owner = activeOwner
        if (surface != null) {
            _uiState.update { cur ->
                if (cur.pipeline.surfaceOwner == owner) {
                    cur
                } else {
                    cur.copy(pipeline = cur.pipeline.copy(surfaceOwner = owner))
                }
            }
            descriptor.onSurfaceReadyWithOwner?.invoke(owner, surface) ?: descriptor.onSurfaceReady(surface)
        }
    }

    fun updateExternalSessionDimensions(width: Int, height: Int, fps: Int) {
        _uiState.update { cur ->
            val ext = cur.externalSession ?: return@update cur
            val nextWidth = if (width > 0) width else ext.width
            val nextHeight = if (height > 0) height else ext.height
            val nextFps = if (fps > 0) fps else ext.fps
            if (ext.width == nextWidth && ext.height == nextHeight && ext.fps == nextFps) {
                cur
            } else {
                cur.copy(
                    externalSession = ext.copy(
                        width = nextWidth,
                        height = nextHeight,
                        fps = nextFps
                    )
                )
            }
        }
    }

    fun endExternalVideoSession() {
        endExternalVideoSessionInternal()
        _uiState.value = _uiState.value.copy(
            isActive = false,
            queue = emptyList(),
            currentQueueIndex = -1,
            presentation = PlaybackPresentation.WINDOW,
            activeMenu = PlayerMenuRoute.NONE,
            externalSession = null
        )
    }

    private fun endExternalVideoSessionInternal() {
        val ext = _uiState.value.externalSession ?: return
        val owner = activeOwner
        runCatching { ext.onSurfaceDetachedWithOwner?.invoke(owner) ?: ext.onSurfaceDetached() }
        runCatching { ext.onStopRequested() }
    }

    fun playNextInQueue(): Boolean {
        val st = _uiState.value
        if (!st.hasNextInQueue || st.isPlaybackLocked) return false
        return enqueueAndPlay(st.queue, st.currentQueueIndex + 1, autoPlay = true, preferredPresentation = st.presentation)
    }

    fun playPreviousInQueue(): Boolean {
        val st = _uiState.value
        if (!st.hasPreviousInQueue || st.isPlaybackLocked) return false
        return enqueueAndPlay(st.queue, st.currentQueueIndex - 1, autoPlay = true, preferredPresentation = st.presentation)
    }

    fun selectQueueIndex(index: Int): Boolean {
        val st = _uiState.value
        if (index !in st.queue.indices || st.isPlaybackLocked) return false
        return enqueueAndPlay(st.queue, index, autoPlay = true, preferredPresentation = st.presentation)
    }

    fun setEndBehavior(behavior: PlaybackEndBehavior) {
        _uiState.update { it.copy(endBehavior = behavior) }
    }

    fun replay(): Boolean {
        if (_uiState.value.isPlaybackLocked) return false
        cancelSurfaceGesture()
        _uiState.update { it.copy(endedRecoveryInFlight = false) }
        val seekToken = synchronized(loadingLock) {
            val techId = activeTechnicalSessionId
            if (techId != null) {
                seekIndicationController.beginSeek(0.0, techId, runtimeGeneration).also {
                    activeSeekToken = it
                }
            } else {
                null
            }
        }
        val ok = controller.replay()
        if (!ok && seekToken != null) {
            synchronized(loadingLock) {
                activeTechnicalSessionId?.let { techId ->
                    seekIndicationController.completeSeek(seekToken, techId, runtimeGeneration)
                }
                if (activeSeekToken == seekToken) activeSeekToken = null
            }
        }
        syncPipelineSnapshot()
        if (ok) {
            summonControls()
        }
        return ok
    }

    fun playEndedContinuation(): Boolean {
        val st = _uiState.value
        if (st.isPlaybackLocked || !st.hasNextInQueue) return false
        return selectQueueIndex(st.currentQueueIndex + 1)
    }

    fun togglePlayPause() {
        val st = _uiState.value
        if (st.isPlaybackLocked) return
        val availability = st.transportAvailability
        if (!availability.primaryActionEnabled) return
        when (availability.primaryAction) {
            PlaybackPrimaryTransportAction.PAUSE -> {
                pause()
                summonControls()
            }
            PlaybackPrimaryTransportAction.PLAY -> {
                play()
                summonControls()
            }
            PlaybackPrimaryTransportAction.REPLAY -> {
                replay()
            }
            PlaybackPrimaryTransportAction.PLAY_NEXT -> {
                playEndedContinuation()
            }
        }
    }

    fun play() {
        if (_uiState.value.isPlaybackLocked) return
        controller.play()
        syncPipelineSnapshot()
    }

    fun flushViewingProgress() {
        val item = _uiState.value.currentItem ?: return
        val snap = controller.liveSnapshot()
        if (snap.status == PlaybackPipelineStatus.ENDED && snap.endReason == PlaybackEndReason.SEEK_TO_END) {
            return
        }
        if (snap.durationUs > 0L && snap.positionUs > 0L) {
            synchronized(sessionLock) {
                lastViewingProgressItemId = item.id
                lastViewingProgressPersistMs = elapsedRealtimeMs()
                lastViewingProgressPositionUs = snap.positionUs
                lastViewingProgressPaused = true
            }
            viewingStateStore.recordProgress(item.id, snap.positionUs, snap.durationUs)
            if (item.progressReporter == null) {
                item.onPlaybackProgress?.invoke(snap.positionUs, snap.durationUs, true)
            }
        }
    }

    fun pause() {
        controller.pause()
        synchronized(loadingLock) {
            activeStarvationIncidentId = null
            loadingStateMachine.clearTransientLoading()
        }
        syncPipelineSnapshot()
        flushViewingProgress()
    }

    fun seekTo(
        targetUs: Long,
        event: PlaybackSeekEvent = PlaybackSeekEvent.PROGRESS_BAR,
        summonControls: Boolean = true
    ): Boolean {
        syncPipelineSnapshot()
        val st = _uiState.value
        if (st.isPlaybackLocked) return false
        if (summonControls && !st.precisionTimelineExpanded && event != PlaybackSeekEvent.PRECISION_TIMELINE) {
            summonControls()
        }
        val durationUs = st.pipeline.durationUs
        val targetBoundary = if (durationUs > 0L && targetUs >= durationUs) {
            PlaybackSeekTargetBoundary.END
        } else {
            PlaybackSeekTargetBoundary.BEFORE_END
        }
        val intent = PlaybackSeekPolicy.intent(
            event = event,
            lifecycle = st.productLifecycle,
            targetBoundary = targetBoundary
        )
        val afterBehavior = when (intent) {
            PlaybackAfterSeekIntent.PRESERVE_CURRENT_PLAYBACK_INTENT -> PlaybackSeekAfterBehavior.PRESERVE
            PlaybackAfterSeekIntent.PAUSE -> PlaybackSeekAfterBehavior.PAUSE
            PlaybackAfterSeekIntent.ENDED -> PlaybackSeekAfterBehavior.END
        }
        val enteringEndedRecovery = targetBoundary == PlaybackSeekTargetBoundary.BEFORE_END &&
            st.pipeline.status == PlaybackPipelineStatus.ENDED
        if (enteringEndedRecovery) {
            _uiState.update { it.copy(endedRecoveryInFlight = true) }
        }
        val seekToken = if (targetBoundary == PlaybackSeekTargetBoundary.BEFORE_END) {
            synchronized(loadingLock) {
                val techId = activeTechnicalSessionId
                if (techId != null) {
                    seekIndicationController.beginSeek(
                        targetSeconds = (targetUs / 1_000_000.0).coerceAtLeast(0.0),
                        technicalSessionId = techId,
                        runtimeGeneration = runtimeGeneration
                    ).also { activeSeekToken = it }
                } else {
                    null
                }
            }
        } else {
            null
        }
        synchronized(sessionLock) {
            actualPlaybackAccumulator.markDiscontinuity()
            lastAccumulatorPositionUs = Long.MIN_VALUE
        }
        val ok = controller.seek(targetUs, afterBehavior = afterBehavior)
        if (!ok) {
            if (seekToken != null) {
                synchronized(loadingLock) {
                    activeTechnicalSessionId?.let { techId ->
                        seekIndicationController.completeSeek(seekToken, techId, runtimeGeneration)
                    }
                    if (activeSeekToken == seekToken) activeSeekToken = null
                }
            }
            if (enteringEndedRecovery) {
                _uiState.update { it.copy(endedRecoveryInFlight = false) }
            }
        }
        syncPipelineSnapshot()
        if (ok) {
            val item = _uiState.value.currentItem
            val snap = controller.snapshot.value
            if (item != null) {
                reportImmediateMediaServerProgress(
                    item = item,
                    snap = snap.copy(positionUs = targetUs.coerceAtLeast(0L)),
                    isPaused = snap.status == PlaybackPipelineStatus.PAUSED,
                    event = PlaybackProgressEventName.TIME_UPDATE
                )
            }
        }
        return ok
    }

    fun seekPrecisionTo(targetUs: Long): Boolean {
        return seekTo(targetUs, event = PlaybackSeekEvent.PRECISION_TIMELINE)
    }

    fun seekRelative(deltaUs: Long): Boolean {
        val snap = _uiState.value.pipeline
        val raw = snap.positionUs + deltaUs
        val target = if (snap.durationUs > 0L) {
            raw.coerceIn(0L, snap.durationUs)
        } else {
            raw.coerceAtLeast(0L)
        }
        return seekTo(target, event = PlaybackSeekEvent.SKIP)
    }

    fun stepFrames(deltaFrames: Int) {
        if (_uiState.value.isPlaybackLocked) return
        synchronized(sessionLock) {
            actualPlaybackAccumulator.markDiscontinuity()
            lastAccumulatorPositionUs = Long.MIN_VALUE
        }
        controller.stepFrames(deltaFrames)
        syncPipelineSnapshot()
        summonControls()
    }

    fun setPlaybackRate(rate: Float) {
        if (_uiState.value.isPlaybackLocked) return
        synchronized(sessionLock) {
            actualPlaybackAccumulator.markDiscontinuity()
            lastAccumulatorPositionUs = Long.MIN_VALUE
        }
        controller.setPlaybackRate(rate)
        syncPipelineSnapshot()
        summonControls()
    }

    fun setVolume(volume: Float, muted: Boolean) {
        controller.setVolume(volume, muted)
        syncPipelineSnapshot()
    }

    fun selectAudioTrack(streamIndex: Int): Boolean {
        if (_uiState.value.isPlaybackLocked) return false
        val ok = controller.selectAudioTrack(streamIndex)
        syncPipelineSnapshot()
        if (ok) {
            val item = _uiState.value.currentItem
            val snap = _uiState.value.pipeline
            val track = snap.metadata.audioTracks.firstOrNull { it.streamIndex == streamIndex }
            if (item?.seriesScopeKey != null && track != null) {
                trackPreferenceStore.saveAudioPreference(
                    scopeKey = item.seriesScopeKey,
                    language = track.language,
                    title = track.title,
                    codec = track.codecName,
                    channels = track.channels
                )
            }
            if (item != null) {
                reportImmediateMediaServerProgress(
                    item = item,
                    snap = snap,
                    isPaused = snap.status == PlaybackPipelineStatus.PAUSED,
                    event = PlaybackProgressEventName.AUDIO_TRACK_CHANGE
                )
            }
        }
        return ok
    }

    fun selectSubtitleTrack(streamIndex: Int?): SubtitleTrackOutcome {
        if (_uiState.value.isPlaybackLocked) return _uiState.value.pipeline.subtitleOutcome
        synchronized(sessionLock) {
            userSelectedSubtitleManually = true
        }
        val outcome = controller.selectSubtitleTrack(streamIndex)
        syncPipelineSnapshot()
        val item = _uiState.value.currentItem
        val snap = _uiState.value.pipeline
        if (item?.seriesScopeKey != null) {
            val track = streamIndex?.let { idx ->
                snap.metadata.subtitleTracks.firstOrNull { it.streamIndex == idx }
            }
            trackPreferenceStore.saveSubtitlePreference(
                scopeKey = item.seriesScopeKey,
                language = track?.language,
                title = track?.title,
                disabled = streamIndex == null || streamIndex == -1,
                isExternal = track?.isExternal
            )
        }
        if (item != null) {
            reportImmediateMediaServerProgress(
                item = item,
                snap = snap,
                isPaused = snap.status == PlaybackPipelineStatus.PAUSED,
                event = PlaybackProgressEventName.SUBTITLE_TRACK_CHANGE
            )
        }
        return outcome
    }

    fun addExternalSubtitle(name: String, format: String, bytes: ByteArray): SubtitleTrackOutcome {
        val outcome = controller.addExternalSubtitle(name, format, bytes)
        syncPipelineSnapshot()
        return outcome
    }

    fun setPictureFormat(format: VideoPictureFormat) {
        val normalized = format.normalized()
        controller.setPictureFormatOverride(normalized)
        _uiState.value.currentItem?.let { item ->
            if (normalized.isUserOverride) {
                formatPreferenceStore.save(item.id, normalized)
            } else {
                formatPreferenceStore.remove(item.id)
            }
        }
        val cur = _uiState.value.presentation
        val next = resolveEpisodeSwitchPresentation(cur, normalized.projectionKind.isPanoramic)
        _uiState.update { state ->
            state.copy(
                presentation = next,
                settledPresentation = if (state.presentationTransition == null) next else state.settledPresentation,
                pipeline = controller.snapshot.value
            )
        }
        transitionObserver?.onTransition(cur.name, next.name, "setPictureFormat", "${normalized.projectionKind.name}/${normalized.viewPackingKind.name}")
    }

    fun restoreAutomaticPictureFormat() {
        _uiState.value.currentItem?.let { item ->
            formatPreferenceStore.remove(item.id)
        }
        val sourceFormat = _uiState.value.pipeline.metadata.pictureFormat.copy(isUserOverride = false)
        setPictureFormat(sourceFormat)
    }

    fun beginEnterImmersiveTransition(
        environment: CinemaEnvironmentId? = null,
        appearance: EnvironmentAppearance? = null
    ): PlaybackPresentationTransition? {
        cancelSurfaceGesture()
        autoHideJob?.cancel()
        var created: PlaybackPresentationTransition? = null
        _uiState.update { cur ->
            created = null
            if (cur.presentationTransition != null) {
                return@update cur
            }
            val target = cur.presentation.enterImmersiveTarget() ?: return@update cur
            val chosenEnv = environment ?: cur.environment
            val chosenAppearance = appearance ?: cur.appearance
            val desc = EnvironmentSceneRegistry.descriptorFor(chosenEnv)
            val bounds = DockedPlacementBounds.forEnvironment(chosenEnv)
            val targetEnvContext = if (target == PlaybackPresentation.PANORAMA) {
                EnvironmentContext.None
            } else {
                EnvironmentContext.Active(
                    environment = chosenEnv,
                    effect = if (chosenEnv.supportsDarkAppearance) chosenAppearance else null
                )
            }
            val transition = PlaybackPresentationTransition(
                previousPresentation = cur.settledPresentation,
                targetPresentation = target,
                previousEnvironment = cur.environmentContext,
                targetEnvironment = targetEnvContext
            )
            created = transition
            cur.copy(
                environment = chosenEnv,
                appearance = chosenAppearance,
                cardEnvironment = if (chosenEnv.isCardEnvironment) chosenEnv else cur.cardEnvironment,
                dockedHeightMeters = bounds.defaultHeight,
                dockedDistanceMeters = bounds.defaultDistance,
                dockedElevationDegrees = bounds.defaultElevation,
                reflectionLod = desc?.reflectionSpec?.defaultReflectionLod ?: cur.reflectionLod,
                controlsVisible = false,
                activeMenu = PlayerMenuRoute.NONE,
                precisionTimelineExpanded = false,
                presentationTransition = transition,
                visualCutoverMayBegin = false,
                sourceRendererMayRelease = false,
                targetRendererMayBind = false
            )
        }
        created?.let { t ->
            controller.beginSurfaceHandoff(SurfaceOwnerKind.STAGE)
            transitionObserver?.onTransition(
                t.previousPresentation.name,
                t.targetPresentation.name,
                "beginEnterImmersive",
                t.targetEnvironment.environment?.name ?: "PANORAMA"
            )
        }
        return created
    }

    fun beginExitImmersiveTransition(): PlaybackPresentationTransition? {
        cancelSurfaceGesture()
        autoHideJob?.cancel()
        var created: PlaybackPresentationTransition? = null
        _uiState.update { cur ->
            created = null
            if (cur.presentationTransition != null) {
                return@update cur
            }
            val target = cur.presentation.exitImmersiveTarget() ?: return@update cur
            val transition = PlaybackPresentationTransition(
                previousPresentation = cur.settledPresentation,
                targetPresentation = target,
                previousEnvironment = cur.environmentContext,
                targetEnvironment = EnvironmentContext.None
            )
            created = transition
            cur.copy(
                controlsVisible = false,
                activeMenu = PlayerMenuRoute.NONE,
                precisionTimelineExpanded = false,
                presentationTransition = transition,
                visualCutoverMayBegin = false,
                sourceRendererMayRelease = false,
                targetRendererMayBind = false
            )
        }
        created?.let { t ->
            controller.beginSurfaceHandoff(SurfaceOwnerKind.WINDOW)
            transitionObserver?.onTransition(
                t.previousPresentation.name,
                t.targetPresentation.name,
                "beginExitImmersive",
                ""
            )
        }
        return created
    }

    fun allowPresentationSourceRendererRelease() {
        _uiState.update { cur ->
            if (cur.presentationTransition == null) cur else cur.copy(sourceRendererMayRelease = true)
        }
    }

    fun allowPresentationTargetRendererBinding() {
        _uiState.update { cur ->
            val transition = cur.presentationTransition ?: return@update cur
            cur.copy(
                presentation = transition.targetPresentation,
                sourceRendererMayRelease = true,
                targetRendererMayBind = true
            )
        }
    }

    fun beginPresentationVisualCutover() {
        _uiState.update { cur ->
            if (cur.presentationTransition == null) cur else cur.copy(visualCutoverMayBegin = true)
        }
    }

    fun commitPresentationTransition(restoreControlsIfPausedOrEnded: Boolean = false) {
        var committed: PlaybackPresentationTransition? = null
        _uiState.update { cur ->
            val transition = cur.presentationTransition ?: return@update cur
            committed = transition
            val showControls = restoreControlsIfPausedOrEnded && (
                cur.pipeline.status == PlaybackPipelineStatus.PAUSED ||
                    cur.pipeline.status == PlaybackPipelineStatus.ENDED
                )
            cur.copy(
                presentation = transition.targetPresentation,
                settledPresentation = transition.targetPresentation,
                environmentContext = transition.targetEnvironment,
                presentationTransition = null,
                visualCutoverMayBegin = true,
                sourceRendererMayRelease = false,
                targetRendererMayBind = true,
                controlsVisible = if (showControls) true else cur.controlsVisible
            )
        }
        committed?.let { t ->
            transitionObserver?.onTransition(
                t.previousPresentation.name,
                t.targetPresentation.name,
                "commitTransition",
                t.targetEnvironment.environment?.name.orEmpty()
            )
        }
    }

    fun rollbackPresentationTransition() {
        var rolledBack = false
        _uiState.update { cur ->
            rolledBack = false
            val transition = cur.presentationTransition ?: return@update cur
            rolledBack = true
            cur.copy(
                presentation = transition.previousPresentation,
                settledPresentation = transition.previousPresentation,
                environmentContext = transition.previousEnvironment,
                presentationTransition = null,
                visualCutoverMayBegin = true,
                sourceRendererMayRelease = false,
                targetRendererMayBind = true
            )
        }
        if (rolledBack) {
            controller.cancelSurfaceHandoff()
        }
    }

    fun enterImmersive(environment: CinemaEnvironmentId? = null): PlaybackPresentation {
        cancelSurfaceGesture()
        val cur = _uiState.value
        val target = cur.presentation.enterImmersiveTarget() ?: cur.presentation
        val chosenEnv = environment ?: cur.environment
        val desc = EnvironmentSceneRegistry.descriptorFor(chosenEnv)
        val bounds = DockedPlacementBounds.forEnvironment(chosenEnv)
        val envCtx = if (target == PlaybackPresentation.PANORAMA) {
            EnvironmentContext.None
        } else {
            EnvironmentContext.Active(
                environment = chosenEnv,
                effect = if (chosenEnv.supportsDarkAppearance) cur.appearance else null
            )
        }
        _uiState.update { state ->
            state.copy(
                presentation = target,
                settledPresentation = target,
                presentationTransition = null,
                visualCutoverMayBegin = true,
                sourceRendererMayRelease = false,
                targetRendererMayBind = true,
                environmentContext = envCtx,
                environment = chosenEnv,
                cardEnvironment = if (chosenEnv.isCardEnvironment) chosenEnv else state.cardEnvironment,
                dockedHeightMeters = bounds.defaultHeight,
                dockedDistanceMeters = bounds.defaultDistance,
                dockedElevationDegrees = bounds.defaultElevation,
                reflectionLod = desc?.reflectionSpec?.defaultReflectionLod ?: state.reflectionLod,
                activeMenu = PlayerMenuRoute.NONE
            )
        }
        transitionObserver?.onTransition(cur.presentation.name, target.name, "enterImmersive", chosenEnv.name)
        return target
    }

    fun exitImmersive(): PlaybackPresentation {
        cancelSurfaceGesture()
        val cur = _uiState.value
        val target = cur.presentation.exitImmersiveTarget() ?: PlaybackPresentation.WINDOW
        _uiState.update { state ->
            state.copy(
                presentation = target,
                settledPresentation = target,
                presentationTransition = null,
                visualCutoverMayBegin = true,
                sourceRendererMayRelease = false,
                targetRendererMayBind = true,
                environmentContext = EnvironmentContext.None,
                activeMenu = PlayerMenuRoute.NONE
            )
        }
        transitionObserver?.onTransition(cur.presentation.name, target.name, "exitImmersive", "")
        return target
    }

    fun setEnvironment(env: CinemaEnvironmentId) {
        val desc = EnvironmentSceneRegistry.descriptorFor(env)
        val bounds = DockedPlacementBounds.forEnvironment(env)
        _uiState.update { state ->
            state.copy(
                environment = env,
                cardEnvironment = if (env.isCardEnvironment) env else state.cardEnvironment,
                dockedHeightMeters = bounds.defaultHeight,
                dockedDistanceMeters = bounds.defaultDistance,
                dockedElevationDegrees = bounds.defaultElevation,
                reflectionLod = desc?.reflectionSpec?.defaultReflectionLod ?: state.reflectionLod
            )
        }
    }

    fun setCardEnvironment(env: CinemaEnvironmentId) {
        if (!env.isCardEnvironment) return
        _uiState.value = _uiState.value.copy(cardEnvironment = env)
    }

    fun updateDockedPlacement(heightMeters: Float, distanceMeters: Float, elevationDegrees: Float) {
        val bounds = DockedPlacementBounds.forEnvironment(_uiState.value.environment)
        _uiState.value = _uiState.value.copy(
            dockedHeightMeters = heightMeters.coerceIn(bounds.heightRange.start, bounds.heightRange.endInclusive),
            dockedDistanceMeters = distanceMeters.coerceIn(bounds.distanceRange.start, bounds.distanceRange.endInclusive),
            dockedElevationDegrees = elevationDegrees.coerceIn(bounds.elevationRange.start, bounds.elevationRange.endInclusive)
        )
    }

    fun resetDockedPlacement() {
        val bounds = DockedPlacementBounds.forEnvironment(_uiState.value.environment)
        _uiState.value = _uiState.value.copy(
            dockedHeightMeters = bounds.defaultHeight,
            dockedDistanceMeters = bounds.defaultDistance,
            dockedElevationDegrees = bounds.defaultElevation
        )
    }

    fun setAutoHideSeconds(seconds: Int) {
        _uiState.value = _uiState.value.copy(autoHideSeconds = seconds.coerceAtLeast(0))
        if (seconds <= 0) autoHideJob?.cancel() else scheduleControlsAutoHide()
    }

    fun setPlaybackShortcutsEnabled(enabled: Boolean) {
        _uiState.value = _uiState.value.copy(
            playbackShortcutsEnabled = enabled,
            precisionTimelineExpanded = if (enabled) _uiState.value.precisionTimelineExpanded else false
        )
        if (!enabled) {
            cancelSurfaceGesture()
        }
    }

    fun setHoldPlaybackSpeed(speed: Float) {
        _uiState.value = _uiState.value.copy(
            holdPlaybackSpeed = speed.coerceIn(0.25f, 5.0f)
        )
    }

    fun beginSurfaceGesture(owner: UUID): Boolean {
        val current = _uiState.value
        if (current.presentationTransition != null) {
            return false
        }
        if (current.presentation == PlaybackPresentation.DOCKED && current.externalSession != null) {
            return false
        }
        return synchronized(surfaceGestureLock) {
            val accepted = surfaceGestureController.begin(owner)
            syncSurfaceGestureStateLocked()
            accepted
        }
    }

    fun updateSurfaceGesture(horizontalTranslation: Double, verticalTranslation: Double = 0.0, owner: UUID) {
        synchronized(surfaceGestureLock) {
            surfaceGestureController.update(horizontalTranslation, verticalTranslation, owner)
            syncSurfaceGestureStateLocked()
        }
    }

    fun endSurfaceGesture(owner: UUID) {
        synchronized(surfaceGestureLock) {
            surfaceGestureController.end(owner)
            syncSurfaceGestureStateLocked()
        }
    }

    fun cancelSurfaceGesture(owner: UUID) {
        synchronized(surfaceGestureLock) {
            surfaceGestureController.cancel(owner)
            syncSurfaceGestureStateLocked()
        }
    }

    fun cancelSurfaceGesture() {
        synchronized(surfaceGestureLock) {
            surfaceGestureController.cancel()
            syncSurfaceGestureStateLocked()
        }
    }

    private fun advanceSurfaceGestureToNow() {
        synchronized(surfaceGestureLock) {
            surfaceGestureController.advanceToNow()
            syncSurfaceGestureStateLocked()
        }
    }

    private fun syncSurfaceGestureStateLocked() {
        val preview = surfaceGestureController.preview
        val phase = surfaceGestureController.phase
        _uiState.update { cur ->
            if (cur.surfaceGesturePreview == preview && cur.surfaceGesturePhase == phase) {
                cur
            } else {
                cur.copy(surfaceGesturePreview = preview, surfaceGesturePhase = phase)
            }
        }
        surfaceGestureTimerJob?.cancel()
        val deadline = surfaceGestureController.deadlineSeconds
        if (deadline != null) {
            val remainingMs = ((deadline - surfaceGestureClock()) * 1000.0).toLong().coerceAtLeast(1L)
            surfaceGestureTimerJob = scope.launch {
                delay(remainingMs)
                advanceSurfaceGestureToNow()
            }
        } else {
            surfaceGestureTimerJob = null
        }
    }

    fun setAppearance(appearance: EnvironmentAppearance) {
        _uiState.value = _uiState.value.copy(appearance = appearance)
    }

    fun setReflectionTuning(lod: Float, gain: Float) {
        _uiState.value = _uiState.value.copy(
            reflectionLod = lod.coerceIn(0f, 7f),
            reflectionGain = gain.coerceIn(0f, 1.5f)
        )
    }

    fun summonControls() {
        cancelSurfaceGesture()
        _uiState.update { it.copy(controlsVisible = true) }
        scheduleControlsAutoHide()
    }

    fun toggleControls() {
        val current = _uiState.value
        if (current.controlsVisible) {
            if (!current.isPlaybackLocked) {
                hideControls()
            }
        } else {
            summonControls()
        }
    }

    fun handleImmersiveSurfaceTap() {
        val current = _uiState.value
        if (current.presentationTransition != null) return
        if (!current.presentation.usesImmersiveStage) return
        if (current.presentation == PlaybackPresentation.DOCKED && current.externalSession != null) return
        if (current.controlsVisible && current.activeMenu != PlayerMenuRoute.NONE) {
            openMenu(PlayerMenuRoute.NONE)
            return
        }
        toggleControls()
    }

    fun hideControls() {
        autoHideJob?.cancel()
        _uiState.update {
            it.copy(
                controlsVisible = false,
                activeMenu = PlayerMenuRoute.NONE,
                precisionTimelineExpanded = false
            )
        }
    }

    fun togglePrecisionTimeline() {
        val current = _uiState.value
        val next = !current.precisionTimelineExpanded
        if (next && !current.playbackShortcutsEnabled) {
            return
        }
        _uiState.update {
            it.copy(
                controlsVisible = true,
                precisionTimelineExpanded = next,
                activeMenu = PlayerMenuRoute.NONE
            )
        }
        if (!next) scheduleControlsAutoHide() else autoHideJob?.cancel()
    }

    fun openMenu(route: PlayerMenuRoute) {
        _uiState.update { it.copy(controlsVisible = true, activeMenu = route) }
        if (route == PlayerMenuRoute.NONE) scheduleControlsAutoHide() else autoHideJob?.cancel()
    }

    fun attachSurface(owner: SurfaceOwnerKind, surface: Surface) {
        val previousOwner = activeOwner
        activeSurface = surface
        activeOwner = owner
        if (owner == SurfaceOwnerKind.STAGE && previousOwner != SurfaceOwnerKind.STAGE) {
            _uiState.update { it.copy(windowRigGeneration = it.windowRigGeneration + 1L) }
        }
        val ext = _uiState.value.externalSession
        if (ext != null) {
            _uiState.update { cur ->
                if (cur.pipeline.surfaceOwner == owner) {
                    cur
                } else {
                    cur.copy(pipeline = cur.pipeline.copy(surfaceOwner = owner))
                }
            }
            ext.onSurfaceReadyWithOwner?.invoke(owner, surface) ?: ext.onSurfaceReady(surface)
        } else {
            controller.attachOutputSurface(owner, surface)
        }
    }

    fun refreshPausedFrameIfNeeded() {
        if (_uiState.value.externalSession == null) {
            controller.refreshPausedFrameIfNeeded()
        }
    }

    fun detachSurface(owner: SurfaceOwnerKind, surface: Surface? = null) {
        if (activeOwner != owner) {
            return
        }
        if (surface != null && activeSurface != null && activeSurface !== surface) {
            return
        }
        activeSurface = null
        activeOwner = SurfaceOwnerKind.NONE
        val ext = _uiState.value.externalSession
        if (ext != null) {
            _uiState.update { cur ->
                if (cur.pipeline.surfaceOwner == SurfaceOwnerKind.NONE) {
                    cur
                } else {
                    cur.copy(pipeline = cur.pipeline.copy(surfaceOwner = SurfaceOwnerKind.NONE))
                }
            }
            ext.onSurfaceDetachedWithOwner?.invoke(owner) ?: ext.onSurfaceDetached()
        } else {
            controller.detachOutputSurface(owner, surface)
        }
    }

    fun attachSpatialAudioEntity(entity: Entity?, activityContext: Context? = null) {
        controller.attachSpatialAudioTarget(entity, activityContext)
    }

    fun detachSpatialAudioEntity(entity: Entity) {
        controller.detachSpatialAudioTarget(entity)
    }

    fun reportServerCertificateChanged(host: String, previousFingerprint: String, observedFingerprint: String) {
        controller.pause()
        val snap = controller.snapshot.value
        _uiState.update {
            it.copy(
                controlsVisible = true,
                pipeline = snap,
                activeIssue = PlaybackUserVisibleIssue.ServerCertificateChanged(
                    host = host,
                    previousFingerprint = previousFingerprint,
                    observedFingerprint = observedFingerprint
                )
            )
        }
    }

    fun reportIssue(issue: PlaybackUserVisibleIssue) {
        if (issue.locksPlaybackUntilStopped) {
            controller.pause()
        }
        val snap = controller.snapshot.value
        _uiState.update { it.copy(controlsVisible = true, pipeline = snap, activeIssue = issue) }
    }

    fun dismissIssue() {
        _uiState.update { cur ->
            val issue = cur.activeIssue ?: return@update cur
            if (issue.locksPlaybackUntilStopped) cur else cur.copy(activeIssue = null)
        }
    }

    fun flushViewingProgress(isBackground: Boolean = false) {
        val item = _uiState.value.currentItem ?: return
        val snap = controller.snapshot.value
        if (isBackground) {
            captureCurrentArtworkIfEligible(item, snap)
        }
        if (item.viewingStateAuthority == ViewingStateAuthority.ENCHRON_PERSISTENCE) {
            persistCurrentViewingState(item, snap, endedNaturally = isNaturalEndSnapshot(snap))
        } else if (isBackground) {
            reportImmediateMediaServerProgress(
                item = item,
                snap = snap,
                isPaused = true,
                event = PlaybackProgressEventName.PAUSE
            )
        }
    }

    private fun issueForPipelineFailure(snap: PlaybackPipelineSnapshot): PlaybackUserVisibleIssue {
        val title = when (snap.failureKind) {
            PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE -> "Cannot play this video"
            PlaybackFailureKind.VIDEO_DECODE_FAILED -> "Video playback failed"
            PlaybackFailureKind.VIDEO_DECODER_STALLED -> "Video playback stalled"
            PlaybackFailureKind.NONE -> "Cannot play this video"
        }
        val fallbackDetail = when (snap.failureKind) {
            PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE -> "Video decoder unavailable"
            PlaybackFailureKind.VIDEO_DECODE_FAILED -> "Video decoder error"
            PlaybackFailureKind.VIDEO_DECODER_STALLED -> "Video decoder produced no frames"
            PlaybackFailureKind.NONE -> "Video decoder unavailable"
        }
        return PlaybackUserVisibleIssue.UnsupportedFormat(
            title = title,
            detail = snap.lastError ?: fallbackDetail
        )
    }

    fun stopPlayback(clearIssue: Boolean = true) {
        surfaceGestureGeneration.incrementAndGet()
        cancelSurfaceGesture()
        autoHideJob?.cancel()
        synchronized(loadingLock) {
            seekIndicationController.cancelAll()
            loadingStateMachine.clear()
            activeTechnicalSessionId = null
            activeSeekToken = null
            activeStarvationIncidentId = null
            lastHandledNaturalEndEpoch = -1L
        }
        finalizeActiveSessionBeforeTransition()
        synchronized(sessionLock) {
            lastViewingProgressPersistMs = Long.MIN_VALUE
            lastViewingProgressItemId = null
            lastViewingProgressPositionUs = Long.MIN_VALUE
            lastViewingProgressPaused = false
        }
        endExternalVideoSessionInternal()
        controller.stop()
        val snap = controller.snapshot.value
        _uiState.update {
            val preserveFailed = !clearIssue && it.pipeline.status == PlaybackPipelineStatus.FAILED
            it.copy(
                isActive = false,
                queue = emptyList(),
                currentQueueIndex = -1,
                presentation = PlaybackPresentation.WINDOW,
                settledPresentation = PlaybackPresentation.WINDOW,
                presentationTransition = null,
                visualCutoverMayBegin = true,
                sourceRendererMayRelease = false,
                targetRendererMayBind = true,
                environmentContext = EnvironmentContext.None,
                controlsVisible = true,
                precisionTimelineExpanded = false,
                surfaceGesturePreview = null,
                surfaceGesturePhase = PlaybackSurfaceGesturePhase.IDLE,
                activeMenu = PlayerMenuRoute.NONE,
                externalSession = null,
                activeIssue = if (clearIssue) null else it.activeIssue,
                loadingStage = null,
                isWaitingForData = false,
                endedRecoveryInFlight = false,
                pipeline = if (preserveFailed) it.pipeline else snap
            )
        }
    }

    fun resetCleanState() {
        val preservedAutoHide = _uiState.value.autoHideSeconds
        val preservedShortcuts = _uiState.value.playbackShortcutsEnabled
        val preservedHoldSpeed = _uiState.value.holdPlaybackSpeed
        val preservedEndBehavior = _uiState.value.endBehavior
        stopPlayback()
        viewingStateStore.clear()
        trackPreferenceStore.clear()
        formatPreferenceStore.clear()
        _uiState.value = PlaybackUiState(
            autoHideSeconds = preservedAutoHide,
            playbackShortcutsEnabled = preservedShortcuts,
            holdPlaybackSpeed = preservedHoldSpeed,
            endBehavior = preservedEndBehavior
        )
    }

    private fun resetSessionTracking(item: PlaybackQueueItem) {
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        synchronized(sessionLock) {
            actualPlaybackAccumulator.reset()
            lastObservedStatus = PlaybackPipelineStatus.IDLE
            reportingPhase = if (item.progressReporter != null || item.onPlaybackProgress != null) {
                ProgressReportingPhase.ARMED
            } else {
                ProgressReportingPhase.IDLE
            }
            nextPeriodicReportSeconds = PERIODIC_REPORT_INTERVAL_SECONDS
            launchConfigCompleted = false
            endedPersistHandled = false
            userSelectedSubtitleManually = false
            lastObservedPositionUs = 0L
            lastObservedDurationUs = 0L
            lastAccumulatorPositionUs = Long.MIN_VALUE
            lastViewingProgressPersistMs = Long.MIN_VALUE
            lastViewingProgressItemId = null
            lastViewingProgressPositionUs = Long.MIN_VALUE
            lastViewingProgressPaused = false
            externalSubtitleServerIndexes.clear()
        }
    }

    private fun finalizeActiveSessionBeforeTransition() {
        externalSubtitleJob?.cancel()
        externalSubtitleJob = null
        val item = _uiState.value.currentItem ?: return
        if (_uiState.value.externalSession != null) return
        val snap = controller.snapshot.value
        captureCurrentArtworkIfEligible(item, snap)
        if (item.viewingStateAuthority == ViewingStateAuthority.ENCHRON_PERSISTENCE) {
            val alreadyPersisted = synchronized(sessionLock) { endedPersistHandled }
            if (!alreadyPersisted) {
                persistCurrentViewingState(item, snap, endedNaturally = isNaturalEndSnapshot(snap))
            }
        }
        finishMediaServerReporting(item, snap)
    }

    private fun handlePipelineSnapshot(snap: PlaybackPipelineSnapshot) {
        val item = _uiState.value.currentItem ?: return
        if (_uiState.value.externalSession != null) return
        val nowSeconds = elapsedRealtimeMs() / 1000.0
        var transitionedToEnded = false
        var shouldStartReport = false
        var periodicDue = false
        var lifecycleEvent: PlaybackProgressEventName? = null
        var pausedForEvent = snap.status == PlaybackPipelineStatus.PAUSED
        synchronized(sessionLock) {
            if (snap.positionUs > 0L) lastObservedPositionUs = snap.positionUs
            if (snap.durationUs > 0L) lastObservedDurationUs = snap.durationUs
            val prevStatus = lastObservedStatus
            lastObservedStatus = snap.status
            val actualSec = if (snap.status == PlaybackPipelineStatus.RUNNING) {
                if (snap.positionUs != lastAccumulatorPositionUs) {
                    lastAccumulatorPositionUs = snap.positionUs
                    actualPlaybackAccumulator.record(
                        positionSeconds = snap.positionUs / 1_000_000.0,
                        atTimeSeconds = nowSeconds,
                        isPlaying = true,
                        playbackRate = snap.playbackRate.toDouble()
                    )
                } else {
                    actualPlaybackAccumulator.seconds
                }
            } else {
                if (prevStatus == PlaybackPipelineStatus.RUNNING) {
                    actualPlaybackAccumulator.markDiscontinuity()
                    lastAccumulatorPositionUs = Long.MIN_VALUE
                }
                actualPlaybackAccumulator.seconds
            }
            if (isNaturalEndSnapshot(snap) && prevStatus == PlaybackPipelineStatus.RUNNING) {
                transitionedToEnded = true
                endedPersistHandled = true
            }
            if (reportingPhase == ProgressReportingPhase.ARMED &&
                launchConfigCompleted &&
                snap.status == PlaybackPipelineStatus.RUNNING
            ) {
                reportingPhase = ProgressReportingPhase.ACTIVE
                shouldStartReport = true
            } else if (reportingPhase == ProgressReportingPhase.ACTIVE) {
                when {
                    snap.status == PlaybackPipelineStatus.PAUSED && prevStatus != PlaybackPipelineStatus.PAUSED -> {
                        lifecycleEvent = PlaybackProgressEventName.PAUSE
                        pausedForEvent = true
                    }
                    snap.status == PlaybackPipelineStatus.RUNNING && prevStatus == PlaybackPipelineStatus.PAUSED -> {
                        lifecycleEvent = PlaybackProgressEventName.UNPAUSE
                        pausedForEvent = false
                    }
                    actualSec >= nextPeriodicReportSeconds -> {
                        while (actualSec >= nextPeriodicReportSeconds) {
                            nextPeriodicReportSeconds += PERIODIC_REPORT_INTERVAL_SECONDS
                        }
                        periodicDue = true
                    }
                }
            }
        }
        if (shouldStartReport) {
            dispatchMediaServerStarted(item, snap)
        } else if (lifecycleEvent != null) {
            dispatchMediaServerProgress(item, snap, pausedForEvent, lifecycleEvent!!)
        } else if (periodicDue) {
            dispatchMediaServerProgress(item, snap, snap.status == PlaybackPipelineStatus.PAUSED, PlaybackProgressEventName.TIME_UPDATE)
        }
        if (transitionedToEnded) {
            if (item.viewingStateAuthority == ViewingStateAuthority.ENCHRON_PERSISTENCE) {
                persistCurrentViewingState(item, snap, endedNaturally = true)
            }
            finishMediaServerReporting(item, snap)
        }
    }

    private fun maybeStartMediaServerReporting(item: PlaybackQueueItem, snap: PlaybackPipelineSnapshot) {
        val shouldStart = synchronized(sessionLock) {
            if (reportingPhase == ProgressReportingPhase.ARMED &&
                launchConfigCompleted &&
                snap.status == PlaybackPipelineStatus.RUNNING
            ) {
                reportingPhase = ProgressReportingPhase.ACTIVE
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            dispatchMediaServerStarted(item, snap)
        }
    }

    private fun dispatchMediaServerStarted(item: PlaybackQueueItem, snap: PlaybackPipelineSnapshot) {
        val posUs = snap.positionUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedPositionUs }
        val durUs = snap.durationUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedDurationUs }
        val audioIdx = snap.selectedAudioStreamIndex.takeIf { it >= 0 }
        val subtitleIdx = resolvedReportedSubtitleIndex(snap.selectedSubtitleStreamIndex)
        item.progressReporter?.onStarted(
            positionUs = posUs,
            durationUs = durUs,
            isPaused = snap.status == PlaybackPipelineStatus.PAUSED,
            audioStreamIndex = audioIdx,
            subtitleStreamIndex = subtitleIdx
        ) ?: item.onPlaybackProgress?.invoke(posUs, durUs, snap.status == PlaybackPipelineStatus.PAUSED)
    }

    private fun dispatchMediaServerProgress(
        item: PlaybackQueueItem,
        snap: PlaybackPipelineSnapshot,
        isPaused: Boolean,
        event: PlaybackProgressEventName
    ) {
        val posUs = snap.positionUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedPositionUs }
        val durUs = snap.durationUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedDurationUs }
        val audioIdx = snap.selectedAudioStreamIndex.takeIf { it >= 0 }
        val subtitleIdx = resolvedReportedSubtitleIndex(snap.selectedSubtitleStreamIndex)
        item.progressReporter?.onProgress(
            positionUs = posUs,
            durationUs = durUs,
            isPaused = isPaused,
            audioStreamIndex = audioIdx,
            subtitleStreamIndex = subtitleIdx,
            event = event
        ) ?: item.onPlaybackProgress?.invoke(posUs, durUs, isPaused)
    }

    private fun reportImmediateMediaServerProgress(
        item: PlaybackQueueItem,
        snap: PlaybackPipelineSnapshot,
        isPaused: Boolean,
        event: PlaybackProgressEventName
    ) {
        val active = synchronized(sessionLock) { reportingPhase == ProgressReportingPhase.ACTIVE }
        if (!active) return
        dispatchMediaServerProgress(item, snap, isPaused, event)
    }

    private fun finishMediaServerReporting(item: PlaybackQueueItem, snap: PlaybackPipelineSnapshot) {
        val shouldFinish = synchronized(sessionLock) {
            if (reportingPhase == ProgressReportingPhase.ACTIVE ||
                (reportingPhase == ProgressReportingPhase.ARMED && launchConfigCompleted)
            ) {
                reportingPhase = ProgressReportingPhase.FINISHED
                true
            } else {
                false
            }
        }
        if (!shouldFinish) return
        val posUs = snap.positionUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedPositionUs }
        val durUs = snap.durationUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedDurationUs }
        item.progressReporter?.onStopped(posUs, durUs)
    }

    private fun resolvedReportedSubtitleIndex(localStreamIndex: Int): Int? {
        if (localStreamIndex < 0) return -1
        return synchronized(sessionLock) { externalSubtitleServerIndexes[localStreamIndex] } ?: localStreamIndex
    }

    internal fun isNaturalEndSnapshot(snap: PlaybackPipelineSnapshot): Boolean {
        if (snap.status == PlaybackPipelineStatus.ENDED) {
            return snap.endReason == PlaybackEndReason.NATURAL_COMPLETION
        }
        val dur = snap.durationUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedDurationUs }
        val pos = snap.positionUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedPositionUs }
        return dur > 0L && snap.status == PlaybackPipelineStatus.STOPPED && pos >= (dur - 500_000L).coerceAtLeast(0L)
    }

    private fun persistCurrentViewingState(
        item: PlaybackQueueItem,
        snap: PlaybackPipelineSnapshot,
        endedNaturally: Boolean
    ) {
        val statusEligible = snap.status == PlaybackPipelineStatus.RUNNING ||
            snap.status == PlaybackPipelineStatus.PAUSED ||
            snap.status == PlaybackPipelineStatus.STARVED ||
            snap.status == PlaybackPipelineStatus.FLUSHING ||
            endedNaturally
        if (!statusEligible) return
        val durUs = snap.durationUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedDurationUs }
        if (durUs <= 0L) return
        val posUs = snap.positionUs.takeIf { it > 0L } ?: synchronized(sessionLock) { lastObservedPositionUs }
        val actualSec = synchronized(sessionLock) { actualPlaybackAccumulator.seconds }
        viewingStateStore.applySessionEvidence(
            mediaId = item.id,
            evidence = PlaybackSessionEvidence(
                durationSeconds = durUs / 1_000_000.0,
                positionSeconds = posUs / 1_000_000.0,
                actualPlaybackSeconds = actualSec,
                endedNaturally = endedNaturally
            )
        )
    }

    private fun captureCurrentArtworkIfEligible(item: PlaybackQueueItem, snap: PlaybackPipelineSnapshot) {
        val callback = onSaveArtworkBitmap ?: return
        val artworkKey = item.artworkStorageKey?.takeIf { it.isNotBlank() } ?: return
        if (item.viewingStateAuthority != ViewingStateAuthority.ENCHRON_PERSISTENCE) return
        val eligibleStatus = snap.status == PlaybackPipelineStatus.RUNNING ||
            snap.status == PlaybackPipelineStatus.PAUSED ||
            snap.status == PlaybackPipelineStatus.STARVED
        if (!eligibleStatus) return
        val payload = controller.snapshotLatestKeyframeForThumbnail() ?: return
        scope.launch(Dispatchers.IO) {
            artworkCaptureMutex.withLock {
                val bitmap = VideoFrameThumbnailDecoder.decodeKeyframe(payload, MAX_ARTWORK_DIMENSION)
                if (bitmap != null) {
                    runCatching { callback(artworkKey, bitmap) }
                }
            }
        }
    }

    private fun startExternalSubtitlesIfPresent(item: PlaybackQueueItem) {
        if (item.externalSubtitles.isEmpty()) return
        val itemId = item.id
        externalSubtitleJob = scope.launch(Dispatchers.IO) {
            item.externalSubtitles.forEach { candidate ->
                val bytes = runCatching { candidate.loader() }.getOrNull() ?: return@forEach
                if (_uiState.value.currentItem?.id != itemId) return@launch
                val beforeIds = controller.snapshot.value.metadata.subtitleTracks.map { it.streamIndex }.toSet()
                controller.addExternalSubtitle(
                    name = candidate.name,
                    format = candidate.format,
                    bytes = bytes,
                    language = candidate.language?.takeIf { it.isNotBlank() } ?: "und"
                )
                val afterTracks = controller.snapshot.value.metadata.subtitleTracks
                val added = afterTracks.firstOrNull { it.streamIndex !in beforeIds }
                if (added != null && candidate.serverStreamIndex != null) {
                    synchronized(sessionLock) {
                        externalSubtitleServerIndexes[added.streamIndex] = candidate.serverStreamIndex
                    }
                }
                val manual = synchronized(sessionLock) { userSelectedSubtitleManually }
                if (!manual) {
                    applySubtitlePreference(item)
                }
                syncPipelineSnapshot()
            }
        }
    }

    private fun applySeriesTrackPreferences(item: PlaybackQueueItem) {
        val pref = item.seriesScopeKey?.let { trackPreferenceStore.get(it) }
        val meta = controller.snapshot.value.metadata
        if (pref != null && (!pref.preferredAudioLanguage.isNullOrBlank() || !pref.preferredAudioTitle.isNullOrBlank())) {
            val match = matchAudioTrack(meta.audioTracks, pref)
            if (match != null) {
                controller.selectAudioTrack(match.streamIndex)
            }
        } else if (item.serverDefaultAudioIndex != null) {
            val serverDefault = meta.audioTracks.firstOrNull { it.streamIndex == item.serverDefaultAudioIndex }
            if (serverDefault != null) {
                controller.selectAudioTrack(serverDefault.streamIndex)
            }
        }
        applySubtitlePreference(item)
    }

    private fun applySubtitlePreference(item: PlaybackQueueItem) {
        val pref = item.seriesScopeKey?.let { trackPreferenceStore.get(it) }
        val meta = controller.snapshot.value.metadata
        if (pref != null) {
            if (pref.subtitlesDisabled) {
                controller.selectSubtitleTrack(null)
                return
            }
            if (!pref.preferredSubtitleLanguage.isNullOrBlank() || !pref.preferredSubtitleTitle.isNullOrBlank()) {
                val match = matchSubtitleTrack(meta.subtitleTracks, pref)
                if (match != null) {
                    controller.selectSubtitleTrack(match.streamIndex)
                }
                return
            }
        }
        val serverDefaultSub = item.serverDefaultSubtitleIndex
        if (serverDefaultSub != null) {
            if (serverDefaultSub < 0) {
                controller.selectSubtitleTrack(null)
            } else {
                val externalLocal = synchronized(sessionLock) {
                    externalSubtitleServerIndexes.entries.firstOrNull { it.value == serverDefaultSub }?.key
                }
                val match = meta.subtitleTracks.firstOrNull { it.streamIndex == (externalLocal ?: serverDefaultSub) }
                if (match != null) {
                    controller.selectSubtitleTrack(match.streamIndex)
                }
            }
        }
    }

    private fun normalizeLang(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return if (cleaned == "und" || cleaned == "unknown") null else cleaned
    }

    private fun normalizeLabel(raw: String?): String? {
        return raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    }

    private fun matchAudioTrack(
        tracks: List<PlaybackTrackDescriptor>,
        pref: TrackPreferenceRecord
    ): PlaybackTrackDescriptor? {
        if (tracks.isEmpty()) return null
        val targetLang = normalizeLang(pref.preferredAudioLanguage)
        val targetTitle = normalizeLabel(pref.preferredAudioTitle)
        val targetCodec = normalizeLabel(pref.preferredAudioCodec)
        val targetChannels = pref.preferredAudioChannels
        val pool = when {
            targetLang != null -> tracks.filter { normalizeLang(it.language) == targetLang }.ifEmpty {
                if (targetTitle != null) tracks.filter { normalizeLabel(it.title) == targetTitle } else emptyList()
            }
            targetTitle != null -> tracks.filter { normalizeLabel(it.title) == targetTitle }
            else -> emptyList()
        }
        if (pool.isEmpty()) return null
        return pool.withIndex().maxByOrNull { (idx, track) ->
            var score = 0
            if (targetTitle != null && normalizeLabel(track.title) == targetTitle) score += 8
            if (targetChannels != null && track.channels == targetChannels) score += 4
            if (targetCodec != null && normalizeLabel(track.codecName) == targetCodec) score += 2
            score * 1024 - idx
        }?.value
    }

    private fun matchSubtitleTrack(
        tracks: List<PlaybackTrackDescriptor>,
        pref: TrackPreferenceRecord
    ): PlaybackTrackDescriptor? {
        if (tracks.isEmpty()) return null
        val targetLang = normalizeLang(pref.preferredSubtitleLanguage)
        val targetTitle = normalizeLabel(pref.preferredSubtitleTitle)
        val scopedByOrigin = pref.preferredSubtitleIsExternal?.let { wantExternal ->
            tracks.filter { it.isExternal == wantExternal }.ifEmpty { tracks }
        } ?: tracks
        val pool = when {
            targetLang != null -> scopedByOrigin.filter { normalizeLang(it.language) == targetLang }.ifEmpty {
                if (targetTitle != null) scopedByOrigin.filter { normalizeLabel(it.title) == targetTitle } else emptyList()
            }
            targetTitle != null -> scopedByOrigin.filter { normalizeLabel(it.title) == targetTitle }
            else -> emptyList()
        }
        if (pool.isEmpty()) return null
        return pool.withIndex().maxByOrNull { (idx, track) ->
            var score = 0
            if (targetTitle != null && normalizeLabel(track.title) == targetTitle) score += 8
            if (track.isDefault) score += 1
            score * 1024 - idx
        }?.value
    }

    private fun scheduleControlsAutoHide() {
        autoHideJob?.cancel()
        val seconds = _uiState.value.autoHideSeconds
        if (seconds <= 0) return
        autoHideJob = scope.launch {
            delay(seconds * 1_000L)
            _uiState.update { st ->
                if (st.isActive &&
                    st.autoHideSeconds > 0 &&
                    st.activeMenu == PlayerMenuRoute.NONE &&
                    !st.precisionTimelineExpanded &&
                    !st.isPlaybackLocked &&
                    st.pipeline.status.name == "RUNNING"
                ) {
                    st.copy(controlsVisible = false)
                } else {
                    st
                }
            }
        }
    }

    companion object {
        const val CONTROLS_AUTO_HIDE_MS: Long = 8_000L
        const val PERIODIC_REPORT_INTERVAL_SECONDS: Double = 10.0
        private const val VIEWING_PROGRESS_PERSIST_INTERVAL_MS: Long = 5_000L
        private const val MAX_ARTWORK_DIMENSION: Int = 640

        @Volatile
        var transitionObserver: PresentationTransitionObserver? = null

        fun resolveEpisodeSwitchPresentation(
            currentPresentation: PlaybackPresentation,
            targetIsPanoramic: Boolean
        ): PlaybackPresentation {
            val targetFamily = if (targetIsPanoramic) {
                PresentationContentFamily.PANORAMIC
            } else {
                PresentationContentFamily.FLAT
            }
            if (currentPresentation.contentFamily == targetFamily) {
                return currentPresentation
            }
            return when (targetFamily) {
                PresentationContentFamily.FLAT -> PlaybackPresentation.WINDOW
                PresentationContentFamily.PANORAMIC -> PlaybackPresentation.PORTAL
            }
        }
    }
}
