package com.xiongzhipeng.enchron.playback

import android.graphics.Bitmap
import android.os.Looper
import android.os.Trace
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
import com.pico.spatial.core.ecs.resource.TextureCreateOption
import com.pico.spatial.core.ecs.resource.TextureMipmapMode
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
import com.xiongzhipeng.enchron.environment.EnvironmentSceneCatalog
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Quat4f
import com.xiongzhipeng.enchron.environment.Vec2f
import com.xiongzhipeng.enchron.environment.Vec3f
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import com.xiongzhipeng.enchron.scene.quietroom.LoadedQuietRoomScene
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.LoadedTidalScene
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

private val PLAYBACK_RIG_TRACE_AVAILABLE: Boolean = try {
    Trace.isEnabled()
    true
} catch (_: Throwable) {
    false
}

private fun beginRigTrace(section: String) {
    if (PLAYBACK_RIG_TRACE_AVAILABLE) {
        Trace.beginSection(section)
    }
}

private fun endRigTrace() {
    if (PLAYBACK_RIG_TRACE_AVAILABLE) {
        Trace.endSection()
    }
}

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

data class DockedScreenPose(
    val center: Vector3,
    val forward: Vector3,
    val rotation: Quat,
    val widthMeters: Float,
    val heightMeters: Float
)

data class SpatialOverlayPose(
    val position: Vector3,
    val rotation: Quat,
    val scale: Float = 1f
)

internal data class SubtitleCropBounds(
    val x0: Int,
    val y0: Int,
    val x1: Int,
    val y1: Int,
    val canvasWidth: Int,
    val canvasHeight: Int
) {
    val cropWidth: Int get() = x1 - x0
    val cropHeight: Int get() = y1 - y0
    val fracWidth: Float get() = cropWidth.toFloat() / canvasWidth.toFloat()
    val fracHeight: Float get() = cropHeight.toFloat() / canvasHeight.toFloat()
    val offsetNormX: Float get() = ((x0 + x1) * 0.5f / canvasWidth.toFloat()) - 0.5f
    val offsetNormY: Float get() = 0.5f - ((y0 + y1) * 0.5f / canvasHeight.toFloat())
}

internal fun computeSubtitleCropBounds(
    rgbaBytes: ByteArray,
    canvasWidth: Int,
    canvasHeight: Int,
    padPx: Int = 2
): SubtitleCropBounds? {
    if (canvasWidth <= 0 || canvasHeight <= 0) return null
    val totalPixels = canvasWidth * canvasHeight
    if (rgbaBytes.size < totalPixels * 4) return null
    val ints = ByteBuffer.wrap(rgbaBytes, 0, totalPixels * 4)
        .order(ByteOrder.LITTLE_ENDIAN)
        .asIntBuffer()
    var minX = canvasWidth
    var minY = canvasHeight
    var maxX = -1
    var maxY = -1
    var idx = 0
    for (y in 0 until canvasHeight) {
        var rowMinX = -1
        var rowMaxX = -1
        val rowStart = idx
        for (x in 0 until canvasWidth) {
            if ((ints.get(rowStart + x) ushr 24) != 0) {
                if (rowMinX < 0) rowMinX = x
                rowMaxX = x
            }
        }
        if (rowMinX >= 0) {
            if (rowMinX < minX) minX = rowMinX
            if (rowMaxX > maxX) maxX = rowMaxX
            if (y < minY) minY = y
            maxY = y
        }
        idx += canvasWidth
    }
    if (maxX < minX || maxY < minY) return null
    val x0 = (minX - padPx).coerceAtLeast(0)
    val y0 = (minY - padPx).coerceAtLeast(0)
    val x1 = (maxX + 1 + padPx).coerceAtMost(canvasWidth)
    val y1 = (maxY + 1 + padPx).coerceAtMost(canvasHeight)
    return SubtitleCropBounds(
        x0 = x0,
        y0 = y0,
        x1 = x1,
        y1 = y1,
        canvasWidth = canvasWidth,
        canvasHeight = canvasHeight
    )
}

internal fun extractCroppedSubtitleBytes(
    rgbaBytes: ByteArray,
    bounds: SubtitleCropBounds
): ByteArray {
    if (bounds.x0 == 0 && bounds.y0 == 0 &&
        bounds.cropWidth == bounds.canvasWidth && bounds.cropHeight == bounds.canvasHeight
    ) {
        return rgbaBytes
    }
    val rowBytes = bounds.cropWidth * 4
    val srcStride = bounds.canvasWidth * 4
    val out = ByteArray(rowBytes * bounds.cropHeight)
    var srcOffset = (bounds.y0 * bounds.canvasWidth + bounds.x0) * 4
    var dstOffset = 0
    for (row in 0 until bounds.cropHeight) {
        System.arraycopy(rgbaBytes, srcOffset, out, dstOffset, rowBytes)
        srcOffset += srcStride
        dstOffset += rowBytes
    }
    return out
}

private sealed interface PreparedSubtitleUpload {
    data object Empty : PreparedSubtitleUpload
    data class Cropped(
        val bounds: SubtitleCropBounds,
        val bitmap: Bitmap?,
        val texture: TextureResource?
    ) : PreparedSubtitleUpload
}

class SpatialVideoRig(
    private val widthPx: Int = 1920,
    private val heightPx: Int = 1080
) : AutoCloseable {

    val rootEntity: Entity = Entity()
    val screenEntity: Entity = Entity()
    val subtitleEntity: Entity = Entity()
    val interactionRootEntity: Entity = Entity()
    var surfaceRenderTexture: SurfaceRenderTexture = SurfaceRenderTexture(widthPx, heightPx, 0, 0L)
        private set
    @Volatile
    var activeDockedScreenPose: DockedScreenPose? = null
        private set
    @Volatile
    var dockedLoadingAnchorPose: SpatialOverlayPose? = null
        private set

    private val interactionChildEntities: MutableList<Entity> = mutableListOf()
    private val interactionShapes: MutableList<ShapeResource> = mutableListOf()
    private val interactionPhysicsMaterials: MutableList<PhysicsMaterialResource> = mutableListOf()
    private var interactionConfigKey: String = ""
    private val surfaceRegistered = AtomicBoolean(true)

    init {
        liveSurfaces.incrementAndGet()
        rootEntity.addChild(interactionRootEntity)
    }

    private var videoMaterial: VideoMaterial? = null
    private var videoComponent: VideoComponent? = null
    private var acquiredSurface: android.view.Surface? = null
    private var boundSurfaceGeneration: Long = -1L
    private var subtitleMaterial: UnlitMaterial? = null
    private var lastSubtitleTexture: TextureResource? = null
    private var stageLightEntity: Entity? = null
    private var portalWorldEntity: Entity? = null
    private var portalApertureEntity: Entity? = null
    private var videoMesh: MeshResource? = null
    private var cachedFlatPanelKey: String = ""
    private var cachedFlatPanelMesh: MeshResource? = null
    private var cachedPortalApertureKey: String = ""
    private val cachedPanoramaMeshes = HashMap<String, MeshResource>()
    private var subtitleMesh: MeshResource? = null
    private var portalApertureMesh: MeshResource? = null
    private var portalMaterial: PortalMaterial? = null
    private var quietRoomScene: LoadedQuietRoomScene? = null
    private var tidalScene: LoadedTidalScene? = null
    private var activeEnvironment: CinemaEnvironmentId? = null
    @Volatile
    private var closed: Boolean = false
    private var lastSubtitleChangeId: Long = -1L
    @Volatile
    private var pendingSubtitleFrame: SubtitleOverlayFrame? = null
    private val rigAsyncScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var subtitleBaseWidth: Float = 1f
    private var subtitleBaseHeight: Float = 1f
    private var subtitleBaseX: Float = 0f
    private var subtitleBaseY: Float = 0f
    private var subtitleBaseZ: Float = 0f
    private var subtitleBaseRotation: Quat = Quat(0f, 0f, 0f, 1f)
    private var lastSubtitleCropBounds: SubtitleCropBounds? = null
    private var stagedScreenWidthMeters: Float = 0f
    private var blurReflectionEnabled: Boolean = false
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
        activeDockedScreenPose = null
        dockedLoadingAnchorPose = null
        clearSceneAttachments()
        val safeW = widthMeters.coerceIn(0.05f, 4.0f)
        val safeH = heightMeters.coerceIn(0.05f, 2.4f)
        val safeCornerRadius = cornerRadiusMeters.coerceIn(0f, minOf(safeW, safeH) * 0.25f)
        val panelKey = "${(safeW * 10000f).toInt()}:${(safeH * 10000f).toInt()}:${(safeCornerRadius * 10000f).toInt()}"
        var unattachedPrevFlat: MeshResource? = null
        val mesh = if (cachedFlatPanelKey == panelKey && cachedFlatPanelMesh != null) {
            cachedFlatPanelMesh!!
        } else {
            val prevFlat = cachedFlatPanelMesh
            val created = MeshResource.createVideoPanel(safeW, safeH, safeCornerRadius).apply { toGlobal() }
            cachedFlatPanelKey = panelKey
            cachedFlatPanelMesh = created
            if (prevFlat != null && prevFlat !== videoMesh) {
                unattachedPrevFlat = prevFlat
            }
            created
        }
        attachVideoMesh(mesh, pictureFormat, enableBlurReflection = false)
        unattachedPrevFlat?.let { stale ->
            disposalScope.launch {
                runCatching { stale.close() }
            }
        }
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
        clearSceneAttachments(keepPortal = true)
        val world = portalWorldEntity ?: Entity().also { createdWorld ->
            createdWorld.components.set(PortalWorldComponent())
            portalWorldEntity = createdWorld
            rootEntity.addChild(createdWorld)
        }
        setEntityPosition(world, centerOffset.x, centerOffset.y, centerOffset.z)
        val spanDegrees = pictureFormat.horizontalFieldOfViewDegrees.toFloat().coerceIn(30f, 360f)
        val panoKey = "portal:${(spanDegrees * 10f).toInt()}"
        val sphereMesh = cachedPanoramaMeshes.getOrPut(panoKey) {
            PanoramaMesh.create(
                radius = 4.0f,
                horizontalSpanDegrees = spanDegrees,
                name = "portal-panorama-$spanDegrees"
            ).apply { toGlobal() }
        }
        attachVideoMesh(sphereMesh, pictureFormat, enableBlurReflection = false, cullFront = false)
        setEntityPosition(screenEntity, 0f, 0f, 0f)
        if (screenEntity.getParent() !== world) {
            runCatching { screenEntity.removeFromParent() }
            world.addChild(screenEntity)
        }

        val safeWidth = widthMeters.coerceIn(0.05f, 4.0f)
        val safeHeight = heightMeters.coerceIn(0.05f, 2.4f)
        val safeCornerRadius = cornerRadiusMeters.coerceIn(0f, minOf(safeWidth, safeHeight) * 0.25f)
        val apertureKey = "${(safeWidth * 10000f).toInt()}:${(safeHeight * 10000f).toInt()}:${(safeCornerRadius * 10000f).toInt()}"
        var replacedApertureMesh: MeshResource? = null
        val apertureMesh = if (cachedPortalApertureKey == apertureKey && portalApertureMesh != null) {
            portalApertureMesh!!
        } else {
            replacedApertureMesh = portalApertureMesh
            val created = MeshResource.createVideoPanel(
                safeWidth,
                safeHeight,
                safeCornerRadius
            ).apply { toGlobal() }
            cachedPortalApertureKey = apertureKey
            portalApertureMesh = created
            created
        }
        val pMat = portalMaterial ?: PortalMaterial().apply { toGlobal() }.also { portalMaterial = it }
        val aperture = portalApertureEntity ?: Entity().also { createdAperture ->
            createdAperture.components.set(ModelComponent(apertureMesh, pMat))
            createdAperture.components.set(PortalComponent(world, true, true, true, false))
            portalApertureEntity = createdAperture
            rootEntity.addChild(createdAperture)
        }
        aperture.components.get(ModelComponent::class.java)?.let { mc ->
            if (mc.mesh !== apertureMesh) {
                mc.mesh = apertureMesh
            }
        } ?: aperture.components.set(ModelComponent(apertureMesh, pMat))
        replacedApertureMesh?.let { oldMesh ->
            if (oldMesh !== apertureMesh) {
                disposalScope.launch {
                    runCatching { oldMesh.close() }
                }
            }
        }
        val apertureZ = centerOffset.z + DesignTokens.Window.playerPortalDepthMeters
        setEntityPosition(aperture, centerOffset.x, centerOffset.y, apertureZ)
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
        enableInteractionSurface: Boolean = true,
        showVideoScreen: Boolean = true
    ) {
        if (closed) return
        if (showVideoScreen && (presentation == PlaybackPresentation.PANORAMA || pictureFormat.projectionKind.isPanoramic)) {
            activeDockedScreenPose = null
            clearSceneAttachments()
            val spanDegrees = pictureFormat.horizontalFieldOfViewDegrees.toFloat().coerceIn(30f, 360f)
            val domeRadius = if (spanDegrees < 360f) 8.0f else 10.0f
            val panoKey = "stage:${(domeRadius * 10f).toInt()}:${(spanDegrees * 10f).toInt()}"
            val domeMesh = cachedPanoramaMeshes.getOrPut(panoKey) {
                PanoramaMesh.create(
                    radius = domeRadius,
                    horizontalSpanDegrees = spanDegrees,
                    name = "stage-panorama-$spanDegrees"
                ).apply { toGlobal() }
            }
            attachVideoMesh(domeMesh, pictureFormat, enableBlurReflection = false, cullFront = false)
            dockedLoadingAnchorPose = null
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
                enableInteractionSurface = enableInteractionSurface,
                showVideoScreen = showVideoScreen
            )
            return
        }

        if (!showVideoScreen) {
            detachVideoScreen()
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
        activeDockedScreenPose = DockedScreenPose(
            center = Vector3(pose.positionMeters.x, pose.positionMeters.y, pose.positionMeters.z),
            forward = Vector3(0f, 0f, 1f),
            rotation = Quat(0f, 0f, 0f, 1f),
            widthMeters = pose.widthMeters,
            heightMeters = pose.heightMeters
        )
        val dockedDistance = abs(pose.positionMeters.z).coerceAtLeast(1.8f)
        dockedLoadingAnchorPose = SpatialOverlayPose(
            position = Vector3(
                pose.positionMeters.x,
                pose.positionMeters.y,
                pose.positionMeters.z + 0.05f
            ),
            rotation = Quat(0f, 0f, 0f, 1f),
            scale = (dockedDistance / 1.8f).coerceIn(1f, 10f)
        )
    }

    private fun applyDockedStage(
        stage: StageScene,
        aspectRatio: Float,
        distanceMeters: Float,
        viewerHeightMeters: Float,
        elevationDegrees: Float,
        pictureFormat: VideoPictureFormat,
        enableInteractionSurface: Boolean,
        showVideoScreen: Boolean
    ) {
        if (!showVideoScreen) {
            val roomPosition = stage.rootAuthoredPosition
            val worldRotation = stage.rootAuthoredOrientation
            setEntityPosition(stage.rootEntity, roomPosition.x, roomPosition.y, roomPosition.z)
            setEntityQuaternion(stage.rootEntity, worldRotation)
            detachVideoScreen()
            val metrics = stage.clearScreen(
                rootWorldPosition = roomPosition,
                rootWorldRotation = worldRotation
            )
            StagePoseMetrics.values = metrics + mapOf(
                "roomPositionX" to roomPosition.x,
                "roomPositionY" to roomPosition.y,
                "roomPositionZ" to roomPosition.z,
                "distanceMeters" to distanceMeters,
                "elevationDegrees" to elevationDegrees,
                "viewerHeightMeters" to viewerHeightMeters,
                "hasScreen" to 0f
            )
            return
        }

        val ratio = if (aspectRatio > 0.2f && aspectRatio < 5f) aspectRatio else 16f / 9f
        val geometry = EnvironmentSceneCatalog.geometry(stage.environment)
        val restPose = EnvironmentScreenRestPose(
            positionMeters = Vec3f(stage.centerMeters.x, stage.centerMeters.y, stage.centerMeters.z),
            widthMeters = stage.heightMeters * ratio,
            heightMeters = stage.heightMeters
        )
        val distance = if (distanceMeters > 0f) distanceMeters.toDouble() else geometry.defaultDistanceMeters
        val roomOrigin = Vec3f(
            stage.rootAuthoredPosition.x,
            stage.rootAuthoredPosition.y,
            stage.rootAuthoredPosition.z
        )
        val pose = PlaybackDockedPoseSolver.solve(
            transform = PlaybackSurfaceTransform(
                distance = distance,
                elevationDegrees = elevationDegrees.toDouble(),
                scale = stage.heightMeters.toDouble(),
                viewerHeight = viewerHeightMeters.toDouble()
            ),
            geometry = geometry,
            restPose = restPose,
            meshSize = Vec2f(ratio, 1f),
            roomOrigin = roomOrigin
        )
        val halfWidth = pose.halfWidth
        val halfHeight = pose.halfHeight
        val center = Vector3(pose.center.x, pose.center.y, pose.center.z)
        val forward = Vector3(pose.normal.x, pose.normal.y, pose.normal.z)
        val roomPosition = Vector3(pose.roomPosition.x, pose.roomPosition.y, pose.roomPosition.z)
        val solverRotation = Quat(pose.roomRotation.x, pose.roomRotation.y, pose.roomRotation.z, pose.roomRotation.w)
        val worldRotation = solverRotation.times(stage.rootAuthoredOrientation)
        val elevationRadians = (elevationDegrees * PI / 180.0).toFloat()
        val screenRotation4 = Quat4f.fromAxisAngle(restPose.yawRadians, Vec3f(0f, 1f, 0f)) *
            Quat4f.fromAxisAngle(elevationRadians, Vec3f(1f, 0f, 0f))
        val screenRotation = Quat(screenRotation4.x, screenRotation4.y, screenRotation4.z, screenRotation4.w)

        setEntityPosition(stage.rootEntity, roomPosition.x, roomPosition.y, roomPosition.z)
        setEntityQuaternion(stage.rootEntity, worldRotation)

        if (abs(halfWidth * 2f - stagedScreenWidthMeters) > 1e-4f || !screenEntity.hasParent()) {
            val mesh = MeshResource.createVideoPanel(halfWidth * 2f, halfHeight * 2f, 0.0f)
            attachVideoMesh(mesh, pictureFormat, enableBlurReflection = true)
            stagedScreenWidthMeters = halfWidth * 2f
        }
        setEntityPosition(screenEntity, center.x, center.y, center.z)
        setEntityQuaternion(screenEntity, screenRotation)
        setEntityPosition(interactionRootEntity, center.x, center.y, center.z)
        setEntityQuaternion(interactionRootEntity, screenRotation)
        if (enableInteractionSurface) {
            configureDockedInteractionSurface(halfWidth * 2f, halfHeight * 2f)
        } else {
            clearInteractionSurface()
        }
        configureSubtitleQuad(
            width = halfWidth * 2f,
            height = halfHeight * 2f,
            x = center.x + forward.x * 0.04f,
            y = center.y + forward.y * 0.04f,
            z = center.z + forward.z * 0.04f,
            rotation = screenRotation
        )
        activeDockedScreenPose = DockedScreenPose(
            center = center,
            forward = forward,
            rotation = screenRotation,
            widthMeters = halfWidth * 2f,
            heightMeters = halfHeight * 2f
        )
        dockedLoadingAnchorPose = SpatialOverlayPose(
            position = Vector3(
                center.x + forward.x * 0.05f,
                center.y + forward.y * 0.05f,
                center.z + forward.z * 0.05f
            ),
            rotation = screenRotation,
            scale = (pose.effectiveDistance / 1.8f).coerceIn(1f, 10f)
        )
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
            "roomPositionX" to roomPosition.x,
            "roomPositionY" to roomPosition.y,
            "roomPositionZ" to roomPosition.z,
            "distanceMeters" to pose.effectiveDistance,
            "elevationDegrees" to elevationDegrees,
            "viewerHeightMeters" to viewerHeightMeters,
            "hasScreen" to 1f
        )
    }

    private fun detachVideoScreen() {
        dockedLoadingAnchorPose = null
        if (screenEntity.hasParent()) {
            runCatching { screenEntity.removeFromParent() }
        }
        if (subtitleEntity.hasParent()) {
            runCatching { subtitleEntity.removeFromParent() }
        }
        stagedScreenWidthMeters = 0f
        activeDockedScreenPose = null
        clearInteractionSurface()
    }

    private interface StageScene {
        val environment: CinemaEnvironmentId
        val rootEntity: Entity
        val centerMeters: Vector3
        val heightMeters: Float
        val rootAuthoredPosition: Vector3
        val rootAuthoredOrientation: Quat

        fun applyScreen(
            center: Vector3,
            forward: Vector3,
            halfWidth: Float,
            halfHeight: Float,
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float>

        fun clearScreen(
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float>
    }

    private class QuietRoomStageScene(private val scene: LoadedQuietRoomScene) : StageScene {
        override val environment: CinemaEnvironmentId get() = CinemaEnvironmentId.QUIET_ROOM
        override val rootEntity: Entity get() = scene.rootEntity
        override val centerMeters: Vector3 get() = scene.screen.centerMeters
        override val heightMeters: Float get() = scene.screen.heightMeters
        override val rootAuthoredPosition: Vector3 get() = scene.rootAuthoredPosition
        override val rootAuthoredOrientation: Quat get() = scene.rootAuthoredOrientation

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

        override fun clearScreen(
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float> {
            scene.clearScreen()
            return mapOf(
                "floorY" to (rootWorldPosition.y + scene.floorOffsetY),
                "ceilingY" to (rootWorldPosition.y + scene.ceilingOffsetY)
            )
        }
    }

    private class TidalStageScene(private val scene: LoadedTidalScene) : StageScene {
        override val environment: CinemaEnvironmentId get() = CinemaEnvironmentId.TIDAL
        override val rootEntity: Entity get() = scene.rootEntity
        override val centerMeters: Vector3 get() = scene.screenCenterMeters
        override val heightMeters: Float get() = scene.screenHeightMeters
        override val rootAuthoredPosition: Vector3 get() = scene.rootAuthoredPosition
        override val rootAuthoredOrientation: Quat get() = scene.rootAuthoredOrientation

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

        override fun clearScreen(
            rootWorldPosition: Vector3,
            rootWorldRotation: Quat
        ): Map<String, Float> {
            scene.clearScreen(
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
        setEntityQuaternion(entity, Quat(Vector3(1f, 0f, 0f), radians))
    }

    private fun setEntityQuaternion(entity: Entity, quaternion: Quat) {
        val tc = entity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
            entity.components.set(it)
        }
        tc.setQuaternion(quaternion)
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

    private fun createSubtitleTextureNoMip(bitmap: Bitmap): TextureResource {
        val option = TextureCreateOption().apply {
            mipmapMode = TextureMipmapMode.NONE
        }
        return TextureResource.create(bitmap, option)
    }

    private fun hideSubtitleEntity() {
        lastSubtitleCropBounds = null
        subtitleEntity.components.get(ModelComponent::class.java)?.let { mc ->
            mc.isVisible = false
        }
    }

    private fun rotateOffsetByQuat(q: Quat, dx: Float, dy: Float, dz: Float): Vector3 {
        val len = sqrt(q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w)
        val nx = if (len > 1e-6f) q.x / len else 0f
        val ny = if (len > 1e-6f) q.y / len else 0f
        val nz = if (len > 1e-6f) q.z / len else 0f
        val nw = if (len > 1e-6f) q.w / len else 1f
        val tx = 2f * (ny * dz - nz * dy)
        val ty = 2f * (nz * dx - nx * dz)
        val tz = 2f * (nx * dy - ny * dx)
        return Vector3(
            dx + nw * tx + (ny * tz - nz * ty),
            dy + nw * ty + (nz * tx - nx * tz),
            dz + nw * tz + (nx * ty - ny * tx)
        )
    }

    private fun applySubtitleQuadTransform(bounds: SubtitleCropBounds?) {
        val subW = ((bounds?.fracWidth ?: 1f) * subtitleBaseWidth).coerceAtLeast(1e-4f)
        val subH = ((bounds?.fracHeight ?: 1f) * subtitleBaseHeight).coerceAtLeast(1e-4f)
        val localDx = (bounds?.offsetNormX ?: 0f) * subtitleBaseWidth
        val localDy = (bounds?.offsetNormY ?: 0f) * subtitleBaseHeight
        val rotated = rotateOffsetByQuat(subtitleBaseRotation, localDx, localDy, 0f)
        val tc = subtitleEntity.components.get(TransformComponent::class.java) ?: TransformComponent().also {
            subtitleEntity.components.set(it)
        }
        tc.setPosition(
            Vector3(
                subtitleBaseX + rotated.x,
                subtitleBaseY + rotated.y,
                subtitleBaseZ + rotated.z
            )
        )
        tc.setQuaternion(subtitleBaseRotation)
        tc.setScaleVector(Vector3(subW, subH, 1f))
    }

    suspend fun updateSubtitleOverlayAsync(frame: SubtitleOverlayFrame?) {
        pendingSubtitleFrame = frame
        if (closed) return
        if (subtitleMaterial == null) return
        if (frame == null) {
            if (lastSubtitleChangeId != 0L) {
                lastSubtitleChangeId = 0L
                hideSubtitleEntity()
            }
            return
        }
        if (frame.changeId == lastSubtitleChangeId) return
        val prepared = withContext(Dispatchers.Default) {
            if (closed || pendingSubtitleFrame?.changeId != frame.changeId) {
                return@withContext null
            }
            val bounds = computeSubtitleCropBounds(frame.rgbaBytes, frame.canvasWidth, frame.canvasHeight)
                ?: return@withContext PreparedSubtitleUpload.Empty
            val croppedBytes = extractCroppedSubtitleBytes(frame.rgbaBytes, bounds)
            val created = runCatching {
                Bitmap.createBitmap(bounds.cropWidth, bounds.cropHeight, Bitmap.Config.ARGB_8888).also { bmp ->
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(croppedBytes))
                }
            }.getOrNull() ?: return@withContext null
            if (closed || pendingSubtitleFrame?.changeId != frame.changeId || !currentCoroutineContext().isActive) {
                created.recycle()
                return@withContext null
            }
            var offThreadTex: TextureResource? = null
            beginRigTrace("enchron.sub.textureUpload")
            try {
                offThreadTex = runCatching { createSubtitleTextureNoMip(created) }.getOrNull()
            } finally {
                endRigTrace()
            }
            if (offThreadTex != null) {
                created.recycle()
                if (closed || pendingSubtitleFrame?.changeId != frame.changeId || !currentCoroutineContext().isActive) {
                    runCatching { offThreadTex.close() }
                    null
                } else {
                    PreparedSubtitleUpload.Cropped(bounds = bounds, bitmap = null, texture = offThreadTex)
                }
            } else {
                PreparedSubtitleUpload.Cropped(bounds = bounds, bitmap = created, texture = null)
            }
        } ?: return

        when (prepared) {
            PreparedSubtitleUpload.Empty -> {
                if (!closed && pendingSubtitleFrame?.changeId == frame.changeId) {
                    lastSubtitleChangeId = frame.changeId
                    hideSubtitleEntity()
                }
            }
            is PreparedSubtitleUpload.Cropped -> {
                var texToCloseOnAbort = prepared.texture
                val fallbackBitmap = prepared.bitmap
                try {
                    val currentMat = subtitleMaterial
                    if (closed || currentMat == null || pendingSubtitleFrame?.changeId != frame.changeId || frame.changeId == lastSubtitleChangeId) {
                        return
                    }
                    val resolvedTex = texToCloseOnAbort ?: run {
                        val bmp = fallbackBitmap ?: return
                        var createdMainTex: TextureResource? = null
                        beginRigTrace("enchron.sub.textureUpload")
                        try {
                            createdMainTex = runCatching { createSubtitleTextureNoMip(bmp) }.getOrNull()
                        } finally {
                            endRigTrace()
                        }
                        createdMainTex ?: return
                    }
                    texToCloseOnAbort = null
                    lastSubtitleChangeId = frame.changeId
                    lastSubtitleCropBounds = prepared.bounds
                    applySubtitleQuadTransform(prepared.bounds)
                    currentMat.setBaseColorTexture(resolvedTex)
                    val previousTex = lastSubtitleTexture
                    lastSubtitleTexture = resolvedTex
                    subtitleEntity.components.get(ModelComponent::class.java)?.let { it.isVisible = true }
                    if (previousTex != null) {
                        disposalScope.launch {
                            runCatching { previousTex.close() }
                        }
                    }
                } finally {
                    if (fallbackBitmap != null && !fallbackBitmap.isRecycled) {
                        fallbackBitmap.recycle()
                    }
                    val orphaned = texToCloseOnAbort
                    if (orphaned != null) {
                        disposalScope.launch {
                            runCatching { orphaned.close() }
                        }
                    }
                }
            }
        }
    }

    fun updateSubtitleOverlay(frame: SubtitleOverlayFrame?) {
        pendingSubtitleFrame = frame
        val mat = subtitleMaterial ?: return
        if (frame == null) {
            if (lastSubtitleChangeId != 0L) {
                lastSubtitleChangeId = 0L
                hideSubtitleEntity()
            }
            return
        }
        if (frame.changeId == lastSubtitleChangeId) return
        lastSubtitleChangeId = frame.changeId
        val bounds = computeSubtitleCropBounds(frame.rgbaBytes, frame.canvasWidth, frame.canvasHeight)
        if (bounds == null) {
            hideSubtitleEntity()
            return
        }
        val croppedBytes = extractCroppedSubtitleBytes(frame.rgbaBytes, bounds)
        val bitmap = runCatching {
            val created = Bitmap.createBitmap(bounds.cropWidth, bounds.cropHeight, Bitmap.Config.ARGB_8888)
            created.copyPixelsFromBuffer(ByteBuffer.wrap(croppedBytes))
            created
        }.getOrNull() ?: return
        try {
            beginRigTrace("enchron.sub.textureUpload")
            try {
                runCatching {
                    val tex = createSubtitleTextureNoMip(bitmap)
                    lastSubtitleCropBounds = bounds
                    applySubtitleQuadTransform(bounds)
                    mat.setBaseColorTexture(tex)
                    lastSubtitleTexture?.close()
                    lastSubtitleTexture = tex
                    subtitleEntity.components.get(ModelComponent::class.java)?.let { it.isVisible = true }
                    Unit
                }
            } finally {
                endRigTrace()
            }
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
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

    fun refreshReflectionSampling() {
        if (closed || !blurReflectionEnabled) return
        val vc = videoComponent ?: return
        val mat = videoMaterial ?: return
        if (!screenEntity.hasParent()) return
        vc.setTextureSampleMode(VideoTextureSampleMode.NONE)
        vc.setMaterial(mat)
        vc.setTextureSampleMode(VideoTextureSampleMode.RAW_AND_BLURRED)
        vc.setTextureSampleName("MainVideo")
        vc.setVideoBlurConfig(VideoBlurConfig(true, 128, 72, 1))
    }

    fun acquireSurface(): android.view.Surface? {
        if (closed) return null
        val existing = acquiredSurface
        if (existing != null && existing.isValid) {
            return existing
        }
        existing?.let { runCatching { it.release() } }
        return surfaceRenderTexture.acquireSurface().also { acquiredSurface = it }
    }

    fun ensureSurfaceForGeneration(generation: Long): android.view.Surface? {
        if (closed) return null
        if (boundSurfaceGeneration == -1L) {
            boundSurfaceGeneration = generation
            return acquireSurface()
        }
        if (boundSurfaceGeneration == generation) {
            return acquireSurface()
        }
        val oldSurface = acquiredSurface
        val oldTexture = surfaceRenderTexture
        val nextTexture = SurfaceRenderTexture(widthPx, heightPx, 0, 0L)
        surfaceRenderTexture = nextTexture
        acquiredSurface = null
        boundSurfaceGeneration = generation
        videoMaterial?.let { mat ->
            mat.bindSurfaceRenderTexture(nextTexture)
            videoComponent?.setMaterial(mat)
        }
        val nextSurface = acquireSurface()
        disposalScope.launch {
            oldSurface?.let { runCatching { it.release() } }
            runCatching { oldTexture.close() }
        }
        return nextSurface
    }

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
            it.toGlobal()
            it.bindSurfaceRenderTexture(surfaceRenderTexture)
            videoMaterial = it
        }
        mat.setDimensionMode(dimMode)
        mat.setCullingMode(culling)

        val vc = videoComponent ?: VideoComponent(mesh, mat).also {
            videoComponent = it
            screenEntity.components.set(it)
        }
        if (!screenEntity.hasParent()) {
            rootEntity.addChild(screenEntity)
        }
        val previousMesh = videoMesh
        vc.setMesh(mesh)
        vc.setMaterial(mat)
        videoMesh = mesh
        if (previousMesh !== null &&
            previousMesh !== mesh &&
            previousMesh !== cachedFlatPanelMesh &&
            !cachedPanoramaMeshes.containsValue(previousMesh)
        ) {
            disposalScope.launch {
                runCatching { previousMesh.close() }
            }
        }
        vc.setDisplayMode(if (dimMode == VideoDimensionMode.MONO) DisplayMode.MONO else DisplayMode.STEREO)
        blurReflectionEnabled = enableBlurReflection
        if (enableBlurReflection) {
            vc.setTextureSampleMode(VideoTextureSampleMode.RAW_AND_BLURRED)
            vc.setTextureSampleName("MainVideo")
            vc.setVideoBlurConfig(VideoBlurConfig(true, 128, 72, 1))
        } else {
            vc.setTextureSampleMode(VideoTextureSampleMode.NONE)
        }
    }

    private fun configureSubtitleQuad(
        width: Float,
        height: Float,
        x: Float,
        y: Float,
        z: Float,
        rotation: Quat = Quat(0f, 0f, 0f, 1f)
    ) {
        subtitleBaseWidth = width
        subtitleBaseHeight = height
        subtitleBaseX = x
        subtitleBaseY = y
        subtitleBaseZ = z
        subtitleBaseRotation = rotation
        val mat = subtitleMaterial ?: UnlitMaterial.create(BlendingMode.TRANSPARENT).also {
            it.toGlobal()
            it.setDepthWrite(false)
            it.setDepthTest(false)
            subtitleMaterial = it
        }
        val mesh = subtitleMesh ?: MeshResource.createPlane(1f, 1f, 0f).also {
            it.toGlobal()
            subtitleMesh = it
        }
        val existingMc = subtitleEntity.components.get(ModelComponent::class.java)
        val shouldShow = lastSubtitleTexture != null && lastSubtitleChangeId > 0L && lastSubtitleCropBounds != null
        if (existingMc == null) {
            val mc = ModelComponent(mesh, mat)
            mc.isVisible = shouldShow
            subtitleEntity.components.set(mc)
        } else {
            existingMc.isVisible = shouldShow
        }
        applySubtitleQuadTransform(lastSubtitleCropBounds)
        if (subtitleEntity.getParent() !== rootEntity) {
            runCatching { subtitleEntity.removeFromParent() }
            rootEntity.addChild(subtitleEntity)
        }
        val pending = pendingSubtitleFrame
        if (pending != null && pending.changeId != lastSubtitleChangeId) {
            rigAsyncScope.launch {
                updateSubtitleOverlayAsync(pending)
            }
        }
    }

    private fun addBalancedStageLight(intensity: Float) {
        stageLightEntity?.let {
            runCatching { it.removeFromParent() }
            runCatching { it.destroy(true) }
        }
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
        val shapesToClose = ArrayList(interactionShapes)
        interactionShapes.clear()
        val materialsToClose = ArrayList(interactionPhysicsMaterials)
        interactionPhysicsMaterials.clear()
        interactionConfigKey = ""
        if (shapesToClose.isNotEmpty() || materialsToClose.isNotEmpty()) {
            disposalScope.launch {
                for (shape in shapesToClose) {
                    runCatching { shape.close() }
                }
                for (material in materialsToClose) {
                    runCatching { material.close() }
                }
            }
        }
    }

    private fun clearSceneAttachments(keepPortal: Boolean = false) {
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
        if (!keepPortal) {
            portalApertureEntity?.let { aperture ->
                runCatching { aperture.components.remove(PortalComponent::class.java) }
                runCatching { aperture.components.remove(ModelComponent::class.java) }
                runCatching { aperture.removeFromParent() }
                runCatching { aperture.destroy(true) }
            }
            portalApertureEntity = null
            portalWorldEntity?.let { world ->
                if (screenEntity.getParent() === world) {
                    runCatching { screenEntity.removeFromParent() }
                    runCatching { rootEntity.addChild(screenEntity) }
                }
                runCatching { world.components.remove(PortalWorldComponent::class.java) }
                runCatching { world.removeFromParent() }
                runCatching { world.destroy(true) }
            }
            portalWorldEntity = null
        }
        activeEnvironment = null
        StagePoseMetrics.values = emptyMap()
    }

    override fun close() {
        if (closed) return
        closed = true
        rigAsyncScope.cancel()
        clearSceneAttachments()
        runCatching { subtitleEntity.components.remove(ModelComponent::class.java) }
        runCatching { screenEntity.components.remove(VideoComponent::class.java) }
        videoComponent = null
        runCatching { interactionRootEntity.removeFromParent() }
        runCatching { interactionRootEntity.destroy(true) }
        runCatching { subtitleEntity.removeFromParent() }
        runCatching { subtitleEntity.destroy(true) }
        runCatching { screenEntity.removeFromParent() }
        runCatching { screenEntity.destroy(true) }
        runCatching { rootEntity.removeFromParent() }
        runCatching { rootEntity.destroy(true) }
        val meshesToClose = LinkedHashSet<MeshResource>()
        videoMesh?.let { meshesToClose.add(it) }
        videoMesh = null
        cachedFlatPanelMesh?.let { meshesToClose.add(it) }
        cachedFlatPanelMesh = null
        cachedFlatPanelKey = ""
        meshesToClose.addAll(cachedPanoramaMeshes.values)
        cachedPanoramaMeshes.clear()
        val subMesh = subtitleMesh
        subtitleMesh = null
        val portMesh = portalApertureMesh
        portalApertureMesh = null
        cachedPortalApertureKey = ""
        val portMat = portalMaterial
        portalMaterial = null
        val subTex = lastSubtitleTexture
        lastSubtitleTexture = null
        val subMat = subtitleMaterial
        subtitleMaterial = null
        val vidMat = videoMaterial
        videoMaterial = null
        val acqSurface = acquiredSurface
        acquiredSurface = null
        val surfTex = surfaceRenderTexture
        val shouldDecrement = surfaceRegistered.compareAndSet(true, false)
        disposalScope.launch {
            try {
                for (mesh in meshesToClose) {
                    runCatching { mesh.close() }
                }
                subMesh?.let { runCatching { it.close() } }
                portMesh?.let { runCatching { it.close() } }
                portMat?.let { runCatching { it.close() } }
                subTex?.let { runCatching { it.close() } }
                subMat?.let { runCatching { it.close() } }
                vidMat?.let { runCatching { it.close() } }
                acqSurface?.let { runCatching { it.release() } }
                runCatching { surfTex.close() }
            } finally {
                if (shouldDecrement) {
                    liveSurfaces.decrementAndGet()
                }
            }
        }
    }

    companion object {
        private val liveSurfaces = AtomicInteger(0)
        private val disposalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun activeSurfaceCount(): Int = liveSurfaces.get()
    }
}
