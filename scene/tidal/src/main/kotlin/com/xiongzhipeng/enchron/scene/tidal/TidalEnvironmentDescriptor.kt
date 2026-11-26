package com.xiongzhipeng.enchron.scene.tidal

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentReflectionSpec
import com.xiongzhipeng.enchron.environment.EnvironmentSceneContract
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Vec3f

object TidalEnvironmentDescriptor : EnvironmentSceneContract {
    override val id: CinemaEnvironmentId = CinemaEnvironmentId.TIDAL
    override val bundleAssetName: String = "tidal.bundle"
    override val sceneEntryPath: String = "Tidal"
    override val screenRestPose: EnvironmentScreenRestPose = EnvironmentScreenRestPose(
        positionMeters = Vec3f(0f, 1.8f, -6.0f),
        widthMeters = 5.6f,
        heightMeters = 3.15f
    )
    override val reflectionSpec: EnvironmentReflectionSpec = EnvironmentReflectionSpec(
        sampleName = "MainVideo",
        blurEnabled = true,
        blurWidth = 128,
        blurHeight = 72,
        refreshIntervalFrames = 1,
        defaultReflectionLod = 3.0f
    )
}
