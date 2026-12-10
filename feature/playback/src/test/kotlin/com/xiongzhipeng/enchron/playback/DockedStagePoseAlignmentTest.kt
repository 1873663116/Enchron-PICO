package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentSceneCatalog
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Vec2f
import com.xiongzhipeng.enchron.environment.Vec3f
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import org.junit.Assert.assertEquals
import org.junit.Test

class DockedStagePoseAlignmentTest {
    @Test
    fun tidalRestPoseMatchesUpstreamWorldOriginAndElevationInvariance() {
        val geometry = EnvironmentSceneCatalog.geometry(CinemaEnvironmentId.TIDAL)
        val restPose = TidalEnvironmentDescriptor.screenRestPose
        val roomOrigin = Vec3f(0f, TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS, 0f)

        val rest = PlaybackDockedPoseSolver.solve(
            transform = PlaybackSurfaceTransform(
                distance = geometry.defaultDistanceMeters,
                elevationDegrees = 0.0,
                scale = geometry.defaultScreenHeightMeters,
                viewerHeight = geometry.defaultViewerHeightMeters
            ),
            geometry = geometry,
            restPose = restPose,
            meshSize = Vec2f(16f, 9f),
            roomOrigin = roomOrigin
        )

        assertEquals(0f, rest.roomPosition.x, 1e-4f)
        assertEquals(0.6f, rest.roomPosition.y, 1e-4f)
        assertEquals(0f, rest.roomPosition.z, 1e-4f)
        assertEquals(3.372264f, rest.center.y, 1e-4f)
        assertEquals(-14.450059f, rest.center.z, 1e-4f)

        val expectedLocal = restPose.center - roomOrigin
        for (elevation in listOf(0.0, 30.0, 90.0)) {
            val tilted = PlaybackDockedPoseSolver.solve(
                transform = PlaybackSurfaceTransform(
                    distance = geometry.defaultDistanceMeters,
                    elevationDegrees = elevation,
                    scale = geometry.defaultScreenHeightMeters,
                    viewerHeight = 0.0
                ),
                geometry = geometry,
                restPose = restPose,
                meshSize = Vec2f(16f, 9f),
                roomOrigin = roomOrigin
            )
            val localScreen = tilted.roomRotation.inverse.act(tilted.center - tilted.roomPosition)
            assertEquals(expectedLocal.x, localScreen.x, 1e-3f)
            assertEquals(expectedLocal.y, localScreen.y, 1e-3f)
            assertEquals(expectedLocal.z, localScreen.z, 1e-3f)
        }
    }

    @Test
    fun quietRoomRestPoseMatchesUpstreamViewerHeightAndMovesViewerStrategy() {
        val geometry = EnvironmentSceneCatalog.geometry(CinemaEnvironmentId.QUIET_ROOM)
        val restPose = EnvironmentScreenRestPose(
            positionMeters = Vec3f(0f, 3.5f, -7.98f),
            widthMeters = 8.0f * (16f / 9f),
            heightMeters = 8.0f
        )

        val pose = PlaybackDockedPoseSolver.solve(
            transform = PlaybackSurfaceTransform(
                distance = geometry.defaultDistanceMeters,
                elevationDegrees = 0.0,
                scale = geometry.defaultScreenHeightMeters,
                viewerHeight = geometry.defaultViewerHeightMeters
            ),
            geometry = geometry,
            restPose = restPose,
            meshSize = Vec2f(16f, 9f),
            roomOrigin = Vec3f.ZERO
        )

        assertEquals(0f, pose.roomPosition.x, 1e-4f)
        assertEquals(-0.5f, pose.roomPosition.y, 1e-4f)
        assertEquals(7.98f - 12.0f, pose.roomPosition.z, 1e-3f)
        assertEquals(3.0f, pose.center.y, 1e-4f)
        assertEquals(-12.0f, pose.center.z, 1e-4f)

        val floorWorldY = pose.roomPosition.y + (-0.75f)
        val ceilingWorldY = pose.roomPosition.y + 7.75f
        assertEquals(0.25f, (pose.center.y - pose.halfHeight) - floorWorldY, 1e-3f)
        assertEquals(0.25f, ceilingWorldY - (pose.center.y + pose.halfHeight), 1e-3f)
    }
}
