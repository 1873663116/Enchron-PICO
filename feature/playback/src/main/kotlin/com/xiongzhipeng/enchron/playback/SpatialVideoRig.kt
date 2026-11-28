package com.xiongzhipeng.enchron.playback

import android.graphics.Bitmap
import com.pico.spatial.core.ecs.DirectionalLightComponent
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.PortalComponent
import com.pico.spatial.core.ecs.PortalWorldComponent
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.ecs.VideoComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.SphereOption
import com.pico.spatial.core.ecs.resource.SurfaceRenderTexture
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.ecs.resource.VideoMaterial
import com.pico.spatial.core.ecs.video.DisplayMode
import com.pico.spatial.core.ecs.video.VideoBlurConfig
import com.pico.spatial.core.ecs.video.VideoDimensionMode
import com.pico.spatial.core.ecs.video.VideoTextureSampleMode
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Vector3
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.playbackcore.SubtitleOverlayFrame
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import com.xiongzhipeng.enchron.scene.quietroom.LoadedQuietRoomScene
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.quietroom.QuietRoomSceneLoader
import com.xiongzhipeng.enchron.scene.tidal.LoadedTidalScene
import com.xiongzhipeng.enchron.scene.tidal.TidalEnvironmentDescriptor
import com.xiongzhipeng.enchron.scene.tidal.TidalSceneLoader
import java.nio.ByteBuffer

class SpatialVideoRig(
    private val widthPx: Int = 1920,
    private val heightPx: Int = 1080
) : AutoCloseable {

    val rootEntity: Entity = Entity()
    val screenEntity: Entity = Entity()
    val subtitleEntity: Entity = Entity()
    val surfaceRenderTexture: SurfaceRenderTexture = SurfaceRenderTexture(widthPx, heightPx, 0, 0L)

    private var videoMaterial: VideoMaterial? = null
    private var videoComponent: VideoComponent? = null
    private var subtitleMaterial: UnlitMaterial? = null
    private var lastSubtitleTexture: TextureResource? = null
    private var portalWorldEntity: Entity? = null
    private var portalApertureEntity: Entity? = null
    private var stageLightEntity: Entity? = null
    private var quietRoomScene: LoadedQuietRoomScene? = null
    private var tidalScene: LoadedTidalScene? = null
    private var activeEnvironment: CinemaEnvironmentId? = null
    private var lastSubtitleChangeId: Long = -1L

    fun configureForFlatWindow(aspectRatio: Float, pictureFormat: VideoPictureFormat) {
        val heightMeters = 0.54f
        val widthMeters = heightMeters * aspectRatio.coerceIn(0.5f, 3.0f)
        configureForFlatWindow(
            widthMeters = widthMeters,
            heightMeters = heightMeters,
            cornerRadiusMeters = 0.024f,
            pictureFormat = pictureFormat
        )
    }

    fun configureForFlatWindow(
        widthMeters: Float,
        heightMeters: Float,
        cornerRadiusMeters: Float,
        pictureFormat: VideoPictureFormat
    ) {
        clearSceneAttachments()
        val safeW = widthMeters.coerceIn(0.32f, 4.0f)
        val safeH = heightMeters.coerceIn(0.18f, 2.4f)
        val safeCorner = cornerRadiusMeters.coerceIn(0f, minOf(safeW, safeH) * 0.25f)
        val mesh = MeshResource.createVideoPanel(safeW, safeH, safeCorner)
        attachVideoMesh(mesh, pictureFormat, enableBlurReflection = false)
        setEntityPosition(screenEntity, 0f, 0f, -0.08f)
        configureSubtitleQuad(safeW, safeH, 0f, 0f, -0.06f)
    }

    fun configureForPortalWindow(pictureFormat: VideoPictureFormat) {
        clearSceneAttachments()
        val world = Entity()
        world.components.set(PortalWorldComponent())
        val sphereMesh = MeshResource.createSphere(SphereOption(4.0f))
        attachVideoMesh(sphereMesh, pictureFormat, enableBlurReflection = false, cullFront = true)
        setEntityPosition(screenEntity, 0f, 0f, 0f)
        screenEntity.removeFromParent()
        world.addChild(screenEntity)
        portalWorldEntity = world
        rootEntity.addChild(world)

        val portalAperture = Entity()
        val apertureMesh = MeshResource.createVideoPanel(1.1f, 0.68f, 0.04f)
        val portalMaterial = UnlitMaterial.create(BlendingMode.OPAQUE)
        portalAperture.components.set(ModelComponent(apertureMesh, portalMaterial))
        portalAperture.components.set(PortalComponent(world, true, false, true, false))
        portalApertureEntity = portalAperture
        rootEntity.addChild(portalAperture)
    }

    fun configureForImmersiveStage(
        presentation: PlaybackPresentation,
        environment: CinemaEnvironmentId,
        appearance: EnvironmentAppearance,
        pictureFormat: VideoPictureFormat,
        reflectionLod: Float,
        reflectionGain: Float
    ) {
        if (presentation == PlaybackPresentation.PANORAMA || pictureFormat.projectionKind.isPanoramic) {
            clearSceneAttachments()
            val domeRadius = if (pictureFormat.projectionKind == VideoProjectionKind.VR180) 8.0f else 10.0f
            val domeMesh = MeshResource.createSphere(SphereOption(domeRadius))
            attachVideoMesh(domeMesh, pictureFormat, enableBlurReflection = false, cullFront = true)
            setEntityPosition(screenEntity, 0f, 1.5f, 0f)
            return
        }

        val needsSceneSwap = activeEnvironment != environment
        if (needsSceneSwap) {
            clearSceneAttachments()
            activeEnvironment = environment
            when (environment) {
                CinemaEnvironmentId.QUIET_ROOM -> {
                    val loaded = QuietRoomSceneLoader.load()
                    if (loaded != null) {
                        quietRoomScene = loaded
                        rootEntity.addChild(loaded.rootEntity)
                        loaded.updateReflectionParameters(reflectionLod, reflectionGain)
                    }
                    addBalancedStageLight(intensity = 0.75f)
                }
                CinemaEnvironmentId.TIDAL -> {
                    val loaded = TidalSceneLoader.load(appearance)
                    if (loaded != null) {
                        tidalScene = loaded
                        rootEntity.addChild(loaded.rootEntity)
                        loaded.updateReflectionParameters(reflectionLod, reflectionGain)
                    }
                    addBalancedStageLight(intensity = 0.70f)
                }
                CinemaEnvironmentId.OCEAN -> {
                    val loaded = QuietRoomSceneLoader.load()
                    if (loaded != null) {
                        quietRoomScene = loaded
                        rootEntity.addChild(loaded.rootEntity)
                        loaded.updateReflectionParameters(reflectionLod, reflectionGain)
                    }
                    addBalancedStageLight(intensity = if (appearance == EnvironmentAppearance.DARK) 0.50f else 0.90f)
                }
            }
        } else {
            quietRoomScene?.updateReflectionParameters(reflectionLod, reflectionGain)
            tidalScene?.applyAppearance(appearance)
            tidalScene?.updateReflectionParameters(reflectionLod, reflectionGain)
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
        configureSubtitleQuad(
            width = pose.widthMeters,
            height = pose.heightMeters,
            x = pose.positionMeters.x,
            y = pose.positionMeters.y,
            z = pose.positionMeters.z + 0.04f
        )
    }

    fun updateSubtitleOverlay(frame: SubtitleOverlayFrame?) {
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
            Color4(1f, 1f, 1f, 1f)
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
        vc.setMesh(mesh)
        vc.setMaterial(mat)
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
        val mc = ModelComponent(mesh, mat)
        mc.isVisible = false
        subtitleEntity.components.set(mc)
        setEntityPosition(subtitleEntity, x, y, z)
        rootEntity.addChild(subtitleEntity)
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

    private fun clearSceneAttachments() {
        quietRoomScene?.let {
            runCatching { it.rootEntity.removeFromParent() }
            it.close()
        }
        quietRoomScene = null
        tidalScene?.let {
            runCatching { it.rootEntity.removeFromParent() }
            it.close()
        }
        tidalScene = null
        stageLightEntity?.let { runCatching { it.removeFromParent() } }
        stageLightEntity = null
        portalApertureEntity?.let { runCatching { it.removeFromParent() } }
        portalApertureEntity = null
        portalWorldEntity?.let { world ->
            if (screenEntity.getParent() === world) {
                runCatching { screenEntity.removeFromParent() }
                runCatching { rootEntity.addChild(screenEntity) }
            }
            runCatching { world.removeFromParent() }
        }
        portalWorldEntity = null
        activeEnvironment = null
    }

    override fun close() {
        clearSceneAttachments()
        lastSubtitleTexture?.close()
        lastSubtitleTexture = null
        runCatching { surfaceRenderTexture.close() }
    }
}
