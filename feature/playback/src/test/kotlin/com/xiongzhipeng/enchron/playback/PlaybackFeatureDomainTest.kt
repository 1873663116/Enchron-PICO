package com.xiongzhipeng.enchron.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.EOFException
import java.io.FileNotFoundException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.util.UUID

class PlaybackFeatureDomainTest {

    private class FakePlaybackRuntime : PlaybackRuntimePort {
        override var productLifecycle: PlaybackProductLifecycle = PlaybackProductLifecycle.IDLE
        override var playbackPosition: PlaybackPosition = PlaybackPosition()
        override var currentLaunchRequest: PlaybackLaunchRequest? = null
        override var activeSessionId: String? = null
        override var actualPlaybackSeconds: Double = 0.0
        override var didEndNaturally: Boolean = false
        override var availableAudioTracks: List<AudioTrackInfo> = emptyList()
        override var currentAudioTrackId: String? = null
        override var availableSubtitleTracks: List<SubtitleTrackInfo> = emptyList()
        override var currentSubtitleTrackId: String? = null
        private var _userVisibleIssue: PlaybackDomainIssue? = null
        override val userVisibleIssue: PlaybackDomainIssue? get() = _userVisibleIssue
        override var observationGeneration: Long = 0L
        override var onPlaybackObservation: ((PlaybackRuntimeObservation) -> Unit)? = null

        val openedRequests = mutableListOf<Triple<PlaybackLaunchRequest, Double, MediaFormat?>>()
        val preparedPausedRequests = mutableListOf<Triple<PlaybackLaunchRequest, Double, MediaFormat?>>()
        val setFormatCalls = mutableListOf<MediaFormat>()
        var useSourceFormatCalls = 0
        val selectedAudioHistory = mutableListOf<String>()
        val selectedSubtitleHistory = mutableListOf<String?>()
        var leaveReasons = mutableListOf<PlaybackLeaveReason>()
        var openHook: (suspend (PlaybackLaunchRequest, Double, MediaFormat?) -> Unit)? = null
        var setFormatHook: (suspend (MediaFormat) -> Unit)? = null
        var autoTransitionToPlayingOnOpen: Boolean = true

        override fun setUserVisibleIssue(issue: PlaybackDomainIssue?) {
            _userVisibleIssue = issue
        }

        override fun prepareForPlayback(request: PlaybackLaunchRequest) {
            observationGeneration += 1L
            currentLaunchRequest = request
            productLifecycle = PlaybackProductLifecycle.LOADING
        }

        override suspend fun open(request: PlaybackLaunchRequest, startTimeSeconds: Double, initialFormat: MediaFormat?) {
            openedRequests.add(Triple(request, startTimeSeconds, initialFormat))
            activeSessionId = "session-${openedRequests.size}"
            playbackPosition = PlaybackPosition(seconds = startTimeSeconds, duration = maxOf(playbackPosition.duration, 3600.0))
            openHook?.invoke(request, startTimeSeconds, initialFormat)
            if (autoTransitionToPlayingOnOpen) {
                productLifecycle = PlaybackProductLifecycle.PLAYING
                emit(PlaybackRuntimeObservationEvent.Lifecycle(PlaybackProductLifecycle.PLAYING))
            }
        }

        override suspend fun preparePaused(request: PlaybackLaunchRequest, startTimeSeconds: Double, initialFormat: MediaFormat?) {
            preparedPausedRequests.add(Triple(request, startTimeSeconds, initialFormat))
            activeSessionId = "paused-session-${preparedPausedRequests.size}"
            playbackPosition = PlaybackPosition(seconds = startTimeSeconds, duration = maxOf(playbackPosition.duration, 3600.0))
            productLifecycle = PlaybackProductLifecycle.PAUSED
        }

        override suspend fun setFormat(
            projection: PlaybackProjectionType,
            horizontalFieldOfViewDegrees: Int?,
            stereo: PlaybackStereoLayout,
            usesDolbyVisionFallback: Boolean
        ) {
            val fmt = MediaFormat.normalized(projection, horizontalFieldOfViewDegrees, stereo, usesDolbyVisionFallback)
            setFormatHook?.invoke(fmt)
            setFormatCalls.add(fmt)
        }

        override suspend fun useSourceFormat() {
            useSourceFormatCalls += 1
        }

        override suspend fun selectAudioTrack(track: AudioTrackInfo) {
            currentAudioTrackId = track.id
            selectedAudioHistory.add(track.id)
        }

        override suspend fun selectSubtitleTrack(track: SubtitleTrackInfo?) {
            currentSubtitleTrackId = track?.id
            selectedSubtitleHistory.add(track?.id)
        }

        override fun leavePlayback(reason: PlaybackLeaveReason) {
            leaveReasons.add(reason)
            productLifecycle = PlaybackProductLifecycle.IDLE
            activeSessionId = null
            currentLaunchRequest = null
            emit(PlaybackRuntimeObservationEvent.Stopped)
        }

        override fun stopForNextRequest() {
            activeSessionId = null
            productLifecycle = PlaybackProductLifecycle.IDLE
        }

        fun emit(event: PlaybackRuntimeObservationEvent, generationOverride: Long? = null) {
            onPlaybackObservation?.invoke(
                PlaybackRuntimeObservation(generationOverride ?: observationGeneration, event)
            )
        }
    }

    private class RecordingSessionReporter : PlaybackSessionReporting {
        val started = mutableListOf<PlaybackSessionReport>()
        val progressed = mutableListOf<Pair<PlaybackSessionReport, PlaybackProgressReason>>()
        val stopped = mutableListOf<PlaybackSessionReport>()

        override fun playbackStarted(report: PlaybackSessionReport) {
            started.add(report)
        }

        override fun playbackProgressed(report: PlaybackSessionReport, reason: PlaybackProgressReason) {
            progressed.add(report to reason)
        }

        override fun playbackStopped(report: PlaybackSessionReport) {
            stopped.add(report)
        }
    }

    private class FakeDriver(
        private val sessionId: String = "drv-1",
        private val failOpen: Boolean = false,
        private val closeGate: CompletableDeferred<Unit>? = null,
        private val failSubtitleIds: Set<String> = emptySet()
    ) : MediaSessionDriverPort {
        override var activeSessionId: String? = null
        override var onStatusChange: ((PlaybackProductLifecycle) -> Unit)? = null
        override var onDiagnosticsChange: ((PlaybackPosition) -> Unit)? = null
        override var onDeliveryContinuityChange: ((PlaybackDeliveryContinuityObservation) -> Unit)? = null
        override var onAcceptedVideoFormatRevisionChange: ((Long) -> Unit)? = null
        var closedCount = 0
        var abandonedCount = 0
        val addedSubtitles = mutableListOf<String>()

        override suspend fun open(request: PlaybackLaunchRequest): String {
            if (failOpen) throw IllegalStateException("open failed")
            activeSessionId = sessionId
            return sessionId
        }

        override suspend fun addExternalSubtitle(lease: ExternalSubtitleLease): List<SubtitleTrackInfo> {
            addedSubtitles.add(lease.id)
            if (lease.id in failSubtitleIds) throw IllegalStateException("subtitle load failed")
            return listOf(
                SubtitleTrackInfo(
                    id = "external.subtitle.${lease.id}.0",
                    languageCode = "en",
                    displayName = lease.displayName,
                    isExternal = true
                )
            )
        }

        override suspend fun close(clearSource: Boolean) {
            closeGate?.await()
            closedCount += 1
            activeSessionId = null
        }

        override fun abandon() {
            abandonedCount += 1
        }
    }

    private class FakeAudioSession : AudioSessionLifecyclePort {
        var activateCount = 0
        var deactivateCount = 0
        override suspend fun activateForMoviePlayback() {
            activateCount += 1
        }

        override suspend fun deactivate() {
            deactivateCount += 1
        }
    }

    private class FakeGestureRuntimeHost : GestureControllerRuntimeHost {
        override var observationGeneration: Long = 1L
        override var isStreamingPlayback: Boolean = false
        override var productLifecycle: PlaybackProductLifecycle = PlaybackProductLifecycle.PLAYING
        override var playbackPosition: PlaybackPosition = PlaybackPosition(seconds = 60.0, duration = 600.0)
        override var currentPlaybackRate: Double = 1.0
        override var surfaceTransportIsSettled: Boolean = true

        var toggleCount = 0
        val rateChanges = mutableListOf<Double>()
        val previewChanges = mutableListOf<Boolean>()
        val seeks = mutableListOf<Pair<Double, Boolean>>()
        var discardIntentCount = 0

        override fun togglePlaybackFromSurfaceGesture() {
            toggleCount += 1
            productLifecycle = if (productLifecycle == PlaybackProductLifecycle.PLAYING) {
                PlaybackProductLifecycle.PAUSED
            } else {
                PlaybackProductLifecycle.PLAYING
            }
        }

        override fun setRateFromSurfaceGesture(rate: Double) {
            currentPlaybackRate = rate
            rateChanges.add(rate)
        }

        override fun setSurfaceGestureSeekPreviewActive(active: Boolean) {
            previewChanges.add(active)
        }

        override fun seekFromSurfaceGesture(targetSeconds: Double, wasPlaying: Boolean) {
            seeks.add(targetSeconds to wasPlaying)
            playbackPosition = playbackPosition.copy(seconds = targetSeconds)
        }

        override fun discardSurfaceTransportIntent() {
            discardIntentCount += 1
        }
    }

    private fun versioned(hex: String, size: Long = 1000L, mtime: Long = 100L): VersionedMediaIdentity =
        VersionedMediaIdentity(
            mediaIdentity = MediaIdentityKey.local(hex),
            contentRevision = ContentRevisionKey.file(hex, size, mtime)
        )

    @Test
    fun playlistsKeepSeparateRequestsAndRetainTheirTransport() {
        val discUrl = "smb://nas/BDMV/Movie"
        val main = PlaybackLaunchRequest(
            sourceUrl = discUrl,
            contentSelection = PlaybackContentSelection.BluRayPlaylist(800, discUrl),
            displayName = "Main Feature"
        )
        val bonus = PlaybackLaunchRequest(
            sourceUrl = discUrl,
            contentSelection = PlaybackContentSelection.BluRayPlaylist(801, discUrl),
            displayName = "Bonus Feature"
        )
        assertNotEquals(main.id, bonus.id)
        assertNotEquals(main, bonus)
        assertEquals("$discUrl#bluray:800", main.id)
        assertEquals("$discUrl#bluray:801", bonus.id)

        val updated = main.updating(PlaybackLaunchMetadata(fileSizeInBytes = 42_000_000_000L))
        assertEquals(main.id, updated.id)
        assertEquals(main.contentSelection, updated.contentSelection)
        assertEquals(42_000_000_000L, updated.metadata?.fileSizeInBytes)
    }

    @Test
    fun developerStatsLineContracts() {
        val metrics = DeveloperProcessMetrics(
            footprintBytes = 512L * 1_048_576L,
            limitBytes = 2048L * 1_048_576L,
            limitIsReported = true,
            graphicsFootprintBytes = 128L * 1_048_576L,
            internalBytes = 256L * 1_048_576L,
            ioSurfaceResidentBytes = 64L * 1_048_576L,
            refreshHz = 96.0
        )
        val playback = DeveloperStatsDiagnostics(
            nominalFrameRate = 23.976,
            videoPixelWidth = 3840,
            videoPixelHeight = 2160,
            decodedBytesPerPixel = 4,
            videoReorderDepth = 4,
            rendererDroppedFrameCount = 2
        )
        val summary = DeveloperStatsLine.text(
            metrics = metrics,
            sceneUpdatesPerSecond = 90.0,
            enqueuedSamplesPerSecond = 23.98,
            playback = playback,
            sessionIsActive = true,
            requestedRefreshHz = 96f,
            showsDetails = false
        )
        assertTrue(summary.contains("Video 23.976fps"))
        assertTrue(summary.contains("Requested 96Hz"))
        assertTrue(summary.contains("Enqueued 23.98 frames/s"))
        assertTrue(summary.contains("Dropped 2 frames"))
        assertTrue(summary.contains("Memory 512/2048MB"))
        assertFalse(summary.contains("IOSurface"))

        val detailed = DeveloperStatsLine.text(
            metrics = metrics,
            playback = playback,
            sessionIsActive = true,
            showsDetails = true
        )
        assertTrue(detailed.contains("Internal 256MB"))
        assertTrue(detailed.contains("Graphics 128MB"))
        assertTrue(detailed.contains("IOSurface 64MB"))

        val reading = ProcessMemoryFootprintReading(
            footprintBytes = 1000L,
            availableBytes = 2000L,
            mediaFootprintBytes = 100L,
            graphicsFootprintBytes = 200L,
            compressedBytes = 50L,
            internalBytes = 300L,
            externalBytes = 150L,
            purgeableNonvolatileBytes = 50L
        )
        assertEquals(150L, reading.untaggedResidualBytes)
    }

    @Test
    fun dolbyVisionAndHDRLabels() {
        val p81 = DolbyVisionInfo(profile = 8, crossCompatibilityId = 1, fallbackTo = null)
        assertEquals("Dolby Vision Profile 8.1", p81.label)
        assertTrue(p81.offersUserSelectableFallback)

        val p5 = DolbyVisionInfo(profile = 5, crossCompatibilityId = 0, fallbackTo = null)
        assertEquals("Dolby Vision Profile 5", p5.label)
        assertFalse(p5.offersUserSelectableFallback)

        val p7Fallback = DolbyVisionInfo(profile = 7, crossCompatibilityId = 6, fallbackTo = PlaybackHdrType.HDR10)
        assertEquals("Dolby Vision Profile 7.6 Fallback to HDR10", p7Fallback.label)
        assertFalse(p7Fallback.offersUserSelectableFallback)

        assertEquals("HDR10+", PlaybackHdrType.HDR10_PLUS.label)
        assertEquals("HLG", PlaybackHdrType.HLG.label)
        assertEquals("SDR", PlaybackHdrType.SDR.label)
    }

    @Test
    fun knownDurationPersistsIndependentlyOfViewingStatus() {
        val store = MediaStateStore()
        val id = versioned("aa01")
        store.recordKnownDuration(5400.0, id)
        assertEquals(5400.0, store.knownDurationProjection(id.mediaIdentity) ?: -1.0, 1e-6)
        assertNull(store.viewingProjection(id.mediaIdentity))

        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(120.0, 5400.0)), id)
        store.clearViewingStates()
        assertNull(store.viewingProjection(id.mediaIdentity))
        assertEquals(5400.0, store.knownDurationProjection(id.mediaIdentity) ?: -1.0, 1e-6)

        val runtime = FakePlaybackRuntime()
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        assertEquals(5400.0, coordinator.knownDuration(id.mediaIdentity) ?: -1.0, 1e-6)
    }

    @Test
    fun mediaFormatInterpretationContracts() {
        val mvhevc = MediaFormatInterpreter.sourceFormat(
            MediaFormatInterpreter.SourceSignaling(isMVHEVC = true)
        )
        assertEquals(SourceVideoContentKind.SPATIAL_VIDEO, mvhevc.contentKind)
        assertEquals(PlaybackStereoLayout.MULTIVIEW, mvhevc.stereoLayout)
        assertEquals(PlaybackProjectionType.FLAT, mvhevc.projection)

        val vr180 = MediaFormatInterpreter.sourceFormat(
            MediaFormatInterpreter.SourceSignaling(
                providerProjectionKind = "HalfEquirectangular",
                providerViewPackingKind = "SideBySide"
            )
        )
        assertEquals(SourceVideoContentKind.HALF_EQUIRECTANGULAR, vr180.contentKind)
        assertEquals(PlaybackProjectionType.EQUIRECTANGULAR_180, vr180.projection)
        assertEquals(180, vr180.horizontalFieldOfViewDegrees)
        assertEquals(PlaybackStereoLayout.SIDE_BY_SIDE, vr180.stereoLayout)

        val resolvedSource = MediaFormatInterpretationResolver.resolve(vr180, override = null)
        assertTrue(resolvedSource.isPanoramic)
        assertFalse(resolvedSource.requestsSpatialVideoMode)

        val spatialResolved = MediaFormatInterpretationResolver.resolve(mvhevc, override = null)
        assertFalse(spatialResolved.isPanoramic)
        assertTrue(spatialResolved.requestsSpatialVideoMode)

        val overridden = MediaFormatInterpretationResolver.resolve(
            vr180,
            MediaFormat(projection = PlaybackProjectionType.CUSTOM_ANGLE, horizontalFieldOfViewDegrees = 237, stereoLayout = PlaybackStereoLayout.MULTIVIEW)
        )
        assertEquals(MediaFormatProvenance.USER_OVERRIDE, overridden.provenance)
        assertEquals(240, overridden.horizontalFieldOfViewDegrees)
        assertEquals(PlaybackStereoLayout.MONO, overridden.stereoLayout)
        assertTrue(overridden.isPanoramic)
    }

    @Test
    fun terminalLifecycleFailureAndRecovery() = runBlocking {
        val driver = FakeDriver()
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ driver }, audio)
        val req = PlaybackLaunchRequest(sourceUrl = "smb://nas/a.mkv", displayName = "A")
        mgr.open(req)
        var healed = false
        mgr.onResumeHealingRequired = {
            healed = true
            true
        }
        driver.onStatusChange?.invoke(PlaybackProductLifecycle.FAILED)
        assertEquals(PlaybackProductLifecycle.FAILED, mgr.productLifecycle)
        assertEquals(PlaybackDomainIssue.PlaybackFailed, mgr.userVisibleIssue)
        mgr.resume()
        assertTrue(healed)
    }

    @Test
    fun externalBoundariesMapToReadFailure() {
        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, MediaSourceReadFailure.fromHttpStatusCode(503))
        assertEquals(MediaSourceReadFailure.RESOURCE_MISSING, MediaSourceReadFailure.fromHttpStatusCode(404))
        assertEquals(MediaSourceReadFailure.ACCESS_DENIED, MediaSourceReadFailure.fromHttpStatusCode(403))
        assertEquals(MediaSourceReadFailure.INVALID_DATA, MediaSourceReadFailure.fromHttpStatusCode(416))
        assertNull(MediaSourceReadFailure.fromHttpStatusCode(200))

        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, MediaSourceReadFailure.fromPosixErrno(54))
        assertEquals(MediaSourceReadFailure.RESOURCE_MISSING, MediaSourceReadFailure.fromPosixErrno(2))
        assertEquals(MediaSourceReadFailure.ACCESS_DENIED, MediaSourceReadFailure.fromPosixErrno(13))
        assertEquals(MediaSourceReadFailure.INVALID_DATA, MediaSourceReadFailure.fromPosixErrno(74))

        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, MediaSourceReadFailure.fromThrowable(SocketTimeoutException()))
        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, MediaSourceReadFailure.fromThrowable(ConnectException()))
        assertEquals(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, MediaSourceReadFailure.fromThrowable(EOFException()))
        assertEquals(MediaSourceReadFailure.RESOURCE_MISSING, MediaSourceReadFailure.fromThrowable(FileNotFoundException()))
        assertEquals(MediaSourceReadFailure.ACCESS_DENIED, MediaSourceReadFailure.fromThrowable(SecurityException()))
        assertEquals(MediaSourceReadFailure.INVALID_DATA, MediaSourceReadFailure.fromThrowable(IllegalStateException("corrupt packet")))
    }

    @Test
    fun runtimeMapsOnlyCausalSourceAndCoreFacts() {
        assertNull(PlaybackActiveFailureMapper.activeFailureCause(MediaSourceReadFailure.TRANSPORT_INTERRUPTED, null))
        assertEquals(
            PlaybackActiveFailure.Cause.RENDERER_FAILED,
            PlaybackActiveFailureMapper.activeFailureCause(
                MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
                PlaybackCoreActiveFailureContext.Decoder(PlaybackActiveFailure.Cause.RENDERER_FAILED)
            )
        )
        assertEquals(
            PlaybackActiveFailure.Cause.CONNECTION_INTERRUPTED,
            PlaybackActiveFailureMapper.activeFailureCause(
                MediaSourceReadFailure.TRANSPORT_INTERRUPTED,
                PlaybackCoreActiveFailureContext.SourceRead()
            )
        )
        assertEquals(
            PlaybackActiveFailure.Cause.SOURCE_FILE_MISSING,
            PlaybackActiveFailureMapper.activeFailureCause(
                MediaSourceReadFailure.RESOURCE_MISSING,
                PlaybackCoreActiveFailureContext.SourceRead()
            )
        )
        assertEquals(
            PlaybackActiveFailure.Cause.SOURCE_ACCESS_DENIED,
            PlaybackActiveFailureMapper.activeFailureCause(
                MediaSourceReadFailure.ACCESS_DENIED,
                PlaybackCoreActiveFailureContext.SourceRead()
            )
        )
        assertEquals(
            PlaybackActiveFailure.Cause.MEDIA_DATA_CORRUPT,
            PlaybackActiveFailureMapper.activeFailureCause(
                MediaSourceReadFailure.INVALID_DATA,
                PlaybackCoreActiveFailureContext.SourceRead()
            )
        )
    }

    @Test
    fun activeFailureRetryLifecycle() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest(sourceUrl = "smb://nas/movie.mkv", displayName = "Movie")
        coordinator.beginPlayback(req)

        val failure = PlaybackActiveFailure(
            cause = PlaybackActiveFailure.Cause.CONNECTION_INTERRUPTED,
            causalPosition = PlaybackPosition(seconds = 412.5, duration = 3600.0),
            runtimeGeneration = runtime.observationGeneration,
            requestId = req.id,
            mediaSessionId = runtime.activeSessionId!!
        )
        runtime.setUserVisibleIssue(PlaybackDomainIssue.ActivePlaybackFailure(failure))
        runtime.emit(PlaybackRuntimeObservationEvent.ActiveFailure(failure))

        coordinator.retryPlayback()
        assertEquals(2, runtime.openedRequests.size)
        assertEquals(412.5, runtime.openedRequests.last().second, 1e-6)
        assertNull(runtime.userVisibleIssue)
    }

    @Test
    fun requestResolutionRecoveryAndTimeout() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val coordinator = PlaybackLaunchCoordinator(runtime, requestResolutionTimeoutMs = 50L)
        var attempts = 0
        coordinator.requestPlayback {
            attempts += 1
            if (attempts == 1) {
                delay(150L)
            }
            PlaybackLaunchRequest(sourceUrl = "smb://nas/slow.mkv", displayName = "Slow")
        }
        assertEquals(PlaybackDomainIssue.ConnectionFailed, runtime.userVisibleIssue)
        assertFalse(coordinator.isResolvingPlaybackRequest)

        coordinator.retryPlayback()
        assertEquals(2, attempts)
        assertNull(runtime.userVisibleIssue)
        assertEquals(1, runtime.openedRequests.size)
    }

    @Test
    fun domainPoliciesAndAccumulator() {
        assertEquals(
            ViewingStateMutation.Unchanged,
            ViewingStatePolicy.mutation(PlaybackSessionEvidence(0.0, 0.0, 30.0, false))
        )
        assertEquals(
            ViewingStateMutation.Unchanged,
            ViewingStatePolicy.mutation(PlaybackSessionEvidence(3600.0, 120.0, 14.9, false))
        )
        assertEquals(
            ViewingStateMutation.Save(ViewingStatus.Resumable(1800.0, 3600.0)),
            ViewingStatePolicy.mutation(PlaybackSessionEvidence(3600.0, 1800.0, 30.0, false))
        )
        assertEquals(
            ViewingStateMutation.Remove,
            ViewingStatePolicy.mutation(PlaybackSessionEvidence(3600.0, 3300.0, 30.0, false))
        )
        assertEquals(
            ViewingStateMutation.Save(ViewingStatus.Completed(900.0)),
            ViewingStatePolicy.mutation(PlaybackSessionEvidence(900.0, 900.0, 15.0, true))
        )

        assertEquals(PlaybackEndedAffordance.Replay, PlaybackEndPolicy.affordance(PlaybackEndBehavior.REPEAT_ONE, false))
        assertEquals(PlaybackEndedAffordance.PlayNext(true), PlaybackEndPolicy.affordance(PlaybackEndBehavior.PLAY_NEXT, true))
        assertEquals(PlaybackEndedAffordance.PlayNext(false), PlaybackEndPolicy.affordance(PlaybackEndBehavior.PLAY_NEXT, false))

        val snapped = MediaFormatPolicy.normalized(MediaFormat(PlaybackProjectionType.CUSTOM_ANGLE, 237, PlaybackStereoLayout.MONO))
        assertEquals(240, snapped.horizontalFieldOfViewDegrees)

        val acc = ActualPlaybackAccumulator()
        acc.record(positionSeconds = 10.0, atTimeSeconds = 100.0, isPlaying = true, playbackRate = 1.0)
        acc.record(positionSeconds = 11.0, atTimeSeconds = 101.0, isPlaying = true, playbackRate = 1.0)
        acc.markDiscontinuity()
        acc.record(positionSeconds = 3000.0, atTimeSeconds = 102.0, isPlaying = true, playbackRate = 1.0)
        acc.record(positionSeconds = 3001.0, atTimeSeconds = 103.0, isPlaying = true, playbackRate = 1.0)
        assertEquals(2.0, acc.seconds, 1e-3)
    }

    @Test
    fun mediaStateStoreKeysViewingStateAndFormatByContentRevision() {
        val panoramic = MediaFormat(PlaybackProjectionType.EQUIRECTANGULAR_360, stereoLayout = PlaybackStereoLayout.MONO)
        val id = MediaIdentityKey.local("01")
        val original = VersionedMediaIdentity(id, ContentRevisionKey.file("01", 1000L, 100L))
        val replacement = VersionedMediaIdentity(id, ContentRevisionKey.file("01", 2000L, 200L))
        val store = MediaStateStore()

        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(120.0, 3600.0)), original)
        store.saveFormat(panoramic, original)
        assertEquals(ViewingStatus.Resumable(120.0, 3600.0), store.loadValidated(original)?.viewingStatus)

        store.applyViewingMutation(ViewingStateMutation.Remove, original)
        val afterStartOver = store.loadValidated(original)
        assertNull(afterStartOver?.viewingStatus)
        assertEquals(MediaFormatPolicy.normalized(panoramic), afterStartOver?.formatPreference)

        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(120.0, 3600.0)), original)
        assertEquals(ViewingStatus.Resumable(120.0, 3600.0), store.viewingProjection(id))

        val compId = MediaIdentityKey.local("02")
        val compVer = VersionedMediaIdentity(compId, ContentRevisionKey.file("02", 961L, 300L))
        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Completed(961.0)), compVer)
        val before = store.debugSnapshot()
        assertEquals(ViewingStateDiagnosticSnapshot.SCHEMA_VALUE, before.schema)
        assertEquals(2, before.persistedRecordCount)
        assertEquals(2, before.viewingRecordCount)
        assertEquals(1, before.resumableCount)
        assertEquals(1, before.completedCount)
        assertEquals(1, before.protectedEntries.size)

        store.clearViewingStates()
        val after = store.debugSnapshot()
        assertEquals(before.storeIdentity, after.storeIdentity)
        assertEquals(1, after.persistedRecordCount)
        assertEquals(0, after.viewingRecordCount)
        assertEquals(before.protectedEntries, after.protectedEntries)
        assertEquals(before.protectedStateDigest, after.protectedStateDigest)
        assertNull(store.loadValidated(replacement))
    }

    @Test
    fun loadingStateMachineTransitions() {
        var now = 100L
        val sm = PlaybackLoadingStateMachine { now }
        sm.beginOpening(runtimeGeneration = 1L, requestId = "req-1")
        assertEquals(PlaybackLoadingStage.OPENING, sm.state.stage)
        sm.bindTechnicalSession("tech-1", 1L)
        sm.presentationBecameUsable("tech-1", 1L)
        assertEquals(PlaybackLoadingState.None, sm.state)

        val starved = PlaybackDeliveryContinuityObservation(
            PlaybackDeliveryContinuityPhase.STARVED,
            PlaybackDeliveryContinuityEvidence(incidentId = 7L)
        )
        sm.receive(starved, "tech-1", 1L, PlaybackProductLifecycle.PAUSED)
        assertEquals(PlaybackLoadingState.None, sm.state)

        sm.receive(starved, "tech-1", 1L, PlaybackProductLifecycle.PLAYING)
        assertEquals(PlaybackLoadingStage.STARVED, sm.state.stage)

        sm.receive(
            PlaybackDeliveryContinuityObservation(
                PlaybackDeliveryContinuityPhase.RECOVERED,
                PlaybackDeliveryContinuityEvidence(incidentId = 8L)
            ),
            "tech-1",
            1L,
            PlaybackProductLifecycle.PLAYING
        )
        assertEquals(PlaybackLoadingStage.STARVED, sm.state.stage)

        sm.receive(
            PlaybackDeliveryContinuityObservation(
                PlaybackDeliveryContinuityPhase.RECOVERED,
                PlaybackDeliveryContinuityEvidence(incidentId = 7L)
            ),
            "tech-1",
            1L,
            PlaybackProductLifecycle.PLAYING
        )
        assertEquals(PlaybackLoadingState.None, sm.state)
    }

    @Test
    fun seekIndicationDelayContracts() = runBlocking {
        val sm = PlaybackLoadingStateMachine { 500L }
        sm.beginOpening(1L, "req-1", "tech-1")
        sm.presentationBecameUsable("tech-1", 1L)
        val controller = PlaybackSeekIndicationController(sm, this)
        assertEquals(500L, controller.seekIndicationDelayMs)
        controller.seekIndicationDelayMs = 40L

        val fastToken = controller.beginSeek(100.0, "tech-1", 1L)
        controller.completeSeek(fastToken, "tech-1", 1L)
        delay(60L)
        assertEquals(PlaybackLoadingState.None, sm.state)

        val slowToken = controller.beginSeek(200.0, "tech-1", 1L)
        delay(80L)
        assertEquals(PlaybackLoadingStage.SEEKING, sm.state.stage)
        controller.completeSeek(slowToken, "tech-1", 1L)
        assertEquals(PlaybackLoadingState.None, sm.state)
        controller.cancelAll()
    }

    @Test
    fun endedSeekBackEntersSeekingStage() {
        val sm = PlaybackLoadingStateMachine { 1000L }
        sm.beginOpening(2L, "req-2", "tech-2")
        sm.presentationBecameUsable("tech-2", 2L)
        sm.beginSeek(45.0, "tech-2", 2L)
        val evidence = sm.state.causalEvidence as PlaybackLoadingCausalEvidence.Seeking
        assertEquals(PlaybackLoadingStage.SEEKING, sm.state.stage)
        assertEquals(45.0, evidence.targetSeconds, 1e-6)
        sm.endSeek("tech-2", 2L)
        assertEquals(PlaybackLoadingState.None, sm.state)
    }

    @Test
    fun runtimeIntegrationAndAudioSwitchRebuild() {
        val sm = PlaybackLoadingStateMachine { 2000L }
        sm.beginOpening(3L, "req-3", "tech-3")
        sm.presentationBecameUsable("tech-3", 3L)
        sm.beginAudioTrackSwitch("audio-0", 120.0, "tech-3", 3L, token = 10L)
        assertEquals(PlaybackLoadingStage.SWITCHING_AUDIO_TRACK, sm.state.stage)
        sm.endAudioTrackSwitch("tech-3", 3L, token = 9L)
        assertEquals(PlaybackLoadingStage.SWITCHING_AUDIO_TRACK, sm.state.stage)
        sm.endAudioTrackSwitch("tech-3", 3L, token = 10L)
        assertEquals(PlaybackLoadingState.None, sm.state)
    }

    @Test
    fun driverLifecycleAndDelegationContracts() = runBlocking {
        val driver = FakeDriver(sessionId = "sid-42")
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ driver }, audio)
        val observed = mutableListOf<PlaybackRuntimeObservationEvent>()
        mgr.onPlaybackObservation = { observed.add(it.event) }

        mgr.open(PlaybackLaunchRequest("file:///a.mp4", displayName = "A"))
        assertEquals("sid-42", mgr.activeSessionId)
        assertEquals(1, audio.activateCount)

        driver.onDiagnosticsChange?.invoke(PlaybackPosition(42.0, 120.0))
        driver.onAcceptedVideoFormatRevisionChange?.invoke(5L)
        assertEquals(42.0, mgr.playbackPosition.seconds, 1e-6)
        assertEquals(5L, mgr.effectiveVideoFormatRevision)

        mgr.leavePlayback(PlaybackLeaveReason.BACK_BUTTON)
        assertEquals(1, driver.closedCount)
        assertEquals(1, audio.deactivateCount)
        assertNull(driver.onStatusChange)
        assertTrue(observed.any { it is PlaybackRuntimeObservationEvent.Diagnostics })
    }

    @Test
    fun remotePlaybackReopensAfterExit() = runBlocking {
        var idx = 0
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ FakeDriver("remote-${++idx}") }, audio)
        val req = PlaybackLaunchRequest("webdav://server/video.mkv", displayName = "Remote")

        mgr.open(req)
        assertEquals("remote-1", mgr.activeSessionId)
        mgr.leavePlayback(PlaybackLeaveReason.BACK_BUTTON)
        assertEquals(PlaybackResidency.Browsing, mgr.residency)

        mgr.open(req)
        assertEquals("remote-2", mgr.activeSessionId)
        assertEquals(PlaybackResidency.Playing(PlaybackHost.WINDOW), mgr.residency)
        assertEquals(2, audio.activateCount)
    }

    @Test
    fun leavingPlaybackReachesBrowsingWithNoSession() = runBlocking {
        val driver = FakeDriver()
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ driver }, audio)
        mgr.open(PlaybackLaunchRequest("file:///movie.mkv", displayName = "Movie"))
        mgr.leavePlayback(PlaybackLeaveReason.BACK_BUTTON)
        assertEquals(PlaybackResidency.Browsing, mgr.residency)
        assertNull(mgr.activeSessionId)
        assertFalse(mgr.hasActivePlaybackRequest)
        assertEquals(0, mgr.liveTechnicalSessionCount)
        assertEquals(0, mgr.retiringTechnicalSessionCount)
    }

    @Test
    fun aCloseThatCannotFinishOverrunsAndReleasesTheNextOpen() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val drivers = ArrayDeque(listOf(FakeDriver("first", closeGate = gate), FakeDriver("second")))
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ drivers.removeFirst() }, audio, closeBudgetMs = 40L)

        mgr.open(PlaybackLaunchRequest("smb://nas/1.mkv", displayName = "One"))
        mgr.leavePlayback(PlaybackLeaveReason.BACK_BUTTON, this)
        assertEquals(PlaybackResidency.Browsing, mgr.residency)
        assertTrue(mgr.traceEvents.contains("runtime.close.overran"))

        mgr.open(PlaybackLaunchRequest("smb://nas/2.mkv", displayName = "Two"))
        assertEquals("second", mgr.activeSessionId)
        gate.complete(Unit)
        delay(30L)
        assertEquals(0, mgr.retiringTechnicalSessionCount)
    }

    @Test
    fun stalledDriverCloseAbandonAndLateSettle() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = FakeDriver("stalled", closeGate = gate)
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ first }, audio, closeBudgetMs = 30L)
        mgr.open(PlaybackLaunchRequest("smb://nas/stalled.mkv", displayName = "Stalled"))

        mgr.leavePlayback(PlaybackLeaveReason.WINDOW_CLOSED_BY_WEARER, this)
        assertEquals(1, first.abandonedCount)
        assertEquals(1, mgr.retiringTechnicalSessionCount)
        assertTrue(mgr.traceEvents.contains("controller.close.abandoned abandonedDrivers=1"))

        gate.complete(Unit)
        delay(30L)
        assertEquals(0, mgr.retiringTechnicalSessionCount)
        assertTrue(mgr.traceEvents.contains("runtime.close.lateSettled"))
    }

    @Test
    fun replacementFailedOpenAndImmersiveContracts() = runBlocking {
        val drivers = ArrayDeque(listOf(FakeDriver("ok-1"), FakeDriver("bad-2", failOpen = true)))
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ drivers.removeFirst() }, audio)

        mgr.open(PlaybackLaunchRequest("file:///a.mkv", displayName = "A"))
        mgr.recordPlaybackHost(PlaybackHost.IMMERSIVE_SPACE)
        assertEquals(PlaybackResidency.Playing(PlaybackHost.IMMERSIVE_SPACE), mgr.residency)

        var threw = false
        try {
            mgr.open(PlaybackLaunchRequest("file:///b.mkv", displayName = "B"))
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(PlaybackDomainIssue.MediaOpeningFailed, mgr.userVisibleIssue)
        assertEquals(0, mgr.liveTechnicalSessionCount)
    }

    @Test
    fun leavingFromEveryReasonLandsInBrowsing() = runBlocking {
        val audio = FakeAudioSession()
        for (reason in PlaybackLeaveReason.entries) {
            val mgr = PlaybackResidencySessionManager({ FakeDriver("d-${reason.rawValue}") }, audio)
            mgr.open(PlaybackLaunchRequest("file:///${reason.rawValue}.mkv", displayName = reason.rawValue))
            mgr.leavePlayback(reason)
            assertEquals(PlaybackResidency.Browsing, mgr.residency)
            assertNull(mgr.activeSessionId)
        }
    }

    @Test
    fun delayedSubtitleDiscoveryContracts() = runBlocking {
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ FakeDriver("sub-drv") }, audio)
        var released = false
        val delayedLease = ExternalSubtitleLease("ext-1", "English.srt", "file:///en.srt") { released = true }
        val gate = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        mgr.open(
            request = PlaybackLaunchRequest("file:///movie.mkv", displayName = "Movie"),
            delayedSubtitleDiscovery = {
                gate.await()
                listOf(delayedLease)
            },
            initialSubtitlePreference = SubtitleTrackSelectionPreference.ExternalSource("ext-1"),
            discoveryScope = scope
        )
        gate.complete(Unit)
        delay(50L)
        assertEquals("external.subtitle.ext-1.0", mgr.currentSubtitleTrackId)
        assertFalse(released)

        mgr.leavePlayback(PlaybackLeaveReason.BACK_BUTTON)
        assertTrue(released)
    }

    @Test
    fun failedRequestSubtitleDoesNotBreakLoopbackRefresh() = runBlocking {
        val driver = FakeDriver("sub-fail", failSubtitleIds = setOf("bad-sub"))
        val audio = FakeAudioSession()
        val mgr = PlaybackResidencySessionManager({ driver }, audio)
        val bad = ExternalSubtitleLease("bad-sub", "Broken.srt", "http://127.0.0.1/bad.srt")
        val good = ExternalSubtitleLease("good-sub", "Good.srt", "http://127.0.0.1/good.srt")

        mgr.open(
            request = PlaybackLaunchRequest("http://127.0.0.1/movie.mkv", displayName = "Movie"),
            initialSubtitleSources = listOf(bad, good),
            initialSubtitlePreference = SubtitleTrackSelectionPreference.ExternalSource("good-sub")
        )
        assertEquals("sub-fail", mgr.activeSessionId)
        assertEquals("external.subtitle.good-sub.0", mgr.currentSubtitleTrackId)
        assertEquals(listOf("bad-sub", "good-sub"), driver.addedSubtitles)
    }

    @Test
    fun sharedControllerOwnerAndControlVisibilityContracts() {
        var now = 0.0
        val host = FakeGestureRuntimeHost()
        val session = PlaybackSessionModel()
        val controller = PlaybackSurfaceGestureController(host, session) { now }
        val ownerA = UUID.randomUUID()
        val ownerB = UUID.randomUUID()

        assertTrue(controller.begin(ownerA))
        controller.update(horizontalTranslation = 200.0, owner = ownerA)
        assertEquals(PlaybackSurfaceGesturePhase.SEEKING, controller.phase)
        assertNotNull(controller.preview)

        assertTrue(controller.begin(ownerB))
        assertEquals(PlaybackSurfaceGesturePhase.PRESSING, controller.phase)
        controller.end(ownerB)
        now += 0.35
        controller.advanceToNow()
        assertTrue(session.showControls)
    }

    @Test
    fun slowSeekPreservesLatestIntent() {
        var now = 0.0
        val host = FakeGestureRuntimeHost()
        val session = PlaybackSessionModel()
        val controller = PlaybackSurfaceGestureController(host, session) { now }
        val owner = UUID.randomUUID()

        assertTrue(controller.begin(owner))
        controller.update(horizontalTranslation = 150.0, owner = owner)
        controller.update(horizontalTranslation = 300.0, owner = owner)
        val previewTarget = controller.preview?.targetSeconds
        assertNotNull(previewTarget)
        controller.end(owner)
        assertEquals(1, host.seeks.size)
        assertEquals(previewTarget!!, host.seeks.first().first, 1e-6)
        assertTrue(host.seeks.first().second)
    }

    @Test
    fun previewDeferredNaturalEnd() = runBlocking {
        val mgr = PlaybackResidencySessionManager({ FakeDriver("end-drv") }, FakeAudioSession())
        mgr.open(PlaybackLaunchRequest("file:///clip.mkv", displayName = "Clip"))
        var endedDelivered = 0
        mgr.onPlaybackEnded = { endedDelivered += 1 }

        mgr.setSeekPreviewActive(true)
        mgr.deliverNaturalEnd()
        assertEquals(0, endedDelivered)

        mgr.setSeekPreviewActive(false)
        assertEquals(1, endedDelivered)
    }

    @Test
    fun tapVisibleControlsAndRejectionContracts() {
        val sm = PlaybackSurfaceGestureState()
        val hiddenCtx = PlaybackSurfaceGestureContext(controlsVisible = false, enabled = true)
        assertTrue(sm.begin(0.0, 1200.0, hiddenCtx).isEmpty())
        assertTrue(sm.end(0.1, hiddenCtx).isEmpty())
        assertEquals(PlaybackSurfaceGesturePhase.WAITING_FOR_SECOND_TAP, sm.phase)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.ToggleControls), sm.advance(0.45, hiddenCtx))

        val visibleCtx = PlaybackSurfaceGestureContext(controlsVisible = true, enabled = true)
        assertTrue(sm.begin(1.0, 1200.0, visibleCtx).isEmpty())
        assertEquals(listOf(PlaybackSurfaceGestureEffect.DismissControls), sm.end(1.05, visibleCtx))

        val rejSm = PlaybackSurfaceGestureState()
        rejSm.begin(2.0, 1200.0, hiddenCtx)
        rejSm.update(horizontal = 2.0, vertical = 40.0, at = 2.05, context = hiddenCtx)
        assertEquals(PlaybackSurfaceGesturePhase.REJECTED, rejSm.phase)
        assertTrue(rejSm.end(2.1, hiddenCtx).isEmpty())
    }

    @Test
    fun holdRateAndCancelContracts() {
        val sm = PlaybackSurfaceGestureState()
        val ctx = PlaybackSurfaceGestureContext(controlsVisible = false, enabled = true, isPlaying = true, playbackRate = 1.0, holdPlaybackRate = 2.0)
        sm.begin(0.0, 1200.0, ctx)
        val holdEffects = sm.advance(0.36, ctx)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.SetRate(2.0)), holdEffects)
        assertEquals(PlaybackSurfaceGesturePhase.HOLDING, sm.phase)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.SetRate(1.0)), sm.cancel())
        assertEquals(PlaybackSurfaceGesturePhase.IDLE, sm.phase)
    }

    @Test
    fun seekMappingIntentAndTravelContracts() {
        val preview = PlaybackSurfaceGesturePreview.compute(originSeconds = 100.0, durationSeconds = 500.0, translation = 600.0, width = 1200.0)
        assertEquals(30.0, preview.offsetSeconds, 1e-6)
        assertEquals(130.0, preview.targetSeconds, 1e-6)

        val clamped = PlaybackSurfaceGesturePreview.compute(originSeconds = 10.0, durationSeconds = 500.0, translation = -600.0, width = 1200.0)
        assertEquals(-10.0, clamped.offsetSeconds, 1e-6)
        assertEquals(0.0, clamped.targetSeconds, 1e-6)

        assertEquals(1200.0, PlaybackSurfaceSeekTravel.width(PlaybackPresentation.WINDOW), 1e-6)
        assertEquals(9600.0, PlaybackSurfaceSeekTravel.width(PlaybackPresentation.DOCKED), 1e-6)
        assertEquals(9600.0, PlaybackSurfaceSeekTravel.width(PlaybackPresentation.PANORAMA), 1e-6)

        val intent = PlaybackSurfaceTransportIntent()
        assertEquals(false, intent.toggle(isPlaying = true, settled = true))
        assertEquals(true, intent.toggle(isPlaying = true, settled = true))
        assertNull(intent.toggle(isPlaying = true, settled = false))
    }

    @Test
    fun immersiveGestureMapperDeadzoneAndProgressiveTravel() {
        val quietRoomZ = -29285.0
        val smallTremor = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 0.0,
            startHitY = 0.0,
            startHitZ = quietRoomZ,
            currentHitX = 100.0,
            currentHitY = 30.0,
            currentHitZ = quietRoomZ,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = false
        )
        assertFalse(smallTremor.crossedDeadzone)
        assertEquals(0.0, smallTremor.horizontal, 1e-6)

        val quarterAngle = ImmersiveSurfaceGestureMapper.WINDOW_EQUIVALENT_ANGULAR_WIDTH_RADIANS * 0.25
        val quietRoomQuarter = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 0.0,
            startHitY = 0.0,
            startHitZ = quietRoomZ,
            currentHitX = -quietRoomZ * kotlin.math.tan(quarterAngle),
            currentHitY = 0.0,
            currentHitZ = quietRoomZ,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = false
        )
        assertTrue(quietRoomQuarter.crossedDeadzone)
        val previewQuietQuarter = PlaybackSurfaceGesturePreview.compute(
            originSeconds = 100.0,
            durationSeconds = 500.0,
            translation = quietRoomQuarter.horizontal,
            width = PlaybackSurfaceSeekTravel.IMMERSIVE_WIDTH
        )
        val windowQuarter = PlaybackSurfaceGesturePreview.compute(
            originSeconds = 100.0,
            durationSeconds = 500.0,
            translation = PlaybackSurfaceSeekTravel.WINDOW_WIDTH * 0.25,
            width = PlaybackSurfaceSeekTravel.WINDOW_WIDTH
        )
        assertEquals(windowQuarter.offsetSeconds, previewQuietQuarter.offsetSeconds, 1e-6)

        val oceanZ = -75000.0
        val oceanQuarter = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 0.0,
            startHitY = 0.0,
            startHitZ = oceanZ,
            currentHitX = -oceanZ * kotlin.math.tan(quarterAngle),
            currentHitY = 0.0,
            currentHitZ = oceanZ,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = false
        )
        assertEquals(quietRoomQuarter.horizontal, oceanQuarter.horizontal, 1e-3)

        val halfAngle = ImmersiveSurfaceGestureMapper.WINDOW_EQUIVALENT_ANGULAR_WIDTH_RADIANS * 0.50
        val quietRoomHalf = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 0.0,
            startHitY = 0.0,
            startHitZ = quietRoomZ,
            currentHitX = -quietRoomZ * kotlin.math.tan(halfAngle),
            currentHitY = 0.0,
            currentHitZ = quietRoomZ,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = true
        )
        val previewMax = PlaybackSurfaceGesturePreview.compute(
            originSeconds = 100.0,
            durationSeconds = 500.0,
            translation = quietRoomHalf.horizontal,
            width = PlaybackSurfaceSeekTravel.IMMERSIVE_WIDTH
        )
        assertEquals(30.0, previewMax.offsetSeconds, 1e-6)

        val sidePanoramaQuarter = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 20000.0,
            startHitY = 0.0,
            startHitZ = -2.0,
            currentHitX = 20000.0,
            currentHitY = 0.0,
            currentHitZ = 20000.0 * kotlin.math.tan(quarterAngle),
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = false
        )
        assertTrue(sidePanoramaQuarter.crossedDeadzone)
        assertEquals(quietRoomQuarter.horizontal, sidePanoramaQuarter.horizontal, 25.0)

        val smallViewportMove = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 500.0,
            startHitY = 500.0,
            startHitZ = 0.0,
            currentHitX = 510.0,
            currentHitY = 500.0,
            currentHitZ = 0.0,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = false
        )
        assertFalse(smallViewportMove.crossedDeadzone)
        assertEquals(0.0, smallViewportMove.horizontal, 1e-6)

        val returnNearZero = ImmersiveSurfaceGestureMapper.mapTranslation(
            startHitX = 500.0,
            startHitY = 500.0,
            startHitZ = 0.0,
            currentHitX = 504.0,
            currentHitY = 500.0,
            currentHitZ = 0.0,
            viewportWidthPx = 2560.0,
            alreadyCrossedDeadzone = true
        )
        assertTrue(returnNearZero.crossedDeadzone)
        assertEquals(15.0, returnNearZero.horizontal, 1e-6)
    }

    @Test
    fun playbackUserVisibleIssuePolicies() {
        assertEquals(23, PlaybackIssueCategory.entries.size)
        val vc1 = PlaybackDomainIssue.UnsupportedVideoCodec(PlaybackUnsupportedVideoCodec.fromCodecName("vc1"))
        assertEquals("This video uses VC-1 video, which Enchron does not support.", vc1.message)
        assertEquals(listOf(PlaybackIssueAction.CLOSE), vc1.allowedActions)
        assertTrue(vc1.canPresent(PlaybackIssuePresentationLocation.MAIN_WINDOW))
        assertFalse(vc1.canPresent(PlaybackIssuePresentationLocation.IMMERSIVE_SPACE))

        val cert = PlaybackDomainIssue.ServerCertificateChanged
        assertEquals(listOf(PlaybackIssueAction.CLOSE), cert.allowedActions)
        assertTrue(cert.interruptsPlayback)

        val fmtErr = PlaybackDomainIssue.MediaFormatChangeFailed
        assertFalse(fmtErr.interruptsPlayback)
        assertEquals(listOf(PlaybackIssueAction.CONFIRM), fmtErr.allowedActions)

        val cap = PlaybackDomainIssue.CapabilityUnavailable(PlaybackBlockingCapability.VIDEO_DECODER_UNAVAILABLE)
        assertEquals(PlaybackIssueMessageStrategy.BLOCKING_CAPABILITY_FACT, cap.messageStrategy)
        assertTrue(cap.interruptsPlayback)
    }

    @Test
    fun successfulHandoffOrdering() = runBlocking {
        val events = mutableListOf<String>()
        val coord = RendererTransferCoordinator<String, String>(
            onCloseDriver = { events.add("close:$it") }
        )
        coord.installActive(RendererTransferCoordinator.SessionResource("s1", "d1", "r1"))
        val key = RendererTransferCoordinator.TransferKey(1L, "log-1", "s1")
        coord.beginTransfer(key, RendererTransferCoordinator.TransferMode.TECHNICAL_SESSION)
        coord.finishTechnicalSessionPreparation(key, RendererTransferCoordinator.SessionResource("s2", "d2", "r2"))
        val activation = coord.activateTechnicalSession(key, 12.5) { events.add("beforeCutover") }
        assertTrue(coord.cutoverIsCurrent(activation.token, 1L, "log-1", "s2"))
        assertTrue(coord.completeCutover(activation.token))
        val mode = coord.retireDepartingAfterSceneDisappearance()
        assertEquals(RendererTransferCoordinator.TransferMode.TECHNICAL_SESSION, mode)
        assertEquals(listOf("beforeCutover", "close:d1"), events)
        assertEquals("d2", coord.activeDriver)
    }

    @Test
    fun transferSafetyAndCleanupGuards() = runBlocking {
        val closed = mutableListOf<String>()
        val coord = RendererTransferCoordinator<String, String>(onCloseDriver = { closed.add(it) })
        val d1 = StringBuilder("d1")
        val r1 = StringBuilder("r1")
        coord.installActive(RendererTransferCoordinator.SessionResource("s1", d1.toString(), r1.toString()))
        val key = RendererTransferCoordinator.TransferKey(1L, "log-1", "s1")
        coord.beginTransfer(key, RendererTransferCoordinator.TransferMode.TECHNICAL_SESSION)
        val currentDriver = coord.activeDriver!!
        val currentRenderer = coord.activeRenderer!!
        var rejectedReuse = false
        try {
            coord.finishTechnicalSessionPreparation(
                key,
                RendererTransferCoordinator.SessionResource("s2", currentDriver, currentRenderer)
            )
        } catch (_: RendererTransferCoordinator.StaleTransferException) {
            rejectedReuse = true
        }
        assertTrue(rejectedReuse)

        assertTrue(coord.close())
        assertEquals(RendererTransferCoordinator.Phase.EMPTY, coord.phase)
        assertEquals(listOf("d1"), closed)
    }

    @Test
    fun cancelledRendererGraphTransferRestartsDelivery() = runBlocking {
        val restarted = mutableListOf<Pair<String, String>>()
        val coord = RendererTransferCoordinator<String, String>(
            onRestartVideoDelivery = { d, r -> restarted.add(d to r) }
        )
        coord.installActive(RendererTransferCoordinator.SessionResource("s1", "d1", "r1"))
        val key = RendererTransferCoordinator.TransferKey(1L, "log-1", "s1")
        coord.beginTransfer(key, RendererTransferCoordinator.TransferMode.RENDERER_GRAPH)
        coord.finishRendererGraphPreparation(key)
        coord.installRendererGraphReplacement("r-new")

        assertTrue(coord.cancelPreparedTransfer())
        assertEquals("r-new", coord.activeRenderer)
        assertEquals(1, coord.videoDeliveryRecoveryCount)
        assertEquals(listOf("d1" to "r-new"), restarted)
    }

    @Test
    fun abandonedInstalledRendererGraphRestartsDelivery() = runBlocking {
        val restarted = mutableListOf<Pair<String, String>>()
        val coord = RendererTransferCoordinator<String, String>(
            onRestartVideoDelivery = { d, r -> restarted.add(d to r) }
        )
        coord.installActive(RendererTransferCoordinator.SessionResource("s1", "d1", "r1"))
        val key = RendererTransferCoordinator.TransferKey(1L, "log-1", "s1")
        coord.beginTransfer(key, RendererTransferCoordinator.TransferMode.RENDERER_GRAPH)
        coord.finishRendererGraphPreparation(key)

        assertTrue(coord.abandonInstalledRendererGraph(key, "r-installed"))
        assertEquals("r-installed", coord.activeRenderer)
        assertEquals(1, coord.videoDeliveryRecoveryCount)
        assertEquals(listOf("d1" to "r-installed"), restarted)
    }

    @Test
    fun abortedCutoverRecoveryRestartsDelivery() = runBlocking {
        val restarted = mutableListOf<Pair<String, String>>()
        val coord = RendererTransferCoordinator<String, String>(
            onRestartVideoDelivery = { d, r -> restarted.add(d to r) }
        )
        coord.installActive(RendererTransferCoordinator.SessionResource("s1", "d1", "r1"))
        val key = RendererTransferCoordinator.TransferKey(1L, "log-1", "s1")
        coord.beginTransfer(key, RendererTransferCoordinator.TransferMode.RENDERER_GRAPH)
        coord.finishRendererGraphPreparation(key)
        coord.activateRendererGraph(key, "r2", 33.0)

        assertTrue(coord.recoverAbortedCutover())
        assertEquals(RendererTransferCoordinator.Phase.ACTIVE, coord.phase)
        assertEquals(1, coord.videoDeliveryRecoveryCount)
        assertEquals(listOf("d1" to "r2"), restarted)
    }

    @Test
    fun serverSelectionsRestoreBeforeStarted() = runBlocking {
        val runtime = FakePlaybackRuntime()
        runtime.availableAudioTracks = listOf(
            AudioTrackInfo("a0", "en", "English"),
            AudioTrackInfo("a1", "ja", "Japanese")
        )
        runtime.availableSubtitleTracks = listOf(
            SubtitleTrackInfo("s0", "en", "English"),
            SubtitleTrackInfo("s1", "zh", "Chinese")
        )
        val reporter = RecordingSessionReporter()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest(
            sourceUrl = "emby://item/1",
            displayName = "Server Episode",
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            initialTrackSelection = TrackSelectionPreference("a1", SubtitleTrackSelectionPreference.Track("s1")),
            sessionReporter = reporter
        )
        coordinator.beginPlayback(req)
        assertEquals(1, reporter.started.size)
        assertEquals("a1", reporter.started.first().selectedAudioTrackId)
        assertEquals("s1", reporter.started.first().selectedSubtitleTrackId)
    }

    @Test
    fun serverExternalSubtitleRestoresBySourceIdentity() = runBlocking {
        val runtime = FakePlaybackRuntime()
        runtime.availableSubtitleTracks = listOf(
            SubtitleTrackInfo("external.subtitle.emby-sub-99.0", "zh", "Chinese", isExternal = true)
        )
        val reporter = RecordingSessionReporter()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest(
            sourceUrl = "emby://item/2",
            displayName = "Server Ext",
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            initialTrackSelection = TrackSelectionPreference(subtitleTrack = SubtitleTrackSelectionPreference.ExternalSource("emby-sub-99")),
            sessionReporter = reporter
        )
        coordinator.beginPlayback(req)
        assertEquals("external.subtitle.emby-sub-99.0", runtime.currentSubtitleTrackId)
        assertEquals("external.subtitle.emby-sub-99.0", reporter.started.first().selectedSubtitleTrackId)
    }

    @Test
    fun formatDecodingRetryAndResolverContracts() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("fmt01")
        val saved = MediaFormat(PlaybackProjectionType.EQUIRECTANGULAR_180, 180, PlaybackStereoLayout.SIDE_BY_SIDE)
        store.saveFormat(saved, id)

        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        val req = PlaybackLaunchRequest("file:///vr.mp4", displayName = "VR", versionedIdentity = id)
        coordinator.beginPlayback(req)
        assertEquals(saved, runtime.openedRequests.first().third)

        val failure = PlaybackActiveFailure(
            cause = PlaybackActiveFailure.Cause.RENDERER_FAILED,
            causalPosition = PlaybackPosition(50.0, 1800.0),
            runtimeGeneration = runtime.observationGeneration,
            requestId = req.id,
            mediaSessionId = runtime.activeSessionId!!
        )
        runtime.setUserVisibleIssue(PlaybackDomainIssue.ActivePlaybackFailure(failure))
        runtime.emit(PlaybackRuntimeObservationEvent.ActiveFailure(failure))
        coordinator.retryPlayback()
        assertEquals(listOf(saved), runtime.setFormatCalls)
    }

    @Test
    fun foregroundResumePreparationReloadsNonLoopbackSource() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest("smb://nas/video.mkv", displayName = "SMB Video")
        coordinator.beginPlayback(req)
        assertTrue(coordinator.preparePausedPlaybackForResume(245.0, PersistedPlaybackMode.WINDOW))
        assertEquals(1, runtime.preparedPausedRequests.size)
        assertEquals(245.0, runtime.preparedPausedRequests.first().second, 1e-6)
        assertEquals(PlaybackProductLifecycle.PAUSED, runtime.productLifecycle)
    }

    @Test
    fun playbackModePersistenceAndColdDelivery() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("mode01")
        val deliveredModes = mutableListOf<Pair<PersistedPlaybackMode, Boolean>>()
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        coordinator.onPlaybackModeEntryStarted = { mode, cold ->
            deliveredModes.add(mode to cold)
            mode
        }
        val req = PlaybackLaunchRequest("file:///pan.mp4", displayName = "Pan", versionedIdentity = id)
        coordinator.beginPlayback(req)
        coordinator.savePlaybackMode(PersistedPlaybackMode.PANORAMA)
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        coordinator.beginPlayback(req)
        assertEquals(listOf(PersistedPlaybackMode.WINDOW to true, PersistedPlaybackMode.PANORAMA to true), deliveredModes)
    }

    @Test
    fun formatPersistenceScenarios() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("fmt02")
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        val req = PlaybackLaunchRequest("file:///clip.mp4", displayName = "Clip", versionedIdentity = id)
        coordinator.beginPlayback(req)
        coordinator.applyFormat(PlaybackProjectionType.CUSTOM_ANGLE, 237, PlaybackStereoLayout.TOP_BOTTOM)
        assertEquals(
            MediaFormat(PlaybackProjectionType.CUSTOM_ANGLE, 240, PlaybackStereoLayout.TOP_BOTTOM),
            store.loadValidated(id)?.formatPreference
        )
        coordinator.resetFormat()
        assertNull(store.loadValidated(id)?.formatPreference)
    }

    @Test
    fun newerFormatRequestSupersedesOlderRequest() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("fmt03")
        val gate = CompletableDeferred<Unit>()
        var first = true
        runtime.setFormatHook = {
            if (first) {
                first = false
                gate.await()
            }
        }
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///f.mp4", displayName = "F", versionedIdentity = id))

        val older = async { coordinator.applyFormat(PlaybackProjectionType.EQUIRECTANGULAR_180, 180, PlaybackStereoLayout.SIDE_BY_SIDE) }
        delay(20L)
        coordinator.applyFormat(PlaybackProjectionType.EQUIRECTANGULAR_360, 360, PlaybackStereoLayout.MONO)
        gate.complete(Unit)
        older.await()

        assertEquals(
            MediaFormat(PlaybackProjectionType.EQUIRECTANGULAR_360, 360, PlaybackStereoLayout.MONO),
            store.loadValidated(id)?.formatPreference
        )
    }

    @Test
    fun switchingMediaInvalidatesUnfinishedFormatRequest() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id1 = versioned("sw01")
        val id2 = versioned("sw02")
        val gate = CompletableDeferred<Unit>()
        runtime.setFormatHook = { gate.await() }
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///1.mp4", displayName = "1", versionedIdentity = id1))

        val job = launch { coordinator.applyFormat(PlaybackProjectionType.EQUIRECTANGULAR_360, 360, PlaybackStereoLayout.MONO) }
        delay(20L)
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///2.mp4", displayName = "2", versionedIdentity = id2))
        gate.complete(Unit)
        job.join()

        assertNull(store.loadValidated(id1)?.formatPreference)
        assertNull(store.loadValidated(id2)?.formatPreference)
    }

    @Test
    fun startOverPreservesSavedProgress() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("so01")
        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(600.0, 3600.0)), id)
        val coordinator = PlaybackLaunchCoordinator(runtime, store, preferencesProvider = { PlaybackPreferences(resumePolicy = ResumePolicy.ASK_EVERY_TIME) })
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///so.mp4", displayName = "SO", versionedIdentity = id))
        assertNotNull(coordinator.pendingResumeDecision)
        coordinator.startPendingPlaybackFromBeginning()

        assertEquals(0.0, runtime.openedRequests.first().second, 1e-6)
        assertEquals(ViewingStatus.Resumable(600.0, 3600.0), store.viewingProjection(id.mediaIdentity))
    }

    @Test
    fun playbackIntentWaitsForResumeDecision() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("rd01")
        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(450.0, 3600.0)), id)
        var intentCount = 0
        val coordinator = PlaybackLaunchCoordinator(runtime, store, preferencesProvider = { PlaybackPreferences(resumePolicy = ResumePolicy.ASK_EVERY_TIME) })
        coordinator.onPlaybackIntentStarted = { intentCount += 1 }
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///rd.mp4", displayName = "RD", versionedIdentity = id))

        assertEquals(0, intentCount)
        assertEquals(1, coordinator.resumePromptPresentationCount)
        assertTrue(runtime.openedRequests.isEmpty())

        coordinator.resumePendingPlayback()
        assertEquals(1, intentCount)
        assertEquals(450.0, runtime.openedRequests.first().second, 1e-6)
    }

    @Test
    fun playNextBypassesAskEveryTimeAndResumesSavedProgress() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val idNext = versioned("next01")
        store.applyViewingMutation(ViewingStateMutation.Save(ViewingStatus.Resumable(320.0, 3600.0)), idNext)
        val coordinator = PlaybackLaunchCoordinator(runtime, store, preferencesProvider = { PlaybackPreferences(resumePolicy = ResumePolicy.ASK_EVERY_TIME) })
        coordinator.nextFileProvider = { PlaybackLaunchRequest("file:///ep2.mkv", displayName = "Ep2", versionedIdentity = idNext) }

        coordinator.playEndedContinuation()
        assertNull(coordinator.pendingResumeDecision)
        assertEquals(0, coordinator.resumePromptPresentationCount)
        assertEquals(1, coordinator.automaticResumeBypassCount)
        assertEquals(320.0, runtime.openedRequests.first().second, 1e-6)
    }

    @Test
    fun reopeningUnchangedMediaRestoresTrackSelections() = runBlocking {
        val runtime = FakePlaybackRuntime()
        runtime.availableAudioTracks = listOf(AudioTrackInfo("a0", "en", "English"), AudioTrackInfo("a1", "ja", "Japanese"))
        runtime.availableSubtitleTracks = listOf(SubtitleTrackInfo("s0", "en", "English"), SubtitleTrackInfo("s1", "zh", "Chinese"))
        val store = MediaStateStore()
        val id = versioned("tr01")
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        val req = PlaybackLaunchRequest("file:///tr.mkv", displayName = "TR", versionedIdentity = id)

        coordinator.beginPlayback(req)
        coordinator.selectAudioTrack(runtime.availableAudioTracks[1])
        coordinator.selectSubtitleTrack(runtime.availableSubtitleTracks[1])
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        runtime.currentAudioTrackId = null
        runtime.currentSubtitleTrackId = null
        coordinator.beginPlayback(req)
        assertEquals("a1", runtime.currentAudioTrackId)
        assertEquals("s1", runtime.currentSubtitleTrackId)
    }

    @Test
    fun unavailableAndReplacedRevisionTracks() = runBlocking {
        val runtime = FakePlaybackRuntime()
        runtime.availableAudioTracks = listOf(AudioTrackInfo("a0", "en", "English"), AudioTrackInfo("a1", "ja", "Japanese"))
        val store = MediaStateStore()
        val v1 = versioned("tr02", size = 1000L, mtime = 100L)
        val v2 = versioned("tr02", size = 2000L, mtime = 200L)
        val coordinator = PlaybackLaunchCoordinator(runtime, store)

        coordinator.beginPlayback(PlaybackLaunchRequest("file:///tr2.mkv", displayName = "TR2", versionedIdentity = v1))
        coordinator.selectAudioTrack(runtime.availableAudioTracks[1])
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        runtime.currentAudioTrackId = null
        coordinator.beginPlayback(PlaybackLaunchRequest("file:///tr2.mkv", displayName = "TR2", versionedIdentity = v2))
        assertNull(runtime.currentAudioTrackId)
    }

    @Test
    fun launchRequestViewingAuthorityContract() {
        val localReq = PlaybackLaunchRequest("file:///a.mkv", displayName = "Local")
        assertEquals(ViewingStateAuthority.ENCHRON_PERSISTENCE, localReq.viewingStateAuthority)
        val serverReq = PlaybackLaunchRequest(
            "emby://1",
            displayName = "Emby",
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            startPositionSeconds = 95.0
        )
        assertEquals(ViewingStateAuthority.MEDIA_SERVER, serverReq.viewingStateAuthority)
        assertEquals(95.0, serverReq.startPositionSeconds ?: -1.0, 1e-6)
    }

    @Test
    fun mediaServerAuthorityKeepsOnlyLocalPresentationPreferences() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val id = versioned("srv01")
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        val req = PlaybackLaunchRequest(
            sourceUrl = "emby://item/10",
            displayName = "Server Movie",
            versionedIdentity = id,
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            startPositionSeconds = 120.0
        )
        coordinator.beginPlayback(req)
        coordinator.applyFormat(PlaybackProjectionType.EQUIRECTANGULAR_180, 180, PlaybackStereoLayout.SIDE_BY_SIDE)
        coordinator.savePlaybackMode(PersistedPlaybackMode.PANORAMA)
        runtime.playbackPosition = PlaybackPosition(500.0, 3600.0)
        runtime.actualPlaybackSeconds = 100.0
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        assertNull(store.viewingProjection(id.mediaIdentity))
        assertEquals(
            MediaFormat(PlaybackProjectionType.EQUIRECTANGULAR_180, 180, PlaybackStereoLayout.SIDE_BY_SIDE),
            store.loadValidated(id)?.formatPreference
        )
        assertEquals(PersistedPlaybackMode.PANORAMA, store.loadValidated(id)?.playbackModePreference)
    }

    @Test
    fun mediaServerReportingLifecycleSuite() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val reporter = RecordingSessionReporter()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest(
            sourceUrl = "emby://item/20",
            displayName = "Series",
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            startPositionSeconds = 10.0,
            sessionReporter = reporter
        )
        coordinator.beginPlayback(req)
        assertEquals(1, reporter.started.size)

        runtime.playbackPosition = PlaybackPosition(22.0, 1800.0)
        runtime.emit(PlaybackRuntimeObservationEvent.Diagnostics(runtime.playbackPosition, 12.0))
        runtime.emit(PlaybackRuntimeObservationEvent.Lifecycle(PlaybackProductLifecycle.PAUSED))
        runtime.emit(PlaybackRuntimeObservationEvent.Lifecycle(PlaybackProductLifecycle.PLAYING))
        runtime.emit(PlaybackRuntimeObservationEvent.SeekCompleted(300.0))
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        assertEquals(
            listOf(
                PlaybackProgressReason.TIME_UPDATE,
                PlaybackProgressReason.PAUSE,
                PlaybackProgressReason.UNPAUSE,
                PlaybackProgressReason.TIME_UPDATE
            ),
            reporter.progressed.map { it.second }
        )
        assertEquals(1, reporter.stopped.size)
    }

    @Test
    fun mediaServerPlayChoiceWaitsForResumeDecision() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val coordinator = PlaybackLaunchCoordinator(runtime, preferencesProvider = { PlaybackPreferences(resumePolicy = ResumePolicy.ASK_EVERY_TIME) })
        var chosen: Boolean? = null
        coordinator.decideResume(fromSeconds = 240.0) { chosen = it }
        assertNotNull(coordinator.pendingResumeDecision)
        assertNull(chosen)
        coordinator.resumePendingPlayback()
        assertEquals(true, chosen)
    }

    @Test
    fun deferredSubtitleIntentAndDelayedServerReporting() = runBlocking {
        val runtime = FakePlaybackRuntime()
        runtime.autoTransitionToPlayingOnOpen = false
        val reporter = RecordingSessionReporter()
        val coordinator = PlaybackLaunchCoordinator(runtime)
        val req = PlaybackLaunchRequest(
            sourceUrl = "emby://item/30",
            displayName = "Delayed",
            viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
            sessionReporter = reporter
        )
        coordinator.beginPlayback(req)
        assertTrue(reporter.started.isEmpty())

        val intent = SubtitleSelectionIntent()
        intent.restore(SubtitleTrackSelectionPreference.ExternalSource("ext-7"))
        intent.select(SubtitleTrackSelectionPreference.Track("s-user"))
        intent.restore(SubtitleTrackSelectionPreference.Off)
        assertEquals(SubtitleTrackSelectionPreference.Track("s-user"), intent.preference)

        runtime.productLifecycle = PlaybackProductLifecycle.PLAYING
        runtime.emit(PlaybackRuntimeObservationEvent.Lifecycle(PlaybackProductLifecycle.PLAYING))
        assertEquals(1, reporter.started.size)
        runtime.emit(PlaybackRuntimeObservationEvent.SubtitleSelectionChanged)
        assertEquals(PlaybackProgressReason.SUBTITLE_TRACK_CHANGE, reporter.progressed.last().second)
    }

    @Test
    fun episodeScopeTrackInheritance() = runBlocking {
        val runtime = FakePlaybackRuntime()
        val store = MediaStateStore()
        val coordinator = PlaybackLaunchCoordinator(runtime, store)
        val scope = TrackPreferenceScope.file("smb://nas", "/Shows/Dune", "Dune.S01E01.mkv")
        assertNotNull(scope)
        val scopeEp2 = TrackPreferenceScope.file("smb://nas", "/Shows/Dune", "Dune.S01E02.mkv")
        assertEquals(scope, scopeEp2)

        runtime.availableAudioTracks = listOf(
            AudioTrackInfo("ep1-a0", "en", "English", codecName = "eac3", channelCount = 6),
            AudioTrackInfo("ep1-a1", "ja", "Japanese", codecName = "flac", channelCount = 2)
        )
        runtime.availableSubtitleTracks = listOf(
            SubtitleTrackInfo("ep1-s0", "en", "English"),
            SubtitleTrackInfo("ep1-s1", "zh", "Simplified Chinese")
        )
        coordinator.beginPlayback(
            PlaybackLaunchRequest("smb://nas/Shows/Dune/Dune.S01E01.mkv", displayName = "Ep1", trackPreferenceScope = scope)
        )
        coordinator.selectAudioTrack(runtime.availableAudioTracks[1])
        coordinator.selectSubtitleTrack(runtime.availableSubtitleTracks[1])
        coordinator.stopPlayback(PlaybackLeaveReason.BACK_BUTTON)

        runtime.availableAudioTracks = listOf(
            AudioTrackInfo("ep2-a0", "en", "English", codecName = "eac3", channelCount = 6),
            AudioTrackInfo("ep2-a1", "ja", "Japanese", codecName = "flac", channelCount = 2)
        )
        runtime.availableSubtitleTracks = listOf(
            SubtitleTrackInfo("ep2-s0", "en", "English"),
            SubtitleTrackInfo("ep2-s1", "zh", "Simplified Chinese")
        )
        runtime.currentAudioTrackId = null
        runtime.currentSubtitleTrackId = null
        coordinator.beginPlayback(
            PlaybackLaunchRequest("smb://nas/Shows/Dune/Dune.S01E02.mkv", displayName = "Ep2", trackPreferenceScope = scopeEp2)
        )
        assertEquals("ep2-a1", runtime.currentAudioTrackId)
        assertEquals("ep2-s1", runtime.currentSubtitleTrackId)
    }

    @Test
    fun trackDescriptorsResolveByLanguageAndSource() {
        val tracks = listOf(
            AudioTrackInfo("a0", "en", "English Stereo", codecName = "aac", channelCount = 2),
            AudioTrackInfo("a1", "en", "English Atmos", codecName = "eac3", channelCount = 6, isDefault = true),
            AudioTrackInfo("a2", "ja", "Japanese", codecName = "aac", channelCount = 2)
        )
        val desc = AudioTrackDescriptor(languageCode = "en", displayName = "English Atmos", codecName = "eac3", channelCount = 6)
        assertEquals("a1", TrackPreferenceResolver.audioTrackId(desc, tracks))

        val subs = listOf(
            SubtitleTrackInfo("sub-0", "en", "English", isExternal = false),
            SubtitleTrackInfo("external.subtitle.srcA.0", "en", "English External", isExternal = true)
        )
        assertEquals(
            SubtitleTrackSelectionPreference.Track("sub-0"),
            TrackPreferenceResolver.subtitleSelection(SubtitleTrackDescriptor.Embedded("en", "English"), subs)
        )
        assertEquals(
            SubtitleTrackSelectionPreference.ExternalSource("srcA"),
            TrackPreferenceResolver.subtitleSelection(SubtitleTrackDescriptor.External("en", "English External"), subs)
        )
        assertEquals(
            SubtitleTrackSelectionPreference.Off,
            TrackPreferenceResolver.subtitleSelection(SubtitleTrackDescriptor.Off, subs)
        )
    }

    @Test
    fun unmetCapabilityClassification() {
        val prores = UnmetCapability.all(PlaybackCapabilityFacts(codecName = "prores_ks", rendererFailedToDecode = true))
        assertEquals(1, prores.size)
        assertEquals("codec.noDeviceDecoder", prores.first().id)
        assertTrue(prores.first().preventsPlayback)

        val degraded = UnmetCapability.all(
            PlaybackCapabilityFacts(
                codecName = "hevc",
                sourceIsMultiview = true,
                deliveredIsMultiview = false,
                audioRetired = true
            )
        )
        assertEquals(listOf("video.multiviewFlattened", "audio.retired"), degraded.map { it.id })
        assertTrue(degraded.none { it.preventsPlayback })
    }

    @Test
    fun displayGeometryAndPersistence() {
        val anamorphic = PlaybackMediaProfile.create(
            projectionType = PlaybackProjectionType.FLAT,
            stereoLayout = PlaybackStereoLayout.MONO,
            hdrType = PlaybackHdrType.SDR,
            resolution = VideoResolution(1440, 1080),
            pixelAspectRatio = PixelAspectRatio.create(4, 3)
        )
        val dims = anamorphic.displayDimensions(PlaybackStereoLayout.MONO)
        assertEquals(1920.0, dims.width, 1e-6)
        assertEquals(1080.0, dims.height, 1e-6)

        val sbsDims = anamorphic.displayDimensions(PlaybackStereoLayout.SIDE_BY_SIDE)
        assertEquals(960.0, sbsDims.width, 1e-6)
        assertEquals(1080.0, sbsDims.height, 1e-6)

        val tbDims = PlaybackStereoLayout.TOP_BOTTOM.outputDisplayDimensions(1920, 2160)
        assertEquals(1920.0, tbDims.width, 1e-6)
        assertEquals(1080.0, tbDims.height, 1e-6)

        assertEquals(PixelAspectRatio.SQUARE, PixelAspectRatio.create(0, -1))
        assertSame(PixelAspectRatio.SQUARE, PlaybackMediaProfile.create(
            projectionType = PlaybackProjectionType.FLAT,
            hdrType = PlaybackHdrType.SDR,
            resolution = VideoResolution(1920, 1080)
        ).pixelAspectRatio)
    }

    @Test
    fun immersiveSeekFeedbackPlacementMatchesUpstreamDockedAndPanoramaGeometry() {
        val quietRoomScreen = ImmersiveSeekFeedbackScreenPose(
            center = com.xiongzhipeng.enchron.environment.Vec3f(0f, 3.0f, -12.0f),
            forward = com.xiongzhipeng.enchron.environment.Vec3f(0f, 0f, 1f),
            rotation = com.xiongzhipeng.enchron.environment.Quat4f.IDENTITY,
            widthMeters = 14.222222f,
            heightMeters = 8.0f
        )
        val docked = ImmersiveSeekFeedbackPlacement.resolve(
            isPanorama = false,
            screenPose = quietRoomScreen,
            dockedElevationDegrees = 0f
        )
        val expectedMeshScale = 14.222222f
        assertEquals(0f, docked.position.x, 1e-4f)
        assertEquals(3.0f, docked.position.y, 1e-4f)
        assertEquals(-12.0f + 0.04f * expectedMeshScale, docked.position.z, 1e-4f)
        assertEquals(
            expectedMeshScale * ImmersiveSeekFeedbackPlacement.PICO_ATTACHMENT_SCALE_TO_VISIONOS,
            docked.scale,
            1e-4f
        )

        val oceanScreen = ImmersiveSeekFeedbackScreenPose(
            center = com.xiongzhipeng.enchron.environment.Vec3f(0f, 9.0f, -30.0f),
            forward = com.xiongzhipeng.enchron.environment.Vec3f(0f, 0f, 1f),
            rotation = com.xiongzhipeng.enchron.environment.Quat4f.IDENTITY,
            widthMeters = 35.555557f,
            heightMeters = 20.0f
        )
        val dockedOcean = ImmersiveSeekFeedbackPlacement.resolve(
            isPanorama = false,
            screenPose = oceanScreen,
            dockedElevationDegrees = 0f
        )
        assertEquals(dockedOcean.scale / docked.scale, 20.0f / 8.0f, 1e-4f)

        val panorama = ImmersiveSeekFeedbackPlacement.resolve(
            isPanorama = true,
            screenPose = quietRoomScreen,
            dockedElevationDegrees = 25f
        )
        assertEquals(0f, panorama.position.x, 1e-4f)
        assertEquals(ImmersiveSeekFeedbackPlacement.PANORAMA_EYE_HEIGHT_METERS, panorama.position.y, 1e-4f)
        assertEquals(-2.0f, panorama.position.z, 1e-4f)
        assertEquals(
            2.43f * ImmersiveSeekFeedbackPlacement.PICO_ATTACHMENT_SCALE_TO_VISIONOS,
            panorama.scale,
            1e-4f
        )
    }
}
