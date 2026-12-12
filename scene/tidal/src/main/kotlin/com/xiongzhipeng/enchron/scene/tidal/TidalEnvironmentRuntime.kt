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
import kotlin.math.abs

internal interface TidalMaterialHandle {
    fun parameterNames(): Set<String>
    fun readFloat(name: String): Float?
    fun writeFloat(name: String, value: Float)
    fun writeVector3(name: String, value: Vector3)
}

internal class ShaderGraphMaterialHandle(
    val material: ShaderGraphMaterial
) : TidalMaterialHandle {
    override fun parameterNames(): Set<String> =
        runCatching { material.getParameterNames().toSet() }.getOrDefault(emptySet())

    override fun readFloat(name: String): Float? =
        runCatching { material.getParameter(name, Float::class.javaObjectType) }.getOrNull()

    override fun writeFloat(name: String, value: Float) {
        runCatching { material.setParameter(name, value) }
    }

    override fun writeVector3(name: String, value: Vector3) {
        runCatching { material.setParameter(name, value) }
    }
}

internal interface TidalTransformHandle {
    fun setQuaternion(rotation: Quat)
}

internal class EntityTransformHandle(
    private val entity: Entity,
    initialTransform: TransformComponent? = runCatching {
        entity.components.get(TransformComponent::class.java)
    }.getOrNull()
) : TidalTransformHandle {
    private var cachedTransform: TransformComponent? = initialTransform

    override fun setQuaternion(rotation: Quat) {
        val transform = cachedTransform
            ?: runCatching { entity.components.get(TransformComponent::class.java) }.getOrNull()?.also {
                cachedTransform = it
            }
            ?: runCatching {
                TransformComponent().also { created ->
                    entity.components.set(created)
                    cachedTransform = created
                }
            }.getOrNull()
        if (transform != null) {
            runCatching { transform.setQuaternion(rotation) }
        }
    }
}

internal class TidalSurface(
    val entity: Entity?,
    val index: Int,
    internal val materialHandle: TidalMaterialHandle
) {
    constructor(
        entity: Entity,
        index: Int,
        material: ShaderGraphMaterial
    ) : this(
        entity = entity,
        index = index,
        materialHandle = ShaderGraphMaterialHandle(material)
    )

    val material: ShaderGraphMaterial?
        get() = (materialHandle as? ShaderGraphMaterialHandle)?.material

    val parameterNames: Set<String> = materialHandle.parameterNames()
    private val hasSkyAxis: Boolean = parameterNames.contains(SKY_AXIS)
    private val hasSkyW: Boolean = parameterNames.contains(SKY_W)
    val hasSky: Boolean = hasSkyAxis || hasSkyW
    val hasDarkMix: Boolean = parameterNames.contains(DARK_MIX)
    val hasSceneFrame: Boolean = parameterNames.contains(SCENE_FRAME_ORIGIN)
    val hasScreen: Boolean = parameterNames.contains(SCREEN_CENTER)
    val hasLightSpillGamma: Boolean = parameterNames.contains(LIGHT_SPILL_GAMMA)

    val highlights: Map<String, Float>
    private val highlightNames: Array<String>
    private val highlightAuthored: FloatArray

    val reflectionGain: Float?
    val hasDynamicUniforms: Boolean

    private var lastDarkMix: Float = Float.NaN
    private var lastHighlightGain: Float = Float.NaN
    private var hasLastSky: Boolean = false
    private var lastSkyX: Float = Float.NaN
    private var lastSkyY: Float = Float.NaN
    private var lastSkyZ: Float = Float.NaN
    private var lastSkyW: Float = Float.NaN
    private var lastSceneOrigin: Vector3? = null
    private var lastSceneX: Vector3? = null
    private var lastSceneY: Vector3? = null
    private var lastSceneZ: Vector3? = null
    private var lastLightSpillGamma: Float = Float.NaN
    private var lastScreenReflectionGain: Float = Float.NaN
    private var lastScreenCenter: Vector3? = null
    private var lastScreenForward: Vector3? = null
    private var lastScreenHalfWidth: Float = Float.NaN
    private var lastScreenHalfHeight: Float = Float.NaN

    init {
        val dimmable = parameterNames.contains("GlassOpacity") || parameterNames.contains("HighlightStrength")
        val names = if (dimmable) {
            HIGHLIGHT_PARAMETERS.filter { parameterNames.contains(it) }
        } else {
            emptyList()
        }
        val collected = LinkedHashMap<String, Float>(names.size)
        for (name in names) {
            val value = materialHandle.readFloat(name)
            if (value != null) collected[name] = value
        }
        highlights = collected
        highlightNames = collected.keys.toTypedArray()
        highlightAuthored = FloatArray(highlightNames.size) { idx ->
            collected.getValue(highlightNames[idx])
        }
        reflectionGain = if (parameterNames.contains(SCREEN_REFLECTION_GAIN)) {
            materialHandle.readFloat(SCREEN_REFLECTION_GAIN)
        } else {
            null
        }
        hasDynamicUniforms =
            hasDarkMix ||
                hasSky ||
                hasSceneFrame ||
                reflectionGain != null ||
                hasLightSpillGamma ||
                highlights.isNotEmpty()
    }

    fun invalidateDarkMixCache() {
        lastDarkMix = Float.NaN
        lastHighlightGain = Float.NaN
    }

    fun writeDarkMixAndHighlights(mix: Float, highlightGain: Float) {
        if (hasDarkMix && lastDarkMix != mix) {
            materialHandle.writeFloat(DARK_MIX, mix)
            lastDarkMix = mix
        }
        if (highlightNames.isNotEmpty() && lastHighlightGain != highlightGain) {
            for (i in highlightNames.indices) {
                materialHandle.writeFloat(highlightNames[i], highlightAuthored[i] * highlightGain)
            }
            lastHighlightGain = highlightGain
        }
    }

    fun writeSkyOrientation(axis: Vector3, x: Float, y: Float, z: Float, w: Float) {
        if (!hasSky) return
        if (hasLastSky && lastSkyX == x && lastSkyY == y && lastSkyZ == z && lastSkyW == w) {
            return
        }
        if (hasSkyAxis) {
            materialHandle.writeVector3(SKY_AXIS, axis)
        }
        if (hasSkyW) {
            materialHandle.writeFloat(SKY_W, w)
        }
        hasLastSky = true
        lastSkyX = x
        lastSkyY = y
        lastSkyZ = z
        lastSkyW = w
    }

    fun writeSceneFrame(origin: Vector3, right: Vector3, up: Vector3, back: Vector3) {
        if (!hasSceneFrame) return
        if (lastSceneOrigin != origin) {
            materialHandle.writeVector3(SCENE_FRAME_ORIGIN, origin)
            lastSceneOrigin = origin
        }
        if (lastSceneX != right) {
            materialHandle.writeVector3(SCENE_FRAME_X, right)
            lastSceneX = right
        }
        if (lastSceneY != up) {
            materialHandle.writeVector3(SCENE_FRAME_Y, up)
            lastSceneY = up
        }
        if (lastSceneZ != back) {
            materialHandle.writeVector3(SCENE_FRAME_Z, back)
            lastSceneZ = back
        }
    }

    fun writeLightSpillGamma(gamma: Float) {
        if (!hasLightSpillGamma) return
        if (lastLightSpillGamma != gamma) {
            materialHandle.writeFloat(LIGHT_SPILL_GAMMA, gamma)
            lastLightSpillGamma = gamma
        }
    }

    fun writeScreenReflection(
        hasActiveScreen: Boolean,
        localCenter: Vector3?,
        localForward: Vector3?,
        halfWidth: Float,
        halfHeight: Float
    ) {
        val gain = reflectionGain ?: return
        val effectiveGain = if (hasActiveScreen) gain else 0f
        if (lastScreenReflectionGain != effectiveGain) {
            materialHandle.writeFloat(SCREEN_REFLECTION_GAIN, effectiveGain)
            lastScreenReflectionGain = effectiveGain
        }
        if (!hasScreen) return
        if (hasActiveScreen && localCenter != null) {
            if (lastScreenCenter != localCenter) {
                materialHandle.writeVector3(SCREEN_CENTER, localCenter)
                lastScreenCenter = localCenter
            }
            if (lastScreenHalfWidth != halfWidth) {
                materialHandle.writeFloat(SCREEN_HALF_WIDTH, halfWidth)
                lastScreenHalfWidth = halfWidth
            }
            if (lastScreenHalfHeight != halfHeight) {
                materialHandle.writeFloat(SCREEN_HALF_HEIGHT, halfHeight)
                lastScreenHalfHeight = halfHeight
            }
            if (localForward != null && lastScreenForward != localForward) {
                materialHandle.writeVector3(SCREEN_FORWARD, localForward)
                lastScreenForward = localForward
            }
        } else {
            if (lastScreenHalfWidth != 0f) {
                materialHandle.writeFloat(SCREEN_HALF_WIDTH, 0f)
                lastScreenHalfWidth = 0f
            }
            if (lastScreenHalfHeight != 0f) {
                materialHandle.writeFloat(SCREEN_HALF_HEIGHT, 0f)
                lastScreenHalfHeight = 0f
            }
        }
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
    private val rootEntity: Entity?,
    private val skyTransform: TidalTransformHandle,
    private val skyBaseOrientation: Quat,
    private val skyBaseReflection: Quat,
    internal val surfaces: List<TidalSurface>,
    private val orbit: DebrisOrbit,
    private val clock: DebrisClock = DebrisClock()
) {
    internal constructor(
        rootEntity: Entity,
        skyEntity: Entity,
        skyBaseOrientation: Quat,
        skyBaseReflection: Quat,
        surfaces: List<TidalSurface>,
        orbit: DebrisOrbit,
        clock: DebrisClock = DebrisClock()
    ) : this(
        rootEntity = rootEntity,
        skyTransform = EntityTransformHandle(skyEntity),
        skyBaseOrientation = skyBaseOrientation,
        skyBaseReflection = skyBaseReflection,
        surfaces = surfaces,
        orbit = orbit,
        clock = clock
    )

    private val frameSurfaces: List<TidalSurface> =
        surfaces.filter { it.hasSky || it.hasDarkMix || it.highlights.isNotEmpty() }
    private val skyOnlySurfaces: List<TidalSurface> =
        surfaces.filter { it.hasSky }
    private val screenSurfaces: List<TidalSurface> =
        surfaces.filter { it.hasSceneFrame || it.reflectionGain != null || it.hasLightSpillGamma }

    private val timeline = TidalMotionTimeline()
    private var lastMix: Float? = null
    private var lastSkyYaw: Float = Float.NaN
    private var lastSkyQuat: Quat? = null
    private var lastSkyReflectionQuat: Quat? = null
    private var cachedSkyAxis: Vector3 = Vector3.ZERO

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
        if (TIDAL_TRACE_AVAILABLE) {
            Trace.beginSection("enchron.tidal.updateFrame")
        }
        try {
            timeline.advance(deltaSeconds)
            write(timeline.sample(), forceDarkMix = false)
            clock.tick()?.let { orbit.write(it) }
        } finally {
            if (TIDAL_TRACE_AVAILABLE) {
                Trace.endSection()
            }
        }
    }

    fun prepareForReuse() {
        updateScreen(null, hasScreen = false)
        timeline.prepareForReuse()
        lastMix = null
        lastSkyYaw = Float.NaN
        lastSkyQuat = null
        lastSkyReflectionQuat = null
        write(timeline.sample(), forceDarkMix = true)
    }

    private fun write(sample: TidalMotionTimeline.Sample, forceDarkMix: Boolean) {
        val mix = sample.darkMix
        val changed = forceDarkMix || lastMix == null || lastMix != mix
        val yawMoved = lastSkyYaw.isNaN() || angularDistanceRadians(sample.skyYaw, lastSkyYaw) >= SKY_DRIFT_EPSILON_RAD
        if (!changed && !yawMoved) {
            return
        }
        val sky = Quat(Y_AXIS, sample.skyYaw).times(skyBaseOrientation)
        if (lastSkyQuat != sky) {
            skyTransform.setQuaternion(sky)
            lastSkyQuat = sky
        }
        lastSkyYaw = sample.skyYaw
        if (!changed && skyOnlySurfaces.isEmpty()) {
            return
        }
        val skyReflection = sky.times(skyBaseReflection)
        if (lastSkyReflectionQuat != skyReflection) {
            cachedSkyAxis = Vector3(skyReflection.x, skyReflection.y, skyReflection.z)
            lastSkyReflectionQuat = skyReflection
        }
        val skyAxis = cachedSkyAxis
        if (changed) {
            if (forceDarkMix) {
                for (i in frameSurfaces.indices) {
                    frameSurfaces[i].invalidateDarkMixCache()
                }
            }
            val gain = 1f - mix + TidalSurface.DARK_HIGHLIGHT_FLOOR * mix
            for (i in frameSurfaces.indices) {
                val surface = frameSurfaces[i]
                surface.writeDarkMixAndHighlights(mix, gain)
                if (surface.hasSky) {
                    surface.writeSkyOrientation(
                        axis = skyAxis,
                        x = skyReflection.x,
                        y = skyReflection.y,
                        z = skyReflection.z,
                        w = skyReflection.w
                    )
                }
            }
            lastMix = mix
        } else {
            for (i in skyOnlySurfaces.indices) {
                skyOnlySurfaces[i].writeSkyOrientation(
                    axis = skyAxis,
                    x = skyReflection.x,
                    y = skyReflection.y,
                    z = skyReflection.z,
                    w = skyReflection.w
                )
            }
        }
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
        if (screenSurfaces.isEmpty()) return
        val position = rootWorldPosition ?: readWorldPosition()
        val rotation = rootWorldRotation ?: readWorldRotation()
        val right = rotation.rotateVector(X_AXIS)
        val up = rotation.rotateVector(Y_AXIS)
        val back = rotation.rotateVector(Z_AXIS)
        val localCenter = center?.let { toRootLocal(it, position, rotation) }
        val localForward = forward?.let { rotateInverse(it, rotation) }
        val effectiveGamma = if (hasScreen) lightSpillGamma else 1.0f
        for (i in screenSurfaces.indices) {
            val surface = screenSurfaces[i]
            surface.writeSceneFrame(position, right, up, back)
            surface.writeLightSpillGamma(effectiveGamma)
            surface.writeScreenReflection(
                hasActiveScreen = hasScreen,
                localCenter = localCenter,
                localForward = localForward,
                halfWidth = halfWidth,
                halfHeight = halfHeight
            )
        }
    }

    private fun toRootLocal(world: Vector3, origin: Vector3, rotation: Quat): Vector3 {
        val delta = world.minus(origin)
        return rotateInverse(delta, rotation)
    }

    private fun rotateInverse(value: Vector3, rotation: Quat): Vector3 =
        runCatching { rotation.conjugate().rotateVector(value) }.getOrDefault(value)

    private fun readWorldPosition(): Vector3 {
        val root = rootEntity ?: return Vector3.ZERO
        return runCatching {
            root.convertPositionTo(Vector3.ZERO, null)
        }.getOrNull() ?: root.components.get(TransformComponent::class.java)?.position ?: Vector3.ZERO
    }

    private fun readWorldRotation(): Quat {
        val root = rootEntity ?: return IDENTITY_QUAT
        return runCatching {
            root.convertRotationTo(IDENTITY_QUAT, null)
        }.getOrNull() ?: root.components.get(TransformComponent::class.java)?.quaternion ?: IDENTITY_QUAT
    }

    companion object {
        private const val SKY_ENTITY = "skybox_cube_v3"
        private const val SKY_ENTITY_FALLBACK = "SkyDome"
        private const val SKY_FOLD_ENTITY = "skybox_cube_v3"

        private val X_AXIS: Vector3 = Vector3(1f, 0f, 0f)
        private val Y_AXIS: Vector3 = Vector3(0f, 1f, 0f)
        private val Z_AXIS: Vector3 = Vector3(0f, 0f, 1f)
        private val IDENTITY_QUAT: Quat = Quat(0f, 0f, 0f, 1f)
        private const val TWO_PI_F: Float = (2.0 * PI).toFloat()
        private const val SKY_DRIFT_EPSILON_RAD: Float = 8e-5f

        private fun angularDistanceRadians(a: Float, b: Float): Float {
            val raw = abs(a - b) % TWO_PI_F
            return if (raw > PI.toFloat()) TWO_PI_F - raw else raw
        }

        val REFLECTION_FOLD: Quat = Quat(Vector3(0f, 0f, 1f), PI.toFloat()).conjugate()

        internal fun filterDynamicSurfaces(candidates: Iterable<TidalSurface>): List<TidalSurface> =
            candidates.filter { it.hasDynamicUniforms }

        fun make(
            root: Entity,
            clock: DebrisClock = DebrisClock()
        ): TidalEnvironmentRuntime? {
            val skyEntity = root.findEntity(SKY_ENTITY) ?: root.findEntity(SKY_ENTITY_FALLBACK) ?: return null
            val skyTransformComponent = skyEntity.components.get(TransformComponent::class.java)
            val skyBase = skyTransformComponent?.quaternion ?: IDENTITY_QUAT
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
                            val surface = TidalSurface(entity, index, material)
                            if (surface.hasDynamicUniforms) {
                                surfaces.add(surface)
                            }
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
                skyTransform = EntityTransformHandle(skyEntity, skyTransformComponent),
                skyBaseOrientation = skyBase,
                skyBaseReflection = skyReflectionBase,
                surfaces = surfaces,
                orbit = orbit,
                clock = clock
            )
        }
    }
}
