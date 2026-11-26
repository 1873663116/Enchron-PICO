package com.xiongzhipeng.enchron.scene.tidal

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial
import com.pico.spatial.core.math.Vector3
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance

data class LoadedTidalScene(
    val bundle: AssetBundle,
    val rootEntity: Entity
) : AutoCloseable {
    fun applyAppearance(appearance: EnvironmentAppearance) {
        val darkShell = rootEntity.findEntity("TidalShellDark")
        val lightShell = rootEntity.findEntity("TidalShellLight")
        val showDark = appearance == EnvironmentAppearance.DARK
        setVisibleByScale(darkShell, showDark)
        setVisibleByScale(lightShell, !showDark)
        val gain = if (showDark) 0.92f else 0.70f
        updateReflectionParameters(TidalEnvironmentDescriptor.reflectionSpec.defaultReflectionLod, gain)
    }

    fun updateReflectionParameters(lod: Float, gain: Float) {
        applyToEntity(rootEntity, "TidalFloorMirror", lod, gain)
        applyToEntity(rootEntity, "TidalRecessWall", (lod + 1.5f).coerceAtMost(7.0f), gain * 0.48f)
    }

    private fun setVisibleByScale(entity: Entity?, visible: Boolean) {
        val target = entity ?: return
        val tc = target.components.get(TransformComponent::class.java) ?: return
        val s = if (visible) 1f else 0.0001f
        tc.setScaleVector(Vector3(s, s, s))
    }

    private fun applyToEntity(root: Entity, name: String, lod: Float, gain: Float) {
        val target = root.findEntity(name) ?: return
        val model = target.components.get(ModelComponent::class.java) ?: return
        for (mat in model.materials) {
            if (mat is ShaderGraphMaterial) {
                runCatching { mat.setParameter("ReflectionLod", lod) }
                runCatching { mat.setParameter("ReflectionGain", gain) }
            }
        }
    }

    override fun close() {
        runCatching { bundle.close() }
    }
}

object TidalSceneLoader {
    fun load(initialAppearance: EnvironmentAppearance = EnvironmentAppearance.DARK): LoadedTidalScene? {
        return runCatching {
            val bundle = AssetBundle.load(TidalEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
            val root = Entity.load(TidalEnvironmentDescriptor.sceneEntryPath, bundle)
            LoadedTidalScene(bundle = bundle, rootEntity = root).also {
                it.applyAppearance(initialAppearance)
            }
        }.getOrNull()
    }
}
