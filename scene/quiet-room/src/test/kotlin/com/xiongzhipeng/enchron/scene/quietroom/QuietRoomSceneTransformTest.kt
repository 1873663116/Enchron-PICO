package com.xiongzhipeng.enchron.scene.quietroom

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class QuietRoomSceneTransformTest {
    @Test
    fun accumulatesIntermediateRootOffsetForQuietRoomHierarchy() {
        val rootNode = NodeLocalTransform(tx = 0f, ty = -0.5f, tz = 0f)
        val planeNode = NodeLocalTransform(
            tx = 0f,
            ty = 4.0f,
            tz = -7.98f,
            qx = -3.0903287e-8f,
            qy = 0.70722884f,
            qz = 0.7069847f,
            qw = 3.0913956e-8f,
            sx = 142.29997f,
            sy = 1.0f,
            sz = 79.999985f
        )
        val floorNode = NodeLocalTransform(tx = 0f, ty = -0.25f, tz = 0f)
        val ceilingNode = NodeLocalTransform(tx = 0f, ty = 8.25f, tz = 0f)

        val (cx, cy, cz) = composePointInRoot(listOf(planeNode, rootNode))
        val (hx, hy, hz) = composeVectorInRoot(
            0f,
            0f,
            QuietRoomEnvironmentDescriptor.authoringScreenBaseMeters,
            listOf(planeNode, rootNode)
        )
        val height = sqrt(hx * hx + hy * hy + hz * hz)
        val floorOffsetY = composePointInRoot(listOf(floorNode, rootNode)).second
        val ceilingOffsetY = composePointInRoot(listOf(ceilingNode, rootNode)).second

        assertEquals(0f, cx, 1e-4f)
        assertEquals(3.5f, cy, 1e-4f)
        assertEquals(-7.98f, cz, 1e-4f)
        assertEquals(8.0f, height, 1e-3f)
        assertEquals(-0.75f, floorOffsetY, 1e-4f)
        assertEquals(7.75f, ceilingOffsetY, 1e-4f)

        val halfHeight = height * 0.5f
        val lift = 1.6f - cy
        val screenCenterY = cy + lift
        val roomY = lift
        val floorWorldY = roomY + floorOffsetY
        val ceilingWorldY = roomY + ceilingOffsetY
        val bottomGap = (screenCenterY - halfHeight) - floorWorldY
        val topGap = ceilingWorldY - (screenCenterY + halfHeight)

        assertEquals(0.25f, bottomGap, 1e-3f)
        assertEquals(0.25f, topGap, 1e-3f)
    }

    @Test
    fun locksScreenToAuthoredPlaneAcrossDistanceHeightAndElevation() {
        val rootNode = NodeLocalTransform(tx = 0f, ty = -0.5f, tz = 0f)
        val planeNode = NodeLocalTransform(tx = 0f, ty = 4.0f, tz = -7.98f)
        val (_, y0, z0) = composePointInRoot(listOf(planeNode, rootNode))
        val restDistance = -z0

        for (distance in listOf(5f, 7.98f, 12f, 18f)) {
            for (viewerHeight in listOf(-1f, 0f, 1.5f, 3f)) {
                for (elevationDeg in listOf(0f, 20f, 45f, 90f)) {
                    val theta = Math.toRadians(elevationDeg.toDouble()).toFloat()
                    val sinT = sin(theta)
                    val cosT = cos(theta)
                    val lift = 1.6f - y0 - viewerHeight
                    val shiftZ = restDistance - distance

                    val screenY = y0 * cosT + distance * sinT + lift
                    val screenZ = y0 * sinT - distance * cosT
                    val roomY = -shiftZ * sinT + lift
                    val roomZ = shiftZ * cosT

                    val planeInWorldY = y0 * cosT - z0 * sinT + roomY
                    val planeInWorldZ = y0 * sinT + z0 * cosT + roomZ

                    assertEquals(screenY, planeInWorldY, 1e-4f)
                    assertEquals(screenZ, planeInWorldZ, 1e-4f)
                }
            }
        }
    }

    @Test
    fun composesRotatedAndScaledIntermediateAncestors() {
        val parent = NodeLocalTransform(
            tx = 1f,
            ty = 2f,
            tz = 3f,
            qx = 0f,
            qy = 0f,
            qz = 0f,
            qw = 1f,
            sx = 2f,
            sy = 2f,
            sz = 2f
        )
        val child = NodeLocalTransform(tx = 0f, ty = 1.5f, tz = -4f)
        val (x, y, z) = composePointInRoot(listOf(child, parent))

        assertEquals(1f, x, 1e-4f)
        assertEquals(5f, y, 1e-4f)
        assertEquals(-5f, z, 1e-4f)
    }

    @Test
    fun scalesGlowParametersOpticallyAcrossAspectRatios() {
        val w0 = 4.0f * (16f / 9f)
        val h0 = 4.0f
        val baseline = QuietRoomGlowBaseline(
            authoredScreenHalfWidthMeters = w0,
            authoredScreenHalfHeightMeters = h0,
            screenHalfWidth = 7.0f,
            spillTopHalfWidth = 7.5f,
            attenuationDistance = 13.0f,
            roomHalfWidth = 15.0f
        )

        val g16x9 = solveQuietRoomGlowParameters(baseline, w0, h0)
        assertEquals(7.0f, g16x9.screenHalfWidth, 1e-4f)
        assertEquals(7.5f, g16x9.spillTopHalfWidth, 1e-4f)
        assertEquals(13.0f, g16x9.attenuationDistance, 1e-4f)
        assertEquals(15.0f, g16x9.roomHalfWidth, 1e-4f)

        val w21x9 = h0 * (21f / 9f)
        val g21x9 = solveQuietRoomGlowParameters(baseline, w21x9, h0)
        assertEquals(w0 / 7.5f, w21x9 / g21x9.spillTopHalfWidth, 1e-4f)
        assertEquals(w0 / 7.0f, w21x9 / g21x9.screenHalfWidth, 1e-4f)
        assertEquals(14.21875f, g21x9.attenuationDistance, 1e-3f)
        assertEquals(15.0f + (w21x9 - w0), g21x9.roomHalfWidth, 1e-4f)

        val w9x16 = h0 * (9f / 16f)
        val g9x16 = solveQuietRoomGlowParameters(baseline, w9x16, h0)
        assertEquals(w0 / 7.5f, w9x16 / g9x16.spillTopHalfWidth, 1e-4f)
        assertEquals(w0 / 7.0f, w9x16 / g9x16.screenHalfWidth, 1e-4f)
        assertEquals(7.3125f, g9x16.attenuationDistance, 1e-3f)
        assertEquals(15.0f, g9x16.roomHalfWidth, 1e-4f)
    }
}
