package com.xiongzhipeng.enchron.environment

enum class CinemaEnvironmentId {
    QUIET_ROOM,
    OCEAN,
    TIDAL;

    val isCardEnvironment: Boolean
        get() = this == OCEAN || this == TIDAL

    val supportsDarkAppearance: Boolean
        get() = this == OCEAN || this == TIDAL
}

enum class EnvironmentAppearance {
    DARK,
    LIGHT
}

data class Vec3f(
    val x: Float,
    val y: Float,
    val z: Float
)

data class EnvironmentScreenRestPose(
    val positionMeters: Vec3f,
    val widthMeters: Float,
    val heightMeters: Float
)

data class EnvironmentReflectionSpec(
    val sampleName: String,
    val blurEnabled: Boolean,
    val blurWidth: Int,
    val blurHeight: Int,
    val refreshIntervalFrames: Int,
    val defaultReflectionLod: Float
)

interface EnvironmentSceneContract {
    val id: CinemaEnvironmentId
    val bundleAssetName: String
    val sceneEntryPath: String
    val screenRestPose: EnvironmentScreenRestPose
    val reflectionSpec: EnvironmentReflectionSpec
}
