package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.designsystem.ArtworkStore
import com.xiongzhipeng.enchron.playback.ViewingStateStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PreferencesPersistenceTest {
    private fun resolveVectorsFile(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            val candidate = File(dir, "config/upstream/vectors/app.json")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Unable to locate config/upstream/vectors/app.json")
    }

    @Test
    fun testRoundTripDefaultsAndMigration() {
        val dir = Files.createTempDirectory("enchron_prefs_rt").toFile()
        try {
            val file = File(dir, "prefs.json")
            val store = EnchronPreferencesStore(JsonFileKeyValueStore(file))
            val empty = store.loadPreferences()
            assertEquals(8, empty.autoHideSeconds)
            assertTrue(empty.playbackShortcutsEnabled)
            assertEquals(2.0f, empty.holdPlaybackSpeed, 0.0001f)

            val prefs = EnchronAppPreferences(
                resumePolicy = ResumePlaybackPolicy.ALWAYS_RESUME,
                endBehavior = PlaybackEndBehavior.PLAY_NEXT,
                defaultSpeed = 1.5f,
                playbackShortcutsEnabled = false,
                holdPlaybackSpeed = 3.0f,
                autoHideSeconds = 15
            )
            store.savePreferences(prefs)
            assertEquals(prefs, EnchronPreferencesStore(JsonFileKeyValueStore(file)).loadPreferences())

            val kv = InMemoryKeyValueStore()
            kv.set(EnchronPreferencesStore.RESUME_POLICY_KEY, "alwaysResume")
            kv.set(EnchronPreferencesStore.DEFAULT_SPEED_KEY, 1.5)
            kv.set(EnchronPreferencesStore.CONTROLS_AUTO_HIDE_KEY, 15)
            val migrated = EnchronPreferencesStore(kv).loadPreferences()
            assertTrue(migrated.playbackShortcutsEnabled)
            assertEquals(2.0f, migrated.holdPlaybackSpeed, 0.0001f)
            assertEquals(ResumePlaybackPolicy.ALWAYS_RESUME, migrated.resumePolicy)
            assertEquals(1.5f, migrated.defaultSpeed, 0.0001f)
            assertEquals(15, migrated.autoHideSeconds)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun testBoundaryValuesForShortcutsHoldSpeedAndMediaLibraryTabs() {
        val kv = InMemoryKeyValueStore()
        val store = EnchronPreferencesStore(kv)

        val shortcutCases: List<Pair<Any?, Boolean>> = listOf(
            null to true,
            false to false,
            true to true,
            "false" to true,
            0 to true,
            1 to true,
            mapOf("enabled" to false) to true
        )
        for ((stored, expected) in shortcutCases) {
            kv.set(EnchronPreferencesStore.SURFACE_GESTURES_KEY, stored)
            assertEquals(expected, store.loadPreferences().playbackShortcutsEnabled)
        }

        val loadSpeedCases: List<Pair<Any?, Double>> = listOf(
            null to 2.0,
            "3" to 2.0,
            false to 2.0,
            true to 2.0,
            Double.NaN to 2.0,
            Double.POSITIVE_INFINITY to 2.0,
            Double.NEGATIVE_INFINITY to 2.0,
            -1.0 to 0.25,
            0.0 to 0.25,
            0.25 to 0.25,
            1.0 to 2.0,
            2.37 to 2.37,
            1.5 to 1.5,
            2 to 2.0,
            3.0 to 3.0,
            5.0 to 5.0,
            100.0 to 5.0
        )
        for ((stored, expected) in loadSpeedCases) {
            kv.set(EnchronPreferencesStore.HOLD_SPEED_KEY, stored)
            assertEquals(expected.toFloat(), store.loadPreferences().holdPlaybackSpeed, 0.0001f)
        }

        val dir = Files.createTempDirectory("enchron_prefs_save").toFile()
        try {
            val file = File(dir, "prefs.json")
            val fileStore = EnchronPreferencesStore(JsonFileKeyValueStore(file))
            val saveSpeedCases = listOf(
                -1.0 to 0.25,
                0.25 to 0.25,
                0.5 to 0.5,
                0.75 to 0.75,
                1.0 to 2.0,
                1.01 to 1.01,
                0.99 to 0.99,
                2.37 to 2.37,
                1.25 to 1.25,
                1.5 to 1.5,
                1.75 to 1.75,
                2.0 to 2.0,
                3.0 to 3.0,
                5.0 to 5.0,
                100.0 to 5.0,
                Double.NaN to 2.0,
                Double.POSITIVE_INFINITY to 2.0,
                Double.NEGATIVE_INFINITY to 2.0
            )
            for ((speed, expected) in saveSpeedCases) {
                fileStore.savePreferences(
                    EnchronAppPreferences(
                        playbackShortcutsEnabled = false,
                        holdPlaybackSpeed = speed.toFloat()
                    )
                )
                val restored = EnchronPreferencesStore(JsonFileKeyValueStore(file)).loadPreferences()
                assertFalse(restored.playbackShortcutsEnabled)
                assertEquals(expected.toFloat(), restored.holdPlaybackSpeed, 0.0001f)
                assertEquals(1.0f, restored.defaultSpeed, 0.0001f)
            }
        } finally {
            dir.deleteRecursively()
        }

        val tabCases: List<Pair<Any?, List<Boolean>>> = listOf(
            null to listOf(true, true, true),
            "invalid" to listOf(true, true, true),
            mapOf("emby" to false) to listOf(false, true, true),
            mapOf("emby" to "false", "plex" to false, "jellyfin" to 0) to listOf(true, false, true),
            mapOf("emby" to 1, "plex" to "true", "jellyfin" to false) to listOf(true, true, false),
            mapOf("emby" to false, "plex" to false, "jellyfin" to false, "future" to true) to listOf(false, false, false)
        )
        for ((stored, expected) in tabCases) {
            kv.set(EnchronPreferencesStore.MEDIA_LIBRARY_TABS_KEY, stored)
            val loaded = store.loadPreferences()
            assertEquals(expected, listOf(loaded.showEmbyTab, loaded.showPlexTab, loaded.showJellyfinTab))
        }
    }

    @Test
    fun testSettingsSyncTabSubsetsAndWindowVisibility() {
        val kv = InMemoryKeyValueStore()
        val store = EnchronPreferencesStore(kv)
        store.savePreferences(
            EnchronAppPreferences(
                defaultSpeed = 1.5f,
                playbackShortcutsEnabled = false,
                holdPlaybackSpeed = 3.0f
            )
        )
        var syncedShortcuts = true
        var syncedHoldSpeed = 1.0f
        val settings = SettingsCoordinator(store) {
            syncedShortcuts = it.playbackShortcutsEnabled
            syncedHoldSpeed = it.holdPlaybackSpeed
        }
        assertFalse(syncedShortcuts)
        assertEquals(3.0f, syncedHoldSpeed, 0.0001f)
        settings.update { it.copy(playbackShortcutsEnabled = true) }
        assertTrue(syncedShortcuts)
        settings.update { it.copy(holdPlaybackSpeed = 1.0f) }
        assertEquals(2.0f, syncedHoldSpeed, 0.0001f)
        assertEquals(2.0f, settings.preferences.holdPlaybackSpeed, 0.0001f)
        settings.update { it.copy(holdPlaybackSpeed = 0.5f) }
        assertEquals(0.5f, syncedHoldSpeed, 0.0001f)
        val restored = store.loadPreferences()
        assertTrue(restored.playbackShortcutsEnabled)
        assertEquals(0.5f, restored.holdPlaybackSpeed, 0.0001f)
        assertEquals(1.5f, restored.defaultSpeed, 0.0001f)

        for (mask in 0 until 8) {
            val emby = (mask and 4) != 0
            val plex = (mask and 2) != 0
            val jellyfin = (mask and 1) != 0
            val subKv = InMemoryKeyValueStore()
            val model = SettingsCoordinator(EnchronPreferencesStore(subKv))
            model.update { it.copy(showEmbyTab = emby, showPlexTab = plex, showJellyfinTab = jellyfin) }
            val reloaded = SettingsCoordinator(EnchronPreferencesStore(subKv)).preferences
            assertEquals(listOf(emby, plex, jellyfin), listOf(reloaded.showEmbyTab, reloaded.showPlexTab, reloaded.showJellyfinTab))

            val visibility = MediaLibraryTabVisibility(emby = emby, plex = plex, jellyfin = jellyfin)
            val tabs = listOf(
                EnchronPrimaryTab.FILES,
                EnchronPrimaryTab.EMBY,
                EnchronPrimaryTab.PLEX,
                EnchronPrimaryTab.JELLYFIN,
                EnchronPrimaryTab.SETTINGS,
                EnchronPrimaryTab.ENVIRONMENTS
            )
            val expected = listOf(
                EnchronPrimaryTab.FILES,
                if (emby) EnchronPrimaryTab.EMBY else EnchronPrimaryTab.FILES,
                if (plex) EnchronPrimaryTab.PLEX else EnchronPrimaryTab.FILES,
                if (jellyfin) EnchronPrimaryTab.JELLYFIN else EnchronPrimaryTab.FILES,
                EnchronPrimaryTab.SETTINGS,
                EnchronPrimaryTab.ENVIRONMENTS
            )
            assertEquals(expected, tabs.map { it.contentDestination(visibility) })
            assertEquals(expected, tabs.map { it.contentDestination(visibility).contentDestination(visibility) })
        }

        val multiKv = InMemoryKeyValueStore()
        val multiStore = EnchronPreferencesStore(multiKv)
        val multiModel = SettingsCoordinator(multiStore)
        multiModel.update {
            it.copy(
                showPlexTab = false,
                defaultSpeed = 1.5f,
                endBehavior = PlaybackEndBehavior.PLAY_NEXT,
                lowerAmbientBrightness = false
            )
        }
        multiModel.update { it.copy(showEmbyTab = false) }
        val first = multiStore.loadPreferences()
        assertEquals(listOf(false, false, true), listOf(first.showEmbyTab, first.showPlexTab, first.showJellyfinTab))
        assertEquals(1.5f, first.defaultSpeed, 0.0001f)
        multiModel.update { it.copy(showJellyfinTab = false) }
        val finalReloaded = multiStore.loadPreferences()
        assertEquals(listOf(false, false, false), listOf(finalReloaded.showEmbyTab, finalReloaded.showPlexTab, finalReloaded.showJellyfinTab))
        assertEquals(1.5f, finalReloaded.defaultSpeed, 0.0001f)
        assertEquals(PlaybackEndBehavior.PLAY_NEXT, finalReloaded.endBehavior)
        assertFalse(finalReloaded.lowerAmbientBrightness)

        val compact = BrowserWindowVisibility(isMainWindow = true, isBrowsing = true, isCompact = true)
        assertEquals(WindowOverlayVisibility.HIDDEN, compact.tabBarVisibility)
        assertEquals(WindowOverlayVisibility.AUTOMATIC, compact.systemOverlays)
        assertEquals(
            WindowOverlayVisibility.AUTOMATIC,
            BrowserWindowVisibility(isMainWindow = true, isBrowsing = true).tabBarVisibility
        )
    }

    @Test
    fun testAppGoldenVectorsMatchProductionLogic() {
        val root = Json.parseToJsonElement(resolveVectorsFile().readText(Charsets.UTF_8)).jsonObject
        assertEquals("enchron-pico.golden-vectors@1", root["schema"]!!.jsonPrimitive.content)
        val vectors = root["vectors"]!!.jsonObject

        val defaults = vectors["settingsDefaults"]!!.jsonObject
        val emptyPrefs = EnchronPreferencesStore(InMemoryKeyValueStore()).loadPreferences()
        assertEquals(defaults["resumePolicy"]!!.jsonPrimitive.content, emptyPrefs.resumePolicy.name)
        assertEquals(defaults["endBehavior"]!!.jsonPrimitive.content, emptyPrefs.endBehavior.name)
        assertEquals(defaults["defaultSpeed"]!!.jsonPrimitive.double.toFloat(), emptyPrefs.defaultSpeed, 0.0001f)
        assertEquals(defaults["autoHideSeconds"]!!.jsonPrimitive.int, emptyPrefs.autoHideSeconds)
        assertEquals(defaults["lowerAmbientBrightness"]!!.jsonPrimitive.boolean, emptyPrefs.lowerAmbientBrightness)
        assertEquals(defaults["playbackShortcutsEnabled"]!!.jsonPrimitive.boolean, emptyPrefs.playbackShortcutsEnabled)
        assertEquals(defaults["holdPlaybackSpeed"]!!.jsonPrimitive.double.toFloat(), emptyPrefs.holdPlaybackSpeed, 0.0001f)
        assertEquals(defaults["showEmbyTab"]!!.jsonPrimitive.boolean, emptyPrefs.showEmbyTab)
        assertEquals(defaults["showPlexTab"]!!.jsonPrimitive.boolean, emptyPrefs.showPlexTab)
        assertEquals(defaults["showJellyfinTab"]!!.jsonPrimitive.boolean, emptyPrefs.showJellyfinTab)
        assertEquals(defaults["moonlightEnabled"]!!.jsonPrimitive.boolean, emptyPrefs.moonlightEnabled)

        for (el in vectors["holdPlaybackSpeedNormalization"]!!.jsonArray) {
            val row = el.jsonObject
            val input = row["input"]!!.jsonPrimitive.double
            val expected = row["expected"]!!.jsonPrimitive.double
            assertEquals(expected, HoldPlaybackSpeedPolicy.normalize(input), 0.0001)
        }

        for (el in vectors["navigationTabRouting"]!!.jsonArray) {
            val row = el.jsonObject
            val vis = MediaLibraryTabVisibility(
                emby = row["emby"]!!.jsonPrimitive.boolean,
                plex = row["plex"]!!.jsonPrimitive.boolean,
                jellyfin = row["jellyfin"]!!.jsonPrimitive.boolean
            )
            val requested = EnchronPrimaryTab.valueOf(row["requested"]!!.jsonPrimitive.content)
            val expected = EnchronPrimaryTab.valueOf(row["expected"]!!.jsonPrimitive.content)
            assertEquals(expected, requested.contentDestination(vis))
        }

        for (el in vectors["browserWindowVisibility"]!!.jsonArray) {
            val row = el.jsonObject
            val vis = BrowserWindowVisibility(
                isMainWindow = row["isMainWindow"]!!.jsonPrimitive.boolean,
                isBrowsing = row["isBrowsing"]!!.jsonPrimitive.boolean,
                isCompact = row["isCompact"]!!.jsonPrimitive.boolean
            )
            assertEquals(WindowOverlayVisibility.valueOf(row["expectedTabBar"]!!.jsonPrimitive.content), vis.tabBarVisibility)
            assertEquals(WindowOverlayVisibility.valueOf(row["expectedSystemOverlays"]!!.jsonPrimitive.content), vis.systemOverlays)
        }

        fun issueFor(name: String): AppSingleSlotIssue = when (name) {
            "ServerCertificateChanged" -> AppSingleSlotIssue.ServerCertificateChanged("media.local", "AA:BB", "CC:DD")
            "CapabilityUnavailable" -> AppSingleSlotIssue.CapabilityUnavailable(CapabilityUnavailableKind.VIDEO_DECODER_UNAVAILABLE)
            "MediaOpeningFailed" -> AppSingleSlotIssue.MediaOpeningFailed
            "ActivePlaybackFailure" -> AppSingleSlotIssue.ActivePlaybackFailure("interrupted")
            "SourceUnavailable" -> AppSingleSlotIssue.SourceUnavailable("offline")
            else -> error("Unknown issue $name")
        }

        for (el in vectors["issueSingleSlotPrecedence"]!!.jsonArray) {
            val row = el.jsonObject
            val current = issueFor(row["current"]!!.jsonPrimitive.content)
            val incoming = issueFor(row["incoming"]!!.jsonPrimitive.content)
            val winner = AppIssueSingleSlotPolicy.resolve(current, incoming)
            assertEquals(row["expectedWinner"]!!.jsonPrimitive.content, winner::class.simpleName)
            assertEquals(row["locksPlaybackUntilStopped"]!!.jsonPrimitive.boolean, winner.locksPlaybackUntilStopped)
        }

        val storageDir = Files.createTempDirectory("enchron_storage_vec").toFile()
        try {
            val artStore = ArtworkStore(File(storageDir, "art"))
            val idxDir = File(storageDir, "idx").apply { mkdirs() }
            val viewStore = ViewingStateStore(File(storageDir, "view.json"))
            artStore.putRaw("poster-1", ByteArray(256) { 1 }, hasAlpha = false)
            File(idxDir, "entry.idx").writeBytes(ByteArray(512) { 2 })
            viewStore.recordProgress("m1", 20_000_000L, 120_000_000L)
            viewStore.recordProgress("m2", 30_000_000L, 120_000_000L)
            val manager = AppStorageManager(artStore, idxDir, viewStore)
            val initial = manager.report()
            assertTrue(initial.artworkCacheBytes > 0L)
            assertTrue(initial.containerIndexBytes > 0L)
            assertEquals(2, initial.viewingProgressCount)

            for (el in vectors["storageClearingIsolation"]!!.jsonArray) {
                val row = el.jsonObject
                val report = when (row["action"]!!.jsonPrimitive.content) {
                    "clearArtworkCache" -> manager.clearArtworkCache()
                    "clearContainerIndexCache" -> manager.clearContainerIndexCache()
                    "clearViewingProgress" -> manager.clearViewingProgress()
                    else -> error("Unknown action")
                }
                assertEquals(row["artworkBytesAfter"]!!.jsonPrimitive.int.toLong(), report.artworkCacheBytes)
                assertEquals(row["indexBytesPositiveAfter"]!!.jsonPrimitive.boolean, report.containerIndexBytes > 0L)
                assertEquals(row["viewingCountAfter"]!!.jsonPrimitive.int, report.viewingProgressCount)
            }
        } finally {
            storageDir.deleteRecursively()
        }
    }
}
