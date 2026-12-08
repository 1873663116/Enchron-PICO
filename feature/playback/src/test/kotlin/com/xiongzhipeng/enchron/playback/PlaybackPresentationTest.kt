package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPresentationTest {
    @Test
    fun enforcesValidPresentationEdges() {
        assertEquals(PresentationEdge.ENTER_IMMERSIVE, PlaybackPresentation.edge(PlaybackPresentation.WINDOW, PlaybackPresentation.DOCKED))
        assertEquals(PresentationEdge.ENTER_IMMERSIVE, PlaybackPresentation.edge(PlaybackPresentation.PORTAL, PlaybackPresentation.PANORAMA))
        assertEquals(PresentationEdge.EXIT_IMMERSIVE, PlaybackPresentation.edge(PlaybackPresentation.DOCKED, PlaybackPresentation.WINDOW))
        assertEquals(PresentationEdge.PROJECTION_SWAP, PlaybackPresentation.edge(PlaybackPresentation.WINDOW, PlaybackPresentation.PORTAL))
        assertEquals(PresentationEdge.ILLEGAL, PlaybackPresentation.edge(PlaybackPresentation.WINDOW, PlaybackPresentation.PANORAMA))
        assertEquals(PlaybackPresentation.DOCKED, PlaybackPresentation.WINDOW.enterImmersiveTarget())
        assertEquals(PlaybackPresentation.PORTAL, PlaybackPresentation.PANORAMA.exitImmersiveTarget())
    }

    @Test
    fun resolvesCanonicalEnvironmentSceneContractsAndPlacementBounds() {
        assertNotNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.QUIET_ROOM))
        assertNotNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.OCEAN))
        assertNotNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.TIDAL))
        val tidal = DockedPlacementBounds.forEnvironment(CinemaEnvironmentId.TIDAL)
        assertEquals(false, tidal.heightEnabled)
        assertEquals(false, tidal.distanceEnabled)
        assertEquals(true, tidal.elevationEnabled)
        val ocean = DockedPlacementBounds.forEnvironment(CinemaEnvironmentId.OCEAN)
        assertEquals(true, ocean.heightEnabled)
        assertEquals(true, ocean.distanceEnabled)
    }

    @Test
    fun windowGeometryPolicyAdaptsWindowAndPortalAspectRatios() {
        val mono2By1 = WindowPlaybackLayout.forVideo(3840, 1920, VideoViewPackingKind.MONO)
        val windowPolicy = WindowPlaybackGeometryPolicy.resolve(PlaybackPresentation.WINDOW, mono2By1)
        assertEquals(2.0f, windowPolicy.aspectRatio, 0.001f)
        assertEquals(1358f, windowPolicy.defaultWidthDp, 0.5f)
        assertEquals(679f, windowPolicy.defaultHeightDp, 0.5f)

        val sbs1By1 = WindowPlaybackLayout.forVideo(3840, 1920, VideoViewPackingKind.SIDE_BY_SIDE)
        val flatStereoPolicy = WindowPlaybackGeometryPolicy.resolve(PlaybackPresentation.WINDOW, sbs1By1)
        assertEquals(1.0f, flatStereoPolicy.aspectRatio, 0.001f)
        assertEquals(960f, flatStereoPolicy.defaultWidthDp, 0.5f)
        assertEquals(960f, flatStereoPolicy.defaultHeightDp, 0.5f)

        val portalPolicy = WindowPlaybackGeometryPolicy.resolve(PlaybackPresentation.PORTAL, sbs1By1)
        assertEquals(16f / 9f, portalPolicy.aspectRatio, 0.001f)
        assertEquals(1280f, portalPolicy.defaultWidthDp, 0.5f)
        assertEquals(720f, portalPolicy.defaultHeightDp, 0.5f)
    }

    @Test
    fun windowSurfaceFitNeverExceedsContainerBounds() {
        val wideFit = WindowSurfaceFit.fit(0.80f, 0.45f, 16f / 9f)
        assertTrue(wideFit.widthMeters <= 0.8001f)
        assertTrue(wideFit.heightMeters <= 0.4501f)
        assertEquals(16f / 9f, wideFit.widthMeters / wideFit.heightMeters, 0.001f)

        val squareInWide = WindowSurfaceFit.fit(0.80f, 0.45f, 1.0f)
        assertTrue(squareInWide.widthMeters <= 0.8001f)
        assertTrue(squareInWide.heightMeters <= 0.4501f)
        assertEquals(0.45f, squareInWide.heightMeters, 0.001f)
        assertEquals(0.45f, squareInWide.widthMeters, 0.001f)

        val ultrawideInSquare = WindowSurfaceFit.fit(0.50f, 0.50f, 2.0f)
        assertTrue(ultrawideInSquare.widthMeters <= 0.5001f)
        assertTrue(ultrawideInSquare.heightMeters <= 0.5001f)
        assertEquals(0.50f, ultrawideInSquare.widthMeters, 0.001f)
        assertEquals(0.25f, ultrawideInSquare.heightMeters, 0.001f)
    }
}
