package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentSceneContract
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor

enum class PresentationContentFamily {
    FLAT,
    PANORAMIC
}

enum class PresentationEdge {
    IN_PLACE,
    ENTER_IMMERSIVE,
    EXIT_IMMERSIVE,
    PROJECTION_SWAP,
    ILLEGAL
}

enum class PlaybackPresentation {
    WINDOW,
    PORTAL,
    DOCKED,
    PANORAMA;

    val usesPlayerWindow: Boolean
        get() = this == WINDOW || this == PORTAL

    val usesImmersiveStage: Boolean
        get() = this == DOCKED || this == PANORAMA

    val contentFamily: PresentationContentFamily
        get() = when (this) {
            WINDOW, DOCKED -> PresentationContentFamily.FLAT
            PORTAL, PANORAMA -> PresentationContentFamily.PANORAMIC
        }

    fun enterImmersiveTarget(): PlaybackPresentation? {
        if (!usesPlayerWindow) return null
        return when (contentFamily) {
            PresentationContentFamily.FLAT -> DOCKED
            PresentationContentFamily.PANORAMIC -> PANORAMA
        }
    }

    fun exitImmersiveTarget(): PlaybackPresentation? {
        if (!usesImmersiveStage) return null
        return when (contentFamily) {
            PresentationContentFamily.FLAT -> WINDOW
            PresentationContentFamily.PANORAMIC -> PORTAL
        }
    }

    companion object {
        fun edge(source: PlaybackPresentation, target: PlaybackPresentation): PresentationEdge {
            val sameFamily = source.contentFamily == target.contentFamily
            return when {
                sameFamily && !source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.IN_PLACE
                sameFamily && source.usesImmersiveStage && target.usesImmersiveStage -> PresentationEdge.IN_PLACE
                sameFamily && !source.usesImmersiveStage && target.usesImmersiveStage -> PresentationEdge.ENTER_IMMERSIVE
                source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.EXIT_IMMERSIVE
                !sameFamily && !source.usesImmersiveStage && !target.usesImmersiveStage -> PresentationEdge.PROJECTION_SWAP
                else -> PresentationEdge.ILLEGAL
            }
        }
    }
}

object EnvironmentSceneRegistry {
    fun descriptorFor(id: CinemaEnvironmentId): EnvironmentSceneContract? {
        return when (id) {
            CinemaEnvironmentId.QUIET_ROOM -> QuietRoomEnvironmentDescriptor
            CinemaEnvironmentId.OCEAN -> QuietRoomEnvironmentDescriptor
            CinemaEnvironmentId.TIDAL -> TidalEnvironmentDescriptor
        }
    }
}

data class DockedPlacementBounds(
    val heightRange: ClosedFloatingPointRange<Float>,
    val defaultHeight: Float,
    val distanceRange: ClosedFloatingPointRange<Float>,
    val defaultDistance: Float,
    val elevationRange: ClosedFloatingPointRange<Float>,
    val defaultElevation: Float
) {
    val heightEnabled: Boolean get() = heightRange.endInclusive > heightRange.start
    val distanceEnabled: Boolean get() = distanceRange.endInclusive > distanceRange.start
    val elevationEnabled: Boolean get() = elevationRange.endInclusive > elevationRange.start

    companion object {
        fun forEnvironment(environment: CinemaEnvironmentId): DockedPlacementBounds {
            return when (environment) {
                CinemaEnvironmentId.QUIET_ROOM -> DockedPlacementBounds(
                    heightRange = -1.0f..3.0f,
                    defaultHeight = 0.0f,
                    distanceRange = 5.0f..18.0f,
                    defaultDistance = 12.0f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
                CinemaEnvironmentId.OCEAN -> DockedPlacementBounds(
                    heightRange = -3.0f..5.0f,
                    defaultHeight = 1.0f,
                    distanceRange = 12.0f..47.0f,
                    defaultDistance = 30.0f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
                CinemaEnvironmentId.TIDAL -> DockedPlacementBounds(
                    heightRange = 0.0f..0.0f,
                    defaultHeight = 0.0f,
                    distanceRange = 14.45f..14.45f,
                    defaultDistance = 14.45f,
                    elevationRange = 0f..90f,
                    defaultElevation = 0f
                )
            }
        }
    }
}
