package com.xiongzhipeng.enchron

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import com.pico.spatial.ui.platform.containers.StageStyle
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository
import com.xiongzhipeng.enchron.playback.ExternalVideoSessionDescriptor
import com.xiongzhipeng.enchron.playback.ImmersiveSurroundingsEffect
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import com.xiongzhipeng.enchron.playback.PreparedEnvironmentScene
import com.xiongzhipeng.enchron.playbackcore.PlaybackFailureKind
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.PlaybackSessionController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class AppResidencyStateMachineTest {

    private fun assertAllSixInvariants(state: AppResidencyState, contextLabel: String) {
        if (state.phase != AppResidencyPhase.BROWSING) {
            assertFalse(
                "$contextLabel: BrowseHiddenWhenPlaybackActive violated in $state",
                state.browseVisible
            )
        }

        val mustBeSilent = state.appForeground != AppForegroundState.FOREGROUND ||
            state.phase in setOf(
                AppResidencyPhase.BROWSING,
                AppResidencyPhase.PAUSED_WINDOW,
                AppResidencyPhase.PAUSED_STAGE,
                AppResidencyPhase.SUSPENDED_WINDOW,
                AppResidencyPhase.SUSPENDED_STAGE,
                AppResidencyPhase.CLOSING
            ) ||
            state.orphanPlayerLaunched
        if (mustBeSilent) {
            assertFalse(
                "$contextLabel: AudioNeverActiveInBackground violated in $state",
                state.audioActive
            )
        }

        if (state.audioActive) {
            assertFalse(
                "$contextLabel: AudioActiveRequiresAliveHost orphan violated in $state",
                state.orphanPlayerLaunched
            )
            val validWindowHost = state.phase == AppResidencyPhase.PLAYING_WINDOW &&
                state.playerWindowAlive &&
                !state.stageAlive
            val validStageHost = state.phase == AppResidencyPhase.PLAYING_STAGE &&
                state.stageAlive &&
                !state.playerWindowAlive
            assertTrue(
                "$contextLabel: AudioActiveRequiresAliveHost host mismatch in $state",
                validWindowHost || validStageHost
            )
        }

        assertFalse(
            "$contextLabel: SingleActivePlaybackHost violated in $state",
            state.playerWindowAlive && state.stageAlive
        )

        val stageHomeViolation = state.appForeground == AppForegroundState.BACKGROUND_INTERACTIVE &&
            (state.phase == AppResidencyPhase.PLAYING_STAGE || state.phase == AppResidencyPhase.PAUSED_STAGE)
        assertFalse(
            "$contextLabel: StageHomeExitNeverStaysInStage violated in $state",
            stageHomeViolation
        )

        if (state.orphanPlayerLaunched) {
            assertFalse(
                "$contextLabel: ColdOrphanNeverPlaysAudio audioActive in $state",
                state.audioActive
            )
            assertEquals(
                "$contextLabel: ColdOrphanNeverPlaysAudio phase in $state",
                AppResidencyPhase.BROWSING,
                state.phase
            )
        }
    }

    @Test
    fun environmentPreviewDoesNotMinimizeBrowseWhileActivePlaybackDoes() {
        val initial = AppResidencyState()
        val (previewState, previewEffects) = AppResidencyReducer.reduce(
            initial,
            ResidencyAction.EnterImmersiveStage
        )
        assertEquals(AppResidencyPhase.BROWSING, previewState.phase)
        assertTrue(previewState.browseVisible)
        assertTrue(previewState.stageAlive)
        assertTrue(previewState.environmentPreviewOpen)
        assertFalse(previewState.audioActive)
        assertEquals(listOf(ResidencyEffect.OpenStage), previewEffects)
        assertFalse(previewEffects.contains(ResidencyEffect.MinimizeBrowseWindow))
        assertAllSixInvariants(previewState, "envPreview")

        val (closedPreview, closeEffects) = AppResidencyReducer.reduce(
            previewState,
            ResidencyAction.CloseEnvironmentPreview
        )
        assertEquals(AppResidencyPhase.BROWSING, closedPreview.phase)
        assertTrue(closedPreview.browseVisible)
        assertFalse(closedPreview.stageAlive)
        assertFalse(closedPreview.environmentPreviewOpen)
        assertEquals(listOf(ResidencyEffect.CloseStage), closeEffects)
        assertAllSixInvariants(closedPreview, "closePreview")

        val (playingWindow, openEffects) = AppResidencyReducer.reduce(
            closedPreview,
            ResidencyAction.OpenPlaybackWindow
        )
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, playingWindow.phase)
        assertFalse(playingWindow.browseVisible)
        assertTrue(playingWindow.playerWindowAlive)
        assertTrue(playingWindow.audioActive)
        assertTrue(openEffects.contains(ResidencyEffect.OpenPlayerWindow))
        assertTrue(openEffects.contains(ResidencyEffect.MinimizeBrowseWindow))
        assertAllSixInvariants(playingWindow, "openPlaybackWindow")
    }

    @Test
    fun stageTransitionAndExitNeverRestoresBrowse() {
        var state = AppResidencyState()
        state = AppResidencyReducer.reduce(state, ResidencyAction.OpenPlaybackWindow).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first

        val (stageState, enterEffects) = AppResidencyReducer.reduce(
            state,
            ResidencyAction.EnterImmersiveStage
        )
        assertEquals(AppResidencyPhase.PLAYING_STAGE, stageState.phase)
        assertFalse(stageState.browseVisible)
        assertFalse(stageState.playerWindowAlive)
        assertTrue(stageState.stageAlive)
        assertTrue(enterEffects.contains(ResidencyEffect.OpenStage))
        assertTrue(enterEffects.contains(ResidencyEffect.MinimizePlayerWindow))
        assertTrue(enterEffects.contains(ResidencyEffect.MinimizeBrowseWindow))

        val (unstagedDuringTransition, ignoredEffects) = AppResidencyReducer.reduce(
            stageState,
            ResidencyAction.ContainerUnstagedOrStopped(ContainerKind.PLAYER_WINDOW, isInteractive = true)
        )
        assertEquals(stageState, unstagedDuringTransition)
        assertTrue(ignoredEffects.isEmpty())

        state = AppResidencyReducer.reduce(stageState, ResidencyAction.CompleteInternalTransition).first
        val (backToWindow, exitEffects) = AppResidencyReducer.reduce(
            state,
            ResidencyAction.ExitImmersiveStageToPlayer
        )
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, backToWindow.phase)
        assertFalse(backToWindow.browseVisible)
        assertTrue(backToWindow.playerWindowAlive)
        assertFalse(backToWindow.stageAlive)
        assertEquals(
            listOf(ResidencyEffect.CloseStage, ResidencyEffect.RestoreOrOpenPlayerWindow),
            exitEffects
        )
        assertFalse(exitEffects.contains(ResidencyEffect.RestoreBrowseWindow))
        assertAllSixInvariants(backToWindow, "exitToPlayer")

        val (staleStopDuringExit, staleEffects) = AppResidencyReducer.reduce(
            backToWindow,
            ResidencyAction.ContainerUnstagedOrStopped(ContainerKind.PLAYER_WINDOW, isInteractive = true)
        )
        assertEquals(backToWindow, staleStopDuringExit)
        assertTrue(staleEffects.isEmpty())
    }

    @Test
    fun screenOffPausesAndFlushesAndReturnStaysPaused() {
        var state = AppResidencyReducer.reduce(
            AppResidencyState(),
            ResidencyAction.OpenPlaybackWindow
        ).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first

        val (locked, lockEffects) = AppResidencyReducer.reduce(state, ResidencyAction.ScreenOffLock)
        assertEquals(AppResidencyPhase.SUSPENDED_WINDOW, locked.phase)
        assertEquals(AppForegroundState.SCREEN_OFF, locked.appForeground)
        assertFalse(locked.audioActive)
        assertTrue(locked.playerWindowAlive)
        assertEquals(listOf(ResidencyEffect.PausePlaybackAndFlushProgress), lockEffects)
        assertAllSixInvariants(locked, "screenOffWindow")

        val (rejectedPlay, rejectedEffects) = AppResidencyReducer.reduce(
            locked,
            ResidencyAction.PlaybackSessionSynced(hasActiveSession = true, isPlaying = true)
        )
        assertFalse(rejectedPlay.audioActive)
        assertEquals(listOf(ResidencyEffect.PausePlaybackAndFlushProgress), rejectedEffects)

        val (returned, returnEffects) = AppResidencyReducer.reduce(
            locked,
            ResidencyAction.ReturnToForeground(isInteractive = true)
        )
        assertEquals(AppResidencyPhase.PAUSED_WINDOW, returned.phase)
        assertEquals(AppForegroundState.FOREGROUND, returned.appForeground)
        assertFalse(returned.audioActive)
        assertFalse(returned.browseVisible)
        assertTrue(returnEffects.isEmpty())
        assertAllSixInvariants(returned, "returnFromLock")
    }

    @Test
    fun stageHomeExitClosesStageStopsPlaybackAndRestoresBrowse() {
        var state = AppResidencyReducer.reduce(
            AppResidencyState(),
            ResidencyAction.OpenPlaybackWindow
        ).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.EnterImmersiveStage).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first

        val (closing, effects) = AppResidencyReducer.reduce(
            state,
            ResidencyAction.ContainerUnstagedOrStopped(ContainerKind.IMMERSIVE_STAGE, isInteractive = true)
        )
        assertEquals(AppResidencyPhase.CLOSING, closing.phase)
        assertEquals(AppForegroundState.BACKGROUND_INTERACTIVE, closing.appForeground)
        assertFalse(closing.audioActive)
        assertFalse(closing.stageAlive)
        assertFalse(closing.hasActiveSession)
        assertTrue(effects.contains(ResidencyEffect.StopPlaybackAndFlushProgress))
        assertTrue(effects.contains(ResidencyEffect.CloseStage))
        assertTrue(effects.contains(ResidencyEffect.RestoreBrowseWindow))
        assertAllSixInvariants(closing, "stageHomeExitClosing")

        val (browsing, _) = AppResidencyReducer.reduce(closing, ResidencyAction.CompleteClosingToBrowse)
        assertEquals(AppResidencyPhase.BROWSING, browsing.phase)
        assertTrue(browsing.browseVisible)
        assertAllSixInvariants(browsing, "stageHomeExitDone")
    }

    @Test
    fun stageDestroyedWhileSuspendedDegradesToPausedWindowOnReturn() {
        var state = AppResidencyReducer.reduce(
            AppResidencyState(),
            ResidencyAction.OpenPlaybackWindow
        ).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.EnterImmersiveStage).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.ScreenOffLock).first
        assertEquals(AppResidencyPhase.SUSPENDED_STAGE, state.phase)

        val (stageReclaimed, _) = AppResidencyReducer.reduce(
            state,
            ResidencyAction.ContainerDestroyed(ContainerKind.IMMERSIVE_STAGE, isFinishing = false)
        )
        assertEquals(AppResidencyPhase.SUSPENDED_STAGE, stageReclaimed.phase)
        assertFalse(stageReclaimed.stageAlive)
        assertAllSixInvariants(stageReclaimed, "stageReclaimed")

        val (degraded, returnEffects) = AppResidencyReducer.reduce(
            stageReclaimed,
            ResidencyAction.ReturnToForeground(isInteractive = true)
        )
        assertEquals(AppResidencyPhase.PAUSED_WINDOW, degraded.phase)
        assertEquals(AppForegroundState.FOREGROUND, degraded.appForeground)
        assertTrue(degraded.playerWindowAlive)
        assertFalse(degraded.stageAlive)
        assertFalse(degraded.audioActive)
        assertFalse(degraded.browseVisible)
        assertEquals(listOf(ResidencyEffect.RestoreOrOpenPlayerWindow), returnEffects)
        assertAllSixInvariants(degraded, "degradedToPausedWindow")
    }

    @Test
    fun playerWindowDestroyedWhileFinishingExitsWithoutRestoringBrowse() {
        var state = AppResidencyReducer.reduce(
            AppResidencyState(),
            ResidencyAction.OpenPlaybackWindow
        ).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first

        val (exited, effects) = AppResidencyReducer.reduce(
            state,
            ResidencyAction.ContainerDestroyed(ContainerKind.PLAYER_WINDOW, isFinishing = true)
        )
        assertEquals(AppResidencyPhase.BROWSING, exited.phase)
        assertEquals(AppForegroundState.BACKGROUND_INTERACTIVE, exited.appForeground)
        assertFalse(exited.browseVisible)
        assertFalse(exited.playerWindowAlive)
        assertFalse(exited.audioActive)
        assertFalse(exited.hasActiveSession)
        assertEquals(listOf(ResidencyEffect.StopPlaybackAndFlushProgress), effects)
        assertAllSixInvariants(exited, "playerWindowDestroyed")

        val (reopened, reopenEffects) = AppResidencyReducer.reduce(
            exited,
            ResidencyAction.ReturnToForeground(isInteractive = true)
        )
        assertEquals(AppResidencyPhase.BROWSING, reopened.phase)
        assertEquals(AppForegroundState.FOREGROUND, reopened.appForeground)
        assertTrue(reopened.browseVisible)
        assertTrue(reopenEffects.isEmpty())
        assertAllSixInvariants(reopened, "playerWindowDestroyedReopen")
    }

    @Test
    fun coldOrphanStubIsBlockedAndRecoversCleanlyToBrowse() {
        val (orphan, effects) = AppResidencyReducer.reduce(
            AppResidencyState(),
            ResidencyAction.ColdOrphanContainerDetected(ContainerKind.PLAYER_WINDOW)
        )
        assertTrue(orphan.orphanPlayerLaunched)
        assertEquals(1, orphan.orphanBlockedCount)
        assertFalse(orphan.audioActive)
        assertEquals(AppResidencyPhase.BROWSING, orphan.phase)
        assertEquals(
            listOf(
                ResidencyEffect.StopPlaybackAndFlushProgress,
                ResidencyEffect.FinishOrphanContainer(ContainerKind.PLAYER_WINDOW),
                ResidencyEffect.RestoreBrowseWindow
            ),
            effects
        )
        assertAllSixInvariants(orphan, "coldOrphan")

        val (blockedPlay, _) = AppResidencyReducer.reduce(orphan, ResidencyAction.OpenPlaybackWindow)
        assertEquals(orphan, blockedPlay)

        val (recovered, _) = AppResidencyReducer.reduce(orphan, ResidencyAction.FinishOrphanStubRecovery)
        assertFalse(recovered.orphanPlayerLaunched)
        assertEquals(1, recovered.orphanBlockedCount)
        assertTrue(recovered.browseVisible)
        assertEquals(AppResidencyPhase.BROWSING, recovered.phase)
        assertAllSixInvariants(recovered, "coldOrphanRecovered")
    }

    @Test
    fun coordinatorExecutesEffectsWithoutRestoringBrowseOnStageExit() {
        val calls = mutableListOf<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return true }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )

        coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
        assertTrue(coordinator.residencyState.value.environmentPreviewOpen)
        assertTrue(coordinator.residencyState.value.browseVisible)
        assertFalse(calls.contains("minimizeBrowseWindow"))
        coordinator.closeImmersiveStageToBrowse()
        assertFalse(coordinator.residencyState.value.environmentPreviewOpen)
        assertTrue(calls.contains("closeStage"))

        calls.clear()
        coordinator.openPlayerWindow()
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, coordinator.residencyState.value.phase)
        assertEquals("player_window", coordinator.activeContainer.value)
        assertTrue(calls.contains("openPlayerWindow"))
        assertTrue(calls.contains("minimizeBrowseWindow"))

        calls.clear()
        coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
        assertEquals(AppResidencyPhase.PLAYING_STAGE, coordinator.residencyState.value.phase)
        assertEquals("immersive_stage", coordinator.activeContainer.value)
        assertTrue(calls.contains("openStage:Progressive"))
        assertTrue(calls.contains("minimizePlayerWindow"))
        assertTrue(calls.contains("minimizeBrowseWindow"))

        calls.clear()
        coordinator.exitImmersiveStageToPlayerWindow()
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, coordinator.residencyState.value.phase)
        assertTrue(calls.contains("closeStage"))
        assertTrue(calls.contains("restoreOrOpenPlayerWindow"))
        assertFalse(calls.contains("restoreBrowseWindow"))

        calls.clear()
        coordinator.dispatch(ResidencyAction.ColdOrphanContainerDetected(ContainerKind.PLAYER_WINDOW))
        assertEquals(0, coordinator.residencyState.value.orphanBlockedCount)
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, coordinator.residencyState.value.phase)

        coordinator.closePlayerWindowToBrowse()
        assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
        assertTrue(coordinator.residencyState.value.browseVisible)
        coordinator.dispatch(ResidencyAction.ColdOrphanContainerDetected(ContainerKind.PLAYER_WINDOW))
        assertEquals(1, coordinator.residencyState.value.orphanBlockedCount)
        assertFalse(coordinator.residencyState.value.orphanPlayerLaunched)
        assertTrue(coordinator.residencyState.value.browseVisible)
    }

    @Test
    fun closePlaybackFallsBackToLaunchingMainBrowseWhenRestoreReturnsFalse() {
        val calls = mutableListOf<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return false }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )
        coordinator.openPlayerWindow()
        calls.clear()
        coordinator.closePlayerWindowToBrowse()
        assertTrue(calls.contains("restoreBrowseWindow"))
        assertTrue(calls.contains("launchMainBrowseActivity"))
        assertTrue(calls.contains("closePlayerWindow"))
        assertTrue(calls.indexOf("launchMainBrowseActivity") < calls.indexOf("closePlayerWindow"))
        assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
        assertTrue(coordinator.residencyState.value.browseVisible)
    }

    @Test
    fun playerWindowClosedByWindowBarAfterStopExitsWithoutRestoringBrowse() {
        val calls = mutableListOf<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return false }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )
        coordinator.openPlayerWindow()
        assertEquals(AppResidencyPhase.PLAYING_WINDOW, coordinator.residencyState.value.phase)
        assertEquals(InternalTransitionKind.NONE, coordinator.residencyState.value.internalTransition)
        calls.clear()

        coordinator.dispatch(
            ResidencyAction.ContainerUnstagedOrStopped(
                kind = ContainerKind.PLAYER_WINDOW,
                isInteractive = true
            )
        )
        assertEquals(AppResidencyPhase.SUSPENDED_WINDOW, coordinator.residencyState.value.phase)
        assertEquals(AppForegroundState.BACKGROUND_INTERACTIVE, coordinator.residencyState.value.appForeground)
        assertFalse(calls.contains("launchMainBrowseActivity"))

        coordinator.dispatch(
            ResidencyAction.ContainerDestroyed(
                kind = ContainerKind.PLAYER_WINDOW,
                isFinishing = true
            )
        )
        assertFalse(calls.contains("restoreBrowseWindow"))
        assertFalse(calls.contains("launchMainBrowseActivity"))
        assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
        assertEquals(AppForegroundState.BACKGROUND_INTERACTIVE, coordinator.residencyState.value.appForeground)
        assertFalse(coordinator.residencyState.value.browseVisible)
        assertFalse(coordinator.residencyState.value.playerWindowAlive)
        assertFalse(coordinator.residencyState.value.hasActiveSession)
        assertAllSixInvariants(coordinator.residencyState.value, "windowBarCloseAfterStop")
    }

    @Test
    fun playerWindowDestroyedWhileScreenOffDoesNotWakeBrowse() {
        val calls = mutableListOf<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return false }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )
        coordinator.openPlayerWindow()
        coordinator.dispatch(ResidencyAction.ScreenOffLock)
        calls.clear()

        coordinator.dispatch(
            ResidencyAction.ContainerDestroyed(
                kind = ContainerKind.PLAYER_WINDOW,
                isFinishing = true
            )
        )
        assertFalse(calls.contains("restoreBrowseWindow"))
        assertFalse(calls.contains("launchMainBrowseActivity"))
        assertEquals(AppForegroundState.SCREEN_OFF, coordinator.residencyState.value.appForeground)
        assertAllSixInvariants(coordinator.residencyState.value, "screenOffDestroy")
    }

    @Test
    fun playerWindowDestroyedInvokesStreamingStopEvenWithoutExternalSession() {
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() = Unit
            override fun minimizeBrowseWindow() = Unit
            override fun restoreBrowseWindow(): Boolean = false
            override fun restoreOrOpenPlayerWindow() = Unit
            override fun minimizePlayerWindow() = Unit
            override fun closePlayerWindow() = Unit
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) = Unit
            override suspend fun closeStage() = Unit
            override fun launchMainBrowseActivity() = Unit
            override fun finishActivity(activity: Activity) = Unit
        }
        var streamingStopCalls = 0
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L,
            onStreamingStopRequested = { streamingStopCalls += 1 }
        )
        coordinator.openPlayerWindow()
        coordinator.dispatch(
            ResidencyAction.ContainerUnstagedOrStopped(
                kind = ContainerKind.PLAYER_WINDOW,
                isInteractive = true
            )
        )
        assertEquals(0, streamingStopCalls)

        coordinator.dispatch(
            ResidencyAction.ContainerDestroyed(
                kind = ContainerKind.PLAYER_WINDOW,
                isFinishing = true
            )
        )
        assertEquals(1, streamingStopCalls)
        assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
    }

    @Test
    fun fiveHundredStepStatefulFuzzPreservesAllSixTlaInvariants() {
        val rng = Random(20261209L)
        var state = AppResidencyState()
        assertAllSixInvariants(state, "init")

        val actions = listOf<() -> ResidencyAction>(
            { ResidencyAction.OpenPlaybackWindow },
            { ResidencyAction.EnterImmersiveStage },
            { ResidencyAction.ExitImmersiveStageToPlayer },
            { ResidencyAction.ClosePlaybackToBrowse },
            { ResidencyAction.CloseEnvironmentPreview },
            { ResidencyAction.PlaybackSessionSynced(rng.nextBoolean(), rng.nextBoolean()) },
            { ResidencyAction.ContainerStaged(ContainerKind.entries[rng.nextInt(3)]) },
            { ResidencyAction.ContainerUnstagedOrStopped(ContainerKind.entries[rng.nextInt(3)], rng.nextBoolean()) },
            { ResidencyAction.ContainerDestroyed(ContainerKind.entries[rng.nextInt(3)], rng.nextBoolean()) },
            { ResidencyAction.ScreenOffLock },
            { ResidencyAction.ReturnToForeground(rng.nextBoolean()) },
            { ResidencyAction.ColdOrphanContainerDetected(if (rng.nextBoolean()) ContainerKind.PLAYER_WINDOW else ContainerKind.IMMERSIVE_STAGE) },
            { ResidencyAction.CompleteInternalTransition },
            { ResidencyAction.CompleteClosingToBrowse },
            { ResidencyAction.FinishOrphanStubRecovery }
        )

        for (step in 0 until 500) {
            val action = actions[rng.nextInt(actions.size)].invoke()
            val (next, _) = AppResidencyReducer.reduce(state, action)
            state = next
            assertAllSixInvariants(state, "step=$step action=$action")
        }
    }

    @Test
    fun enteringStageWaitsForStageStagedBeforeMinimizingPlayerWindow() = runBlocking {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return true }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Default,
            platformActions = fakeActions,
            transitionStepDelayMs = 10L,
            stageTransitionDelayMs = 10L,
            exitStageDelayMs = 10L
        )

        coordinator.openPlayerWindow()
        delay(80L)
        calls.clear()

        coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
        delay(80L)
        assertTrue(calls.contains("openStage:Progressive"))
        assertFalse(calls.contains("minimizePlayerWindow"))
        assertFalse(calls.contains("minimizeBrowseWindow"))

        coordinator.onContainerStaged(ContainerKind.IMMERSIVE_STAGE)
        var elapsed = 0L
        while (elapsed < 500L && !calls.contains("minimizePlayerWindow")) {
            delay(15L)
            elapsed += 15L
        }
        assertTrue(calls.contains("minimizePlayerWindow"))
        assertTrue(calls.contains("minimizeBrowseWindow"))
    }

    @Test
    fun exitingStageRestoresTargetWindowBeforeClosingStage() {
        val calls = mutableListOf<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return true }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = null,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )

        coordinator.openPlayerWindow()
        coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
        calls.clear()

        coordinator.exitImmersiveStageToPlayerWindow()
        val restorePlayerIdx = calls.indexOf("restoreOrOpenPlayerWindow")
        val closeStageForPlayerIdx = calls.indexOf("closeStage")
        assertTrue(restorePlayerIdx >= 0)
        assertTrue(closeStageForPlayerIdx > restorePlayerIdx)

        coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
        calls.clear()

        coordinator.closeImmersiveStageToBrowse()
        val restoreBrowseIdx = calls.indexOf("restoreBrowseWindow")
        val closeStageForBrowseIdx = calls.indexOf("closeStage")
        assertTrue(restoreBrowseIdx >= 0)
        assertTrue(closeStageForBrowseIdx > restoreBrowseIdx)
    }

    @Test
    fun transitionToImmersiveStageWaitsForScenePrefetchBeforeOpeningStageAndPassesSurroundings() = runBlocking {
        val calls = java.util.Collections.synchronizedList(mutableListOf<String>())
        val capturedSurroundings = java.util.concurrent.atomic.AtomicReference<ImmersiveSurroundingsEffect>(ImmersiveSurroundingsEffect.None)
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return true }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) {
                capturedSurroundings.set(surroundings)
                calls.add("openStage:${style.name}")
            }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val gate = CompletableDeferred<Unit>()
        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                calls.add("prefetchStart:${env.name}")
                gate.await()
                calls.add("prefetchDone:${env.name}")
                object : PreparedEnvironmentScene {
                    override val environment: CinemaEnvironmentId = env
                    override fun prepareForReuse() {}
                    override fun close() {}
                }
            }
        )
        val dummyContext: Context = ContextWrapper(null)
        val runtime = PlaybackRuntime()
        runtime.beginExternalVideoSession(
            ExternalVideoSessionDescriptor(
                sessionId = "test-session",
                title = "Test",
                width = 1920,
                height = 1080,
                fps = 60,
                onSurfaceReady = {},
                onSurfaceDetached = {},
                onStopRequested = {}
            )
        )
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = runtime,
            scopeDispatcher = Dispatchers.Default,
            platformActions = fakeActions,
            transitionStepDelayMs = 10L,
            stageTransitionDelayMs = 10L,
            exitStageDelayMs = 10L,
            environmentSceneRepository = repo,
            playbackDimmingProvider = { true },
            exitScreenFadeDelayMs = 10L,
            enterCutoverDurationMs = 10L,
            exitCutoverDurationMs = 10L
        )
        coordinator.openPlayerWindow()
        coordinator.onContainerStaged(ContainerKind.PLAYER_WINDOW)
        delay(60L)
        calls.clear()

        coordinator.transitionToImmersiveStage(CinemaEnvironmentId.QUIET_ROOM, EnvironmentAppearance.LIGHT)
        delay(60L)
        assertTrue(runtime.uiState.value.isPresentationTransitionActive)
        assertTrue(calls.contains("prefetchStart:QUIET_ROOM"))
        assertFalse(calls.contains("openStage:Progressive"))

        gate.complete(Unit)
        var elapsed = 0L
        while (elapsed < 1000L && !calls.contains("openStage:Progressive")) {
            delay(15L)
            elapsed += 15L
        }
        assertTrue(calls.indexOf("prefetchDone:QUIET_ROOM") in 0 until calls.indexOf("openStage:Progressive"))
        assertTrue(capturedSurroundings.get() is ImmersiveSurroundingsEffect.ColorMultiply)

        coordinator.onContainerStaged(ContainerKind.IMMERSIVE_STAGE)
        elapsed = 0L
        while (elapsed < 1000L && runtime.uiState.value.isPresentationTransitionActive) {
            delay(15L)
            elapsed += 15L
        }
        assertFalse(runtime.uiState.value.isPresentationTransitionActive)
        assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.settledPresentation)
        assertTrue(runtime.uiState.value.visualCutoverMayBegin)

        calls.clear()
        coordinator.transitionFromImmersiveStageToWindow()
        elapsed = 0L
        while (elapsed < 1000L && runtime.uiState.value.isPresentationTransitionActive) {
            delay(15L)
            elapsed += 15L
        }
        assertFalse(runtime.uiState.value.isPresentationTransitionActive)
        assertEquals(PlaybackPresentation.WINDOW, runtime.uiState.value.settledPresentation)
        assertTrue(calls.indexOf("restoreOrOpenPlayerWindow") in 0 until calls.indexOf("closeStage"))
    }

    @Test
    fun fatalPlaybackFailureClosesPlayerWindowAndStageToBrowseWhilePreservingIssue() = runBlocking {
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() { calls.add("openPlayerWindow") }
            override fun minimizeBrowseWindow() { calls.add("minimizeBrowseWindow") }
            override fun restoreBrowseWindow(): Boolean { calls.add("restoreBrowseWindow"); return true }
            override fun restoreOrOpenPlayerWindow() { calls.add("restoreOrOpenPlayerWindow") }
            override fun minimizePlayerWindow() { calls.add("minimizePlayerWindow") }
            override fun closePlayerWindow() { calls.add("closePlayerWindow") }
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) { calls.add("openStage:${style.name}") }
            override suspend fun closeStage() { calls.add("closeStage") }
            override fun launchMainBrowseActivity() { calls.add("launchMainBrowseActivity") }
            override fun finishActivity(activity: Activity) { calls.add("finishActivity") }
        }
        val dummyContext: Context = ContextWrapper(null)
        val runtime = PlaybackRuntime()
        val coordinator = EnchronContainerCoordinator(
            appContext = dummyContext,
            playbackRuntime = runtime,
            scopeDispatcher = Dispatchers.Unconfined,
            platformActions = fakeActions,
            transitionStepDelayMs = 0L,
            stageTransitionDelayMs = 0L,
            exitStageDelayMs = 0L
        )
        runtime.onFatalPlaybackFailure = { coordinator.closePlaybackToBrowseOnFatalError() }

        val controllerField = PlaybackRuntime::class.java.getDeclaredField("controller")
        controllerField.isAccessible = true
        val controller = controllerField.get(runtime) as PlaybackSessionController
        val failMethod = PlaybackSessionController::class.java.getDeclaredMethod(
            "failPipeline",
            PlaybackFailureKind::class.java,
            String::class.java
        )
        failMethod.isAccessible = true

        try {
            runtime.beginExternalVideoSession(
                ExternalVideoSessionDescriptor(
                    sessionId = "window-fatal",
                    title = "insta360.mp4",
                    width = 7680,
                    height = 3840,
                    fps = 30,
                    onSurfaceReady = {},
                    onSurfaceDetached = {},
                    onStopRequested = {}
                )
            )
            coordinator.openPlayerWindow()
            assertEquals(AppResidencyPhase.PLAYING_WINDOW, coordinator.residencyState.value.phase)
            calls.clear()

            failMethod.invoke(
                controller,
                PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                "No device video decoder for av1 at 7680x3840 bitDepth=8"
            )
            val deadline1 = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline1 &&
                coordinator.residencyState.value.phase != AppResidencyPhase.BROWSING
            ) {
                delay(10L)
            }
            assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
            assertTrue(coordinator.residencyState.value.browseVisible)
            assertTrue(calls.contains("restoreBrowseWindow"))
            assertTrue(calls.contains("closePlayerWindow"))
            assertFalse(runtime.uiState.value.isActive)
            assertEquals("UnsupportedFormat", runtime.uiState.value.activeIssue?.code)
            assertEquals(PlaybackPipelineStatus.FAILED, runtime.uiState.value.pipeline.status)

            runtime.dismissIssue()
            assertTrue(runtime.uiState.value.activeIssue == null)

            runtime.beginExternalVideoSession(
                ExternalVideoSessionDescriptor(
                    sessionId = "stage-fatal",
                    title = "stage.mp4",
                    width = 7680,
                    height = 3840,
                    fps = 30,
                    onSurfaceReady = {},
                    onSurfaceDetached = {},
                    onStopRequested = {}
                ),
                presentation = PlaybackPresentation.DOCKED
            )
            coordinator.openPlayerWindow()
            coordinator.openImmersiveStage(PlaybackPresentation.DOCKED)
            assertEquals(AppResidencyPhase.PLAYING_STAGE, coordinator.residencyState.value.phase)
            calls.clear()

            failMethod.invoke(
                controller,
                PlaybackFailureKind.VIDEO_DECODE_FAILED,
                "Video decoder fault during stage playback"
            )
            val deadline2 = System.currentTimeMillis() + 2_000L
            while (System.currentTimeMillis() < deadline2 &&
                coordinator.residencyState.value.phase != AppResidencyPhase.BROWSING
            ) {
                delay(10L)
            }
            assertEquals(AppResidencyPhase.BROWSING, coordinator.residencyState.value.phase)
            assertTrue(coordinator.residencyState.value.browseVisible)
            assertTrue(calls.contains("restoreBrowseWindow"))
            assertTrue(calls.contains("closeStage"))
            assertFalse(runtime.uiState.value.isActive)
            assertEquals("UnsupportedFormat", runtime.uiState.value.activeIssue?.code)
            assertTrue(runtime.uiState.value.activeIssue?.detail.orEmpty().contains("stage playback"))
        } finally {
            controller.close()
        }
    }
}
