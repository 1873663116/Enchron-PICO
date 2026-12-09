package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.environment.EnvironmentSceneCatalog
import com.xiongzhipeng.enchron.environment.EnvironmentSceneGeometry
import com.xiongzhipeng.enchron.environment.EnvironmentSurroundingsTint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

val PresentationContentFamily.mainWindowPresentation: PlaybackPresentation
    get() = when (this) {
        PresentationContentFamily.FLAT -> PlaybackPresentation.WINDOW
        PresentationContentFamily.PANORAMIC -> PlaybackPresentation.PORTAL
    }

val PresentationContentFamily.immersivePresentation: PlaybackPresentation
    get() = when (this) {
        PresentationContentFamily.FLAT -> PlaybackPresentation.DOCKED
        PresentationContentFamily.PANORAMIC -> PlaybackPresentation.PANORAMA
    }

sealed interface EnvironmentContext {
    val environment: CinemaEnvironmentId?
    val effect: EnvironmentAppearance?

    data object None : EnvironmentContext {
        override val environment: CinemaEnvironmentId? = null
        override val effect: EnvironmentAppearance? = null
    }

    data class Active(
        override val environment: CinemaEnvironmentId,
        override val effect: EnvironmentAppearance?
    ) : EnvironmentContext
}

data class PlaybackDockedPlacementLimits(
    val distanceRange: ClosedFloatingPointRange<Double>,
    val elevationRange: ClosedFloatingPointRange<Double>,
    val screenHeightRange: ClosedFloatingPointRange<Double>,
    val defaultDistance: Double,
    val defaultElevationDegrees: Double = 0.0,
    val defaultScreenHeight: Double,
    val viewerHeightRange: ClosedFloatingPointRange<Double> = VIEWER_HEIGHT_RANGE_METERS,
    val defaultViewerHeight: Double = 0.0
) {
    companion object {
        const val DISTANCE_STEP: Double = 0.5
        const val ELEVATION_STEP: Double = 5.0
        const val SCREEN_HEIGHT_STEP: Double = 0.25
        const val VIEWER_HEIGHT_STEP: Double = 0.1
        val VIEWER_HEIGHT_RANGE_METERS: ClosedFloatingPointRange<Double> = -2.0..2.0

        fun fromGeometry(geometry: EnvironmentSceneGeometry): PlaybackDockedPlacementLimits =
            PlaybackDockedPlacementLimits(
                distanceRange = geometry.distanceRangeMeters,
                elevationRange = geometry.elevationRangeDegrees,
                screenHeightRange = geometry.screenHeightRangeMeters,
                defaultDistance = geometry.defaultDistanceMeters,
                defaultScreenHeight = geometry.defaultScreenHeightMeters,
                viewerHeightRange = geometry.viewerHeightRangeMeters,
                defaultViewerHeight = geometry.defaultViewerHeightMeters
            )

        val fallback: PlaybackDockedPlacementLimits = fromGeometry(EnvironmentSceneCatalog.fallbackDescriptor.geometry)

        fun limits(environment: CinemaEnvironmentId): PlaybackDockedPlacementLimits =
            fromGeometry(EnvironmentSceneCatalog.geometry(environment))
    }
}

data class PlaybackDockedPlacement(
    val distanceMeters: Double,
    val elevationDegrees: Double,
    val screenScale: Double,
    val viewerHeightMeters: Double,
    val limits: PlaybackDockedPlacementLimits
) {
    companion object {
        fun create(
            distanceMeters: Double? = null,
            elevationDegrees: Double? = null,
            screenScale: Double? = null,
            viewerHeightMeters: Double? = null,
            limits: PlaybackDockedPlacementLimits = PlaybackDockedPlacementLimits.fallback
        ): PlaybackDockedPlacement = PlaybackDockedPlacement(
            distanceMeters = snapped(distanceMeters ?: limits.defaultDistance, limits.distanceRange, PlaybackDockedPlacementLimits.DISTANCE_STEP),
            elevationDegrees = snapped(elevationDegrees ?: limits.defaultElevationDegrees, limits.elevationRange, PlaybackDockedPlacementLimits.ELEVATION_STEP),
            screenScale = snapped(screenScale ?: limits.defaultScreenHeight, limits.screenHeightRange, PlaybackDockedPlacementLimits.SCREEN_HEIGHT_STEP),
            viewerHeightMeters = snapped(viewerHeightMeters ?: limits.defaultViewerHeight, limits.viewerHeightRange, PlaybackDockedPlacementLimits.VIEWER_HEIGHT_STEP),
            limits = limits
        )

        fun snapped(value: Double, range: ClosedFloatingPointRange<Double>, step: Double): Double {
            val span = range.endInclusive - range.start
            if (span <= 0.0) return range.start
            val safeStep = if (step > 0.0) step else span
            val index = round((value - range.start) / safeStep)
            val snapped = range.start + index * safeStep
            return snapped.coerceIn(range.start, range.endInclusive)
        }
    }
}

data class SavedScreenPosition(
    val environmentId: String,
    val distanceMeters: Double,
    val elevationDegrees: Double,
    val screenScale: Double,
    val viewerHeightMeters: Double = 0.0
)

class ScreenPositionStore {
    @Serializable
    private data class Entry(
        val distanceMeters: Double? = null,
        val elevationDegrees: Double? = null,
        val screenScale: Double? = null,
        val depthOffsetMeters: Double? = null,
        val verticalOffsetMeters: Double? = null,
        val angleDegrees: Double? = null
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val rawStorage = LinkedHashMap<String, String>()

    fun savePosition(
        environmentId: String,
        distanceMeters: Double,
        elevationDegrees: Double,
        screenScale: Double,
        viewerHeightMeters: Double
    ) {
        val entry = Entry(
            distanceMeters = distanceMeters,
            elevationDegrees = elevationDegrees,
            screenScale = screenScale,
            verticalOffsetMeters = viewerHeightMeters
        )
        rawStorage[KEY_PREFIX + environmentId] = json.encodeToString(entry)
    }

    fun putRawJson(environmentId: String, rawJson: String) {
        rawStorage[KEY_PREFIX + environmentId] = rawJson
    }

    fun loadPosition(environmentId: String): SavedScreenPosition? {
        val raw = rawStorage[KEY_PREFIX + environmentId] ?: return null
        val entry = runCatching { json.decodeFromString<Entry>(raw) }.getOrNull() ?: return null
        return SavedScreenPosition(
            environmentId = environmentId,
            distanceMeters = entry.distanceMeters ?: PlaybackDockedPlacementLimits.fallback.defaultDistance,
            elevationDegrees = entry.elevationDegrees ?: PlaybackDockedPlacementLimits.fallback.defaultElevationDegrees,
            screenScale = entry.screenScale ?: PlaybackDockedPlacementLimits.fallback.defaultScreenHeight,
            viewerHeightMeters = entry.verticalOffsetMeters ?: 0.0
        )
    }

    companion object {
        const val KEY_PREFIX: String = "enchron.screenPos."
    }
}

data class PlaybackPresentationTransition(
    val id: UUID = UUID.randomUUID(),
    val previousPresentation: PlaybackPresentation,
    val targetPresentation: PlaybackPresentation,
    val previousEnvironment: EnvironmentContext,
    val targetEnvironment: EnvironmentContext
)

sealed class PlaybackPresentationTransitionError : Exception() {
    data object TransitionInFlight : PlaybackPresentationTransitionError()
    data object PlatformEffectInFlight : PlaybackPresentationTransitionError()
    data object MediaSessionRequired : PlaybackPresentationTransitionError()
    data object AlreadyPresented : PlaybackPresentationTransitionError()
    data class IllegalEdge(val source: PlaybackPresentation, val target: PlaybackPresentation) : PlaybackPresentationTransitionError()
    data object DockedPresentationRequiresEnvironment : PlaybackPresentationTransitionError()
    data object EnvironmentPreviewRequiresWindow : PlaybackPresentationTransitionError()
    data object EnvironmentCardUnavailableInPanorama : PlaybackPresentationTransitionError()
}

data class SpatialPlaybackTransitionContext(
    val mediaSessionId: String,
    val wasPlaying: Boolean
)

sealed interface SpatialPlaybackTransportIntent {
    val mediaSessionId: String

    data class Pause(override val mediaSessionId: String) : SpatialPlaybackTransportIntent
    data class Resume(override val mediaSessionId: String) : SpatialPlaybackTransportIntent
}

data class SpatialPlaybackTransportPlan(
    val mediaSessionId: String,
    val beforeEffect: SpatialPlaybackTransportIntent? = null,
    val afterSuccess: SpatialPlaybackTransportIntent? = null,
    val afterFailure: SpatialPlaybackTransportIntent? = null
)

sealed interface SpatialPlatformEffect {
    data class EnterImmersivePlayback(val family: PresentationContentFamily) : SpatialPlatformEffect
    data class ExitImmersivePlayback(val family: PresentationContentFamily, val keepsEnvironmentOpen: Boolean) : SpatialPlatformEffect
    data class CollapseImmersivePlayback(val family: PresentationContentFamily) : SpatialPlatformEffect
    data class SwapWindowPlaybackProjection(val to: PresentationContentFamily) : SpatialPlatformEffect
    data object PresentEnvironmentPreview : SpatialPlatformEffect
    data object DismissEnvironmentPreview : SpatialPlatformEffect
    data object PresentEnvironmentCard : SpatialPlatformEffect
    data class NormalizeStoppedSpatialPlayback(val keepsEnvironmentOpen: Boolean) : SpatialPlatformEffect
    data class NormalizeInvalidatedSpatialPlayback(val keepsEnvironmentOpen: Boolean) : SpatialPlatformEffect
}

data class SpatialPlatformEffectRequest(
    val id: UUID = UUID.randomUUID(),
    val effect: SpatialPlatformEffect,
    val playbackTransportPlan: SpatialPlaybackTransportPlan? = null
)

enum class SpatialPlatformEffectFailure {
    MEDIA_SESSION_CHANGED,
    PLAYBACK_PAUSE_FAILED,
    IMMERSIVE_SPACE_UNAVAILABLE,
    IMMERSIVE_VIEWING_MODE_UNAVAILABLE,
    SPATIAL_PLAYBACK_SURFACE_UNAVAILABLE,
    MAIN_WINDOW_UNAVAILABLE,
    ENVIRONMENT_CARD_DISMISSAL_UNAVAILABLE,
    RENDERER_RELEASE_UNAVAILABLE,
    WINDOW_PLAYBACK_SURFACE_UNAVAILABLE,
    EXECUTION_CANCELLED
}

sealed interface SpatialPlatformEffectOutcome {
    data object Succeeded : SpatialPlatformEffectOutcome
    data class Failed(val failure: SpatialPlatformEffectFailure) : SpatialPlatformEffectOutcome
}

data class SpatialPlatformEffectResult(
    val requestId: UUID,
    val executionId: UUID,
    val mediaSessionId: String? = null,
    val outcome: SpatialPlatformEffectOutcome
)

enum class SpatialPlaybackTransportFailureReason {
    MEDIA_SESSION_CHANGED,
    OPERATION_REJECTED
}

data class SpatialPlaybackTransportFailure(
    val requestId: UUID,
    val executionId: UUID,
    val mediaSessionId: String,
    val intent: SpatialPlaybackTransportIntent,
    val reason: SpatialPlaybackTransportFailureReason
)

sealed interface SpatialPlatformResultEvent {
    data class EffectCompleted(val result: SpatialPlatformEffectResult) : SpatialPlatformResultEvent
    data class EffectExecutionAbandoned(val requestId: UUID, val executionId: UUID) : SpatialPlatformResultEvent
    data class MediaSessionInvalidated(val requestId: UUID, val executionId: UUID, val requiresPlatformNormalization: Boolean) : SpatialPlatformResultEvent
    data class PlaybackTransportFailed(val failure: SpatialPlaybackTransportFailure) : SpatialPlatformResultEvent
    data object ImmersiveSpaceAppeared : SpatialPlatformResultEvent
    data class ImmersiveSpaceDisappeared(val playbackContext: SpatialPlaybackTransitionContext?) : SpatialPlatformResultEvent
    data object EnvironmentCardAppeared : SpatialPlatformResultEvent
    data object EnvironmentCardDisappeared : SpatialPlatformResultEvent
}

sealed interface SpatialPlatformEffectResolution {
    data object Ignored : SpatialPlatformEffectResolution
    data object PlatformFactRecorded : SpatialPlatformEffectResolution
    data object EffectCompleted : SpatialPlatformEffectResolution
    data class PresentationCommitted(val presentation: PlaybackPresentation) : SpatialPlatformEffectResolution
    data class PresentationRolledBack(val failure: SpatialPlatformEffectFailure) : SpatialPlatformEffectResolution
    data object PlaybackTransportFailureRecorded : SpatialPlatformEffectResolution
}

enum class SpatialPlatformImmersiveSpaceResidency {
    CLOSED,
    OPEN
}

enum class EnvironmentCardResidency {
    CLOSED,
    OPENING,
    OPEN
}

class PlaybackPresentationState(
    presented: PlaybackPresentation = PlaybackPresentation.WINDOW,
    environment: EnvironmentContext = EnvironmentContext.None
) {
    var presented: PlaybackPresentation = presented
        private set
    var environment: EnvironmentContext = environment
        private set
    var transition: PlaybackPresentationTransition? = null
        private set
    var environmentBeforeDockedPresentation: EnvironmentContext? = null
        private set
    var environmentBeforePanoramaPresentation: EnvironmentContext? = null
        private set

    fun begin(
        target: PlaybackPresentation,
        requestedEnvironment: CinemaEnvironmentId? = null,
        requestedEffect: EnvironmentAppearance? = null,
        storedEffect: EnvironmentAppearance,
        id: UUID = UUID.randomUUID()
    ): PlaybackPresentationTransition {
        if (transition != null) throw PlaybackPresentationTransitionError.TransitionInFlight
        if (target == presented) throw PlaybackPresentationTransitionError.AlreadyPresented
        val targetEnv = when {
            target == PlaybackPresentation.DOCKED -> {
                val env = requestedEnvironment ?: throw PlaybackPresentationTransitionError.DockedPresentationRequiresEnvironment
                EnvironmentContext.Active(
                    environment = env,
                    effect = if (env.supportsDarkAppearance) requestedEffect ?: storedEffect else null
                )
            }
            target == PlaybackPresentation.PANORAMA -> EnvironmentContext.None
            presented == PlaybackPresentation.DOCKED && target.usesPlayerWindow ->
                environmentBeforeDockedPresentation ?: EnvironmentContext.None
            presented == PlaybackPresentation.PANORAMA && target.usesPlayerWindow ->
                environmentBeforePanoramaPresentation ?: EnvironmentContext.None
            else -> environment
        }
        val next = PlaybackPresentationTransition(
            id = id,
            previousPresentation = presented,
            targetPresentation = target,
            previousEnvironment = environment,
            targetEnvironment = targetEnv
        )
        transition = next
        return next
    }

    fun commit(id: UUID) {
        val current = transition
        if (current == null || current.id != id) throw PlaybackPresentationTransitionError.TransitionInFlight
        if (current.targetPresentation == PlaybackPresentation.DOCKED && current.targetEnvironment.environment == null) {
            throw PlaybackPresentationTransitionError.DockedPresentationRequiresEnvironment
        }
        if (current.previousPresentation == PlaybackPresentation.WINDOW && current.targetPresentation == PlaybackPresentation.DOCKED) {
            environmentBeforeDockedPresentation = current.previousEnvironment
        } else if (current.previousPresentation == PlaybackPresentation.DOCKED && current.targetPresentation.usesPlayerWindow) {
            environmentBeforeDockedPresentation = null
        }
        if (current.previousPresentation.usesPlayerWindow && current.targetPresentation == PlaybackPresentation.PANORAMA) {
            environmentBeforePanoramaPresentation = current.previousEnvironment
        } else if (current.previousPresentation == PlaybackPresentation.PANORAMA && current.targetPresentation.usesPlayerWindow) {
            environmentBeforePanoramaPresentation = null
        }
        presented = current.targetPresentation
        environment = current.targetEnvironment
        transition = null
    }

    fun rollback(id: UUID) {
        val current = transition
        if (current == null || current.id != id) return
        presented = current.previousPresentation
        environment = current.previousEnvironment
        transition = null
    }

    fun setEnvironment(environment: EnvironmentContext) {
        if (transition != null) throw PlaybackPresentationTransitionError.TransitionInFlight
        if (presented == PlaybackPresentation.DOCKED && environment.environment == null) {
            throw PlaybackPresentationTransitionError.DockedPresentationRequiresEnvironment
        }
        this.environment = environment
    }

    fun recordImmersiveSpaceDisappearance() {
        environment = EnvironmentContext.None
        environmentBeforeDockedPresentation = null
        environmentBeforePanoramaPresentation = null
        val current = transition ?: return
        if (!current.previousPresentation.usesImmersiveStage) return
        transition = PlaybackPresentationTransition(
            id = current.id,
            previousPresentation = current.previousPresentation,
            targetPresentation = current.targetPresentation,
            previousEnvironment = EnvironmentContext.None,
            targetEnvironment = EnvironmentContext.None
        )
    }

    fun beginImmersiveSpaceClosureCollapse(id: UUID = UUID.randomUUID()): PlaybackPresentationTransition? {
        if (transition != null) return null
        val target = presented.exitImmersiveTarget() ?: return null
        val next = PlaybackPresentationTransition(
            id = id,
            previousPresentation = presented,
            targetPresentation = target,
            previousEnvironment = EnvironmentContext.None,
            targetEnvironment = EnvironmentContext.None
        )
        transition = next
        return next
    }

    fun resetForPlaybackStop(closesEnvironment: Boolean = false) {
        transition?.let { rollback(it.id) }
        if (presented == PlaybackPresentation.DOCKED) {
            environment = environmentBeforeDockedPresentation ?: EnvironmentContext.None
        } else if (presented == PlaybackPresentation.PANORAMA) {
            environment = environmentBeforePanoramaPresentation ?: EnvironmentContext.None
        }
        presented = PlaybackPresentation.WINDOW
        if (closesEnvironment) {
            environment = EnvironmentContext.None
        }
        environmentBeforeDockedPresentation = null
        environmentBeforePanoramaPresentation = null
    }

    fun prepareColdPlaybackLaunch(family: PresentationContentFamily) {
        resetForPlaybackStop()
        presented = family.mainWindowPresentation
    }
}

data class PlaybackPresentationSnapshot(
    val presentation: PlaybackPresentation,
    val environmentContext: EnvironmentContext,
    val panoramaReturnEnvironmentContext: EnvironmentContext?,
    val dockedPlacement: PlaybackDockedPlacement,
    val transition: PlaybackPresentationTransition?,
    val pendingSpatialPlatformEffect: SpatialPlatformEffectRequest?,
    val immersiveSpaceResidency: SpatialPlatformImmersiveSpaceResidency,
    val environmentCardResidency: EnvironmentCardResidency,
    val lastPlaybackTransportFailure: SpatialPlaybackTransportFailure?,
    val isTransitionExecutionOccupied: Boolean,
    val environmentCardEntryPending: Boolean
)

class PlaybackPresentationModel(
    private val screenPositionStore: ScreenPositionStore = ScreenPositionStore(),
    private val environmentPreferences: MutableMap<String, String> = LinkedHashMap()
) {
    private val presentationState = PlaybackPresentationState()
    private var activeSpatialPlatformEffectId: UUID? = null
    private var activeSpatialPlatformExecutionId: UUID? = null
    private var environmentContextBeforePreviewRequest: EnvironmentContext? = null
    private var environmentCardResidencyBeforeRequest: EnvironmentCardResidency? = null

    var defaultCardEnvironment: CinemaEnvironmentId
        private set
    var storedEnvironmentEffect: EnvironmentAppearance
        private set
    var dockedPlacement: PlaybackDockedPlacement = PlaybackDockedPlacement.create(
        limits = PlaybackDockedPlacementLimits.limits(CinemaEnvironmentId.QUIET_ROOM)
    )
        private set
    var pendingSpatialPlatformEffect: SpatialPlatformEffectRequest? = null
        private set
    var immersiveSpaceResidency: SpatialPlatformImmersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
        private set
    var environmentCardResidency: EnvironmentCardResidency = EnvironmentCardResidency.CLOSED
        private set
    var lastPlaybackTransportFailure: SpatialPlaybackTransportFailure? = null
        private set
    var environmentCardEntryPending: Boolean = false
        private set

    init {
        val savedEnv = CinemaEnvironmentId.fromRawId(environmentPreferences[KEY_DEFAULT_CARD_ENV])
        defaultCardEnvironment = savedEnv?.takeIf { it.isCardEnvironment } ?: CinemaEnvironmentId.defaultCardEnvironment
        val savedEffect = EnvironmentAppearance.fromRawId(environmentPreferences[KEY_ENV_EFFECT])
        storedEnvironmentEffect = savedEffect ?: EnvironmentAppearance.inactiveFallback
    }

    val snapshot: PlaybackPresentationSnapshot
        get() = PlaybackPresentationSnapshot(
            presentation = presentationState.presented,
            environmentContext = presentationState.environment,
            panoramaReturnEnvironmentContext = presentationState.environmentBeforePanoramaPresentation,
            dockedPlacement = dockedPlacement,
            transition = presentationState.transition,
            pendingSpatialPlatformEffect = pendingSpatialPlatformEffect,
            immersiveSpaceResidency = immersiveSpaceResidency,
            environmentCardResidency = environmentCardResidency,
            lastPlaybackTransportFailure = lastPlaybackTransportFailure,
            isTransitionExecutionOccupied = activeSpatialPlatformEffectId != null,
            environmentCardEntryPending = environmentCardEntryPending
        )

    val presentation: PlaybackPresentation get() = presentationState.presented
    val environmentContext: EnvironmentContext get() = presentationState.environment
    val panoramaReturnEnvironmentContext: EnvironmentContext? get() = presentationState.environmentBeforePanoramaPresentation
    val transition: PlaybackPresentationTransition? get() = presentationState.transition
    val isTransitionExecutionOccupied: Boolean get() = activeSpatialPlatformEffectId != null
    val currentEnvironment: CinemaEnvironmentId get() = environmentContext.environment ?: CinemaEnvironmentId.QUIET_ROOM
    val currentEnvironmentEffect: EnvironmentAppearance get() = environmentContext.effect ?: storedEnvironmentEffect

    fun requestPresentation(
        target: PlaybackPresentation,
        environment: CinemaEnvironmentId? = null,
        effect: EnvironmentAppearance? = null,
        playbackContext: SpatialPlaybackTransitionContext
    ): PlaybackPresentationTransition {
        if (transition != null) throw PlaybackPresentationTransitionError.TransitionInFlight
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        if (playbackContext.mediaSessionId.isEmpty()) throw PlaybackPresentationTransitionError.MediaSessionRequired
        val source = presentationState.presented
        val edge = PlaybackPresentation.edge(source, target)
        when (edge) {
            PresentationEdge.IN_PLACE -> throw PlaybackPresentationTransitionError.AlreadyPresented
            PresentationEdge.ILLEGAL -> throw PlaybackPresentationTransitionError.IllegalEdge(source, target)
            PresentationEdge.ENTER_IMMERSIVE, PresentationEdge.EXIT_IMMERSIVE, PresentationEdge.PROJECTION_SWAP -> Unit
        }
        if (effect != null) storeEnvironmentEffect(effect)
        val tr = presentationState.begin(
            target = target,
            requestedEnvironment = environment,
            requestedEffect = effect,
            storedEffect = storedEnvironmentEffect
        )
        val platformEffect = when (edge) {
            PresentationEdge.ENTER_IMMERSIVE -> SpatialPlatformEffect.EnterImmersivePlayback(target.contentFamily)
            PresentationEdge.EXIT_IMMERSIVE -> SpatialPlatformEffect.ExitImmersivePlayback(
                family = target.contentFamily,
                keepsEnvironmentOpen = tr.targetEnvironment.environment != null
            )
            PresentationEdge.PROJECTION_SWAP -> SpatialPlatformEffect.SwapWindowPlaybackProjection(target.contentFamily)
            else -> error("unreachable")
        }
        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(
            effect = platformEffect,
            playbackTransportPlan = playbackTransportPlan(playbackContext)
        )
        lastPlaybackTransportFailure = null
        return tr
    }

    fun activateEnvironment(environment: CinemaEnvironmentId, effect: EnvironmentAppearance?) {
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        presentationState.setEnvironment(EnvironmentContext.Active(environment, effect))
        loadDockedPlacement()
    }

    fun setDefaultCardEnvironment(environment: CinemaEnvironmentId) {
        if (!environment.isCardEnvironment) return
        defaultCardEnvironment = environment
        environmentPreferences[KEY_DEFAULT_CARD_ENV] = environment.rawId
    }

    fun deactivateEnvironment() {
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        presentationState.setEnvironment(EnvironmentContext.None)
        loadDockedPlacement()
    }

    fun requestEnvironmentPreview(environment: CinemaEnvironmentId, effect: EnvironmentAppearance?) {
        if (presentation != PlaybackPresentation.WINDOW) throw PlaybackPresentationTransitionError.EnvironmentPreviewRequiresWindow
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        environmentContextBeforePreviewRequest = environmentContext
        if (effect != null) storeEnvironmentEffect(effect)
        presentationState.setEnvironment(EnvironmentContext.Active(environment, effect))
        loadDockedPlacement()
        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(effect = SpatialPlatformEffect.PresentEnvironmentPreview)
    }

    fun requestEnvironmentPreviewDismissal() {
        if (presentation != PlaybackPresentation.WINDOW) throw PlaybackPresentationTransitionError.EnvironmentPreviewRequiresWindow
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(effect = SpatialPlatformEffect.DismissEnvironmentPreview)
    }

    fun requestEnvironmentCard(playbackContext: SpatialPlaybackTransitionContext? = null): Boolean {
        if (environmentCardEntryPending ||
            pendingSpatialPlatformEffect?.effect == SpatialPlatformEffect.PresentEnvironmentCard ||
            environmentCardResidency == EnvironmentCardResidency.OPENING
        ) return false
        if (pendingSpatialPlatformEffect != null) throw PlaybackPresentationTransitionError.PlatformEffectInFlight
        return when (presentation) {
            PlaybackPresentation.PORTAL, PlaybackPresentation.PANORAMA ->
                throw PlaybackPresentationTransitionError.EnvironmentCardUnavailableInPanorama
            PlaybackPresentation.DOCKED -> {
                if (playbackContext == null || playbackContext.mediaSessionId.isEmpty()) {
                    throw PlaybackPresentationTransitionError.MediaSessionRequired
                }
                environmentCardEntryPending = true
                try {
                    requestPresentation(PlaybackPresentation.WINDOW, playbackContext = playbackContext)
                    true
                } catch (e: Throwable) {
                    environmentCardEntryPending = false
                    throw e
                }
            }
            PlaybackPresentation.WINDOW -> {
                enqueueEnvironmentCardPresentation()
                true
            }
        }
    }

    fun setActiveEnvironmentEffect(effect: EnvironmentAppearance) {
        storeEnvironmentEffect(effect)
        val env = environmentContext.environment ?: return
        if (transition == null && pendingSpatialPlatformEffect == null && env.supportsDarkAppearance) {
            runCatching { presentationState.setEnvironment(EnvironmentContext.Active(env, storedEnvironmentEffect)) }
        }
    }

    fun requestStoppedPlaybackCleanup(closesEnvironment: Boolean = false) {
        pendingSpatialPlatformEffect = null
        activeSpatialPlatformEffectId = null
        activeSpatialPlatformExecutionId = null
        environmentContextBeforePreviewRequest = null
        environmentCardResidencyBeforeRequest = null
        lastPlaybackTransportFailure = null
        presentationState.resetForPlaybackStop(closesEnvironment)
        environmentCardEntryPending = false
        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(
            effect = SpatialPlatformEffect.NormalizeStoppedSpatialPlayback(
                keepsEnvironmentOpen = environmentContext.environment != null
            )
        )
    }

    fun prepareColdPlaybackLaunch(family: PresentationContentFamily) {
        if (pendingSpatialPlatformEffect != null || activeSpatialPlatformEffectId != null) return
        presentationState.prepareColdPlaybackLaunch(family)
    }

    fun claimSpatialPlatformEffect(requestId: UUID, executionId: UUID): Boolean {
        if (pendingSpatialPlatformEffect?.id != requestId || activeSpatialPlatformEffectId != null) return false
        activeSpatialPlatformEffectId = requestId
        activeSpatialPlatformExecutionId = executionId
        return true
    }

    fun isSpatialPlatformEffectCurrent(requestId: UUID, executionId: UUID): Boolean =
        pendingSpatialPlatformEffect?.id == requestId &&
            activeSpatialPlatformEffectId == requestId &&
            activeSpatialPlatformExecutionId == executionId

    fun receiveSpatialPlatformResult(event: SpatialPlatformResultEvent): SpatialPlatformEffectResolution = when (event) {
        is SpatialPlatformResultEvent.EffectExecutionAbandoned -> {
            if (pendingSpatialPlatformEffect?.id != event.requestId ||
                activeSpatialPlatformEffectId != event.requestId ||
                activeSpatialPlatformExecutionId != event.executionId
            ) {
                SpatialPlatformEffectResolution.Ignored
            } else {
                activeSpatialPlatformEffectId = null
                activeSpatialPlatformExecutionId = null
                SpatialPlatformEffectResolution.PlatformFactRecorded
            }
        }
        is SpatialPlatformResultEvent.MediaSessionInvalidated -> settleMediaSessionInvalidation(
            event.requestId, event.executionId, event.requiresPlatformNormalization
        )
        SpatialPlatformResultEvent.EnvironmentCardAppeared -> {
            environmentCardResidency = EnvironmentCardResidency.OPEN
            SpatialPlatformEffectResolution.PlatformFactRecorded
        }
        SpatialPlatformResultEvent.EnvironmentCardDisappeared -> {
            environmentCardResidency = EnvironmentCardResidency.CLOSED
            SpatialPlatformEffectResolution.PlatformFactRecorded
        }
        SpatialPlatformResultEvent.ImmersiveSpaceAppeared -> {
            immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.OPEN
            SpatialPlatformEffectResolution.PlatformFactRecorded
        }
        is SpatialPlatformResultEvent.ImmersiveSpaceDisappeared -> {
            immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
            presentationState.recordImmersiveSpaceDisappearance()
            if (pendingSpatialPlatformEffect == null && transition == null && presentation.usesImmersiveStage) {
                val ctx = event.playbackContext
                if (ctx == null || ctx.mediaSessionId.isEmpty()) {
                    presentationState.resetForPlaybackStop()
                    environmentCardEntryPending = false
                } else {
                    val family = presentation.contentFamily
                    if (presentationState.beginImmersiveSpaceClosureCollapse() != null) {
                        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(
                            effect = SpatialPlatformEffect.CollapseImmersivePlayback(family),
                            playbackTransportPlan = playbackTransportPlan(ctx)
                        )
                    }
                }
            }
            SpatialPlatformEffectResolution.PlatformFactRecorded
        }
        is SpatialPlatformResultEvent.EffectCompleted -> resolveSpatialPlatformEffect(event.result)
        is SpatialPlatformResultEvent.PlaybackTransportFailed -> SpatialPlatformEffectResolution.Ignored
    }

    fun loadDockedPlacement() {
        val env = currentEnvironment
        val saved = screenPositionStore.loadPosition(env.rawId)
        dockedPlacement = if (saved != null) {
            PlaybackDockedPlacement.create(
                distanceMeters = saved.distanceMeters,
                elevationDegrees = saved.elevationDegrees,
                screenScale = saved.screenScale,
                viewerHeightMeters = saved.viewerHeightMeters,
                limits = PlaybackDockedPlacementLimits.limits(env)
            )
        } else {
            PlaybackDockedPlacement.create(limits = PlaybackDockedPlacementLimits.limits(env))
        }
    }

    fun setScreenDistance(distance: Double) {
        dockedPlacement = PlaybackDockedPlacement.create(
            distanceMeters = distance,
            elevationDegrees = dockedPlacement.elevationDegrees,
            screenScale = dockedPlacement.screenScale,
            viewerHeightMeters = dockedPlacement.viewerHeightMeters,
            limits = PlaybackDockedPlacementLimits.limits(currentEnvironment)
        )
        saveDockedPlacement()
    }

    fun setScreenElevation(elevationDegrees: Double) {
        dockedPlacement = PlaybackDockedPlacement.create(
            distanceMeters = dockedPlacement.distanceMeters,
            elevationDegrees = elevationDegrees,
            screenScale = dockedPlacement.screenScale,
            viewerHeightMeters = dockedPlacement.viewerHeightMeters,
            limits = PlaybackDockedPlacementLimits.limits(currentEnvironment)
        )
        saveDockedPlacement()
    }

    fun setViewerHeight(height: Double) {
        dockedPlacement = PlaybackDockedPlacement.create(
            distanceMeters = dockedPlacement.distanceMeters,
            elevationDegrees = dockedPlacement.elevationDegrees,
            screenScale = dockedPlacement.screenScale,
            viewerHeightMeters = height,
            limits = PlaybackDockedPlacementLimits.limits(currentEnvironment)
        )
        saveDockedPlacement()
    }

    fun resetDockedPlacement() {
        dockedPlacement = PlaybackDockedPlacement.create(limits = PlaybackDockedPlacementLimits.limits(currentEnvironment))
        saveDockedPlacement()
    }

    fun saveDockedPlacement() {
        val p = dockedPlacement
        screenPositionStore.savePosition(
            environmentId = currentEnvironment.rawId,
            distanceMeters = p.distanceMeters,
            elevationDegrees = p.elevationDegrees,
            screenScale = p.screenScale,
            viewerHeightMeters = p.viewerHeightMeters
        )
    }

    private fun storeEnvironmentEffect(effect: EnvironmentAppearance) {
        if (effect == storedEnvironmentEffect) return
        storedEnvironmentEffect = effect
        environmentPreferences[KEY_ENV_EFFECT] = effect.rawId
    }

    private fun settleMediaSessionInvalidation(
        requestId: UUID,
        executionId: UUID,
        requiresPlatformNormalization: Boolean
    ): SpatialPlatformEffectResolution {
        val request = pendingSpatialPlatformEffect
        if (request == null || request.id != requestId ||
            activeSpatialPlatformEffectId != requestId ||
            activeSpatialPlatformExecutionId != executionId
        ) return SpatialPlatformEffectResolution.Ignored
        pendingSpatialPlatformEffect = null
        activeSpatialPlatformEffectId = null
        activeSpatialPlatformExecutionId = null
        lastPlaybackTransportFailure = null
        val resolution = failSpatialPlatformEffect(request, SpatialPlatformEffectFailure.MEDIA_SESSION_CHANGED)
        presentationState.resetForPlaybackStop()
        environmentCardEntryPending = false
        if (requiresPlatformNormalization) {
            pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(
                effect = SpatialPlatformEffect.NormalizeInvalidatedSpatialPlayback(
                    keepsEnvironmentOpen = environmentContext.environment != null
                )
            )
        }
        return resolution
    }

    private fun resolveSpatialPlatformEffect(result: SpatialPlatformEffectResult): SpatialPlatformEffectResolution {
        val request = pendingSpatialPlatformEffect
        if (request == null ||
            request.id != result.requestId ||
            activeSpatialPlatformEffectId != result.requestId ||
            activeSpatialPlatformExecutionId != result.executionId ||
            request.playbackTransportPlan?.mediaSessionId != result.mediaSessionId
        ) return SpatialPlatformEffectResolution.Ignored
        pendingSpatialPlatformEffect = null
        activeSpatialPlatformEffectId = null
        activeSpatialPlatformExecutionId = null
        return when (val outcome = result.outcome) {
            SpatialPlatformEffectOutcome.Succeeded -> completeSpatialPlatformEffect(request)
            is SpatialPlatformEffectOutcome.Failed -> failSpatialPlatformEffect(request, outcome.failure)
        }
    }

    private fun completeSpatialPlatformEffect(request: SpatialPlatformEffectRequest): SpatialPlatformEffectResolution =
        when (val eff = request.effect) {
            is SpatialPlatformEffect.EnterImmersivePlayback -> {
                immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.OPEN
                commitPendingPresentation()
            }
            is SpatialPlatformEffect.ExitImmersivePlayback -> {
                if (!eff.keepsEnvironmentOpen) immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
                val resolution = commitPendingPresentation()
                if (environmentCardEntryPending && presentation == PlaybackPresentation.WINDOW) {
                    environmentCardEntryPending = false
                    val plan = request.playbackTransportPlan?.let {
                        SpatialPlaybackTransportPlan(it.mediaSessionId, null, null, null)
                    }
                    enqueueEnvironmentCardPresentation(plan)
                }
                resolution
            }
            is SpatialPlatformEffect.CollapseImmersivePlayback -> {
                immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
                commitPendingPresentation()
            }
            is SpatialPlatformEffect.SwapWindowPlaybackProjection -> commitPendingPresentation()
            SpatialPlatformEffect.PresentEnvironmentPreview -> {
                environmentContextBeforePreviewRequest = null
                immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.OPEN
                SpatialPlatformEffectResolution.EffectCompleted
            }
            SpatialPlatformEffect.DismissEnvironmentPreview -> {
                runCatching { presentationState.setEnvironment(EnvironmentContext.None) }
                immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
                SpatialPlatformEffectResolution.EffectCompleted
            }
            SpatialPlatformEffect.PresentEnvironmentCard -> {
                environmentCardResidencyBeforeRequest = null
                SpatialPlatformEffectResolution.EffectCompleted
            }
            is SpatialPlatformEffect.NormalizeStoppedSpatialPlayback -> {
                if (!eff.keepsEnvironmentOpen) immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
                SpatialPlatformEffectResolution.EffectCompleted
            }
            is SpatialPlatformEffect.NormalizeInvalidatedSpatialPlayback -> {
                if (!eff.keepsEnvironmentOpen) immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
                SpatialPlatformEffectResolution.EffectCompleted
            }
        }

    private fun failSpatialPlatformEffect(
        request: SpatialPlatformEffectRequest,
        failure: SpatialPlatformEffectFailure
    ): SpatialPlatformEffectResolution = when (request.effect) {
        is SpatialPlatformEffect.CollapseImmersivePlayback -> {
            immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
            commitPendingPresentation()
        }
        is SpatialPlatformEffect.EnterImmersivePlayback,
        is SpatialPlatformEffect.ExitImmersivePlayback,
        is SpatialPlatformEffect.SwapWindowPlaybackProjection -> {
            transition?.let { presentationState.rollback(it.id) }
            if (request.effect is SpatialPlatformEffect.ExitImmersivePlayback) {
                environmentCardEntryPending = false
            }
            SpatialPlatformEffectResolution.PresentationRolledBack(failure)
        }
        SpatialPlatformEffect.PresentEnvironmentPreview -> {
            environmentContextBeforePreviewRequest?.let { runCatching { presentationState.setEnvironment(it) } }
            environmentContextBeforePreviewRequest = null
            immersiveSpaceResidency = SpatialPlatformImmersiveSpaceResidency.CLOSED
            SpatialPlatformEffectResolution.EffectCompleted
        }
        SpatialPlatformEffect.DismissEnvironmentPreview,
        is SpatialPlatformEffect.NormalizeStoppedSpatialPlayback,
        is SpatialPlatformEffect.NormalizeInvalidatedSpatialPlayback -> SpatialPlatformEffectResolution.EffectCompleted
        SpatialPlatformEffect.PresentEnvironmentCard -> {
            if (environmentCardResidency != EnvironmentCardResidency.OPEN) {
                environmentCardResidencyBeforeRequest?.let { environmentCardResidency = it }
            }
            environmentCardResidencyBeforeRequest = null
            SpatialPlatformEffectResolution.EffectCompleted
        }
    }

    private fun commitPendingPresentation(): SpatialPlatformEffectResolution {
        val current = transition ?: return SpatialPlatformEffectResolution.Ignored
        return try {
            presentationState.commit(current.id)
            SpatialPlatformEffectResolution.PresentationCommitted(current.targetPresentation)
        } catch (_: Throwable) {
            presentationState.rollback(current.id)
            SpatialPlatformEffectResolution.PresentationRolledBack(SpatialPlatformEffectFailure.EXECUTION_CANCELLED)
        }
    }

    private fun enqueueEnvironmentCardPresentation(playbackTransportPlan: SpatialPlaybackTransportPlan? = null) {
        environmentCardResidencyBeforeRequest = environmentCardResidency
        if (environmentCardResidency == EnvironmentCardResidency.CLOSED) {
            environmentCardResidency = EnvironmentCardResidency.OPENING
        }
        pendingSpatialPlatformEffect = SpatialPlatformEffectRequest(
            effect = SpatialPlatformEffect.PresentEnvironmentCard,
            playbackTransportPlan = playbackTransportPlan
        )
    }

    private fun playbackTransportPlan(context: SpatialPlaybackTransitionContext): SpatialPlaybackTransportPlan =
        SpatialPlaybackTransportPlan(
            mediaSessionId = context.mediaSessionId,
            beforeEffect = null,
            afterSuccess = if (context.wasPlaying) SpatialPlaybackTransportIntent.Resume(context.mediaSessionId) else null,
            afterFailure = null
        )

    companion object {
        const val KEY_DEFAULT_CARD_ENV: String = "defaultCardEnvironment"
        const val KEY_ENV_EFFECT: String = "environmentEffect"
    }
}

enum class PlaybackMenuPresentationEvent {
    OPENED,
    CLOSED_AFTER_SELECTION
}

class PlaybackSessionModel(
    val playbackPresentationModel: PlaybackPresentationModel = PlaybackPresentationModel(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockSeconds: () -> Double = { System.currentTimeMillis() / 1000.0 }
) : GestureControllerSessionHost {
    var cardEnvironment: CinemaEnvironmentId? = null
    val centeredCardEnvironment: CinemaEnvironmentId get() = cardEnvironment ?: playbackPresentationModel.defaultCardEnvironment
    override val playbackPresentation: PlaybackPresentation get() = playbackPresentationModel.presentation
    override val presentationTransition: PlaybackPresentationTransition? get() = playbackPresentationModel.transition
    val environmentContext: EnvironmentContext get() = playbackPresentationModel.environmentContext
    val pendingSpatialPlatformEffect: SpatialPlatformEffectRequest? get() = playbackPresentationModel.pendingSpatialPlatformEffect
    val currentEnvironmentEffect: EnvironmentAppearance get() = playbackPresentationModel.currentEnvironmentEffect

    var presentationSourceRendererMayRelease: Boolean = false
        private set
    var presentationTargetRendererMayBind: Boolean = false
        private set
    var presentationVisualCutoverMayBegin: Boolean = false
        private set
    var lastObservedImmersionAmount: Double? = null
        private set
    var immersiveSpaceOpeningInitialAmount: Double? = null
        private set
    var immersiveSpaceStyleRevision: Int = 0
        private set
    var immersiveSpaceLifecycleRevision: Long = 0L
        private set
    private var immersionAmountBeforePanorama: Double? = null
    private var presentationTransitionStartedAtSeconds: Double? = null

    var controlsAutoHideSeconds: Int = 8
    override var playbackShortcutsEnabled: Boolean = true
    override var holdPlaybackSpeed: Double = 2.0
    var isControlsFocused: Boolean = false
        private set
    override var windowSecondaryMenuIsPresented: Boolean = false
        private set
    var lastControlsInteractionAtSeconds: Double = Double.NEGATIVE_INFINITY
        private set

    private var controlsAutoHideJob: Job? = null

    override var showControls: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) scheduleControlsAutoHide() else cancelControlsAutoHide()
        }

    val canAutoHideControls: Boolean
        get() = controlsAutoHideSeconds > 0 && showControls && !isControlsFocused && !windowSecondaryMenuIsPresented

    fun setActiveEnvironmentEffect(effect: EnvironmentAppearance) {
        playbackPresentationModel.setActiveEnvironmentEffect(effect)
    }

    fun activateEnvironment(environment: CinemaEnvironmentId, effect: EnvironmentAppearance?) {
        playbackPresentationModel.activateEnvironment(environment, effect)
    }

    fun toggleEnvironmentPreview() {
        if (environmentContext.environment != null) {
            playbackPresentationModel.requestEnvironmentPreviewDismissal()
            return
        }
        val env = centeredCardEnvironment
        playbackPresentationModel.requestEnvironmentPreview(
            environment = env,
            effect = if (env.supportsDarkAppearance) currentEnvironmentEffect else null
        )
    }

    fun prepareColdPlaybackLaunch(family: PresentationContentFamily) {
        resetPresentationTransitionAppearance()
        showControls = false
        playbackPresentationModel.prepareColdPlaybackLaunch(family)
    }

    fun requestPlaybackPresentation(
        presentation: PlaybackPresentation,
        environment: CinemaEnvironmentId? = null,
        effect: EnvironmentAppearance? = null,
        mediaSessionId: String?,
        wasPlaying: Boolean
    ): PlaybackPresentationTransition {
        if (mediaSessionId.isNullOrEmpty()) throw PlaybackPresentationTransitionError.MediaSessionRequired
        val tr = playbackPresentationModel.requestPresentation(
            target = presentation,
            environment = environment,
            effect = effect,
            playbackContext = SpatialPlaybackTransitionContext(mediaSessionId, wasPlaying)
        )
        preparePresentationTransitionAppearance(tr)
        return tr
    }

    fun requestEnvironmentCard(mediaSessionId: String? = null, wasPlaying: Boolean = false): Boolean {
        val ctx = mediaSessionId?.let { SpatialPlaybackTransitionContext(it, wasPlaying) }
        val prevId = presentationTransition?.id
        val requested = playbackPresentationModel.requestEnvironmentCard(ctx)
        val current = presentationTransition
        if (requested && current != null && current.id != prevId) {
            preparePresentationTransitionAppearance(current)
        }
        return requested
    }

    fun claimSpatialPlatformEffect(requestId: UUID, executionId: UUID): Boolean =
        playbackPresentationModel.claimSpatialPlatformEffect(requestId, executionId)

    fun receiveSpatialPlatformResult(event: SpatialPlatformResultEvent): SpatialPlatformEffectResolution {
        if (event is SpatialPlatformResultEvent.ImmersiveSpaceAppeared ||
            event is SpatialPlatformResultEvent.ImmersiveSpaceDisappeared
        ) {
            immersiveSpaceLifecycleRevision += 1L
        }
        val res = playbackPresentationModel.receiveSpatialPlatformResult(event)
        when (res) {
            is SpatialPlatformEffectResolution.PresentationCommitted -> {
                resetPresentationTransitionAppearance()
                if (res.presentation.usesPlayerWindow && environmentContext.environment != null) {
                    restoreImmersionAmountAfterPanoramaIfNeeded()
                }
            }
            is SpatialPlatformEffectResolution.PresentationRolledBack -> {
                resetPresentationTransitionAppearance()
                if (playbackPresentation.usesPlayerWindow && environmentContext.environment != null) {
                    restoreImmersionAmountAfterPanoramaIfNeeded()
                }
            }
            else -> Unit
        }
        return res
    }

    fun allowPresentationSourceRendererRelease(): Boolean {
        if (presentationTransition == null) return false
        presentationSourceRendererMayRelease = true
        return true
    }

    fun allowPresentationTargetRendererBinding(): Boolean {
        if (presentationTransition == null || !presentationSourceRendererMayRelease) return false
        presentationTargetRendererMayBind = true
        return true
    }

    fun beginPresentationVisualCutover(): Boolean {
        if (presentationTransition == null || !presentationTargetRendererMayBind) return false
        presentationVisualCutoverMayBegin = true
        return true
    }

    fun finishPresentationVisualCutover() {
        if (!presentationVisualCutoverMayBegin) return
        showControls = false
    }

    fun presentationTransitionRemainingTime(untilElapsedSeconds: Double, nowSeconds: Double = clockSeconds()): Double? {
        val started = presentationTransitionStartedAtSeconds ?: return null
        return max(0.0, untilElapsedSeconds - (nowSeconds - started))
    }

    fun recordImmersionAmount(amount: Double?) {
        val normalized = SpatialImmersiveSpacePolicy.normalized(amount) ?: return
        lastObservedImmersionAmount = normalized
    }

    fun prepareImmersiveSpaceOpening(initialAmount: Double?) {
        immersiveSpaceOpeningInitialAmount = SpatialImmersiveSpacePolicy.normalized(initialAmount)
        immersiveSpaceStyleRevision += 1
    }

    fun registerControlsInteraction(atSeconds: Double = clockSeconds()) {
        lastControlsInteractionAtSeconds = atSeconds
        if (showControls) scheduleControlsAutoHide()
    }

    override fun toggleControlsFromSurfaceGesture() {
        toggleControlsFromPlaybackSurface()
    }

    fun toggleControlsFromPlaybackSurface(atSeconds: Double = clockSeconds()) {
        if (presentationTransition != null) return
        if (windowSecondaryMenuIsPresented) {
            windowSecondaryMenuIsPresented = false
            setControlsFocused(false, atSeconds)
            showControls = false
            return
        }
        showControls = !showControls
        if (showControls) registerControlsInteraction(atSeconds)
    }

    fun setControlsFocused(focused: Boolean, atSeconds: Double = clockSeconds()) {
        if (isControlsFocused == focused) return
        isControlsFocused = focused
        registerControlsInteraction(atSeconds)
    }

    fun setWindowSecondaryMenuPresented(presented: Boolean) {
        if (windowSecondaryMenuIsPresented == presented) return
        windowSecondaryMenuIsPresented = presented
        if (!presented) registerControlsInteraction()
    }

    fun systemMenuPresentationChanged(event: PlaybackMenuPresentationEvent, atSeconds: Double = clockSeconds()) {
        when (event) {
            PlaybackMenuPresentationEvent.OPENED -> {
                if (windowSecondaryMenuIsPresented) return
                windowSecondaryMenuIsPresented = true
                setControlsFocused(true, atSeconds)
            }
            PlaybackMenuPresentationEvent.CLOSED_AFTER_SELECTION -> {
                windowSecondaryMenuIsPresented = false
                setControlsFocused(false, atSeconds)
                registerControlsInteraction(atSeconds)
            }
        }
    }

    private fun preparePresentationTransitionAppearance(transition: PlaybackPresentationTransition) {
        presentationSourceRendererMayRelease = false
        presentationTargetRendererMayBind = false
        presentationVisualCutoverMayBegin = false
        presentationTransitionStartedAtSeconds = clockSeconds()
        showControls = false
        if (transition.targetPresentation == PlaybackPresentation.PANORAMA &&
            transition.previousEnvironment.environment != null &&
            transition.targetEnvironment == EnvironmentContext.None
        ) {
            immersionAmountBeforePanorama = SpatialImmersiveSpacePolicy.normalized(lastObservedImmersionAmount)
        }
    }

    private fun resetPresentationTransitionAppearance() {
        presentationSourceRendererMayRelease = false
        presentationTargetRendererMayBind = false
        presentationVisualCutoverMayBegin = false
        presentationTransitionStartedAtSeconds = null
    }

    private fun restoreImmersionAmountAfterPanoramaIfNeeded() {
        val amount = immersionAmountBeforePanorama ?: return
        immersionAmountBeforePanorama = null
        prepareImmersiveSpaceOpening(amount)
    }

    private fun scheduleControlsAutoHide() {
        controlsAutoHideJob?.cancel()
        val seconds = controlsAutoHideSeconds
        if (seconds <= 0) return
        controlsAutoHideJob = scope.launch {
            delay(seconds * 1_000L)
            if (canAutoHideControls) {
                showControls = false
            }
        }
    }

    private fun cancelControlsAutoHide() {
        controlsAutoHideJob?.cancel()
        controlsAutoHideJob = null
    }
}

data class SpatialPlatformExecutionLease(
    val executionId: UUID,
    val requestId: UUID,
    val capabilityId: UUID,
    val capabilityGeneration: Long,
    val mediaSessionId: String?
)

data class SpatialPlatformExecutionClaim<Capability>(
    val lease: SpatialPlatformExecutionLease,
    val capability: Capability
)

object SpatialPlatformExecutionDrainPolicy {
    fun shouldDrainAfterFinish(executedRequestId: UUID, pendingRequestId: UUID?): Boolean =
        pendingRequestId != null && pendingRequestId != executedRequestId
}

class SpatialPlatformExecutionLeaseRegistry<Capability> {
    private data class CapabilityEntry<C>(val generation: Long, val capability: C)

    private val capabilities = LinkedHashMap<UUID, CapabilityEntry<Capability>>()
    private val retiredCapabilityIds = HashSet<UUID>()
    private var preferredCapabilityId: UUID? = null
    private var nextCapabilityGeneration: Long = 1L
    var activeLease: SpatialPlatformExecutionLease? = null
        private set

    val registeredCapabilityCount: Int
        get() = capabilities.keys.count { it !in retiredCapabilityIds }

    val currentCapability: Capability?
        get() = currentEntry()?.second?.capability

    fun register(capability: Capability, id: UUID, makePreferred: Boolean = false): SpatialPlatformExecutionLease? {
        val active = activeLease
        if (active != null && active.capabilityId == id) {
            retiredCapabilityIds.remove(id)
            capabilities[id] = CapabilityEntry(active.capabilityGeneration, capability)
            if (preferredCapabilityId == null || makePreferred) preferredCapabilityId = id
            return null
        }
        retiredCapabilityIds.remove(id)
        capabilities[id] = CapabilityEntry(nextCapabilityGeneration, capability)
        nextCapabilityGeneration += 1L
        if (preferredCapabilityId == null || makePreferred) preferredCapabilityId = id
        return null
    }

    fun unregister(id: UUID, preferredFallbackId: UUID? = null): SpatialPlatformExecutionLease? {
        if (capabilities[id] == null) return null
        if (activeLease?.capabilityId == id) {
            retiredCapabilityIds.add(id)
            if (preferredCapabilityId == id) {
                preferredCapabilityId = liveCapabilityId(preferredFallbackId) ?: firstRegisteredCapabilityId()
            }
            return null
        }
        capabilities.remove(id)
        retiredCapabilityIds.remove(id)
        if (preferredCapabilityId == id) {
            preferredCapabilityId = liveCapabilityId(preferredFallbackId) ?: firstRegisteredCapabilityId()
        }
        return null
    }

    fun claim(requestId: UUID, mediaSessionId: String?): SpatialPlatformExecutionClaim<Capability>? {
        if (activeLease != null) return null
        val (capId, entry) = currentEntry() ?: return null
        val lease = SpatialPlatformExecutionLease(
            executionId = UUID.randomUUID(),
            requestId = requestId,
            capabilityId = capId,
            capabilityGeneration = entry.generation,
            mediaSessionId = mediaSessionId
        )
        activeLease = lease
        return SpatialPlatformExecutionClaim(lease, entry.capability)
    }

    fun isLive(lease: SpatialPlatformExecutionLease): Boolean =
        activeLease == lease && capabilities[lease.capabilityId]?.generation == lease.capabilityGeneration

    fun invalidateActiveExecution(): SpatialPlatformExecutionLease? {
        val active = activeLease ?: return null
        activeLease = null
        removeRetiredCapabilityAfterExecutionEnds(active.capabilityId)
        return active
    }

    fun finish(lease: SpatialPlatformExecutionLease) {
        if (activeLease != lease) return
        activeLease = null
        removeRetiredCapabilityAfterExecutionEnds(lease.capabilityId)
    }

    private fun currentEntry(): Pair<UUID, CapabilityEntry<Capability>>? {
        val pref = preferredCapabilityId
        if (pref != null && pref !in retiredCapabilityIds) {
            capabilities[pref]?.let { return pref to it }
        }
        val firstId = firstRegisteredCapabilityId() ?: return null
        val entry = capabilities[firstId] ?: return null
        return firstId to entry
    }

    private fun firstRegisteredCapabilityId(): UUID? =
        capabilities.keys.firstOrNull { it !in retiredCapabilityIds }

    private fun liveCapabilityId(id: UUID?): UUID? =
        if (id != null && capabilities[id] != null && id !in retiredCapabilityIds) id else null

    private fun removeRetiredCapabilityAfterExecutionEnds(capabilityId: UUID) {
        if (!retiredCapabilityIds.remove(capabilityId)) return
        capabilities.remove(capabilityId)
        if (preferredCapabilityId == capabilityId) {
            preferredCapabilityId = firstRegisteredCapabilityId()
        }
    }
}

enum class SpatialPlatformImmersiveRequestProvenance {
    PREEXISTING,
    OPENED_BY_REQUEST
}

class SpatialPlatformImmersiveRequestProvenanceRegistry {
    private val map = LinkedHashMap<UUID, SpatialPlatformImmersiveRequestProvenance>()

    fun provenance(requestId: UUID, observingOpenSpace: Boolean): SpatialPlatformImmersiveRequestProvenance? {
        map[requestId]?.let { return it }
        if (!observingOpenSpace) return null
        map[requestId] = SpatialPlatformImmersiveRequestProvenance.PREEXISTING
        return SpatialPlatformImmersiveRequestProvenance.PREEXISTING
    }

    fun recordOpenedSpace(requestId: UUID) {
        if (map[requestId] != null) return
        map[requestId] = SpatialPlatformImmersiveRequestProvenance.OPENED_BY_REQUEST
    }

    fun clear(requestId: UUID) {
        map.remove(requestId)
    }

    fun retainOnly(requestId: UUID?) {
        val existing = requestId?.let { map[it] }
        map.clear()
        if (requestId != null && existing != null) {
            map[requestId] = existing
        }
    }
}

enum class SpatialPlatformImmersiveOpenWaitOutcome {
    PENDING,
    CONFIRMED,
    REVOKED,
    TIMED_OUT,
    OPEN_ACTION_REJECTED
}

class SpatialPlatformImmersiveSpaceObservation {
    var residency: SpatialPlatformImmersiveSpaceResidency? = null
        private set
    var revision: Long = 0L
        private set

    fun record(residency: SpatialPlatformImmersiveSpaceResidency) {
        this.residency = residency
        revision += 1L
    }

    fun confirms(residency: SpatialPlatformImmersiveSpaceResidency, afterRevision: Long): Boolean =
        revision > afterRevision && this.residency == residency

    fun openWaitOutcome(afterRevision: Long): SpatialPlatformImmersiveOpenWaitOutcome = when {
        confirms(SpatialPlatformImmersiveSpaceResidency.OPEN, afterRevision) -> SpatialPlatformImmersiveOpenWaitOutcome.CONFIRMED
        revision > afterRevision && residency == SpatialPlatformImmersiveSpaceResidency.CLOSED -> SpatialPlatformImmersiveOpenWaitOutcome.REVOKED
        else -> SpatialPlatformImmersiveOpenWaitOutcome.PENDING
    }
}

enum class SpatialPlatformWindowIdentity {
    MAIN,
    PLAYER
}

enum class SpatialPlatformWindowResidency {
    OPEN,
    CLOSED
}

enum class SpatialPlatformPlayerWindowState {
    ABSENT,
    OPENING,
    OPEN,
    CLOSING
}

class SpatialPlatformWindowObservation {
    private data class Entry(val residency: SpatialPlatformWindowResidency, val revision: Long)
    private val entries = LinkedHashMap<SpatialPlatformWindowIdentity, Entry>()

    fun record(residency: SpatialPlatformWindowResidency, window: SpatialPlatformWindowIdentity) {
        entries[window] = Entry(residency, revision(window) + 1L)
    }

    fun residency(window: SpatialPlatformWindowIdentity): SpatialPlatformWindowResidency? =
        entries[window]?.residency

    fun revision(window: SpatialPlatformWindowIdentity): Long =
        entries[window]?.revision ?: 0L
}

sealed interface SpatialPlatformPlaybackWindowTransition {
    data object StartWindowPlayback : SpatialPlatformPlaybackWindowTransition
    data object LeaveWindowPlayback : SpatialPlatformPlaybackWindowTransition
    data object PlayerWindowClosedByWearer : SpatialPlatformPlaybackWindowTransition
    data class EnterImmersivePlayback(val family: PresentationContentFamily) : SpatialPlatformPlaybackWindowTransition
    data class ExitImmersivePlayback(val family: PresentationContentFamily) : SpatialPlatformPlaybackWindowTransition
    data class CollapseImmersivePlayback(val family: PresentationContentFamily) : SpatialPlatformPlaybackWindowTransition
    data class NormalizeSpatialPlayback(val returnsToPlayer: Boolean) : SpatialPlatformPlaybackWindowTransition
}

enum class SpatialPlatformPlaybackWindowAction(val issuingWindow: SpatialPlatformWindowIdentity) {
    OPEN_IMMERSIVE_SPACE(SpatialPlatformWindowIdentity.PLAYER),
    DISMISS_PLAYER_WINDOW(SpatialPlatformWindowIdentity.PLAYER),
    PUSH_PLAYER_WINDOW(SpatialPlatformWindowIdentity.MAIN)
}

enum class SpatialPlatformPushedWindow {
    NONE,
    PLAYER,
    IMMERSIVE_SPACE
}

object SpatialPlatformPlaybackWindowPolicy {
    fun pushedWindow(residency: PlaybackResidency): SpatialPlatformPushedWindow = when (residency) {
        PlaybackResidency.Browsing, is PlaybackResidency.Closing -> SpatialPlatformPushedWindow.NONE
        is PlaybackResidency.Playing -> when (residency.host) {
            PlaybackHost.WINDOW -> SpatialPlatformPushedWindow.PLAYER
            PlaybackHost.IMMERSIVE_SPACE -> SpatialPlatformPushedWindow.IMMERSIVE_SPACE
        }
    }

    fun windowTransition(
        effect: SpatialPlatformEffect,
        residency: PlaybackResidency
    ): SpatialPlatformPlaybackWindowTransition? = when (effect) {
        is SpatialPlatformEffect.EnterImmersivePlayback ->
            SpatialPlatformPlaybackWindowTransition.EnterImmersivePlayback(effect.family)
        is SpatialPlatformEffect.ExitImmersivePlayback ->
            SpatialPlatformPlaybackWindowTransition.ExitImmersivePlayback(effect.family)
        is SpatialPlatformEffect.CollapseImmersivePlayback ->
            SpatialPlatformPlaybackWindowTransition.CollapseImmersivePlayback(effect.family)
        is SpatialPlatformEffect.NormalizeStoppedSpatialPlayback,
        is SpatialPlatformEffect.NormalizeInvalidatedSpatialPlayback ->
            SpatialPlatformPlaybackWindowTransition.NormalizeSpatialPlayback(
                returnsToPlayer = pushedWindow(residency) == SpatialPlatformPushedWindow.PLAYER
            )
        is SpatialPlatformEffect.SwapWindowPlaybackProjection,
        SpatialPlatformEffect.PresentEnvironmentPreview,
        SpatialPlatformEffect.DismissEnvironmentPreview,
        SpatialPlatformEffect.PresentEnvironmentCard -> null
    }

    fun isPresent(state: SpatialPlatformPlayerWindowState): Boolean =
        state == SpatialPlatformPlayerWindowState.OPENING || state == SpatialPlatformPlayerWindowState.OPEN

    fun actions(
        transition: SpatialPlatformPlaybackWindowTransition,
        playerWindowState: SpatialPlatformPlayerWindowState,
        retainsPlayerWindowDuringDockEntry: Boolean = false
    ): List<SpatialPlatformPlaybackWindowAction> = when (transition) {
        SpatialPlatformPlaybackWindowTransition.StartWindowPlayback ->
            if (isPresent(playerWindowState)) emptyList() else listOf(SpatialPlatformPlaybackWindowAction.PUSH_PLAYER_WINDOW)
        SpatialPlatformPlaybackWindowTransition.LeaveWindowPlayback ->
            if (isPresent(playerWindowState)) listOf(SpatialPlatformPlaybackWindowAction.DISMISS_PLAYER_WINDOW) else emptyList()
        SpatialPlatformPlaybackWindowTransition.PlayerWindowClosedByWearer -> emptyList()
        is SpatialPlatformPlaybackWindowTransition.EnterImmersivePlayback -> buildList {
            add(SpatialPlatformPlaybackWindowAction.OPEN_IMMERSIVE_SPACE)
            val suppressDismiss = transition.family == PresentationContentFamily.FLAT && retainsPlayerWindowDuringDockEntry
            if (isPresent(playerWindowState) && !suppressDismiss) {
                add(SpatialPlatformPlaybackWindowAction.DISMISS_PLAYER_WINDOW)
            }
        }
        is SpatialPlatformPlaybackWindowTransition.ExitImmersivePlayback,
        is SpatialPlatformPlaybackWindowTransition.CollapseImmersivePlayback ->
            if (isPresent(playerWindowState)) emptyList() else listOf(SpatialPlatformPlaybackWindowAction.PUSH_PLAYER_WINDOW)
        is SpatialPlatformPlaybackWindowTransition.NormalizeSpatialPlayback -> if (transition.returnsToPlayer) {
            if (isPresent(playerWindowState)) emptyList() else listOf(SpatialPlatformPlaybackWindowAction.PUSH_PLAYER_WINDOW)
        } else {
            if (isPresent(playerWindowState)) listOf(SpatialPlatformPlaybackWindowAction.DISMISS_PLAYER_WINDOW) else emptyList()
        }
    }
}

object SpatialPlatformBrowserWindowVisibilityPolicy {
    fun hidesBrowser(window: SpatialPlatformWindowIdentity, playbackResidency: PlaybackResidency): Boolean {
        if (window != SpatialPlatformWindowIdentity.MAIN) return false
        return playbackResidency != PlaybackResidency.Browsing
    }
}

object PortalPlaybackViewportRefreshPolicy {
    fun requiresRefresh(transition: SpatialPlatformPlaybackWindowTransition): Boolean =
        transition == SpatialPlatformPlaybackWindowTransition.CollapseImmersivePlayback(PresentationContentFamily.PANORAMIC)
}

class PortalPlaybackViewportRefreshState {
    var requestedRevision: Long = 0L
        private set
    var appliedRevision: Long = 0L
        private set

    fun request(): Long {
        requestedRevision += 1L
        return requestedRevision
    }

    fun recordApplied(revision: Long) {
        if (revision > requestedRevision) return
        appliedRevision = max(appliedRevision, revision)
    }

    fun hasApplied(revision: Long): Boolean = appliedRevision >= revision
}

class SpatialPlatformSerializedActionLane {
    private var tail: CompletableDeferred<Unit>? = null

    suspend fun <R> perform(
        isLive: () -> Boolean,
        operation: suspend () -> R
    ): R? {
        if (!isLive()) return null
        val prev = tail
        val mine = CompletableDeferred<Unit>()
        tail = mine
        return try {
            prev?.await()
            if (!isLive()) return null
            val res = operation()
            if (!isLive()) null else res
        } finally {
            mine.complete(Unit)
        }
    }
}

enum class SpatialPlatformPresentationFailureRecovery {
    UNAVAILABLE,
    PREVIOUS_PRESENTATION_RESTORED
}

object SpatialPlatformPresentationFailurePolicy {
    fun shouldStopPlayback(
        effect: SpatialPlatformEffect,
        recovery: SpatialPlatformPresentationFailureRecovery
    ): Boolean {
        if (recovery == SpatialPlatformPresentationFailureRecovery.PREVIOUS_PRESENTATION_RESTORED) return false
        return when (effect) {
            is SpatialPlatformEffect.EnterImmersivePlayback,
            is SpatialPlatformEffect.ExitImmersivePlayback,
            is SpatialPlatformEffect.SwapWindowPlaybackProjection -> true
            else -> false
        }
    }

    fun showsUserVisibleIssue(effect: SpatialPlatformEffect): Boolean =
        effect !is SpatialPlatformEffect.CollapseImmersivePlayback
}

object SpatialPlatformEffectDrainPolicy {
    fun shouldClaim(effect: SpatialPlatformEffect, applicationIsActive: Boolean): Boolean =
        effect is SpatialPlatformEffect.NormalizeStoppedSpatialPlayback || applicationIsActive
}

object SpatialPlatformActivationWatchdogPolicy {
    fun shouldReportMissingExecutor(hasPendingEffect: Boolean, registeredExecutorCount: Int): Boolean =
        hasPendingEffect && registeredExecutorCount == 0
}

object SpatialPlatformPlaybackHostActivationPolicy {
    fun shouldRestorePlayerWindow(
        residency: PlaybackResidency,
        playerWindowState: SpatialPlatformPlayerWindowState,
        lifecycle: PlaybackProductLifecycle
    ): Boolean {
        if (residency != PlaybackResidency.Playing(PlaybackHost.WINDOW) ||
            playerWindowState != SpatialPlatformPlayerWindowState.ABSENT
        ) return false
        return when (lifecycle) {
            PlaybackProductLifecycle.READY,
            PlaybackProductLifecycle.PLAYING,
            PlaybackProductLifecycle.PAUSED,
            PlaybackProductLifecycle.ENDED,
            PlaybackProductLifecycle.FAILED -> true
            PlaybackProductLifecycle.IDLE,
            PlaybackProductLifecycle.LOADING -> false
        }
    }
}

object SpatialPlatformPlayerWindowClosurePolicy {
    fun awaitsUserDismissalConfirmation(
        hasActivePlaybackRequest: Boolean,
        playerWindowStateBeforeDisconnect: SpatialPlatformPlayerWindowState
    ): Boolean = hasActivePlaybackRequest && playerWindowStateBeforeDisconnect != SpatialPlatformPlayerWindowState.CLOSING
}

object SpatialPlatformWindowScenePolicy {
    fun isOrphaned(ownSessionIdentifier: String?, liveSessionIdentifier: String?): Boolean {
        if (ownSessionIdentifier == null || liveSessionIdentifier == null) return false
        return ownSessionIdentifier != liveSessionIdentifier
    }
}

object SpatialPlatformImmersiveExitWindowRevealPolicy {
    fun shouldRevealMainWindow(sourceRendererIsReleased: Boolean, targetSessionIsActivated: Boolean): Boolean =
        sourceRendererIsReleased && targetSessionIsActivated

    fun shouldBeginVisualCutover(
        transition: PlaybackPresentationTransition?,
        surfacePresentation: PlaybackPresentation,
        targetSurfacePixelIdentityIsCurrent: Boolean
    ): Boolean {
        if (transition == null ||
            !transition.previousPresentation.usesImmersiveStage ||
            !transition.targetPresentation.usesPlayerWindow ||
            transition.targetPresentation != surfacePresentation
        ) return false
        return targetSurfacePixelIdentityIsCurrent
    }

    fun isRevealingMainWindow(transition: PlaybackPresentationTransition?): Boolean =
        transition != null &&
            transition.previousPresentation.usesImmersiveStage &&
            transition.targetPresentation.usesPlayerWindow
}

object PlayerWindowChromeHostingPolicy {
    fun hostsPlaybackOrnament(
        settledPresentationUsesMainWindow: Boolean,
        isRevealingPlayerWindow: Boolean,
        visualCutoverMayBegin: Boolean
    ): Boolean = settledPresentationUsesMainWindow || (isRevealingPlayerWindow && visualCutoverMayBegin)
}

enum class PlayerWindowSystemOverlayVisibility {
    HIDDEN,
    AUTOMATIC
}

object PlayerWindowSystemOverlayPolicy {
    fun visibility(showsPlaybackChrome: Boolean): PlayerWindowSystemOverlayVisibility =
        if (showsPlaybackChrome) PlayerWindowSystemOverlayVisibility.AUTOMATIC
        else PlayerWindowSystemOverlayVisibility.HIDDEN
}

enum class RuntimeVisualPresentationState {
    HIDDEN,
    PLACEHOLDER,
    AUDIO_VISIBLE,
    VIDEO_VISIBLE
}

object PlayerWindowGlassPolicy {
    fun showsGlass(
        presentationState: RuntimeVisualPresentationState,
        isRevealingPlayerWindow: Boolean,
        hasActiveSession: Boolean,
        showsLoadingIndicator: Boolean = false
    ): Boolean {
        if (isRevealingPlayerWindow) return false
        return when (presentationState) {
            RuntimeVisualPresentationState.VIDEO_VISIBLE -> false
            RuntimeVisualPresentationState.AUDIO_VISIBLE -> true
            RuntimeVisualPresentationState.HIDDEN,
            RuntimeVisualPresentationState.PLACEHOLDER -> !hasActiveSession || showsLoadingIndicator
        }
    }
}

object WindowPlaybackLoadingVisibility {
    fun shouldShow(
        hasPlaybackError: Boolean,
        loadingVisibility: PlaybackLoadingVisibility,
        isPresentationTransitionActive: Boolean
    ): Boolean = !hasPlaybackError &&
        loadingVisibility == PlaybackLoadingVisibility.LOADING &&
        !isPresentationTransitionActive
}

object ImmersivePlaybackStallIndicatorPlacement {
    fun isVisible(
        loadingStage: PlaybackLoadingStage?,
        presentation: PlaybackPresentation,
        transitionIsActive: Boolean
    ): Boolean = loadingStage != null && presentation.usesImmersiveStage && !transitionIsActive
}

object PlaybackPresentationRendererBindingPolicy {
    fun shouldBindRenderer(
        forPresentation: PlaybackPresentation,
        settledPresentation: PlaybackPresentation,
        previousPresentation: PlaybackPresentation?,
        targetPresentation: PlaybackPresentation?,
        sourceRendererMayRelease: Boolean,
        targetRendererMayBind: Boolean
    ): Boolean {
        if (previousPresentation == null || targetPresentation == null || previousPresentation == targetPresentation) {
            return forPresentation == settledPresentation
        }
        val crossesRoots = previousPresentation.usesPlayerWindow != targetPresentation.usesPlayerWindow
        if (!crossesRoots) return true
        if (forPresentation.usesPlayerWindow == previousPresentation.usesPlayerWindow) {
            return !sourceRendererMayRelease
        }
        if (forPresentation.usesPlayerWindow == targetPresentation.usesPlayerWindow) {
            return targetRendererMayBind
        }
        return false
    }
}

object PlaybackPresentationTransitionAppearance {
    const val SOURCE_FADE_DURATION_SECONDS: Double = 2.0
    const val RENDERER_TRANSFER_DELAY_SECONDS: Double = 0.5
    const val TARGET_FADE_DURATION_SECONDS: Double = 0.8
    const val TARGET_PREPARATION_OPACITY: Double = 0.001

    fun opacity(
        hostedPresentation: PlaybackPresentation,
        settledPresentation: PlaybackPresentation,
        transition: PlaybackPresentationTransition?,
        visualCutoverMayBegin: Boolean = true
    ): Double {
        if (transition != null) {
            if (!visualCutoverMayBegin) {
                return if (hostedPresentation == transition.targetPresentation) TARGET_PREPARATION_OPACITY else 1.0
            }
            return if (hostedPresentation == transition.targetPresentation) 1.0 else 0.0
        }
        return if (hostedPresentation == settledPresentation) 1.0 else 0.0
    }

    fun windowSceneHostOpacity(
        hostedPresentation: PlaybackPresentation,
        settledPresentation: PlaybackPresentation,
        transition: PlaybackPresentationTransition?,
        visualCutoverMayBegin: Boolean = true
    ): Double = if (transition != null) 1.0 else opacity(hostedPresentation, settledPresentation, null, visualCutoverMayBegin)

    fun windowVideoEntityOpacity(
        hostedPresentation: PlaybackPresentation,
        settledPresentation: PlaybackPresentation,
        transition: PlaybackPresentationTransition?,
        visualCutoverMayBegin: Boolean
    ): Double {
        if (transition != null &&
            hostedPresentation == transition.previousPresentation &&
            transition.previousPresentation.usesPlayerWindow &&
            transition.targetPresentation.usesImmersiveStage
        ) return 1.0
        return opacity(hostedPresentation, settledPresentation, transition, visualCutoverMayBegin)
    }

    fun animatesWindowVideoEntity(transition: PlaybackPresentationTransition?): Boolean =
        !(transition != null && transition.previousPresentation.usesImmersiveStage && transition.targetPresentation.usesPlayerWindow)

    fun acceptsInput(
        hostedPresentation: PlaybackPresentation,
        settledPresentation: PlaybackPresentation,
        transition: PlaybackPresentationTransition?
    ): Boolean = transition == null && hostedPresentation == settledPresentation
}

enum class PlaybackModeRecoveryAction {
    NONE,
    REQUEST_MODES_AGAIN,
    EXHAUSTED
}

class PlaybackModeRequestRetry {
    private var requestSignature: String? = null
    private var firstRequestAtSeconds: Double? = null
    private var lastRequestAtSeconds: Double? = null
    private var unreportedModeSinceSeconds: Double? = null
    private var exhaustedSignature: String? = null

    fun recoveryAction(
        presentation: PlaybackPresentation,
        desiredImmersiveViewingMode: String,
        actualImmersiveViewingMode: String?,
        desiredSpatialVideoMode: String,
        actualSpatialVideoMode: String?,
        nowSeconds: Double
    ): PlaybackModeRecoveryAction {
        if (actualImmersiveViewingMode == null) {
            val started = unreportedModeSinceSeconds ?: nowSeconds
            if (nowSeconds - started < UNREPORTED_MODE_WINDOW_SECONDS) {
                unreportedModeSinceSeconds = started
                return PlaybackModeRecoveryAction.NONE
            }
            unreportedModeSinceSeconds = nowSeconds
            requestSignature = null
        } else {
            unreportedModeSinceSeconds = null
        }
        val immersiveNeeds = actualImmersiveViewingMode == null || actualImmersiveViewingMode != desiredImmersiveViewingMode
        val spatialNeeds = actualSpatialVideoMode != desiredSpatialVideoMode
        if (!spatialNeeds && !immersiveNeeds) {
            reset()
            return PlaybackModeRecoveryAction.NONE
        }
        val sig = "${presentation.name}|$desiredImmersiveViewingMode|$desiredSpatialVideoMode"
        if (requestSignature != sig) {
            requestSignature = sig
            firstRequestAtSeconds = nowSeconds
            lastRequestAtSeconds = null
        }
        val first = firstRequestAtSeconds
        if (first == null || nowSeconds - first > RETRY_WINDOW_SECONDS) {
            if (exhaustedSignature == sig) return PlaybackModeRecoveryAction.NONE
            exhaustedSignature = sig
            return PlaybackModeRecoveryAction.EXHAUSTED
        }
        val last = lastRequestAtSeconds
        if (last != null && nowSeconds - last < MINIMUM_REQUEST_INTERVAL_SECONDS) {
            return PlaybackModeRecoveryAction.NONE
        }
        lastRequestAtSeconds = nowSeconds
        return PlaybackModeRecoveryAction.REQUEST_MODES_AGAIN
    }

    fun reset() {
        requestSignature = null
        firstRequestAtSeconds = null
        lastRequestAtSeconds = null
        unreportedModeSinceSeconds = null
        exhaustedSignature = null
    }

    companion object {
        const val RETRY_WINDOW_SECONDS: Double = 3.0
        const val MINIMUM_REQUEST_INTERVAL_SECONDS: Double = 0.25
        const val UNREPORTED_MODE_WINDOW_SECONDS: Double = 8.0
    }
}

data class PlaybackRealityViewHostIdentity(val id: UUID = UUID.randomUUID()) {
    val description: String get() = "EnchronRealityView.spatial#$id"
}

enum class PlaybackRealityViewTopologyWriteDecision {
    ALLOWED,
    INACTIVE_HOST,
    ENTITY_OWNED_BY_ANOTHER_ACTIVE_HOST
}

object PlaybackRealityViewTopologyWritePolicy {
    fun decision(
        currentHostIsActive: Boolean,
        entityIsActive: Boolean,
        entityIsInCurrentHost: Boolean
    ): PlaybackRealityViewTopologyWriteDecision = when {
        !currentHostIsActive -> PlaybackRealityViewTopologyWriteDecision.INACTIVE_HOST
        entityIsInCurrentHost || !entityIsActive -> PlaybackRealityViewTopologyWriteDecision.ALLOWED
        else -> PlaybackRealityViewTopologyWriteDecision.ENTITY_OWNED_BY_ANOTHER_ACTIVE_HOST
    }
}

class PlaybackRealityViewUpdateSchedulingState {
    enum class Submission { START, QUEUE_LATEST }
    enum class Completion { START_LATEST, IDLE }

    private var isRunning = false
    private var hasQueuedUpdate = false

    fun submit(): Submission {
        if (!isRunning) {
            isRunning = true
            return Submission.START
        }
        hasQueuedUpdate = true
        return Submission.QUEUE_LATEST
    }

    fun complete(): Completion {
        if (!isRunning) return Completion.IDLE
        if (hasQueuedUpdate) {
            hasQueuedUpdate = false
            return Completion.START_LATEST
        }
        isRunning = false
        return Completion.IDLE
    }

    fun cancel() {
        isRunning = false
        hasQueuedUpdate = false
    }
}

sealed interface EffectiveMediaFormatPresentationResolution {
    data object Unchanged : EffectiveMediaFormatPresentationResolution
    data class Present(val presentation: PlaybackPresentation) : EffectiveMediaFormatPresentationResolution
}

object EffectiveMediaFormatPresentationResolver {
    fun resolve(
        interpretation: EffectiveMediaFormatInterpretation,
        fromPresentation: PlaybackPresentation
    ): EffectiveMediaFormatPresentationResolution {
        val family = if (interpretation.isPanoramic) PresentationContentFamily.PANORAMIC else PresentationContentFamily.FLAT
        return if (fromPresentation.contentFamily == family) {
            EffectiveMediaFormatPresentationResolution.Unchanged
        } else {
            EffectiveMediaFormatPresentationResolution.Present(family.mainWindowPresentation)
        }
    }
}

sealed interface EffectiveMediaFormatPresentationPlacement {
    data class PlaceDirectly(val family: PresentationContentFamily) : EffectiveMediaFormatPresentationPlacement
    data class Transition(val target: PlaybackPresentation) : EffectiveMediaFormatPresentationPlacement
}

object EffectiveMediaFormatPresentationPlacementPolicy {
    fun placement(
        target: PlaybackPresentation,
        current: PlaybackPresentation,
        attachedPresentation: PlaybackPresentation?
    ): EffectiveMediaFormatPresentationPlacement =
        if (attachedPresentation == null && current.usesPlayerWindow && target.usesPlayerWindow) {
            EffectiveMediaFormatPresentationPlacement.PlaceDirectly(target.contentFamily)
        } else {
            EffectiveMediaFormatPresentationPlacement.Transition(target)
        }
}

object PlaybackPanelSettingsPolicy {
    fun showsVideoFormatEditor(presentation: PlaybackPresentation): Boolean = presentation.usesPlayerWindow
    fun showsPlacementControls(presentation: PlaybackPresentation): Boolean =
        !presentation.usesPlayerWindow && presentation.contentFamily == PresentationContentFamily.FLAT
    fun settingsAreAvailable(presentation: PlaybackPresentation): Boolean =
        showsVideoFormatEditor(presentation) || showsPlacementControls(presentation)
}

object PlaybackPresentationAvailability {
    fun presentationAfterApplying(format: MediaFormat): PlaybackPresentation =
        if (format.projection.isPanoramic) PlaybackPresentation.PORTAL else PlaybackPresentation.WINDOW
}

enum class PresentationSettlementPhase(val rawValue: String) {
    SURFACE_ATTACHED("surfaceAttached"),
    SETTLED("settled")
}

data class PresentationStateRecord(
    val mediaSessionId: String,
    val requestedMode: String,
    val phase: String,
    val displayedPixelBuffer: Boolean = false
)

data class PlaybackPresentationSurfacePixelIdentity(
    val technicalSessionId: String?,
    val videoComponentRevision: Long,
    val streamEpoch: Long?
)

enum class PresentationSettlementFault {
    TIMEOUT
}

object PresentationTransitionCommitPolicy {
    fun canCommit(
        record: PresentationStateRecord,
        presentation: PlaybackPresentation,
        activeTechnicalSessionId: String,
        lifecycle: PlaybackProductLifecycle
    ): Boolean =
        record.mediaSessionId == activeTechnicalSessionId &&
            record.requestedMode.equals(presentation.name, ignoreCase = true) &&
            record.phase == PresentationSettlementPhase.SETTLED.rawValue &&
            record.displayedPixelBuffer &&
            lifecycle != PlaybackProductLifecycle.IDLE

    fun surfacePixelIdentityIsCurrent(
        record: PresentationStateRecord,
        presentation: PlaybackPresentation,
        reported: PlaybackPresentationSurfacePixelIdentity,
        current: PlaybackPresentationSurfacePixelIdentity,
        lifecycle: PlaybackProductLifecycle
    ): Boolean =
        canCommit(record, presentation, current.technicalSessionId ?: "", lifecycle) &&
            reported.technicalSessionId == current.technicalSessionId &&
            reported.videoComponentRevision == current.videoComponentRevision &&
            reported.streamEpoch == current.streamEpoch
}

data class SpatialPresentationReadiness(
    val componentIsReady: Boolean = true,
    val immersiveModeMatches: Boolean = true,
    val projectionIsAdopted: Boolean = true,
    val viewingModeMatches: Boolean = true,
    val spatialModeMatches: Boolean = true,
    val displayedPixelBuffer: Boolean = false
) {
    val isReadyToRevealForPixelProof: Boolean
        get() = componentIsReady && immersiveModeMatches && projectionIsAdopted && viewingModeMatches && spatialModeMatches && !displayedPixelBuffer

    val isSettled: Boolean
        get() = componentIsReady && immersiveModeMatches && projectionIsAdopted && viewingModeMatches && spatialModeMatches && displayedPixelBuffer
}

data class PortalToPanoramaRevealTarget(
    val transitionId: UUID,
    val technicalSessionId: String,
    val videoComponentRevision: Long,
    val entityId: String
) {
    companion object {
        fun from(
            transition: PlaybackPresentationTransition,
            technicalSessionId: String,
            videoComponentRevision: Long,
            entityId: String
        ): PortalToPanoramaRevealTarget? {
            if (transition.previousPresentation != PlaybackPresentation.PORTAL ||
                transition.targetPresentation != PlaybackPresentation.PANORAMA
            ) return null
            return PortalToPanoramaRevealTarget(transition.id, technicalSessionId, videoComponentRevision, entityId)
        }
    }
}

class PortalToPanoramaTargetRevealState {
    private var admittedTarget: PortalToPanoramaRevealTarget? = null

    fun admit(target: PortalToPanoramaRevealTarget, readiness: SpatialPresentationReadiness): Boolean {
        if (!readiness.isReadyToRevealForPixelProof) return false
        if (admittedTarget == target) return false
        admittedTarget = target
        return true
    }

    fun opacity(target: PortalToPanoramaRevealTarget, otherwise: Double): Double =
        if (admittedTarget == target) 1.0 else otherwise
}

enum class SpatialFirstFrameUpdateDecision {
    REQUEST_UPDATE,
    FIRST_FRAME_ARRIVED,
    SURFACE_NO_LONGER_VIABLE
}

object SpatialFirstFrameUpdateDrivePolicy {
    fun decide(surfaceCanStillSettle: Boolean, currentRendererHasPixels: Boolean): SpatialFirstFrameUpdateDecision = when {
        !surfaceCanStillSettle -> SpatialFirstFrameUpdateDecision.SURFACE_NO_LONGER_VIABLE
        currentRendererHasPixels -> SpatialFirstFrameUpdateDecision.FIRST_FRAME_ARRIVED
        else -> SpatialFirstFrameUpdateDecision.REQUEST_UPDATE
    }
}

enum class SpatialPresentationRefreshTrigger {
    VIEWING_MODE_DID_CHANGE,
    IMMERSIVE_VIEWING_MODE_DID_CHANGE,
    IMMERSIVE_VIEWING_MODE_DID_TRANSITION,
    SPATIAL_VIDEO_MODE_DID_CHANGE,
    RENDERING_STATUS_DID_CHANGE,
    CONTENT_TYPE_DID_CHANGE
}

object SpatialPlaybackSurfaceSettlementPolicy {
    fun contentTypeMatches(
        projection: PlaybackProjectionType,
        sourceContentKind: SourceVideoContentKind,
        provenance: MediaFormatProvenance,
        observedContentType: String
    ): Boolean {
        val ct = observedContentType.lowercase().filter { it.isLetterOrDigit() }
        if (provenance == MediaFormatProvenance.SOURCE) {
            return when (sourceContentKind) {
                SourceVideoContentKind.HALF_EQUIRECTANGULAR -> ct == "halfequirectangular"
                SourceVideoContentKind.EQUIRECTANGULAR -> ct == "equirectangular"
                SourceVideoContentKind.PARAMETRIC_IMMERSIVE -> ct == "parametricimmersive"
                SourceVideoContentKind.APPLE_IMMERSIVE_VIDEO -> ct == "immersive"
                SourceVideoContentKind.RECTILINEAR, SourceVideoContentKind.SPATIAL_VIDEO -> false
            }
        }
        return when (projection) {
            PlaybackProjectionType.FLAT -> false
            PlaybackProjectionType.EQUIRECTANGULAR_360,
            PlaybackProjectionType.CUSTOM_ANGLE -> ct == "equirectangular"
            PlaybackProjectionType.EQUIRECTANGULAR_180 -> ct == "halfequirectangular"
        }
    }

    fun viewingModeMatches(
        stereoLayout: PlaybackStereoLayout,
        observedViewingMode: String?,
        requiresObservedMode: Boolean = false
    ): Boolean {
        val mode = observedViewingMode?.lowercase()?.filter { it.isLetterOrDigit() }
        return when (stereoLayout) {
            PlaybackStereoLayout.MONO -> mode == "mono" || (mode == null && !requiresObservedMode)
            PlaybackStereoLayout.MULTIVIEW,
            PlaybackStereoLayout.SIDE_BY_SIDE,
            PlaybackStereoLayout.TOP_BOTTOM -> mode == "stereo"
        }
    }

    fun immersiveViewingModeMatches(
        contentIsPanoramic: Boolean,
        requiresTransitionConfirmation: Boolean,
        desiredImmersiveViewingMode: String,
        observedImmersiveViewingMode: String?
    ): Boolean {
        if (!contentIsPanoramic || !requiresTransitionConfirmation) return true
        val desired = desiredImmersiveViewingMode.lowercase().filter { it.isLetterOrDigit() }
        val observed = observedImmersiveViewingMode?.lowercase()?.filter { it.isLetterOrDigit() }
        return observed == desired
    }

    fun explicitOverrideAdoptionIsConfirmed(
        projection: PlaybackProjectionType,
        stereoLayout: PlaybackStereoLayout,
        provenance: MediaFormatProvenance,
        acceptedRendererProjectionKind: String?,
        desiredImmersiveViewingMode: String,
        observedImmersiveViewingMode: String?,
        observedViewingMode: String?
    ): Boolean {
        if (provenance != MediaFormatProvenance.USER_OVERRIDE) return false
        val accepted = acceptedRendererProjectionKind?.lowercase()?.filter { it.isLetterOrDigit() }
        val projMatches = when (projection) {
            PlaybackProjectionType.FLAT -> false
            PlaybackProjectionType.EQUIRECTANGULAR_180 -> accepted == "halfequirectangular"
            PlaybackProjectionType.EQUIRECTANGULAR_360,
            PlaybackProjectionType.CUSTOM_ANGLE -> accepted == "equirectangular"
        }
        return projMatches &&
            immersiveViewingModeMatches(true, true, desiredImmersiveViewingMode, observedImmersiveViewingMode) &&
            viewingModeMatches(stereoLayout, observedViewingMode, requiresObservedMode = true)
    }
}

sealed interface SpatialImmersiveSpaceOpeningContext {
    data object Environment : SpatialImmersiveSpaceOpeningContext
    data class Playback(val presentation: PlaybackPresentation) : SpatialImmersiveSpaceOpeningContext
}

object SpatialImmersiveSpacePolicy {
    val progressiveImmersionRange: ClosedFloatingPointRange<Double> = 0.3..1.0
    const val PANORAMA_OPENING_INITIAL_AMOUNT: Double = 1.0

    fun openingInitialAmount(
        context: SpatialImmersiveSpaceOpeningContext,
        lastObservedAmount: Double?
    ): Double? = when (context) {
        SpatialImmersiveSpaceOpeningContext.Environment -> normalized(lastObservedAmount)
        is SpatialImmersiveSpaceOpeningContext.Playback -> when (context.presentation) {
            PlaybackPresentation.PANORAMA -> PANORAMA_OPENING_INITIAL_AMOUNT
            else -> normalized(lastObservedAmount)
        }
    }

    fun normalized(amount: Double?): Double? {
        if (amount == null || !amount.isFinite()) return null
        return amount.coerceIn(progressiveImmersionRange.start, progressiveImmersionRange.endInclusive)
    }
}

sealed interface ImmersiveSurroundingsEffect {
    data object None : ImmersiveSurroundingsEffect
    data object UltraDark : ImmersiveSurroundingsEffect
    data class ColorMultiply(val tint: EnvironmentSurroundingsTint) : ImmersiveSurroundingsEffect
}

object ImmersiveSurroundingsEffectPolicy {
    fun resolve(
        presentation: PlaybackPresentation,
        environmentContext: EnvironmentContext,
        transition: PlaybackPresentationTransition? = null,
        sourceRendererMayRelease: Boolean = false,
        playbackDimmingEnabled: Boolean
    ): ImmersiveSurroundingsEffect {
        val effectivePresentation: PlaybackPresentation
        val effectiveEnvironment: EnvironmentContext
        if (transition != null) {
            if (transition.previousPresentation.usesImmersiveStage &&
                transition.targetPresentation.usesPlayerWindow &&
                !sourceRendererMayRelease
            ) {
                effectivePresentation = transition.previousPresentation
                effectiveEnvironment = transition.previousEnvironment
            } else {
                effectivePresentation = transition.targetPresentation
                effectiveEnvironment = transition.targetEnvironment
            }
        } else {
            effectivePresentation = presentation
            effectiveEnvironment = environmentContext
        }

        val env = effectiveEnvironment.environment
        if (env != null) {
            val descriptor = EnvironmentSceneCatalog.descriptor(env)
            val appearance = if (descriptor.supportsDarkAppearance) {
                effectiveEnvironment.effect ?: EnvironmentAppearance.inactiveFallback
            } else {
                EnvironmentAppearance.LIGHT
            }
            val dims = playbackDimmingEnabled && effectivePresentation.usesImmersiveStage
            val lighting = descriptor.surroundingsLighting
            return if (lighting != null) {
                ImmersiveSurroundingsEffect.ColorMultiply(lighting.tint(appearance, dims))
            } else if (dims) {
                ImmersiveSurroundingsEffect.UltraDark
            } else {
                ImmersiveSurroundingsEffect.None
            }
        }

        if (effectivePresentation == PlaybackPresentation.PANORAMA) {
            return if (playbackDimmingEnabled) ImmersiveSurroundingsEffect.UltraDark else ImmersiveSurroundingsEffect.None
        }
        return ImmersiveSurroundingsEffect.None
    }
}

class EnvironmentPreviewAutoCollapseGate {
    var pendingEnvironment: CinemaEnvironmentId? = null
        private set

    fun arm(environment: CinemaEnvironmentId) {
        pendingEnvironment = environment
    }

    fun cancel() {
        pendingEnvironment = null
    }

    fun consumeIfReady(
        loadedEnvironment: CinemaEnvironmentId?,
        activeEnvironment: CinemaEnvironmentId?,
        isCompact: Boolean
    ): Boolean {
        if (isCompact) {
            pendingEnvironment = null
            return false
        }
        val pending = pendingEnvironment ?: return false
        if (activeEnvironment != pending || loadedEnvironment != pending) return false
        pendingEnvironment = null
        return true
    }
}

class EnvironmentWarmCache<SceneResource : Any> {
    private val prepared = LinkedHashMap<CinemaEnvironmentId, SceneResource>()

    fun isPrepared(environment: CinemaEnvironmentId): Boolean = prepared.containsKey(environment)

    fun storePrepared(environment: CinemaEnvironmentId, resource: SceneResource) {
        prepared[environment] = resource
    }

    fun takeReadyPrepared(environment: CinemaEnvironmentId): SceneResource? = prepared.remove(environment)

    fun returnPrepared(
        environment: CinemaEnvironmentId,
        resource: SceneResource,
        onPrepareForReuse: (SceneResource) -> Unit = {}
    ) {
        if (prepared.containsKey(environment)) return
        onPrepareForReuse(resource)
        prepared[environment] = resource
    }

    fun evict(environment: CinemaEnvironmentId) {
        prepared.remove(environment)
    }

    fun evictAll() {
        prepared.clear()
    }
}
