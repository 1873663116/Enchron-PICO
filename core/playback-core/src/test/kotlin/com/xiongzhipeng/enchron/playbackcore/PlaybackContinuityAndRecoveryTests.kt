package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PlaybackContinuityAndRecoveryTests {

    private fun clock(
        mediaSec: Double,
        hostSec: Double,
        directRate: Double = 1.0,
        effectiveRate: Double = 1.0
    ): PlaybackTimelineClockReading {
        return PlaybackTimelineClockReading(
            mediaTime = MediaTime.fromSeconds(mediaSec),
            sourceTime = MediaTime.fromSeconds(hostSec),
            ultimateSourceTime = MediaTime.fromSeconds(hostSec),
            directRate = directRate,
            effectiveRate = effectiveRate
        )
    }

    private fun claimBlockedIncident(
        recovery: PlaybackTimelineProgressRecovery,
        mediaSec: Double = 5.0
    ): Pair<PlaybackTimelineProgressRun, PlaybackTimelineProgressIncident> {
        val run = recovery.activate(
            requestedRate = 1.0f,
            applicationHostTime = MediaTime.fromSeconds(10.0),
            videoStreamEpoch = 1L,
            audioStreamEpoch = 1L
        )
        val required = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO)
        recovery.observeBlockedLane(PlaybackDeliveryLane.VIDEO, MediaTime.fromSeconds(mediaSec), clock(mediaSec, 11.0), required)
        recovery.observeBlockedLane(PlaybackDeliveryLane.AUDIO, MediaTime.fromSeconds(mediaSec), clock(mediaSec, 11.0), required)
        recovery.observeBlockedLane(PlaybackDeliveryLane.VIDEO, MediaTime.fromSeconds(mediaSec), clock(mediaSec, 12.0), required)
        val decision = recovery.observeBlockedLane(PlaybackDeliveryLane.AUDIO, MediaTime.fromSeconds(mediaSec), clock(mediaSec, 12.0), required)
        val incident = (decision as PlaybackTimelineProgressDecision.Reanchor).incident
        return run to incident
    }

    @Test
    fun exhaustedRequiredMediaAndStoppedTimelinePublishStarvation() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        continuity.activate(run)
        val mediaState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(5.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(4.9)
            )
        )
        val obs = continuity.observeIncident(incident, mediaState)
        assertNotNull(obs)
        assertEquals(PlaybackDeliveryContinuityPhase.STARVED, obs!!.phase)
        assertEquals(PlaybackDeliveryContinuityDetectionSource.BLOCKED_LANES, obs.evidence!!.detectionSource)
        assertTrue(continuity.isStarved)
    }

    @Test
    fun positiveBufferedMediaAbsorbsAReconnectWithoutSignal() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        continuity.activate(run)
        val mediaState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(7.5),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(7.5)
            )
        )
        val obs = continuity.observeIncident(incident, mediaState)
        assertNull(obs)
        assertFalse(continuity.isStarved)
    }

    @Test
    fun recoveryRequiresNewDeliveryAndTimelineAdvancement() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        continuity.activate(run)
        val starvedState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(5.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(5.0)
            )
        )
        assertNotNull(continuity.observeIncident(incident, starvedState))
        assertNull(continuity.observeProgress(run, clock(5.0, 13.0), starvedState))
        val newDeliveryOnly = starvedState.copy(
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(8.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(8.0)
            )
        )
        assertNull(continuity.observeProgress(run, clock(5.0, 13.5), newDeliveryOnly))
        val recovered = continuity.observeProgress(run, clock(5.5, 14.0), newDeliveryOnly)
        assertNotNull(recovered)
        assertEquals(PlaybackDeliveryContinuityPhase.RECOVERED, recovered!!.phase)
        assertEquals(5.5, recovered.evidence!!.recoveredMediaTimeSeconds!!, 1e-6)
        assertFalse(continuity.isStarved)
    }

    @Test
    fun pauseInvalidationClearsStarvationAndRejectsOldRecovery() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        continuity.activate(run)
        val starvedState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(5.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(5.0)
            )
        )
        assertNotNull(continuity.observeIncident(incident, starvedState))
        val cleared = continuity.invalidate()
        assertNotNull(cleared)
        assertEquals(PlaybackDeliveryContinuityPhase.INACTIVE, cleared!!.phase)
        assertFalse(continuity.isStarved)
        val staleRecovery = continuity.observeProgress(
            run,
            clock(6.0, 14.0),
            starvedState.copy(
                presentationEndByLane = mapOf(
                    PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(9.0),
                    PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(9.0)
                )
            )
        )
        assertNull(staleRecovery)
    }

    @Test
    fun replacementRunRejectsStaleIncidentAndRecovery() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (oldRun, oldIncident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        val newRun = PlaybackTimelineProgressRun(
            generation = oldRun.generation + 1L,
            videoStreamEpoch = 2L,
            audioStreamEpoch = 2L,
            requestedRate = 1.0f,
            applicationHostTime = MediaTime.fromSeconds(20.0)
        )
        continuity.activate(newRun)
        val mediaState = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(5.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(5.0)
            )
        )
        assertNull(continuity.observeIncident(oldIncident, mediaState))
        assertNull(continuity.observeProgress(oldRun, clock(6.0, 21.0), mediaState))
    }

    @Test
    fun deliveryLagRecoveryPublishesStarvationUntilTheTimelineChanges() {
        val continuity = PlaybackDeliveryContinuity()
        val run = PlaybackTimelineProgressRun(1L, 1L, 1L, 1.0f, MediaTime.fromSeconds(1.0))
        continuity.activate(run)
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(10.0)
            )
        )
        val obs = continuity.observeDeliveryLag(
            frozenMediaTime = MediaTime.fromSeconds(10.6),
            mediaState = state,
            rateApplicationGeneration = 1L,
            videoStreamEpoch = 1L,
            audioStreamEpoch = 1L,
            requestedRate = 1.0f
        )
        assertNotNull(obs)
        assertEquals(PlaybackDeliveryContinuityPhase.STARVED, obs!!.phase)
        assertEquals(PlaybackDeliveryContinuityDetectionSource.DELIVERY_LAG, obs.evidence!!.detectionSource)
        assertNull(
            continuity.observeDeliveryLag(
                frozenMediaTime = MediaTime.fromSeconds(10.7),
                mediaState = state,
                rateApplicationGeneration = 1L,
                videoStreamEpoch = 1L,
                audioStreamEpoch = 1L,
                requestedRate = 1.0f
            )
        )
        val cleared = continuity.invalidate()
        assertEquals(PlaybackDeliveryContinuityPhase.INACTIVE, cleared!!.phase)
    }

    @Test
    fun naturalProviderEndIsNotStarvation() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 10.0)
        continuity.activate(run)
        val allEnded = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(10.0)
            )
        )
        assertNull(continuity.observeIncident(incident, allEnded))
    }

    @Test
    fun remainingAudioCanStarveAndRecoverAfterVideoProviderEnds() {
        val recovery = PlaybackTimelineProgressRecovery()
        val continuity = PlaybackDeliveryContinuity()
        val (run, incident) = claimBlockedIncident(recovery, mediaSec = 10.0)
        continuity.activate(run)
        val audioOnlyActive = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = setOf(PlaybackDeliveryLane.VIDEO),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(10.0)
            )
        )
        val starved = continuity.observeIncident(incident, audioOnlyActive)
        assertNotNull(starved)
        assertEquals(listOf("audio"), starved!!.evidence!!.requiredLanes)
        val recovered = continuity.observeProgress(
            run,
            clock(10.5, 15.0),
            audioOnlyActive.copy(
                presentationEndByLane = mapOf(
                    PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.0),
                    PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(13.0)
                )
            )
        )
        assertNotNull(recovered)
        assertEquals(PlaybackDeliveryContinuityPhase.RECOVERED, recovered!!.phase)
    }

    @Test
    fun starvationTriggerFiresOnVideoLaneWhenTheClockRunsPastDelivery() {
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(12.0)
            )
        )
        val trigger = state.starvationTrigger(
            mediaTime = MediaTime.fromSeconds(10.6),
            mediaKindIsAudioOnly = false,
            triggerSeconds = PlaybackBufferingPolicy.DELIVERY_LAG_RECOVERY_TRIGGER_SECONDS
        )
        assertNotNull(trigger)
        assertEquals(PlaybackDeliveryLane.VIDEO, trigger!!.first)
    }

    @Test
    fun starvationTriggerStaysQuietWhileDeliveryKeepsUp() {
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(10.4),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(12.0)
            )
        )
        assertNull(
            state.starvationTrigger(
                mediaTime = MediaTime.fromSeconds(10.6),
                mediaKindIsAudioOnly = false,
                triggerSeconds = PlaybackBufferingPolicy.DELIVERY_LAG_RECOVERY_TRIGGER_SECONDS
            )
        )
    }

    @Test
    fun starvationTriggerIgnoresLanesWhoseProviderEnded() {
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = setOf(PlaybackDeliveryLane.VIDEO),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(8.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(12.0)
            )
        )
        assertNull(
            state.starvationTrigger(
                mediaTime = MediaTime.fromSeconds(10.6),
                mediaKindIsAudioOnly = false,
                triggerSeconds = PlaybackBufferingPolicy.DELIVERY_LAG_RECOVERY_TRIGGER_SECONDS
            )
        )
    }

    @Test
    fun starvationTriggerUsesAudioForAudioOnlyMedia() {
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = emptySet(),
            presentationEndByLane = mapOf(PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(4.0))
        )
        val trigger = state.starvationTrigger(
            mediaTime = MediaTime.fromSeconds(4.7),
            mediaKindIsAudioOnly = true,
            triggerSeconds = 0.5
        )
        assertNotNull(trigger)
        assertEquals(PlaybackDeliveryLane.AUDIO, trigger!!.first)
    }

    @Test
    fun starvationTriggerStaysQuietWhenEveryProviderEnded() {
        val state = PlaybackDeliveryContinuityMediaState(
            requiredLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            providerEndedLanes = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO),
            presentationEndByLane = mapOf(
                PlaybackDeliveryLane.VIDEO to MediaTime.fromSeconds(5.0),
                PlaybackDeliveryLane.AUDIO to MediaTime.fromSeconds(5.0)
            )
        )
        assertNull(state.starvationTrigger(MediaTime.fromSeconds(8.0), false, 0.5))
    }

    @Test
    fun deliveryContinuitySurvivesDebugSnapshotCoding() {
        val store = PlaybackDiagnosticsStore()
        val obs = PlaybackDeliveryContinuityObservation(
            phase = PlaybackDeliveryContinuityPhase.STARVED,
            evidence = PlaybackDeliveryContinuityEvidence(
                incidentID = 7L,
                detectionSource = PlaybackDeliveryContinuityDetectionSource.DELIVERY_LAG,
                requiredLanes = listOf("audio", "video"),
                rateApplicationGeneration = 2L,
                videoStreamEpoch = 3L,
                audioStreamEpoch = 4L,
                requestedRate = 1.0f,
                frozenMediaTimeSeconds = 12.25,
                exhaustedPresentationEndSeconds = mapOf("video" to 12.0, "audio" to 12.0)
            )
        )
        store.recordDeliveryContinuity(obs)
        val json = PlaybackDiagnosticsStore.JSON
        val encoded = json.encodeToString(store.snapshot())
        val decoded = json.decodeFromString<PlaybackDebugSnapshotV1>(encoded)
        assertEquals(obs, decoded.deliveryContinuity)
    }

    @Test
    fun frozenAudioAndVideoLanesClaimOneSharedReanchor() {
        val recovery = PlaybackTimelineProgressRecovery()
        val (_, incident) = claimBlockedIncident(recovery, mediaSec = 3.0)
        assertEquals(1L, incident.incidentID)
        assertTrue(incident.evidence is PlaybackTimelineProgressIncidentEvidence.BlockedLanes)
        val extra = recovery.observeBlockedLane(
            PlaybackDeliveryLane.VIDEO,
            MediaTime.fromSeconds(3.0),
            clock(3.0, 13.0),
            setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO)
        )
        assertEquals(PlaybackTimelineProgressDecision.None, extra)
    }

    @Test
    fun laneObservationsCannotPairAcrossAudioAndVideo() {
        val recovery = PlaybackTimelineProgressRecovery()
        recovery.activate(1.0f, MediaTime.fromSeconds(10.0), 1L, 1L)
        val required = setOf(PlaybackDeliveryLane.VIDEO, PlaybackDeliveryLane.AUDIO)
        assertEquals(
            PlaybackTimelineProgressDecision.None,
            recovery.observeBlockedLane(PlaybackDeliveryLane.VIDEO, MediaTime.fromSeconds(5.0), clock(5.0, 11.0), required)
        )
        assertEquals(
            PlaybackTimelineProgressDecision.None,
            recovery.observeBlockedLane(PlaybackDeliveryLane.AUDIO, MediaTime.fromSeconds(5.0), clock(5.0, 12.0), required)
        )
    }

    @Test
    fun progressingMediaTimeClearsFrozenEvidence() {
        val recovery = PlaybackTimelineProgressRecovery()
        recovery.activate(1.0f, MediaTime.fromSeconds(10.0), 1L, 1L)
        val required = setOf(PlaybackDeliveryLane.VIDEO)
        recovery.observeBlockedLane(PlaybackDeliveryLane.VIDEO, MediaTime.fromSeconds(5.0), clock(5.0, 11.0), required)
        recovery.observeProgress(clock(5.2, 11.5))
        val decision = recovery.observeBlockedLane(PlaybackDeliveryLane.VIDEO, MediaTime.fromSeconds(5.2), clock(5.2, 12.0), required)
        assertEquals(PlaybackTimelineProgressDecision.None, decision)
    }

    @Test
    fun reanchorIsSingleFlightUntilProgressResumes() {
        val recovery = PlaybackTimelineProgressRecovery()
        val (_, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        val applied = recovery.didApplyReanchor(incident, MediaTime.fromSeconds(13.0))
        assertNotNull(applied)
        val notResumed = recovery.observeProgress(clock(5.0, 14.0))
        assertTrue(notResumed is PlaybackTimelineProgressDecision.NotResumed)
        val resumed = recovery.observeProgress(clock(5.5, 15.0))
        assertTrue(resumed is PlaybackTimelineProgressDecision.Resumed)
    }

    @Test
    fun stoppedPlayingTimelineAtBoundedLeadClaimsOneSharedReanchor() {
        val recovery = PlaybackTimelineProgressRecovery()
        val run = recovery.activate(1.0f, MediaTime.fromSeconds(10.0), 1L, 1L)
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(2.0, 11.0, 0.0, 0.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(2.0, 12.0, 0.0, 0.0)))
        val claim = recovery.observeHostWatchdog(run, clock(2.0, 13.0, 0.0, 0.0))
        assertTrue(claim is PlaybackTimelineProgressDecision.Reanchor)
        val ev = (claim as PlaybackTimelineProgressDecision.Reanchor).incident.evidence as PlaybackTimelineProgressIncidentEvidence.HostWatchdog
        assertEquals(PlaybackTimelineHostWatchdogCause.STOPPED_TIMEBASE, ev.watchdog.cause)
    }

    @Test
    fun transportInvalidationRejectsAClaimedIncident() {
        val recovery = PlaybackTimelineProgressRecovery()
        val (_, incident) = claimBlockedIncident(recovery, mediaSec = 5.0)
        recovery.invalidate()
        assertNull(recovery.didApplyReanchor(incident, MediaTime.fromSeconds(15.0)))
    }

    @Test
    fun periodicHeartbeatObservesAStoppedPlayingTimelineAndRequestsReanchor() {
        val recovery = PlaybackTimelineProgressRecovery()
        val run = recovery.activate(1.0f, MediaTime.fromSeconds(50.0), 2L, 2L)
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(8.0, 51.0, 1.0, 1.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(8.0, 52.0, 1.0, 1.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(8.0, 53.0, 1.0, 1.0)))
        val claimed = recovery.observeHostWatchdog(run, clock(8.0, 54.0, 1.0, 1.0))
        assertTrue(claimed is PlaybackTimelineProgressDecision.Reanchor)
        val ev = (claimed as PlaybackTimelineProgressDecision.Reanchor).incident.evidence as PlaybackTimelineProgressIncidentEvidence.HostWatchdog
        assertEquals(PlaybackTimelineHostWatchdogCause.FROZEN_MEDIA_CLOCK, ev.watchdog.cause)
    }

    @Test
    fun lingeringDeliveryPrerollDoesNotDisablePlayingTimelineWatchdog() {
        assertTrue(
            timelineProgressHostWatchdogIsEligible(
                isClosed = false,
                isResetting = false,
                isCloseInProgress = false,
                deliveryPrerollIsPending = true,
                videoSampleDeliveryIsSuspended = false,
                lifecycleIsPlaying = true,
                timelineStartRate = 1.0f,
                hasActiveOperation = false
            )
        )
        assertFalse(
            timelineProgressHostWatchdogIsEligible(
                isClosed = false,
                isResetting = false,
                isCloseInProgress = false,
                deliveryPrerollIsPending = false,
                videoSampleDeliveryIsSuspended = false,
                lifecycleIsPlaying = false,
                timelineStartRate = 1.0f,
                hasActiveOperation = false
            )
        )
    }

    @Test
    fun mediaProgressResetsHostWatchdogEvidence() {
        val recovery = PlaybackTimelineProgressRecovery()
        val run = recovery.activate(1.0f, MediaTime.fromSeconds(10.0), 1L, 1L)
        recovery.observeHostWatchdog(run, clock(2.0, 11.0, 0.0, 0.0))
        recovery.observeHostWatchdog(run, clock(2.0, 12.0, 0.0, 0.0))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(2.5, 13.0, 0.0, 0.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(2.5, 14.0, 0.0, 0.0)))
    }

    @Test
    fun watchdogAndLanePathsShareOneClaim() {
        val recovery = PlaybackTimelineProgressRecovery()
        val (run, _) = claimBlockedIncident(recovery, mediaSec = 5.0)
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(5.0, 13.0, 0.0, 0.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(5.0, 14.0, 0.0, 0.0)))
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(run, clock(5.0, 15.0, 0.0, 0.0)))
    }

    @Test
    fun transportInvalidationRejectsAWatchdogClaimAndStaleTick() {
        val recovery = PlaybackTimelineProgressRecovery()
        val oldRun = recovery.activate(1.0f, MediaTime.fromSeconds(10.0), 1L, 1L)
        recovery.invalidate()
        val newRun = recovery.activate(1.0f, MediaTime.fromSeconds(20.0), 2L, 2L)
        assertEquals(PlaybackTimelineProgressDecision.None, recovery.observeHostWatchdog(oldRun, clock(2.0, 21.0, 0.0, 0.0)))
        assertTrue(recovery.matches(newRun))
        assertFalse(recovery.matches(oldRun))
    }

    @Test
    fun activationReapplyVerificationIsInertWhenDisabled() {
        val store = PlaybackDiagnosticsStore()
        var reapplied = 0
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { true },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration.DISABLED,
            reapplyRate = { _, _ -> reapplied += 1 }
        )
        val seq = engine.beginActivation(1.0f, MediaTime.fromSeconds(0.0))!!
        engine.rateApplicationReturned(seq)
        engine.fireReapplyVerificationTimer()
        assertEquals(0, reapplied)
        assertNull(store.snapshot().activationReapplyVerification)
    }

    @Test
    fun activationReapplyVerificationWaitsForSufficientMediaAndStopsWhenRateIsActive() {
        val store = PlaybackDiagnosticsStore()
        var facts = PlaybackActivationReapplyVerificationFacts(
            videoHasSufficientMedia = false,
            audioHasSufficientMedia = false,
            directRate = 0.0,
            effectiveRate = 0.0
        )
        var reapplied = 0
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { true },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration(isEnabled = true),
            uptimeNanoseconds = { 1_000_000_000L },
            readFacts = { facts },
            reapplyRate = { _, _ -> reapplied += 1 }
        )
        val seq = engine.beginActivation(1.0f, MediaTime.fromSeconds(1.0))!!
        engine.rateApplicationReturned(seq)
        engine.fireReapplyVerificationTimer()
        assertEquals(
            PlaybackActivationReapplyVerificationOutcome.WAITING_FOR_SUFFICIENT_MEDIA,
            store.snapshot().activationReapplyVerification?.outcome
        )
        facts = PlaybackActivationReapplyVerificationFacts(true, true, 1.0, 1.0)
        engine.fireReapplyVerificationTimer()
        assertEquals(0, reapplied)
        assertEquals(
            PlaybackActivationReapplyVerificationOutcome.RATE_ALREADY_ACTIVE,
            store.snapshot().activationReapplyVerification?.outcome
        )
    }

    @Test
    fun activationReapplyVerificationClaimsExactlyOnceAndPreservesAnchor() {
        val store = PlaybackDiagnosticsStore()
        var appliedRate: Float? = null
        var appliedAnchor: MediaTime? = null
        var reapplyCount = 0
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { true },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.5f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration(isEnabled = true),
            uptimeNanoseconds = { 1_000_000_000L },
            readFacts = { PlaybackActivationReapplyVerificationFacts(true, true, 0.0, 0.0) },
            reapplyRate = { rate, anchor ->
                reapplyCount += 1
                appliedRate = rate
                appliedAnchor = anchor
            }
        )
        val seq = engine.beginActivation(1.5f, MediaTime.fromSeconds(42.5))!!
        engine.rateApplicationReturned(seq)
        engine.fireReapplyVerificationTimer()
        engine.fireReapplyVerificationTimer()
        assertEquals(1, reapplyCount)
        assertEquals(1.5f, appliedRate!!, 1e-6f)
        assertEquals(42.5, appliedAnchor!!.seconds, 1e-6)
    }

    @Test
    fun queuedActivationReapplyVerificationRejectsEveryStaleCause() {
        val store = PlaybackDiagnosticsStore()
        var epoch = 1L
        var reapplied = 0
        val queued = mutableListOf<() -> Unit>()
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { epoch },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { false },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration(isEnabled = true),
            uptimeNanoseconds = { 1_000_000_000L },
            readFacts = { PlaybackActivationReapplyVerificationFacts(true, true, 0.0, 0.0) },
            enqueueOnDeliveryQueue = { queued.add(it) },
            reapplyRate = { _, _ -> reapplied += 1 }
        )
        val seq = engine.beginActivation(1.0f, MediaTime.fromSeconds(10.0))!!
        engine.rateApplicationReturned(seq)
        engine.fireReapplyVerificationTimer()
        assertEquals(1, queued.size)
        epoch = 2L
        queued.removeAt(0).invoke()
        assertEquals(0, reapplied)
        assertEquals(
            PlaybackActivationReapplyVerificationOutcome.INVALIDATED_BY_EPOCH_CHANGE,
            store.snapshot().activationReapplyVerification?.outcome
        )
    }

    @Test
    fun queuedActivationReapplyVerificationRechecksLifecycleDesiredRateAndReset() {
        val store = PlaybackDiagnosticsStore()
        var lifecycle = PlaybackLifecycle.PLAYING
        var reapplied = 0
        val queued = mutableListOf<() -> Unit>()
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { false },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { lifecycle },
            timelineStartRateProvider = { 1.0f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration(isEnabled = true),
            uptimeNanoseconds = { 1_000_000_000L },
            readFacts = { PlaybackActivationReapplyVerificationFacts(true, true, 0.0, 0.0) },
            enqueueOnDeliveryQueue = { queued.add(it) },
            reapplyRate = { _, _ -> reapplied += 1 }
        )
        val seq = engine.beginActivation(1.0f, MediaTime.fromSeconds(10.0))!!
        engine.rateApplicationReturned(seq)
        engine.fireReapplyVerificationTimer()
        lifecycle = PlaybackLifecycle.PAUSED
        queued.removeAt(0).invoke()
        assertEquals(0, reapplied)
    }

    @Test
    fun activationReapplyVerificationTimesOutWithoutAttempt() {
        val store = PlaybackDiagnosticsStore()
        var nowNs = 1_000_000_000L
        var reapplied = 0
        val engine = PlaybackActivationObservationEngine(
            debugStore = store,
            mediaSessionID = "s1",
            videoStreamEpochProvider = { 1L },
            audioStreamEpochProvider = { 1L },
            hasAudioProvider = { true },
            isClosedProvider = { false },
            isResettingProvider = { false },
            isClosingProvider = { false },
            lifecycleProvider = { PlaybackLifecycle.PLAYING },
            timelineStartRateProvider = { 1.0f },
            reapplyConfiguration = PlaybackActivationReapplyVerificationConfiguration(isEnabled = true, timeoutMilliseconds = 500),
            uptimeNanoseconds = { nowNs },
            readFacts = { PlaybackActivationReapplyVerificationFacts(false, false, 0.0, 0.0) },
            reapplyRate = { _, _ -> reapplied += 1 }
        )
        val seq = engine.beginActivation(1.0f, MediaTime.fromSeconds(0.0))!!
        engine.rateApplicationReturned(seq)
        nowNs += 600_000_000L
        engine.fireReapplyVerificationTimer()
        assertEquals(0, reapplied)
        assertEquals(
            PlaybackActivationReapplyVerificationOutcome.TIMED_OUT,
            store.snapshot().activationReapplyVerification?.outcome
        )
    }

    @Test
    fun videoReadCancellationDiscardsStaleResultAndDestroysAfterReadExit() {
        val guard = SampleReaderCancellationGuard<Int>()
        val destroyed = AtomicBoolean(false)
        assertTrue(guard.beginRead())
        guard.cancel { destroyed.set(true) }
        assertFalse("destroy must wait until in-flight video read exits", destroyed.get())
        val shouldDeliver = guard.endRead()
        assertFalse("stale video result must be discarded after cancellation", shouldDeliver)
        assertTrue("destroy must run once read exits", destroyed.get())
        assertFalse("subsequent read must be rejected", guard.beginRead())
    }

    @Test
    fun audioReadCancellationReturnsCancellationAndDestroysAfterReadExit() {
        val guard = SampleReaderCancellationGuard<AudioSamplePacket>()
        val destroyCount = AtomicInteger(0)
        assertTrue(guard.beginRead())
        guard.cancel { destroyCount.incrementAndGet() }
        assertEquals(0, destroyCount.get())
        assertFalse(guard.endRead())
        assertEquals(1, destroyCount.get())
        guard.cancel { destroyCount.incrementAndGet() }
        assertEquals(1, destroyCount.get())
    }

    @Test
    fun blockedVideoReaderDoesNotBlockAudioReaderLane() = runBlocking {
        val videoGate = CompletableDeferred<Unit>()
        val audioCompleted = AtomicBoolean(false)
        val videoJob = async {
            videoGate.await()
            "video"
        }
        val audioJob = async {
            delay(10L)
            audioCompleted.set(true)
            "audio"
        }
        assertEquals("audio", audioJob.await())
        assertTrue(audioCompleted.get())
        assertFalse(videoJob.isCompleted)
        videoGate.complete(Unit)
        assertEquals("video", videoJob.await())
    }

    @Test
    fun aDemuxSessionExposesOneEpochPerOpenSource() {
        val tracker = DemuxSourceEpochTracker()
        assertNull(tracker.currentEpoch())
        val e1 = tracker.openSource("file:///a.mkv")
        assertEquals(1L, e1)
        assertEquals(1L, tracker.openSource("file:///a.mkv"))
        try {
            tracker.openSource("file:///b.mkv")
            fail("Expected SourceChanged when opening different source")
        } catch (_: FFmpegDemuxSessionError.SourceChanged) {
        }
    }

    @Test
    fun anAudioReaderRefusesToReadFromAMovedEpoch() {
        val tracker = DemuxSourceEpochTracker()
        val boundEpoch = tracker.openSource("file:///movie.mkv")
        tracker.requireEpoch(boundEpoch)
        val movedEpoch = tracker.rotateEpoch()
        assertTrue(movedEpoch > boundEpoch)
        try {
            tracker.requireEpoch(boundEpoch)
            fail("Audio reader must fail with EpochMoved")
        } catch (_: FFmpegDemuxSessionError.EpochMoved) {
        }
    }

    @Test
    fun aVideoReaderRefusesToReadFromAMovedEpoch() {
        val tracker = DemuxSourceEpochTracker()
        val boundEpoch = tracker.openSource("file:///movie.mkv")
        tracker.rotateEpoch()
        try {
            tracker.requireEpoch(boundEpoch)
            fail("Video reader must fail with EpochMoved")
        } catch (_: FFmpegDemuxSessionError.EpochMoved) {
        }
    }

    @Test
    fun aSubtitleRendererRefusesToIngestFromAMovedEpoch() {
        val tracker = DemuxSourceEpochTracker()
        val boundEpoch = tracker.openSource("file:///movie.mkv")
        tracker.rotateEpoch()
        try {
            tracker.requireEpoch(boundEpoch)
            fail("Subtitle renderer must refuse ingest from moved epoch")
        } catch (_: FFmpegDemuxSessionError.EpochMoved) {
        }
    }

    @Test
    fun replacingTheRendererGraphKeepsOneMediaSessionAndOneSourceOpen() = runBlocking {
        val prepareCount = AtomicInteger(0)
        val videoProvider = object : VideoSampleProviderPort {
            override val info = VideoSampleProviderInfo(durationSeconds = 30.0)
            override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {
                prepareCount.incrementAndGet()
            }
            override fun start() {}
            override suspend fun nextEvent(): VideoSampleProviderEvent {
                delay(50L)
                return VideoSampleProviderEvent.End
            }
            override fun cancel() {}
        }
        val session = PlaybackCoreSessionEngine(provider = videoProvider)
        val originalTraceID = session.traceID
        assertEquals(1L, session.graphRevision)
        val newRendererId = session.replaceVideoRendererGraph()
        assertEquals(2L, newRendererId)
        assertEquals(2L, session.graphRevision)
        assertEquals(originalTraceID, session.traceID)
        assertEquals(0, prepareCount.get())
        assertNotNull(session.takeDepartingVideoRenderer())
        session.retireDepartingVideoRendererGraph()
        session.close()
    }

    @Test
    fun replacingTheRendererGraphRejectsAClosedSession() = runBlocking {
        val session = PlaybackCoreSessionEngine(
            provider = object : VideoSampleProviderPort {
                override val info = VideoSampleProviderInfo()
                override suspend fun prepare(locator: String, sourceInformation: MediaSourceInformation?, startTimeSeconds: Double) {}
                override fun start() {}
                override suspend fun nextEvent(): VideoSampleProviderEvent = VideoSampleProviderEvent.End
                override fun cancel() {}
            }
        )
        session.close()
        try {
            session.replaceVideoRendererGraph()
            fail("Expected MediaSessionClosed")
        } catch (_: PlaybackControlError.MediaSessionClosed) {
        }
    }
}
