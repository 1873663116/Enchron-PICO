package com.xiongzhipeng.enchron.scene.quietroom

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentReflectionSpec
import com.xiongzhipeng.enchron.environment.EnvironmentSceneContract
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Vec3f

object QuietRoomEnvironmentDescriptor : EnvironmentSceneContract {
    override val id: CinemaEnvironmentId = CinemaEnvironmentId.QUIET_ROOM
    override val bundleAssetName: String = "quiet-room.bundle"
    override val sceneEntryPath: String = "Scenes/QuietRoom"
    override val screenRestPose: EnvironmentScreenRestPose = EnvironmentScreenRestPose(
        positionMeters = Vec3f(0f, 1.55f, -4.6f),
        widthMeters = 4.4f,
        heightMeters = 2.475f
    )
    val authoringScreenEntity: String = "Plane"
    val authoringScreenBaseMeters: Float = 0.1f
    val floorGroupEntity: String = "FloorTiles"
    val ceilingGroupEntity: String = "CeilingTiles"
    override val reflectionSpec: EnvironmentReflectionSpec = EnvironmentReflectionSpec(
        sampleName = "MainVideo",
        blurEnabled = true,
        blurWidth = 128,
        blurHeight = 72,
        refreshIntervalFrames = 1,
        defaultReflectionLod = 4.5f
    )
}
