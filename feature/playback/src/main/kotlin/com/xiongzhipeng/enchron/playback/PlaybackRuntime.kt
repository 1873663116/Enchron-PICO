package com.xiongzhipeng.enchron.playback

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.Surface
import com.pico.spatial.core.ecs.Entity
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackFailureKind
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

fun interface PresentationTransitionObserver {
    fun onTransition(fromPresentation: String, toPresentation: String, stage: String, detail: String)
}

private enum class ProgressReportingPhase {
    IDLE,
    ARMED,
    ACTIVE,
    FINISHED
}

class PlaybackRuntime(
    context: Context? = null,
    storageDir: File? = null,
    private val onSaveArtworkBitmap: ((String, Bitmap) -> Unit)? = null
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val controller = PlaybackSessionController(containerContext = context)
    val viewingStateStore = ViewingStateStore(storageDir?.let { File(it, "viewing_state.json") })
    val trackPreferenceStore = TrackPreferenceStore(storageDir?.let { File(it, "track_preferences.json") })
    val formatPreferenceStore = FormatPreferenceStore(storageDir?.let { File(it, "format_preferences.json") })

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    val subtitleFrame: StateFlow<SubtitleOverlayFrame?> = controller.subtitleFrame

    fun currentPipelineSnapshot() = controller.snapshot.value

    private fun syncPipelineSnapshot() {
        val snap = controller.snapshot.value
        _uiState.update { it.copy(pipeline = snap) }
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
    private val externalSubtitleServerIndexes = HashMap<Int, Int>()
    private var externalSubtitleJob: Job? = null
    private val artworkCaptureMutex = Mutex()

    private var autoHideJob: Job? = null
    private var activeSurface: Surface? = null
    private var activeOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE

    init {
        scope.launch {
            controller.snapshot.collect { snap ->
                handlePipelineSnapshot(snap)
                if (snap.status == PlaybackPipelineStatus.FAILED && snap.failureKind != PlaybackFailureKind.NONE) {
                    _uiState.update { cur ->
                        cur.copy(
                            pipeline = snap,
                            controlsVisible = true,
                            activeIssue = PlaybackUserVisibleIssue.UnsupportedFormat(
                                title = "Cannot play this video",
                                detail = snap.lastError ?: "Video decoder unavailable"
                            )
                        )
                    }
                } else {
                    _uiState.update { it.copy(pipeline = snap) }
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

        val opened = when {
            item.originKind == MediaOriginKind.LOCAL_BLURAY && !item.localPath.isNullOrBlank() ->
                controller.openBluRayPath(item.localPath, item.bluRayPlaylistId, autoPlay, resumeUs)
            item.byteSourceFactory != null ->
                controller.openByteSource(item.byteSourceFactory.invoke(), autoPlay, resumeUs)
            !item.localPath.isNullOrBlank() ->
                controller.openPath(item.localPath, autoPlay, resumeUs)
            else -> false
        }
        if (!opened) {
            synchronized(sessionLock) {
                reportingPhase = ProgressReportingPhase.IDLE
                launchConfigCompleted = false
            }
            _uiState.value = _uiState.value.copy(
                activeIssue = PlaybackUserVisibleIssue.SourceUnavailable(
                    title = "Unable to open media",
                    detail = controller.snapshot.value.lastError ?: item.title
                )
            )
            return false
        }

        applySeriesTrackPreferences(item)
        formatPreferenceStore.get(item.id)?.let { saved ->
            val sourceFormat = controller.snapshot.value.metadata.pictureFormat
            controller.setPictureFormatOverride(saved.applyTo(sourceFormat))
        }
        val snap = controller.snapshot.value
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
            controlsVisible = true,
            activeMenu = PlayerMenuRoute.NONE,
            externalSession = null,
            activeIssue = null,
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
            controlsVisible = false,
            activeMenu = PlayerMenuRoute.NONE,
            externalSession = descriptor,
            activeIssue = null
        )
        activeSurface?.let { descriptor.onSurfaceReady(it) }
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
        runCatching { ext.onSurfaceDetached() }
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

    fun togglePlayPause() {
        if (_uiState.value.isPlaybackLocked) return
        controller.togglePlayPause()
        syncPipelineSnapshot()
        summonControls()
    }

    fun play() {
        if (_uiState.value.isPlaybackLocked) return
        controller.play()
        syncPipelineSnapshot()
    }

    fun pause() {
        controller.pause()
        syncPipelineSnapshot()
    }

    fun seekTo(targetUs: Long): Boolean {
        if (_uiState.value.isPlaybackLocked) return false
        summonControls()
        synchronized(sessionLock) {
            actualPlaybackAccumulator.markDiscontinuity()
            lastAccumulatorPositionUs = Long.MIN_VALUE
        }
        val ok = controller.seek(targetUs)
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

    fun seekRelative(deltaUs: Long): Boolean {
        val target = (_uiState.value.pipeline.positionUs + deltaUs).coerceAtLeast(0L)
        return seekTo(target)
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
        _uiState.value = _uiState.value.copy(presentation = next, pipeline = controller.snapshot.value)
        transitionObserver?.onTransition(cur.name, next.name, "setPictureFormat", "${normalized.projectionKind.name}/${normalized.viewPackingKind.name}")
    }

    fun restoreAutomaticPictureFormat() {
        _uiState.value.currentItem?.let { item ->
            formatPreferenceStore.remove(item.id)
        }
        val sourceFormat = _uiState.value.pipeline.metadata.pictureFormat.copy(isUserOverride = false)
        setPictureFormat(sourceFormat)
    }

    fun enterImmersive(environment: CinemaEnvironmentId? = null): PlaybackPresentation {
        val cur = _uiState.value
        val target = cur.presentation.enterImmersiveTarget() ?: cur.presentation
        val chosenEnv = environment ?: cur.environment
        val desc = EnvironmentSceneRegistry.descriptorFor(chosenEnv)
        val bounds = DockedPlacementBounds.forEnvironment(chosenEnv)
        _uiState.value = cur.copy(
            presentation = target,
            environment = chosenEnv,
            cardEnvironment = if (chosenEnv.isCardEnvironment) chosenEnv else cur.cardEnvironment,
            dockedHeightMeters = bounds.defaultHeight,
            dockedDistanceMeters = bounds.defaultDistance,
            dockedElevationDegrees = bounds.defaultElevation,
            reflectionLod = desc?.reflectionSpec?.defaultReflectionLod ?: cur.reflectionLod,
            activeMenu = PlayerMenuRoute.NONE
        )
        transitionObserver?.onTransition(cur.presentation.name, target.name, "enterImmersive", chosenEnv.name)
        return target
    }

    fun exitImmersive(): PlaybackPresentation {
        val cur = _uiState.value
        val target = cur.presentation.exitImmersiveTarget() ?: PlaybackPresentation.WINDOW
        _uiState.value = cur.copy(
            presentation = target,
            activeMenu = PlayerMenuRoute.NONE
        )
        transitionObserver?.onTransition(cur.presentation.name, target.name, "exitImmersive", "")
        return target
    }

    fun setEnvironment(env: CinemaEnvironmentId) {
        val desc = EnvironmentSceneRegistry.descriptorFor(env)
        val bounds = DockedPlacementBounds.forEnvironment(env)
        _uiState.value = _uiState.value.copy(
            environment = env,
            cardEnvironment = if (env.isCardEnvironment) env else _uiState.value.cardEnvironment,
            dockedHeightMeters = bounds.defaultHeight,
            dockedDistanceMeters = bounds.defaultDistance,
            dockedElevationDegrees = bounds.defaultElevation,
            reflectionLod = desc?.reflectionSpec?.defaultReflectionLod ?: _uiState.value.reflectionLod
        )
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
        _uiState.value = _uiState.value.copy(controlsVisible = true)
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
        _uiState.value = _uiState.value.copy(
            controlsVisible = false,
            activeMenu = PlayerMenuRoute.NONE,
            precisionTimelineExpanded = false
        )
    }

    fun togglePrecisionTimeline() {
        val next = !_uiState.value.precisionTimelineExpanded
        _uiState.value = _uiState.value.copy(
            controlsVisible = true,
            precisionTimelineExpanded = next,
            activeMenu = PlayerMenuRoute.NONE
        )
        if (!next) scheduleControlsAutoHide() else autoHideJob?.cancel()
    }

    fun openMenu(route: PlayerMenuRoute) {
        _uiState.value = _uiState.value.copy(controlsVisible = true, activeMenu = route)
        if (route == PlayerMenuRoute.NONE) scheduleControlsAutoHide() else autoHideJob?.cancel()
    }

    fun attachSurface(owner: SurfaceOwnerKind, surface: Surface) {
        activeSurface = surface
        activeOwner = owner
        val ext = _uiState.value.externalSession
        if (ext != null) {
            ext.onSurfaceReady(surface)
        } else {
            controller.attachOutputSurface(owner, surface)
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
            ext.onSurfaceDetached()
        } else {
            controller.detachOutputSurface(owner, surface)
        }
    }

    fun attachSpatialAudioEntity(entity: Entity?) {
        controller.attachSpatialAudioTarget(entity)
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

    fun stopPlayback() {
        autoHideJob?.cancel()
        finalizeActiveSessionBeforeTransition()
        endExternalVideoSessionInternal()
        controller.stop()
        val snap = controller.snapshot.value
        _uiState.update {
            it.copy(
                isActive = false,
                queue = emptyList(),
                currentQueueIndex = -1,
                presentation = PlaybackPresentation.WINDOW,
                controlsVisible = true,
                precisionTimelineExpanded = false,
                activeMenu = PlayerMenuRoute.NONE,
                externalSession = null,
                activeIssue = null,
                pipeline = snap
            )
        }
    }

    fun resetCleanState() {
        stopPlayback()
        viewingStateStore.clear()
        trackPreferenceStore.clear()
        formatPreferenceStore.clear()
        _uiState.value = PlaybackUiState()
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
        val nowSeconds = SystemClock.elapsedRealtime() / 1000.0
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

    private fun isNaturalEndSnapshot(snap: PlaybackPipelineSnapshot): Boolean {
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
            val st = _uiState.value
            if (st.isActive &&
                st.autoHideSeconds > 0 &&
                st.activeMenu == PlayerMenuRoute.NONE &&
                !st.precisionTimelineExpanded &&
                !st.isPlaybackLocked &&
                st.pipeline.status.name == "RUNNING"
            ) {
                _uiState.value = st.copy(controlsVisible = false)
            }
        }
    }

    companion object {
        const val CONTROLS_AUTO_HIDE_MS: Long = 8_000L
        const val PERIODIC_REPORT_INTERVAL_SECONDS: Double = 10.0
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
