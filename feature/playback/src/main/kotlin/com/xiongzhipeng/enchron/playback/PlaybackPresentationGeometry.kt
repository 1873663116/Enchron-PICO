package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.EnvironmentDistanceStrategy
import com.xiongzhipeng.enchron.environment.EnvironmentSceneGeometry
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Mat4f
import com.xiongzhipeng.enchron.environment.Quat4f
import com.xiongzhipeng.enchron.environment.Vec2f
import com.xiongzhipeng.enchron.environment.Vec3f
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

data class PlaybackSurfaceTransform(
    val distance: Double,
    val elevationDegrees: Double,
    val scale: Double,
    val viewerHeight: Double = 0.0
)

data class PlaybackDockedPose(
    val center: Vec3f,
    val right: Vec3f,
    val up: Vec3f,
    val normal: Vec3f,
    val halfWidth: Float,
    val halfHeight: Float,
    val meshScale: Float,
    val roomPosition: Vec3f,
    val roomRotation: Quat4f,
    val effectiveDistance: Float
) {
    val bottomEdgeCenter: Vec3f
        get() = center - up * halfHeight
}

object PlaybackDockedPoseSolver {
    fun solve(
        transform: PlaybackSurfaceTransform,
        geometry: EnvironmentSceneGeometry,
        restPose: EnvironmentScreenRestPose,
        meshSize: Vec2f = Vec2f.ZERO,
        roomOrigin: Vec3f = Vec3f.ZERO
    ): PlaybackDockedPose {
        val restBottom = restPose.bottomHeight
        val restDistance = restPose.distance
        val elevation = (transform.elevationDegrees * PI / 180.0).toFloat()
        val sinE = sin(elevation)
        val cosE = cos(elevation)
        val screenHeight = transform.scale.toFloat()
        val resolvedMesh = if (meshSize.x > 0f && meshSize.y > 0f) {
            meshSize
        } else {
            WindowPlaybackSurfaceGeometry.defaultSurfaceSize
        }
        val aspect = resolvedMesh.x / resolvedMesh.y
        val halfHeight = screenHeight * 0.5f
        val halfWidth = halfHeight * aspect
        val distance = transform.distance.toFloat()
        val yaw = Quat4f.fromAxisAngle(restPose.yawRadians, Vec3f(0f, 1f, 0f))
        val pitch = Quat4f.fromAxisAngle(elevation, Vec3f(1f, 0f, 0f))
        val worldRotation = yaw * pitch * yaw.inverse
        val pivot = Vec3f(0f, restBottom, 0f)
        val planarUp = Vec3f(0f, cosE, sinE)
        val planarNormal = Vec3f(0f, -sinE, cosE)
        val bottomEdge = pivot + Vec3f(0f, sinE, -cosE) * distance
        val up = yaw.act(planarUp)
        val normal = yaw.act(planarNormal)
        val right = yaw.act(Vec3f(1f, 0f, 0f))
        val center = yaw.act(bottomEdge + planarUp * halfHeight)
        val unrotatedRoomShift = when (geometry.distanceStrategy) {
            EnvironmentDistanceStrategy.MOVES_SCREEN -> Vec3f.ZERO
            EnvironmentDistanceStrategy.MOVES_VIEWER -> yaw.act(Vec3f(0f, 0f, restDistance - distance))
        }
        val roomPosition = pivot + worldRotation.act(roomOrigin + unrotatedRoomShift - pivot)
        val lift = Vec3f(0f, -transform.viewerHeight.toFloat(), 0f)
        return PlaybackDockedPose(
            center = center + lift,
            right = right,
            up = up,
            normal = normal,
            halfWidth = halfWidth,
            halfHeight = halfHeight,
            meshScale = screenHeight / resolvedMesh.y,
            roomPosition = roomPosition + lift,
            roomRotation = worldRotation,
            effectiveDistance = distance
        )
    }
}

object BrowserWindowLayout {
    const val MINIMUM_WIDTH_DP: Float = 1088f
    const val MINIMUM_HEIGHT_DP: Float = 612f
    const val DEFAULT_WIDTH_DP: Float = 1536f
    const val DEFAULT_HEIGHT_DP: Float = 864f
    const val MAXIMUM_WIDTH_DP: Float = 1808f
    const val MAXIMUM_HEIGHT_DP: Float = 1017f
}

data class WindowPlaybackTopChromeLayout(
    val containerHeight: Float
) {
    val topPadding: Float = if (containerHeight > 0f && containerHeight < COMPACT_HEIGHT_THRESHOLD) {
        COMPACT_TOP_PADDING
    } else {
        REGULAR_TOP_PADDING
    }
    val horizontalPadding: Float = REGULAR_HORIZONTAL_PADDING

    companion object {
        const val CONTROL_HEIGHT: Float = 44f
        const val REGULAR_TOP_PADDING: Float = 24f
        const val COMPACT_TOP_PADDING: Float = 12f
        const val REGULAR_HORIZONTAL_PADDING: Float = 32f
        const val MAXIMUM_OCCLUSION_FRACTION: Float = 0.5f
        const val ROW_HEIGHT: Float = CONTROL_HEIGHT + REGULAR_TOP_PADDING
        const val COMPACT_HEIGHT_THRESHOLD: Float = ROW_HEIGHT * 2f

        fun chromeHeight(containerHeight: Float): Float =
            if (containerHeight <= 0f) ROW_HEIGHT else min(ROW_HEIGHT, containerHeight)

        fun occlusionFraction(chromeHeight: Float, surfaceHeight: Float): Float {
            if (chromeHeight <= 0f || surfaceHeight <= 0f) return 0f
            return (chromeHeight / surfaceHeight).coerceIn(0f, MAXIMUM_OCCLUSION_FRACTION)
        }
    }
}

data class WindowPlaybackGeometryDiagnosticSnapshot(
    val policyKind: PolicyKind,
    val requestedIdealWidth: Float,
    val requestedIdealHeight: Float,
    val minimumWidth: Float,
    val minimumHeight: Float,
    val maximumWidth: Float?,
    val maximumHeight: Float?,
    val resizingRestriction: ResizingRestriction = ResizingRestriction.UNIFORM
) {
    enum class PolicyKind(val rawValue: String) {
        ASPECT_LOCKED("aspectLocked"),
        AUDIO_ONLY("audioOnly")
    }

    enum class ResizingRestriction(val rawValue: String) {
        UNIFORM("uniform")
    }

    val accessibilityFields: List<String>
        get() = listOf(
            "windowGeometryPolicyKind=${policyKind.rawValue}",
            "windowGeometryRequestedIdealWidth=$requestedIdealWidth",
            "windowGeometryRequestedIdealHeight=$requestedIdealHeight",
            "windowGeometryMinimumWidth=$minimumWidth",
            "windowGeometryMinimumHeight=$minimumHeight",
            "windowGeometryMaximumWidth=${maximumWidth?.toString() ?: "none"}",
            "windowGeometryMaximumHeight=${maximumHeight?.toString() ?: "none"}",
            "windowGeometryResizingRestriction=${resizingRestriction.rawValue}"
        )

    companion object {
        fun aspectLocked(layout: WindowPlaybackLayout): WindowPlaybackGeometryDiagnosticSnapshot =
            WindowPlaybackGeometryDiagnosticSnapshot(
                policyKind = PolicyKind.ASPECT_LOCKED,
                requestedIdealWidth = layout.defaultWidthDp,
                requestedIdealHeight = layout.defaultHeightDp,
                minimumWidth = layout.minimumWidthDp,
                minimumHeight = layout.minimumHeightDp,
                maximumWidth = null,
                maximumHeight = null
            )

        val audioOnly: WindowPlaybackGeometryDiagnosticSnapshot =
            WindowPlaybackGeometryDiagnosticSnapshot(
                policyKind = PolicyKind.AUDIO_ONLY,
                requestedIdealWidth = 800f,
                requestedIdealHeight = 450f,
                minimumWidth = 750f,
                minimumHeight = 380f,
                maximumWidth = 960f,
                maximumHeight = 540f
            )
    }
}

fun WindowPlaybackLayout.Companion.forMediaProfile(
    resolution: VideoResolution?,
    pixelAspectRatio: PixelAspectRatio = PixelAspectRatio.SQUARE,
    stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO
): WindowPlaybackLayout {
    if (resolution == null) return Fallback
    val dims = stereoLayout.outputDisplayDimensions(resolution.width, resolution.height, pixelAspectRatio)
    if (dims.width <= 0.0 || dims.height <= 0.0) return Fallback
    return WindowPlaybackLayout((dims.width / dims.height).toFloat())
}

class PlaybackPanelExpansion(
    initialLayout: Layout = Layout.COLLAPSED
) {
    enum class Layout {
        COLLAPSED,
        TIMELINE,
        SETTINGS,
        MEDIA_INFORMATION
    }

    var layout: Layout = initialLayout
        private set

    val isExpanded: Boolean get() = layout != Layout.COLLAPSED

    fun isShowing(layout: Layout): Boolean = this.layout == layout

    fun request(requested: Layout) {
        layout = requested
    }

    fun toggle(layout: Layout) {
        request(if (this.layout == layout) Layout.COLLAPSED else layout)
    }

    override fun equals(other: Any?): Boolean = other is PlaybackPanelExpansion && other.layout == layout
    override fun hashCode(): Int = layout.hashCode()
}

object PlaybackSeekPresentation {
    const val PENDING_TARGET_SETTLE_TOLERANCE_SECONDS: Double = 0.25

    data class ScrubDrag(
        val startProgress: Double,
        val startLocationX: Double
    )

    fun clampedTarget(progress: Double): Double = progress.coerceIn(0.0, 1.0)

    fun target(locationX: Double, travelWidth: Double, thumbDiameter: Double): Double {
        if (travelWidth <= 0.0) return 0.0
        val leadingThumbCenter = thumbDiameter / 2.0
        return clampedTarget((locationX - leadingThumbCenter) / travelWidth)
    }

    fun elapsedSeconds(displayProgress: Double, duration: Double): Double? {
        if (!displayProgress.isFinite() || !duration.isFinite() || duration <= 0.0) return null
        return clampedTarget(displayProgress) * duration
    }

    fun displayProgress(
        isDragging: Boolean,
        isTimelineDragging: Boolean,
        localProgress: Double,
        pendingTarget: Double?,
        liveProgress: Double?
    ): Double = when {
        isDragging || isTimelineDragging -> localProgress
        pendingTarget != null -> pendingTarget
        else -> liveProgress ?: localProgress
    }

    fun pendingTarget(progress: Double, livePositionAvailable: Boolean): Double? =
        if (livePositionAvailable) clampedTarget(progress) else null

    fun pendingTargetHasSettled(
        target: Double,
        observedProgress: Double?,
        durationSeconds: Double
    ): Boolean {
        if (!target.isFinite() || observedProgress == null || !observedProgress.isFinite()) return false
        val distance = abs(observedProgress - target)
        if (!durationSeconds.isFinite() || durationSeconds <= 0.0) {
            return distance <= 0.001
        }
        return distance * durationSeconds <= PENDING_TARGET_SETTLE_TOLERANCE_SECONDS
    }

    fun scrubDrag(beginningAt: Double, displayProgress: Double): ScrubDrag =
        ScrubDrag(clampedTarget(displayProgress), beginningAt)

    fun progress(drag: ScrubDrag, atLocationX: Double, travelWidth: Double): Double {
        if (travelWidth <= 0.0) return drag.startProgress
        return clampedTarget(drag.startProgress + (atLocationX - drag.startLocationX) / travelWidth)
    }
}

object PlaybackRefreshRatePolicy {
    private val fractionalRates = listOf(24.0, 30.0, 48.0, 60.0, 120.0)
    private val supportedRates = listOf(90.0, 96.0, 100.0, 120.0)

    fun requestedHz(frameRate: Double): Float {
        if (!frameRate.isFinite() || frameRate <= 0.0) return 90f
        val fractionalNormalized = fractionalRates.firstOrNull {
            abs(frameRate - it * 1000.0 / 1001.0) < 0.005
        } ?: frameRate
        val rounded = round(fractionalNormalized)
        val normalized = if (abs(fractionalNormalized - rounded) < 0.005) rounded else fractionalNormalized
        if (normalized >= 120.0) return 120f
        val matched = supportedRates.firstOrNull { rate ->
            val multiple = rate / normalized
            abs(multiple - round(multiple)) < 0.0001
        }
        return (matched ?: 90.0).toFloat()
    }
}

object ApplicationSuspensionDetectionPolicy {
    const val TICK_INTERVAL_SECONDS: Double = 2.0
    const val MINIMUM_DETECTED_GAP_SECONDS: Double = 10.0

    fun detectedSuspension(gapSeconds: Double): Boolean = gapSeconds >= MINIMUM_DETECTED_GAP_SECONDS
}

enum class PlaybackTopSecondaryMenu {
    DOCK,
    VIDEO_FORMAT
}

data class PlaybackTopActionsComposition(
    val immersiveEntryTarget: PlaybackPresentation?
) {
    val showsPanoramaEntry: Boolean get() = immersiveEntryTarget == PlaybackPresentation.PANORAMA
    val showsDock: Boolean get() = immersiveEntryTarget == PlaybackPresentation.DOCKED
    val showsVideoFormat: Boolean = true
}

data class PlaybackVideoFormatSelection(
    val projection: PlaybackProjectionType,
    val horizontalFieldOfViewDegrees: Int?,
    val stereoLayout: PlaybackStereoLayout
)

enum class PlaybackVideoFormatEditingDecision {
    CANCEL,
    APPLY
}

class PlaybackVideoFormatEditingState(
    var projection: PlaybackProjectionType = PlaybackProjectionType.FLAT,
    var horizontalFieldOfViewDegrees: Int = PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE,
    var stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO,
    beginsEditing: Boolean = false
) {
    private var selectionBeforeEditing = currentSelection
    private var isEditing = beginsEditing

    private val currentSelection: PlaybackVideoFormatSelection
        get() = PlaybackVideoFormatSelection(
            projection = projection,
            horizontalFieldOfViewDegrees = if (projection == PlaybackProjectionType.CUSTOM_ANGLE) horizontalFieldOfViewDegrees else null,
            stereoLayout = stereoLayout
        )

    fun beginEditing() {
        selectionBeforeEditing = currentSelection
        isEditing = true
    }

    fun commit(): PlaybackVideoFormatSelection? {
        if (!isEditing) return null
        val selection = currentSelection
        selectionBeforeEditing = selection
        isEditing = false
        return selection
    }

    fun discard() {
        if (!isEditing) return
        projection = selectionBeforeEditing.projection
        horizontalFieldOfViewDegrees = selectionBeforeEditing.horizontalFieldOfViewDegrees
            ?: PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
        stereoLayout = selectionBeforeEditing.stereoLayout
        isEditing = false
    }

    fun synchronizeCommittedVideoFormat(selection: PlaybackVideoFormatSelection) {
        if (isEditing) return
        projection = selection.projection
        horizontalFieldOfViewDegrees = selection.horizontalFieldOfViewDegrees
            ?: PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
        stereoLayout = selection.stereoLayout
        selectionBeforeEditing = selection
    }
}

class PlaybackTopActionsState(
    var presentedMenu: PlaybackTopSecondaryMenu? = null,
    var selectedDockEnvironment: CinemaEnvironmentId = CinemaEnvironmentId.QUIET_ROOM,
    var selectedEffect: EnvironmentAppearance? = null,
    projection: PlaybackProjectionType = PlaybackProjectionType.FLAT,
    horizontalFieldOfViewDegrees: Int = PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE,
    stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO
) {
    private val videoFormatEditing = PlaybackVideoFormatEditingState(
        projection = projection,
        horizontalFieldOfViewDegrees = horizontalFieldOfViewDegrees,
        stereoLayout = stereoLayout,
        beginsEditing = presentedMenu == PlaybackTopSecondaryMenu.VIDEO_FORMAT
    )

    var projection: PlaybackProjectionType
        get() = videoFormatEditing.projection
        set(value) { videoFormatEditing.projection = value }

    var horizontalFieldOfViewDegrees: Int
        get() = videoFormatEditing.horizontalFieldOfViewDegrees
        set(value) { videoFormatEditing.horizontalFieldOfViewDegrees = value }

    var stereoLayout: PlaybackStereoLayout
        get() = videoFormatEditing.stereoLayout
        set(value) { videoFormatEditing.stereoLayout = value }

    fun toggleMenu(menu: PlaybackTopSecondaryMenu) {
        if (presentedMenu == menu) {
            dismissMenu()
            return
        }
        if (presentedMenu == PlaybackTopSecondaryMenu.VIDEO_FORMAT) {
            videoFormatEditing.discard()
        }
        if (menu == PlaybackTopSecondaryMenu.VIDEO_FORMAT) {
            videoFormatEditing.beginEditing()
        }
        presentedMenu = menu
    }

    fun dismissMenu() {
        if (presentedMenu == PlaybackTopSecondaryMenu.VIDEO_FORMAT) {
            videoFormatEditing.discard()
        }
        presentedMenu = null
    }

    fun finishVideoFormatEditing(decision: PlaybackVideoFormatEditingDecision): PlaybackVideoFormatSelection? {
        if (presentedMenu != PlaybackTopSecondaryMenu.VIDEO_FORMAT) return null
        presentedMenu = null
        return when (decision) {
            PlaybackVideoFormatEditingDecision.CANCEL -> {
                videoFormatEditing.discard()
                null
            }
            PlaybackVideoFormatEditingDecision.APPLY -> videoFormatEditing.commit()
        }
    }

    fun synchronizeCommittedVideoFormat(selection: PlaybackVideoFormatSelection) {
        videoFormatEditing.synchronizeCommittedVideoFormat(selection)
    }

    fun selectDockTarget(
        environment: CinemaEnvironmentId,
        effect: EnvironmentAppearance?
    ): Pair<CinemaEnvironmentId, EnvironmentAppearance?> {
        selectedDockEnvironment = environment
        selectedEffect = effect
        presentedMenu = null
        return environment to effect
    }
}

class LazyGazeFollow {
    data class Gaze(val yaw: Float, val pitch: Float)

    var yaw: Float = 0f
        private set
    var pitch: Float = 0f
        private set
    var isChasing: Boolean = false
        private set
    var isDocked: Boolean = false
        private set
    private var hasTarget: Boolean = false

    fun advance(towardYaw: Float, pitch: Float, deltaTime: Float) {
        advance(head = Gaze(towardYaw, pitch), dock = null, deltaTime = deltaTime)
    }

    fun advance(head: Gaze, dock: Gaze?, deltaTime: Float, dockIsPinned: Boolean = false) {
        if (!hasTarget) {
            hasTarget = true
            yaw = head.yaw
            pitch = head.pitch
            isDocked = dock != null && dockIsPinned
            return
        }
        if (dock != null && dockIsPinned) {
            isDocked = true
        } else if (dock != null) {
            val headToDock = abs(wrapped(dock.yaw - head.yaw))
            isDocked = if (isDocked) headToDock < DOCK_RELEASE_RADIANS else headToDock < DOCK_CAPTURE_RADIANS
        } else {
            isDocked = false
        }
        val target = if (isDocked) dock ?: head else head
        val yawDelta = wrapped(target.yaw - yaw)
        val pitchDelta = target.pitch - pitch
        val dist = sqrt(yawDelta * yawDelta + pitchDelta * pitchDelta)
        if (!isChasing) {
            if (!isDocked && dist <= DEAD_ZONE_RADIANS) return
            isChasing = true
        }
        if (dist < SETTLE_RADIANS) {
            isChasing = false
            return
        }
        val factor = 1f - exp(-max(deltaTime, 0f) / TIME_CONSTANT_SECONDS)
        yaw = wrapped(yaw + yawDelta * factor)
        pitch += pitchDelta * factor
    }

    companion object {
        val DEAD_ZONE_RADIANS: Float = (8.0 * PI / 180.0).toFloat()
        val SETTLE_RADIANS: Float = (0.75 * PI / 180.0).toFloat()
        const val TIME_CONSTANT_SECONDS: Float = 0.4f
        val DOCK_CAPTURE_RADIANS: Float = (15.0 * PI / 180.0).toFloat()
        val DOCK_RELEASE_RADIANS: Float = (25.0 * PI / 180.0).toFloat()

        fun gaze(forward: Vec3f): Gaze {
            val len = forward.length()
            if (len <= 0f) return Gaze(0f, 0f)
            val unit = forward / len
            return Gaze(
                yaw = atan2(-unit.x, -unit.z),
                pitch = asin(unit.y.coerceIn(-1f, 1f))
            )
        }

        fun distance(lhs: Gaze, rhs: Gaze): Float {
            val dy = wrapped(rhs.yaw - lhs.yaw)
            val dp = rhs.pitch - lhs.pitch
            return sqrt(dy * dy + dp * dp)
        }

        private fun wrapped(angle: Float): Float {
            var v = angle
            val twoPi = (2.0 * PI).toFloat()
            val pi = PI.toFloat()
            while (v > pi) v -= twoPi
            while (v < -pi) v += twoPi
            return v
        }
    }
}

data class SubtitleFrameSpec(
    val kind: String = "coreText",
    val canvasWidth: Int = 1920,
    val canvasHeight: Int = 1080,
    val contentX: Int = 928,
    val contentY: Int = 1000,
    val contentWidth: Int = 64,
    val contentHeight: Int = 16,
    val bytesPerRow: Int = 256,
    val byteCount: Int = 64 * 4 * 16,
    val changeIdentifier: Long = 1L
) {
    val isDrawable: Boolean
        get() = contentWidth > 0 && contentHeight > 0 && canvasWidth > 0 && canvasHeight > 0 &&
            bytesPerRow >= contentWidth * 4 && byteCount >= bytesPerRow * contentHeight
}

data class PlaybackSubtitleLayout(
    val size: Vec2f,
    val position: Vec3f
)

object PlaybackSubtitlePlacement {
    const val PANORAMA_SCREEN_DISTANCE: Float = 2.2f
    val PANORAMA_SCREEN_SIZE: Vec2f = Vec2f(16f / 9f * 0.9f, 0.9f)
    val PANORAMA_SCREEN_CENTER: Vec3f = Vec3f(0f, -0.55f, -PANORAMA_SCREEN_DISTANCE)
    const val PANORAMA_CONTROLS_RESERVED_BOTTOM_FRACTION: Float = 0.32f
    const val PLANE_LIFT: Float = 0.015f
    const val PINNED_BOTTOM_FRACTION: Float = 0.08f

    fun pinsToLowerCenter(presentation: PlaybackPresentation): Boolean =
        presentation == PlaybackPresentation.PORTAL || presentation == PlaybackPresentation.PANORAMA

    fun resolve(
        frame: SubtitleFrameSpec,
        presentation: PlaybackPresentation,
        screenSize: Vec2f,
        reservedBottomFraction: Float
    ): PlaybackSubtitleLayout {
        val resolvedScreenSize: Vec2f
        val screenCenter: Vec3f
        if (presentation == PlaybackPresentation.PANORAMA) {
            resolvedScreenSize = PANORAMA_SCREEN_SIZE
            screenCenter = PANORAMA_SCREEN_CENTER
        } else {
            resolvedScreenSize = if (screenSize.x > 0f && screenSize.y > 0f) screenSize else Vec2f(16f / 9f, 1f)
            screenCenter = Vec3f(0f, 0f, PLANE_LIFT)
        }
        val canvasW = frame.canvasWidth.toFloat()
        val canvasH = frame.canvasHeight.toFloat()
        val pixelScale = min(resolvedScreenSize.x / canvasW, resolvedScreenSize.y / canvasH)
        val contentW = pixelScale * frame.contentWidth.toFloat()
        val contentH = pixelScale * frame.contentHeight.toFloat()
        val centerX: Float
        val centerY: Float
        if (pinsToLowerCenter(presentation)) {
            centerX = 0f
            centerY = -resolvedScreenSize.y / 2f + resolvedScreenSize.y * PINNED_BOTTOM_FRACTION + contentH / 2f
        } else {
            centerX = -resolvedScreenSize.x / 2f + resolvedScreenSize.x * (frame.contentX + frame.contentWidth / 2f) / canvasW
            centerY = resolvedScreenSize.y / 2f - resolvedScreenSize.y * (frame.contentY + frame.contentHeight / 2f) / canvasH
        }
        val contentBottomY = centerY - contentH / 2f
        val safeBottomY = -resolvedScreenSize.y / 2f + resolvedScreenSize.y * reservedBottomFraction.coerceIn(0f, 0.5f)
        val safeCenterY = centerY + max(0f, safeBottomY - contentBottomY)
        return PlaybackSubtitleLayout(
            size = Vec2f(contentW, contentH),
            position = screenCenter + Vec3f(centerX, safeCenterY, 0f)
        )
    }
}

data class RigidTransform3f(
    val scale: Vec3f = Vec3f.ONE,
    val rotation: Quat4f = Quat4f.IDENTITY,
    val translation: Vec3f = Vec3f.ZERO
)

object PanoramaSubtitleFollowerGeometry {
    const val DOCKED_SUBTITLE_BOTTOM_ABOVE_CONTROLS_METERS: Float = 0.10f
    val DOCKED_SCALE: Float = -ImmersivePlaybackControlsPlacementGeometry.FORWARD_OFFSET_METERS /
        PlaybackSubtitlePlacement.PANORAMA_SCREEN_DISTANCE

    fun dockedRootTransform(controls: RigidTransform3f): RigidTransform3f {
        val scale = DOCKED_SCALE
        val screenCenter = PlaybackSubtitlePlacement.PANORAMA_SCREEN_CENTER
        val screenSize = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE
        val subtitleBottomBelowScreenCenter = screenSize.y / 2f - screenSize.y * PlaybackSubtitlePlacement.PINNED_BOTTOM_FRACTION
        val screenCenterAboveControls = DOCKED_SUBTITLE_BOTTOM_ABOVE_CONTROLS_METERS + subtitleBottomBelowScreenCenter * scale
        val screenCenterWorld = controls.translation + controls.rotation.act(Vec3f(0f, screenCenterAboveControls, 0f))
        return RigidTransform3f(
            scale = Vec3f(scale, scale, scale),
            rotation = controls.rotation,
            translation = screenCenterWorld - controls.rotation.act(screenCenter * scale)
        )
    }
}

class PlaybackSubtitleRejectionTracker {
    var isEnabled: Boolean = false
        private set
    private var lastRejectedSignature: String? = null

    fun process(frame: SubtitleFrameSpec, emitFact: (String) -> Unit) {
        if (!frame.isDrawable) {
            isEnabled = false
            val sig = "imageFailure|${frame.kind}|${frame.contentWidth}x${frame.contentHeight}|${frame.bytesPerRow}"
            if (lastRejectedSignature != sig) {
                lastRejectedSignature = sig
                emitFact("subtitleFrameRejected reason=imageFailure kind=${frame.kind} content=${frame.contentWidth}x${frame.contentHeight} bytesPerRow=${frame.bytesPerRow}")
            }
            return
        }
        lastRejectedSignature = null
        isEnabled = true
    }
}

data class PlaybackWindowChromeOcclusion(
    val topFraction: Float = 0f,
    val bottomFraction: Float = 0f,
    val secondaryMenuIsPresented: Boolean = false
) {
    val safeTop: Float = if (topFraction.isFinite()) topFraction.coerceIn(0f, 1f) else 0f
    val safeBottom: Float = if (bottomFraction.isFinite()) bottomFraction.coerceIn(0f, 0.5f) else 0f

    companion object {
        val NONE: PlaybackWindowChromeOcclusion = PlaybackWindowChromeOcclusion()
        const val ORNAMENT_OVERLAP_FRACTION: Double = 0.5
        const val ORNAMENT_CLEARANCE_HEIGHT: Double = 12.0

        fun bottomFraction(ornamentHeight: Double, surfaceHeight: Double): Float {
            if (ornamentHeight <= 0.0 || surfaceHeight <= 0.0) return 0f
            val occluded = ornamentHeight * ORNAMENT_OVERLAP_FRACTION + ORNAMENT_CLEARANCE_HEIGHT
            return (occluded / surfaceHeight).coerceIn(0.0, 0.5).toFloat()
        }
    }
}

data class PlaybackWindowInteractionRegion(
    val size: Vec3f,
    val center: Vec3f
)

object WindowPlaybackSurfaceGeometry {
    const val UNIT_HEIGHT: Float = 1f
    val defaultSurfaceSize: Vec2f = Vec2f(16f / 9f, UNIT_HEIGHT)
    const val FLAT_WINDOW_DEPTH: Float = 0f
    const val PROJECTED_PORTAL_DEPTH: Float = 1f
    const val BACKGROUND_SORT_ORDER: Int = 0
    const val SUBTITLE_SORT_ORDER: Int = BACKGROUND_SORT_ORDER + 1

    fun realityViewDepth(presentation: PlaybackPresentation): Float =
        if (presentation == PlaybackPresentation.PORTAL) PROJECTED_PORTAL_DEPTH else FLAT_WINDOW_DEPTH

    fun interactionRegion(
        screenSize: Vec2f,
        verticalFill: Float,
        occlusion: PlaybackWindowChromeOcclusion,
        thickness: Float,
        frontOffset: Float
    ): PlaybackWindowInteractionRegion? {
        val resolved = if (screenSize.x > 0f && screenSize.y > 0f) screenSize else defaultSurfaceSize
        val fill = if (verticalFill.isFinite() && verticalFill > 0f) min(verticalFill, 1f) else 1f
        val topOccluded = resolved.y * min(occlusion.safeTop / fill, 1f)
        val bottomOccluded = resolved.y * min(occlusion.safeBottom / fill, 1f)
        val height = resolved.y - topOccluded - bottomOccluded
        if (height <= 0f) return null
        return PlaybackWindowInteractionRegion(
            size = Vec3f(resolved.x, height, thickness),
            center = Vec3f(0f, (bottomOccluded - topOccluded) / 2f, frontOffset)
        )
    }
}

object PlaybackSurfaceInputOwnership {
    const val DOCKED_SURFACE_NAME: String = "EnchronDockedInput"
    const val PANORAMA_PANEL_PREFIX: String = "EnchronPanoramaInput."

    fun owner(presentation: PlaybackPresentation, isStreamingPlayback: Boolean): String? {
        if (isStreamingPlayback) return null
        return when (presentation) {
            PlaybackPresentation.DOCKED -> DOCKED_SURFACE_NAME
            PlaybackPresentation.PANORAMA -> PANORAMA_PANEL_PREFIX
            PlaybackPresentation.WINDOW, PlaybackPresentation.PORTAL -> null
        }
    }

    fun acceptsSpatialTapTarget(
        targetName: String,
        presentation: PlaybackPresentation,
        isStreamingPlayback: Boolean
    ): Boolean {
        val expected = owner(presentation, isStreamingPlayback) ?: return false
        return when (presentation) {
            PlaybackPresentation.DOCKED -> targetName == expected
            PlaybackPresentation.PANORAMA -> targetName.startsWith(expected)
            else -> false
        }
    }
}

object PlaybackPanoramaTapShellGeometry {
    const val SHELL_RADIUS: Float = 2.6f

    fun panelNames(projection: PlaybackProjectionType, horizontalFieldOfViewDegrees: Int): Set<String> {
        val base = linkedSetOf(
            "EnchronPanoramaInput.front",
            "EnchronPanoramaInput.left",
            "EnchronPanoramaInput.right",
            "EnchronPanoramaInput.top",
            "EnchronPanoramaInput.bottom"
        )
        if (projection == PlaybackProjectionType.EQUIRECTANGULAR_360 || horizontalFieldOfViewDegrees > 180) {
            base.add("EnchronPanoramaInput.back")
        }
        return base
    }
}

object ImmersivePlaybackControlsAttachmentPolicy {
    fun isVisible(
        presentation: PlaybackPresentation,
        controlsVisible: Boolean,
        transitionIsActive: Boolean
    ): Boolean {
        if (!controlsVisible) return false
        return presentation.usesImmersiveStage
    }

    fun subtitleReservedBottomFraction(
        presentation: PlaybackPresentation,
        controlsVisible: Boolean
    ): Float = if (presentation == PlaybackPresentation.PANORAMA && controlsVisible) {
        PlaybackSubtitlePlacement.PANORAMA_CONTROLS_RESERVED_BOTTOM_FRACTION
    } else {
        0f
    }

    fun hostedPresentation(
        requestedPresentation: PlaybackPresentation,
        transition: PlaybackPresentationTransition?
    ): PlaybackPresentation =
        if (transition != null && transition.previousPresentation.usesImmersiveStage && transition.targetPresentation.usesPlayerWindow) {
            transition.previousPresentation
        } else {
            requestedPresentation
        }
}

class ImmersivePlaybackControlsPlacementState {
    sealed interface Action {
        data object None : Action
        data class Place(val revision: Long) : Action
        data class Hide(val lastPlacementRevision: Long) : Action
    }

    sealed interface Placement {
        data class HeadAnchor(val revision: Long) : Placement
        data class Fallback(val revision: Long) : Placement
    }

    var isVisible: Boolean = false
        private set
    var placementRevision: Long = 0L
        private set
    var pendingPlacementRevision: Long? = null
        private set

    fun setVisible(visible: Boolean): Action {
        if (visible == isVisible) return Action.None
        isVisible = visible
        return if (visible) {
            placementRevision += 1L
            pendingPlacementRevision = placementRevision
            Action.Place(placementRevision)
        } else {
            pendingPlacementRevision = null
            Action.Hide(placementRevision)
        }
    }

    fun resolvePlacement(headAnchorIsAvailable: Boolean): Placement? {
        if (!isVisible) return null
        val rev = pendingPlacementRevision ?: return null
        pendingPlacementRevision = null
        return if (headAnchorIsAvailable) Placement.HeadAnchor(rev) else Placement.Fallback(rev)
    }
}

object ImmersivePlaybackControlsPlacementGeometry {
    const val DEGENERATE_HORIZONTAL_LENGTH: Float = 1e-4f
    const val FORWARD_OFFSET_METERS: Float = -2.0f
    const val VERTICAL_OFFSET_METERS: Float = -0.8f
    val PANEL_TILT_RADIANS: Float = (7.0 * PI / 180.0).toFloat()
    const val PANEL_SCALE: Float = 2.43f

    fun headYaw(originFromAnchorTransform: Mat4f): Float {
        val forward = (-originFromAnchorTransform.col2).normalized()
        val horizLen = sqrt(forward.x * forward.x + forward.z * forward.z)
        if (horizLen >= DEGENERATE_HORIZONTAL_LENGTH) {
            return atan2(-forward.x, -forward.z)
        }
        val up = originFromAnchorTransform.col1.normalized()
        val proxy = if (forward.y < 0f) up else -up
        val proxyHorizLen = sqrt(proxy.x * proxy.x + proxy.z * proxy.z)
        if (proxyHorizLen < DEGENERATE_HORIZONTAL_LENGTH) return 0f
        return atan2(-proxy.x, -proxy.z)
    }

    fun transform(
        originFromAnchorTransform: Mat4f,
        forwardOffsetMeters: Float = FORWARD_OFFSET_METERS,
        verticalOffsetMeters: Float = VERTICAL_OFFSET_METERS,
        tiltRadians: Float = PANEL_TILT_RADIANS,
        panelScale: Float = PANEL_SCALE
    ): RigidTransform3f {
        val yaw = Quat4f.fromAxisAngle(headYaw(originFromAnchorTransform), Vec3f(0f, 1f, 0f))
        val forward = (-originFromAnchorTransform.col2).normalized()
        val pitch = Quat4f.fromAxisAngle(asin(forward.y.coerceIn(-1f, 1f)), Vec3f(1f, 0f, 0f))
        val gaze = yaw * pitch
        val tilt = Quat4f.fromAxisAngle(-tiltRadians, Vec3f(1f, 0f, 0f))
        val head = originFromAnchorTransform.col3
        val offset = gaze.act(Vec3f(0f, verticalOffsetMeters, forwardOffsetMeters))
        return RigidTransform3f(
            scale = Vec3f(panelScale, panelScale, panelScale),
            rotation = gaze * tilt,
            translation = head + offset
        )
    }
}

data class FeaturedEnvironment(
    val environment: CinemaEnvironmentId,
    val lightImageName: String,
    val darkImageName: String,
    val title: String
) {
    val id: String get() = environment.rawId

    companion object {
        const val QUIET_ROOM_THUMBNAIL_NAME: String = "EnvironmentQuietRoom"

        val catalog: List<FeaturedEnvironment> = listOf(
            FeaturedEnvironment(CinemaEnvironmentId.OCEAN, "EnvironmentOcean", "EnvironmentOceanDark", "Ocean"),
            FeaturedEnvironment(CinemaEnvironmentId.TIDAL, "EnvironmentTidal", "EnvironmentTidalDark", "Tidal")
        )
    }
}

data class EnvironmentCarouselRenderSlot(
    val environmentIndex: Int,
    val cycle: Int,
    val visualPosition: Double
)

object EnvironmentCarouselLayout {
    fun initialPosition(
        environments: List<FeaturedEnvironment>,
        cardDefaultEnvironment: CinemaEnvironmentId
    ): Double = environments.indexOfFirst { it.environment == cardDefaultEnvironment }.coerceAtLeast(0).toDouble()

    fun renderSlots(
        environmentCount: Int,
        scrollPosition: Double,
        maximumDistance: Double
    ): List<EnvironmentCarouselRenderSlot> {
        if (environmentCount <= 0) return emptyList()
        if (environmentCount == 1) return listOf(EnvironmentCarouselRenderSlot(0, 0, 0.0))
        val count = environmentCount.toDouble()
        val slots = mutableListOf<EnvironmentCarouselRenderSlot>()
        for (index in 0 until environmentCount) {
            val basePosition = index.toDouble() - scrollPosition
            val minCycle = ceil((-maximumDistance - basePosition) / count).toInt()
            val maxCycle = floor((maximumDistance - basePosition) / count).toInt()
            if (minCycle > maxCycle) continue
            for (cycle in minCycle..maxCycle) {
                slots.add(EnvironmentCarouselRenderSlot(index, cycle, basePosition + cycle * count))
            }
        }
        return slots
    }
}

object EnvironmentCarouselMotion {
    const val DETAIL_REVEAL_START: Double = 0.46
    const val DETAIL_REVEAL_COMPLETE: Double = 0.06
    const val ATMOSPHERIC_FADE_START: Double = 0.15
    const val ATMOSPHERIC_FADE_END: Double = 1.85
    const val ATMOSPHERIC_FADE_MAX_OPACITY: Double = 0.52
    const val EDGE_EXIT_START: Double = 1.35
    const val EDGE_EXIT_END: Double = 2.18
    const val EDGE_ATMOSPHERIC_BOOST: Double = 0.42

    fun smoothstep(progress: Double): Double {
        val c = progress.coerceIn(0.0, 1.0)
        return c * c * (3.0 - 2.0 * c)
    }

    fun detailVisibility(position: Double): Double {
        val distance = abs(position)
        val range = DETAIL_REVEAL_START - DETAIL_REVEAL_COMPLETE
        if (distance >= DETAIL_REVEAL_START) return 0.0
        if (range <= 0.0) return 1.0
        return smoothstep((DETAIL_REVEAL_START - distance) / range)
    }

    fun edgeExitProgress(distance: Double): Double {
        val range = EDGE_EXIT_END - EDGE_EXIT_START
        if (distance <= EDGE_EXIT_START) return 0.0
        if (range <= 0.0) return 1.0
        val raw = ((distance - EDGE_EXIT_START) / range).coerceIn(0.0, 1.0)
        return raw * raw
    }

    fun atmosphericFade(position: Double): Double {
        val distance = abs(position)
        if (distance <= ATMOSPHERIC_FADE_START) return 0.0
        val range = ATMOSPHERIC_FADE_END - ATMOSPHERIC_FADE_START
        if (range <= 0.0) return ATMOSPHERIC_FADE_MAX_OPACITY
        val progress = smoothstep((distance - ATMOSPHERIC_FADE_START) / range)
        val boost = edgeExitProgress(distance) * EDGE_ATMOSPHERIC_BOOST
        return min(1.0, progress * ATMOSPHERIC_FADE_MAX_OPACITY + boost)
    }
}

data class Rect2d(
    val x: Double,
    val y: Double,
    val width: Double,
    val height: Double
) {
    val minX: Double get() = x
    val minY: Double get() = y
    val maxX: Double get() = x + width
    val maxY: Double get() = y + height
    val midX: Double get() = x + width / 2.0
    val midY: Double get() = y + height / 2.0
    val area: Double get() = if (width <= 0.0 || height <= 0.0) 0.0 else width * height

    fun contains(other: Rect2d): Boolean =
        other.minX >= minX - 1e-9 && other.minY >= minY - 1e-9 &&
            other.maxX <= maxX + 1e-9 && other.maxY <= maxY + 1e-9

    fun intersects(other: Rect2d): Boolean =
        minX < other.maxX - 1e-9 && maxX > other.minX + 1e-9 &&
            minY < other.maxY - 1e-9 && maxY > other.minY + 1e-9

    fun intersection(other: Rect2d): Rect2d? {
        val left = max(minX, other.minX)
        val top = max(minY, other.minY)
        val right = min(maxX, other.maxX)
        val bottom = min(maxY, other.maxY)
        if (right <= left || bottom <= top) return null
        return Rect2d(left, top, right - left, bottom - top)
    }

    companion object {
        val ZERO: Rect2d = Rect2d(0.0, 0.0, 0.0, 0.0)
    }
}

sealed interface AnchoredMenuSizing {
    data object Content : AnchoredMenuSizing
    data class Grid(val itemCount: Int) : AnchoredMenuSizing
    data class Fixed(val width: Double) : AnchoredMenuSizing

    fun width(idealContentWidth: Double, availableWidth: Double): Double {
        val padding = GLASS_PADDING * 2.0
        val requested = when (this) {
            Content -> (idealContentWidth + padding).coerceIn(MINIMUM_WIDTH, MAXIMUM_WIDTH)
            is Grid -> {
                val cols = itemCount.coerceIn(MINIMUM_GRID_COLUMNS, MAXIMUM_GRID_COLUMNS)
                cols.toDouble() * INTERACTIVE_LARGE + padding
            }
            is Fixed -> width
        }
        return max(0.0, min(requested, availableWidth))
    }

    fun height(contentHeight: Double, availableHeight: Double): Double {
        val requested = max(MINIMUM_HEIGHT, contentHeight + GLASS_PADDING * 2.0)
        val limit = when (this) {
            Content, is Grid -> MAXIMUM_CONTENT_HEIGHT
            is Fixed -> availableHeight
        }
        return max(0.0, min(requested, min(limit, availableHeight)))
    }

    companion object {
        const val GLASS_PADDING: Double = 8.0
        const val INTERACTIVE_LARGE: Double = 60.0
        const val ROW_HEIGHT: Double = 60.0
        const val MINIMUM_GRID_COLUMNS: Int = 3
        const val MAXIMUM_GRID_COLUMNS: Int = 6
        const val MINIMUM_WIDTH: Double = INTERACTIVE_LARGE * MINIMUM_GRID_COLUMNS + GLASS_PADDING * 2.0
        const val MAXIMUM_WIDTH: Double = INTERACTIVE_LARGE * MAXIMUM_GRID_COLUMNS + GLASS_PADDING * 2.0
        const val MINIMUM_HEIGHT: Double = ROW_HEIGHT + GLASS_PADDING * 2.0
        const val MAXIMUM_CONTENT_HEIGHT: Double = 420.0
    }
}

data class AnchoredMenuPlacement(
    val frame: Rect2d,
    val source: Rect2d,
    val edge: Edge,
    val boundary: Double
) {
    enum class Edge { ABOVE, BELOW, LEADING, TRAILING }

    fun frameAt(progress: Double): Rect2d {
        val scale = max(0.0, MENU_INITIAL_SCALE + (1.0 - MENU_INITIAL_SCALE) * progress)
        val w = frame.width * scale
        val h = frame.height * scale
        val fraction = max(0.0, progress)
        var cx = source.midX + (frame.midX - source.midX) * fraction
        var cy = source.midY + (frame.midY - source.midY) * fraction
        when (edge) {
            Edge.ABOVE -> cy = boundary - h / 2.0
            Edge.BELOW -> cy = boundary + h / 2.0
            Edge.LEADING -> cx = boundary - w / 2.0
            Edge.TRAILING -> cx = boundary + w / 2.0
        }
        return Rect2d(cx - w / 2.0, cy - h / 2.0, w, h)
    }

    companion object {
        const val SOURCE_GAP: Double = 12.0
        const val SUBMENU_OVERLAP: Double = 8.0
        const val MENU_INITIAL_SCALE: Double = 0.1

        fun root(source: Rect2d, width: Double, height: Double, bounds: Rect2d, preferredEdge: Edge): AnchoredMenuPlacement {
            val edges = listOf(preferredEdge) + Edge.entries.filter { it != preferredEdge }
            var best = adjacent(source, width, height, bounds, preferredEdge, SOURCE_GAP)
            for (edge in edges) {
                val candidate = adjacent(source, width, height, bounds, edge, SOURCE_GAP)
                if (bounds.contains(candidate.frame)) return candidate
                val candArea = candidate.frame.intersection(bounds)?.area ?: 0.0
                val bestArea = best.frame.intersection(bounds)?.area ?: 0.0
                if (candArea > bestArea) best = candidate
            }
            return best
        }

        fun submenu(source: Rect2d, parent: Rect2d, width: Double, height: Double, bounds: Rect2d): AnchoredMenuPlacement {
            val leadingRoom = parent.minX - bounds.minX + SUBMENU_OVERLAP
            val trailingRoom = bounds.maxX - parent.maxX + SUBMENU_OVERLAP
            val edge = if (trailingRoom >= width || trailingRoom >= leadingRoom) Edge.TRAILING else Edge.LEADING
            val boundary = if (edge == Edge.LEADING) parent.minX + SUBMENU_OVERLAP else parent.maxX - SUBMENU_OVERLAP
            val bottom = if (height > parent.height) min(parent.maxY, bounds.maxY) else bounds.maxY
            val ox = if (edge == Edge.LEADING) boundary - width else boundary
            val oy = clamp(source.midY - height / 2.0, bounds.minY, bottom - height)
            return AnchoredMenuPlacement(Rect2d(ox, oy, width, height), source, edge, boundary)
        }

        private fun adjacent(source: Rect2d, width: Double, height: Double, bounds: Rect2d, edge: Edge, gap: Double): AnchoredMenuPlacement {
            var ox = clamp(source.midX - width / 2.0, bounds.minX, bounds.maxX - width)
            var oy = clamp(source.midY - height / 2.0, bounds.minY, bounds.maxY - height)
            val boundary: Double
            when (edge) {
                Edge.ABOVE -> {
                    boundary = source.minY - gap
                    oy = boundary - height
                }
                Edge.BELOW -> {
                    boundary = source.maxY + gap
                    oy = boundary
                }
                Edge.LEADING -> {
                    boundary = source.minX - gap
                    ox = boundary - width
                }
                Edge.TRAILING -> {
                    boundary = source.maxX + gap
                    ox = boundary
                }
            }
            return AnchoredMenuPlacement(Rect2d(ox, oy, width, height), source, edge, boundary)
        }

        private fun clamp(value: Double, lower: Double, upper: Double): Double =
            min(max(value, lower), max(lower, upper))
    }
}

class AnchoredMenuPresentation {
    class Panel(
        val id: UUID = UUID.randomUUID(),
        val key: String,
        val source: Rect2d,
        val onDismiss: () -> Unit = {}
    ) {
        var isPresented: Boolean = true
    }

    var root: Panel? = null
        private set
    var child: Panel? = null
        private set

    val isActive: Boolean get() = root != null
    val isPresented: Boolean get() = root?.isPresented == true
    val selectedSubmenu: String? get() = if (child?.isPresented == true) child?.key else null

    fun present(key: String, source: Rect2d = Rect2d.ZERO, onDismiss: () -> Unit = {}) {
        root = Panel(key = key, source = source, onDismiss = onDismiss)
        child = null
    }

    fun presentSubmenu(key: String, source: Rect2d = Rect2d.ZERO) {
        if (root?.isPresented != true) return
        if (child != null) {
            child?.isPresented = false
            return
        }
        child = Panel(key = key, source = source)
    }

    fun dismiss() {
        child?.isPresented = false
        root?.isPresented = false
    }

    fun reset() {
        val cb = root?.onDismiss
        root = null
        child = null
        cb?.invoke()
    }

    fun finished(id: UUID) {
        if (child?.id == id) child = null
        if (root?.id == id) reset()
    }
}

enum class PanoramaInteractionCoverage {
    FRONT_180,
    FULL_360
}

data class DockedInteractionSurfaceSpec(
    val widthMeters: Float,
    val heightMeters: Float,
    val thicknessMeters: Float,
    val frontOffsetMeters: Float
)

data class PanoramaInteractionPanelSpec(
    val name: String,
    val position: Vec3f,
    val rotationAxis: Vec3f,
    val rotationAngleRadians: Float,
    val size: Vec3f
)

object ImmersiveVideoInteractionSurfaceGeometry {
    const val DOCKED_THICKNESS_METERS: Float = 0.02f
    const val DOCKED_FRONT_OFFSET_METERS: Float = 0.02f
    const val PANORAMA_PANEL_THICKNESS_METERS: Float = 0.05f
    const val PANORAMA_MIN_SHELL_RADIUS_METERS: Float = 2.0f
    const val PANORAMA_MAX_SHELL_RADIUS_METERS: Float = 8.0f

    fun dockedBox(widthMeters: Float, heightMeters: Float): DockedInteractionSurfaceSpec {
        val safeWidth = if (widthMeters.isFinite() && widthMeters > 0f) widthMeters.coerceIn(0.1f, 40.0f) else 16.0f / 9.0f
        val safeHeight = if (heightMeters.isFinite() && heightMeters > 0f) heightMeters.coerceIn(0.1f, 25.0f) else 1.0f
        return DockedInteractionSurfaceSpec(
            widthMeters = safeWidth,
            heightMeters = safeHeight,
            thicknessMeters = DOCKED_THICKNESS_METERS,
            frontOffsetMeters = DOCKED_FRONT_OFFSET_METERS
        )
    }

    fun panoramaCoverage(pictureFormat: VideoPictureFormat): PanoramaInteractionCoverage {
        return when (pictureFormat.projectionKind) {
            VideoProjectionKind.VR180 -> PanoramaInteractionCoverage.FRONT_180
            VideoProjectionKind.CUSTOM_ANGLE ->
                if (pictureFormat.horizontalFieldOfViewDegrees <= 180) {
                    PanoramaInteractionCoverage.FRONT_180
                } else {
                    PanoramaInteractionCoverage.FULL_360
                }
            VideoProjectionKind.RECTANGULAR,
            VideoProjectionKind.EQUIRECTANGULAR360 -> PanoramaInteractionCoverage.FULL_360
        }
    }

    fun panoramaShellRadius(domeRadiusMeters: Float): Float {
        val candidate = if (domeRadiusMeters.isFinite()) domeRadiusMeters - 0.5f else PANORAMA_MAX_SHELL_RADIUS_METERS
        return candidate.coerceIn(PANORAMA_MIN_SHELL_RADIUS_METERS, PANORAMA_MAX_SHELL_RADIUS_METERS)
    }

    fun panoramaPanels(
        coverage: PanoramaInteractionCoverage,
        shellRadiusMeters: Float
    ): List<PanoramaInteractionPanelSpec> {
        val d = shellRadiusMeters.coerceIn(PANORAMA_MIN_SHELL_RADIUS_METERS, PANORAMA_MAX_SHELL_RADIUS_METERS)
        val extent = d * 2.0f
        val thickness = PANORAMA_PANEL_THICKNESS_METERS
        val halfPi = (PI * 0.5).toFloat()
        val yAxis = Vec3f(0f, 1f, 0f)
        val xAxis = Vec3f(1f, 0f, 0f)
        return when (coverage) {
            PanoramaInteractionCoverage.FRONT_180 -> listOf(
                PanoramaInteractionPanelSpec("front", Vec3f(0f, 0f, -d), yAxis, 0f, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("left-front", Vec3f(-d, 0f, -d * 0.5f), yAxis, halfPi, Vec3f(d, extent, thickness)),
                PanoramaInteractionPanelSpec("right-front", Vec3f(d, 0f, -d * 0.5f), yAxis, halfPi, Vec3f(d, extent, thickness)),
                PanoramaInteractionPanelSpec("ceiling-front", Vec3f(0f, d, -d * 0.5f), xAxis, halfPi, Vec3f(extent, d, thickness)),
                PanoramaInteractionPanelSpec("floor-front", Vec3f(0f, -d, -d * 0.5f), xAxis, halfPi, Vec3f(extent, d, thickness))
            )
            PanoramaInteractionCoverage.FULL_360 -> listOf(
                PanoramaInteractionPanelSpec("front", Vec3f(0f, 0f, -d), yAxis, 0f, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("back", Vec3f(0f, 0f, d), yAxis, 0f, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("left", Vec3f(-d, 0f, 0f), yAxis, halfPi, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("right", Vec3f(d, 0f, 0f), yAxis, halfPi, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("ceiling", Vec3f(0f, d, 0f), xAxis, halfPi, Vec3f(extent, extent, thickness)),
                PanoramaInteractionPanelSpec("floor", Vec3f(0f, -d, 0f), xAxis, halfPi, Vec3f(extent, extent, thickness))
            )
        }
    }
}
