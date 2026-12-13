package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.EnvironmentDistanceStrategy
import com.xiongzhipeng.enchron.environment.EnvironmentSceneCatalog
import com.xiongzhipeng.enchron.environment.EnvironmentScreenRestPose
import com.xiongzhipeng.enchron.environment.Mat4f
import com.xiongzhipeng.enchron.environment.Quat4f
import com.xiongzhipeng.enchron.environment.Vec2f
import com.xiongzhipeng.enchron.environment.Vec3f
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs

class PlaybackPresentationOracleTest {

    private fun resolveVectorsFile(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            val candidate = File(dir, "config/upstream/vectors/playback-feature.json")
            if (candidate.isFile) return candidate
            dir = dir?.parentFile
        }
        error("Could not locate config/upstream/vectors/playback-feature.json")
    }

    private fun parsePresentation(name: String): PlaybackPresentation = when (name.lowercase()) {
        "window" -> PlaybackPresentation.WINDOW
        "portal" -> PlaybackPresentation.PORTAL
        "docked" -> PlaybackPresentation.DOCKED
        "panorama" -> PlaybackPresentation.PANORAMA
        else -> error("Unknown presentation $name")
    }

    @Test
    fun goldenVectorsMatchPlaybackFeatureContracts() {
        val file = resolveVectorsFile()
        val root = Json.parseToJsonElement(file.readText()).jsonObject
        assertEquals("enchron-pico.golden-vectors@1", root["schema"]!!.jsonPrimitive.content)

        val transitions = root["presentationTransitions"]!!.jsonArray
        assertEquals(16, transitions.size)
        for (item in transitions) {
            val obj = item.jsonObject
            val from = parsePresentation(obj["from"]!!.jsonPrimitive.content)
            val to = parsePresentation(obj["to"]!!.jsonPrimitive.content)
            val expectedEdge = PresentationEdge.valueOf(obj["edge"]!!.jsonPrimitive.content)
            assertEquals(expectedEdge, PlaybackPresentation.edge(from, to))
        }

        val thresholds = root["viewingProgressThresholds"]!!.jsonArray
        assertTrue(thresholds.size >= 8)
        for (item in thresholds) {
            val obj = item.jsonObject
            val ev = PlaybackSessionEvidence(
                durationSeconds = obj["durationSeconds"]!!.jsonPrimitive.double,
                positionSeconds = obj["positionSeconds"]!!.jsonPrimitive.double,
                actualPlaybackSeconds = obj["actualPlaybackSeconds"]!!.jsonPrimitive.double,
                endedNaturally = obj["endedNaturally"]!!.jsonPrimitive.boolean
            )
            val mutation = ViewingStatePolicy.mutation(ev)
            when (obj["expectedMutation"]!!.jsonPrimitive.content) {
                "UNCHANGED" -> assertEquals(ViewingStateMutation.Unchanged, mutation)
                "REMOVE" -> assertEquals(ViewingStateMutation.Remove, mutation)
                "COMPLETED" -> assertTrue(mutation is ViewingStateMutation.Save && mutation.status is ViewingStatus.Completed)
                "RESUMABLE" -> {
                    val saved = (mutation as ViewingStateMutation.Save).status as ViewingStatus.Resumable
                    assertEquals(obj["expectedSavedPosition"]!!.jsonPrimitive.double, saved.positionSeconds, 1e-6)
                }
                else -> error("Unexpected mutation")
            }
        }

        val seeks = root["seekPolicy"]!!.jsonArray
        assertTrue(seeks.size >= 10)
        for (item in seeks) {
            val obj = item.jsonObject
            val event = PlaybackSeekEvent.valueOf(obj["event"]!!.jsonPrimitive.content)
            val lifecycle = PlaybackProductLifecycle.valueOf(obj["lifecycle"]!!.jsonPrimitive.content)
            val target = PlaybackSeekTargetBoundary.valueOf(obj["target"]!!.jsonPrimitive.content)
            val expected = PlaybackAfterSeekIntent.valueOf(obj["expected"]!!.jsonPrimitive.content)
            assertEquals(expected, PlaybackSeekPolicy.intent(event, lifecycle, target))
        }

        val routes = root["episodeSwitchRoutes"]!!.jsonArray
        assertEquals(8, routes.size)
        for (item in routes) {
            val obj = item.jsonObject
            val current = parsePresentation(obj["current"]!!.jsonPrimitive.content)
            val targetPanoramic = obj["targetIsPanoramic"]!!.jsonPrimitive.boolean
            val expected = parsePresentation(obj["expected"]!!.jsonPrimitive.content)
            assertEquals(expected, PlaybackRuntime.resolveEpisodeSwitchPresentation(current, targetPanoramic))
        }
    }

    @Test
    fun parentClickClosesChild() {
        val presentation = AnchoredMenuPresentation()
        presentation.present("root")
        presentation.presentSubmenu("sub")
        assertEquals("sub", presentation.selectedSubmenu)
        presentation.presentSubmenu("sub")
        assertNull(presentation.selectedSubmenu)
        assertTrue(presentation.isPresented)
    }

    @Test
    fun outsideClickClosesBoth() {
        val presentation = AnchoredMenuPresentation()
        var dismissed = false
        presentation.present("root") { dismissed = true }
        presentation.presentSubmenu("sub")
        val rootId = presentation.root!!.id
        val childId = presentation.child!!.id
        presentation.dismiss()
        assertFalse(presentation.isPresented)
        assertNull(presentation.selectedSubmenu)
        presentation.finished(childId)
        presentation.finished(rootId)
        assertFalse(presentation.isActive)
        assertTrue(dismissed)
    }

    @Test
    fun sizingHoverCornersAndPlacementContracts() {
        val gridWidth = AnchoredMenuSizing.Grid(itemCount = 4).width(100.0, 1000.0)
        assertEquals(4 * 60.0 + 16.0, gridWidth, 1e-6)
        val contentWidth = AnchoredMenuSizing.Content.width(50.0, 1000.0)
        assertEquals(AnchoredMenuSizing.MINIMUM_WIDTH, contentWidth, 1e-6)

        val bounds = Rect2d(0.0, 0.0, 800.0, 600.0)
        val source = Rect2d(360.0, 520.0, 80.0, 44.0)
        val placement = AnchoredMenuPlacement.root(source, 200.0, 160.0, bounds, AnchoredMenuPlacement.Edge.ABOVE)
        assertEquals(AnchoredMenuPlacement.Edge.ABOVE, placement.edge)
        assertTrue(bounds.contains(placement.frame))
        assertEquals(placement.frame.width, placement.frameAt(1.0).width, 1e-6)
        assertTrue(placement.frameAt(0.0).width < placement.frame.width)

        val sub = AnchoredMenuPlacement.submenu(
            source = Rect2d(360.0, 380.0, 180.0, 44.0),
            parent = placement.frame,
            width = 180.0,
            height = 120.0,
            bounds = bounds
        )
        assertEquals(AnchoredMenuPlacement.Edge.TRAILING, sub.edge)
    }

    @Test
    fun suspensionDetectionThreshold() {
        assertFalse(ApplicationSuspensionDetectionPolicy.detectedSuspension(9.99))
        assertTrue(ApplicationSuspensionDetectionPolicy.detectedSuspension(10.0))
        assertTrue(ApplicationSuspensionDetectionPolicy.detectedSuspension(45.0))
        assertEquals(2.0, ApplicationSuspensionDetectionPolicy.TICK_INTERVAL_SECONDS, 1e-6)
    }

    @Test
    fun environmentCatalogGeometryLightingAndCollapse() {
        val qr = EnvironmentSceneCatalog.descriptor(CinemaEnvironmentId.QUIET_ROOM)
        assertFalse(qr.supportsDarkAppearance)
        assertEquals(EnvironmentDistanceStrategy.MOVES_VIEWER, qr.geometry.distanceStrategy)

        val tidal = EnvironmentSceneCatalog.descriptor(CinemaEnvironmentId.TIDAL)
        assertTrue(tidal.supportsDarkAppearance)
        assertEquals(EnvironmentDistanceStrategy.MOVES_SCREEN, tidal.geometry.distanceStrategy)

        val ocean = EnvironmentSceneCatalog.descriptor(CinemaEnvironmentId.OCEAN)
        assertTrue(ocean.supportsDarkAppearance)

        val dimEffect = ImmersiveSurroundingsEffectPolicy.resolve(
            presentation = PlaybackPresentation.DOCKED,
            environmentContext = EnvironmentContext.Active(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK),
            playbackDimmingEnabled = true
        )
        assertTrue(dimEffect is ImmersiveSurroundingsEffect.ColorMultiply)

        val gate = EnvironmentPreviewAutoCollapseGate()
        gate.arm(CinemaEnvironmentId.TIDAL)
        assertFalse(gate.consumeIfReady(CinemaEnvironmentId.OCEAN, CinemaEnvironmentId.TIDAL, isCompact = false))
        assertTrue(gate.consumeIfReady(CinemaEnvironmentId.TIDAL, CinemaEnvironmentId.TIDAL, isCompact = false))
        assertFalse(gate.consumeIfReady(CinemaEnvironmentId.TIDAL, CinemaEnvironmentId.TIDAL, isCompact = false))
    }

    @Test
    fun environmentPlacementLocksAndDefaults() {
        val qrLimits = PlaybackDockedPlacementLimits.limits(CinemaEnvironmentId.QUIET_ROOM)
        val qrDefault = PlaybackDockedPlacement.create(limits = qrLimits)
        assertEquals(12.0, qrDefault.distanceMeters, 1e-6)
        assertEquals(8.0, qrDefault.screenScale, 1e-6)
        assertEquals(0.5, qrDefault.viewerHeightMeters, 1e-6)

        val tidalLimits = PlaybackDockedPlacementLimits.limits(CinemaEnvironmentId.TIDAL)
        val tidalDefault = PlaybackDockedPlacement.create(limits = tidalLimits)
        assertEquals(14.450059, tidalDefault.distanceMeters, 1e-5)
        assertEquals(8.0, tidalDefault.screenScale, 1e-6)
        assertEquals(0.0, tidalDefault.viewerHeightMeters, 1e-6)

        val oceanLimits = PlaybackDockedPlacementLimits.limits(CinemaEnvironmentId.OCEAN)
        val oceanDefault = PlaybackDockedPlacement.create(limits = oceanLimits)
        assertEquals(30.0, oceanDefault.distanceMeters, 1e-6)
        assertEquals(20.0, oceanDefault.screenScale, 1e-6)
        assertEquals(1.0, oceanDefault.viewerHeightMeters, 1e-6)

        val tidalBounds = DockedPlacementBounds.forEnvironment(CinemaEnvironmentId.TIDAL)
        assertEquals(14.450059f, tidalBounds.defaultDistance, 1e-5f)
        val qrBounds = DockedPlacementBounds.forEnvironment(CinemaEnvironmentId.QUIET_ROOM)
        assertEquals(0.5f, qrBounds.defaultHeight, 1e-5f)
    }

    @Test
    fun defaultCardCarouselAndWarmCache() {
        assertEquals(CinemaEnvironmentId.TIDAL, CinemaEnvironmentId.defaultCardEnvironment)
        assertEquals(
            1.0,
            EnvironmentCarouselLayout.initialPosition(FeaturedEnvironment.catalog, CinemaEnvironmentId.defaultCardEnvironment),
            1e-6
        )
        val slots = EnvironmentCarouselLayout.renderSlots(environmentCount = 2, scrollPosition = 1.0, maximumDistance = 2.0)
        assertTrue(slots.isNotEmpty())
        assertEquals(1.0, EnvironmentCarouselMotion.detailVisibility(0.0), 1e-6)
        assertEquals(0.0, EnvironmentCarouselMotion.detailVisibility(0.6), 1e-6)
        assertEquals(0.0, EnvironmentCarouselMotion.atmosphericFade(0.0), 1e-6)
        assertTrue(EnvironmentCarouselMotion.atmosphericFade(1.9) > 0.5)

        val cache = EnvironmentWarmCache<String>()
        cache.storePrepared(CinemaEnvironmentId.TIDAL, "scene-tidal")
        assertTrue(cache.isPrepared(CinemaEnvironmentId.TIDAL))
        val taken = cache.takeReadyPrepared(CinemaEnvironmentId.TIDAL)
        assertEquals("scene-tidal", taken)
        assertFalse(cache.isPrepared(CinemaEnvironmentId.TIDAL))
        var preparedForReuse = false
        cache.returnPrepared(CinemaEnvironmentId.TIDAL, taken!!) { preparedForReuse = true }
        assertTrue(preparedForReuse)
        assertTrue(cache.isPrepared(CinemaEnvironmentId.TIDAL))
    }

    @Test
    fun frameRateMappingAndOverlay() {
        assertEquals(96f, PlaybackRefreshRatePolicy.requestedHz(23.976), 1e-4f)
        assertEquals(96f, PlaybackRefreshRatePolicy.requestedHz(24.0), 1e-4f)
        assertEquals(100f, PlaybackRefreshRatePolicy.requestedHz(25.0), 1e-4f)
        assertEquals(90f, PlaybackRefreshRatePolicy.requestedHz(29.97), 1e-4f)
        assertEquals(90f, PlaybackRefreshRatePolicy.requestedHz(30.0), 1e-4f)
        assertEquals(120f, PlaybackRefreshRatePolicy.requestedHz(60.0), 1e-4f)
        assertEquals(120f, PlaybackRefreshRatePolicy.requestedHz(120.0), 1e-4f)
        assertEquals(90f, PlaybackRefreshRatePolicy.requestedHz(0.0), 1e-4f)
    }

    @Test
    fun controlsVisibilityAndInputOwnershipParity() {
        assertTrue(ImmersivePlaybackControlsAttachmentPolicy.isVisible(PlaybackPresentation.DOCKED, true, false))
        assertTrue(ImmersivePlaybackControlsAttachmentPolicy.isVisible(PlaybackPresentation.PANORAMA, true, false))
        assertFalse(ImmersivePlaybackControlsAttachmentPolicy.isVisible(PlaybackPresentation.WINDOW, true, false))
        assertFalse(ImmersivePlaybackControlsAttachmentPolicy.isVisible(PlaybackPresentation.DOCKED, false, false))

        assertTrue(PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget("EnchronDockedInput", PlaybackPresentation.DOCKED, false))
        assertFalse(PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget("EnchronDockedInput", PlaybackPresentation.DOCKED, true))
        assertTrue(PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget("EnchronPanoramaInput.front", PlaybackPresentation.PANORAMA, false))
        assertFalse(PlaybackSurfaceInputOwnership.acceptsSpatialTapTarget("EnchronPanoramaInput.front", PlaybackPresentation.WINDOW, false))
    }

    @Test
    fun panoramaSubtitlesPinAboveControls() {
        val controls = RigidTransform3f(translation = Vec3f(0f, 0.8f, -2.0f))
        val root = PanoramaSubtitleFollowerGeometry.dockedRootTransform(controls)
        val layout = PlaybackSubtitlePlacement.resolve(
            frame = SubtitleFrameSpec(),
            presentation = PlaybackPresentation.PANORAMA,
            screenSize = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE,
            reservedBottomFraction = 0f
        )
        val subtitleBottomLocal = layout.position.y - layout.size.y / 2f
        val subtitleBottomWorld = root.translation.y + subtitleBottomLocal * root.scale.y
        assertTrue(subtitleBottomWorld > controls.translation.y)
        assertEquals(
            controls.translation.y + PanoramaSubtitleFollowerGeometry.DOCKED_SUBTITLE_BOTTOM_ABOVE_CONTROLS_METERS,
            subtitleBottomWorld,
            1e-3f
        )
    }

    @Test
    fun panoramaSubtitleReservesControlsSpace() {
        val reserved = ImmersivePlaybackControlsAttachmentPolicy.subtitleReservedBottomFraction(
            PlaybackPresentation.PANORAMA,
            controlsVisible = true
        )
        assertEquals(PlaybackSubtitlePlacement.PANORAMA_CONTROLS_RESERVED_BOTTOM_FRACTION, reserved, 1e-6f)
        assertEquals(
            0f,
            ImmersivePlaybackControlsAttachmentPolicy.subtitleReservedBottomFraction(
                PlaybackPresentation.PANORAMA,
                controlsVisible = false
            ),
            1e-6f
        )
        assertEquals(
            0f,
            ImmersivePlaybackControlsAttachmentPolicy.subtitleReservedBottomFraction(
                PlaybackPresentation.DOCKED,
                controlsVisible = true
            ),
            1e-6f
        )
        assertEquals(
            0f,
            ImmersivePlaybackControlsAttachmentPolicy.subtitleReservedBottomFraction(
                PlaybackPresentation.WINDOW,
                controlsVisible = true
            ),
            1e-6f
        )
        val hidden = PlaybackSubtitlePlacement.resolve(SubtitleFrameSpec(), PlaybackPresentation.PANORAMA, Vec2f(1.6f, 0.9f), 0f)
        val shown = PlaybackSubtitlePlacement.resolve(SubtitleFrameSpec(), PlaybackPresentation.PANORAMA, Vec2f(1.6f, 0.9f), reserved)
        assertTrue(shown.position.y > hidden.position.y)
    }

    @Test
    fun subtitleQuadTransformLiftsInWindowPortalPanoramaButNotDockedScenes() {
        val bottomSub = SubtitleCropBounds(
            x0 = 640,
            y0 = 960,
            x1 = 1280,
            y1 = 1040,
            canvasWidth = 1920,
            canvasHeight = 1080
        )
        val topSub = SubtitleCropBounds(
            x0 = 640,
            y0 = 30,
            x1 = 1280,
            y1 = 110,
            canvasWidth = 1920,
            canvasHeight = 1080
        )
        val windowHidden = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.WINDOW,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = 0f
        )
        val windowReserved = PlaybackWindowChromeOcclusion.bottomFraction(156.0, 720.0)
        val windowShown = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.WINDOW,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = windowReserved
        )
        assertTrue(windowShown.position.y > windowHidden.position.y)
        assertEquals(
            -0.576f * 0.5f + 0.576f * windowReserved,
            windowShown.position.y - windowShown.scale.y * 0.5f,
            1e-4f
        )
        assertEquals(windowHidden.position.z, windowShown.position.z, 1e-6f)

        val windowTopHidden = resolveSubtitleQuadTransform(
            bounds = topSub,
            presentation = PlaybackPresentation.WINDOW,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = 0f
        )
        val windowTopShown = resolveSubtitleQuadTransform(
            bounds = topSub,
            presentation = PlaybackPresentation.WINDOW,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = windowReserved
        )
        assertEquals(windowTopHidden.position.y, windowTopShown.position.y, 1e-6f)

        val portalHidden = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.PORTAL,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = 0f
        )
        val portalShown = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.PORTAL,
            baseWidth = 1.024f,
            baseHeight = 0.576f,
            basePosition = Vec3f(0f, 0f, 0.003f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = windowReserved
        )
        assertEquals(0f, portalHidden.position.x, 1e-6f)
        assertEquals(0f, portalShown.position.x, 1e-6f)
        assertTrue(portalShown.position.y > portalHidden.position.y)

        val panoramaHidden = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.PANORAMA,
            baseWidth = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE.x,
            baseHeight = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE.y,
            basePosition = Vec3f(0f, 1.5f, 0f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = 0f
        )
        val controlsAnchor = Vec3f(0f, 1.46f, -1.10f)
        val panoramaShown = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.PANORAMA,
            baseWidth = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE.x,
            baseHeight = PlaybackSubtitlePlacement.PANORAMA_SCREEN_SIZE.y,
            basePosition = Vec3f(0f, 1.5f, 0f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = PlaybackSubtitlePlacement.PANORAMA_CONTROLS_RESERVED_BOTTOM_FRACTION,
            panoramaDockedControlsAnchor = controlsAnchor,
            panoramaDockedControlsDistanceMeters = 1.10f
        )
        assertEquals(-2.2f, panoramaHidden.position.z, 1e-4f)
        assertEquals(-1.10f, panoramaShown.position.z, 1e-4f)
        assertEquals(
            controlsAnchor.y + PANORAMA_DOCKED_SUBTITLE_CLEARANCE_METERS,
            panoramaShown.position.y - panoramaShown.scale.y * 0.5f,
            1e-4f
        )
        assertEquals(panoramaHidden.scale.y * 0.5f, panoramaShown.scale.y, 1e-4f)

        val dockedHidden = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.DOCKED,
            baseWidth = 6.0f,
            baseHeight = 3.375f,
            basePosition = Vec3f(0f, 2.5f, -8.0f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = 0f
        )
        val dockedControlsOpen = resolveSubtitleQuadTransform(
            bounds = bottomSub,
            presentation = PlaybackPresentation.DOCKED,
            baseWidth = 6.0f,
            baseHeight = 3.375f,
            basePosition = Vec3f(0f, 2.5f, -8.0f),
            baseRotation = Quat4f.IDENTITY,
            reservedBottomFraction = PlaybackSubtitlePlacement.PANORAMA_CONTROLS_RESERVED_BOTTOM_FRACTION
        )
        assertEquals(dockedHidden.position.y, dockedControlsOpen.position.y, 1e-6f)
        assertEquals(dockedHidden.scale.y, dockedControlsOpen.scale.y, 1e-6f)
    }

    @Test
    fun dockedPoseSolverContracts() {
        val qrDesc = EnvironmentSceneCatalog.descriptor(CinemaEnvironmentId.QUIET_ROOM)
        val restPose = EnvironmentScreenRestPose.fromAxes(
            center = Vec3f(0f, 1.5f, -3.5f),
            right = Vec3f(1f, 0f, 0f),
            up = Vec3f(0f, 1f, 0f),
            normal = Vec3f(0f, 0f, 1f),
            halfWidth = 1.5f * 16f / 18f,
            halfHeight = 0.75f
        )
        val pose = PlaybackDockedPoseSolver.solve(
            transform = PlaybackSurfaceTransform(distance = 5.0, elevationDegrees = 10.0, scale = 2.0, viewerHeight = 0.5),
            geometry = qrDesc.geometry,
            restPose = restPose,
            meshSize = Vec2f(16f / 9f, 1f)
        )
        assertEquals(5.0f, pose.effectiveDistance, 1e-4f)
        assertEquals(1.0f, pose.halfHeight, 1e-4f)
        assertEquals(2.0f, pose.meshScale, 1e-4f)
        assertTrue(abs(pose.roomPosition.z) > 0.1f)

        val tidalDesc = EnvironmentSceneCatalog.descriptor(CinemaEnvironmentId.TIDAL)
        val tidalRest = EnvironmentScreenRestPose.fromAxes(
            center = Vec3f(0f, 3.0f, -14.450059f),
            right = Vec3f(1f, 0f, 0f),
            up = Vec3f(0f, 1f, 0f),
            normal = Vec3f(0f, 0f, 1f),
            halfWidth = 10.0f * 16f / 18f,
            halfHeight = 5.0f
        )
        val tidalPose = PlaybackDockedPoseSolver.solve(
            transform = PlaybackSurfaceTransform(distance = 14.450059, elevationDegrees = 0.0, scale = 10.0, viewerHeight = 0.0),
            geometry = tidalDesc.geometry,
            restPose = tidalRest
        )
        assertEquals(0f, tidalPose.roomPosition.z, 1e-4f)
        assertEquals(-14.450059f, tidalPose.center.z, 1e-4f)
    }

    @Test
    fun dockingRegionsResolveScreenRestPoses() {
        val matrix = Mat4f(
            col0 = Vec3f(1f, 0f, 0f),
            col1 = Vec3f(0f, 1f, 0f),
            col2 = Vec3f(0f, 0f, 1f),
            col3 = Vec3f(0f, 2.0f, -4.0f)
        )
        val pose = EnvironmentScreenRestPose.fromDockingRegionTransform(matrix, width = 3.55f, screenHeight = 2.0f)
        assertEquals(4.0f, pose.distance, 1e-5f)
        assertEquals(1.0f, pose.bottomHeight, 1e-5f)
        assertEquals(0f, pose.yawRadians, 1e-5f)
    }

    @Test
    fun playbackPanelExpansionContracts() {
        val expansion = PlaybackPanelExpansion()
        assertFalse(expansion.isExpanded)
        assertTrue(expansion.isShowing(PlaybackPanelExpansion.Layout.COLLAPSED))

        expansion.toggle(PlaybackPanelExpansion.Layout.SETTINGS)
        assertTrue(expansion.isExpanded)
        assertTrue(expansion.isShowing(PlaybackPanelExpansion.Layout.SETTINGS))

        expansion.request(PlaybackPanelExpansion.Layout.TIMELINE)
        assertTrue(expansion.isShowing(PlaybackPanelExpansion.Layout.TIMELINE))

        expansion.toggle(PlaybackPanelExpansion.Layout.TIMELINE)
        assertFalse(expansion.isExpanded)
    }

    @Test
    fun presentationFamiliesTargetsAndEdges() {
        assertEquals(PresentationContentFamily.FLAT, PlaybackPresentation.WINDOW.contentFamily)
        assertEquals(PresentationContentFamily.FLAT, PlaybackPresentation.DOCKED.contentFamily)
        assertEquals(PresentationContentFamily.PANORAMIC, PlaybackPresentation.PORTAL.contentFamily)
        assertEquals(PresentationContentFamily.PANORAMIC, PlaybackPresentation.PANORAMA.contentFamily)

        assertEquals(PlaybackPresentation.DOCKED, PlaybackPresentation.WINDOW.enterImmersiveTarget())
        assertEquals(PlaybackPresentation.PANORAMA, PlaybackPresentation.PORTAL.enterImmersiveTarget())
        assertNull(PlaybackPresentation.DOCKED.enterImmersiveTarget())
        assertEquals(PlaybackPresentation.WINDOW, PlaybackPresentation.DOCKED.exitImmersiveTarget())
        assertEquals(PlaybackPresentation.PORTAL, PlaybackPresentation.PANORAMA.exitImmersiveTarget())
        assertNull(PlaybackPresentation.WINDOW.exitImmersiveTarget())
    }

    @Test
    fun environmentSceneToggleRoundTrip() {
        val session = PlaybackSessionModel()
        assertEquals(EnvironmentContext.None, session.environmentContext)
        session.toggleEnvironmentPreview()
        assertEquals(CinemaEnvironmentId.TIDAL, session.environmentContext.environment)
        val req = session.pendingSpatialPlatformEffect!!
        assertEquals(SpatialPlatformEffect.PresentEnvironmentPreview, req.effect)
        val execId = UUID.randomUUID()
        assertTrue(session.claimSpatialPlatformEffect(req.id, execId))
        session.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(req.id, execId, null, SpatialPlatformEffectOutcome.Succeeded)
            )
        )

        session.toggleEnvironmentPreview()
        val dismissReq = session.pendingSpatialPlatformEffect!!
        assertEquals(SpatialPlatformEffect.DismissEnvironmentPreview, dismissReq.effect)
        val dismissExec = UUID.randomUUID()
        assertTrue(session.claimSpatialPlatformEffect(dismissReq.id, dismissExec))
        session.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(dismissReq.id, dismissExec, null, SpatialPlatformEffectOutcome.Succeeded)
            )
        )
        assertEquals(EnvironmentContext.None, session.environmentContext)
    }

    @Test
    fun deliveryAccessibilityFacts() {
        val fields = PlaybackDeliveryAccessibility.fields(
            sourcePixelFormat = "x420",
            destinationPixelFormat = "p420",
            dolbyVisionProfile = 8,
            dolbyVisionCrossCompatibilityId = 1,
            audioDelivery = AudioDeliveryObservation(
                providerKind = "ffmpeg",
                sourceCodecName = "truehd",
                isFloatPcm = true,
                isInterleaved = false,
                sampleCount = 4800,
                presentationTimestampsMonotonic = true,
                timestampObservationCount = 50,
                trueHdDecoderInputPacketCount = 120,
                trueHdDecoderBatchCount = 10,
                trueHdAggregatedDecoderBatchCount = 4,
                trueHdOutputSampleBufferCount = 10,
                trueHdLastDecoderBatchInputPacketCount = 12
            )
        )
        assertTrue(fields.contains("sourcePixelFormat=x420"))
        assertTrue(fields.contains("dolbyVisionProfile=8"))
        assertTrue(fields.contains("dolbyVisionCrossCompatibilityID=1"))
        assertTrue(fields.contains("audioSourceCodec=truehd"))
        assertTrue(fields.contains("audioTrueHDAggregatedDecoderBatchCount=4"))
    }

    @Test
    fun spatialPlatformWindowAndResidencyPolicies() {
        assertEquals(SpatialPlatformPushedWindow.NONE, SpatialPlatformPlaybackWindowPolicy.pushedWindow(PlaybackResidency.Browsing))
        assertEquals(SpatialPlatformPushedWindow.PLAYER, SpatialPlatformPlaybackWindowPolicy.pushedWindow(PlaybackResidency.Playing(PlaybackHost.WINDOW)))
        assertEquals(SpatialPlatformPushedWindow.IMMERSIVE_SPACE, SpatialPlatformPlaybackWindowPolicy.pushedWindow(PlaybackResidency.Playing(PlaybackHost.IMMERSIVE_SPACE)))

        assertTrue(SpatialPlatformBrowserWindowVisibilityPolicy.hidesBrowser(SpatialPlatformWindowIdentity.MAIN, PlaybackResidency.Playing(PlaybackHost.WINDOW)))
        assertFalse(SpatialPlatformBrowserWindowVisibilityPolicy.hidesBrowser(SpatialPlatformWindowIdentity.MAIN, PlaybackResidency.Browsing))
        assertFalse(SpatialPlatformBrowserWindowVisibilityPolicy.hidesBrowser(SpatialPlatformWindowIdentity.PLAYER, PlaybackResidency.Playing(PlaybackHost.WINDOW)))

        val enterActions = SpatialPlatformPlaybackWindowPolicy.actions(
            SpatialPlatformPlaybackWindowTransition.EnterImmersivePlayback(PresentationContentFamily.FLAT),
            SpatialPlatformPlayerWindowState.OPEN,
            retainsPlayerWindowDuringDockEntry = true
        )
        assertEquals(listOf(SpatialPlatformPlaybackWindowAction.OPEN_IMMERSIVE_SPACE), enterActions)

        val enterAndDismiss = SpatialPlatformPlaybackWindowPolicy.actions(
            SpatialPlatformPlaybackWindowTransition.EnterImmersivePlayback(PresentationContentFamily.PANORAMIC),
            SpatialPlatformPlayerWindowState.OPEN,
            retainsPlayerWindowDuringDockEntry = true
        )
        assertEquals(
            listOf(SpatialPlatformPlaybackWindowAction.OPEN_IMMERSIVE_SPACE, SpatialPlatformPlaybackWindowAction.DISMISS_PLAYER_WINDOW),
            enterAndDismiss
        )
    }

    @Test
    fun revealRefreshRealityViewAndOverlayPolicies() {
        assertTrue(PortalPlaybackViewportRefreshPolicy.requiresRefresh(SpatialPlatformPlaybackWindowTransition.CollapseImmersivePlayback(PresentationContentFamily.PANORAMIC)))
        assertFalse(PortalPlaybackViewportRefreshPolicy.requiresRefresh(SpatialPlatformPlaybackWindowTransition.ExitImmersivePlayback(PresentationContentFamily.PANORAMIC)))

        val refresh = PortalPlaybackViewportRefreshState()
        val rev = refresh.request()
        assertFalse(refresh.hasApplied(rev))
        refresh.recordApplied(rev)
        assertTrue(refresh.hasApplied(rev))

        assertEquals(
            PlaybackRealityViewTopologyWriteDecision.ALLOWED,
            PlaybackRealityViewTopologyWritePolicy.decision(true, false, false)
        )
        assertEquals(
            PlaybackRealityViewTopologyWriteDecision.ENTITY_OWNED_BY_ANOTHER_ACTIVE_HOST,
            PlaybackRealityViewTopologyWritePolicy.decision(true, true, false)
        )

        val sched = PlaybackRealityViewUpdateSchedulingState()
        assertEquals(PlaybackRealityViewUpdateSchedulingState.Submission.START, sched.submit())
        assertEquals(PlaybackRealityViewUpdateSchedulingState.Submission.QUEUE_LATEST, sched.submit())
        assertEquals(PlaybackRealityViewUpdateSchedulingState.Completion.START_LATEST, sched.complete())
        assertEquals(PlaybackRealityViewUpdateSchedulingState.Completion.IDLE, sched.complete())

        assertEquals(PlayerWindowSystemOverlayVisibility.AUTOMATIC, PlayerWindowSystemOverlayPolicy.visibility(true))
        assertEquals(PlayerWindowSystemOverlayVisibility.HIDDEN, PlayerWindowSystemOverlayPolicy.visibility(false))
        assertFalse(PlayerWindowGlassPolicy.showsGlass(RuntimeVisualPresentationState.VIDEO_VISIBLE, false, true))
        assertTrue(PlayerWindowGlassPolicy.showsGlass(RuntimeVisualPresentationState.AUDIO_VISIBLE, false, true))
        assertFalse(WindowPlaybackLoadingVisibility.shouldShow(false, PlaybackLoadingVisibility.LOADING, true))
        assertTrue(WindowPlaybackLoadingVisibility.shouldShow(false, PlaybackLoadingVisibility.LOADING, false))
    }

    @Test
    fun subtitleSurfacePlacementAndRejectionContracts() {
        val tracker = PlaybackSubtitleRejectionTracker()
        val facts = mutableListOf<String>()
        val bad = SubtitleFrameSpec(contentWidth = 0, byteCount = 0)
        tracker.process(bad) { facts.add(it) }
        tracker.process(bad) { facts.add(it) }
        assertEquals(1, facts.size)
        assertFalse(tracker.isEnabled)

        tracker.process(SubtitleFrameSpec()) { facts.add(it) }
        assertTrue(tracker.isEnabled)

        assertTrue(PlaybackSubtitlePlacement.pinsToLowerCenter(PlaybackPresentation.PORTAL))
        assertTrue(PlaybackSubtitlePlacement.pinsToLowerCenter(PlaybackPresentation.PANORAMA))
        assertFalse(PlaybackSubtitlePlacement.pinsToLowerCenter(PlaybackPresentation.WINDOW))
    }

    @Test
    fun gazeFollowChromeOcclusionPanoramaShellAndDockPlacement() {
        val gaze = LazyGazeFollow()
        gaze.advance(0f, 0f, 0.1f)
        gaze.advance(0.05f, 0f, 0.1f)
        assertFalse(gaze.isChasing)
        gaze.advance(0.5f, 0f, 0.1f)
        assertTrue(gaze.isChasing)
        assertTrue(gaze.yaw > 0f)

        val bottomOcclusion = PlaybackWindowChromeOcclusion.bottomFraction(80.0, 400.0)
        assertEquals(0.13f, bottomOcclusion, 1e-4f)
        val region = WindowPlaybackSurfaceGeometry.interactionRegion(
            screenSize = Vec2f(16f / 9f, 1f),
            verticalFill = 1f,
            occlusion = PlaybackWindowChromeOcclusion(topFraction = 0.1f, bottomFraction = 0.2f),
            thickness = 0.02f,
            frontOffset = 0.01f
        )
        assertNotNull(region)
        assertEquals(0.7f, region!!.size.y, 1e-4f)

        val panels180 = PlaybackPanoramaTapShellGeometry.panelNames(PlaybackProjectionType.EQUIRECTANGULAR_180, 180)
        assertEquals(5, panels180.size)
        val panels360 = PlaybackPanoramaTapShellGeometry.panelNames(PlaybackProjectionType.EQUIRECTANGULAR_360, 360)
        assertEquals(6, panels360.size)
    }

    @Test
    fun menuFocusAndControlsAutoHide() {
        val session = PlaybackSessionModel()
        session.showControls = true
        assertTrue(session.canAutoHideControls)
        session.systemMenuPresentationChanged(PlaybackMenuPresentationEvent.OPENED, atSeconds = 10.0)
        assertTrue(session.windowSecondaryMenuIsPresented)
        assertTrue(session.isControlsFocused)
        assertFalse(session.canAutoHideControls)

        session.systemMenuPresentationChanged(PlaybackMenuPresentationEvent.CLOSED_AFTER_SELECTION, atSeconds = 15.0)
        assertFalse(session.windowSecondaryMenuIsPresented)
        assertFalse(session.isControlsFocused)
        assertTrue(session.canAutoHideControls)
    }

    @Test
    fun platformControlPoliciesAndModeRetry() {
        assertTrue(
            SpatialPlatformPresentationFailurePolicy.shouldStopPlayback(
                SpatialPlatformEffect.EnterImmersivePlayback(PresentationContentFamily.FLAT),
                SpatialPlatformPresentationFailureRecovery.UNAVAILABLE
            )
        )
        assertFalse(
            SpatialPlatformPresentationFailurePolicy.shouldStopPlayback(
                SpatialPlatformEffect.EnterImmersivePlayback(PresentationContentFamily.FLAT),
                SpatialPlatformPresentationFailureRecovery.PREVIOUS_PRESENTATION_RESTORED
            )
        )
        assertFalse(SpatialPlatformPresentationFailurePolicy.showsUserVisibleIssue(SpatialPlatformEffect.CollapseImmersivePlayback(PresentationContentFamily.FLAT)))

        val retry = PlaybackModeRequestRetry()
        assertEquals(
            PlaybackModeRecoveryAction.REQUEST_MODES_AGAIN,
            retry.recoveryAction(PlaybackPresentation.PANORAMA, "full", "portal", "disabled", "disabled", 1.0)
        )
        assertEquals(
            PlaybackModeRecoveryAction.NONE,
            retry.recoveryAction(PlaybackPresentation.PANORAMA, "full", "portal", "disabled", "disabled", 1.1)
        )
        assertEquals(
            PlaybackModeRecoveryAction.EXHAUSTED,
            retry.recoveryAction(PlaybackPresentation.PANORAMA, "full", "portal", "disabled", "disabled", 5.0)
        )
    }

    @Test
    fun formatSettlementPixelProofAndImmersionContracts() {
        assertTrue(
            SpatialPlaybackSurfaceSettlementPolicy.contentTypeMatches(
                PlaybackProjectionType.EQUIRECTANGULAR_180,
                SourceVideoContentKind.HALF_EQUIRECTANGULAR,
                MediaFormatProvenance.SOURCE,
                "halfEquirectangular"
            )
        )
        assertTrue(
            SpatialPlaybackSurfaceSettlementPolicy.explicitOverrideAdoptionIsConfirmed(
                projection = PlaybackProjectionType.EQUIRECTANGULAR_360,
                stereoLayout = PlaybackStereoLayout.SIDE_BY_SIDE,
                provenance = MediaFormatProvenance.USER_OVERRIDE,
                acceptedRendererProjectionKind = "equirectangular",
                desiredImmersiveViewingMode = "portal",
                observedImmersiveViewingMode = "portal",
                observedViewingMode = "stereo"
            )
        )
        val record = PresentationStateRecord("tech-1", "panorama", "settled", displayedPixelBuffer = true)
        val identity = PlaybackPresentationSurfacePixelIdentity("tech-1", 4L, 2L)
        assertTrue(
            PresentationTransitionCommitPolicy.surfacePixelIdentityIsCurrent(
                record, PlaybackPresentation.PANORAMA, identity, identity, PlaybackProductLifecycle.PLAYING
            )
        )
        assertEquals(
            1.0,
            SpatialImmersiveSpacePolicy.openingInitialAmount(
                SpatialImmersiveSpaceOpeningContext.Playback(PlaybackPresentation.PANORAMA),
                0.5
            )!!,
            1e-6
        )
        assertEquals(
            0.3,
            SpatialImmersiveSpacePolicy.normalized(0.1)!!,
            1e-6
        )
    }

    @Test
    fun bindingAppearanceSeekAndObservationContracts() {
        assertTrue(
            PlaybackPresentationRendererBindingPolicy.shouldBindRenderer(
                forPresentation = PlaybackPresentation.WINDOW,
                settledPresentation = PlaybackPresentation.WINDOW,
                previousPresentation = PlaybackPresentation.WINDOW,
                targetPresentation = PlaybackPresentation.DOCKED,
                sourceRendererMayRelease = false,
                targetRendererMayBind = false
            )
        )
        assertFalse(
            PlaybackPresentationRendererBindingPolicy.shouldBindRenderer(
                forPresentation = PlaybackPresentation.DOCKED,
                settledPresentation = PlaybackPresentation.WINDOW,
                previousPresentation = PlaybackPresentation.WINDOW,
                targetPresentation = PlaybackPresentation.DOCKED,
                sourceRendererMayRelease = false,
                targetRendererMayBind = false
            )
        )
        assertEquals(0.25, PlaybackSeekPresentation.target(locationX = 35.0, travelWidth = 100.0, thumbDiameter = 20.0), 1e-6)
        assertTrue(PlaybackSeekPresentation.pendingTargetHasSettled(0.5, 0.501, 100.0))

        val obs = SpatialPlatformWindowObservation()
        obs.record(SpatialPlatformWindowResidency.OPEN, SpatialPlatformWindowIdentity.PLAYER)
        assertEquals(SpatialPlatformWindowResidency.OPEN, obs.residency(SpatialPlatformWindowIdentity.PLAYER))
        assertEquals(1L, obs.revision(SpatialPlatformWindowIdentity.PLAYER))
    }

    @Test
    fun executionLeaseTransportSeekAndOutputVerification() {
        val registry = SpatialPlatformExecutionLeaseRegistry<String>()
        val capId = UUID.randomUUID()
        registry.register("executor-1", capId, makePreferred = true)
        val reqId = UUID.randomUUID()
        val claim = registry.claim(reqId, "session-1")
        assertNotNull(claim)
        assertTrue(registry.isLive(claim!!.lease))
        assertNull(registry.claim(UUID.randomUUID(), "session-1"))
        registry.finish(claim.lease)
        assertFalse(registry.isLive(claim.lease))

        val base = PlaybackOutputObservation(
            capturedAtSeconds = 1.0,
            mediaSessionId = "ms-1",
            streamEpoch = 1L,
            lifecycle = PlaybackProductLifecycle.PLAYING,
            positionSeconds = 10.0,
            videoSampleCount = 24L,
            acceptedRendererInputCount = 24L,
            decoderBootstrapComplete = true,
            requestedPlaybackRate = 1f,
            actualTimebaseRate = 1f,
            realityKitRendererBound = true,
            videoComponentReady = true,
            displayedPixelBuffer = true,
            hasAudio = true,
            audioSampleBufferCount = 48L,
            audioRendererSampleBufferCount = 48L,
            audioRendererStreamEpoch = 1L,
            audioRendererStatus = "rendering",
            audioRendererVolume = 1f,
            audioRendererMuted = false,
            audioRendererError = null,
            audioSessionActive = true,
            audioSessionCategory = "AVAudioSessionCategoryPlayback",
            audioSessionMode = "AVAudioSessionModeMoviePlayback",
            audioSessionOutputPortTypes = listOf("Headphones"),
            systemOutputVolume = 0.5f
        )
        assertEquals(PlaybackOutputBoundary.SECOND_OBSERVATION, PlaybackOutputVerification.firstIncompleteBoundary(base, null))
        val next = base.copy(capturedAtSeconds = 2.0, positionSeconds = 11.0, videoSampleCount = 48L, audioSampleBufferCount = 96L)
        assertEquals(PlaybackOutputBoundary.READY, PlaybackOutputVerification.firstIncompleteBoundary(next, base))
    }

    @Test
    fun orderedPresentationPairMatrix() {
        val allowedPairs = mapOf(
            (PlaybackPresentation.WINDOW to PlaybackPresentation.PORTAL) to PresentationEdge.PROJECTION_SWAP,
            (PlaybackPresentation.PORTAL to PlaybackPresentation.WINDOW) to PresentationEdge.PROJECTION_SWAP,
            (PlaybackPresentation.WINDOW to PlaybackPresentation.DOCKED) to PresentationEdge.ENTER_IMMERSIVE,
            (PlaybackPresentation.DOCKED to PlaybackPresentation.WINDOW) to PresentationEdge.EXIT_IMMERSIVE,
            (PlaybackPresentation.DOCKED to PlaybackPresentation.PORTAL) to PresentationEdge.EXIT_IMMERSIVE,
            (PlaybackPresentation.PORTAL to PlaybackPresentation.PANORAMA) to PresentationEdge.ENTER_IMMERSIVE,
            (PlaybackPresentation.PANORAMA to PlaybackPresentation.PORTAL) to PresentationEdge.EXIT_IMMERSIVE,
            (PlaybackPresentation.PANORAMA to PlaybackPresentation.WINDOW) to PresentationEdge.EXIT_IMMERSIVE
        )
        for (src in PlaybackPresentation.entries) {
            for (dst in PlaybackPresentation.entries) {
                val expected = when {
                    src == dst -> PresentationEdge.IN_PLACE
                    allowedPairs.containsKey(src to dst) -> allowedPairs.getValue(src to dst)
                    else -> PresentationEdge.ILLEGAL
                }
                assertEquals(expected, PlaybackPresentation.edge(src, dst))
            }
        }
    }

    @Test
    fun presentationModelStateMachineContracts() {
        val model = PlaybackPresentationModel()
        val ctx = SpatialPlaybackTransitionContext("ms-1", wasPlaying = true)
        val tr = model.requestPresentation(PlaybackPresentation.DOCKED, CinemaEnvironmentId.QUIET_ROOM, playbackContext = ctx)
        assertEquals(PlaybackPresentation.DOCKED, tr.targetPresentation)
        val req = model.pendingSpatialPlatformEffect!!
        val exec = UUID.randomUUID()
        assertTrue(model.claimSpatialPlatformEffect(req.id, exec))

        val rolledBack = model.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(req.id, exec, "ms-1", SpatialPlatformEffectOutcome.Failed(SpatialPlatformEffectFailure.IMMERSIVE_SPACE_UNAVAILABLE))
            )
        )
        assertTrue(rolledBack is SpatialPlatformEffectResolution.PresentationRolledBack)
        assertEquals(PlaybackPresentation.WINDOW, model.presentation)
        assertNull(model.transition)

        val tr2 = model.requestPresentation(PlaybackPresentation.DOCKED, CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK, ctx)
        val req2 = model.pendingSpatialPlatformEffect!!
        val exec2 = UUID.randomUUID()
        assertTrue(model.claimSpatialPlatformEffect(req2.id, exec2))
        val committed = model.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(req2.id, exec2, "ms-1", SpatialPlatformEffectOutcome.Succeeded)
            )
        )
        assertEquals(SpatialPlatformEffectResolution.PresentationCommitted(PlaybackPresentation.DOCKED), committed)
        assertEquals(PlaybackPresentation.DOCKED, model.presentation)
        assertEquals(tr2.targetEnvironment, model.environmentContext)
    }

    @Test
    fun doubleTapDuringOpeningSummonsControls() {
        val sm = PlaybackSurfaceGestureState()
        val ctx = PlaybackSurfaceGestureContext(controlsVisible = false, enabled = true, transportSettled = false)
        sm.begin(0.0, 1200.0, ctx)
        sm.end(0.05, ctx)
        sm.begin(0.15, 1200.0, ctx)
        val effects = sm.end(0.20, ctx)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.ToggleControls), effects)
    }

    @Test
    fun singleTapDuringOpeningNeverPauses() {
        val sm = PlaybackSurfaceGestureState()
        val ctx = PlaybackSurfaceGestureContext(controlsVisible = false, enabled = true, transportSettled = false)
        sm.begin(0.0, 1200.0, ctx)
        sm.end(0.05, ctx)
        val effects = sm.advance(0.45, ctx)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.ToggleControls), effects)
        assertFalse(effects.contains(PlaybackSurfaceGestureEffect.TogglePlayback))
    }

    @Test
    fun doubleTapWhenSettledTogglesPlayback() {
        val sm = PlaybackSurfaceGestureState()
        val ctx = PlaybackSurfaceGestureContext(controlsVisible = false, enabled = true, transportSettled = true)
        sm.begin(0.0, 1200.0, ctx)
        sm.end(0.05, ctx)
        sm.begin(0.15, 1200.0, ctx)
        val effects = sm.end(0.20, ctx)
        assertEquals(listOf(PlaybackSurfaceGestureEffect.TogglePlayback), effects)
    }

    @Test
    fun unsettledTransportRefusesToggleIntent() {
        val intent = PlaybackSurfaceTransportIntent()
        assertNull(intent.toggle(isPlaying = true, settled = false))
        assertNull(intent.desiredPlaying)
    }

    @Test
    fun doubleTapDuringOpeningDoesNotPauseRuntime() {
        var now = 0.0
        val host = object : GestureControllerRuntimeHost {
            override var observationGeneration = 1L
            override var isStreamingPlayback = false
            override var productLifecycle = PlaybackProductLifecycle.LOADING
            override var playbackPosition = PlaybackPosition(0.0, 600.0)
            override var currentPlaybackRate = 1.0
            override var surfaceTransportIsSettled = false
            var toggled = 0
            override fun togglePlaybackFromSurfaceGesture() { toggled += 1 }
            override fun setRateFromSurfaceGesture(rate: Double) {}
            override fun setSurfaceGestureSeekPreviewActive(active: Boolean) {}
            override fun seekFromSurfaceGesture(targetSeconds: Double, wasPlaying: Boolean) {}
            override fun discardSurfaceTransportIntent() {}
        }
        val session = PlaybackSessionModel()
        val controller = PlaybackSurfaceGestureController(host, session) { now }
        val owner = UUID.randomUUID()

        controller.begin(owner)
        now = 0.05
        controller.end(owner)
        now = 0.15
        controller.begin(owner)
        now = 0.20
        controller.end(owner)

        assertEquals(0, host.toggled)
        assertTrue(session.showControls)
    }

    @Test
    fun seekFeedbackGeometryAndReadout() {
        assertEquals(160.0, PlaybackSurfaceSeekFeedbackGeometry.position(10.0, 10.0), 1e-6)
        assertTrue(PlaybackSurfaceSeekFeedbackGeometry.position(20.0, 10.0) > 160.0)
        assertTrue(PlaybackSurfaceSeekFeedbackGeometry.position(0.0, 10.0) < 160.0)
        assertEquals(listOf(-10.0, 0.0, 10.0, 20.0), PlaybackSurfaceSeekFeedbackGeometry.ticks(-10.0..20.0, 10.0))
        assertEquals("+15 S", PlaybackSurfaceSeekFeedbackGeometry.signedOffset(15.0))
        assertEquals("−10 S", PlaybackSurfaceSeekFeedbackGeometry.signedOffset(-10.0))
    }

    @Test
    fun testScreenPositionPersistenceRoundTripIsolationUnclampedAndLegacyFallback() {
        val store = ScreenPositionStore()
        store.savePosition("quietRoom", 4.5, 10.0, 2.25, 0.4)
        store.savePosition("tidal", 14.45, 5.0, 10.0, 0.0)

        val qr = store.loadPosition("quietRoom")!!
        val tidal = store.loadPosition("tidal")!!
        assertEquals(4.5, qr.distanceMeters, 1e-6)
        assertEquals(10.0, qr.elevationDegrees, 1e-6)
        assertEquals(2.25, qr.screenScale, 1e-6)
        assertEquals(0.4, qr.viewerHeightMeters, 1e-6)
        assertEquals(14.45, tidal.distanceMeters, 1e-6)

        store.putRawJson("legacy", """{"distanceMeters": 5.0}""")
        val legacy = store.loadPosition("legacy")!!
        assertEquals(5.0, legacy.distanceMeters, 1e-6)
        assertEquals(PlaybackDockedPlacementLimits.fallback.defaultScreenHeight, legacy.screenScale, 1e-6)
        assertEquals(0.0, legacy.viewerHeightMeters, 1e-6)
    }

    @Test
    fun serializedLaneOrderingAndRetryReuse() = runBlocking {
        val lane = SpatialPlatformSerializedActionLane()
        val order = mutableListOf<Int>()
        val gate = CompletableDeferred<Unit>()
        val first = async {
            lane.perform(isLive = { true }) {
                order.add(1)
                gate.await()
                order.add(2)
                "one"
            }
        }
        delay(20L)
        val second = async {
            lane.perform(isLive = { true }) {
                order.add(3)
                "two"
            }
        }
        delay(20L)
        gate.complete(Unit)
        assertEquals("one", first.await())
        assertEquals("two", second.await())
        assertEquals(listOf(1, 2, 3), order)
    }

    @Test
    fun provenanceAndOpenWaitOutcomes() {
        val prov = SpatialPlatformImmersiveRequestProvenanceRegistry()
        val req1 = UUID.randomUUID()
        assertEquals(SpatialPlatformImmersiveRequestProvenance.PREEXISTING, prov.provenance(req1, observingOpenSpace = true))
        val req2 = UUID.randomUUID()
        assertNull(prov.provenance(req2, observingOpenSpace = false))
        prov.recordOpenedSpace(req2)
        assertEquals(SpatialPlatformImmersiveRequestProvenance.OPENED_BY_REQUEST, prov.provenance(req2, observingOpenSpace = true))

        val obs = SpatialPlatformImmersiveSpaceObservation()
        val rev0 = obs.revision
        assertEquals(SpatialPlatformImmersiveOpenWaitOutcome.PENDING, obs.openWaitOutcome(rev0))
        obs.record(SpatialPlatformImmersiveSpaceResidency.OPEN)
        assertEquals(SpatialPlatformImmersiveOpenWaitOutcome.CONFIRMED, obs.openWaitOutcome(rev0))
        obs.record(SpatialPlatformImmersiveSpaceResidency.CLOSED)
        assertEquals(SpatialPlatformImmersiveOpenWaitOutcome.REVOKED, obs.openWaitOutcome(rev0))
    }

    @Test
    fun availabilityDefaultsAbandonmentAndStopReplacement() {
        assertEquals(
            PlaybackPresentation.PORTAL,
            PlaybackPresentationAvailability.presentationAfterApplying(MediaFormat(PlaybackProjectionType.EQUIRECTANGULAR_180))
        )
        assertEquals(
            PlaybackPresentation.WINDOW,
            PlaybackPresentationAvailability.presentationAfterApplying(MediaFormat(PlaybackProjectionType.FLAT))
        )
        val model = PlaybackPresentationModel()
        val ctx = SpatialPlaybackTransitionContext("ms-1", wasPlaying = true)
        model.requestPresentation(PlaybackPresentation.DOCKED, CinemaEnvironmentId.QUIET_ROOM, playbackContext = ctx)
        val req = model.pendingSpatialPlatformEffect!!
        val exec = UUID.randomUUID()
        assertTrue(model.claimSpatialPlatformEffect(req.id, exec))
        assertEquals(
            SpatialPlatformEffectResolution.PlatformFactRecorded,
            model.receiveSpatialPlatformResult(SpatialPlatformResultEvent.EffectExecutionAbandoned(req.id, exec))
        )
        assertFalse(model.isTransitionExecutionOccupied)

        model.requestStoppedPlaybackCleanup(closesEnvironment = true)
        assertEquals(PlaybackPresentation.WINDOW, model.presentation)
        assertEquals(EnvironmentContext.None, model.environmentContext)
        assertTrue(model.pendingSpatialPlatformEffect?.effect is SpatialPlatformEffect.NormalizeStoppedSpatialPlayback)
    }

    @Test
    fun fullSpatialPresentationLifecycleContracts() {
        val session = PlaybackSessionModel()
        session.recordImmersionAmount(0.65)
        val tr = session.requestPlaybackPresentation(
            presentation = PlaybackPresentation.PORTAL,
            mediaSessionId = "ms-1",
            wasPlaying = true
        )
        assertEquals(PlaybackPresentation.PORTAL, tr.targetPresentation)
        val swapReq = session.pendingSpatialPlatformEffect!!
        val swapExec = UUID.randomUUID()
        assertTrue(session.claimSpatialPlatformEffect(swapReq.id, swapExec))
        session.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(swapReq.id, swapExec, "ms-1", SpatialPlatformEffectOutcome.Succeeded)
            )
        )
        assertEquals(PlaybackPresentation.PORTAL, session.playbackPresentation)

        session.activateEnvironment(CinemaEnvironmentId.TIDAL, EnvironmentAppearance.DARK)
        session.requestPlaybackPresentation(
            presentation = PlaybackPresentation.PANORAMA,
            mediaSessionId = "ms-1",
            wasPlaying = true
        )
        val enterReq = session.pendingSpatialPlatformEffect!!
        val enterExec = UUID.randomUUID()
        assertTrue(session.claimSpatialPlatformEffect(enterReq.id, enterExec))
        session.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(enterReq.id, enterExec, "ms-1", SpatialPlatformEffectOutcome.Succeeded)
            )
        )
        assertEquals(PlaybackPresentation.PANORAMA, session.playbackPresentation)
        assertEquals(EnvironmentContext.None, session.environmentContext)

        session.requestPlaybackPresentation(
            presentation = PlaybackPresentation.PORTAL,
            mediaSessionId = "ms-1",
            wasPlaying = true
        )
        val exitReq = session.pendingSpatialPlatformEffect!!
        val exitExec = UUID.randomUUID()
        assertTrue(session.claimSpatialPlatformEffect(exitReq.id, exitExec))
        session.receiveSpatialPlatformResult(
            SpatialPlatformResultEvent.EffectCompleted(
                SpatialPlatformEffectResult(exitReq.id, exitExec, "ms-1", SpatialPlatformEffectOutcome.Succeeded)
            )
        )
        assertEquals(PlaybackPresentation.PORTAL, session.playbackPresentation)
        assertEquals(CinemaEnvironmentId.TIDAL, session.environmentContext.environment)
        assertEquals(0.65, session.immersiveSpaceOpeningInitialAmount!!, 1e-6)
    }

    @Test
    fun windowLayoutAndGeometryPolicies() {
        val standard = WindowPlaybackLayout.forMediaProfile(VideoResolution(1920, 1080))
        assertEquals(912f, standard.minimumWidthDp, 1e-3f)
        assertEquals(WindowPlaybackLayout.MINIMUM_HEIGHT_DP, standard.minimumHeightDp, 1e-3f)
        assertEquals(16f / 9f, standard.aspectRatio, 1e-4f)

        val diag = WindowPlaybackGeometryDiagnosticSnapshot.aspectLocked(standard)
        assertTrue(diag.accessibilityFields.contains("windowGeometryPolicyKind=aspectLocked"))
        assertEquals(WindowPlaybackGeometryDiagnosticSnapshot.PolicyKind.AUDIO_ONLY, WindowPlaybackGeometryDiagnosticSnapshot.audioOnly.policyKind)

        assertEquals(1088f, BrowserWindowLayout.MINIMUM_WIDTH_DP, 1e-3f)
        assertEquals(1536f, BrowserWindowLayout.DEFAULT_WIDTH_DP, 1e-3f)
    }

    @Test
    fun wideWindowRatiosKeepTopChromeVisible() {
        val ultraWide = WindowPlaybackLayout.forMediaProfile(VideoResolution(3840, 1080))
        assertTrue(ultraWide.minimumHeightDp >= WindowPlaybackLayout.MINIMUM_HEIGHT_DP - 1e-3f)
        assertTrue(ultraWide.minimumWidthDp >= WindowPlaybackLayout.MINIMUM_WIDTH_DP - 1e-3f)
        assertTrue(ultraWide.hasPlaybackAspectRatio(ultraWide.minimumWidthDp, ultraWide.minimumHeightDp))

        val regular = WindowPlaybackTopChromeLayout(containerHeight = 513f)
        assertEquals(WindowPlaybackTopChromeLayout.REGULAR_TOP_PADDING, regular.topPadding, 1e-3f)
        val compact = WindowPlaybackTopChromeLayout(containerHeight = 100f)
        assertEquals(WindowPlaybackTopChromeLayout.COMPACT_TOP_PADDING, compact.topPadding, 1e-3f)
        assertTrue(WindowPlaybackTopChromeLayout.occlusionFraction(68f, 513f) < 0.2f)
    }

    @Test
    fun immersiveControlsAttachmentAndPlacementGeometry() {
        val state = ImmersivePlaybackControlsPlacementState()
        val place = state.setVisible(true) as ImmersivePlaybackControlsPlacementState.Action.Place
        assertEquals(1L, place.revision)
        assertEquals(
            ImmersivePlaybackControlsPlacementState.Placement.HeadAnchor(1L),
            state.resolvePlacement(headAnchorIsAvailable = true)
        )
        assertNull(state.resolvePlacement(headAnchorIsAvailable = true))

        val hide = state.setVisible(false) as ImmersivePlaybackControlsPlacementState.Action.Hide
        assertEquals(1L, hide.lastPlacementRevision)

        val identity = Mat4f(
            col0 = Vec3f(1f, 0f, 0f),
            col1 = Vec3f(0f, 1f, 0f),
            col2 = Vec3f(0f, 0f, 1f),
            col3 = Vec3f(0f, 1.6f, 0f)
        )
        assertEquals(0f, ImmersivePlaybackControlsPlacementGeometry.headYaw(identity), 1e-5f)
        val placed = ImmersivePlaybackControlsPlacementGeometry.transform(identity)
        assertEquals(-2.0f, placed.translation.z, 1e-4f)
        assertEquals(0.8f, placed.translation.y, 1e-4f)
        assertEquals(ImmersivePlaybackControlsPlacementGeometry.PANEL_SCALE, placed.scale.x, 1e-4f)
    }

    @Test
    fun videoFormatEditingAndTopActionsContracts() {
        val actions = PlaybackTopActionsState()
        actions.toggleMenu(PlaybackTopSecondaryMenu.VIDEO_FORMAT)
        actions.projection = PlaybackProjectionType.EQUIRECTANGULAR_180
        actions.stereoLayout = PlaybackStereoLayout.SIDE_BY_SIDE
        val cancelled = actions.finishVideoFormatEditing(PlaybackVideoFormatEditingDecision.CANCEL)
        assertNull(cancelled)
        assertEquals(PlaybackProjectionType.FLAT, actions.projection)
        assertEquals(PlaybackStereoLayout.MONO, actions.stereoLayout)

        actions.toggleMenu(PlaybackTopSecondaryMenu.VIDEO_FORMAT)
        actions.projection = PlaybackProjectionType.CUSTOM_ANGLE
        actions.horizontalFieldOfViewDegrees = 220
        val committed = actions.finishVideoFormatEditing(PlaybackVideoFormatEditingDecision.APPLY)
        assertNotNull(committed)
        assertEquals(PlaybackProjectionType.CUSTOM_ANGLE, committed!!.projection)
        assertEquals(220, committed.horizontalFieldOfViewDegrees)

        val portalComp = PlaybackTopActionsComposition(PlaybackPresentation.PANORAMA)
        assertTrue(portalComp.showsPanoramaEntry)
        assertTrue(portalComp.showsVideoFormat)
        assertFalse(portalComp.showsDock)

        val windowComp = PlaybackTopActionsComposition(PlaybackPresentation.DOCKED)
        assertTrue(windowComp.showsDock)
        assertTrue(windowComp.showsVideoFormat)
        assertFalse(windowComp.showsPanoramaEntry)
    }
}
