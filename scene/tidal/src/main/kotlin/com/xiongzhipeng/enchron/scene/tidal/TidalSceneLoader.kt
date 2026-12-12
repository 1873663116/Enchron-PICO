package com.xiongzhipeng.enchron.scene.tidal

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
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.coroutines.cancellation.CancellationException

internal val TIDAL_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

data class LoadedTidalScene(
    val bundle: AssetBundle,
    val rootEntity: Entity,
    val runtime: TidalEnvironmentRuntime?,
    val screenCenterMeters: Vector3,
    val screenHeightMeters: Float,
    val rootAuthoredPosition: Vector3 = Vector3(0f, TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS, 0f),
    val rootAuthoredOrientation: Quat = Quat(0f, 0f, 0f, 1f)
) : AutoCloseable {
    private var reflectionLod: Float = TidalEnvironmentDescriptor.reflectionSpec.defaultReflectionLod
    private var reflectionGain: Float = 1f

    fun applyAppearance(appearance: EnvironmentAppearance) {
        applyAppearance(appearance == EnvironmentAppearance.DARK)
    }

    fun applyAppearance(isDark: Boolean) {
        runtime?.applyAppearance(isDark)
        val darkShell = runCatching { rootEntity.findEntity("TidalShellDark") }.getOrNull()
        val lightShell = runCatching { rootEntity.findEntity("TidalShellLight") }.getOrNull()
        if (darkShell != null || lightShell != null) {
            setVisibleByScale(darkShell, isDark)
            setVisibleByScale(lightShell, !isDark)
            updateReflectionParameters(reflectionLod, if (isDark) 0.92f else 0.70f)
        }
    }

    fun updateReflectionParameters(lod: Float, gain: Float) {
        reflectionLod = lod
        reflectionGain = gain
        applyToEntity(rootEntity, "TidalFloorMirror", lod, gain)
        applyToEntity(rootEntity, "TidalRecessWall", (lod + 1.5f).coerceAtMost(7.0f), gain * 0.48f)
    }

    fun advance(deltaSeconds: Double) {
        runtime?.advance(deltaSeconds)
    }

    fun prepareForReuse() {
        runtime?.prepareForReuse()
        runCatching {
            val tc = rootEntity.components.get(TransformComponent::class.java)
                ?: TransformComponent().also { rootEntity.components.set(it) }
            tc.setPosition(rootAuthoredPosition)
            tc.setQuaternion(rootAuthoredOrientation)
        }
    }

    fun updateScreen(
        center: Vector3,
        forward: Vector3,
        halfWidth: Float,
        halfHeight: Float,
        hasScreen: Boolean,
        rootWorldPosition: Vector3? = null,
        rootWorldRotation: com.pico.spatial.core.math.Quat? = null
    ) {
        runtime?.updateScreen(
            center = center,
            forward = forward,
            halfWidth = halfWidth,
            halfHeight = halfHeight,
            hasScreen = hasScreen,
            rootWorldPosition = rootWorldPosition,
            rootWorldRotation = rootWorldRotation
        )
    }

    fun clearScreen(
        rootWorldPosition: Vector3? = null,
        rootWorldRotation: com.pico.spatial.core.math.Quat? = null
    ) {
        runtime?.updateScreen(
            center = null,
            forward = null,
            halfWidth = 0f,
            halfHeight = 0f,
            hasScreen = false,
            rootWorldPosition = rootWorldPosition,
            rootWorldRotation = rootWorldRotation
        )
    }

    private fun setVisibleByScale(entity: Entity?, visible: Boolean) {
        val target = entity ?: return
        val tc = runCatching { target.components.get(TransformComponent::class.java) }.getOrNull() ?: return
        val s = if (visible) 1f else TidalEnvironmentDescriptor.PREVIEW_SCREEN_HIDDEN_SCALE
        runCatching { tc.setScaleVector(Vector3(s, s, s)) }
    }

    private fun applyToEntity(root: Entity, name: String, lod: Float, gain: Float) {
        val target = runCatching { root.findEntity(name) }.getOrNull() ?: return
        val model = runCatching { target.components.get(ModelComponent::class.java) }.getOrNull() ?: return
        val materials = runCatching { model.materials }.getOrNull() ?: return
        for (mat in materials) {
            if (mat is ShaderGraphMaterial) {
                runCatching { mat.setParameter("ReflectionLod", lod) }
                runCatching { mat.setParameter("ReflectionGain", gain) }
            }
        }
    }

    override fun close() {
        runCatching { rootEntity.removeFromParent() }
        runCatching { rootEntity.destroy(true) }
        runCatching { bundle.releaseModel(TidalEnvironmentDescriptor.sceneEntryPath) }
        runCatching { bundle.releaseModel(TidalEnvironmentDescriptor.LEGACY_SCENE_ENTRY_PATH) }
        runCatching { bundle.close() }
    }
}

object TidalSceneLoader {
    private val logger: Logger = Logger.getLogger("Enchron.Tidal")
    private val asyncTraceCookie = AtomicInteger(0)

    fun load(initialAppearance: EnvironmentAppearance = EnvironmentAppearance.DARK): LoadedTidalScene? {
        if (TIDAL_TRACE_AVAILABLE) {
            Trace.beginSection("enchron.scene.load")
        }
        return try {
            runCatching {
                val bundle = AssetBundle.load(TidalEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
                val root = loadRootEntity(bundle) ?: run {
                    runCatching { bundle.close() }
                    return null
                }
                buildLoadedScene(bundle, root, initialAppearance)
            }.getOrNull()
        } finally {
            if (TIDAL_TRACE_AVAILABLE) {
                Trace.endSection()
            }
        }
    }

    suspend fun loadSuspend(
        initialAppearance: EnvironmentAppearance = EnvironmentAppearance.DARK,
        bundleLoader: suspend () -> AssetBundle = {
            AssetBundle.load(TidalEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
        }
    ): LoadedTidalScene? {
        val cookie = asyncTraceCookie.incrementAndGet()
        if (TIDAL_TRACE_AVAILABLE) {
            Trace.beginAsyncSection("enchron.scene.load", cookie)
        }
        var bundle: AssetBundle? = null
        var root: Entity? = null
        return try {
            val loadedBundle = bundleLoader()
            bundle = loadedBundle
            val loadedRoot = loadRootEntitySuspend(loadedBundle) ?: run {
                cleanupPartial(loadedBundle, null)
                return null
            }
            root = loadedRoot
            buildLoadedScene(loadedBundle, loadedRoot, initialAppearance)
        } catch (cancelled: CancellationException) {
            cleanupPartial(bundle, root)
            throw cancelled
        } catch (_: Throwable) {
            cleanupPartial(bundle, root)
            null
        } finally {
            if (TIDAL_TRACE_AVAILABLE) {
                Trace.endAsyncSection("enchron.scene.load", cookie)
            }
        }
    }

    private fun buildLoadedScene(
        bundle: AssetBundle,
        root: Entity,
        initialAppearance: EnvironmentAppearance
    ): LoadedTidalScene {
        applyPlacement(root)
        val rootTransform = transformOf(root)
        val authoredPosition = runCatching { rootTransform?.position }.getOrNull()
            ?: Vector3(0f, TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS, 0f)
        val authoredOrientation = runCatching { rootTransform?.quaternion }.getOrNull()
            ?: Quat(0f, 0f, 0f, 1f)
        val runtime = runCatching { TidalEnvironmentRuntime.make(root) }.getOrNull()
        val screenHeight = TidalEnvironmentDescriptor.defaultScreenHeightMeters
        val center = Vector3(
            0f,
            TidalEnvironmentDescriptor.screenRestPose.positionMeters.y,
            -TidalEnvironmentDescriptor.defaultDistanceMeters
        )
        return LoadedTidalScene(
            bundle = bundle,
            rootEntity = root,
            runtime = runtime,
            screenCenterMeters = center,
            screenHeightMeters = screenHeight,
            rootAuthoredPosition = authoredPosition,
            rootAuthoredOrientation = authoredOrientation
        ).also { it.applyAppearance(initialAppearance) }
    }

    private fun cleanupPartial(bundle: AssetBundle?, root: Entity?) {
        root?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        bundle?.let {
            runCatching { it.releaseModel(TidalEnvironmentDescriptor.sceneEntryPath) }
            runCatching { it.releaseModel(TidalEnvironmentDescriptor.LEGACY_SCENE_ENTRY_PATH) }
            runCatching { it.close() }
        }
    }

    private fun loadRootEntity(bundle: AssetBundle): Entity? {
        val primary = runCatching { Entity.load(TidalEnvironmentDescriptor.sceneEntryPath, bundle) }.getOrNull()
        if (primary != null) return primary
        logger.warning("SkyPool entry '${TidalEnvironmentDescriptor.sceneEntryPath}' missing, falling back to legacy entry")
        return runCatching { Entity.load(TidalEnvironmentDescriptor.LEGACY_SCENE_ENTRY_PATH, bundle) }.getOrNull()
    }

    private suspend fun loadRootEntitySuspend(bundle: AssetBundle): Entity? {
        val primary = try {
            Entity.loadSuspend(TidalEnvironmentDescriptor.sceneEntryPath, bundle)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
        if (primary != null) return primary
        logger.warning("SkyPool entry '${TidalEnvironmentDescriptor.sceneEntryPath}' missing, falling back to legacy entry")
        return try {
            Entity.loadSuspend(TidalEnvironmentDescriptor.LEGACY_SCENE_ENTRY_PATH, bundle)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            null
        }
    }

    internal fun applyPlacement(root: Entity) {
        val rootTransform = transformOf(root) ?: runCatching {
            TransformComponent().also { root.components.set(it) }
        }.getOrNull()
        rootTransform?.let { tc ->
            runCatching {
                val p = tc.position
                tc.setPosition(Vector3(p.x, p.y + TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS, p.z))
            }
        }
        for ((name, offset) in TidalEnvironmentDescriptor.debrisOffsets) {
            val entity = runCatching { root.findEntity(name) }.getOrNull()
            if (entity == null) {
                logger.warning("debris nudge target '$name' missing; skipping")
                continue
            }
            transformOf(entity)?.let { tc ->
                runCatching {
                    val p = tc.position
                    tc.setPosition(Vector3(p.x + offset.x, p.y + offset.y, p.z + offset.z))
                }
            }
        }
        val preview = runCatching { root.findEntity(TidalEnvironmentDescriptor.PREVIEW_SCREEN_ENTITY) }.getOrNull()
        if (preview == null) {
            logger.warning("preview screen '${TidalEnvironmentDescriptor.PREVIEW_SCREEN_ENTITY}' missing; skipping")
        } else {
            transformOf(preview)?.let { tc ->
                val s = TidalEnvironmentDescriptor.PREVIEW_SCREEN_HIDDEN_SCALE
                runCatching { tc.setScaleVector(Vector3(s, s, s)) }
            }
            runCatching {
                preview.components.get(ModelComponent::class.java)?.let { it.isVisible = false }
            }
        }
        stripEmbeddedVideoComponents(root)
    }

    private fun stripEmbeddedVideoComponents(entity: Entity) {
        runCatching {
            if (entity.components.has(VideoComponent::class.java)) {
                entity.components.remove(VideoComponent::class.java)
                entity.components.get(ModelComponent::class.java)?.let { it.isVisible = false }
                transformOf(entity)?.let { tc ->
                    val s = TidalEnvironmentDescriptor.PREVIEW_SCREEN_HIDDEN_SCALE
                    tc.setScaleVector(Vector3(s, s, s))
                }
            }
        }
        val children = runCatching { entity.getChildren() }.getOrNull() ?: return
        for (child in children) {
            stripEmbeddedVideoComponents(child)
        }
    }

    private fun transformOf(entity: Entity): TransformComponent? =
        runCatching { entity.components.get(TransformComponent::class.java) }.getOrNull()
}
