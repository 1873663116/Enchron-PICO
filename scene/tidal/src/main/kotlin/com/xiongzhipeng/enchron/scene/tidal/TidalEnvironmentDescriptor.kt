package com.xiongzhipeng.enchron.scene.tidal

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentReflectionSpec
import com.xiongzhipeng.enchron.environment.EnvironmentSceneContract
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Vec3f

object TidalEnvironmentDescriptor : EnvironmentSceneContract {
    const val SKYPOOL_SCENE_ENTRY_PATH: String = "Scenes/SkyPool"
    const val LEGACY_SCENE_ENTRY_PATH: String = "Tidal"

    const val ROOT_HEIGHT_METERS: Float = 0.6f

    const val SCREEN_RECESS_METERS: Float = 0.9f

    val defaultDistanceMeters: Float = 14.450059f
    val distanceRangeMeters: ClosedFloatingPointRange<Float> = 14.450059f..14.450059f
    val defaultScreenHeightMeters: Float = 8.0f
    val screenHeightRangeMeters: ClosedFloatingPointRange<Float> = 8.0f..8.0f
    val defaultViewerHeightMeters: Float = 0f
    val viewerHeightRangeMeters: ClosedFloatingPointRange<Float> = 0f..0f
    val elevationRangeDegrees: ClosedFloatingPointRange<Float> = 0f..90f
    val supportsDarkAppearance: Boolean = true
    val playbackDimmingFactor: Float = 0.40f
    val surroundingsLightTint: Vec3f = Vec3f(0.349f, 0.291f, 0.247f)
    val surroundingsDarkTint: Vec3f = Vec3f(0.155f, 0.159f, 0.187f)

    override val id: CinemaEnvironmentId = CinemaEnvironmentId.TIDAL
    override val bundleAssetName: String = "tidal.bundle"
    override val sceneEntryPath: String = SKYPOOL_SCENE_ENTRY_PATH

    override val screenRestPose: EnvironmentScreenRestPose = EnvironmentScreenRestPose(
        positionMeters = Vec3f(0f, 3.372264f, -14.450059f),
        widthMeters = 8.0f * (16f / 9f),
        heightMeters = defaultScreenHeightMeters
    )

    override val reflectionSpec: EnvironmentReflectionSpec = EnvironmentReflectionSpec(
        sampleName = "MainVideo",
        blurEnabled = true,
        blurWidth = 128,
        blurHeight = 72,
        refreshIntervalFrames = 1,
        defaultReflectionLod = 3.0f
    )

    val debrisOffsets: List<Pair<String, Vec3f>> = listOf(
        "BrokenRoad01" to Vec3f(0f, 0f, -2f),
        "BuildingFragment02" to Vec3f(0f, 10f, 0f)
    )

    const val PREVIEW_SCREEN_ENTITY: String = "ScreenPreview"
    const val PREVIEW_SCREEN_HIDDEN_SCALE: Float = 0.0001f

    const val SKY_ENTITY: String = "skybox_cube_v3"
    const val SKY_ENTITY_FALLBACK: String = "SkyDome"
}
