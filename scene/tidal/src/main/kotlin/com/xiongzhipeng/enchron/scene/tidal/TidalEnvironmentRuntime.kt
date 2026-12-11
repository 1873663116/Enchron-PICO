package com.xiongzhipeng.enchron.scene.tidal

import android.os.Trace
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import kotlin.math.PI

private val TIDAL_RUNTIME_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

internal class TidalSurface(
    val entity: Entity,
    val index: Int,
    material: ShaderGraphMaterial
) {
    val parameterNames: Set<String> = runCatching { material.getParameterNames().toSet() }.getOrDefault(emptySet())
    val hasSky: Boolean = parameterNames.contains(SKY_AXIS) || parameterNames.contains(SKY_W)
    val hasDarkMix: Boolean = parameterNames.contains(DARK_MIX)
    val hasSceneFrame: Boolean = parameterNames.contains(SCENE_FRAME_ORIGIN)
    val hasScreen: Boolean = parameterNames.contains(SCREEN_CENTER)
    val hasLightSpillGamma: Boolean = parameterNames.contains(LIGHT_SPILL_GAMMA)

    val highlights: Map<String, Float>

    val reflectionGain: Float?

    init {
        val dimmable = parameterNames.contains("GlassOpacity") || parameterNames.contains("HighlightStrength")
        val names = if (dimmable) {
            HIGHLIGHT_PARAMETERS.filter { parameterNames.contains(it) }
        } else {
            emptyList()
        }
        val collected = mutableMapOf<String, Float>()
        for (name in names) {
            val value = runCatching {
                material.getParameter(name, Float::class.javaObjectType)
            }.getOrNull()
            if (value != null) collected[name] = value
        }
        highlights = collected
        reflectionGain = if (parameterNames.contains(SCREEN_REFLECTION_GAIN)) {
            runCatching {
                material.getParameter(SCREEN_REFLECTION_GAIN, Float::class.javaObjectType)
            }.getOrNull()
        } else {
            null
        }
    }

    fun read(material: ShaderGraphMaterial) {
    }

    companion object {
        const val DARK_MIX = "DarkMix"
        const val SKY_AXIS = "SkyOrientationAxis"
        const val SKY_W = "SkyOrientationW"
        const val SCENE_FRAME_ORIGIN = "SceneFrameOrigin"
        const val SCENE_FRAME_X = "SceneFrameX"
        const val SCENE_FRAME_Y = "SceneFrameY"
        const val SCENE_FRAME_Z = "SceneFrameZ"
        const val SCREEN_CENTER = "ScreenCenter"
        const val SCREEN_FORWARD = "ScreenForward"
        const val SCREEN_HALF_WIDTH = "ScreenHalfWidth"
        const val SCREEN_HALF_HEIGHT = "ScreenHalfHeight"
        const val SCREEN_REFLECTION_GAIN = "ScreenReflectionGain"
        const val LIGHT_SPILL_GAMMA = "LightSpillGamma"
        const val REFLECTION_MODE = "ReflectionMode"
        val HIGHLIGHT_PARAMETERS = listOf(
            "LampSpecularGain",
            "EdgeHighlightGain",
            "SkyReflectionGain",
            "HighlightStrength",
            "EnvironmentReflectionGain"
        )
        const val DARK_HIGHLIGHT_FLOOR = 0.15f
    }
}

class TidalEnvironmentRuntime internal constructor(
    private val rootEntity: Entity,
    private val skyEntity: Entity,
    private val skyBaseOrientation: Quat,
    private val skyBaseReflection: Quat,
    private val surfaces: List<TidalSurface>,
    private val orbit: DebrisOrbit,
    private val clock: DebrisClock = DebrisClock()
) {
    private val timeline = TidalMotionTimeline()
    private var lastMix: Float? = null

    val debrisMemberCount: Int
        get() = orbit.members.size

    val debrisClassRootCount: Int
        get() = orbit.classRootCount

    var timeScale: Double
        get() = clock.timeScale
        set(value) {
            clock.timeScale = value
        }

    init {
        write(timeline.sample(), forceDarkMix = true)
    }

    fun requestAppearance(appearance: EnvironmentAppearance) {
        timeline.request(appearance)
        write(timeline.sample(), forceDarkMix = timeline.mix == 1.0 || timeline.mix == 0.0)
    }

    fun applyAppearance(isDark: Boolean) {
        requestAppearance(if (isDark) EnvironmentAppearance.DARK else EnvironmentAppearance.LIGHT)
    }

    fun advance(deltaSeconds: Double) {
        if (deltaSeconds.isNaN() || deltaSeconds.isInfinite()) return
        if (TIDAL_RUNTIME_TRACE_AVAILABLE) {
            Trace.beginSection("enchron.tidal.updateFrame")
        }
        try {
            timeline.advance(deltaSeconds)
            write(timeline.sample(), forceDarkMix = false)
            clock.tick()?.let { orbit.write(it) }
        } finally {
            if (TIDAL_RUNTIME_TRACE_AVAILABLE) {
                Trace.endSection()
            }
        }
    }

    fun prepareForReuse() {
        updateScreen(null, hasScreen = false)
        timeline.prepareForReuse()
        lastMix = null
        write(timeline.sample(), forceDarkMix = true)
    }

    private fun write(sample: TidalMotionTimeline.Sample, forceDarkMix: Boolean) {
        val sky = Quat(Vector3(0f, 1f, 0f), sample.skyYaw).times(skyBaseOrientation)
        val skyReflection = sky.times(skyBaseReflection)
        runCatching {
            val transform = skyEntity.components.get(TransformComponent::class.java)
                ?: TransformComponent().also { skyEntity.components.set(it) }
            transform.setQuaternion(sky)
        }
        val changed = lastMix == null || lastMix != sample.darkMix
        val mix = sample.darkMix
        for (surface in surfaces) {
            if (!surface.hasSky && !changed) continue
            if (!forceDarkMix && !changed && !surface.hasSky) continue
            modify(surface) { material ->
                if (changed && surface.hasDarkMix) {
                    material.setParameter(TidalSurface.DARK_MIX, mix)
                }
                if (changed) {
                    val gain = 1f - mix + TidalSurface.DARK_HIGHLIGHT_FLOOR * mix
                    for ((name, authored) in surface.highlights) {
                        material.setParameter(name, authored * gain)
                    }
                }
                if (surface.hasSky) {
                    material.setParameter(TidalSurface.SKY_AXIS, Vector3(skyReflection.x, skyReflection.y, skyReflection.z))
                    material.setParameter(TidalSurface.SKY_W, skyReflection.w)
                }
            }
        }
        lastMix = mix
    }

    fun updateScreen(
        center: Vector3?,
        forward: Vector3? = null,
        halfWidth: Float = 0f,
        halfHeight: Float = 0f,
        hasScreen: Boolean,
        rootWorldPosition: Vector3? = null,
        rootWorldRotation: Quat? = null,
        lightSpillGamma: Float = 1.0f
    ) {
        val position = rootWorldPosition ?: readWorldPosition()
        val rotation = rootWorldRotation ?: readWorldRotation()
        val right = rotation.rotateVector(Vector3(1f, 0f, 0f))
        val up = rotation.rotateVector(Vector3(0f, 1f, 0f))
        val back = rotation.rotateVector(Vector3(0f, 0f, 1f))
        val localCenter = center?.let { toRootLocal(it, position, rotation) }
        val localForward = forward?.let { rotateInverse(it, rotation) }
        for (surface in surfaces) {
            if (!surface.hasSceneFrame && surface.reflectionGain == null && !surface.hasLightSpillGamma) {
                continue
            }
            modify(surface) { material ->
                if (surface.hasSceneFrame) {
                    material.setParameter(TidalSurface.SCENE_FRAME_ORIGIN, position)
                    material.setParameter(TidalSurface.SCENE_FRAME_X, right)
                    material.setParameter(TidalSurface.SCENE_FRAME_Y, up)
                    material.setParameter(TidalSurface.SCENE_FRAME_Z, back)
                }
                if (surface.hasLightSpillGamma) {
                    material.setParameter(TidalSurface.LIGHT_SPILL_GAMMA, if (hasScreen) lightSpillGamma else 1.0f)
                }
                val gain = surface.reflectionGain ?: return@modify
                material.setParameter(TidalSurface.SCREEN_REFLECTION_GAIN, if (hasScreen) gain else 0f)
                if (surface.hasScreen) {
                    if (hasScreen && localCenter != null) {
                        material.setParameter(TidalSurface.SCREEN_CENTER, localCenter)
                        material.setParameter(TidalSurface.SCREEN_HALF_WIDTH, halfWidth)
                        material.setParameter(TidalSurface.SCREEN_HALF_HEIGHT, halfHeight)
                        if (localForward != null) {
                            material.setParameter(TidalSurface.SCREEN_FORWARD, localForward)
                        }
                    } else {
                        material.setParameter(TidalSurface.SCREEN_HALF_WIDTH, 0f)
                        material.setParameter(TidalSurface.SCREEN_HALF_HEIGHT, 0f)
                    }
                }
            }
        }
    }

    private fun toRootLocal(world: Vector3, origin: Vector3, rotation: Quat): Vector3 {
        val delta = world.minus(origin)
        return rotateInverse(delta, rotation)
    }

    private fun rotateInverse(value: Vector3, rotation: Quat): Vector3 =
        runCatching { rotation.conjugate().rotateVector(value) }.getOrDefault(value)

    private fun readWorldPosition(): Vector3 =
        runCatching {
            rootEntity.convertPositionTo(Vector3(0f, 0f, 0f), null)
        }.getOrNull() ?: TransformComponent().let { tc ->
            rootEntity.components.get(TransformComponent::class.java)?.position ?: Vector3(0f, 0f, 0f)
        }

    private fun readWorldRotation(): Quat =
        runCatching {
            rootEntity.convertRotationTo(Quat(0f, 0f, 0f, 1f), null)
        }.getOrNull() ?: rootEntity.components.get(TransformComponent::class.java)?.quaternion
            ?: Quat(0f, 0f, 0f, 1f)

    private fun modify(surface: TidalSurface, edit: (ShaderGraphMaterial) -> Unit) {
        runCatching {
            val model = surface.entity.components.get(ModelComponent::class.java) ?: return
            val materials = model.materials
            if (surface.index >= materials.size) return
            val material = materials[surface.index] as? ShaderGraphMaterial ?: return
            edit(material)
            materials.set(surface.index, material)
            surface.entity.components.set(model)
        }
    }

    companion object {
        private const val SKY_ENTITY = "skybox_cube_v3"
        private const val SKY_ENTITY_FALLBACK = "SkyDome"
        private const val SKY_FOLD_ENTITY = "skybox_cube_v3"

        val REFLECTION_FOLD: Quat = Quat(Vector3(0f, 0f, 1f), PI.toFloat()).conjugate()

        fun make(
            root: Entity,
            clock: DebrisClock = DebrisClock()
        ): TidalEnvironmentRuntime? {
            val skyEntity = root.findEntity(SKY_ENTITY) ?: root.findEntity(SKY_ENTITY_FALLBACK) ?: return null
            val skyBase = skyEntity.components.get(TransformComponent::class.java)?.quaternion ?: Quat(0f, 0f, 0f, 1f)
            val skyReflectionBase = if (runCatching { skyEntity.getName() }.getOrNull() == SKY_FOLD_ENTITY) {
                skyBase.times(REFLECTION_FOLD)
            } else {
                skyBase
            }
            val surfaces = mutableListOf<TidalSurface>()
            val seen = mutableSetOf<ShaderGraphMaterial>()
            fun visit(entity: Entity) {
                val model = entity.components.get(ModelComponent::class.java)
                if (model != null) {
                    val materials = runCatching { model.materials }.getOrNull()
                    if (materials != null) {
                        for (index in 0 until materials.size) {
                            val material = runCatching { materials[index] as? ShaderGraphMaterial }.getOrNull()
                            if (material == null) continue
                            if (!seen.add(material)) continue
                            surfaces.add(TidalSurface(entity, index, material))
                        }
                    }
                }
                for (child in runCatching { entity.getChildren() }.getOrNull().orEmpty()) {
                    visit(child)
                }
            }
            visit(root)
            val orbit = DebrisOrbit.make(DebrisOrbit.collectGroups(root))
            return TidalEnvironmentRuntime(
                rootEntity = root,
                skyEntity = skyEntity,
                skyBaseOrientation = skyBase,
                skyBaseReflection = skyReflectionBase,
                surfaces = surfaces,
                orbit = orbit,
                clock = clock
            )
        }
    }
}
