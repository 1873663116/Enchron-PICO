package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.PlaybackEndReason
import com.xiongzhipeng.enchron.playbackcore.PlaybackFailureKind
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.PlaybackSessionController
import com.xiongzhipeng.enchron.playbackcore.SpatialSurfaceOwnershipMachine
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnershipPhase
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.UUID

class PlaybackRuntimeTest {
    @Test
    fun viewingStateStoreTracksResumeAndWatchedThreshold() {
        val tempDir = Files.createTempDirectory("enchron_viewing").toFile()
        val store = ViewingStateStore(tempDir.resolve("viewing.json"))

        val early = store.recordProgress("ep1", positionUs = 5_000_000L, durationUs = 1_200_000_000L)
        assertEquals(0L, early.positionUs)
        assertFalse(early.watched)

        val mid = store.recordProgress("ep1", positionUs = 450_000_000L, durationUs = 1_200_000_000L)
        assertEquals(450_000_000L, mid.positionUs)
        assertFalse(mid.watched)

        val reloaded = ViewingStateStore(tempDir.resolve("viewing.json"))
        assertEquals(450_000_000L, reloaded.get("ep1")?.positionUs)

        val end = store.recordProgress("ep1", positionUs = 1_160_000_000L, durationUs = 1_200_000_000L)
        assertTrue(end.watched)
        assertEquals(0L, end.positionUs)
        tempDir.deleteRecursively()
    }

    @Test
    fun trackPreferenceStorePersistsSeriesAudioAndSubtitleChoices() {
        val tempDir = Files.createTempDirectory("enchron_tracks").toFile()
        val store = TrackPreferenceStore(tempDir.resolve("tracks.json"))
        store.saveAudioPreference("series:eighty-six", "jpn", "Japanese 5.1")
        store.saveSubtitlePreference("series:eighty-six", "chi", "Simplified Chinese", disabled = false)

        val reloaded = TrackPreferenceStore(tempDir.resolve("tracks.json"))
        val pref = reloaded.get("series:eighty-six")
        assertNotNull(pref)
        assertEquals("jpn", pref?.preferredAudioLanguage)
        assertEquals("chi", pref?.preferredSubtitleLanguage)
        assertFalse(pref?.subtitlesDisabled == true)

        reloaded.saveSubtitlePreference("series:eighty-six", null, null, disabled = true)
        assertTrue(reloaded.get("series:eighty-six")?.subtitlesDisabled == true)
        tempDir.deleteRecursively()
    }

    @Test
    fun serverCertificateChangedLocksPlaybackUntilExplicitStop() {
        val runtime = PlaybackRuntime()
        runtime.reportServerCertificateChanged("media.lan", "AA:BB", "CC:DD")
        assertTrue(runtime.uiState.value.isPlaybackLocked)
        assertEquals("ServerCertificateChanged", runtime.uiState.value.activeIssue?.code)

        runtime.dismissIssue()
        assertTrue(runtime.uiState.value.isPlaybackLocked)
        assertNotNull(runtime.uiState.value.activeIssue)

        runtime.stopPlayback()
        assertFalse(runtime.uiState.value.isPlaybackLocked)
        assertNull(runtime.uiState.value.activeIssue)
    }

    @Test
    fun externalVideoSessionSupportsImmersiveCinemaAndEnvironmentSwitching() {
        val runtime = PlaybackRuntime()
        var stopCalled = false
        runtime.beginExternalVideoSession(
            ExternalVideoSessionDescriptor(
                sessionId = "moonlight:1",
                title = "Desktop",
                width = 1920,
                height = 1080,
                fps = 60,
                onSurfaceReady = {},
                onSurfaceDetached = {},
                onStopRequested = { stopCalled = true }
            )
        )
        assertTrue(runtime.uiState.value.isActive)
        assertEquals(PlaybackPresentation.WINDOW, runtime.uiState.value.presentation)

        assertEquals(PlaybackPresentation.DOCKED, runtime.enterImmersive(CinemaEnvironmentId.TIDAL))
        assertEquals(CinemaEnvironmentId.TIDAL, runtime.uiState.value.environment)
        runtime.setAppearance(EnvironmentAppearance.LIGHT)
        assertEquals(EnvironmentAppearance.LIGHT, runtime.uiState.value.appearance)

        assertEquals(PlaybackPresentation.WINDOW, runtime.exitImmersive())
        runtime.endExternalVideoSession()
        assertTrue(stopCalled)
        assertFalse(runtime.uiState.value.isActive)
    }

    @Test
    fun pictureFormatProjectionSwapTransitionsBetweenWindowAndPortal() {
        val runtime = PlaybackRuntime()
        runtime.setPictureFormat(VideoPictureFormat(projectionKind = VideoProjectionKind.VR180))
        assertEquals(PlaybackPresentation.PORTAL, runtime.uiState.value.presentation)
        assertEquals(PlaybackPresentation.PANORAMA, runtime.enterImmersive())
        assertEquals(PlaybackPresentation.PORTAL, runtime.exitImmersive())
        runtime.setPictureFormat(VideoPictureFormat(projectionKind = VideoProjectionKind.RECTANGULAR))
        assertEquals(PlaybackPresentation.WINDOW, runtime.uiState.value.presentation)
    }

    @Test
    fun formatPreferenceStorePersistsNormalizesAndRemovesMediaOverrides() {
        val tempDir = Files.createTempDirectory("enchron_format_prefs").toFile()
        val file = tempDir.resolve("format_preferences.json")
        val store = FormatPreferenceStore(file)

        store.save(
            mediaId = "local:/TestMedia/180_sbs.mp4",
            format = VideoPictureFormat(
                projectionKind = VideoProjectionKind.CUSTOM_ANGLE,
                horizontalFieldOfViewDegrees = 214,
                viewPackingKind = VideoViewPackingKind.SIDE_BY_SIDE,
                isUserOverride = true
            )
        )

        val reloaded = FormatPreferenceStore(file)
        val saved = reloaded.get("local:/TestMedia/180_sbs.mp4")
        assertNotNull(saved)
        assertEquals("CUSTOM_ANGLE", saved?.projectionKind)
        assertEquals(210, saved?.horizontalFieldOfViewDegrees)
        assertEquals("SIDE_BY_SIDE", saved?.viewPackingKind)

        val source = VideoPictureFormat(
            projectionKind = VideoProjectionKind.RECTANGULAR,
            viewPackingKind = VideoViewPackingKind.MONO,
            colorTransfer = "smpte2084",
            colorPrimaries = "bt2020"
        )
        val merged = saved!!.applyTo(source)
        assertEquals(VideoProjectionKind.CUSTOM_ANGLE, merged.projectionKind)
        assertEquals(210, merged.horizontalFieldOfViewDegrees)
        assertEquals(VideoViewPackingKind.SIDE_BY_SIDE, merged.viewPackingKind)
        assertTrue(merged.isUserOverride)
        assertEquals("smpte2084", merged.colorTransfer)
        assertTrue(merged.isHdr)

        reloaded.remove("local:/TestMedia/180_sbs.mp4")
        assertNull(FormatPreferenceStore(file).get("local:/TestMedia/180_sbs.mp4"))
        assertFalse(file.exists())
        tempDir.deleteRecursively()
    }

    @Test
    fun immersiveSurfaceTapSummonsDismissesMenuAndRespectsStreamingAndLock() {
        val runtime = PlaybackRuntime()
        runtime.enterImmersive(CinemaEnvironmentId.QUIET_ROOM)
        assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.presentation)

        runtime.hideControls()
        assertFalse(runtime.uiState.value.controlsVisible)
        runtime.handleImmersiveSurfaceTap()
        assertTrue(runtime.uiState.value.controlsVisible)

        runtime.openMenu(PlayerMenuRoute.AUDIO_TRACKS)
        assertEquals(PlayerMenuRoute.AUDIO_TRACKS, runtime.uiState.value.activeMenu)
        runtime.handleImmersiveSurfaceTap()
        assertEquals(PlayerMenuRoute.NONE, runtime.uiState.value.activeMenu)
        assertTrue(runtime.uiState.value.controlsVisible)

        runtime.handleImmersiveSurfaceTap()
        assertFalse(runtime.uiState.value.controlsVisible)

        runtime.setPictureFormat(VideoPictureFormat(projectionKind = VideoProjectionKind.VR180))
        runtime.enterImmersive()
        assertEquals(PlaybackPresentation.PANORAMA, runtime.uiState.value.presentation)
        runtime.hideControls()
        runtime.handleImmersiveSurfaceTap()
        assertTrue(runtime.uiState.value.controlsVisible)
        runtime.handleImmersiveSurfaceTap()
        assertFalse(runtime.uiState.value.controlsVisible)

        runtime.beginExternalVideoSession(
            ExternalVideoSessionDescriptor(
                sessionId = "moonlight:tap",
                title = "Desktop",
                width = 1920,
                height = 1080,
                fps = 60,
                onSurfaceReady = {},
                onSurfaceDetached = {},
                onStopRequested = {}
            ),
            presentation = PlaybackPresentation.DOCKED
        )
        assertFalse(runtime.uiState.value.controlsVisible)
        runtime.handleImmersiveSurfaceTap()
        assertFalse(runtime.uiState.value.controlsVisible)
    }

    @Test
    fun immersiveVideoInteractionSurfaceGeometryCoversDockedAndPanoramaModes() {
        val docked = ImmersiveVideoInteractionSurfaceGeometry.dockedBox(14.22f, 8.0f)
        assertEquals(14.22f, docked.widthMeters, 1e-3f)
        assertEquals(8.0f, docked.heightMeters, 1e-3f)
        assertTrue(docked.thicknessMeters > 0f)
        assertTrue(docked.frontOffsetMeters > 0f)

        val fallback = ImmersiveVideoInteractionSurfaceGeometry.dockedBox(Float.NaN, -1f)
        assertTrue(fallback.widthMeters > 0f)
        assertTrue(fallback.heightMeters > 0f)

        assertEquals(
            PanoramaInteractionCoverage.FRONT_180,
            ImmersiveVideoInteractionSurfaceGeometry.panoramaCoverage(
                VideoPictureFormat(projectionKind = VideoProjectionKind.VR180)
            )
        )
        assertEquals(
            PanoramaInteractionCoverage.FRONT_180,
            ImmersiveVideoInteractionSurfaceGeometry.panoramaCoverage(
                VideoPictureFormat(
                    projectionKind = VideoProjectionKind.CUSTOM_ANGLE,
                    horizontalFieldOfViewDegrees = 180
                )
            )
        )
        assertEquals(
            PanoramaInteractionCoverage.FULL_360,
            ImmersiveVideoInteractionSurfaceGeometry.panoramaCoverage(
                VideoPictureFormat(
                    projectionKind = VideoProjectionKind.CUSTOM_ANGLE,
                    horizontalFieldOfViewDegrees = 200
                )
            )
        )
        assertEquals(
            PanoramaInteractionCoverage.FULL_360,
            ImmersiveVideoInteractionSurfaceGeometry.panoramaCoverage(
                VideoPictureFormat(projectionKind = VideoProjectionKind.EQUIRECTANGULAR360)
            )
        )

        val radius180 = ImmersiveVideoInteractionSurfaceGeometry.panoramaShellRadius(8.0f)
        assertTrue(radius180 < 8.0f && radius180 >= 2.0f)
        val panels180 = ImmersiveVideoInteractionSurfaceGeometry.panoramaPanels(
            PanoramaInteractionCoverage.FRONT_180,
            radius180
        )
        assertEquals(5, panels180.size)
        assertTrue(panels180.any { it.name == "front" && it.position.z < 0f })

        val radius360 = ImmersiveVideoInteractionSurfaceGeometry.panoramaShellRadius(10.0f)
        assertTrue(radius360 < 10.0f && radius360 <= 8.0f)
        val panels360 = ImmersiveVideoInteractionSurfaceGeometry.panoramaPanels(
            PanoramaInteractionCoverage.FULL_360,
            radius360
        )
        assertEquals(6, panels360.size)
        assertTrue(panels360.any { it.name == "back" && it.position.z > 0f })
    }

    @Test
    fun surfaceGestureControllerDrivesControlsAndRespectsShortcutSettingsAcrossModes() {
        val runtime = PlaybackRuntime()
        runtime.setHoldPlaybackSpeed(3.0f)
        assertEquals(3.0f, runtime.uiState.value.holdPlaybackSpeed, 1e-4f)

        runtime.setPlaybackShortcutsEnabled(false)
        runtime.togglePrecisionTimeline()
        assertFalse(runtime.uiState.value.precisionTimelineExpanded)

        val owner = UUID.randomUUID()
        assertTrue(runtime.uiState.value.controlsVisible)
        assertTrue(runtime.beginSurfaceGesture(owner))
        runtime.endSurfaceGesture(owner)
        assertFalse(runtime.uiState.value.controlsVisible)

        assertTrue(runtime.beginSurfaceGesture(owner))
        runtime.endSurfaceGesture(owner)
        assertTrue(runtime.uiState.value.controlsVisible)

        runtime.setPlaybackShortcutsEnabled(true)
        runtime.togglePrecisionTimeline()
        assertTrue(runtime.uiState.value.precisionTimelineExpanded)

        runtime.hideControls()
        assertFalse(runtime.uiState.value.controlsVisible)
        assertTrue(runtime.beginSurfaceGesture(owner))
        runtime.endSurfaceGesture(owner)
        assertFalse(runtime.uiState.value.controlsVisible)
        assertEquals(PlaybackSurfaceGesturePhase.WAITING_FOR_SECOND_TAP, runtime.uiState.value.surfaceGesturePhase)

        Thread.sleep(420L)
        assertTrue(runtime.uiState.value.controlsVisible)
        assertEquals(PlaybackSurfaceGesturePhase.IDLE, runtime.uiState.value.surfaceGesturePhase)
    }

    @Test
    fun endedStateTransportAvailabilityAndRecoveryFollowUpstreamSemantics() {
        val item1 = PlaybackQueueItem(id = "ep1", title = "Episode 1")
        val item2 = PlaybackQueueItem(id = "ep2", title = "Episode 2")
        val endedPipeline = PlaybackPipelineSnapshot(
            status = PlaybackPipelineStatus.ENDED,
            endReason = PlaybackEndReason.NATURAL_COMPLETION,
            positionUs = 60_000_000L,
            durationUs = 60_000_000L
        )

        val repeatState = PlaybackUiState(
            isActive = true,
            queue = listOf(item1),
            currentQueueIndex = 0,
            endBehavior = PlaybackEndBehavior.REPEAT_ONE,
            pipeline = endedPipeline
        )
        assertEquals(PlaybackProductLifecycle.ENDED, repeatState.productLifecycle)
        assertEquals(PlaybackPrimaryTransportAction.REPLAY, repeatState.transportAvailability.primaryAction)
        assertTrue(repeatState.transportAvailability.primaryActionEnabled)
        assertFalse(repeatState.transportAvailability.canSkipForward)
        assertFalse(repeatState.transportAvailability.canStepForward)

        val playNextUnavailable = repeatState.copy(endBehavior = PlaybackEndBehavior.PLAY_NEXT)
        assertEquals(PlaybackPrimaryTransportAction.PLAY_NEXT, playNextUnavailable.transportAvailability.primaryAction)
        assertFalse(playNextUnavailable.transportAvailability.primaryActionEnabled)

        val playNextAvailable = repeatState.copy(
            queue = listOf(item1, item2),
            currentQueueIndex = 0,
            endBehavior = PlaybackEndBehavior.PLAY_NEXT
        )
        assertEquals(PlaybackPrimaryTransportAction.PLAY_NEXT, playNextAvailable.transportAvailability.primaryAction)
        assertTrue(playNextAvailable.transportAvailability.primaryActionEnabled)

        val recoveringFromEnded = repeatState.copy(endedRecoveryInFlight = true)
        assertEquals(PlaybackProductLifecycle.PAUSED, recoveringFromEnded.productLifecycle)
        assertEquals(PlaybackPrimaryTransportAction.PLAY, recoveringFromEnded.transportAvailability.primaryAction)
        assertTrue(recoveringFromEnded.transportAvailability.canSkipForward)

        val waitingState = repeatState.copy(isWaitingForData = true)
        assertFalse(waitingState.transportAvailability.primaryActionEnabled)

        val runtime = PlaybackRuntime()
        runtime.setEndBehavior(PlaybackEndBehavior.PLAY_NEXT)
        assertEquals(PlaybackEndBehavior.PLAY_NEXT, runtime.uiState.value.endBehavior)
        runtime.resetCleanState()
        assertEquals(PlaybackEndBehavior.PLAY_NEXT, runtime.uiState.value.endBehavior)
    }

    @Test
    fun viewingStateStoreRecordCompletedMarksWatchedWithoutRequireThreshold() {
        val tempDir = Files.createTempDirectory("enchron_viewing_completed").toFile()
        val store = ViewingStateStore(tempDir.resolve("viewing.json"))
        val rec = store.recordCompleted("short-clip", durationUs = 4_000_000L)
        assertTrue(rec.watched)
        assertEquals(0L, rec.positionUs)
        assertEquals(4_000_000L, rec.durationUs)
        tempDir.deleteRecursively()
    }

    @Test
    fun viewingStateStoreApplySessionEvidenceEnforcesUpstreamPolicyAndFlow() {
        val tempDir = Files.createTempDirectory("enchron_viewing_policy").toFile()
        val store = ViewingStateStore(tempDir.resolve("viewing.json"))

        val shortMutation = store.applySessionEvidence(
            mediaId = "short-clip",
            evidence = PlaybackSessionEvidence(
                durationSeconds = 300.0,
                positionSeconds = 120.0,
                actualPlaybackSeconds = 30.0,
                endedNaturally = false
            )
        )
        assertEquals(ViewingStateMutation.Remove, shortMutation)
        assertNull(store.get("short-clip"))

        val briefMutation = store.applySessionEvidence(
            mediaId = "movie-1",
            evidence = PlaybackSessionEvidence(
                durationSeconds = 3600.0,
                positionSeconds = 400.0,
                actualPlaybackSeconds = 10.0,
                endedNaturally = false
            )
        )
        assertEquals(ViewingStateMutation.Unchanged, briefMutation)
        assertNull(store.get("movie-1"))

        val resumableMutation = store.applySessionEvidence(
            mediaId = "movie-1",
            evidence = PlaybackSessionEvidence(
                durationSeconds = 3600.0,
                positionSeconds = 400.0,
                actualPlaybackSeconds = 20.0,
                endedNaturally = false
            )
        )
        assertTrue(resumableMutation is ViewingStateMutation.Save)
        assertEquals(400_000_000L, store.recordsFlow.value["movie-1"]?.positionUs)
        assertFalse(store.recordsFlow.value["movie-1"]?.watched == true)

        val nearEndMutation = store.applySessionEvidence(
            mediaId = "movie-1",
            evidence = PlaybackSessionEvidence(
                durationSeconds = 3600.0,
                positionSeconds = 3400.0,
                actualPlaybackSeconds = 20.0,
                endedNaturally = false
            )
        )
        assertEquals(ViewingStateMutation.Remove, nearEndMutation)
        assertNull(store.get("movie-1"))

        val completedMutation = store.applySessionEvidence(
            mediaId = "movie-1",
            evidence = PlaybackSessionEvidence(
                durationSeconds = 3600.0,
                positionSeconds = 3600.0,
                actualPlaybackSeconds = 2.0,
                endedNaturally = true
            )
        )
        assertTrue(completedMutation is ViewingStateMutation.Save)
        assertTrue(store.recordsFlow.value["movie-1"]?.watched == true)
        assertEquals(0L, store.recordsFlow.value["movie-1"]?.positionUs)
        tempDir.deleteRecursively()
    }

    @Test
    fun seekIndicationControllerNotifiesCallbackOnDelayAndCompletion() = runBlocking {
        val sm = PlaybackLoadingStateMachine { 100L }
        sm.beginOpening(1L, "req-1", "tech-1")
        sm.presentationBecameUsable("tech-1", 1L)
        var notifications = 0
        val controller = PlaybackSeekIndicationController(sm, this) { notifications += 1 }
        assertEquals(500L, controller.seekIndicationDelayMs)
        controller.seekIndicationDelayMs = 30L

        val token = controller.beginSeek(12.0, "tech-1", 1L)
        delay(60L)
        assertEquals(PlaybackLoadingStage.SEEKING, sm.state.stage)
        assertEquals(1, notifications)
        controller.completeSeek(token, "tech-1", 1L)
        assertEquals(PlaybackLoadingState.None, sm.state)
        assertEquals(2, notifications)
        controller.cancelAll()
    }

    @Test
    fun trackPreferenceStoreNormalizesUndefinedLanguageAndPreservesDescriptors() {
        val tempDir = Files.createTempDirectory("enchron_track_norm").toFile()
        val store = TrackPreferenceStore(tempDir.resolve("tracks.json"))
        store.saveAudioPreference(
            scopeKey = "scope-a",
            language = "und",
            title = "Director Commentary",
            codec = "ac3",
            channels = 6
        )
        store.saveSubtitlePreference(
            scopeKey = "scope-a",
            language = "UNKNOWN",
            title = "ASS Fansub",
            disabled = false,
            isExternal = true
        )

        val reloaded = TrackPreferenceStore(tempDir.resolve("tracks.json"))
        val pref = reloaded.get("scope-a")
        assertNotNull(pref)
        assertNull(pref?.preferredAudioLanguage)
        assertEquals("Director Commentary", pref?.preferredAudioTitle)
        assertEquals("ac3", pref?.preferredAudioCodec)
        assertEquals(6, pref?.preferredAudioChannels)
        assertNull(pref?.preferredSubtitleLanguage)
        assertEquals("ASS Fansub", pref?.preferredSubtitleTitle)
        assertEquals(true, pref?.preferredSubtitleIsExternal)
        tempDir.deleteRecursively()
    }

    @Test
    fun immersivePresentationTransitionsGateAndCancelControllerSurfaceHandoff() {
        val ownership = SpatialSurfaceOwnershipMachine()
        ownership.attach(SurfaceOwnerKind.WINDOW)
        assertEquals(SurfaceOwnershipPhase.ATTACHED, ownership.currentState().phase)
        assertTrue(ownership.currentState().canSubmitDecodedFrame)

        val controller = PlaybackSessionController(null, ownership)
        val runtime = PlaybackRuntime(controller = controller)
        try {
            val noOpRollbackGen = ownership.currentState().generation
            runtime.rollbackPresentationTransition()
            assertEquals(noOpRollbackGen, ownership.currentState().generation)
            assertEquals(SurfaceOwnershipPhase.ATTACHED, ownership.currentState().phase)

            val enterTransition = runtime.beginEnterImmersiveTransition(CinemaEnvironmentId.QUIET_ROOM)
            assertNotNull(enterTransition)
            val duringEnter = ownership.currentState()
            assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, duringEnter.phase)
            assertEquals(SurfaceOwnerKind.WINDOW, duringEnter.activeOwner)
            assertEquals(SurfaceOwnerKind.STAGE, duringEnter.pendingOwner)
            assertFalse(duringEnter.canSubmitDecodedFrame)

            assertNull(runtime.beginEnterImmersiveTransition(CinemaEnvironmentId.TIDAL))
            assertEquals(duringEnter.generation, ownership.currentState().generation)

            runtime.rollbackPresentationTransition()
            val afterEnterRollback = ownership.currentState()
            assertEquals(SurfaceOwnershipPhase.ATTACHED, afterEnterRollback.phase)
            assertEquals(SurfaceOwnerKind.WINDOW, afterEnterRollback.activeOwner)
            assertEquals(SurfaceOwnerKind.NONE, afterEnterRollback.pendingOwner)
            assertTrue(afterEnterRollback.canSubmitDecodedFrame)
            assertEquals(PlaybackPresentation.WINDOW, runtime.uiState.value.settledPresentation)

            assertNotNull(runtime.beginEnterImmersiveTransition(CinemaEnvironmentId.QUIET_ROOM))
            ownership.attach(SurfaceOwnerKind.STAGE)
            ownership.completeDynamicSwitch(succeeded = true)
            runtime.commitPresentationTransition()
            assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.settledPresentation)
            assertEquals(SurfaceOwnerKind.STAGE, ownership.currentState().activeOwner)
            assertEquals(SurfaceOwnershipPhase.ATTACHED, ownership.currentState().phase)

            val exitTransition = runtime.beginExitImmersiveTransition()
            assertNotNull(exitTransition)
            val duringExit = ownership.currentState()
            assertEquals(SurfaceOwnershipPhase.SWITCHING_DYNAMIC, duringExit.phase)
            assertEquals(SurfaceOwnerKind.STAGE, duringExit.activeOwner)
            assertEquals(SurfaceOwnerKind.WINDOW, duringExit.pendingOwner)
            assertFalse(duringExit.canSubmitDecodedFrame)

            assertNull(runtime.beginExitImmersiveTransition())
            assertEquals(duringExit.generation, ownership.currentState().generation)

            runtime.rollbackPresentationTransition()
            val afterExitRollback = ownership.currentState()
            assertEquals(SurfaceOwnershipPhase.ATTACHED, afterExitRollback.phase)
            assertEquals(SurfaceOwnerKind.STAGE, afterExitRollback.activeOwner)
            assertEquals(SurfaceOwnerKind.NONE, afterExitRollback.pendingOwner)
            assertTrue(afterExitRollback.canSubmitDecodedFrame)
            assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.settledPresentation)
        } finally {
            controller.close()
        }
    }

    @Test
    fun endedQueueAvailabilityMatchesPlayNextAndReplayAtEachQueuePosition() {
        val ep1 = PlaybackQueueItem(id = "ep1", title = "Episode 1")
        val ep2 = PlaybackQueueItem(id = "ep2", title = "Episode 2")
        val endedSnap = PlaybackPipelineSnapshot(
            status = PlaybackPipelineStatus.ENDED,
            endReason = PlaybackEndReason.NATURAL_COMPLETION,
            positionUs = 30_000_000L,
            durationUs = 30_000_000L
        )

        val playNextFirst = PlaybackUiState(
            isActive = true,
            queue = listOf(ep1, ep2),
            currentQueueIndex = 0,
            endBehavior = PlaybackEndBehavior.PLAY_NEXT,
            pipeline = endedSnap
        )
        assertTrue(playNextFirst.hasNextInQueue)
        assertEquals(PlaybackPrimaryTransportAction.PLAY_NEXT, playNextFirst.transportAvailability.primaryAction)
        assertTrue(playNextFirst.transportAvailability.primaryActionEnabled)

        val playNextLast = playNextFirst.copy(currentQueueIndex = 1)
        assertFalse(playNextLast.hasNextInQueue)
        assertEquals(PlaybackPrimaryTransportAction.PLAY_NEXT, playNextLast.transportAvailability.primaryAction)
        assertFalse(playNextLast.transportAvailability.primaryActionEnabled)

        val replayLast = playNextLast.copy(endBehavior = PlaybackEndBehavior.REPEAT_ONE)
        assertEquals(PlaybackPrimaryTransportAction.REPLAY, replayLast.transportAvailability.primaryAction)
        assertTrue(replayLast.transportAvailability.primaryActionEnabled)
    }

    @Test
    fun naturalEndSnapshotRecognizesEndedNaturalCompletionAndReportsCompletion() {
        val tempDir = Files.createTempDirectory("enchron_natural_end").toFile()
        var nowMs = 1_000L
        val runtime = PlaybackRuntime(
            storageDir = tempDir,
            controller = PlaybackSessionController(containerContext = null),
            elapsedRealtimeMs = { nowMs }
        )
        try {
            val naturalEnded = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.ENDED,
                endReason = PlaybackEndReason.NATURAL_COMPLETION,
                positionUs = 60_000_000L,
                durationUs = 60_000_000L
            )
            val seekEnded = naturalEnded.copy(endReason = PlaybackEndReason.SEEK_TO_END)
            val nullReasonEnded = naturalEnded.copy(endReason = null)

            assertTrue(runtime.isNaturalEndSnapshot(naturalEnded))
            assertFalse(runtime.isNaturalEndSnapshot(seekEnded))
            assertFalse(runtime.isNaturalEndSnapshot(nullReasonEnded))

            var startedCount = 0
            var stoppedPosUs: Long? = null
            var stoppedDurUs: Long? = null
            val reporter = object : PlaybackSessionProgressReporter {
                override fun onStarted(
                    positionUs: Long,
                    durationUs: Long,
                    isPaused: Boolean,
                    audioStreamIndex: Int?,
                    subtitleStreamIndex: Int?
                ) {
                    startedCount += 1
                }

                override fun onProgress(
                    positionUs: Long,
                    durationUs: Long,
                    isPaused: Boolean,
                    audioStreamIndex: Int?,
                    subtitleStreamIndex: Int?,
                    event: PlaybackProgressEventName
                ) = Unit

                override fun onStopped(positionUs: Long, durationUs: Long) {
                    stoppedPosUs = positionUs
                    stoppedDurUs = durationUs
                }
            }

            val item = PlaybackQueueItem(
                id = "server:ep1:v1",
                title = "Episode 1",
                viewingStateAuthority = ViewingStateAuthority.MEDIA_SERVER,
                progressReporter = reporter
            )
            val uiStateField = PlaybackRuntime::class.java.getDeclaredField("_uiState")
            uiStateField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val uiStateFlow = uiStateField.get(runtime) as kotlinx.coroutines.flow.MutableStateFlow<PlaybackUiState>
            uiStateFlow.value = PlaybackUiState(isActive = true, queue = listOf(item), currentQueueIndex = 0)

            val resetMethod = PlaybackRuntime::class.java.getDeclaredMethod("resetSessionTracking", PlaybackQueueItem::class.java)
            resetMethod.isAccessible = true
            resetMethod.invoke(runtime, item)

            val launchCompletedField = PlaybackRuntime::class.java.getDeclaredField("launchConfigCompleted")
            launchCompletedField.isAccessible = true
            launchCompletedField.setBoolean(runtime, true)

            val handleMethod = PlaybackRuntime::class.java.getDeclaredMethod(
                "handlePipelineSnapshot",
                PlaybackPipelineSnapshot::class.java
            )
            handleMethod.isAccessible = true

            handleMethod.invoke(
                runtime,
                PlaybackPipelineSnapshot(
                    status = PlaybackPipelineStatus.RUNNING,
                    positionUs = 58_000_000L,
                    durationUs = 60_000_000L
                )
            )
            assertEquals(1, startedCount)
            assertNull(stoppedPosUs)

            nowMs = 3_000L
            handleMethod.invoke(runtime, naturalEnded)
            assertEquals(60_000_000L, stoppedPosUs)
            assertEquals(60_000_000L, stoppedDurUs)
        } finally {
            runtime.stopPlayback()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun preOpenDecoderUnavailableMapsToUnsupportedFormatAndKeepsSessionInactive() {
        val controller = PlaybackSessionController(containerContext = null)
        val runtime = PlaybackRuntime(controller = controller, elapsedRealtimeMs = { 1_000L })
        val fatalCallbacks = mutableListOf<PlaybackUserVisibleIssue>()
        runtime.onFatalPlaybackFailure = { fatalCallbacks.add(it) }
        try {
            val failMethod = PlaybackSessionController::class.java.getDeclaredMethod(
                "failPipeline",
                PlaybackFailureKind::class.java,
                String::class.java
            )
            failMethod.isAccessible = true
            failMethod.invoke(
                controller,
                PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                "No device video decoder for av1 at 7680x3840 bitDepth=8"
            )

            val opened = runtime.enqueueAndPlay(
                listOf(PlaybackQueueItem(id = "insta360", title = "insta360.mp4"))
            )
            assertFalse(opened)
            val ui = runtime.uiState.value
            assertFalse(ui.isActive)
            assertEquals("UnsupportedFormat", ui.activeIssue?.code)
            assertTrue(ui.activeIssue?.detail.orEmpty().contains("7680x3840"))
            assertEquals(PlaybackPipelineStatus.FAILED, ui.pipeline.status)
            assertEquals(PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE, ui.pipeline.failureKind)
            assertTrue(fatalCallbacks.isEmpty())
        } finally {
            controller.close()
        }
    }

    @Test
    fun activeSessionFatalFailureAutoStopsPreservesIssueAndInvokesFatalCallback() = runBlocking {
        val failureKinds = listOf(
            PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE to "No device video decoder for av1 at 7680x3840 bitDepth=8",
            PlaybackFailureKind.VIDEO_DECODE_FAILED to "Video decoder c2.android.av1.decoder error: fatal",
            PlaybackFailureKind.VIDEO_DECODER_STALLED to "Video decoder c2.android.av1.decoder produced no frame within 20s"
        )
        for ((kind, message) in failureKinds) {
            val controller = PlaybackSessionController(containerContext = null)
            val runtime = PlaybackRuntime(controller = controller, elapsedRealtimeMs = { 1_000L })
            val fatalCallbacks = java.util.concurrent.CopyOnWriteArrayList<PlaybackUserVisibleIssue>()
            runtime.onFatalPlaybackFailure = { fatalCallbacks.add(it) }
            try {
                val uiStateField = PlaybackRuntime::class.java.getDeclaredField("_uiState")
                uiStateField.isAccessible = true
                @Suppress("UNCHECKED_CAST")
                val uiStateFlow = uiStateField.get(runtime) as kotlinx.coroutines.flow.MutableStateFlow<PlaybackUiState>
                uiStateFlow.value = PlaybackUiState(
                    isActive = true,
                    queue = listOf(PlaybackQueueItem(id = "clip", title = "clip.mp4")),
                    currentQueueIndex = 0
                )

                val failMethod = PlaybackSessionController::class.java.getDeclaredMethod(
                    "failPipeline",
                    PlaybackFailureKind::class.java,
                    String::class.java
                )
                failMethod.isAccessible = true
                failMethod.invoke(controller, kind, message)

                val deadline = System.currentTimeMillis() + 2_000L
                while (System.currentTimeMillis() < deadline && fatalCallbacks.isEmpty()) {
                    delay(10L)
                }
                delay(50L)

                assertEquals(1, fatalCallbacks.size)
                assertEquals("UnsupportedFormat", fatalCallbacks[0].code)
                val ui = runtime.uiState.value
                assertFalse(ui.isActive)
                assertEquals("UnsupportedFormat", ui.activeIssue?.code)
                assertEquals(message, ui.activeIssue?.detail)
                assertEquals(PlaybackPipelineStatus.FAILED, ui.pipeline.status)
                assertEquals(kind, ui.pipeline.failureKind)
                assertEquals(message, ui.pipeline.lastError)

                runtime.dismissIssue()
                assertNull(runtime.uiState.value.activeIssue)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun starvationBufferingKeepsPauseEnabledAndPauseClearsTransientLoading() = runBlocking {
        val controller = PlaybackSessionController(containerContext = null)
        val runtime = PlaybackRuntime(controller = controller, elapsedRealtimeMs = { 1_000L })
        try {
            val loadingLockField = PlaybackRuntime::class.java.getDeclaredField("loadingLock")
            loadingLockField.isAccessible = true
            val loadingLock = loadingLockField.get(runtime)

            val runtimeGenField = PlaybackRuntime::class.java.getDeclaredField("runtimeGeneration")
            runtimeGenField.isAccessible = true
            val techIdField = PlaybackRuntime::class.java.getDeclaredField("activeTechnicalSessionId")
            techIdField.isAccessible = true
            val lsmField = PlaybackRuntime::class.java.getDeclaredField("loadingStateMachine")
            lsmField.isAccessible = true
            val lsm = lsmField.get(runtime) as PlaybackLoadingStateMachine

            val controllerSnapField = PlaybackSessionController::class.java.getDeclaredField("_snapshot")
            controllerSnapField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val controllerSnapFlow = controllerSnapField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<PlaybackPipelineSnapshot>

            val pausedFlagField = PlaybackSessionController::class.java.getDeclaredField("pausedFlag")
            pausedFlagField.isAccessible = true
            val pausedFlag = pausedFlagField.get(controller) as java.util.concurrent.atomic.AtomicBoolean

            val syncMethod = PlaybackRuntime::class.java.getDeclaredMethod("syncPipelineSnapshot")
            syncMethod.isAccessible = true

            pausedFlag.set(false)
            synchronized(loadingLock) {
                runtimeGenField.setLong(runtime, 1L)
                techIdField.set(runtime, "session-1")
                controllerSnapFlow.value = PlaybackPipelineSnapshot(
                    status = PlaybackPipelineStatus.PREPARING,
                    isOpening = true,
                    durationUs = 120_000_000L
                )
                lsm.beginOpening(runtimeGeneration = 1L, requestId = "clip-1", technicalSessionId = "session-1")
            }
            syncMethod.invoke(runtime)

            val openingUi = runtime.uiState.value
            assertEquals(PlaybackLoadingStage.OPENING, openingUi.loadingStage)
            assertTrue(openingUi.isWaitingForData)
            assertFalse(openingUi.transportAvailability.primaryActionEnabled)

            controllerSnapFlow.value = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.RUNNING,
                isOpening = false,
                decodedVideoFrames = 30L,
                positionUs = 1_000_000L,
                durationUs = 120_000_000L
            )
            syncMethod.invoke(runtime)
            assertNull(runtime.uiState.value.loadingStage)
            assertFalse(runtime.uiState.value.isWaitingForData)

            controllerSnapFlow.value = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.STARVED,
                isOpening = false,
                isStarved = true,
                decodedVideoFrames = 30L,
                positionUs = 1_000_000L,
                durationUs = 120_000_000L
            )
            syncMethod.invoke(runtime)

            val starvedUi = runtime.uiState.value
            assertEquals(PlaybackLoadingStage.STARVED, starvedUi.loadingStage)
            assertFalse(starvedUi.isWaitingForData)
            assertEquals(PlaybackProductLifecycle.PLAYING, starvedUi.productLifecycle)
            assertEquals(PlaybackPrimaryTransportAction.PAUSE, starvedUi.transportAvailability.primaryAction)
            assertTrue(starvedUi.transportAvailability.primaryActionEnabled)

            val surfaceHostField = PlaybackRuntime::class.java.getDeclaredField("surfaceGestureRuntimeHost")
            surfaceHostField.isAccessible = true
            val surfaceHost = surfaceHostField.get(runtime) as GestureControllerRuntimeHost
            assertTrue(surfaceHost.surfaceTransportIsSettled)

            runtime.togglePlayPause()
            val pausedUi = runtime.uiState.value
            assertEquals(PlaybackPipelineStatus.PAUSED, pausedUi.pipeline.status)
            assertFalse(pausedUi.pipeline.isStarved)
            assertNull(pausedUi.loadingStage)
            assertFalse(pausedUi.isWaitingForData)
            assertEquals(PlaybackPrimaryTransportAction.PLAY, pausedUi.transportAvailability.primaryAction)
            assertTrue(pausedUi.transportAvailability.primaryActionEnabled)

            pausedFlag.set(false)
            controllerSnapFlow.value = PlaybackPipelineSnapshot(
                status = PlaybackPipelineStatus.STARVED,
                isOpening = false,
                isStarved = true,
                decodedVideoFrames = 35L,
                positionUs = 2_000_000L,
                durationUs = 120_000_000L
            )
            syncMethod.invoke(runtime)
            assertEquals(PlaybackLoadingStage.STARVED, runtime.uiState.value.loadingStage)
            assertFalse(runtime.uiState.value.isWaitingForData)

            surfaceHost.togglePlaybackFromSurfaceGesture()
            val pausedViaSurface = runtime.uiState.value
            assertEquals(PlaybackPipelineStatus.PAUSED, pausedViaSurface.pipeline.status)
            assertFalse(pausedViaSurface.pipeline.isStarved)
            assertNull(pausedViaSurface.loadingStage)
            assertFalse(pausedViaSurface.isWaitingForData)
        } finally {
            controller.close()
        }
    }
}
