package com.xiongzhipeng.enchron.scene.tidal

import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeTidalMaterialHandle(
    initialFloats: Map<String, Float> = emptyMap(),
    extraParameterNames: Set<String> = emptySet()
) : TidalMaterialHandle {
    private val names: Set<String> = initialFloats.keys + extraParameterNames
    val floatValues = LinkedHashMap<String, Float>(initialFloats)
    val vector3Values = LinkedHashMap<String, Vector3>()
    var floatWriteCount: Int = 0
    var vector3WriteCount: Int = 0

    override fun parameterNames(): Set<String> = names

    override fun readFloat(name: String): Float? = floatValues[name]

    override fun writeFloat(name: String, value: Float) {
        floatValues[name] = value
        floatWriteCount += 1
    }

    override fun writeVector3(name: String, value: Vector3) {
        vector3Values[name] = value
        vector3WriteCount += 1
    }
}

private class FakeTidalTransformHandle : TidalTransformHandle {
    var currentQuaternion: Quat? = null
    var writeCount: Int = 0

    override fun setQuaternion(rotation: Quat) {
        currentQuaternion = rotation
        writeCount += 1
    }
}

class TidalEnvironmentRuntimeTest {

    @Test
    fun filterDynamicSurfacesMatchesUpstreamParityAndExcludesStaticMeshes() {
        val staticRock = TidalSurface(
            entity = null,
            index = 0,
            materialHandle = FakeTidalMaterialHandle(
                initialFloats = mapOf("Roughness" to 0.8f, "Metallic" to 0.0f),
                extraParameterNames = setOf("BaseColorTexture")
            )
        )
        val nonDimmableHighlightNameOnly = TidalSurface(
            entity = null,
            index = 0,
            materialHandle = FakeTidalMaterialHandle(
                initialFloats = mapOf("SkyReflectionGain" to 0.5f)
            )
        )
        val poolWater = TidalSurface(
            entity = null,
            index = 0,
            materialHandle = FakeTidalMaterialHandle(
                initialFloats = mapOf(
                    TidalSurface.DARK_MIX to 0f,
                    TidalSurface.SKY_W to 1f,
                    TidalSurface.SCREEN_REFLECTION_GAIN to 0.85f
                ),
                extraParameterNames = setOf(
                    TidalSurface.SKY_AXIS,
                    TidalSurface.SCENE_FRAME_ORIGIN,
                    TidalSurface.SCREEN_CENTER
                )
            )
        )
        val glass = TidalSurface(
            entity = null,
            index = 0,
            materialHandle = FakeTidalMaterialHandle(
                initialFloats = mapOf(
                    "GlassOpacity" to 0.25f,
                    "LampSpecularGain" to 1.2f,
                    "EdgeHighlightGain" to 0.8f
                ),
                extraParameterNames = setOf(TidalSurface.SKY_AXIS)
            )
        )
        val spillWall = TidalSurface(
            entity = null,
            index = 0,
            materialHandle = FakeTidalMaterialHandle(
                initialFloats = mapOf(TidalSurface.LIGHT_SPILL_GAMMA to 1.0f)
            )
        )

        assertFalse(staticRock.hasDynamicUniforms)
        assertFalse(nonDimmableHighlightNameOnly.hasDynamicUniforms)
        assertTrue(poolWater.hasDynamicUniforms)
        assertTrue(glass.hasDynamicUniforms)
        assertTrue(spillWall.hasDynamicUniforms)

        val filtered = TidalEnvironmentRuntime.filterDynamicSurfaces(
            listOf(staticRock, nonDimmableHighlightNameOnly, poolWater, glass, spillWall)
        )
        assertEquals(listOf(poolWater, glass, spillWall), filtered)
    }

    @Test
    fun runtimeHotpathMutatesCachedHandlesDirectlyAndSkipsUnchangedUniforms() {
        var nowNanos = 1_000_000_000L
        val clock = DebrisClock(clockNanos = { nowNanos })
        val skyTransform = FakeTidalTransformHandle()
        val waterHandle = FakeTidalMaterialHandle(
            initialFloats = mapOf(
                TidalSurface.DARK_MIX to 0.5f,
                TidalSurface.SKY_W to 1f,
                TidalSurface.SCREEN_REFLECTION_GAIN to 0.8f,
                TidalSurface.LIGHT_SPILL_GAMMA to 1.0f
            ),
            extraParameterNames = setOf(
                TidalSurface.SKY_AXIS,
                TidalSurface.SCENE_FRAME_ORIGIN,
                TidalSurface.SCENE_FRAME_X,
                TidalSurface.SCENE_FRAME_Y,
                TidalSurface.SCENE_FRAME_Z,
                TidalSurface.SCREEN_CENTER,
                TidalSurface.SCREEN_FORWARD,
                TidalSurface.SCREEN_HALF_WIDTH,
                TidalSurface.SCREEN_HALF_HEIGHT
            )
        )
        val darkOnlyHandle = FakeTidalMaterialHandle(
            initialFloats = mapOf(
                TidalSurface.DARK_MIX to 0.5f,
                "GlassOpacity" to 0.3f,
                "LampSpecularGain" to 2.0f
            )
        )
        val staticHandle = FakeTidalMaterialHandle(
            initialFloats = mapOf("Roughness" to 0.9f)
        )

        val filteredSurfaces = TidalEnvironmentRuntime.filterDynamicSurfaces(
            listOf(
                TidalSurface(null, 0, waterHandle),
                TidalSurface(null, 1, darkOnlyHandle),
                TidalSurface(null, 2, staticHandle)
            )
        )
        assertEquals(2, filteredSurfaces.size)

        var debrisRotations = 0
        val orbit = DebrisOrbit.makeForSlots(
            members = emptyList(),
            slots = listOf(
                DebrisRootSlot(
                    group = DebrisGroup.NEAR,
                    classIndex = 0,
                    entity = null,
                    rotationSink = { debrisRotations += 1 }
                )
            )
        )

        val runtime = TidalEnvironmentRuntime(
            rootEntity = null,
            skyTransform = skyTransform,
            skyBaseOrientation = Quat(0f, 0f, 0f, 1f),
            skyBaseReflection = TidalEnvironmentRuntime.REFLECTION_FOLD,
            surfaces = filteredSurfaces,
            orbit = orbit,
            clock = clock
        )

        assertEquals(0, staticHandle.floatWriteCount)
        assertEquals(0, staticHandle.vector3WriteCount)
        assertEquals(1, skyTransform.writeCount)
        assertEquals(0f, waterHandle.floatValues.getValue(TidalSurface.DARK_MIX), 1e-6f)
        assertEquals(2.0f, darkOnlyHandle.floatValues.getValue("LampSpecularGain"), 1e-6f)

        val darkWritesAfterInit = darkOnlyHandle.floatWriteCount
        val waterFloatWritesAfterInit = waterHandle.floatWriteCount
        val waterVecWritesAfterInit = waterHandle.vector3WriteCount
        val skyWritesAfterInit = skyTransform.writeCount

        runtime.advance(0.0)
        assertEquals(skyWritesAfterInit, skyTransform.writeCount)
        assertEquals(darkWritesAfterInit, darkOnlyHandle.floatWriteCount)
        assertEquals(waterFloatWritesAfterInit, waterHandle.floatWriteCount)
        assertEquals(waterVecWritesAfterInit, waterHandle.vector3WriteCount)

        for (frame in 0 until 90) {
            nowNanos += 11_111_111L
            runtime.advance(1.0 / 90.0)
        }
        assertEquals(darkWritesAfterInit, darkOnlyHandle.floatWriteCount)
        assertEquals(0, staticHandle.floatWriteCount)
        assertTrue(skyTransform.writeCount > skyWritesAfterInit)
        assertTrue(waterHandle.vector3WriteCount > waterVecWritesAfterInit)
        assertTrue(debrisRotations in 9..10)

        runtime.requestAppearance(EnvironmentAppearance.DARK)
        for (frame in 0 until 120) {
            runtime.advance(1.0 / 60.0)
        }
        assertEquals(1f, waterHandle.floatValues.getValue(TidalSurface.DARK_MIX), 1e-5f)
        assertEquals(1f, darkOnlyHandle.floatValues.getValue(TidalSurface.DARK_MIX), 1e-5f)
        assertEquals(2.0f * TidalSurface.DARK_HIGHLIGHT_FLOOR, darkOnlyHandle.floatValues.getValue("LampSpecularGain"), 1e-5f)

        val center = Vector3(0f, 2.2f, -12f)
        val forward = Vector3(0f, 0f, 1f)
        val rootPos = Vector3(0f, 1.5f, 0f)
        val rootRot = Quat(0f, 0f, 0f, 1f)
        runtime.updateScreen(
            center = center,
            forward = forward,
            halfWidth = 4.0f,
            halfHeight = 2.25f,
            hasScreen = true,
            rootWorldPosition = rootPos,
            rootWorldRotation = rootRot,
            lightSpillGamma = 0.85f
        )
        assertEquals(0.8f, waterHandle.floatValues.getValue(TidalSurface.SCREEN_REFLECTION_GAIN), 1e-6f)
        assertEquals(0.85f, waterHandle.floatValues.getValue(TidalSurface.LIGHT_SPILL_GAMMA), 1e-6f)
        assertNotNull(waterHandle.vector3Values[TidalSurface.SCREEN_CENTER])

        val screenFloatWrites = waterHandle.floatWriteCount
        val screenVecWrites = waterHandle.vector3WriteCount
        runtime.updateScreen(
            center = center,
            forward = forward,
            halfWidth = 4.0f,
            halfHeight = 2.25f,
            hasScreen = true,
            rootWorldPosition = rootPos,
            rootWorldRotation = rootRot,
            lightSpillGamma = 0.85f
        )
        assertEquals(screenFloatWrites, waterHandle.floatWriteCount)
        assertEquals(screenVecWrites, waterHandle.vector3WriteCount)

        runtime.prepareForReuse()
        assertEquals(1f, waterHandle.floatValues.getValue(TidalSurface.DARK_MIX), 1e-6f)
        assertEquals(0f, waterHandle.floatValues.getValue(TidalSurface.SCREEN_REFLECTION_GAIN), 1e-6f)
        assertEquals(1.0f, waterHandle.floatValues.getValue(TidalSurface.LIGHT_SPILL_GAMMA), 1e-6f)

        runtime.requestAppearance(EnvironmentAppearance.LIGHT)
        assertEquals(0f, waterHandle.floatValues.getValue(TidalSurface.DARK_MIX), 1e-6f)
        assertEquals(2.0f, darkOnlyHandle.floatValues.getValue("LampSpecularGain"), 1e-6f)
    }
}
