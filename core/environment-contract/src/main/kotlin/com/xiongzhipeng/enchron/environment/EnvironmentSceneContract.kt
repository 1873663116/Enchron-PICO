package com.xiongzhipeng.enchron.environment

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class CinemaEnvironmentId(
    val rawId: String,
    val displayName: String
) {
    QUIET_ROOM("quiet-room", "Quiet Room"),
    OCEAN("ocean", "Ocean"),
    TIDAL("tidal", "Tidal");

    val isCardEnvironment: Boolean
        get() = this == OCEAN || this == TIDAL

    val supportsDarkAppearance: Boolean
        get() = this == OCEAN || this == TIDAL

    companion object {
        val cardEnvironments: List<CinemaEnvironmentId> = listOf(OCEAN, TIDAL)
        val defaultCardEnvironment: CinemaEnvironmentId = TIDAL

        fun fromRawId(rawId: String?): CinemaEnvironmentId? =
            entries.firstOrNull { it.rawId == rawId }
    }
}

enum class EnvironmentAppearance(val rawId: String) {
    DARK("dark"),
    LIGHT("light");

    val brightness: Float
        get() = when (this) {
            LIGHT -> 1.0f
            DARK -> 0.5f
        }

    companion object {
        val inactiveFallback: EnvironmentAppearance = LIGHT

        fun fromRawId(rawId: String?): EnvironmentAppearance? =
            entries.firstOrNull { it.rawId == rawId }
    }
}

enum class EnvironmentDistanceStrategy {
    MOVES_SCREEN,
    MOVES_VIEWER
}

enum class EnvironmentVideoReflectionSource {
    DOCKING_REGION,
    DISPLAYED_PIXEL_BUFFER
}

data class Vec2f(
    val x: Float,
    val y: Float
) {
    operator fun times(scalar: Float): Vec2f = Vec2f(x * scalar, y * scalar)

    companion object {
        val ZERO: Vec2f = Vec2f(0f, 0f)
    }
}

data class Vec3f(
    val x: Float,
    val y: Float,
    val z: Float
) {
    operator fun plus(other: Vec3f): Vec3f = Vec3f(x + other.x, y + other.y, z + other.z)
    operator fun minus(other: Vec3f): Vec3f = Vec3f(x - other.x, y - other.y, z - other.z)
    operator fun unaryMinus(): Vec3f = Vec3f(-x, -y, -z)
    operator fun times(scalar: Float): Vec3f = Vec3f(x * scalar, y * scalar, z * scalar)
    operator fun div(scalar: Float): Vec3f = Vec3f(x / scalar, y / scalar, z / scalar)

    fun length(): Float = sqrt(x * x + y * y + z * z)

    fun normalized(): Vec3f {
        val len = length()
        return if (len > 1e-8f) Vec3f(x / len, y / len, z / len) else ZERO
    }

    fun dot(other: Vec3f): Float = x * other.x + y * other.y + z * other.z

    fun cross(other: Vec3f): Vec3f = Vec3f(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x
    )

    fun distanceTo(other: Vec3f): Float = (this - other).length()

    companion object {
        val ZERO: Vec3f = Vec3f(0f, 0f, 0f)
        val ONE: Vec3f = Vec3f(1f, 1f, 1f)
    }
}

data class Quat4f(
    val x: Float,
    val y: Float,
    val z: Float,
    val w: Float
) {
    val inverse: Quat4f
        get() {
            val normSq = x * x + y * y + z * z + w * w
            if (normSq <= 1e-12f) return IDENTITY
            return Quat4f(-x / normSq, -y / normSq, -z / normSq, w / normSq)
        }

    operator fun times(other: Quat4f): Quat4f = Quat4f(
        w * other.x + x * other.w + y * other.z - z * other.y,
        w * other.y - x * other.z + y * other.w + z * other.x,
        w * other.z + x * other.y - y * other.x + z * other.w,
        w * other.w - x * other.x - y * other.y - z * other.z
    )

    fun act(v: Vec3f): Vec3f {
        val tx = 2f * (y * v.z - z * v.y)
        val ty = 2f * (z * v.x - x * v.z)
        val tz = 2f * (x * v.y - y * v.x)
        return Vec3f(
            v.x + w * tx + (y * tz - z * ty),
            v.y + w * ty + (z * tx - x * tz),
            v.z + w * tz + (x * ty - y * tx)
        )
    }

    companion object {
        val IDENTITY: Quat4f = Quat4f(0f, 0f, 0f, 1f)

        fun fromAxisAngle(angleRadians: Float, axis: Vec3f): Quat4f {
            val unit = axis.normalized()
            val half = angleRadians * 0.5f
            val s = sin(half)
            return Quat4f(unit.x * s, unit.y * s, unit.z * s, cos(half))
        }
    }
}

data class Mat4f(
    val col0: Vec3f,
    val col1: Vec3f,
    val col2: Vec3f,
    val col3: Vec3f
) {
    operator fun times(other: Mat4f): Mat4f {
        fun transformDir(v: Vec3f): Vec3f =
            col0 * v.x + col1 * v.y + col2 * v.z

        fun transformPoint(v: Vec3f): Vec3f =
            transformDir(v) + col3

        return Mat4f(
            col0 = transformDir(other.col0),
            col1 = transformDir(other.col1),
            col2 = transformDir(other.col2),
            col3 = transformPoint(other.col3)
        )
    }

    companion object {
        fun fromTRS(
            translation: Vec3f = Vec3f.ZERO,
            rotation: Quat4f = Quat4f.IDENTITY,
            scale: Vec3f = Vec3f.ONE
        ): Mat4f = Mat4f(
            col0 = rotation.act(Vec3f(scale.x, 0f, 0f)),
            col1 = rotation.act(Vec3f(0f, scale.y, 0f)),
            col2 = rotation.act(Vec3f(0f, 0f, scale.z)),
            col3 = translation
        )
    }
}

data class EnvironmentSceneGeometry(
    val ceilingHeightMeters: Float? = null,
    val ceilingClearanceMeters: Float = 0.05f,
    val distanceStrategy: EnvironmentDistanceStrategy = EnvironmentDistanceStrategy.MOVES_SCREEN,
    val defaultDistanceMeters: Double = 12.0,
    val distanceRangeMeters: ClosedFloatingPointRange<Double> = 6.0..30.0,
    val defaultScreenHeightMeters: Double = 4.5,
    val screenHeightRangeMeters: ClosedFloatingPointRange<Double> = 2.0..6.0,
    val defaultViewerHeightMeters: Double = 0.0,
    val viewerHeightRangeMeters: ClosedFloatingPointRange<Double> = -2.0..2.0,
    val elevationRangeDegrees: ClosedFloatingPointRange<Double> = 0.0..90.0
)

data class EnvironmentSurroundingsTint(
    val red: Double,
    val green: Double,
    val blue: Double
) {
    fun scaled(by: Double): EnvironmentSurroundingsTint {
        val clamped = by.coerceAtLeast(0.0)
        return EnvironmentSurroundingsTint(red * clamped, green * clamped, blue * clamped)
    }
}

data class EnvironmentSurroundingsLighting(
    val lightTint: EnvironmentSurroundingsTint,
    val darkTint: EnvironmentSurroundingsTint = lightTint,
    val playbackDimmingFactor: Double = DEFAULT_PLAYBACK_DIMMING_FACTOR
) {
    fun tint(
        appearance: EnvironmentAppearance,
        dimmedForPlayback: Boolean
    ): EnvironmentSurroundingsTint {
        val base = when (appearance) {
            EnvironmentAppearance.LIGHT -> lightTint
            EnvironmentAppearance.DARK -> darkTint
        }
        return if (dimmedForPlayback) base.scaled(playbackDimmingFactor) else base
    }

    companion object {
        const val DEFAULT_PLAYBACK_DIMMING_FACTOR: Double = 0.40
    }
}

data class EnvironmentSceneDescriptor(
    val identifier: String,
    val geometry: EnvironmentSceneGeometry,
    val supportsDarkAppearance: Boolean,
    val videoReflectionSource: EnvironmentVideoReflectionSource = EnvironmentVideoReflectionSource.DISPLAYED_PIXEL_BUFFER,
    val surroundingsLighting: EnvironmentSurroundingsLighting? = null
)

data class EnvironmentScreenRestPose(
    val positionMeters: Vec3f,
    val widthMeters: Float,
    val heightMeters: Float,
    val right: Vec3f = Vec3f(1f, 0f, 0f),
    val up: Vec3f = Vec3f(0f, 1f, 0f),
    val normal: Vec3f = Vec3f(0f, 0f, 1f)
) {
    val center: Vec3f get() = positionMeters
    val halfWidth: Float get() = widthMeters * 0.5f
    val halfHeight: Float get() = heightMeters * 0.5f
    val bottomHeight: Float get() = positionMeters.y - halfHeight
    val distance: Float get() = sqrt(positionMeters.x * positionMeters.x + positionMeters.z * positionMeters.z)
    val yawRadians: Float get() = atan2(-positionMeters.x, -positionMeters.z)
    val screenHeight: Float get() = heightMeters
    val screenWidth: Float get() = widthMeters

    companion object {
        fun fromAxes(
            center: Vec3f,
            right: Vec3f,
            up: Vec3f,
            normal: Vec3f,
            halfWidth: Float,
            halfHeight: Float
        ): EnvironmentScreenRestPose = EnvironmentScreenRestPose(
            positionMeters = center,
            widthMeters = halfWidth * 2f,
            heightMeters = halfHeight * 2f,
            right = right,
            up = up,
            normal = normal
        )

        fun fromDockingRegionTransform(
            matrix: Mat4f,
            width: Float,
            screenHeight: Float
        ): EnvironmentScreenRestPose {
            val axisX = matrix.col0
            val axisY = matrix.col1
            val axisZ = matrix.col2
            val center = matrix.col3
            var normal = axisZ.normalized()
            val worldUp = Vec3f(0f, 1f, 0f)
            val projected = worldUp - normal * worldUp.dot(normal)
            val up = if (projected.length() > 1e-4f) {
                projected.normalized()
            } else {
                val alternate = axisY - normal * axisY.dot(normal)
                if (alternate.length() > 1e-4f) alternate.normalized() else Vec3f(0f, 0f, 1f)
            }
            var right = up.cross(normal)
            if (normal.dot(-center) < 0f) {
                normal = -normal
                right = -right
            }
            return fromAxes(
                center = center,
                right = right,
                up = up,
                normal = normal,
                halfWidth = 0.5f * width * axisX.length(),
                halfHeight = 0.5f * screenHeight
            )
        }
    }
}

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

object EnvironmentLightSpillGammaPolicy {
    const val SDR_TEN_BIT_GAMMA: Float = 2.2f
    const val IDENTITY_GAMMA: Float = 1.0f

    const val PIXEL_FORMAT_420_10_BIPLANAR_VIDEO: Int = 0x78343230
    const val PIXEL_FORMAT_420_10_BIPLANAR_FULL: Int = 0x78663230
    const val PIXEL_FORMAT_422_10_BIPLANAR_VIDEO: Int = 0x78343232
    const val PIXEL_FORMAT_422_10_BIPLANAR_FULL: Int = 0x78663232
    const val PIXEL_FORMAT_444_10_BIPLANAR_VIDEO: Int = 0x78343434
    const val PIXEL_FORMAT_444_10_BIPLANAR_FULL: Int = 0x78663434
    const val PIXEL_FORMAT_LOSSLESS_420_10_PACKED_VIDEO: Int = 0x26787630
    const val PIXEL_FORMAT_LOSSY_420_10_PACKED_VIDEO: Int = 0x2D787630

    private val tenBitPixelFormats: Set<Int> = setOf(
        PIXEL_FORMAT_420_10_BIPLANAR_VIDEO,
        PIXEL_FORMAT_420_10_BIPLANAR_FULL,
        PIXEL_FORMAT_422_10_BIPLANAR_VIDEO,
        PIXEL_FORMAT_422_10_BIPLANAR_FULL,
        PIXEL_FORMAT_444_10_BIPLANAR_VIDEO,
        PIXEL_FORMAT_444_10_BIPLANAR_FULL,
        PIXEL_FORMAT_LOSSLESS_420_10_PACKED_VIDEO,
        PIXEL_FORMAT_LOSSY_420_10_PACKED_VIDEO
    )

    fun isTenBitPixelFormat(format: Int): Boolean = format in tenBitPixelFormats

    fun resolve(
        isSdr: Boolean,
        videoBitDepth: Int,
        displayedPixelFormat: Int? = null
    ): Float {
        if (!isSdr) return IDENTITY_GAMMA
        if (videoBitDepth > 8) return SDR_TEN_BIT_GAMMA
        if (displayedPixelFormat != null && isTenBitPixelFormat(displayedPixelFormat)) {
            return SDR_TEN_BIT_GAMMA
        }
        return IDENTITY_GAMMA
    }
}

object EnvironmentSceneCatalog {
    val fallbackDescriptor: EnvironmentSceneDescriptor = EnvironmentSceneDescriptor(
        identifier = "fallback",
        geometry = EnvironmentSceneGeometry(
            defaultDistanceMeters = 12.0,
            defaultScreenHeightMeters = 8.0,
            screenHeightRangeMeters = 8.0..8.0
        ),
        supportsDarkAppearance = true
    )

    val quietRoomDescriptor: EnvironmentSceneDescriptor = EnvironmentSceneDescriptor(
        identifier = CinemaEnvironmentId.QUIET_ROOM.rawId,
        geometry = EnvironmentSceneGeometry(
            ceilingHeightMeters = 7.75f,
            ceilingClearanceMeters = 0.05f,
            distanceStrategy = EnvironmentDistanceStrategy.MOVES_VIEWER,
            defaultDistanceMeters = 12.0,
            distanceRangeMeters = 5.0..18.0,
            defaultScreenHeightMeters = 8.0,
            screenHeightRangeMeters = 8.0..8.0,
            defaultViewerHeightMeters = 0.5,
            viewerHeightRangeMeters = -1.0..3.0,
            elevationRangeDegrees = 0.0..90.0
        ),
        supportsDarkAppearance = false,
        surroundingsLighting = EnvironmentSurroundingsLighting(
            lightTint = EnvironmentSurroundingsTint(red = 0.220, green = 0.220, blue = 0.220)
        )
    )

    val oceanDescriptor: EnvironmentSceneDescriptor = EnvironmentSceneDescriptor(
        identifier = CinemaEnvironmentId.OCEAN.rawId,
        geometry = EnvironmentSceneGeometry(
            ceilingHeightMeters = null,
            distanceStrategy = EnvironmentDistanceStrategy.MOVES_VIEWER,
            defaultDistanceMeters = 30.0,
            distanceRangeMeters = 12.0..47.0,
            defaultScreenHeightMeters = 20.0,
            screenHeightRangeMeters = 20.0..20.0,
            defaultViewerHeightMeters = 1.0,
            viewerHeightRangeMeters = -3.0..5.0,
            elevationRangeDegrees = 0.0..90.0
        ),
        supportsDarkAppearance = true,
        surroundingsLighting = EnvironmentSurroundingsLighting(
            lightTint = EnvironmentSurroundingsTint(red = 0.435, green = 0.449, blue = 0.500),
            darkTint = EnvironmentSurroundingsTint(red = 0.230, green = 0.240, blue = 0.269)
        )
    )

    val tidalDescriptor: EnvironmentSceneDescriptor = EnvironmentSceneDescriptor(
        identifier = CinemaEnvironmentId.TIDAL.rawId,
        geometry = EnvironmentSceneGeometry(
            defaultDistanceMeters = 14.450059,
            distanceRangeMeters = 14.450059..14.450059,
            defaultScreenHeightMeters = 8.0,
            screenHeightRangeMeters = 8.0..8.0,
            defaultViewerHeightMeters = 0.0,
            viewerHeightRangeMeters = 0.0..0.0,
            elevationRangeDegrees = 0.0..90.0
        ),
        supportsDarkAppearance = true,
        videoReflectionSource = EnvironmentVideoReflectionSource.DOCKING_REGION,
        surroundingsLighting = EnvironmentSurroundingsLighting(
            lightTint = EnvironmentSurroundingsTint(red = 0.349, green = 0.291, blue = 0.247),
            darkTint = EnvironmentSurroundingsTint(red = 0.155, green = 0.159, blue = 0.187)
        )
    )

    fun descriptor(environment: CinemaEnvironmentId): EnvironmentSceneDescriptor = when (environment) {
        CinemaEnvironmentId.QUIET_ROOM -> quietRoomDescriptor
        CinemaEnvironmentId.OCEAN -> oceanDescriptor
        CinemaEnvironmentId.TIDAL -> tidalDescriptor
    }

    fun geometry(environment: CinemaEnvironmentId): EnvironmentSceneGeometry =
        descriptor(environment).geometry

    fun defaultScreenHeightMeters(environmentId: String): Double {
        val env = CinemaEnvironmentId.fromRawId(environmentId)
            ?: return fallbackDescriptor.geometry.defaultScreenHeightMeters
        return geometry(env).defaultScreenHeightMeters
    }
}
