package com.xiongzhipeng.enchron.scene.quietroom

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.LoadType
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.AssetBundle
import com.pico.spatial.core.ecs.resource.ShaderGraphMaterial

data class LoadedQuietRoomScene(
    val bundle: AssetBundle,
    val rootEntity: Entity
) : AutoCloseable {
    fun updateReflectionParameters(lod: Float, gain: Float) {
        applyToEntity(rootEntity, "QuietRoomFloorGlow", lod, gain)
        applyToEntity(rootEntity, "QuietRoomCeilingGlow", (lod + 1.0f).coerceAtMost(7.0f), gain * 0.62f)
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
        runCatching { bundle.close() }
    }
}

object QuietRoomSceneLoader {
    fun load(): LoadedQuietRoomScene? {
        return runCatching {
            val bundle = AssetBundle.load(QuietRoomEnvironmentDescriptor.bundleAssetName, LoadType.FROM_ASSETS)
            val root = Entity.load(QuietRoomEnvironmentDescriptor.sceneEntryPath, bundle)
            LoadedQuietRoomScene(bundle = bundle, rootEntity = root)
        }.getOrNull()
    }
}
