package com.xiongzhipeng.enchron.scene.tidal

import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class TidalMotionTimelineTest {

    private fun timeline(): TidalMotionTimeline = TidalMotionTimeline()

    @Test
    fun firstAppearanceSwitchIsInstantWhilePrepared() {
        val timeline = timeline()
        assertEquals(0.0, timeline.sample().darkMix.toDouble(), 1e-6)

        timeline.request(EnvironmentAppearance.DARK)
        assertEquals(1.0, timeline.sample().darkMix.toDouble(), 1e-6)
        assertTrue(timeline.isPrepared)
        assertFalse(timeline.isTransitioning)
        assertEquals(0.0, timeline.sample().skyYaw.toDouble(), 1e-6)

        timeline.request(EnvironmentAppearance.LIGHT)
        assertEquals(0.0, timeline.sample().darkMix.toDouble(), 1e-6)
        assertEquals(0.0, timeline.sample().skyYaw.toDouble(), 1e-6)
    }

    @Test
    fun halfWayThroughTransitionIsHalfDarkAndQuarterTurn() {
        val timeline = timeline()
        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.DARK)
        timeline.advance(0.6)

        val sample = timeline.sample()
        assertEquals(0.5, sample.darkMix.toDouble(), 1e-4)
        assertEquals(PI / 2, sample.skyYaw.toDouble(), 2e-3)
        assertTrue(timeline.isTransitioning)
    }

    @Test
    fun transitionSettlesAtFullDarkAndHalfTurnAfterOnePointTwoSeconds() {
        val timeline = timeline()
        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.DARK)
        timeline.advance(TidalMotionTimeline.TRANSITION_DURATION)

        val sample = timeline.sample()
        assertEquals(1.0, sample.darkMix.toDouble(), 1e-4)
        assertEquals(PI, sample.skyYaw.toDouble(), 2e-3)
        assertFalse(timeline.isTransitioning)
        assertEquals(EnvironmentAppearance.DARK, timeline.target)
        assertEquals(0.0, timeline.velocity, 1e-6)
    }

    @Test
    fun reversalMidTransitionKeepsDisplayedValueAndVelocity() {
        val timeline = timeline()
        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.DARK)
        timeline.advance(0.6)

        val mixBefore = timeline.mix
        val turnBefore = timeline.turn
        val velocityBefore = timeline.velocity
        assertEquals(0.5, mixBefore, 1e-4)
        assertEquals(PI / 2, turnBefore, 1e-6)
        assertEquals(1.5 * PI / TidalMotionTimeline.TRANSITION_DURATION, velocityBefore, 1e-6)

        timeline.request(EnvironmentAppearance.LIGHT)
        assertEquals(mixBefore, timeline.mix, 1e-9)
        assertEquals(turnBefore, timeline.turn, 1e-9)
        assertEquals(velocityBefore, timeline.velocity, 1e-9)

        timeline.advance(1e-4)
        assertTrue(timeline.turn > turnBefore)
        assertTrue(timeline.mix < mixBefore)

        timeline.advance(TidalMotionTimeline.TRANSITION_DURATION)
        assertEquals(0.0, timeline.sample().darkMix.toDouble(), 1e-4)
        assertEquals(turnBefore + PI, timeline.turn, 1e-4)
    }

    @Test
    fun skyRotatesOneRevolutionPerSevenThousandTwoHundredSeconds() {
        fun yawAfter(seconds: Double): Double {
            val timeline = timeline()
            timeline.advance(seconds)
            return timeline.sample().skyYaw.toDouble()
        }

        assertEquals(PI / 2, yawAfter(1800.0), 1e-4)
        assertEquals(PI, yawAfter(3600.0), 1e-4)
        assertEquals(0.0, yawAfter(7200.0), 1e-4)
        assertEquals(PI / 2, yawAfter(1800.0 + 7200.0), 1e-4)
    }

    @Test
    fun prepareForReuseFoldsTurnIntoOffsetAndNeverReplaysDissolve() {
        val timeline = timeline()
        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.DARK)
        timeline.advance(0.6)
        val turnBefore = timeline.turn
        assertEquals(PI / 2, turnBefore, 1e-6)

        timeline.prepareForReuse()

        assertTrue(timeline.isPrepared)
        assertFalse(timeline.isTransitioning)
        assertEquals(EnvironmentAppearance.DARK, timeline.target)
        assertEquals(PI, timeline.turn, 1e-6)
        assertEquals(1.0, timeline.sample().darkMix.toDouble(), 1e-6)

        timeline.request(EnvironmentAppearance.LIGHT)
        assertTrue(timeline.isPrepared)
        assertEquals(0.0, timeline.sample().darkMix.toDouble(), 1e-6)
        val before = timeline.turn
        timeline.advance(0.01)
        assertEquals(before, timeline.turn, 0.01)
    }

    @Test
    fun requestForCurrentAppearanceIsNoOp() {
        val timeline = timeline()
        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.LIGHT)
        assertFalse(timeline.isTransitioning)
    }

    @Test
    fun tidalMotionTimelineDissolveReverseAndSkyYaw() {
        val timeline = timeline()
        assertEquals(0.0, timeline.sample().darkMix.toDouble(), 1e-6)
        timeline.request(EnvironmentAppearance.DARK)
        assertEquals(1.0, timeline.sample().darkMix.toDouble(), 1e-6)
        assertTrue(timeline.isPrepared)
        assertFalse(timeline.isTransitioning)

        timeline.advance(0.1)
        timeline.request(EnvironmentAppearance.LIGHT)
        timeline.advance(0.6)
        assertEquals(0.5, timeline.mix, 1e-4)
        assertEquals(PI / 2, timeline.turn, 1e-4)
        assertTrue(timeline.isTransitioning)

        val turnAtReverse = timeline.turn
        val velocityAtReverse = timeline.velocity
        timeline.request(EnvironmentAppearance.DARK)
        assertEquals(turnAtReverse, timeline.turn, 1e-9)
        assertEquals(velocityAtReverse, timeline.velocity, 1e-9)

        timeline.advance(TidalMotionTimeline.TRANSITION_DURATION)
        assertEquals(1.0, timeline.sample().darkMix.toDouble(), 1e-4)
        assertEquals(turnAtReverse + PI, timeline.turn, 1e-4)
        assertFalse(timeline.isTransitioning)

        val skyTimeline = timeline()
        skyTimeline.advance(3600.0)
        assertEquals(PI, skyTimeline.sample().skyYaw.toDouble(), 1e-4)
        skyTimeline.advance(3600.0)
        assertEquals(0.0, skyTimeline.sample().skyYaw.toDouble(), 1e-4)

        timeline.prepareForReuse()
        assertTrue(timeline.isPrepared)
        assertFalse(timeline.isTransitioning)
    }
}
