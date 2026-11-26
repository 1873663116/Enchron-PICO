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
            CinemaEnvironmentId.DARK_THEATER -> null
            CinemaEnvironmentId.QUIET_ROOM -> QuietRoomEnvironmentDescriptor
            CinemaEnvironmentId.TIDAL -> TidalEnvironmentDescriptor
        }
    }
}
