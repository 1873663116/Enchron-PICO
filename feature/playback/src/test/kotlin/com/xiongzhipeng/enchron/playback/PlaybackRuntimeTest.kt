package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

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
}
