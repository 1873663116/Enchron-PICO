package com.xiongzhipeng.enchron.scene.tidal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class DebrisOrbitTest {

    @Test
    fun fnv1aHashMatchesReferenceVectors() {
        assertEquals(0x811C9DC5u, DebrisClass.hash(""))
        assertEquals(0xE40C292Cu, DebrisClass.hash("a"))
        assertEquals(0xBF9CF968u, DebrisClass.hash("foobar"))
        assertEquals(DebrisClass.hash("SM_Debris_Rock_01"), DebrisClass.hash("SM_Debris_Rock_01"))
        assertTrue(DebrisClass.hash("SM_Debris_Rock_01") != DebrisClass.hash("SM_Debris_Rock_02"))
    }

    @Test
    fun classAssignmentIsSortedByHashThenNameAndBalancedAcrossEightClasses() {
        val names = (0 until 301).map { "SM_Debris_Rock_%03d".format(it) }
        val indices = DebrisClass.indices(names)

        assertEquals(names.size, indices.size)
        assertTrue(indices.all { it in 0 until DebrisOrbit.CLASS_COUNT })

        val counts = IntArray(DebrisOrbit.CLASS_COUNT)
        indices.forEach { counts[it]++ }
        val min = counts.min()
        val max = counts.max()
        assertTrue("class counts $counts", max - min <= 1)
        assertEquals(301, counts.sum())

        val ordered = names.indices.sortedWith { left, right ->
            val hashOrder = DebrisClass.hash(names[left]).compareTo(DebrisClass.hash(names[right]))
            if (hashOrder != 0) hashOrder else names[left].compareTo(names[right])
        }
        ordered.forEachIndexed { rank, index ->
            assertEquals(rank % DebrisOrbit.CLASS_COUNT, indices[index])
        }
    }

    @Test
    fun classMultipliersSpanExactlyNinetyFiveToHundredAndFivePercent() {
        assertEquals(0.95, DebrisGroup.NEAR.multiplier(0), 1e-12)
        assertEquals(1.05, DebrisGroup.NEAR.multiplier(7), 1e-12)
        assertEquals(1.0 - 0.05 / 7.0, DebrisGroup.MID.multiplier(3), 1e-12)
        assertEquals(1.0 + 0.05 / 7.0, DebrisGroup.MID.multiplier(4), 1e-12)
        assertEquals(1.0, (DebrisGroup.MID.multiplier(3) + DebrisGroup.MID.multiplier(4)) / 2.0, 1e-12)
        for (group in DebrisGroup.entries) {
            for (index in 0 until DebrisOrbit.CLASS_COUNT) {
                val multiplier = group.multiplier(index)
                assertTrue("$group[$index] = $multiplier", multiplier in 0.95..1.05)
            }
            val values = (0 until DebrisOrbit.CLASS_COUNT).map { group.multiplier(it) }
            assertEquals(values.sorted(), values)
        }
    }

    @Test
    fun groupsExposeTheAuthoredAxesAndBaseRates() {
        assertEquals(DebrisGroup.NEAR, DebrisGroup.fromRegionName("Debris_Near"))
        assertEquals(DebrisGroup.MID, DebrisGroup.fromRegionName("Debris_Mid"))
        assertEquals(DebrisGroup.FAR, DebrisGroup.fromRegionName("Debris_Far"))
        assertNull(DebrisGroup.fromRegionName("Debris_Top"))

        assertEquals(0.070, DebrisGroup.NEAR.baseRateDegreesPerSecond, 1e-12)
        assertEquals(0.045, DebrisGroup.MID.baseRateDegreesPerSecond, 1e-12)
        assertEquals(0.025, DebrisGroup.FAR.baseRateDegreesPerSecond, 1e-12)

        val near = DebrisGroup.NEAR.normalizedAxis
        assertEquals(0f, near.x, 0f)
        assertEquals(1f, near.y, 1e-6f)
        assertEquals(0f, near.z, 0f)

        val mid = DebrisGroup.MID.normalizedAxis
        assertEquals(0f, mid.x, 1e-6f)
        assertEquals(0.7071068f, mid.y, 1e-6f)
        assertEquals(0.7071068f, mid.z, 1e-6f)
        assertEquals(1f, kotlin.math.sqrt(mid.x * mid.x + mid.y * mid.y + mid.z * mid.z), 1e-5f)

        val far = DebrisGroup.FAR.normalizedAxis
        assertEquals(0f, far.x, 0f)
        assertEquals(0f, far.y, 0f)
        assertEquals(1f, far.z, 0f)
    }

    @Test
    fun membersAreOnlyDebrisMeshesWithoutCollisionProxies() {
        assertTrue(DebrisGroup.isMember("SM_Debris_Rock_01"))
        assertTrue(!DebrisGroup.isMember("SM_Debris_Rock_01_Mesh"))
        assertTrue(!DebrisGroup.isMember("SM_Debris"))
        assertTrue(!DebrisGroup.isMember("Rock_01"))
    }

    @Test
    fun rotationDegreesFollowRateTimesMultiplierModuloFullTurn() {
        val seconds = 1000.0
        val slow = DebrisGroup.NEAR.degreesAt(0, seconds)
        val fast = DebrisGroup.NEAR.degreesAt(7, seconds)
        assertEquals(0.95 * 0.070 * seconds % 360.0, slow, 1e-9)
        assertEquals(1.05 * 0.070 * seconds % 360.0, fast, 1e-9)
        assertTrue(slow < fast)

        val quaternion = DebrisGroup.FAR.quaternionAt(7, seconds)
        assertTrue(quaternion.isFinite())
        assertEquals(0f, quaternion.x, 1e-6f)
        assertEquals(0f, quaternion.y, 1e-6f)
        assertEquals(kotlin.math.sin((DebrisGroup.FAR.radiansAt(7, seconds) / 2f).toDouble()).toFloat(), quaternion.z, 1e-5f)
    }

    @Test
    fun clockThrottlesToHundredMillisecondIntervalsAndHonoursTimeScale() {
        var now = 1_000_000_000L
        val clock = DebrisClock(clockNanos = { now })
        assertNull(clock.tick())
        now += 50_000_000L
        assertNull(clock.tick())
        now += 49_999_999L
        assertNull(clock.tick())
        now += 1L
        assertEquals(0.1, clock.tick() ?: -1.0, 1e-9)
        assertNull(clock.tick())
        now += 100_000_000L
        assertEquals(0.2, clock.tick() ?: -1.0, 1e-9)

        val scaled = DebrisClock(clockNanos = { now }, timeScale = 3600.0)
        now += 200_000_000L
        assertEquals(0.2 * 3600.0, scaled.tick() ?: -1.0, 1e-6)
        now += 200_000_000L
        assertEquals(0.4 * 3600.0, scaled.tick() ?: -1.0, 1e-6)
    }

    @Test
    fun classRootNamesMatchTheSwiftEntityNaming() {
        assertEquals("TidalDebrisClass_near_0", DebrisOrbit.classRootName(DebrisGroup.NEAR, 0))
        assertEquals("TidalDebrisClass_mid_7", DebrisOrbit.classRootName(DebrisGroup.MID, 7))
        assertEquals("TidalDebrisClass_far_3", DebrisOrbit.classRootName(DebrisGroup.FAR, 3))
        assertEquals(8, DebrisOrbit.CLASS_COUNT)
        assertEquals(0.05, DebrisOrbit.SPREAD, 1e-12)
        assertNotNull(DebrisGroup.entries.firstOrNull { it == DebrisGroup.NEAR })
        assertEquals(PI, TidalMotionTimeline.PI_TURN, 1e-12)
    }

    @Test
    fun debrisGroupsClassificationOrbitsAndClockContracts() {
        assertEquals(0x811C9DC5u, DebrisClass.hash(""))
        assertEquals(0xE40C292Cu, DebrisClass.hash("a"))
        assertEquals(0xBF9CF968u, DebrisClass.hash("foobar"))
        assertEquals(0x20B706D7u, DebrisClass.hash("SM_Debris_HC8S7"))
        assertEquals(0x20B706D7u, DebrisClass.hash("SM_Debris_C7I6F"))

        val collisionIndices = DebrisClass.indices(listOf("SM_Debris_HC8S7", "SM_Debris_C7I6F", "SM_Debris_001"))
        assertEquals(listOf(1, 0, 2), collisionIndices)

        val groupCounts = listOf(85, 124, 92)
        groupCounts.forEach { count ->
            val names = (0 until count).map { "SM_Debris_Rock_%03d".format(it) }
            val indices = DebrisClass.indices(names)
            val buckets = IntArray(DebrisOrbit.CLASS_COUNT)
            indices.forEach { buckets[it]++ }
            assertEquals(count, buckets.sum())
            assertTrue(buckets.max() - buckets.min() <= 1)
        }

        assertEquals(0.95, DebrisGroup.NEAR.multiplier(0), 1e-12)
        assertEquals(1.05, DebrisGroup.NEAR.multiplier(7), 1e-12)
        assertEquals(0.070 * (1.0 + 0.05 / 7.0) * 100.0, DebrisGroup.NEAR.degreesAt(4, 100.0), 1e-9)
        assertEquals(7.05, DebrisGroup.NEAR.degreesAt(4, 100.0), 1e-9)

        assertTrue(DebrisGroup.isMember("SM_Debris_Rock_01"))
        assertTrue(!DebrisGroup.isMember("SM_Debris_Rock_01_Mesh"))
        assertEquals(DebrisGroup.NEAR, DebrisGroup.fromRegionName("Debris_Near"))
        assertEquals(DebrisGroup.MID, DebrisGroup.fromRegionName("Debris_Mid"))
        assertEquals(DebrisGroup.FAR, DebrisGroup.fromRegionName("Debris_Far"))

        var now = 10_000_000_000L
        val clock = DebrisClock(clockNanos = { now })
        assertNull(clock.tick())
        now += 99_000_000L
        assertNull(clock.tick())
        now += 1_000_000L
        assertEquals(0.1, clock.tick() ?: -1.0, 1e-9)
    }

    @Test
    fun memberNormalizedAxisIsCachedAndOrbitWriteAppliesRotationsWithoutRedundantWrites() {
        for (group in DebrisGroup.entries) {
            val firstRead = group.normalizedAxis
            val secondRead = group.normalizedAxis
            assertTrue(firstRead === secondRead)
            val member = DebrisMember(entity = null, name = "SM_Debris_Test_01", group = group, classIndex = 3)
            assertTrue(member.normalizedAxis === group.normalizedAxis)
        }

        val recorded = LinkedHashMap<Pair<DebrisGroup, Int>, MutableList<com.pico.spatial.core.math.Quat>>()
        val slots = buildList {
            for (group in DebrisGroup.entries) {
                for (classIndex in 0 until DebrisOrbit.CLASS_COUNT) {
                    val key = group to classIndex
                    recorded[key] = mutableListOf()
                    add(
                        DebrisRootSlot(
                            group = group,
                            classIndex = classIndex,
                            entity = null,
                            rotationSink = { quat -> recorded.getValue(key).add(quat) }
                        )
                    )
                }
            }
        }
        val orbit = DebrisOrbit.makeForSlots(emptyList(), slots)
        assertEquals(24, orbit.classRootCount)

        orbit.write(120.0)
        val expectedAt120 = orbit.quaternions(120.0)
        for (group in DebrisGroup.entries) {
            for (classIndex in 0 until DebrisOrbit.CLASS_COUNT) {
                val history = recorded.getValue(group to classIndex)
                assertEquals(1, history.size)
                assertEquals(expectedAt120.getValue(group)[classIndex], history.single())
            }
        }

        orbit.write(120.0)
        for (history in recorded.values) {
            assertEquals(1, history.size)
        }

        orbit.write(240.0)
        val expectedAt240 = orbit.quaternions(240.0)
        for (group in DebrisGroup.entries) {
            for (classIndex in 0 until DebrisOrbit.CLASS_COUNT) {
                val history = recorded.getValue(group to classIndex)
                assertEquals(2, history.size)
                assertEquals(expectedAt240.getValue(group)[classIndex], history.last())
            }
        }
    }
}
