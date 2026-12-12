package com.xiongzhipeng.enchron

import android.app.Activity
import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import com.pico.spatial.ui.platform.containers.StageStyle
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.HostStore
import com.xiongzhipeng.enchron.gamestreaming.MoonlightHostRecord
import com.xiongzhipeng.enchron.medialibrary.FileSourceConfig
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.medialibrary.LibraryController
import com.xiongzhipeng.enchron.mediaserver.MediaServerConfig
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.playback.EnvironmentSceneRepository
import com.xiongzhipeng.enchron.playback.ImmersiveSurroundingsEffect
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playback.PreparedEnvironmentScene
import com.xiongzhipeng.enchron.playback.ViewingStateStore
import com.xiongzhipeng.enchron.playbackcore.PlaybackMediaMetadata
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

private class TempDirTestContext(
    private val rootDir: File
) : ContextWrapper(null) {
    private val filesDirectory = File(rootDir, "files").apply { mkdirs() }
    private val cacheDirectory = File(rootDir, "cache").apply { mkdirs() }

    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = filesDirectory
    override fun getCacheDir(): File = cacheDirectory
    override fun getContentResolver(): ContentResolver? = null
}

class StartupPrewarmAndPausedTransitionTest {

    @Test
    fun browseShellCompositionGateSuspendsWhilePlaybackOwnsForegroundAndRestoresOnClosing() {
        var state = AppResidencyState()
        assertTrue(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.EnterImmersiveStage).first
        assertTrue(state.environmentPreviewOpen)
        assertTrue(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.CloseEnvironmentPreview).first
        assertTrue(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.OpenPlaybackWindow).first
        assertFalse(state.browseVisible)
        assertFalse(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first
        assertFalse(state.shouldComposeBrowseShell)

        val windowSliceBeforeSync = state.toPlayerWindowResidencySlice()
        state = AppResidencyReducer.reduce(
            state,
            ResidencyAction.PlaybackSessionSynced(hasActiveSession = true, isPlaying = false)
        ).first
        assertEquals(AppResidencyPhase.PAUSED_WINDOW, state.phase)
        assertFalse(state.shouldComposeBrowseShell)
        assertEquals(
            windowSliceBeforeSync.copy(phase = AppResidencyPhase.PAUSED_WINDOW),
            state.toPlayerWindowResidencySlice()
        )

        state = AppResidencyReducer.reduce(state, ResidencyAction.EnterImmersiveStage).first
        assertEquals(AppResidencyPhase.PAUSED_STAGE, state.phase)
        assertFalse(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteInternalTransition).first
        state = AppResidencyReducer.reduce(state, ResidencyAction.ExitImmersiveStageToPlayer).first
        assertEquals(AppResidencyPhase.PAUSED_WINDOW, state.phase)
        assertFalse(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.ClosePlaybackToBrowse).first
        assertEquals(AppResidencyPhase.CLOSING, state.phase)
        assertFalse(state.browseVisible)
        assertTrue(state.shouldComposeBrowseShell)

        state = AppResidencyReducer.reduce(state, ResidencyAction.CompleteClosingToBrowse).first
        assertEquals(AppResidencyPhase.BROWSING, state.phase)
        assertTrue(state.browseVisible)
        assertTrue(state.shouldComposeBrowseShell)
    }

    @Test
    fun deferredAppGraphSkipsMainThreadDiskIoAndHydratesLinearizably() {
        val tempRoot = Files.createTempDirectory("enchron_startup_graph").toFile()
        try {
            val seedCtx = TempDirTestContext(tempRoot)
            val stateDir = File(seedCtx.filesDir, "enchron_state").apply { mkdirs() }

            EnchronPreferencesStore(JsonFileKeyValueStore(File(stateDir, "preferences.json"))).savePreferences(
                EnchronAppPreferences(
                    showPlexTab = false,
                    autoHideSeconds = 12,
                    tidalAppearance = EnvironmentAppearance.DARK
                )
            )
            ViewingStateStore(File(stateDir, "viewing_state.json")).recordProgress(
                mediaId = "ep-1",
                positionUs = 60_000_000L,
                durationUs = 180_000_000L,
                nowMs = 1_000L
            )
            FilesBrowsingController(sourcesFile = File(stateDir, "file_sources.json")).addSource(
                FileSourceConfig(
                    id = "webdav-1",
                    kind = FileSourceKind.WEBDAV,
                    displayName = "NAS",
                    host = "192.0.2.10",
                    port = 5006,
                    scheme = "https",
                    rootPath = "/movies"
                )
            )
            LibraryController(libraryFile = File(stateDir, "library.json")).createFolder("Sci-Fi")
            MediaServerController(serversFile = File(stateDir, "media_servers.json")).addOrUpdateServer(
                config = MediaServerConfig(
                    id = "emby-1",
                    kind = MediaServerKind.EMBY,
                    displayName = "Home Emby",
                    baseUrl = "https://192.0.2.20:8920",
                    userId = "u1"
                ),
                accessToken = "tok-1"
            )
            HostStore(File(stateDir, "moonlight_hosts.json")).upsert(
                MoonlightHostRecord(
                    id = "pc-1",
                    displayName = "Workstation",
                    address = "192.0.2.30"
                )
            )
            CertificatePinStore(File(stateDir, "certificate_pins.json"))
                .trustFingerprint("192.0.2.10", "AA:BB:CC")

            val coldRoot = Files.createTempDirectory("enchron_cold_graph").toFile()
            try {
                val coldCtx = TempDirTestContext(coldRoot)
                val coldGraph = EnchronAppGraph(
                    appContext = coldCtx,
                    deferStartupIo = true,
                    autoPrewarmInBackground = false,
                    mainDispatcher = Dispatchers.Unconfined
                )
                assertFalse(coldGraph.storageDir.exists())
                assertFalse(coldGraph.containerIndexDir.exists())
                assertFalse(coldGraph.isMoonlightStreamingActive)
            } finally {
                coldRoot.deleteRecursively()
            }

            val graph = EnchronAppGraph(
                appContext = seedCtx,
                deferStartupIo = true,
                autoPrewarmInBackground = false,
                mainDispatcher = Dispatchers.Unconfined
            )
            assertTrue(graph.filesController.state.value.sources.isEmpty())
            assertTrue(graph.libraryController.state.value.folders.isEmpty())
            assertTrue(graph.mediaServerController.state.value.servers.isEmpty())
            assertTrue(graph.playbackRuntime.viewingStateStore.recordsFlow.value.isEmpty())

            graph.updatePreferences { it.copy(showEmbyTab = false) }
            graph.ensurePrewarmed()

            val prefs = graph.preferences.value
            assertFalse(prefs.showEmbyTab)
            assertFalse(prefs.showPlexTab)
            assertEquals(12, prefs.autoHideSeconds)
            assertEquals(EnvironmentAppearance.DARK, prefs.tidalAppearance)
            assertEquals(1, graph.filesController.state.value.sources.size)
            assertEquals(1, graph.libraryController.state.value.folders.size)
            assertEquals(1, graph.mediaServerController.state.value.servers.size)
            assertEquals(60_000_000L, graph.playbackRuntime.viewingStateStore.get("ep-1")?.positionUs)
            assertEquals(1, graph.moonlightCoordinator.state.value.hosts.size)
            assertEquals("AA:BB:CC", graph.pinStore.fingerprintFor("192.0.2.10"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun pausedWindowDockedTransitionsRefreshFrameAndSettleWithoutTimeout() = runBlocking {
        runPausedTransitionScenario(simulateCodecReconfigureReset = false)
        runPausedTransitionScenario(simulateCodecReconfigureReset = true)
    }

    private suspend fun runPausedTransitionScenario(simulateCodecReconfigureReset: Boolean) {
        val snapshotRef = AtomicReference(
            PlaybackPipelineSnapshot(
                epoch = 3L,
                status = PlaybackPipelineStatus.PAUSED,
                positionUs = 15_000_000L,
                durationUs = 120_000_000L,
                displayedPtsUs = 15_000_000L,
                decodedVideoFrames = 150L,
                surfaceOwner = SurfaceOwnerKind.WINDOW,
                metadata = PlaybackMediaMetadata(width = 1920, height = 1080, fps = 24.0, videoCodec = "h264")
            )
        )
        val pausedRefreshCalls = AtomicInteger(0)
        val openStageCalls = AtomicInteger(0)
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() {}
            override fun minimizeBrowseWindow() {}
            override fun restoreBrowseWindow(): Boolean = true
            override fun restoreOrOpenPlayerWindow() {
                snapshotRef.updateAndGet { cur ->
                    cur.copy(
                        surfaceOwner = SurfaceOwnerKind.WINDOW,
                        decodedVideoFrames = if (simulateCodecReconfigureReset) 0L else cur.decodedVideoFrames
                    )
                }
            }
            override fun minimizePlayerWindow() {}
            override fun closePlayerWindow() {}
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) {
                openStageCalls.incrementAndGet()
                snapshotRef.updateAndGet { cur ->
                    cur.copy(
                        surfaceOwner = SurfaceOwnerKind.STAGE,
                        decodedVideoFrames = if (simulateCodecReconfigureReset) 0L else cur.decodedVideoFrames
                    )
                }
            }
            override suspend fun closeStage() {}
            override fun launchMainBrowseActivity() {}
            override fun finishActivity(activity: Activity) {}
        }
        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                object : PreparedEnvironmentScene {
                    override val environment: CinemaEnvironmentId = env
                    override fun prepareForReuse() {}
                    override fun close() {}
                }
            }
        )
        val tempRoot = Files.createTempDirectory("enchron_paused_transition").toFile()
        try {
            val ctx = TempDirTestContext(tempRoot)
            val runtime = PlaybackRuntime()
            val coordinator = EnchronContainerCoordinator(
                appContext = ctx,
                playbackRuntime = runtime,
                scopeDispatcher = Dispatchers.Default,
                platformActions = fakeActions,
                transitionStepDelayMs = 10L,
                stageTransitionDelayMs = 10L,
                exitStageDelayMs = 10L,
                environmentSceneRepository = repo,
                exitScreenFadeDelayMs = 10L,
                enterCutoverDurationMs = 10L,
                exitCutoverDurationMs = 10L,
                pipelineSnapshotOverride = { snapshotRef.get() },
                onPausedRefreshRequested = {
                    pausedRefreshCalls.incrementAndGet()
                    snapshotRef.updateAndGet { cur ->
                        if (cur.surfaceOwner == SurfaceOwnerKind.STAGE || cur.surfaceOwner == SurfaceOwnerKind.WINDOW) {
                            val nextFrames = if (simulateCodecReconfigureReset && cur.decodedVideoFrames == 0L) {
                                1L
                            } else if (!simulateCodecReconfigureReset) {
                                cur.decodedVideoFrames + 1L
                            } else {
                                cur.decodedVideoFrames
                            }
                            cur.copy(
                                epoch = cur.epoch + 1L,
                                decodedVideoFrames = nextFrames,
                                isSeekInProgress = false
                            )
                        } else {
                            cur
                        }
                    }
                }
            )

            coordinator.openPlayerWindow()
            coordinator.onContainerStaged(ContainerKind.PLAYER_WINDOW)
            delay(30L)
            pausedRefreshCalls.set(0)

            val enterStartNs = System.nanoTime()
            coordinator.transitionToImmersiveStage(CinemaEnvironmentId.QUIET_ROOM, EnvironmentAppearance.LIGHT)
            var stageOpenWaitMs = 0L
            while (stageOpenWaitMs < 500L && openStageCalls.get() == 0) {
                delay(10L)
                stageOpenWaitMs += 10L
            }
            assertTrue(openStageCalls.get() > 0)
            coordinator.onContainerStaged(ContainerKind.IMMERSIVE_STAGE)
            var waitedMs = 0L
            while (waitedMs < 1_500L && runtime.uiState.value.isPresentationTransitionActive) {
                delay(15L)
                waitedMs += 15L
            }
            val enterElapsedMs = (System.nanoTime() - enterStartNs) / 1_000_000L
            assertFalse(runtime.uiState.value.isPresentationTransitionActive)
            assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.settledPresentation)
            assertTrue("Expected paused refresh on WINDOW->DOCKED", pausedRefreshCalls.get() >= 1)
            assertTrue("Paused WINDOW->DOCKED took ${enterElapsedMs}ms (hit 1200ms timeout)", enterElapsedMs < 500L)

            pausedRefreshCalls.set(0)

            val exitStartNs = System.nanoTime()
            coordinator.transitionFromImmersiveStageToWindow()
            waitedMs = 0L
            while (waitedMs < 1_500L && runtime.uiState.value.isPresentationTransitionActive) {
                delay(15L)
                waitedMs += 15L
            }
            val exitElapsedMs = (System.nanoTime() - exitStartNs) / 1_000_000L
            assertFalse(runtime.uiState.value.isPresentationTransitionActive)
            assertEquals(PlaybackPresentation.WINDOW, runtime.uiState.value.settledPresentation)
            assertTrue("Expected paused refresh on DOCKED->WINDOW", pausedRefreshCalls.get() >= 1)
            assertTrue("Paused DOCKED->WINDOW took ${exitElapsedMs}ms (hit 1200ms timeout)", exitElapsedMs < 500L)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun staleStageActivityUnstageDoesNotClobberNewlyStagedContainer() = runBlocking {
        val snapshotRef = AtomicReference(
            PlaybackPipelineSnapshot(
                epoch = 5L,
                status = PlaybackPipelineStatus.RUNNING,
                positionUs = 8_000_000L,
                durationUs = 120_000_000L,
                displayedPtsUs = 8_000_000L,
                decodedVideoFrames = 240L,
                surfaceOwner = SurfaceOwnerKind.WINDOW,
                metadata = PlaybackMediaMetadata(width = 1920, height = 1080, fps = 30.0, videoCodec = "h264")
            )
        )
        val openStageCalls = AtomicInteger(0)
        val fakeActions = object : SpatialContainerPlatformActions {
            override fun openPlayerWindow() {}
            override fun minimizeBrowseWindow() {}
            override fun restoreBrowseWindow(): Boolean = true
            override fun restoreOrOpenPlayerWindow() {}
            override fun minimizePlayerWindow() {}
            override fun closePlayerWindow() {}
            override suspend fun openStage(style: StageStyle, surroundings: ImmersiveSurroundingsEffect) {
                openStageCalls.incrementAndGet()
                snapshotRef.updateAndGet { it.copy(surfaceOwner = SurfaceOwnerKind.STAGE, decodedVideoFrames = it.decodedVideoFrames + 2L) }
            }
            override suspend fun closeStage() {}
            override fun launchMainBrowseActivity() {}
            override fun finishActivity(activity: Activity) {}
        }
        val repo = EnvironmentSceneRepository(
            dispatcher = Dispatchers.Default,
            loader = { env, _ ->
                object : PreparedEnvironmentScene {
                    override val environment: CinemaEnvironmentId = env
                    override fun prepareForReuse() {}
                    override fun close() {}
                }
            }
        )
        val tempRoot = Files.createTempDirectory("enchron_stale_stage").toFile()
        try {
            val ctx = TempDirTestContext(tempRoot)
            val runtime = PlaybackRuntime()
            val coordinator = EnchronContainerCoordinator(
                appContext = ctx,
                playbackRuntime = runtime,
                scopeDispatcher = Dispatchers.Default,
                platformActions = fakeActions,
                transitionStepDelayMs = 10L,
                stageTransitionDelayMs = 200L,
                exitStageDelayMs = 10L,
                environmentSceneRepository = repo,
                exitScreenFadeDelayMs = 10L,
                enterCutoverDurationMs = 10L,
                exitCutoverDurationMs = 10L,
                pipelineSnapshotOverride = { snapshotRef.get() }
            )
            val oldStageActivity = Activity()
            val newStageActivity = Activity()
            coordinator.openPlayerWindow()
            coordinator.onContainerStaged(ContainerKind.PLAYER_WINDOW)
            delay(20L)

            val t0 = System.nanoTime()
            coordinator.transitionToImmersiveStage(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK)
            while (openStageCalls.get() == 0) {
                delay(5L)
            }
            coordinator.onContainerStaged(ContainerKind.IMMERSIVE_STAGE, newStageActivity)
            coordinator.onContainerUnstaged(ContainerKind.IMMERSIVE_STAGE, oldStageActivity)

            var waitedMs = 0L
            while (waitedMs < 1_500L && runtime.uiState.value.isPresentationTransitionActive) {
                delay(10L)
                waitedMs += 10L
            }
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
            assertFalse(runtime.uiState.value.isPresentationTransitionActive)
            assertEquals(PlaybackPresentation.DOCKED, runtime.uiState.value.settledPresentation)
            assertTrue("Stale stage activity unstage triggered timeout: ${elapsedMs}ms", elapsedMs < 500L)
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
