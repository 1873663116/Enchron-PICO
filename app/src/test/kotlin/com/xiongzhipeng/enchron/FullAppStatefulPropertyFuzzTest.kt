package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.gamestreaming.MoonlightAppEntry
import com.xiongzhipeng.enchron.gamestreaming.MoonlightHostRecord
import com.xiongzhipeng.enchron.gamestreaming.MoonlightSessionState
import com.xiongzhipeng.enchron.gamestreaming.MoonlightStreamCoordinator
import com.xiongzhipeng.enchron.medialibrary.FileSourceConfig
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.medialibrary.LibraryController
import com.xiongzhipeng.enchron.mediaserver.MediaServerConfig
import com.xiongzhipeng.enchron.mediaserver.MediaServerController
import com.xiongzhipeng.enchron.mediaserver.MediaServerKind
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import com.xiongzhipeng.enchron.playback.PlaybackRuntime
import com.xiongzhipeng.enchron.playbackcore.AudioMasterClock
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.Random

class FullAppStatefulPropertyFuzzTest {
    @Test
    fun domain1_libraryControllerStatefulFuzzPreservesTreeInvariantsAndPersistence() {
        val dir = Files.createTempDirectory("enchron_fuzz_d1").toFile()
        try {
            val libFile = File(dir, "library.json")
            val controller = LibraryController(libraryFile = libFile)
            val rng = Random(20261208L)
            var counter = 0
            for (step in 0 until 200) {
                when (rng.nextInt(7)) {
                    0 -> controller.createFolder("Folder_${counter++}")
                    1 -> {
                        val folders = controller.state.value.folders
                        if (folders.isNotEmpty()) {
                            controller.openFolder(folders[rng.nextInt(folders.size)].id)
                        }
                    }
                    2 -> controller.navigateUp()
                    3 -> controller.navigateForward()
                    4 -> {
                        val folders = controller.state.value.folders
                        if (folders.isNotEmpty()) {
                            controller.renameFolder(folders[rng.nextInt(folders.size)].id, "Renamed_${counter++}")
                        }
                    }
                    5 -> {
                        val folders = controller.state.value.folders
                        if (folders.isNotEmpty() && rng.nextBoolean()) {
                            controller.removeFolder(folders[rng.nextInt(folders.size)].id)
                        }
                    }
                    6 -> controller.navigateToRoot()
                }
                val st = controller.state.value
                assertTrue("Step $step folder names unique at current level", st.folders.map { it.name.lowercase() }.distinct().size == st.folders.size)
            }
            controller.navigateToRoot()
            val expectedRootFolders = controller.state.value.folders.map { it.id }.toSet()
            val reloaded = LibraryController(libraryFile = libFile)
            assertEquals(expectedRootFolders, reloaded.state.value.folders.map { it.id }.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun domain2_webDavFailureRollbackAndSecurityPolicyWiring() {
        val dir = Files.createTempDirectory("enchron_fuzz_d2").toFile()
        try {
            val credStore = InMemoryCredentialStore()
            val modal = AppModalPresentationCoordinator()
            val prompt = ConnectionSecurityPrompt(modal)
            val cleartext = CleartextExposurePolicy(
                approvalHandler = { host ->
                    val accepted = host.startsWith("ok.")
                    if (accepted) true else false
                }
            )
            assertTrue(cleartext.authorizeBlocking(URI("http://ok.example.com/dav/")))
            assertTrue(cleartext.authorizeBlocking(URI("http://ok.example.com/dav/")))
            assertFalse(cleartext.authorizeBlocking(URI("http://deny.example.com/dav/")))

            val files = FilesBrowsingController(
                credentialStore = credStore,
                trustPolicy = ServerTrustPolicy(CertificatePinStore()),
                cleartextPolicy = cleartext,
                sourcesFile = File(dir, "file_sources.json")
            )
            val badCfg = FileSourceConfig(
                id = "webdav_unreachable_1",
                kind = FileSourceKind.WEBDAV,
                displayName = "BadDAV",
                scheme = "http",
                host = "127.0.0.1",
                port = 1,
                rootPath = "/",
                username = "u"
            )
            val failed = runCatching { files.addAndLoadSourceSync(badCfg, password = "p") }.isFailure
            assertTrue(failed)
            assertTrue("Failed brand-new WebDAV source must not remain persisted", files.state.value.sources.none { it.id == badCfg.id })
            assertNull("Failed brand-new WebDAV credentials must be rolled back", credStore.get(badCfg.id))

            runBlocking {
                val res = prompt.questionFlow.value
                assertNull(res)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun domain3_mediaServerRemoveClearsShelvesAndDetailState() {
        val dir = Files.createTempDirectory("enchron_fuzz_d3").toFile()
        try {
            val ctrl = MediaServerController(
                credentialStore = InMemoryCredentialStore(),
                serversFile = File(dir, "servers.json")
            )
            val cfg = MediaServerConfig(
                id = "emby_test_1",
                kind = MediaServerKind.EMBY,
                displayName = "MockEmby",
                baseUrl = "http://127.0.0.1:8096"
            )
            ctrl.addOrUpdateServer(cfg, accessToken = "tok", username = "u", userId = "u1")
            ctrl.removeServer(cfg.id)
            val st = ctrl.state.value
            assertTrue(st.servers.isEmpty())
            assertTrue(st.homeShelves.isEmpty())
            assertNull(st.detailBundle)
            assertNull(st.selectedItemDetail)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun domain4_playbackRateAndClockAndPictureFormatFuzz() {
        val clock = AudioMasterClock()
        val rng = Random(424242L)
        val presets = floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f, 4.0f, 5.0f, 8.0f, -1.0f)
        var tNs = 1_000_000_000L
        clock.reset(0L, startPaused = false)
        for (i in 0 until 500) {
            when (rng.nextInt(4)) {
                0 -> {
                    val rate = presets[rng.nextInt(presets.size)]
                    clock.setPlaybackRate(rate)
                }
                1 -> clock.setPaused(rng.nextBoolean())
                2 -> clock.reset(rng.nextInt(600_000_000).toLong(), startPaused = rng.nextBoolean())
                3 -> {
                    tNs += (rng.nextInt(200) + 1) * 1_000_000L
                    val pos = clock.currentPositionUs(tNs)
                    assertTrue("Position must be non-negative", pos >= 0L)
                }
            }
        }
        clock.reset(0L, startPaused = false)
        clock.setPlaybackRate(5.0f)
        val anchorNs = System.nanoTime()
        clock.anchorHardwareTimestamp(0L, anchorNs)
        val afterOneSec = clock.currentPositionUs(anchorNs + 1_000_000_000L)
        assertEquals(5_000_000L, afterOneSec)

        val vr180 = VideoPictureFormat.resolveFromProbe("vr180", "side_by_side")
        assertEquals(VideoProjectionKind.VR180, vr180.projectionKind)
        assertEquals(VideoViewPackingKind.SIDE_BY_SIDE, vr180.viewPackingKind)
        val pano360 = VideoPictureFormat.resolveFromProbe("equirectangular360", "mono")
        assertEquals(VideoProjectionKind.EQUIRECTANGULAR360, pano360.projectionKind)
    }

    @Test
    fun domain5_moonlightDisconnectCancelsInFlightConnectAndResetsState() {
        val dir = Files.createTempDirectory("enchron_fuzz_d5").toFile()
        try {
            val runtime = PlaybackRuntime(context = null, storageDir = dir)
            val coord = MoonlightStreamCoordinator(playbackRuntime = runtime, context = null, storageDir = dir)
            val host = MoonlightHostRecord(
                id = "mock-host-1",
                displayName = "MockSunshine",
                address = "127.0.0.1",
                httpPort = 1,
                httpsPort = 2,
                paired = true
            )
            coord.hostStore.upsert(host)
            coord.startStream(host.id, MoonlightAppEntry(id = 1, title = "Desktop"), PlaybackPresentation.WINDOW)
            coord.disconnectStream(quitHostApp = false)
            assertEquals(MoonlightSessionState.DISCONNECTED, coord.state.value.session.state)
            assertFalse(coord.state.value.session.pointerCaptured)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun domain6_preferencesRoundTripAndTabVisibilityFuzz() {
        val dir = Files.createTempDirectory("enchron_fuzz_d6").toFile()
        try {
            val kv = JsonFileKeyValueStore(File(dir, "prefs.json"))
            val store = EnchronPreferencesStore(kv = kv, isDebugBuild = true)
            val rng = Random(999111L)
            val envs = CinemaEnvironmentId.entries
            val apps = EnvironmentAppearance.entries
            val resumePolicies = ResumePlaybackPolicy.entries
            val endBehaviors = PlaybackEndBehavior.entries
            val speeds = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f, 5.0f)

            for (i in 0 until 200) {
                val expected = EnchronAppPreferences(
                    showEmbyTab = rng.nextBoolean(),
                    showPlexTab = rng.nextBoolean(),
                    showJellyfinTab = rng.nextBoolean(),
                    moonlightEnabled = rng.nextBoolean(),
                    resumePolicy = resumePolicies[rng.nextInt(resumePolicies.size)],
                    endBehavior = endBehaviors[rng.nextInt(endBehaviors.size)],
                    defaultSpeed = speeds[rng.nextInt(speeds.size)],
                    autoHideSeconds = listOf(4, 8, 12, 16)[rng.nextInt(4)],
                    lowerAmbientBrightness = rng.nextBoolean(),
                    playbackShortcutsEnabled = rng.nextBoolean(),
                    holdPlaybackSpeed = HoldPlaybackSpeedPolicy.normalizeFloat(speeds[rng.nextInt(speeds.size)]),
                    developerOverlayEnabled = rng.nextBoolean(),
                    developerDetailedMetrics = rng.nextBoolean(),
                    defaultEnvironment = envs[rng.nextInt(envs.size)],
                    tidalAppearance = apps[rng.nextInt(apps.size)]
                )
                store.savePreferences(expected)
                val loaded = EnchronPreferencesStore(kv = JsonFileKeyValueStore(File(dir, "prefs.json")), isDebugBuild = true).loadPreferences()
                assertEquals("Step $i preferences round-trip failed", expected, loaded)

                val vis = MediaLibraryTabVisibility(
                    emby = loaded.showEmbyTab,
                    plex = loaded.showPlexTab,
                    jellyfin = loaded.showJellyfinTab
                )
                for (tab in EnchronPrimaryTab.entries) {
                    val resolved = tab.contentDestination(vis, loaded.moonlightEnabled)
                    when (resolved) {
                        EnchronPrimaryTab.EMBY -> assertTrue(loaded.showEmbyTab)
                        EnchronPrimaryTab.PLEX -> assertTrue(loaded.showPlexTab)
                        EnchronPrimaryTab.JELLYFIN -> assertTrue(loaded.showJellyfinTab)
                        EnchronPrimaryTab.MOONLIGHT -> assertTrue(loaded.moonlightEnabled)
                        else -> Unit
                    }
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
