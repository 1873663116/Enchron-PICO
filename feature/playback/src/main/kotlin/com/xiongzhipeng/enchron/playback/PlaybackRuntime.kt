package com.xiongzhipeng.enchron.playback

import android.content.Context
import android.view.Surface
import com.pico.spatial.core.ecs.Entity
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackFailureKind
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.PlaybackSessionController
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.SubtitleTrackOutcome
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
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
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

fun interface PresentationTransitionObserver {
    fun onTransition(fromPresentation: String, toPresentation: String, stage: String, detail: String)
}

class PlaybackRuntime(
    context: Context? = null,
    storageDir: File? = null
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
            get() = when (_uiState.value.pipeline.status) {
                PlaybackPipelineStatus.RUNNING -> PlaybackProductLifecycle.PLAYING
                PlaybackPipelineStatus.PAUSED -> PlaybackProductLifecycle.PAUSED
                PlaybackPipelineStatus.PREPARING,
                PlaybackPipelineStatus.STARVED,
                PlaybackPipelineStatus.FLUSHING -> PlaybackProductLifecycle.LOADING
                PlaybackPipelineStatus.FAILED -> PlaybackProductLifecycle.FAILED
                PlaybackPipelineStatus.IDLE, PlaybackPipelineStatus.STOPPED -> PlaybackProductLifecycle.IDLE
            }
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
                return status == PlaybackPipelineStatus.RUNNING || status == PlaybackPipelineStatus.PAUSED
            }

        override fun togglePlaybackFromSurfaceGesture() {
            if (_uiState.value.isPlaybackLocked) return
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
            controller.seek(targetUs, pauseAfterSeek = !wasPlaying)
            syncPipelineSnapshot()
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
                val item = _uiState.value.currentItem
                if (item != null && snap.durationUs > 0L && snap.positionUs > 0L) {
                    viewingStateStore.recordProgress(item.id, snap.positionUs, snap.durationUs)
                    item.onPlaybackProgress?.invoke(
                        snap.positionUs,
                        snap.durationUs,
                        snap.status.name == "PAUSED"
                    )
                }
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
        surfaceGestureGeneration.incrementAndGet()
        cancelSurfaceGesture()
        endExternalVideoSessionInternal()
        val item = items[startIndex]
        val savedResume = viewingStateStore.get(item.id)?.takeIf { !it.watched }?.positionUs ?: 0L
        val resumeUs = if (item.resumePositionUs > 0L) item.resumePositionUs else savedResume

        val opened = when {
            item.originKind == MediaOriginKind.LOCAL_BLURAY && !item.localPath.isNullOrBlank() ->
                controller.openBluRayPath(item.localPath, item.bluRayPlaylistId, autoPlay)
            item.byteSourceFactory != null ->
                controller.openByteSource(item.byteSourceFactory.invoke(), autoPlay, resumeUs)
            !item.localPath.isNullOrBlank() ->
                controller.openPath(item.localPath, autoPlay, resumeUs)
            else -> false
        }
        if (!opened) {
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

    fun flushViewingProgress() {
        val item = _uiState.value.currentItem ?: return
        val snap = controller.snapshot.value
        if (snap.durationUs > 0L && snap.positionUs > 0L) {
            viewingStateStore.recordProgress(item.id, snap.positionUs, snap.durationUs)
            item.onPlaybackProgress?.invoke(snap.positionUs, snap.durationUs, true)
        }
    }

    fun pause() {
        controller.pause()
        syncPipelineSnapshot()
        flushViewingProgress()
    }

    fun seekTo(targetUs: Long): Boolean {
        if (_uiState.value.isPlaybackLocked) return false
        if (!_uiState.value.precisionTimelineExpanded) {
            summonControls()
        }
        val ok = controller.seek(targetUs, pauseAfterSeek = false)
        syncPipelineSnapshot()
        return ok
    }

    fun seekPrecisionTo(targetUs: Long): Boolean {
        if (_uiState.value.isPlaybackLocked) return false
        val ok = controller.seek(targetUs, pauseAfterSeek = true)
        syncPipelineSnapshot()
        return ok
    }

    fun seekRelative(deltaUs: Long): Boolean {
        val target = (_uiState.value.pipeline.positionUs + deltaUs).coerceAtLeast(0L)
        return seekTo(target)
    }

    fun stepFrames(deltaFrames: Int) {
        if (_uiState.value.isPlaybackLocked) return
        controller.stepFrames(deltaFrames)
        syncPipelineSnapshot()
        summonControls()
    }

    fun setPlaybackRate(rate: Float) {
        if (_uiState.value.isPlaybackLocked) return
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
            val track = _uiState.value.pipeline.metadata.audioTracks.firstOrNull { it.streamIndex == streamIndex }
            if (item?.seriesScopeKey != null && track != null) {
                trackPreferenceStore.saveAudioPreference(item.seriesScopeKey, track.language, track.title)
            }
        }
        return ok
    }

    fun selectSubtitleTrack(streamIndex: Int?): SubtitleTrackOutcome {
        if (_uiState.value.isPlaybackLocked) return _uiState.value.pipeline.subtitleOutcome
        val outcome = controller.selectSubtitleTrack(streamIndex)
        syncPipelineSnapshot()
        val item = _uiState.value.currentItem
        if (item?.seriesScopeKey != null) {
            val track = streamIndex?.let { idx ->
                _uiState.value.pipeline.metadata.subtitleTracks.firstOrNull { it.streamIndex == idx }
            }
            trackPreferenceStore.saveSubtitlePreference(
                scopeKey = item.seriesScopeKey,
                language = track?.language,
                title = track?.title,
                disabled = streamIndex == null || streamIndex < 0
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
        cancelSurfaceGesture()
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
        cancelSurfaceGesture()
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
        val current = _uiState.value
        val next = !current.precisionTimelineExpanded
        if (next && !current.playbackShortcutsEnabled) {
            return
        }
        _uiState.value = current.copy(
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

    fun stopPlayback() {
        surfaceGestureGeneration.incrementAndGet()
        cancelSurfaceGesture()
        autoHideJob?.cancel()
        flushViewingProgress()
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
                surfaceGesturePreview = null,
                surfaceGesturePhase = PlaybackSurfaceGesturePhase.IDLE,
                activeMenu = PlayerMenuRoute.NONE,
                externalSession = null,
                activeIssue = null,
                pipeline = snap
            )
        }
    }

    fun resetCleanState() {
        val preservedAutoHide = _uiState.value.autoHideSeconds
        val preservedShortcuts = _uiState.value.playbackShortcutsEnabled
        val preservedHoldSpeed = _uiState.value.holdPlaybackSpeed
        stopPlayback()
        viewingStateStore.clear()
        trackPreferenceStore.clear()
        formatPreferenceStore.clear()
        _uiState.value = PlaybackUiState(
            autoHideSeconds = preservedAutoHide,
            playbackShortcutsEnabled = preservedShortcuts,
            holdPlaybackSpeed = preservedHoldSpeed
        )
    }

    private fun applySeriesTrackPreferences(item: PlaybackQueueItem) {
        val scopeKey = item.seriesScopeKey ?: return
        val pref = trackPreferenceStore.get(scopeKey) ?: return
        val meta = controller.snapshot.value.metadata
        if (!pref.preferredAudioLanguage.isNullOrBlank()) {
            val match = meta.audioTracks.firstOrNull {
                it.language.equals(pref.preferredAudioLanguage, ignoreCase = true) &&
                    (pref.preferredAudioTitle.isNullOrBlank() || it.title.equals(pref.preferredAudioTitle, ignoreCase = true))
            } ?: meta.audioTracks.firstOrNull {
                it.language.equals(pref.preferredAudioLanguage, ignoreCase = true)
            }
            if (match != null) {
                controller.selectAudioTrack(match.streamIndex)
            }
        }
        if (pref.subtitlesDisabled) {
            controller.selectSubtitleTrack(null)
        } else if (!pref.preferredSubtitleLanguage.isNullOrBlank()) {
            val match = meta.subtitleTracks.firstOrNull {
                it.language.equals(pref.preferredSubtitleLanguage, ignoreCase = true) &&
                    (pref.preferredSubtitleTitle.isNullOrBlank() || it.title.equals(pref.preferredSubtitleTitle, ignoreCase = true))
            } ?: meta.subtitleTracks.firstOrNull {
                it.language.equals(pref.preferredSubtitleLanguage, ignoreCase = true)
            }
            if (match != null) {
                controller.selectSubtitleTrack(match.streamIndex)
            }
        }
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
