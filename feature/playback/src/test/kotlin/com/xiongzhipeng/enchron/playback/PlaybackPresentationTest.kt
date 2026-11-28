package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
}
