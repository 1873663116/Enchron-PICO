package com.xiongzhipeng.enchron.scene.quietroom

import android.os.Trace
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.sqrt
import java.util.concurrent.atomic.AtomicInteger

private val QUIET_ROOM_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

data class QuietRoomScreenGeometry(
    val centerMeters: Vector3,
    val widthMeters: Float,
    val heightMeters: Float
)

data class QuietRoomGlowBaseline(
    val authoredScreenHalfWidthMeters: Float,
    val authoredScreenHalfHeightMeters: Float,
    val screenHalfWidth: Float,
    val spillTopHalfWidth: Float,
    val attenuationDistance: Float,
    val roomHalfWidth: Float
)

data class QuietRoomResolvedGlowParameters(
    val screenHalfWidth: Float,
    val screenHalfHeight: Float,
    val spillTopHalfWidth: Float,
    val attenuationDistance: Float,
    val roomHalfWidth: Float
)

fun solveQuietRoomGlowParameters(
    baseline: QuietRoomGlowBaseline,
    halfWidth: Float,
    halfHeight: Float
): QuietRoomResolvedGlowParameters {
    val refHalfWidth = baseline.authoredScreenHalfWidthMeters.coerceAtLeast(0.01f)
    val refHalfHeight = baseline.authoredScreenHalfHeightMeters.coerceAtLeast(0.01f)
    val safeHalfWidth = halfWidth.coerceAtLeast(0.01f)
    val safeHalfHeight = halfHeight.coerceAtLeast(0.01f)
    val widthScale = safeHalfWidth / refHalfWidth
    val refAspectFactor = refHalfWidth / (refHalfWidth + refHalfHeight)
    val curAspectFactor = safeHalfWidth / (safeHalfWidth + safeHalfHeight)
    val attenuationScale = curAspectFactor / refAspectFactor
    val extraHalfWidth = (safeHalfWidth - refHalfWidth).coerceAtLeast(0f)
    return QuietRoomResolvedGlowParameters(
        screenHalfWidth = baseline.screenHalfWidth * widthScale,
        screenHalfHeight = safeHalfHeight,
        spillTopHalfWidth = baseline.spillTopHalfWidth * widthScale,
        attenuationDistance = baseline.attenuationDistance * attenuationScale,
        roomHalfWidth = baseline.roomHalfWidth + extraHalfWidth
    )
}

data class NodeLocalTransform(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float = 0f,
    val qy: Float = 0f,
    val qz: Float = 0f,
    val qw: Float = 1f,
    val sx: Float = 1f,
    val sy: Float = 1f,
    val sz: Float = 1f
)

data class LoadedQuietRoomScene(
    val bundle: AssetBundle,
    val rootEntity: Entity,
    val screen: QuietRoomScreenGeometry,
    val floorOffsetY: Float,
    val ceilingOffsetY: Float,
    val glowBaseline: QuietRoomGlowBaseline,
    val rootAuthoredPosition: Vector3 = Vector3(0f, 0f, 0f),
    val rootAuthoredOrientation: Quat = Quat(0f, 0f, 0f, 1f)
) : AutoCloseable {
    private var glowMaterials: List<ShaderGraphMaterial>? = null
    private var authoredScreenLightGains: Map<ShaderGraphMaterial, Float> = emptyMap()

    private fun ensureGlowMaterials(): List<ShaderGraphMaterial> {
        val existing = glowMaterials
        if (existing != null) return existing
        val collected = collectGlowMaterials(rootEntity)
        val gains = LinkedHashMap<ShaderGraphMaterial, Float>(collected.size)
        for (material in collected) {
            if (material.getParameterNames().contains("screen_light_gain")) {
                gains[material] = material.readFloatParameter("screen_light_gain", 1.0f)
            }
        }
        authoredScreenLightGains = gains
        glowMaterials = collected
        return collected
    }

    fun updateReflectionParameters(lod: Float, gain: Float) {
        applyToEntity(rootEntity, "QuietRoomFloorGlow", lod, gain)
        applyToEntity(rootEntity, "QuietRoomCeilingGlow", (lod + 1.0f).coerceAtMost(7.0f), gain * 0.62f)
    }

    fun updateScreen(
        center: Vector3,
        forward: Vector3,
        halfWidth: Float,
        halfHeight: Float,
        lightSpillGamma: Float = 1.0f
    ): QuietRoomResolvedGlowParameters {
        val resolved = solveQuietRoomGlowParameters(glowBaseline, halfWidth, halfHeight)
        val materials = ensureGlowMaterials()
        for (material in materials) {
            runCatching { material.setParameter("screen_center", center) }
            runCatching { material.setParameter("screen_forward", forward) }
            runCatching { material.setParameter("screen_half_width", resolved.screenHalfWidth) }
            runCatching { material.setParameter("screen_half_height", resolved.screenHalfHeight) }
            runCatching { material.setParameter("spill_top_half_width", resolved.spillTopHalfWidth) }
            runCatching { material.setParameter("screen_attenuation_distance", resolved.attenuationDistance) }
            runCatching { material.setParameter("room_half_width", resolved.roomHalfWidth) }
            authoredScreenLightGains[material]?.let { authoredGain ->
                runCatching { material.setParameter("screen_light_gain", authoredGain) }
            }
            if (material.getParameterNames().contains("LightSpillGamma")) {
                runCatching { material.setParameter("LightSpillGamma", lightSpillGamma) }
            }
        }
        return resolved
    }

    fun clearScreen() {
        val materials = ensureGlowMaterials()
        for (material in materials) {
            runCatching { material.setParameter("screen_light_gain", 0f) }
            if (material.getParameterNames().contains("LightSpillGamma")) {
                runCatching { material.setParameter("LightSpillGamma", 1.0f) }
            }
        }
    }

    fun prepareForReuse() {
        clearScreen()
        runCatching {
            val tc = rootEntity.components.get(TransformComponent::class.java)
                ?: TransformComponent().also { rootEntity.components.set(it) }
            tc.setPosition(Vector3(0f, 0f, 0f))
            tc.setQuaternion(Quat(0f, 0f, 0f, 1f))
            tc.setScaleVector(Vector3(1f, 1f, 1f))
        }
    }

    private fun applyToEntity(root: Entity, name: String, lod: Float, gain: Float) {
        val target = root.findEntity(name) ?: return
        val model = target.components.get(ModelComponent::class.java) ?: return
        val mats = model.materials
        for (mat in mats) {
            if (mat is ShaderGraphMaterial) {
                runCatching { mat.setParameter("ReflectionLod", lod) }
                runCatching { mat.setParameter("ReflectionGain", gain) }
            }
        }
    }

    override fun close() {
        glowMaterials = null
        runCatching { rootEntity.removeFromParent() }
        runCatching { rootEntity.destroy(true) }
        runCatching { bundle.releaseModel(QuietRoomEnvironmentDescriptor.sceneEntryPath) }
        runCatching { bundle.close() }
    }
}

private fun collectGlowMaterials(root: Entity): List<ShaderGraphMaterial> {
    val result = mutableListOf<ShaderGraphMaterial>()
    fun visit(entity: Entity) {
        val model = entity.components.get(ModelComponent::class.java)
        if (model != null) {
            for (material in model.materials) {
                if (material is ShaderGraphMaterial &&
                    material.getParameterNames().contains("screen_half_width") &&
                    result.none { it === material }
                ) {
                    result.add(material)
                }
            }
        }
        for (child in entity.getChildren()) {
            visit(child)
        }
    }
    visit(root)
    return result
}

private fun ShaderGraphMaterial.readFloatParameter(name: String, fallback: Float): Float {
    return runCatching {
        getParameter(name, Float::class.javaObjectType)
    }.getOrNull()?.takeIf { it.isFinite() && it > 0f } ?: fallback
}

private fun readGlowBaseline(root: Entity, screen: QuietRoomScreenGeometry): QuietRoomGlowBaseline {
    val refHalfWidth = (screen.widthMeters * 0.5f).coerceAtLeast(0.01f)
    val refHalfHeight = (screen.heightMeters * 0.5f).coerceAtLeast(0.01f)
    val primary = collectGlowMaterials(root).firstOrNull()
    return QuietRoomGlowBaseline(
        authoredScreenHalfWidthMeters = refHalfWidth,
        authoredScreenHalfHeightMeters = refHalfHeight,
        screenHalfWidth = primary?.readFloatParameter("screen_half_width", refHalfWidth) ?: refHalfWidth,
        spillTopHalfWidth = primary?.readFloatParameter("spill_top_half_width", refHalfWidth) ?: refHalfWidth,
        attenuationDistance = primary?.readFloatParameter("screen_attenuation_distance", 13.0f) ?: 13.0f,
        roomHalfWidth = primary?.readFloatParameter("room_half_width", 15.0f) ?: 15.0f
    )
}

internal fun rotateByQuaternion(
    x: Float,
    y: Float,
    z: Float,
    qx: Float,
    qy: Float,
    qz: Float,
    qw: Float
): Triple<Float, Float, Float> {
    val len = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
    val nx = if (len > 1e-6f) qx / len else 0f
    val ny = if (len > 1e-6f) qy / len else 0f
    val nz = if (len > 1e-6f) qz / len else 0f
    val nw = if (len > 1e-6f) qw / len else 1f
    val tx = 2f * (ny * z - nz * y)
    val ty = 2f * (nz * x - nx * z)
    val tz = 2f * (nx * y - ny * x)
    return Triple(
        x + nw * tx + (ny * tz - nz * ty),
        y + nw * ty + (nz * tx - nx * tz),
        z + nw * tz + (nx * ty - ny * tx)
    )
}

internal fun composePointInRoot(chainFromTargetToRootChild: List<NodeLocalTransform>): Triple<Float, Float, Float> {
    var x = 0f
    var y = 0f
    var z = 0f
    for (node in chainFromTargetToRootChild) {
        val sx = x * node.sx
        val sy = y * node.sy
        val sz = z * node.sz
        val (rx, ry, rz) = rotateByQuaternion(sx, sy, sz, node.qx, node.qy, node.qz, node.qw)
        x = rx + node.tx
        y = ry + node.ty
        z = rz + node.tz
    }
    return Triple(x, y, z)
}

internal fun composeVectorInRoot(
    vx: Float,
    vy: Float,
    vz: Float,
    chainFromTargetToRootChild: List<NodeLocalTransform>
): Triple<Float, Float, Float> {
    var x = vx
    var y = vy
    var z = vz
    for (node in chainFromTargetToRootChild) {
        val sx = x * node.sx
        val sy = y * node.sy
        val sz = z * node.sz
        val (rx, ry, rz) = rotateByQuaternion(sx, sy, sz, node.qx, node.qy, node.qz, node.qw)
        x = rx
        y = ry
        z = rz
    }
    return Triple(x, y, z)
}

private fun Entity.toLocalTransform(): NodeLocalTransform {
    val tc = components.get(TransformComponent::class.java) ?: return NodeLocalTransform(0f, 0f, 0f)
    val p = tc.position
    val q = tc.quaternion
    val s = tc.scaleVector
    return NodeLocalTransform(
        tx = p.x,
        ty = p.y,
        tz = p.z,
        qx = q.x,
        qy = q.y,
        qz = q.z,
        qw = q.w,
        sx = s.x,
        sy = s.y,
        sz = s.z
    )
}

private fun findPathToEntityId(current: Entity, targetId: Long): List<Entity>? {
    if (current.id == targetId) {
        return listOf(current)
    }
    for (child in current.getChildren()) {
        val sub = findPathToEntityId(child, targetId)
        if (sub != null) {
            return sub + current
        }
    }
    return null
}

private fun localTransformChainInRoot(root: Entity, target: Entity): List<NodeLocalTransform> {
    val path = findPathToEntityId(root, target.id) ?: return listOf(target.toLocalTransform())
    return path.dropLast(1).map { it.toLocalTransform() }
}

private fun layerOffsetYInRoot(root: Entity, name: String): Float? {
    val group = root.findEntity(name) ?: return null
    val chain = localTransformChainInRoot(root, group)
    return composePointInRoot(chain).second
}

private fun measureScreen(root: Entity, name: String): QuietRoomScreenGeometry? {
    val plane = root.findEntity(name) ?: return null
    val transform = plane.components.get(TransformComponent::class.java) ?: return null
    val chain = localTransformChainInRoot(root, plane)
    val (cx, cy, cz) = composePointInRoot(chain)
    val (wx, wy, wz) = composeVectorInRoot(
        QuietRoomEnvironmentDescriptor.authoringScreenBaseMeters,
        0f,
        0f,
        chain
    )
    val (hx, hy, hz) = composeVectorInRoot(
        0f,
        0f,
        QuietRoomEnvironmentDescriptor.authoringScreenBaseMeters,
        chain
    )
    val width = sqrt(wx * wx + wy * wy + wz * wz)
    val height = sqrt(hx * hx + hy * hy + hz * hz)
    transform.setScaleVector(Vector3(0.0001f, 0.0001f, 0.0001f))
    return QuietRoomScreenGeometry(
        centerMeters = Vector3(cx, cy, cz),
        widthMeters = width,
        heightMeters = height
    )
}

object QuietRoomSceneLoader {
    private val asyncTraceCookie = AtomicInteger(0)

    fun load(): LoadedQuietRoomScene? {
        if (QUIET_ROOM_TRACE_AVAILABLE) {
            Trace.beginSection("enchron.scene.load")
        }
        return try {
            runCatching {
                val bundle = AssetBundle.load(QuietRoomEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
                val root = Entity.load(QuietRoomEnvironmentDescriptor.sceneEntryPath, bundle)
                buildLoadedScene(bundle, root)
            }.getOrNull()
        } finally {
            if (QUIET_ROOM_TRACE_AVAILABLE) {
                Trace.endSection()
            }
        }
    }

    suspend fun loadSuspend(
        bundleLoader: suspend () -> AssetBundle = {
            AssetBundle.load(QuietRoomEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
        }
    ): LoadedQuietRoomScene? {
        val cookie = asyncTraceCookie.incrementAndGet()
        if (QUIET_ROOM_TRACE_AVAILABLE) {
            Trace.beginAsyncSection("enchron.scene.load", cookie)
        }
        var bundle: AssetBundle? = null
        var root: Entity? = null
        return try {
            val loadedBundle = bundleLoader()
            bundle = loadedBundle
            val loadedRoot = Entity.loadSuspend(QuietRoomEnvironmentDescriptor.sceneEntryPath, loadedBundle)
            root = loadedRoot
            buildLoadedScene(loadedBundle, loadedRoot)
        } catch (cancelled: CancellationException) {
            cleanupPartial(bundle, root)
            throw cancelled
        } catch (_: Throwable) {
            cleanupPartial(bundle, root)
            null
        } finally {
            if (QUIET_ROOM_TRACE_AVAILABLE) {
                Trace.endAsyncSection("enchron.scene.load", cookie)
            }
        }
    }

    private fun buildLoadedScene(bundle: AssetBundle, root: Entity): LoadedQuietRoomScene? {
        val screen = measureScreen(root, QuietRoomEnvironmentDescriptor.authoringScreenEntity)
        if (screen == null) {
            cleanupPartial(bundle, root)
            return null
        }
        stripEmbeddedVideoComponents(root)
        val rootTransform = runCatching { root.components.get(TransformComponent::class.java) }.getOrNull()
        val authoredPosition = runCatching { rootTransform?.position }.getOrNull() ?: Vector3(0f, 0f, 0f)
        val authoredOrientation = runCatching { rootTransform?.quaternion }.getOrNull() ?: Quat(0f, 0f, 0f, 1f)
        val floorOffsetY = layerOffsetYInRoot(root, QuietRoomEnvironmentDescriptor.floorGroupEntity) ?: -0.75f
        val ceilingOffsetY = layerOffsetYInRoot(root, QuietRoomEnvironmentDescriptor.ceilingGroupEntity) ?: 7.75f
        val glowBaseline = readGlowBaseline(root, screen)
        return LoadedQuietRoomScene(
            bundle = bundle,
            rootEntity = root,
            screen = screen,
            floorOffsetY = floorOffsetY,
            ceilingOffsetY = ceilingOffsetY,
            glowBaseline = glowBaseline,
            rootAuthoredPosition = authoredPosition,
            rootAuthoredOrientation = authoredOrientation
        )
    }

    private fun stripEmbeddedVideoComponents(entity: Entity) {
        runCatching {
            if (entity.components.has(VideoComponent::class.java)) {
                entity.components.remove(VideoComponent::class.java)
                entity.components.get(ModelComponent::class.java)?.let { it.isVisible = false }
                entity.components.get(TransformComponent::class.java)?.setScaleVector(Vector3(0.0001f, 0.0001f, 0.0001f))
            }
        }
        val children = runCatching { entity.getChildren() }.getOrNull() ?: return
        for (child in children) {
            stripEmbeddedVideoComponents(child)
        }
    }

    private fun cleanupPartial(bundle: AssetBundle?, root: Entity?) {
        root?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        bundle?.let {
            runCatching { it.releaseModel(QuietRoomEnvironmentDescriptor.sceneEntryPath) }
            runCatching { it.close() }
        }
    }
}
