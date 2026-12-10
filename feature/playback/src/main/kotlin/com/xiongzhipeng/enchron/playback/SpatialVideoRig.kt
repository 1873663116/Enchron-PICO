package com.xiongzhipeng.enchron.playback

import android.graphics.Bitmap
import android.os.Looper
import android.view.Choreographer
import com.pico.spatial.core.ecs.CollisionComponent
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.InteractableComponent
import com.pico.spatial.core.ecs.PortalComponent
import com.pico.spatial.core.ecs.PortalWorldComponent
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.OpacityControllerComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.PhysicsMaterialResource
import com.pico.spatial.core.ecs.resource.PortalMaterial
import com.pico.spatial.core.ecs.resource.ShapeResource
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoBlurConfig
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.ecs.video.VideoTextureSampleMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.xiongzhipeng.enchron.designsystem.DesignTokens
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import com.xiongzhipeng.enchron.scene.quietroom.LoadedQuietRoomScene
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.LoadedTidalScene
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private const val PLAYER_EYE_HEIGHT_METERS = 1.6f

object RenderDiagnostics {
    @Volatile
    var lastRenderPath: String = "flat"
    @Volatile
    var lastContainerWidthPx: Int = 0
    @Volatile
    var lastContainerHeightPx: Int = 0
    @Volatile
    var lastAvailableWidthMeters: Float = 0f
    @Volatile
    var lastAvailableHeightMeters: Float = 0f
    @Volatile
    var lastSurfaceWidthMeters: Float = 0f
    @Volatile
    var lastSurfaceHeightMeters: Float = 0f
    @Volatile
    var lastSurfaceCenterZ: Float = 0f
}

object StagePoseMetrics {
    @Volatile
    var values: Map<String, Float> = emptyMap()
}

class SpatialVideoRig(
    private val widthPx: Int = 1920,
    private val heightPx: Int = 1080
) : AutoCloseable {

    val rootEntity: Entity = Entity()
    val screenEntity: Entity = Entity()
    val subtitleEntity: Entity = Entity()
    val interactionRootEntity: Entity = Entity()
    val surfaceRenderTexture: SurfaceRenderTexture = SurfaceRenderTexture(widthPx, heightPx, 0, 0L)

    private val interactionChildEntities: MutableList<Entity> = mutableListOf()
    private val interactionShapes: MutableList<ShapeResource> = mutableListOf()
    private val interactionPhysicsMaterials: MutableList<PhysicsMaterialResource> = mutableListOf()
    private var interactionConfigKey: String = ""

    init {
        rootEntity.addChild(interactionRootEntity)
    }

    private var videoMaterial: VideoMaterial? = null
    private var videoComponent: VideoComponent? = null
    private var subtitleMaterial: UnlitMaterial? = null
    private var lastSubtitleTexture: TextureResource? = null
    private var stageLightEntity: Entity? = null
    private var portalWorldEntity: Entity? = null
    private var portalApertureEntity: Entity? = null
    private var videoMesh: MeshResource? = null
    private var subtitleMesh: MeshResource? = null
    private var portalApertureMesh: MeshResource? = null
    private var portalMaterial: PortalMaterial? = null
    private var quietRoomScene: LoadedQuietRoomScene? = null
    private var tidalScene: LoadedTidalScene? = null
    private var activeEnvironment: CinemaEnvironmentId? = null
    @Volatile
    private var closed: Boolean = false
    private var lastSubtitleChangeId: Long = -1L
    private var pendingSubtitleFrame: SubtitleOverlayFrame? = null
    private var stagedScreenWidthMeters: Float = 0f
    private var frameChoreographer: Choreographer? = null
    private var lastFrameNanos: Long = 0L
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val scene = tidalScene
            if (scene == null || activeEnvironment != CinemaEnvironmentId.TIDAL) {
                stopFrameLoop()
                return
            }
            val previous = lastFrameNanos
            lastFrameNanos = frameTimeNanos
            if (previous != 0L) {
                val deltaSeconds = ((frameTimeNanos - previous) / 1_000_000_000.0).coerceIn(0.0, 0.25)
                runCatching { scene.advance(deltaSeconds) }
            }
            frameChoreographer?.postFrameCallback(this)
        }
    }

    fun configureForFlatWindow(aspectRatio: Float, pictureFormat: VideoPictureFormat) {
        val heightMeters = 0.54f
        val widthMeters = heightMeters * aspectRatio.coerceIn(0.5f, 3.0f)
        configureForFlatWindow(
            widthMeters = widthMeters,
            heightMeters = heightMeters,
            pictureFormat = pictureFormat
        )
    }

    fun configureForFlatWindow(
        widthMeters: Float,
        heightMeters: Float,
        pictureFormat: VideoPictureFormat,
        cornerRadiusMeters: Float = DesignTokens.Window.windowCornerRadiusMeters,
        centerOffset: Vector3 = Vector3(0f, 0f, 0f)
    ) {
        clearSceneAttachments()
        val safeW = widthMeters.coerceIn(0.05f, 4.0f)
        val safeH = heightMeters.coerceIn(0.05f, 2.4f)
        val safeCornerRadius = cornerRadiusMeters.coerceIn(0f, minOf(safeW, safeH) * 0.25f)
        val mesh = MeshResource.createVideoPanel(safeW, safeH, safeCornerRadius)
        attachVideoMesh(mesh, pictureFormat, enableBlurReflection = false)
        val surfaceZ = centerOffset.z + DesignTokens.Window.playerFlatDepthMeters
        setEntityPosition(screenEntity, centerOffset.x, centerOffset.y, surfaceZ)
        configureSubtitleQuad(
            safeW,
            safeH,
            centerOffset.x,
            centerOffset.y,
            centerOffset.z + DesignTokens.Window.playerFlatSubtitleDepthMeters
        )
        RenderDiagnostics.lastSurfaceWidthMeters = safeW
        RenderDiagnostics.lastSurfaceHeightMeters = safeH
        RenderDiagnostics.lastSurfaceCenterZ = surfaceZ
        RenderDiagnostics.lastRenderPath = "flat"
    }

    fun configureForPortalWindow(
        pictureFormat: VideoPictureFormat,
        widthMeters: Float,
        heightMeters: Float,
        cornerRadiusMeters: Float = DesignTokens.Window.windowCornerRadiusMeters,
        centerOffset: Vector3 = Vector3(0f, 0f, 0f)
    ) {
        if (!pictureFormat.projectionKind.isPanoramic) {
            configureForFlatWindow(
                widthMeters = widthMeters,
                heightMeters = heightMeters,
                pictureFormat = pictureFormat,
                centerOffset = centerOffset
            )
            return
        }
        clearSceneAttachments()
        val world = Entity()
        world.components.set(TransformComponent().apply {
            setPosition(Vector3(centerOffset.x, centerOffset.y, centerOffset.z))
        })
        world.components.set(PortalWorldComponent())
        val spanDegrees = pictureFormat.horizontalFieldOfViewDegrees.toFloat().coerceIn(30f, 360f)
        val sphereMesh = PanoramaMesh.create(
            radius = 4.0f,
            horizontalSpanDegrees = spanDegrees,
            name = "portal-panorama-$spanDegrees"
        )
        attachVideoMesh(sphereMesh, pictureFormat, enableBlurReflection = false, cullFront = false)
        setEntityPosition(screenEntity, 0f, 0f, 0f)
        screenEntity.removeFromParent()
        world.addChild(screenEntity)
        portalWorldEntity = world
        rootEntity.addChild(world)

        val aperture = Entity()
        val safeWidth = widthMeters.coerceIn(0.05f, 4.0f)
        val safeHeight = heightMeters.coerceIn(0.05f, 2.4f)
        val safeCornerRadius = cornerRadiusMeters.coerceIn(0f, minOf(safeWidth, safeHeight) * 0.25f)
        val apertureMesh = MeshResource.createVideoPanel(
            safeWidth,
            safeHeight,
            safeCornerRadius
        )
        portalApertureMesh?.let { runCatching { it.close() } }
        portalApertureMesh = apertureMesh
        portalMaterial?.let { runCatching { it.close() } }
        val pMat = PortalMaterial()
        portalMaterial = pMat
        aperture.components.set(ModelComponent(apertureMesh, pMat))
        aperture.components.set(PortalComponent(world, true, true, true, false))
        val apertureZ = centerOffset.z + DesignTokens.Window.playerPortalDepthMeters
        setEntityPosition(aperture, centerOffset.x, centerOffset.y, apertureZ)
        portalApertureEntity = aperture
        rootEntity.addChild(aperture)
        RenderDiagnostics.lastSurfaceWidthMeters = safeWidth
        RenderDiagnostics.lastSurfaceHeightMeters = safeHeight
        RenderDiagnostics.lastSurfaceCenterZ = apertureZ
        RenderDiagnostics.lastRenderPath = "panorama-${spanDegrees.toInt()}"
    }

    suspend fun configureForImmersiveStage(
        presentation: PlaybackPresentation,
        environment: CinemaEnvironmentId,
        appearance: EnvironmentAppearance,
        pictureFormat: VideoPictureFormat,
        reflectionLod: Float,
        reflectionGain: Float,
        aspectRatio: Float = 0f,
        stageDistanceMeters: Float = 0f,
        stageViewerHeightMeters: Float = 0f,
        stageElevationDegrees: Float = 0f,
        enableInteractionSurface: Boolean = true
    ) {
        if (closed) return
        if (presentation == PlaybackPresentation.PANORAMA || pictureFormat.projectionKind.isPanoramic) {
            clearSceneAttachments()
            val spanDegrees = pictureFormat.horizontalFieldOfViewDegrees.toFloat().coerceIn(30f, 360f)
            val domeRadius = if (spanDegrees < 360f) 8.0f else 10.0f
            val domeMesh = PanoramaMesh.create(
                radius = domeRadius,
                horizontalSpanDegrees = spanDegrees,
                name = "stage-panorama-$spanDegrees"
            )
            attachVideoMesh(domeMesh, pictureFormat, enableBlurReflection = false, cullFront = false)
            setEntityPosition(screenEntity, 0f, 1.5f, 0f)
            setEntityPosition(interactionRootEntity, 0f, 1.5f, 0f)
            setEntityRotation(interactionRootEntity, 0f)
            if (enableInteractionSurface) {
                configurePanoramaInteractionSurface(pictureFormat, domeRadius)
            } else {
                clearInteractionSurface()
            }
            RenderDiagnostics.lastRenderPath = "panorama-${spanDegrees.toInt()}"
            return
        }

        RenderDiagnostics.lastRenderPath = "stage"
        val needsSceneSwap = activeEnvironment != environment
        if (needsSceneSwap) {
            clearSceneAttachments()
            activeEnvironment = environment
            val prepared = EnvironmentSceneRepository.shared.takeOrLoad(environment, appearance)
            if (closed || !currentCoroutineContext().isActive) {
                if (prepared != null) {
                    EnvironmentSceneRepository.shared.returnPrepared(environment, prepared)
                }
                return
            }
            when (prepared) {
                is PreparedEnvironmentScene.QuietRoom -> {
                    val loaded = prepared.scene
                    quietRoomScene = loaded
                    runCatching { loaded.rootEntity.removeFromParent() }
                    rootEntity.addChild(loaded.rootEntity)
                    loaded.updateReflectionParameters(reflectionLod, reflectionGain)
                    val lightIntensity = when (environment) {
                        CinemaEnvironmentId.OCEAN -> if (appearance == EnvironmentAppearance.DARK) 0.50f else 0.90f
                        else -> 0.75f
                    }
                    addBalancedStageLight(intensity = lightIntensity)
                }
                is PreparedEnvironmentScene.Tidal -> {
                    val loaded = prepared.scene
                    tidalScene = loaded
                    runCatching { loaded.rootEntity.removeFromParent() }
                    rootEntity.addChild(loaded.rootEntity)
                    loaded.applyAppearance(appearance)
                    loaded.updateReflectionParameters(reflectionLod, reflectionGain)
                    startFrameLoop()
                    addBalancedStageLight(intensity = 0.70f)
                }
                null -> {
                    val lightIntensity = when (environment) {
                        CinemaEnvironmentId.TIDAL -> 0.70f
                        CinemaEnvironmentId.OCEAN -> if (appearance == EnvironmentAppearance.DARK) 0.50f else 0.90f
                        CinemaEnvironmentId.QUIET_ROOM -> 0.75f
                    }
                    addBalancedStageLight(intensity = lightIntensity)
                }
                else -> Unit
            }
        } else {
            quietRoomScene?.updateReflectionParameters(reflectionLod, reflectionGain)
            tidalScene?.applyAppearance(appearance)
            tidalScene?.updateReflectionParameters(reflectionLod, reflectionGain)
        }
        if (closed || !currentCoroutineContext().isActive) return

        val stage = stageSceneFor(environment)
        if (stage != null) {
            applyDockedStage(
                stage = stage,
                aspectRatio = aspectRatio,
                distanceMeters = stageDistanceMeters,
                viewerHeightMeters = stageViewerHeightMeters,
                elevationDegrees = stageElevationDegrees,
                pictureFormat = pictureFormat,
                enableInteractionSurface = enableInteractionSurface
            )
            return
        }

        val pose = restPoseFor(environment)
        val mesh = MeshResource.createVideoPanel(pose.widthMeters, pose.heightMeters, 0.0f)
        attachVideoMesh(mesh, pictureFormat, enableBlurReflection = true)
        setEntityPosition(
            screenEntity,
            pose.positionMeters.x,
            pose.positionMeters.y,
            pose.positionMeters.z
        )
        setEntityPosition(
            interactionRootEntity,
            pose.positionMeters.x,
            pose.positionMeters.y,
            pose.positionMeters.z
        )
        setEntityRotation(interactionRootEntity, 0f)
        if (enableInteractionSurface) {
            configureDockedInteractionSurface(pose.widthMeters, pose.heightMeters)
        } else {
            clearInteractionSurface()
        }
        configureSubtitleQuad(
            width = pose.widthMeters,
            height = pose.heightMeters,
            x = pose.positionMeters.x,
            y = pose.positionMeters.y,
            z = pose.positionMeters.z + 0.04f
        )
    }

    private fun applyDockedStage(
        stage: StageScene,
        aspectRatio: Float,
        distanceMeters: Float,
        viewerHeightMeters: Float,
        elevationDegrees: Float,
        pictureFormat: VideoPictureFormat,
        enableInteractionSurface: Boolean
    ) {
        val ratio = if (aspectRatio > 0.2f && aspectRatio < 5f) aspectRatio else 16f / 9f
        val halfHeight = stage.heightMeters * 0.5f
        val halfWidth = halfHeight * ratio
        val restDistance = -stage.centerMeters.z
        val distance = if (distanceMeters > 0f) distanceMeters else restDistance
        val theta = Math.toRadians(elevationDegrees.toDouble()).toFloat()
        val sinTheta = sin(theta)
        val cosTheta = cos(theta)
        val lift = PLAYER_EYE_HEIGHT_METERS - stage.centerMeters.y - viewerHeightMeters
        val shiftZ = restDistance - distance
        val center = Vector3(
            stage.centerMeters.x,
            stage.centerMeters.y * cosTheta + distance * sinTheta + lift,
            stage.centerMeters.y * sinTheta - distance * cosTheta
        )
        val forward = Vector3(0f, -sinTheta, cosTheta)
        val roomPosition = Vector3(
            0f,
            -shiftZ * sinTheta + lift + stage.rootHeightMeters,
            shiftZ * cosTheta
        )

        if (abs(halfWidth * 2f - stagedScreenWidthMeters) > 1e-4f) {
            val mesh = MeshResource.createVideoPanel(halfWidth * 2f, halfHeight * 2f, 0.0f)
            attachVideoMesh(mesh, pictureFormat, enableBlurReflection = true)
            stagedScreenWidthMeters = halfWidth * 2f
        }
        setEntityPosition(screenEntity, center.x, center.y, center.z)
        setEntityRotation(screenEntity, theta)
        setEntityPosition(interactionRootEntity, center.x, center.y, center.z)
        setEntityRotation(interactionRootEntity, theta)
        if (enableInteractionSurface) {
            configureDockedInteractionSurface(halfWidth * 2f, halfHeight * 2f)
        } else {
            clearInteractionSurface()
        }
        setEntityPosition(stage.rootEntity, roomPosition.x, roomPosition.y, roomPosition.z)
        setEntityRotation(stage.rootEntity, theta)
        configureSubtitleQuad(
            width = halfWidth * 2f,
            height = halfHeight * 2f,
            x = center.x,
            y = center.y,
            z = center.z + 0.04f
        )
        val worldRotation = Quat(Vector3(1f, 0f, 0f), theta)
        val metrics = stage.applyScreen(
            center = center,
            forward = forward,
            halfWidth = halfWidth,
            halfHeight = halfHeight,
            rootWorldPosition = roomPosition,
            rootWorldRotation = worldRotation
        )
        StagePoseMetrics.values = metrics + mapOf(
            "screenCenterY" to center.y,
            "screenHalfWidth" to halfWidth,
            "screenHalfHeight" to halfHeight,
            "screenBottomY" to (center.y - halfHeight),
            "screenTopY" to (center.y + halfHeight),
            "roomPositionY" to roomPosition.y,
            "distanceMeters" to distance,
            "elevationDegrees" to elevationDegrees,
            "viewerHeightMeters" to viewerHeightMeters
        )
    }

    private interface StageScene {
        val rootEntity: Entity
        val centerMeters: Vector3
        val heightMeters: Float
        val rootHeightMeters: Float

        fun applyScreen(
            center: Vector3,
            forward: Vector3,
            halfWidth: Float,
            halfHeight: Float,
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float>
    }

    private class QuietRoomStageScene(private val scene: LoadedQuietRoomScene) : StageScene {
        override val rootEntity: Entity get() = scene.rootEntity
        override val centerMeters: Vector3 get() = scene.screen.centerMeters
        override val heightMeters: Float get() = scene.screen.heightMeters
        override val rootHeightMeters: Float get() = 0f

        override fun applyScreen(
            center: Vector3,
            forward: Vector3,
            halfWidth: Float,
            halfHeight: Float,
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float> {
            val glow = scene.updateScreen(center, forward, halfWidth, halfHeight)
            return mapOf(
                "floorY" to (rootWorldPosition.y + scene.floorOffsetY),
                "ceilingY" to (rootWorldPosition.y + scene.ceilingOffsetY),
                "glowScreenHalfWidth" to glow.screenHalfWidth,
                "glowSpillTopHalfWidth" to glow.spillTopHalfWidth,
                "glowAttenuationDistance" to glow.attenuationDistance,
                "glowRoomHalfWidth" to glow.roomHalfWidth
            )
        }
    }

    private class TidalStageScene(private val scene: LoadedTidalScene) : StageScene {
        override val rootEntity: Entity get() = scene.rootEntity
        override val centerMeters: Vector3 get() = scene.screenCenterMeters
        override val heightMeters: Float get() = scene.screenHeightMeters
        override val rootHeightMeters: Float get() = TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS

        override fun applyScreen(
            center: Vector3,
            forward: Vector3,
            halfWidth: Float,
            halfHeight: Float,
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float> {
            scene.updateScreen(
                center = center,
                forward = forward,
                halfWidth = halfWidth,
                halfHeight = halfHeight,
                hasScreen = true,
                rootWorldPosition = rootWorldPosition,
                rootWorldRotation = rootWorldRotation
            )
            return mapOf(
                "sceneRootHeight" to TidalEnvironmentDescriptor.ROOT_HEIGHT_METERS,
                "debrisMembers" to (scene.runtime?.debrisMemberCount ?: 0).toFloat(),
                "debrisClassRoots" to (scene.runtime?.debrisClassRootCount ?: 0).toFloat()
            )
        }
    }

    private fun stageSceneFor(environment: CinemaEnvironmentId): StageScene? = when (environment) {
        CinemaEnvironmentId.TIDAL -> tidalScene?.let { TidalStageScene(it) }
        CinemaEnvironmentId.QUIET_ROOM, CinemaEnvironmentId.OCEAN -> quietRoomScene?.let { QuietRoomStageScene(it) }
    }

    private fun setEntityRotation(entity: Entity, radians: Float) {
        val tc = entity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
            entity.components.set(it)
        }
        tc.setQuaternion(Quat(Vector3(1f, 0f, 0f), radians))
    }

    private fun startFrameLoop() {
        if (tidalScene == null) return
        if (frameChoreographer != null) return
        val looper = runCatching { Looper.myLooper() }.getOrNull() ?: return
        val choreographer = runCatching { Choreographer.getInstance() }.getOrNull() ?: return
        lastFrameNanos = 0L
        frameChoreographer = choreographer
        runCatching { choreographer.postFrameCallback(frameCallback) }
    }

    private fun stopFrameLoop() {
        frameChoreographer?.let { choreographer ->
            runCatching { choreographer.removeFrameCallback(frameCallback) }
        }
        frameChoreographer = null
        lastFrameNanos = 0L
    }

    fun updateSubtitleOverlay(frame: SubtitleOverlayFrame?) {
        pendingSubtitleFrame = frame
        val mat = subtitleMaterial ?: return
        if (frame == null) {
            if (lastSubtitleChangeId != 0L) {
                lastSubtitleChangeId = 0L
                val mc = subtitleEntity.components.get(ModelComponent::class.java)
                if (mc != null) {
                    mc.isVisible = false
                }
            }
            return
        }
        if (frame.changeId == lastSubtitleChangeId) return
        lastSubtitleChangeId = frame.changeId
        runCatching {
            val bitmap = Bitmap.createBitmap(frame.canvasWidth, frame.canvasHeight, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(frame.rgbaBytes))
            val tex = TextureResource.create(bitmap)
            mat.setBaseColorTexture(tex)
            lastSubtitleTexture?.close()
            lastSubtitleTexture = tex
            bitmap.recycle()
            subtitleEntity.components.get(ModelComponent::class.java)?.let { it.isVisible = true }
            Unit
        }
    }

    @Volatile
    private var currentScreenOpacity: Float = 1f

    fun setScreenOpacity(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        currentScreenOpacity = clamped
        runCatching {
            val comp = screenEntity.components.get(OpacityControllerComponent::class.java)
            if (comp != null) {
                comp.opacity = clamped
            } else {
                screenEntity.components.set(OpacityControllerComponent(clamped))
            }
        }
        runCatching {
            val subComp = subtitleEntity.components.get(OpacityControllerComponent::class.java)
            if (subComp != null) {
                subComp.opacity = clamped
            } else {
                subtitleEntity.components.set(OpacityControllerComponent(clamped))
            }
        }
    }

    suspend fun animateScreenOpacity(targetOpacity: Float, durationMs: Long) {
        val target = targetOpacity.coerceIn(0f, 1f)
        val start = currentScreenOpacity
        if (durationMs <= 0L || abs(target - start) < 0.0005f) {
            setScreenOpacity(target)
            return
        }
        val startNs = System.nanoTime()
        val durationNs = durationMs * 1_000_000.0
        while (currentCoroutineContext().isActive && !closed) {
            val elapsedNs = (System.nanoTime() - startNs).coerceAtLeast(0L)
            val linear = (elapsedNs / durationNs).coerceIn(0.0, 1.0).toFloat()
            val eased = linear * linear * (3f - 2f * linear)
            setScreenOpacity(start + (target - start) * eased)
            if (linear >= 1f) break
            delay(16L)
        }
        if (!closed) {
            setScreenOpacity(target)
        }
    }

    fun clearSceneLightSpill() {
        quietRoomScene?.let { runCatching { it.clearScreen() } }
        tidalScene?.let { runCatching { it.clearScreen() } }
    }

    fun acquireSurface(): android.view.Surface? = surfaceRenderTexture.acquireSurface()

    private fun attachVideoMesh(
        mesh: MeshResource,
        pictureFormat: VideoPictureFormat,
        enableBlurReflection: Boolean,
        cullFront: Boolean = false
    ) {
        val dimMode = when (pictureFormat.viewPackingKind) {
            VideoViewPackingKind.SIDE_BY_SIDE -> VideoDimensionMode.SIDE_BY_SIDE
            VideoViewPackingKind.TOP_AND_BOTTOM -> VideoDimensionMode.TOP_AND_DOWN
            VideoViewPackingKind.MONO -> VideoDimensionMode.MONO
        }
        val culling = if (cullFront) MaterialCullingMode.FRONT else MaterialCullingMode.NONE
        val mat = videoMaterial ?: VideoMaterial(
            BlendingMode.OPAQUE,
            dimMode,
            culling,
            Color4(0f, 0f, 0f, 1f)
        ).also {
            it.bindSurfaceRenderTexture(surfaceRenderTexture)
            videoMaterial = it
        }
        mat.setDimensionMode(dimMode)
        mat.setCullingMode(culling)

        val vc = videoComponent ?: VideoComponent(mesh, mat).also {
            videoComponent = it
            screenEntity.components.set(it)
            rootEntity.addChild(screenEntity)
        }
        val previousMesh = videoMesh
        vc.setMesh(mesh)
        vc.setMaterial(mat)
        videoMesh = mesh
        if (previousMesh !== null && previousMesh !== mesh) {
            runCatching { previousMesh.close() }
        }
        vc.setDisplayMode(if (dimMode == VideoDimensionMode.MONO) DisplayMode.MONO else DisplayMode.STEREO)
        if (enableBlurReflection) {
            vc.setTextureSampleMode(VideoTextureSampleMode.RAW_AND_BLURRED)
            vc.setTextureSampleName("MainVideo")
            vc.setVideoBlurConfig(VideoBlurConfig(true, 128, 72, 1))
        } else {
            vc.setTextureSampleMode(VideoTextureSampleMode.NONE)
        }
    }

    private fun configureSubtitleQuad(width: Float, height: Float, x: Float, y: Float, z: Float) {
        val mat = subtitleMaterial ?: UnlitMaterial.create(BlendingMode.TRANSPARENT).also {
            it.setDepthWrite(false)
            it.setDepthTest(false)
            subtitleMaterial = it
        }
        val mesh = MeshResource.createPlane(width, height, 0f)
        val previousMesh = subtitleMesh
        subtitleMesh = mesh
        if (previousMesh !== null) {
            runCatching { previousMesh.close() }
        }
        val mc = ModelComponent(mesh, mat)
        mc.isVisible = lastSubtitleTexture != null && lastSubtitleChangeId > 0L
        subtitleEntity.components.set(mc)
        setEntityPosition(subtitleEntity, x, y, z)
        if (subtitleEntity.getParent() !== rootEntity) {
            runCatching { subtitleEntity.removeFromParent() }
            rootEntity.addChild(subtitleEntity)
        }
        val pending = pendingSubtitleFrame
        if (pending != null && pending.changeId != lastSubtitleChangeId) {
            updateSubtitleOverlay(pending)
        }
    }

    private fun addBalancedStageLight(intensity: Float) {
        stageLightEntity?.removeFromParent()
        val lightEntity = Entity()
        lightEntity.components.set(DirectionalLightComponent(Color4(1f, 1f, 1f, 1f), intensity))
        setEntityPosition(lightEntity, 0f, 5f, 2f)
        stageLightEntity = lightEntity
        rootEntity.addChild(lightEntity)
    }

    private fun setEntityPosition(entity: Entity, x: Float, y: Float, z: Float) {
        val tc = entity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
            entity.components.set(it)
        }
        tc.setPosition(Vector3(x, y, z))
    }

    private fun restPoseFor(environment: CinemaEnvironmentId): EnvironmentScreenRestPose {
        return when (environment) {
            CinemaEnvironmentId.QUIET_ROOM -> QuietRoomEnvironmentDescriptor.screenRestPose
            CinemaEnvironmentId.OCEAN -> QuietRoomEnvironmentDescriptor.screenRestPose
            CinemaEnvironmentId.TIDAL -> TidalEnvironmentDescriptor.screenRestPose
        }
    }

    private fun configureDockedInteractionSurface(widthMeters: Float, heightMeters: Float) {
        val spec = ImmersiveVideoInteractionSurfaceGeometry.dockedBox(widthMeters, heightMeters)
        val key = "docked:${(spec.widthMeters * 1000f).toInt()}x${(spec.heightMeters * 1000f).toInt()}"
        if (interactionConfigKey == key && interactionChildEntities.isNotEmpty()) return
        clearInteractionSurface()
        val shape = ShapeResource.createBox(
            Vector3(spec.widthMeters, spec.heightMeters, spec.thicknessMeters)
        )
        val material = PhysicsMaterialResource()
        val panel = Entity()
        panel.components.set(
            TransformComponent().apply {
                setPosition(Vector3(0f, 0f, spec.frontOffsetMeters))
            }
        )
        panel.components.set(
            CollisionComponent(
                collisionShape = listOf(shape),
                physicsMaterial = material
            )
        )
        panel.components.set(InteractableComponent())
        interactionRootEntity.addChild(panel)
        interactionChildEntities.add(panel)
        interactionShapes.add(shape)
        interactionPhysicsMaterials.add(material)
        interactionConfigKey = key
    }

    private fun configurePanoramaInteractionSurface(
        pictureFormat: VideoPictureFormat,
        domeRadiusMeters: Float
    ) {
        val coverage = ImmersiveVideoInteractionSurfaceGeometry.panoramaCoverage(pictureFormat)
        val shellRadius = ImmersiveVideoInteractionSurfaceGeometry.panoramaShellRadius(domeRadiusMeters)
        val key = "panorama:${coverage.name}:${(shellRadius * 1000f).toInt()}"
        if (interactionConfigKey == key && interactionChildEntities.isNotEmpty()) return
        clearInteractionSurface()
        val panels = ImmersiveVideoInteractionSurfaceGeometry.panoramaPanels(coverage, shellRadius)
        for (spec in panels) {
            val shape = ShapeResource.createBox(Vector3(spec.size.x, spec.size.y, spec.size.z))
            val material = PhysicsMaterialResource()
            val panel = Entity()
            panel.components.set(
                TransformComponent().apply {
                    setPosition(Vector3(spec.position.x, spec.position.y, spec.position.z))
                    if (spec.rotationAngleRadians != 0f) {
                        setQuaternion(
                            Quat(
                                Vector3(spec.rotationAxis.x, spec.rotationAxis.y, spec.rotationAxis.z),
                                spec.rotationAngleRadians
                            )
                        )
                    }
                }
            )
            panel.components.set(
                CollisionComponent(
                    collisionShape = listOf(shape),
                    physicsMaterial = material
                )
            )
            panel.components.set(InteractableComponent())
            interactionRootEntity.addChild(panel)
            interactionChildEntities.add(panel)
            interactionShapes.add(shape)
            interactionPhysicsMaterials.add(material)
        }
        interactionConfigKey = key
    }

    private fun clearInteractionSurface() {
        for (child in interactionChildEntities) {
            runCatching { child.removeFromParent() }
            runCatching { child.destroy(true) }
        }
        interactionChildEntities.clear()
        for (shape in interactionShapes) {
            runCatching { shape.close() }
        }
        interactionShapes.clear()
        for (material in interactionPhysicsMaterials) {
            runCatching { material.close() }
        }
        interactionPhysicsMaterials.clear()
        interactionConfigKey = ""
    }

    private fun clearSceneAttachments() {
        clearInteractionSurface()
        stopFrameLoop()
        quietRoomScene?.let { scene ->
            EnvironmentSceneRepository.shared.returnPrepared(
                CinemaEnvironmentId.QUIET_ROOM,
                PreparedEnvironmentScene.QuietRoom(scene)
            )
        }
        quietRoomScene = null
        stagedScreenWidthMeters = 0f
        tidalScene?.let { scene ->
            EnvironmentSceneRepository.shared.returnPrepared(
                CinemaEnvironmentId.TIDAL,
                PreparedEnvironmentScene.Tidal(scene)
            )
        }
        tidalScene = null
        stageLightEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        stageLightEntity = null
        portalApertureEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
        portalApertureEntity = null
        portalApertureMesh?.let { runCatching { it.close() } }
        portalApertureMesh = null
        portalMaterial?.let { runCatching { it.close() } }
        portalMaterial = null
        portalWorldEntity?.let { world ->
            if (screenEntity.getParent() === world) {
                runCatching { screenEntity.removeFromParent() }
                runCatching { rootEntity.addChild(screenEntity) }
            }
            runCatching { world.removeFromParent() }
            runCatching { world.destroy(true) }
        }
        portalWorldEntity = null
        activeEnvironment = null
        StagePoseMetrics.values = emptyMap()
    }

    override fun close() {
        closed = true
        clearSceneAttachments()
        videoMesh?.let { runCatching { it.close() } }
        videoMesh = null
        subtitleMesh?.let { runCatching { it.close() } }
        subtitleMesh = null
        portalApertureMesh?.let { runCatching { it.close() } }
        portalApertureMesh = null
        portalMaterial?.let { runCatching { it.close() } }
        portalMaterial = null
        lastSubtitleTexture?.let { runCatching { it.close() } }
        lastSubtitleTexture = null
        subtitleMaterial?.let { runCatching { it.close() } }
        subtitleMaterial = null
        videoMaterial?.let { runCatching { it.close() } }
        videoMaterial = null
        runCatching { interactionRootEntity.removeFromParent() }
        runCatching { interactionRootEntity.destroy(true) }
        runCatching { subtitleEntity.removeFromParent() }
        runCatching { subtitleEntity.destroy(true) }
        runCatching { screenEntity.removeFromParent() }
        runCatching { screenEntity.destroy(true) }
        runCatching { rootEntity.removeFromParent() }
        runCatching { rootEntity.destroy(true) }
        runCatching { surfaceRenderTexture.close() }
    }
}
