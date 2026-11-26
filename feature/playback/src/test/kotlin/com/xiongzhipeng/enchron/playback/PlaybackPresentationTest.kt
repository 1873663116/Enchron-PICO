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
    fun resolvesQuietRoomAndTidalSceneContracts() {
        assertNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.DARK_THEATER))
        assertNotNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.QUIET_ROOM))
        assertNotNull(EnvironmentSceneRegistry.descriptorFor(CinemaEnvironmentId.TIDAL))
    }
}
