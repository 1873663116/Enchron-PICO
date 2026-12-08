package com.xiongzhipeng.enchron.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PlaybackProductLifecycle(val rawValue: String) {
    IDLE("idle"),
    LOADING("loading"),
    READY("ready"),
    PLAYING("playing"),
    PAUSED("paused"),
    ENDED("ended"),
    FAILED("failed")
}

@Serializable
data class PlaybackPosition(
    val seconds: Double = 0.0,
    val duration: Double = 0.0
) {
    val safeSeconds: Double get() = max(0.0, seconds)
    val safeDuration: Double get() = max(0.0, duration)
    val progress: Double
        get() = if (safeDuration > 0.0) (safeSeconds / safeDuration).coerceIn(0.0, 1.0) else 0.0
}

@Serializable
sealed interface ViewingStatus {
    @Serializable
    data class Resumable(val positionSeconds: Double, val durationSeconds: Double) : ViewingStatus

    @Serializable
    data class Completed(val durationSeconds: Double) : ViewingStatus
}

data class PlaybackSessionEvidence(
    val durationSeconds: Double,
    val positionSeconds: Double,
    val actualPlaybackSeconds: Double,
    val endedNaturally: Boolean
) {
    val safeDurationSeconds: Double get() = max(0.0, durationSeconds)
    val safePositionSeconds: Double get() = max(0.0, positionSeconds)
    val safeActualPlaybackSeconds: Double get() = max(0.0, actualPlaybackSeconds)
}

sealed interface ViewingStateMutation {
    data object Unchanged : ViewingStateMutation
    data object Remove : ViewingStateMutation
    data class Save(val status: ViewingStatus) : ViewingStateMutation
}

object ViewingStatePolicy {
    const val MINIMUM_CONTENT_DURATION_SECONDS: Double = 15.0 * 60.0
    const val MINIMUM_ACTUAL_PLAYBACK_SECONDS: Double = 15.0
    const val MAXIMUM_NEAR_END_SECONDS: Double = 5.0 * 60.0
    const val NEAR_END_DURATION_FRACTION: Double = 0.1

    fun mutation(evidence: PlaybackSessionEvidence): ViewingStateMutation {
        val duration = evidence.safeDurationSeconds
        if (duration <= 0.0) return ViewingStateMutation.Unchanged
        if (duration < MINIMUM_CONTENT_DURATION_SECONDS) return ViewingStateMutation.Remove
        if (evidence.endedNaturally) {
            return ViewingStateMutation.Save(ViewingStatus.Completed(duration))
        }
        if (evidence.safeActualPlaybackSeconds < MINIMUM_ACTUAL_PLAYBACK_SECONDS) {
            return ViewingStateMutation.Unchanged
        }
        val position = min(evidence.safePositionSeconds, duration)
        val remaining = duration - position
        val nearEndThreshold = min(duration * NEAR_END_DURATION_FRACTION, MAXIMUM_NEAR_END_SECONDS)
        if (remaining <= nearEndThreshold) {
            return ViewingStateMutation.Remove
        }
        return ViewingStateMutation.Save(ViewingStatus.Resumable(position, duration))
    }
}

class ActualPlaybackAccumulator {
    var seconds: Double = 0.0
        private set
    private var previousTimeSeconds: Double? = null
    private var previousPositionSeconds: Double? = null

    fun record(
        positionSeconds: Double,
        atTimeSeconds: Double,
        isPlaying: Boolean,
        playbackRate: Double
    ): Double {
        val prevTime = previousTimeSeconds
        val prevPos = previousPositionSeconds
        previousTimeSeconds = atTimeSeconds
        previousPositionSeconds = positionSeconds
        if (!isPlaying || prevTime == null || prevPos == null) return seconds
        val wallInterval = atTimeSeconds - prevTime
        val mediaInterval = positionSeconds - prevPos
        if (wallInterval <= 0.0 || mediaInterval <= 0.0) return seconds
        seconds += min(wallInterval, mediaInterval / max(playbackRate, 0.25))
        return seconds
    }

    fun markDiscontinuity() {
        previousTimeSeconds = null
        previousPositionSeconds = null
    }

    fun reset() {
        seconds = 0.0
        previousTimeSeconds = null
        previousPositionSeconds = null
    }
}

enum class PlaybackEndBehavior {
    REPEAT_ONE,
    PLAY_NEXT
}

enum class ResumePolicy {
    ASK_EVERY_TIME,
    ALWAYS_RESUME,
    ALWAYS_START_FROM_BEGINNING
}

data class PlaybackPreferences(
    val resumePolicy: ResumePolicy = ResumePolicy.ASK_EVERY_TIME,
    val endBehavior: PlaybackEndBehavior = PlaybackEndBehavior.REPEAT_ONE,
    val defaultSpeed: Double = 1.0
)

sealed interface PlaybackEndedAffordance {
    data object Replay : PlaybackEndedAffordance
    data class PlayNext(val available: Boolean) : PlaybackEndedAffordance
}

object PlaybackEndPolicy {
    fun affordance(behavior: PlaybackEndBehavior, nextAvailable: Boolean): PlaybackEndedAffordance =
        when (behavior) {
            PlaybackEndBehavior.REPEAT_ONE -> PlaybackEndedAffordance.Replay
            PlaybackEndBehavior.PLAY_NEXT -> PlaybackEndedAffordance.PlayNext(nextAvailable)
        }
}

enum class PlaybackSeekEvent {
    PROGRESS_BAR,
    SKIP,
    PRECISION_TIMELINE,
    FRAME_STEP
}

enum class PlaybackSeekTargetBoundary {
    BEFORE_END,
    END
}

enum class PlaybackAfterSeekIntent {
    PRESERVE_CURRENT_PLAYBACK_INTENT,
    PAUSE,
    ENDED
}

object PlaybackSeekPolicy {
    fun intent(
        event: PlaybackSeekEvent,
        lifecycle: PlaybackProductLifecycle,
        targetBoundary: PlaybackSeekTargetBoundary
    ): PlaybackAfterSeekIntent {
        if (targetBoundary != PlaybackSeekTargetBoundary.BEFORE_END) {
            return PlaybackAfterSeekIntent.ENDED
        }
        return when (event) {
            PlaybackSeekEvent.PRECISION_TIMELINE,
            PlaybackSeekEvent.FRAME_STEP -> PlaybackAfterSeekIntent.PAUSE
            PlaybackSeekEvent.PROGRESS_BAR,
            PlaybackSeekEvent.SKIP -> when (lifecycle) {
                PlaybackProductLifecycle.PLAYING,
                PlaybackProductLifecycle.PAUSED,
                PlaybackProductLifecycle.READY -> PlaybackAfterSeekIntent.PRESERVE_CURRENT_PLAYBACK_INTENT
                PlaybackProductLifecycle.ENDED,
                PlaybackProductLifecycle.IDLE,
                PlaybackProductLifecycle.LOADING,
                PlaybackProductLifecycle.FAILED -> PlaybackAfterSeekIntent.PAUSE
            }
        }
    }
}

enum class PlaybackPrimaryTransportAction {
    PLAY,
    PAUSE,
    REPLAY,
    PLAY_NEXT
}

data class PlaybackTransportAvailability(
    val lifecycle: PlaybackProductLifecycle,
    val endedAffordance: PlaybackEndedAffordance = PlaybackEndedAffordance.Replay,
    val dataIsReady: Boolean = true
) {
    val isWaitingForData: Boolean = lifecycle == PlaybackProductLifecycle.LOADING || !dataIsReady
    val primaryAction: PlaybackPrimaryTransportAction
    val primaryActionEnabled: Boolean
    val canSkipForward: Boolean
    val canStepForward: Boolean

    init {
        val enabled: Boolean
        when (lifecycle) {
            PlaybackProductLifecycle.PLAYING -> {
                primaryAction = PlaybackPrimaryTransportAction.PAUSE
                enabled = true
                canSkipForward = true
                canStepForward = true
            }
            PlaybackProductLifecycle.ENDED -> {
                when (endedAffordance) {
                    PlaybackEndedAffordance.Replay -> {
                        primaryAction = PlaybackPrimaryTransportAction.REPLAY
                        enabled = true
                    }
                    is PlaybackEndedAffordance.PlayNext -> {
                        primaryAction = PlaybackPrimaryTransportAction.PLAY_NEXT
                        enabled = endedAffordance.available
                    }
                }
                canSkipForward = false
                canStepForward = false
            }
            PlaybackProductLifecycle.IDLE,
            PlaybackProductLifecycle.LOADING,
            PlaybackProductLifecycle.READY,
            PlaybackProductLifecycle.PAUSED,
            PlaybackProductLifecycle.FAILED -> {
                primaryAction = PlaybackPrimaryTransportAction.PLAY
                enabled = true
                canSkipForward = true
                canStepForward = true
            }
        }
        primaryActionEnabled = enabled && !isWaitingForData
    }
}

@Serializable
enum class SourceVideoContentKind(val displayName: String) {
    RECTILINEAR("Flat"),
    SPATIAL_VIDEO("Spatial Video"),
    HALF_EQUIRECTANGULAR("180°"),
    EQUIRECTANGULAR("360°"),
    PARAMETRIC_IMMERSIVE("Wide FOV"),
    APPLE_IMMERSIVE_VIDEO("Apple Immersive Video");

    val isPanoramic: Boolean
        get() = when (this) {
            HALF_EQUIRECTANGULAR, EQUIRECTANGULAR, PARAMETRIC_IMMERSIVE, APPLE_IMMERSIVE_VIDEO -> true
            RECTILINEAR, SPATIAL_VIDEO -> false
        }
}

@Serializable
enum class PlaybackHdrType(val label: String) {
    SDR("SDR"),
    HDR10("HDR10"),
    HDR10_PLUS("HDR10+"),
    DOLBY_VISION("Dolby Vision"),
    HLG("HLG")
}

@Serializable
data class DolbyVisionInfo(
    val profile: Int,
    val crossCompatibilityId: Int,
    val fallbackTo: PlaybackHdrType? = null
) {
    val offersUserSelectableFallback: Boolean
        get() = crossCompatibilityId != 0 && fallbackTo == null

    val label: String
        get() {
            val base = if (crossCompatibilityId > 0) {
                "Dolby Vision Profile $profile.$crossCompatibilityId"
            } else {
                "Dolby Vision Profile $profile"
            }
            return fallbackTo?.let { "$base Fallback to ${it.label}" } ?: base
        }
}

@Serializable
enum class PlaybackProjectionType {
    FLAT,
    EQUIRECTANGULAR_360,
    EQUIRECTANGULAR_180,
    CUSTOM_ANGLE;

    val isPanoramic: Boolean get() = this != FLAT
}

@Serializable
enum class PlaybackStereoLayout {
    MONO,
    MULTIVIEW,
    SIDE_BY_SIDE,
    TOP_BOTTOM;

    fun outputDimensions(inputWidth: Int, inputHeight: Int): Pair<Int, Int> = when (this) {
        MONO, MULTIVIEW -> inputWidth to inputHeight
        SIDE_BY_SIDE -> (inputWidth / 2) to inputHeight
        TOP_BOTTOM -> inputWidth to (inputHeight / 2)
    }

    fun outputDisplayDimensions(
        inputWidth: Int,
        inputHeight: Int,
        pixelAspectRatio: PixelAspectRatio = PixelAspectRatio.SQUARE
    ): DisplayDimensions {
        val (w, h) = outputDimensions(inputWidth, inputHeight)
        return DisplayDimensions(
            width = w.toDouble() * pixelAspectRatio.horizontalSpacing.toDouble() / pixelAspectRatio.verticalSpacing.toDouble(),
            height = h.toDouble()
        )
    }

    companion object {
        val userSelectableCases: List<PlaybackStereoLayout> = listOf(MONO, SIDE_BY_SIDE, TOP_BOTTOM)
    }
}

@Serializable
data class PixelAspectRatio(
    val horizontalSpacing: Int,
    val verticalSpacing: Int
) {
    companion object {
        val SQUARE: PixelAspectRatio = PixelAspectRatio(1, 1)

        fun create(horizontalSpacing: Int, verticalSpacing: Int): PixelAspectRatio =
            if (horizontalSpacing > 0 && verticalSpacing > 0) {
                PixelAspectRatio(horizontalSpacing, verticalSpacing)
            } else {
                SQUARE
            }
    }
}

data class DisplayDimensions(
    val width: Double,
    val height: Double
)

@Serializable
data class VideoResolution(
    val width: Int,
    val height: Int
)

@Serializable
data class PlaybackMediaProfile(
    val projectionType: PlaybackProjectionType,
    val stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO,
    val hdrType: PlaybackHdrType,
    val dolbyVision: DolbyVisionInfo? = null,
    val resolution: VideoResolution,
    val sampleAspectRatio: PixelAspectRatio? = null,
    val frameRate: Double = 0.0,
    val videoCodec: String? = null,
    val durationSeconds: Double? = null,
    val hasCoverArt: Boolean = false
) {
    val pixelAspectRatio: PixelAspectRatio
        get() = sampleAspectRatio ?: PixelAspectRatio.SQUARE

    fun displayDimensions(forStereoLayout: PlaybackStereoLayout): DisplayDimensions =
        forStereoLayout.outputDisplayDimensions(
            inputWidth = resolution.width,
            inputHeight = resolution.height,
            pixelAspectRatio = pixelAspectRatio
        )

    companion object {
        fun create(
            projectionType: PlaybackProjectionType,
            stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO,
            hdrType: PlaybackHdrType,
            dolbyVision: DolbyVisionInfo? = null,
            resolution: VideoResolution,
            pixelAspectRatio: PixelAspectRatio = PixelAspectRatio.SQUARE,
            frameRate: Double = 0.0,
            videoCodec: String? = null,
            durationSeconds: Double? = null,
            hasCoverArt: Boolean = false
        ): PlaybackMediaProfile = PlaybackMediaProfile(
            projectionType = projectionType,
            stereoLayout = stereoLayout,
            hdrType = hdrType,
            dolbyVision = dolbyVision,
            resolution = resolution,
            sampleAspectRatio = if (pixelAspectRatio == PixelAspectRatio.SQUARE) null else pixelAspectRatio,
            frameRate = max(0.0, frameRate),
            videoCodec = videoCodec,
            durationSeconds = durationSeconds,
            hasCoverArt = hasCoverArt
        )
    }
}

@Serializable
enum class MediaFormatProvenance {
    SOURCE,
    USER_OVERRIDE
}

object PanoramaHorizontalCoverage {
    val range: IntRange = 180..360
    const val STEP: Int = 10
    const val DEFAULT_CUSTOM_ANGLE: Int = 200
    val selectableAngles: List<Int> = (range.first..range.last step STEP).toList()

    fun normalized(degrees: Int): Int {
        val clamped = degrees.coerceIn(range.first, range.last)
        val offset = clamped - range.first
        return range.first + (offset.toDouble() / STEP.toDouble()).roundToInt() * STEP
    }
}

@Serializable
data class MediaFormat(
    val projection: PlaybackProjectionType = PlaybackProjectionType.FLAT,
    val horizontalFieldOfViewDegrees: Int? = null,
    val stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO,
    val usesDolbyVisionFallback: Boolean = false
) {
    companion object {
        val STANDARD: MediaFormat = MediaFormat(
            projection = PlaybackProjectionType.FLAT,
            horizontalFieldOfViewDegrees = null,
            stereoLayout = PlaybackStereoLayout.MONO,
            usesDolbyVisionFallback = false
        )

        fun normalized(
            projection: PlaybackProjectionType,
            horizontalFieldOfViewDegrees: Int? = null,
            stereoLayout: PlaybackStereoLayout = PlaybackStereoLayout.MONO,
            usesDolbyVisionFallback: Boolean = false
        ): MediaFormat {
            val fov = when (projection) {
                PlaybackProjectionType.FLAT -> null
                PlaybackProjectionType.EQUIRECTANGULAR_180 -> 180
                PlaybackProjectionType.EQUIRECTANGULAR_360 -> 360
                PlaybackProjectionType.CUSTOM_ANGLE -> PanoramaHorizontalCoverage.normalized(
                    horizontalFieldOfViewDegrees ?: PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
                )
            }
            val effectiveStereo = when (stereoLayout) {
                PlaybackStereoLayout.MONO, PlaybackStereoLayout.MULTIVIEW -> PlaybackStereoLayout.MONO
                PlaybackStereoLayout.SIDE_BY_SIDE -> PlaybackStereoLayout.SIDE_BY_SIDE
                PlaybackStereoLayout.TOP_BOTTOM -> PlaybackStereoLayout.TOP_BOTTOM
            }
            return MediaFormat(
                projection = projection,
                horizontalFieldOfViewDegrees = fov,
                stereoLayout = effectiveStereo,
                usesDolbyVisionFallback = usesDolbyVisionFallback
            )
        }
    }
}

object MediaFormatPolicy {
    fun normalized(format: MediaFormat): MediaFormat = MediaFormat.normalized(
        projection = format.projection,
        horizontalFieldOfViewDegrees = format.horizontalFieldOfViewDegrees,
        stereoLayout = format.stereoLayout,
        usesDolbyVisionFallback = format.usesDolbyVisionFallback
    )
}

data class SourceMediaFormatFact(
    val contentKind: SourceVideoContentKind,
    val projection: PlaybackProjectionType,
    val horizontalFieldOfViewDegrees: Int? = null,
    val stereoLayout: PlaybackStereoLayout
)

data class EffectiveMediaFormatInterpretation(
    val source: SourceMediaFormatFact,
    val provenance: MediaFormatProvenance,
    val projection: PlaybackProjectionType,
    val horizontalFieldOfViewDegrees: Int?,
    val stereoLayout: PlaybackStereoLayout,
    val usesDolbyVisionFallback: Boolean = false
) {
    val isPanoramic: Boolean
        get() = if (provenance == MediaFormatProvenance.SOURCE) {
            source.contentKind.isPanoramic
        } else {
            projection.isPanoramic
        }

    val requestsSpatialVideoMode: Boolean
        get() = provenance == MediaFormatProvenance.SOURCE && source.contentKind == SourceVideoContentKind.SPATIAL_VIDEO
}

object MediaFormatInterpretationResolver {
    fun resolve(
        source: SourceMediaFormatFact,
        override: MediaFormat?
    ): EffectiveMediaFormatInterpretation {
        if (override == null) {
            return EffectiveMediaFormatInterpretation(
                source = source,
                provenance = MediaFormatProvenance.SOURCE,
                projection = source.projection,
                horizontalFieldOfViewDegrees = source.horizontalFieldOfViewDegrees,
                stereoLayout = source.stereoLayout,
                usesDolbyVisionFallback = false
            )
        }
        val normalized = MediaFormatPolicy.normalized(override)
        return EffectiveMediaFormatInterpretation(
            source = source,
            provenance = MediaFormatProvenance.USER_OVERRIDE,
            projection = normalized.projection,
            horizontalFieldOfViewDegrees = normalized.horizontalFieldOfViewDegrees,
            stereoLayout = normalized.stereoLayout,
            usesDolbyVisionFallback = normalized.usesDolbyVisionFallback
        )
    }
}

object MediaFormatInterpreter {
    data class SourceSignaling(
        val providerProjectionKind: String? = null,
        val sampleProjectionKind: String? = null,
        val providerViewPackingKind: String? = null,
        val sampleViewPackingKind: String? = null,
        val isMVHEVC: Boolean = false
    )

    fun sourceFormat(signaling: SourceSignaling): SourceMediaFormatFact {
        val contentKind = recognizedContentKind(signaling.providerProjectionKind)
            ?: recognizedContentKind(signaling.sampleProjectionKind)
            ?: if (signaling.isMVHEVC) SourceVideoContentKind.SPATIAL_VIDEO else SourceVideoContentKind.RECTILINEAR
        val stereo = if (signaling.isMVHEVC) {
            PlaybackStereoLayout.MULTIVIEW
        } else {
            stereoLayout(signaling.providerViewPackingKind.orEmpty())
                ?: stereoLayout(signaling.sampleViewPackingKind.orEmpty())
                ?: PlaybackStereoLayout.MONO
        }
        val projection = projectionFor(contentKind)
        val fov = when (projection) {
            PlaybackProjectionType.FLAT -> null
            PlaybackProjectionType.EQUIRECTANGULAR_180 -> 180
            PlaybackProjectionType.EQUIRECTANGULAR_360 -> 360
            PlaybackProjectionType.CUSTOM_ANGLE -> PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
        }
        return SourceMediaFormatFact(
            contentKind = contentKind,
            projection = projection,
            horizontalFieldOfViewDegrees = fov,
            stereoLayout = stereo
        )
    }

    fun projection(from: String): PlaybackProjectionType? {
        val n = normalize(from)
        return when {
            n.contains("halfequirectangular") -> PlaybackProjectionType.EQUIRECTANGULAR_180
            n.contains("equirectangular") -> PlaybackProjectionType.EQUIRECTANGULAR_360
            n.contains("fisheye") || n.contains("parametricimmersive") || n.contains("appleimmersivevideo") ->
                PlaybackProjectionType.FLAT
            n.contains("rectilinear") -> PlaybackProjectionType.FLAT
            else -> null
        }
    }

    fun stereoLayout(from: String, isMVHEVC: Boolean = false): PlaybackStereoLayout? {
        if (isMVHEVC) return PlaybackStereoLayout.MULTIVIEW
        val n = normalize(from)
        return when {
            n.contains("sidebyside") || n.contains("leftright") -> PlaybackStereoLayout.SIDE_BY_SIDE
            n.contains("overunder") || n.contains("topbottom") -> PlaybackStereoLayout.TOP_BOTTOM
            else -> null
        }
    }

    fun effectiveHorizontalFieldOfViewDegrees(
        projection: PlaybackProjectionType,
        explicitDegrees: Int?
    ): Int = when (projection) {
        PlaybackProjectionType.FLAT -> PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
        PlaybackProjectionType.EQUIRECTANGULAR_180 -> 180
        PlaybackProjectionType.EQUIRECTANGULAR_360 -> 360
        PlaybackProjectionType.CUSTOM_ANGLE -> PanoramaHorizontalCoverage.normalized(
            explicitDegrees ?: PanoramaHorizontalCoverage.DEFAULT_CUSTOM_ANGLE
        )
    }

    private fun recognizedContentKind(value: String?): SourceVideoContentKind? {
        val n = normalize(value.orEmpty())
        return when {
            n.contains("appleimmersivevideo") -> SourceVideoContentKind.APPLE_IMMERSIVE_VIDEO
            n.contains("parametricimmersive") || n.contains("fisheye") -> SourceVideoContentKind.PARAMETRIC_IMMERSIVE
            n.contains("halfequirectangular") -> SourceVideoContentKind.HALF_EQUIRECTANGULAR
            n.contains("equirectangular") -> SourceVideoContentKind.EQUIRECTANGULAR
            n.contains("rectilinear") -> SourceVideoContentKind.RECTILINEAR
            else -> null
        }
    }

    private fun projectionFor(kind: SourceVideoContentKind): PlaybackProjectionType = when (kind) {
        SourceVideoContentKind.HALF_EQUIRECTANGULAR -> PlaybackProjectionType.EQUIRECTANGULAR_180
        SourceVideoContentKind.EQUIRECTANGULAR -> PlaybackProjectionType.EQUIRECTANGULAR_360
        SourceVideoContentKind.RECTILINEAR,
        SourceVideoContentKind.SPATIAL_VIDEO,
        SourceVideoContentKind.PARAMETRIC_IMMERSIVE,
        SourceVideoContentKind.APPLE_IMMERSIVE_VIDEO -> PlaybackProjectionType.FLAT
    }

    private fun normalize(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }
}

data class UnmetCapability(
    val id: String,
    val requested: String,
    val delivered: String,
    val reason: String,
    val preventsPlayback: Boolean
) {
    val summary: String
        get() = if (preventsPlayback) reason else "$requested. $delivered."

    companion object {
        private val codecsWithoutDeviceDecoder = listOf("prores", "prores_raw")

        fun all(facts: PlaybackCapabilityFacts): List<UnmetCapability> {
            val found = mutableListOf<UnmetCapability>()
            val codec = facts.codecName.lowercase()
            if (codecsWithoutDeviceDecoder.any { codec.contains(it) } && facts.rendererFailedToDecode) {
                found.add(
                    UnmetCapability(
                        id = "codec.noDeviceDecoder",
                        requested = "ProRes video",
                        delivered = "No picture",
                        reason = "This device has no ProRes decoder, so this file cannot play.",
                        preventsPlayback = true
                    )
                )
            }
            if (facts.sourceIsMultiview && !facts.deliveredIsMultiview) {
                found.add(
                    UnmetCapability(
                        id = "video.multiviewFlattened",
                        requested = "Two views",
                        delivered = "Showing one view",
                        reason = "The second view could not be read from this file.",
                        preventsPlayback = false
                    )
                )
            }
            if (facts.audioRetired) {
                found.add(
                    UnmetCapability(
                        id = "audio.retired",
                        requested = "Sound",
                        delivered = "Playing silently",
                        reason = facts.audioRetirementReason
                            ?: "This device cannot decode the audio track in this file.",
                        preventsPlayback = false
                    )
                )
            }
            return found
        }
    }
}

data class PlaybackCapabilityFacts(
    val codecName: String = "unknown",
    val sourceIsMultiview: Boolean = false,
    val deliveredIsMultiview: Boolean = false,
    val audioRetired: Boolean = false,
    val audioRetirementReason: String? = null,
    val rendererFailedToDecode: Boolean = false
)

enum class PlaybackIssueMessageStrategy {
    FIXED_PRODUCT_COPY,
    UNSUPPORTED_VIDEO_CODEC_FACT,
    BLOCKING_CAPABILITY_FACT
}

enum class PlaybackIssueAction(val title: String) {
    RETRY("Retry"),
    CLOSE("Close"),
    CONFIRM("OK")
}

enum class PlaybackIssuePresentationLocation {
    MAIN_WINDOW,
    PLAYER_DECK,
    IMMERSIVE_SPACE,
    MEDIA_LIBRARY
}

data class PlaybackIssuePolicy(
    val title: String,
    val messageStrategy: PlaybackIssueMessageStrategy,
    val allowedActions: List<PlaybackIssueAction>,
    val presentationLocations: List<PlaybackIssuePresentationLocation>,
    val interruptsPlayback: Boolean
)

enum class PlaybackIssueCategory(val rawValue: String) {
    MEDIA_OPENING_FAILED("mediaOpeningFailed"),
    MEDIA_REQUEST_FAILED("mediaRequestFailed"),
    UNSUPPORTED_VIDEO_CODEC("unsupportedVideoCodec"),
    SOURCE_ACCESS_UNAVAILABLE("sourceAccessUnavailable"),
    PLAYBACK_FAILED("playbackFailed"),
    SERVER_CERTIFICATE_CHANGED("server-certificate-changed"),
    CONNECTION_INTERRUPTED("connection-interrupted"),
    CONNECTION_FAILED("connection-failed"),
    SOURCE_FILE_MISSING("source-file-missing"),
    SOURCE_ACCESS_DENIED("source-access-denied"),
    MEDIA_DATA_CORRUPT("media-data-corrupt"),
    RENDERER_REQUIRES_FLUSH("renderer-requires-flush"),
    MEDIA_SERVICES_RESET("media-services-reset"),
    RENDERER_FAILED("renderer-failed"),
    PLAYBACK_CONTROL_FAILED("playbackControlFailed"),
    MEDIA_FORMAT_CHANGE_FAILED("mediaFormatChangeFailed"),
    AUDIO_TRACK_SELECTION_FAILED("audioTrackSelectionFailed"),
    SUBTITLE_TRACK_SELECTION_FAILED("subtitleTrackSelectionFailed"),
    PRESENTATION_TRANSITION_FAILED("presentationTransitionFailed"),
    PRESENTATION_CONVERSION_FAILED("presentationConversionFailed"),
    SURFACE_ATTACHMENT_FAILED("surfaceAttachmentFailed"),
    ENVIRONMENT_LOADING_FAILED("environmentLoadingFailed"),
    CAPABILITY_UNAVAILABLE("capabilityUnavailable");

    val policy: PlaybackIssuePolicy
        get() = when (this) {
            MEDIA_OPENING_FAILED -> PlaybackIssuePolicy(
                title = "Failed to Load",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            MEDIA_REQUEST_FAILED -> PlaybackIssuePolicy(
                title = "Unable to Play",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.MEDIA_LIBRARY),
                interruptsPlayback = true
            )
            CONNECTION_FAILED -> PlaybackIssuePolicy(
                title = "Connection Failed",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(
                    PlaybackIssuePresentationLocation.MAIN_WINDOW,
                    PlaybackIssuePresentationLocation.MEDIA_LIBRARY,
                    PlaybackIssuePresentationLocation.IMMERSIVE_SPACE
                ),
                interruptsPlayback = true
            )
            UNSUPPORTED_VIDEO_CODEC -> PlaybackIssuePolicy(
                title = "Unable to Play",
                messageStrategy = PlaybackIssueMessageStrategy.UNSUPPORTED_VIDEO_CODEC_FACT,
                allowedActions = listOf(PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW),
                interruptsPlayback = true
            )
            SOURCE_ACCESS_UNAVAILABLE -> PlaybackIssuePolicy(
                title = "Playback Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            SERVER_CERTIFICATE_CHANGED -> PlaybackIssuePolicy(
                title = "Server Certificate Changed",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            PLAYBACK_FAILED,
            CONNECTION_INTERRUPTED,
            SOURCE_FILE_MISSING,
            SOURCE_ACCESS_DENIED,
            MEDIA_DATA_CORRUPT,
            RENDERER_REQUIRES_FLUSH,
            MEDIA_SERVICES_RESET,
            RENDERER_FAILED -> PlaybackIssuePolicy(
                title = "Playback Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            PLAYBACK_CONTROL_FAILED -> PlaybackIssuePolicy(
                title = "Playback Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = false
            )
            MEDIA_FORMAT_CHANGE_FAILED -> PlaybackIssuePolicy(
                title = "Unable to Change Format",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.PLAYER_DECK),
                interruptsPlayback = false
            )
            AUDIO_TRACK_SELECTION_FAILED -> PlaybackIssuePolicy(
                title = "Audio Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.PLAYER_DECK),
                interruptsPlayback = false
            )
            SUBTITLE_TRACK_SELECTION_FAILED -> PlaybackIssuePolicy(
                title = "Subtitle Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.PLAYER_DECK),
                interruptsPlayback = false
            )
            PRESENTATION_TRANSITION_FAILED -> PlaybackIssuePolicy(
                title = "Unable to Change Display",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.PLAYER_DECK),
                interruptsPlayback = false
            )
            PRESENTATION_CONVERSION_FAILED -> PlaybackIssuePolicy(
                title = "Conversion Failed",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MEDIA_LIBRARY),
                interruptsPlayback = true
            )
            SURFACE_ATTACHMENT_FAILED -> PlaybackIssuePolicy(
                title = "Playback Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.MAIN_WINDOW, PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            ENVIRONMENT_LOADING_FAILED -> PlaybackIssuePolicy(
                title = "Playback Error",
                messageStrategy = PlaybackIssueMessageStrategy.FIXED_PRODUCT_COPY,
                allowedActions = listOf(PlaybackIssueAction.RETRY, PlaybackIssueAction.CLOSE),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.IMMERSIVE_SPACE),
                interruptsPlayback = true
            )
            CAPABILITY_UNAVAILABLE -> PlaybackIssuePolicy(
                title = "Unable to Play",
                messageStrategy = PlaybackIssueMessageStrategy.BLOCKING_CAPABILITY_FACT,
                allowedActions = listOf(PlaybackIssueAction.CONFIRM),
                presentationLocations = listOf(PlaybackIssuePresentationLocation.PLAYER_DECK),
                interruptsPlayback = true
            )
        }
}

enum class PlaybackUnsupportedVideoCodec(val productName: String?) {
    VC1("VC-1 video"),
    MPEG2_VIDEO("MPEG-2 video"),
    MPEG4_PART2("MPEG-4 Part 2 video"),
    OTHER(null);

    companion object {
        fun fromCodecName(codecName: String): PlaybackUnsupportedVideoCodec =
            when (codecName.lowercase().filter { it.isLetterOrDigit() }) {
                "vc", "vc1" -> VC1
                "mpegvideo", "mpeg2video" -> MPEG2_VIDEO
                "mpeg4", "mpeg4video" -> MPEG4_PART2
                else -> OTHER
            }
    }
}

enum class PlaybackBlockingCapability {
    VIDEO_DECODER_UNAVAILABLE
}

data class PlaybackActiveFailure(
    val cause: Cause,
    val causalPosition: PlaybackPosition,
    val runtimeGeneration: Long,
    val requestId: String,
    val mediaSessionId: String
) {
    enum class Cause(val rawValue: String) {
        CONNECTION_INTERRUPTED("connection-interrupted"),
        SOURCE_FILE_MISSING("source-file-missing"),
        SOURCE_ACCESS_DENIED("source-access-denied"),
        MEDIA_DATA_CORRUPT("media-data-corrupt"),
        RENDERER_REQUIRES_FLUSH("renderer-requires-flush"),
        MEDIA_SERVICES_RESET("media-services-reset"),
        RENDERER_FAILED("renderer-failed")
    }
}

sealed interface PlaybackDomainIssue {
    val category: PlaybackIssueCategory
    val title: String get() = category.policy.title
    val message: String
    val messageStrategy: PlaybackIssueMessageStrategy get() = category.policy.messageStrategy
    val allowedActions: List<PlaybackIssueAction> get() = category.policy.allowedActions
    val presentationLocations: List<PlaybackIssuePresentationLocation> get() = category.policy.presentationLocations
    val interruptsPlayback: Boolean get() = category.policy.interruptsPlayback
    val activePlaybackFailure: PlaybackActiveFailure? get() = null

    fun canPresent(location: PlaybackIssuePresentationLocation): Boolean =
        presentationLocations.contains(location)

    data object MediaOpeningFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.MEDIA_OPENING_FAILED
        override val message = "Unable to open this file."
    }

    data object MediaRequestFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.MEDIA_REQUEST_FAILED
        override val message = "This item could not be prepared for playback."
    }

    data object ConnectionFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.CONNECTION_FAILED
        override val message = "Could not connect to the media source. Check the network and try again."
    }

    data class UnsupportedVideoCodec(val codec: PlaybackUnsupportedVideoCodec) : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.UNSUPPORTED_VIDEO_CODEC
        override val message = codec.productName?.let {
            "This video uses $it, which Enchron does not support."
        } ?: "This video uses a codec that Enchron does not support."
    }

    data object SourceAccessUnavailable : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.SOURCE_ACCESS_UNAVAILABLE
        override val message = "The original media source is no longer available. Choose it again to restore access."
    }

    data object PlaybackFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.PLAYBACK_FAILED
        override val message = "Playback could not continue."
    }

    data object ServerCertificateChanged : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.SERVER_CERTIFICATE_CHANGED
        override val message = "The server certificate changed. Close playback before reconnecting."
    }

    data class ActivePlaybackFailure(val failure: PlaybackActiveFailure) : PlaybackDomainIssue {
        override val category: PlaybackIssueCategory
            get() = when (failure.cause) {
                PlaybackActiveFailure.Cause.CONNECTION_INTERRUPTED -> PlaybackIssueCategory.CONNECTION_INTERRUPTED
                PlaybackActiveFailure.Cause.SOURCE_FILE_MISSING -> PlaybackIssueCategory.SOURCE_FILE_MISSING
                PlaybackActiveFailure.Cause.SOURCE_ACCESS_DENIED -> PlaybackIssueCategory.SOURCE_ACCESS_DENIED
                PlaybackActiveFailure.Cause.MEDIA_DATA_CORRUPT -> PlaybackIssueCategory.MEDIA_DATA_CORRUPT
                PlaybackActiveFailure.Cause.RENDERER_REQUIRES_FLUSH -> PlaybackIssueCategory.RENDERER_REQUIRES_FLUSH
                PlaybackActiveFailure.Cause.MEDIA_SERVICES_RESET -> PlaybackIssueCategory.MEDIA_SERVICES_RESET
                PlaybackActiveFailure.Cause.RENDERER_FAILED -> PlaybackIssueCategory.RENDERER_FAILED
            }

        override val message: String
            get() = when (failure.cause) {
                PlaybackActiveFailure.Cause.CONNECTION_INTERRUPTED -> "The connection to this media source was interrupted."
                PlaybackActiveFailure.Cause.SOURCE_FILE_MISSING -> "The source file is no longer available."
                PlaybackActiveFailure.Cause.SOURCE_ACCESS_DENIED -> "Enchron no longer has permission to read the source file."
                PlaybackActiveFailure.Cause.MEDIA_DATA_CORRUPT -> "Playback encountered unreadable media data."
                PlaybackActiveFailure.Cause.RENDERER_REQUIRES_FLUSH -> "The video decoder needs to restart before playback can continue."
                PlaybackActiveFailure.Cause.MEDIA_SERVICES_RESET -> "The system media service restarted during playback."
                PlaybackActiveFailure.Cause.RENDERER_FAILED -> "The video renderer could not continue."
            }

        override val activePlaybackFailure: PlaybackActiveFailure get() = failure
    }

    data object PlaybackControlFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.PLAYBACK_CONTROL_FAILED
        override val message = "The playback command could not be completed."
    }

    data object MediaFormatChangeFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.MEDIA_FORMAT_CHANGE_FAILED
        override val message = "The video format could not be changed."
    }

    data object AudioTrackSelectionFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.AUDIO_TRACK_SELECTION_FAILED
        override val message = "The audio track could not be changed."
    }

    data object SubtitleTrackSelectionFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.SUBTITLE_TRACK_SELECTION_FAILED
        override val message = "The subtitle track could not be changed."
    }

    data object PresentationTransitionFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.PRESENTATION_TRANSITION_FAILED
        override val message = "The playback display could not be changed."
    }

    data object PresentationConversionFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.PRESENTATION_CONVERSION_FAILED
        override val message = "The playback display could not be changed. Enchron returned to the Media Library."
    }

    data object SurfaceAttachmentFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.SURFACE_ATTACHMENT_FAILED
        override val message = "The video surface could not be attached."
    }

    data object EnvironmentLoadingFailed : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.ENVIRONMENT_LOADING_FAILED
        override val message = "The selected environment could not be loaded."
    }

    data class CapabilityUnavailable(val capability: PlaybackBlockingCapability) : PlaybackDomainIssue {
        override val category = PlaybackIssueCategory.CAPABILITY_UNAVAILABLE
        override val message = when (capability) {
            PlaybackBlockingCapability.VIDEO_DECODER_UNAVAILABLE ->
                "This device has no ProRes decoder, so this file cannot play."
        }
    }
}

enum class MediaSourceReadFailure {
    TRANSPORT_INTERRUPTED,
    RESOURCE_MISSING,
    ACCESS_DENIED,
    INVALID_DATA;

    companion object {
        fun fromHttpStatusCode(code: Int): MediaSourceReadFailure? = when (code) {
            408, 429, 500, 502, 503, 504 -> TRANSPORT_INTERRUPTED
            404, 410 -> RESOURCE_MISSING
            401, 403 -> ACCESS_DENIED
            416, 422 -> INVALID_DATA
            else -> null
        }

        fun fromPosixErrno(errno: Int): MediaSourceReadFailure? = when (errno) {
            54, 57, 60, 61, 64, 65, 104, 110, 111, 113 -> TRANSPORT_INTERRUPTED
            2 -> RESOURCE_MISSING
            1, 13 -> ACCESS_DENIED
            74, 84, 94 -> INVALID_DATA
            else -> null
        }

        fun fromThrowable(error: Throwable?): MediaSourceReadFailure? {
            var cursor = error
            var depth = 0
            while (cursor != null && depth < 16) {
                when (cursor) {
                    is CancellationException -> return null
                    is java.net.SocketTimeoutException,
                    is java.net.SocketException,
                    is java.net.ConnectException,
                    is java.net.UnknownHostException,
                    is java.io.EOFException -> return TRANSPORT_INTERRUPTED
                    is java.io.FileNotFoundException,
                    is java.nio.file.NoSuchFileException -> return RESOURCE_MISSING
                    is java.nio.file.AccessDeniedException,
                    is SecurityException -> return ACCESS_DENIED
                    is IllegalStateException -> {
                        val msg = cursor.message?.lowercase().orEmpty()
                        if (msg.contains("corrupt") || msg.contains("decode")) return INVALID_DATA
                    }
                }
                cursor = cursor.cause
                depth++
            }
            return null
        }
    }
}

sealed interface PlaybackCoreActiveFailureContext {
    data class SourceRead(val cause: PlaybackActiveFailure.Cause? = null) : PlaybackCoreActiveFailureContext
    data class Decoder(val cause: PlaybackActiveFailure.Cause) : PlaybackCoreActiveFailureContext
}

object PlaybackActiveFailureMapper {
    fun activeFailureCause(
        sourceFailure: MediaSourceReadFailure?,
        coreContext: PlaybackCoreActiveFailureContext?
    ): PlaybackActiveFailure.Cause? = when (coreContext) {
        null -> null
        is PlaybackCoreActiveFailureContext.Decoder -> coreContext.cause
        is PlaybackCoreActiveFailureContext.SourceRead -> coreContext.cause ?: when (sourceFailure) {
            MediaSourceReadFailure.TRANSPORT_INTERRUPTED -> PlaybackActiveFailure.Cause.CONNECTION_INTERRUPTED
            MediaSourceReadFailure.RESOURCE_MISSING -> PlaybackActiveFailure.Cause.SOURCE_FILE_MISSING
            MediaSourceReadFailure.ACCESS_DENIED -> PlaybackActiveFailure.Cause.SOURCE_ACCESS_DENIED
            MediaSourceReadFailure.INVALID_DATA -> PlaybackActiveFailure.Cause.MEDIA_DATA_CORRUPT
            null -> null
        }
    }
}

@Serializable
data class AudioTrackInfo(
    val id: String,
    val languageCode: String? = null,
    val displayName: String,
    val isDefault: Boolean = false,
    val codecName: String? = null,
    val channelCount: Int? = null
)

@Serializable
data class SubtitleTrackInfo(
    val id: String,
    val languageCode: String? = null,
    val displayName: String,
    val isDefault: Boolean = false,
    val codecName: String? = null,
    val isExternal: Boolean = false
)

@Serializable
data class AudioTrackDescriptor(
    val languageCode: String? = null,
    val displayName: String? = null,
    val codecName: String? = null,
    val channelCount: Int? = null
)

@Serializable
sealed interface SubtitleTrackDescriptor {
    @Serializable
    data object Off : SubtitleTrackDescriptor

    @Serializable
    data class Embedded(val languageCode: String?, val displayName: String?) : SubtitleTrackDescriptor

    @Serializable
    data class External(val languageCode: String?, val displayName: String?) : SubtitleTrackDescriptor
}

@Serializable
data class PersistedTrackPreference(
    val audio: AudioTrackDescriptor? = null,
    val subtitle: SubtitleTrackDescriptor? = null
)

object TrackPreferenceDescriptor {
    fun audio(track: AudioTrackInfo): AudioTrackDescriptor = AudioTrackDescriptor(
        languageCode = track.languageCode,
        displayName = track.displayName,
        codecName = track.codecName,
        channelCount = track.channelCount
    )

    fun subtitle(track: SubtitleTrackInfo?): SubtitleTrackDescriptor {
        if (track == null) return SubtitleTrackDescriptor.Off
        return if (track.isExternal) {
            SubtitleTrackDescriptor.External(track.languageCode, track.displayName)
        } else {
            SubtitleTrackDescriptor.Embedded(track.languageCode, track.displayName)
        }
    }
}

@Serializable
sealed interface SubtitleTrackSelectionPreference {
    @Serializable
    data object Off : SubtitleTrackSelectionPreference

    @Serializable
    data class Track(val id: String) : SubtitleTrackSelectionPreference

    @Serializable
    data class ExternalSource(val id: String) : SubtitleTrackSelectionPreference
}

@Serializable
data class TrackSelectionPreference(
    val audioTrackId: String? = null,
    val subtitleTrack: SubtitleTrackSelectionPreference? = null
)

class SubtitleSelectionIntent(
    preference: SubtitleTrackSelectionPreference? = null
) {
    var preference: SubtitleTrackSelectionPreference? = preference
        private set
    var revision: Long = 0L
        private set

    fun restore(preference: SubtitleTrackSelectionPreference?) {
        if (revision != 0L) return
        this.preference = preference
    }

    fun select(preference: SubtitleTrackSelectionPreference) {
        revision += 1L
        this.preference = preference
    }

    fun trackId(inTracks: List<SubtitleTrackInfo>): String? = inTracks.firstOrNull { track ->
        when (val p = preference) {
            is SubtitleTrackSelectionPreference.Track -> track.id == p.id
            is SubtitleTrackSelectionPreference.ExternalSource -> track.id.startsWith("external.subtitle.${p.id}.")
            SubtitleTrackSelectionPreference.Off, null -> false
        }
    }?.id
}

object TrackPreferenceResolver {
    fun audioTrackId(descriptor: AudioTrackDescriptor, tracks: List<AudioTrackInfo>): String? {
        if (tracks.isEmpty()) return null
        val language = normalizedLanguage(descriptor.languageCode)
        val name = normalizedName(descriptor.displayName)
        if (language == null && name == null) return null
        val candidates = if (language != null) {
            val langMatches = tracks.filter { normalizedLanguage(it.languageCode) == language }
            if (langMatches.isNotEmpty()) {
                langMatches
            } else if (name != null) {
                tracks.filter { normalizedName(it.displayName) == name }
            } else {
                emptyList()
            }
        } else {
            tracks.filter { normalizedName(it.displayName) == name }
        }
        if (candidates.isEmpty()) return null
        val codec = normalizedName(descriptor.codecName)
        val channels = descriptor.channelCount
        return candidates.mapIndexed { offset, track ->
            var score = 0
            if (name != null && normalizedName(track.displayName) == name) score += 8
            if (channels != null && track.channelCount == channels) score += 4
            if (codec != null && normalizedName(track.codecName) == codec) score += 2
            if (track.isDefault) score += 1
            Triple(score, -offset, track)
        }.maxWithOrNull(compareBy<Triple<Int, Int, AudioTrackInfo>> { it.first }.thenBy { it.second })?.third?.id
    }

    fun subtitleSelection(
        descriptor: SubtitleTrackDescriptor,
        tracks: List<SubtitleTrackInfo>
    ): SubtitleTrackSelectionPreference? = when (descriptor) {
        SubtitleTrackDescriptor.Off -> SubtitleTrackSelectionPreference.Off
        is SubtitleTrackDescriptor.Embedded -> {
            val track = bestSubtitle(
                tracks = tracks.filter { !it.isExternal },
                languageCode = descriptor.languageCode,
                displayName = descriptor.displayName
            )
            track?.let { SubtitleTrackSelectionPreference.Track(it.id) }
        }
        is SubtitleTrackDescriptor.External -> {
            val track = bestSubtitle(
                tracks = tracks.filter { it.isExternal },
                languageCode = descriptor.languageCode,
                displayName = descriptor.displayName
            )
            if (track == null) {
                null
            } else {
                val sourceId = externalSourceId(track.id)
                if (sourceId != null) {
                    SubtitleTrackSelectionPreference.ExternalSource(sourceId)
                } else {
                    SubtitleTrackSelectionPreference.Track(track.id)
                }
            }
        }
    }

    fun externalSourceId(trackId: String): String? {
        val prefix = "external.subtitle."
        if (!trackId.startsWith(prefix)) return null
        val remainder = trackId.removePrefix(prefix)
        val sep = remainder.lastIndexOf('.')
        if (sep == -1) return remainder.takeIf { it.isNotEmpty() }
        return remainder.substring(0, sep).takeIf { it.isNotEmpty() }
    }

    private fun bestSubtitle(
        tracks: List<SubtitleTrackInfo>,
        languageCode: String?,
        displayName: String?
    ): SubtitleTrackInfo? {
        val language = normalizedLanguage(languageCode)
        val name = normalizedName(displayName)
        if (language == null && name == null) return null
        val candidates = if (language != null) {
            val langMatches = tracks.filter { normalizedLanguage(it.languageCode) == language }
            if (langMatches.isNotEmpty()) {
                langMatches
            } else if (name != null) {
                tracks.filter { normalizedName(it.displayName) == name }
            } else {
                emptyList()
            }
        } else {
            tracks.filter { normalizedName(it.displayName) == name }
        }
        if (candidates.isEmpty()) return null
        return candidates.mapIndexed { offset, track ->
            var score = 0
            if (name != null && normalizedName(track.displayName) == name) score += 8
            if (track.isDefault) score += 1
            Triple(score, -offset, track)
        }.maxWithOrNull(compareBy<Triple<Int, Int, SubtitleTrackInfo>> { it.first }.thenBy { it.second })?.third
    }

    private fun normalizedLanguage(value: String?): String? {
        val trimmed = value?.trim()?.lowercase() ?: return null
        if (trimmed.isEmpty() || trimmed == "und" || trimmed == "unknown") return null
        return trimmed
    }

    private fun normalizedName(value: String?): String? {
        val trimmed = value?.trim()?.lowercase() ?: return null
        return trimmed.takeIf { it.isNotEmpty() }
    }
}

sealed interface TrackPreferenceScope {
    val storageKey: String

    data class MediaServer(
        val provider: String,
        val serverId: String,
        val seriesId: String
    ) : TrackPreferenceScope {
        override val storageKey: String = "server:$provider:$serverId:$seriesId"
    }

    data class FileSeries(
        val sourceKey: String,
        val directoryPath: String,
        val seriesToken: String
    ) : TrackPreferenceScope {
        override val storageKey: String = "file:$sourceKey:$directoryPath:$seriesToken"
    }

    companion object {
        private val episodePattern = Regex("""(?i)^(.*?)[.\s_-]+s\d{1,2}e\d{1,3}""")

        fun file(
            sourceKey: String,
            directoryPath: String,
            fileName: String,
            itemIdentity: String? = null
        ): TrackPreferenceScope? {
            val match = episodePattern.find(fileName)
            val token = match?.groupValues?.getOrNull(1)?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: itemIdentity?.takeIf { it.isNotBlank() } ?: return null
            return FileSeries(sourceKey, directoryPath, token)
        }
    }
}

@Serializable
enum class PersistedPlaybackMode(val rawValue: String) {
    WINDOW("window"),
    PANORAMA("panorama")
}

@Serializable
data class MediaIdentityKey(
    val kind: String,
    val canonicalId: String
) {
    val storageKey: String get() = sha256Hex("$kind:$canonicalId")

    companion object {
        fun local(resourceHex: String): MediaIdentityKey = MediaIdentityKey("local", resourceHex)
        fun remote(sourceKey: String, canonicalPath: String): MediaIdentityKey =
            MediaIdentityKey("remote", "$sourceKey|$canonicalPath")
    }
}

@Serializable
data class ContentRevisionKey(
    val kind: String,
    val fingerprint: String
) {
    val storageKey: String get() = sha256Hex("$kind:$fingerprint")

    companion object {
        fun file(resourceHex: String, sizeInBytes: Long, modifiedAtEpochSec: Long): ContentRevisionKey =
            ContentRevisionKey("file", "$resourceHex:$sizeInBytes:$modifiedAtEpochSec")

        fun remote(entityTag: String, sizeInBytes: Long): ContentRevisionKey =
            ContentRevisionKey("remote", "$entityTag:$sizeInBytes")
    }
}

@Serializable
data class VersionedMediaIdentity(
    val mediaIdentity: MediaIdentityKey,
    val contentRevision: ContentRevisionKey
)

@Serializable
data class PersistedMediaState(
    val versionedIdentity: VersionedMediaIdentity,
    val viewingStatus: ViewingStatus? = null,
    val formatPreference: MediaFormat? = null,
    val playbackModePreference: PersistedPlaybackMode? = null,
    val trackSelectionPreference: TrackSelectionPreference? = null,
    val knownDurationSeconds: Double? = null
)

@Serializable
data class ViewingStateDiagnosticEntry(
    val mediaIdentity: String,
    val contentRevision: String,
    val status: Status,
    val positionSeconds: Double,
    val durationSeconds: Double,
    val completed: Boolean
) {
    @Serializable
    enum class Status { RESUMABLE, COMPLETED }
}

@Serializable
data class MediaStateProtectedDiagnosticEntry(
    val mediaIdentity: String,
    val contentRevision: String,
    val formatPreference: MediaFormat?,
    val playbackModePreference: PersistedPlaybackMode?,
    val trackSelectionPreference: TrackSelectionPreference?
)

data class ViewingStateDiagnosticSnapshot(
    val schema: String = SCHEMA_VALUE,
    val storeIdentity: String,
    val persistedRecordCount: Int,
    val invalidRecordCount: Int,
    val viewingRecordCount: Int,
    val resumableCount: Int,
    val completedCount: Int,
    val entries: List<ViewingStateDiagnosticEntry>,
    val protectedEntries: List<MediaStateProtectedDiagnosticEntry>,
    val protectedStateDigest: String
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.viewing-state-store@1"
    }
}

class MediaStateStore(
    val storeIdentity: String = UUID.randomUUID().toString()
) {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val records = LinkedHashMap<String, PersistedMediaState>()
    private val scopedTrackPreferences = LinkedHashMap<String, PersistedTrackPreference>()

    @Synchronized
    fun loadValidated(identity: VersionedMediaIdentity): PersistedMediaState? {
        val state = records[identity.mediaIdentity.storageKey] ?: return null
        return if (state.versionedIdentity.contentRevision == identity.contentRevision) state else null
    }

    @Synchronized
    fun viewingProjection(mediaIdentity: MediaIdentityKey): ViewingStatus? =
        records[mediaIdentity.storageKey]?.viewingStatus

    @Synchronized
    fun knownDurationProjection(mediaIdentity: MediaIdentityKey): Double? =
        records[mediaIdentity.storageKey]?.knownDurationSeconds

    @Synchronized
    fun recordKnownDuration(durationSeconds: Double, identity: VersionedMediaIdentity) {
        if (!durationSeconds.isFinite() || durationSeconds <= 0.0) return
        val existing = loadOrCreate(identity)
        records[identity.mediaIdentity.storageKey] = existing.copy(knownDurationSeconds = durationSeconds)
    }

    @Synchronized
    fun applyViewingMutation(mutation: ViewingStateMutation, identity: VersionedMediaIdentity) {
        when (mutation) {
            ViewingStateMutation.Unchanged -> return
            ViewingStateMutation.Remove -> {
                val existing = loadValidated(identity) ?: return
                val updated = existing.copy(viewingStatus = null)
                storeOrPrune(updated)
            }
            is ViewingStateMutation.Save -> {
                val existing = loadOrCreate(identity)
                records[identity.mediaIdentity.storageKey] = existing.copy(
                    viewingStatus = mutation.status
                )
            }
        }
    }

    @Synchronized
    fun saveFormat(format: MediaFormat, identity: VersionedMediaIdentity) {
        val existing = loadOrCreate(identity)
        records[identity.mediaIdentity.storageKey] = existing.copy(
            formatPreference = MediaFormatPolicy.normalized(format)
        )
    }

    @Synchronized
    fun resetFormat(identity: VersionedMediaIdentity) {
        val existing = loadValidated(identity) ?: return
        storeOrPrune(existing.copy(formatPreference = null))
    }

    @Synchronized
    fun savePlaybackMode(mode: PersistedPlaybackMode, identity: VersionedMediaIdentity) {
        val existing = loadOrCreate(identity)
        records[identity.mediaIdentity.storageKey] = existing.copy(playbackModePreference = mode)
    }

    @Synchronized
    fun saveAudioTrackSelection(trackId: String?, identity: VersionedMediaIdentity) {
        val existing = loadOrCreate(identity)
        val prev = existing.trackSelectionPreference ?: TrackSelectionPreference()
        val next = prev.copy(audioTrackId = trackId)
        storeOrPrune(existing.copy(trackSelectionPreference = next.takeIf { it.audioTrackId != null || it.subtitleTrack != null }))
    }

    @Synchronized
    fun saveSubtitleTrackSelection(selection: SubtitleTrackSelectionPreference?, identity: VersionedMediaIdentity) {
        val existing = loadOrCreate(identity)
        val prev = existing.trackSelectionPreference ?: TrackSelectionPreference()
        val next = prev.copy(subtitleTrack = selection)
        storeOrPrune(existing.copy(trackSelectionPreference = next.takeIf { it.audioTrackId != null || it.subtitleTrack != null }))
    }

    @Synchronized
    fun saveScopedTrackPreference(scope: TrackPreferenceScope, update: (PersistedTrackPreference) -> PersistedTrackPreference) {
        val prev = scopedTrackPreferences[scope.storageKey] ?: PersistedTrackPreference()
        scopedTrackPreferences[scope.storageKey] = update(prev)
    }

    @Synchronized
    fun loadScopedTrackPreference(scope: TrackPreferenceScope): PersistedTrackPreference? =
        scopedTrackPreferences[scope.storageKey]

    @Synchronized
    fun clearViewingStates() {
        val keys = records.keys.toList()
        for (key in keys) {
            val state = records[key] ?: continue
            val cleared = state.copy(viewingStatus = null)
            if (hasAnyData(cleared)) {
                records[key] = cleared
            } else {
                records.remove(key)
            }
        }
    }

    @Synchronized
    fun debugSnapshot(): ViewingStateDiagnosticSnapshot {
        val viewingEntries = mutableListOf<ViewingStateDiagnosticEntry>()
        val protectedEntries = mutableListOf<MediaStateProtectedDiagnosticEntry>()
        for (state in records.values) {
            val mid = "sha256:${state.versionedIdentity.mediaIdentity.storageKey}"
            val rev = "sha256:${state.versionedIdentity.contentRevision.storageKey}"
            when (val vs = state.viewingStatus) {
                is ViewingStatus.Resumable -> viewingEntries.add(
                    ViewingStateDiagnosticEntry(
                        mediaIdentity = mid,
                        contentRevision = rev,
                        status = ViewingStateDiagnosticEntry.Status.RESUMABLE,
                        positionSeconds = vs.positionSeconds,
                        durationSeconds = vs.durationSeconds,
                        completed = false
                    )
                )
                is ViewingStatus.Completed -> viewingEntries.add(
                    ViewingStateDiagnosticEntry(
                        mediaIdentity = mid,
                        contentRevision = rev,
                        status = ViewingStateDiagnosticEntry.Status.COMPLETED,
                        positionSeconds = vs.durationSeconds,
                        durationSeconds = vs.durationSeconds,
                        completed = true
                    )
                )
                null -> Unit
            }
            if (state.formatPreference != null || state.playbackModePreference != null || state.trackSelectionPreference != null) {
                protectedEntries.add(
                    MediaStateProtectedDiagnosticEntry(
                        mediaIdentity = mid,
                        contentRevision = rev,
                        formatPreference = state.formatPreference,
                        playbackModePreference = state.playbackModePreference,
                        trackSelectionPreference = state.trackSelectionPreference
                    )
                )
            }
        }
        val sortedViewing = viewingEntries.sortedWith(compareBy({ it.mediaIdentity }, { it.contentRevision }))
        val sortedProtected = protectedEntries.sortedWith(compareBy({ it.mediaIdentity }, { it.contentRevision }))
        val digest = sha256Hex(json.encodeToString(sortedProtected))
        return ViewingStateDiagnosticSnapshot(
            storeIdentity = storeIdentity,
            persistedRecordCount = records.size,
            invalidRecordCount = 0,
            viewingRecordCount = sortedViewing.size,
            resumableCount = sortedViewing.count { !it.completed },
            completedCount = sortedViewing.count { it.completed },
            entries = sortedViewing,
            protectedEntries = sortedProtected,
            protectedStateDigest = digest
        )
    }

    private fun loadOrCreate(identity: VersionedMediaIdentity): PersistedMediaState {
        return loadValidated(identity) ?: PersistedMediaState(versionedIdentity = identity)
    }

    private fun storeOrPrune(state: PersistedMediaState) {
        val key = state.versionedIdentity.mediaIdentity.storageKey
        if (hasAnyData(state)) {
            records[key] = state
        } else {
            records.remove(key)
        }
    }

    private fun hasAnyData(state: PersistedMediaState): Boolean =
        state.viewingStatus != null ||
            state.formatPreference != null ||
            state.playbackModePreference != null ||
            state.trackSelectionPreference != null ||
            state.knownDurationSeconds != null
}

enum class ViewingStateAuthority {
    ENCHRON_PERSISTENCE,
    MEDIA_SERVER
}

enum class PlaybackProgressReason {
    TIME_UPDATE,
    PAUSE,
    UNPAUSE,
    AUDIO_TRACK_CHANGE,
    SUBTITLE_TRACK_CHANGE
}

data class PlaybackSessionReport(
    val positionSeconds: Double,
    val isPaused: Boolean,
    val selectedAudioTrackId: String?,
    val selectedSubtitleTrackId: String?
)

interface PlaybackSessionReporting {
    fun playbackStarted(report: PlaybackSessionReport)
    fun playbackProgressed(report: PlaybackSessionReport, reason: PlaybackProgressReason)
    fun playbackStopped(report: PlaybackSessionReport)
}

sealed interface PlaybackContentSelection {
    data object Default : PlaybackContentSelection
    data class BluRayPlaylist(val playlistId: Int, val discUrl: String) : PlaybackContentSelection
}

data class PlaybackLaunchMetadata(
    val fileSizeInBytes: Long? = null
)

class PlaybackLaunchRequest(
    val sourceUrl: String,
    val contentSelection: PlaybackContentSelection = PlaybackContentSelection.Default,
    val displayName: String,
    val versionedIdentity: VersionedMediaIdentity? = null,
    val trackPreferenceScope: TrackPreferenceScope? = null,
    val viewingStateAuthority: ViewingStateAuthority = ViewingStateAuthority.ENCHRON_PERSISTENCE,
    val startPositionSeconds: Double? = null,
    val initialTrackSelection: TrackSelectionPreference? = null,
    val sessionReporter: PlaybackSessionReporting? = null,
    val metadata: PlaybackLaunchMetadata? = null
) {
    val id: String = when (contentSelection) {
        PlaybackContentSelection.Default -> sourceUrl
        is PlaybackContentSelection.BluRayPlaylist -> "$sourceUrl#bluray:${contentSelection.playlistId}"
    }

    fun updating(metadata: PlaybackLaunchMetadata): PlaybackLaunchRequest = PlaybackLaunchRequest(
        sourceUrl = sourceUrl,
        contentSelection = contentSelection,
        displayName = displayName,
        versionedIdentity = versionedIdentity,
        trackPreferenceScope = trackPreferenceScope,
        viewingStateAuthority = viewingStateAuthority,
        startPositionSeconds = startPositionSeconds,
        initialTrackSelection = initialTrackSelection,
        sessionReporter = sessionReporter,
        metadata = metadata
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlaybackLaunchRequest) return false
        return id == other.id &&
            sourceUrl == other.sourceUrl &&
            contentSelection == other.contentSelection &&
            displayName == other.displayName &&
            versionedIdentity == other.versionedIdentity &&
            trackPreferenceScope == other.trackPreferenceScope &&
            viewingStateAuthority == other.viewingStateAuthority &&
            startPositionSeconds == other.startPositionSeconds &&
            initialTrackSelection == other.initialTrackSelection &&
            metadata == other.metadata
    }

    override fun hashCode(): Int {
        var r = id.hashCode()
        r = 31 * r + displayName.hashCode()
        r = 31 * r + (versionedIdentity?.hashCode() ?: 0)
        r = 31 * r + viewingStateAuthority.hashCode()
        r = 31 * r + (startPositionSeconds?.hashCode() ?: 0)
        return r
    }
}

sealed interface PlaybackRuntimeObservationEvent {
    data class Diagnostics(val position: PlaybackPosition, val actualPlaybackSeconds: Double) : PlaybackRuntimeObservationEvent
    data class Lifecycle(val lifecycle: PlaybackProductLifecycle) : PlaybackRuntimeObservationEvent
    data class ActiveFailure(val failure: PlaybackActiveFailure) : PlaybackRuntimeObservationEvent
    data class SeekCompleted(val positionSeconds: Double) : PlaybackRuntimeObservationEvent
    data object SubtitleSelectionChanged : PlaybackRuntimeObservationEvent
    data object Stopped : PlaybackRuntimeObservationEvent
}

data class PlaybackRuntimeObservation(
    val generation: Long,
    val event: PlaybackRuntimeObservationEvent
)

interface PlaybackRuntimePort {
    var productLifecycle: PlaybackProductLifecycle
    var playbackPosition: PlaybackPosition
    val currentLaunchRequest: PlaybackLaunchRequest?
    val activeSessionId: String?
    var actualPlaybackSeconds: Double
    var didEndNaturally: Boolean
    val availableAudioTracks: List<AudioTrackInfo>
    val currentAudioTrackId: String?
    val availableSubtitleTracks: List<SubtitleTrackInfo>
    val currentSubtitleTrackId: String?
    val userVisibleIssue: PlaybackDomainIssue?
    val observationGeneration: Long
    var onPlaybackObservation: ((PlaybackRuntimeObservation) -> Unit)?

    fun setUserVisibleIssue(issue: PlaybackDomainIssue?)
    fun prepareForPlayback(request: PlaybackLaunchRequest)
    suspend fun open(request: PlaybackLaunchRequest, startTimeSeconds: Double, initialFormat: MediaFormat?)
    suspend fun preparePaused(request: PlaybackLaunchRequest, startTimeSeconds: Double, initialFormat: MediaFormat?)
    suspend fun setFormat(projection: PlaybackProjectionType, horizontalFieldOfViewDegrees: Int?, stereo: PlaybackStereoLayout, usesDolbyVisionFallback: Boolean)
    suspend fun useSourceFormat()
    suspend fun selectAudioTrack(track: AudioTrackInfo)
    suspend fun selectSubtitleTrack(track: SubtitleTrackInfo?)
    fun leavePlayback(reason: PlaybackLeaveReason)
    fun stopForNextRequest()
}

class PlaybackLaunchCoordinator(
    private val playbackRuntime: PlaybackRuntimePort,
    val mediaStateStore: MediaStateStore = MediaStateStore(),
    private val preferencesProvider: () -> PlaybackPreferences = { PlaybackPreferences() },
    private val requestResolutionTimeoutMs: Long = 15_000L
) {
    data class ResumeDecision(
        val seconds: Double,
        internal val onResolve: suspend (Boolean) -> Unit
    )

    private data class ResolvedLaunch(
        val launchGeneration: Int,
        val request: PlaybackLaunchRequest,
        val resumeSeconds: Double?,
        var savedFormat: MediaFormat?,
        var playbackMode: PersistedPlaybackMode,
        var trackSelectionPreference: TrackSelectionPreference?
    )

    private data class ActiveFailureRecovery(
        val failure: PlaybackActiveFailure,
        val resolvedLaunch: ResolvedLaunch
    )

    private data class ActiveFailureRetry(
        val recovery: ActiveFailureRecovery,
        val launchGeneration: Int,
        val runtimeGeneration: Long,
        val request: PlaybackLaunchRequest,
        var launchConfigurationCompleted: Boolean
    )

    private data class ServerReportingSession(
        val generation: Int,
        val runtimeGeneration: Long,
        val reporter: PlaybackSessionReporting,
        var started: Boolean = false,
        var finished: Boolean = false,
        var lastReport: PlaybackSessionReport,
        var lastLifecycle: PlaybackProductLifecycle = PlaybackProductLifecycle.LOADING,
        var nextPeriodicThresholdSeconds: Double = 10.0,
        var launchConfigurationCompleted: Boolean = false
    )

    var nextFileProvider: (suspend () -> PlaybackLaunchRequest?)? = null
    var hasNextPlaybackItemProvider: (() -> Boolean)? = null
    var onPlaybackModeEntryStarted: ((PersistedPlaybackMode, Boolean) -> PersistedPlaybackMode)? = null
    var onPlaybackIntentStarted: (() -> Unit)? = null

    var pendingResumeDecision: ResumeDecision? = null
        private set
    var isResolvingPlaybackRequest: Boolean = false
        private set
    var resumePromptPresentationCount: Int = 0
        private set
    var automaticResumeBypassCount: Int = 0
        private set

    val endedAffordance: PlaybackEndedAffordance
        get() = PlaybackEndPolicy.affordance(
            behavior = preferencesProvider().endBehavior,
            nextAvailable = hasNextPlaybackItemProvider?.invoke() == true
        )

    private var generation: Int = 0
    private var mediaFormatRequestId: Long = 0L
    private var lastResolvedLaunch: ResolvedLaunch? = null
    private var pendingRequestResolution: (suspend () -> PlaybackLaunchRequest)? = null
    private var activeFailureRecovery: ActiveFailureRecovery? = null
    private var activeFailureRetry: ActiveFailureRetry? = null
    private var serverReporting: ServerReportingSession? = null

    init {
        playbackRuntime.onPlaybackObservation = { obs ->
            receivePlaybackObservation(obs)
        }
    }

    fun viewingState(identity: MediaIdentityKey): ViewingStatus? =
        mediaStateStore.viewingProjection(identity)

    fun knownDuration(identity: MediaIdentityKey): Double? =
        mediaStateStore.knownDurationProjection(identity)

    fun recordKnownDuration(durationSeconds: Double, identity: VersionedMediaIdentity) {
        mediaStateStore.recordKnownDuration(durationSeconds, identity)
    }

    suspend fun requestPlayback(resolving: suspend () -> PlaybackLaunchRequest) {
        pendingRequestResolution = resolving
        isResolvingPlaybackRequest = true
        try {
            val request = withTimeout(requestResolutionTimeoutMs) { resolving() }
            isResolvingPlaybackRequest = false
            beginPlayback(request)
        } catch (_: TimeoutCancellationException) {
            isResolvingPlaybackRequest = false
            playbackRuntime.setUserVisibleIssue(PlaybackDomainIssue.ConnectionFailed)
        } catch (e: CancellationException) {
            isResolvingPlaybackRequest = false
            throw e
        } catch (e: Throwable) {
            isResolvingPlaybackRequest = false
            playbackRuntime.setUserVisibleIssue(requestResolutionIssue(e))
        }
    }

    suspend fun beginPlayback(request: PlaybackLaunchRequest) {
        beginPlaybackInternal(request, automaticContinuation = false)
    }

    private suspend fun beginPlaybackInternal(request: PlaybackLaunchRequest, automaticContinuation: Boolean) {
        finishServerReportingIfNeeded()
        pendingRequestResolution = null
        activeFailureRecovery = null
        activeFailureRetry = null
        pendingResumeDecision = null
        playbackRuntime.setUserVisibleIssue(null)
        generation += 1
        val currentGen = generation

        val persisted = request.versionedIdentity?.let { mediaStateStore.loadValidated(it) }
        val savedFormat = persisted?.formatPreference
        val playbackMode = persisted?.playbackModePreference ?: PersistedPlaybackMode.WINDOW

        when (request.viewingStateAuthority) {
            ViewingStateAuthority.MEDIA_SERVER -> {
                val startSec = request.startPositionSeconds ?: 0.0
                val trackPref = resolveTracksForLaunch(request, persisted = null)
                executeLaunch(
                    ResolvedLaunch(
                        launchGeneration = currentGen,
                        request = request,
                        resumeSeconds = startSec,
                        savedFormat = savedFormat,
                        playbackMode = playbackMode,
                        trackSelectionPreference = trackPref
                    ),
                    startSeconds = startSec,
                    isColdLaunch = true
                )
            }
            ViewingStateAuthority.ENCHRON_PERSISTENCE -> {
                val resumableSeconds = (persisted?.viewingStatus as? ViewingStatus.Resumable)?.positionSeconds
                val trackPref = resolveTracksForLaunch(request, persisted = persisted)
                val resolved = ResolvedLaunch(
                    launchGeneration = currentGen,
                    request = request,
                    resumeSeconds = resumableSeconds,
                    savedFormat = savedFormat,
                    playbackMode = playbackMode,
                    trackSelectionPreference = trackPref
                )
                if (resumableSeconds != null && resumableSeconds > 0.0) {
                    if (automaticContinuation) {
                        automaticResumeBypassCount += 1
                        executeLaunch(resolved, startSeconds = resumableSeconds, isColdLaunch = true)
                    } else {
                        when (preferencesProvider().resumePolicy) {
                            ResumePolicy.ALWAYS_RESUME -> {
                                executeLaunch(resolved, startSeconds = resumableSeconds, isColdLaunch = true)
                            }
                            ResumePolicy.ALWAYS_START_FROM_BEGINNING -> {
                                executeLaunch(resolved, startSeconds = 0.0, isColdLaunch = true)
                            }
                            ResumePolicy.ASK_EVERY_TIME -> {
                                resumePromptPresentationCount += 1
                                pendingResumeDecision = ResumeDecision(resumableSeconds) { shouldResume ->
                                    executeLaunch(resolved, startSeconds = if (shouldResume) resumableSeconds else 0.0, isColdLaunch = true)
                                }
                            }
                        }
                    }
                } else {
                    executeLaunch(resolved, startSeconds = 0.0, isColdLaunch = true)
                }
            }
        }
    }

    fun decideResume(fromSeconds: Double, onDecision: (Boolean) -> Unit) {
        if (fromSeconds <= 0.0) {
            onDecision(false)
            return
        }
        when (preferencesProvider().resumePolicy) {
            ResumePolicy.ALWAYS_RESUME -> onDecision(true)
            ResumePolicy.ALWAYS_START_FROM_BEGINNING -> onDecision(false)
            ResumePolicy.ASK_EVERY_TIME -> {
                resumePromptPresentationCount += 1
                pendingResumeDecision = ResumeDecision(fromSeconds) { choice ->
                    onDecision(choice)
                }
            }
        }
    }

    suspend fun resumePendingPlayback() {
        val decision = pendingResumeDecision ?: return
        pendingResumeDecision = null
        decision.onResolve(true)
    }

    suspend fun startPendingPlaybackFromBeginning() {
        val decision = pendingResumeDecision ?: return
        pendingResumeDecision = null
        decision.onResolve(false)
    }

    fun cancelPendingResumeDecision() {
        pendingResumeDecision = null
    }

    suspend fun playEndedContinuation() {
        val next = nextFileProvider?.invoke() ?: return
        beginPlaybackInternal(next, automaticContinuation = true)
    }

    suspend fun preparePausedPlaybackForResume(resumeAt: Double, playbackMode: PersistedPlaybackMode): Boolean {
        val current = lastResolvedLaunch ?: return false
        generation += 1
        val nextGen = generation
        val updated = current.copy(launchGeneration = nextGen, playbackMode = playbackMode)
        lastResolvedLaunch = updated
        playbackRuntime.prepareForPlayback(updated.request)
        playbackRuntime.preparePaused(updated.request, resumeAt, updated.savedFormat)
        return true
    }

    private suspend fun executeLaunch(
        launch: ResolvedLaunch,
        startSeconds: Double,
        isColdLaunch: Boolean,
        isRetry: Boolean = false
    ) {
        if (launch.launchGeneration != generation) return
        lastResolvedLaunch = launch
        onPlaybackIntentStarted?.invoke()
        onPlaybackModeEntryStarted?.invoke(launch.playbackMode, isColdLaunch)
        playbackRuntime.prepareForPlayback(launch.request)
        val runtimeGen = playbackRuntime.observationGeneration
        val reporter = launch.request.sessionReporter
        if (launch.request.viewingStateAuthority == ViewingStateAuthority.MEDIA_SERVER && reporter != null) {
            serverReporting = ServerReportingSession(
                generation = launch.launchGeneration,
                runtimeGeneration = runtimeGen,
                reporter = reporter,
                lastReport = PlaybackSessionReport(
                    positionSeconds = startSeconds,
                    isPaused = false,
                    selectedAudioTrackId = playbackRuntime.currentAudioTrackId,
                    selectedSubtitleTrackId = playbackRuntime.currentSubtitleTrackId
                )
            )
        } else {
            serverReporting = null
        }

        try {
            playbackRuntime.open(launch.request, startSeconds, launch.savedFormat)
        } catch (_: CancellationException) {
            return
        } catch (_: Throwable) {
            if (!isRetry) {
                playbackRuntime.setUserVisibleIssue(PlaybackDomainIssue.MediaOpeningFailed)
            }
            return
        }

        if (launch.launchGeneration != generation) return

        val savedFormat = launch.savedFormat
        if (savedFormat == null) {
            playbackRuntime.useSourceFormat()
        } else if (isRetry) {
            playbackRuntime.setFormat(
                projection = savedFormat.projection,
                horizontalFieldOfViewDegrees = savedFormat.horizontalFieldOfViewDegrees,
                stereo = savedFormat.stereoLayout,
                usesDolbyVisionFallback = savedFormat.usesDolbyVisionFallback
            )
        }

        if (launch.launchGeneration != generation) return

        applyTrackSelectionsOnOpen(launch)

        serverReporting?.let { sr ->
            if (sr.generation == launch.launchGeneration) {
                sr.launchConfigurationCompleted = true
                if (!sr.started && (sr.lastLifecycle == PlaybackProductLifecycle.PLAYING || sr.lastLifecycle == PlaybackProductLifecycle.PAUSED)) {
                    val report = PlaybackSessionReport(
                        positionSeconds = playbackRuntime.playbackPosition.seconds,
                        isPaused = sr.lastLifecycle == PlaybackProductLifecycle.PAUSED,
                        selectedAudioTrackId = playbackRuntime.currentAudioTrackId,
                        selectedSubtitleTrackId = playbackRuntime.currentSubtitleTrackId
                    )
                    sr.started = true
                    sr.lastReport = report
                    sr.reporter.playbackStarted(report)
                }
            }
        }

        activeFailureRetry?.let { retry ->
            if (retry.launchGeneration == launch.launchGeneration) {
                retry.launchConfigurationCompleted = true
                if (playbackRuntime.productLifecycle == PlaybackProductLifecycle.READY ||
                    playbackRuntime.productLifecycle == PlaybackProductLifecycle.PLAYING ||
                    playbackRuntime.productLifecycle == PlaybackProductLifecycle.PAUSED
                ) {
                    activeFailureRecovery = null
                    activeFailureRetry = null
                    playbackRuntime.setUserVisibleIssue(null)
                }
            }
        }
    }

    private fun resolveTracksForLaunch(
        request: PlaybackLaunchRequest,
        persisted: PersistedMediaState?
    ): TrackSelectionPreference? {
        if (request.viewingStateAuthority == ViewingStateAuthority.MEDIA_SERVER) {
            return request.initialTrackSelection
        }
        return persisted?.trackSelectionPreference ?: request.initialTrackSelection
    }

    private suspend fun applyTrackSelectionsOnOpen(launch: ResolvedLaunch) {
        val request = launch.request
        val scoped = request.trackPreferenceScope?.let { mediaStateStore.loadScopedTrackPreference(it) }
        val direct = launch.trackSelectionPreference

        val resolvedAudioId = when {
            request.viewingStateAuthority == ViewingStateAuthority.MEDIA_SERVER && scoped?.audio != null ->
                TrackPreferenceResolver.audioTrackId(scoped.audio, playbackRuntime.availableAudioTracks)
                    ?: direct?.audioTrackId
            direct?.audioTrackId != null -> direct.audioTrackId
            scoped?.audio != null -> TrackPreferenceResolver.audioTrackId(scoped.audio, playbackRuntime.availableAudioTracks)
            else -> null
        }
        if (resolvedAudioId != null) {
            playbackRuntime.availableAudioTracks.firstOrNull { it.id == resolvedAudioId }?.let {
                playbackRuntime.selectAudioTrack(it)
            }
        }

        val resolvedSubPref = when {
            request.viewingStateAuthority == ViewingStateAuthority.MEDIA_SERVER && scoped?.subtitle != null ->
                TrackPreferenceResolver.subtitleSelection(scoped.subtitle, playbackRuntime.availableSubtitleTracks)
                    ?: direct?.subtitleTrack
            direct?.subtitleTrack != null -> direct.subtitleTrack
            scoped?.subtitle != null -> TrackPreferenceResolver.subtitleSelection(scoped.subtitle, playbackRuntime.availableSubtitleTracks)
            else -> null
        }
        when (resolvedSubPref) {
            SubtitleTrackSelectionPreference.Off -> playbackRuntime.selectSubtitleTrack(null)
            is SubtitleTrackSelectionPreference.Track -> {
                playbackRuntime.availableSubtitleTracks.firstOrNull { it.id == resolvedSubPref.id }?.let {
                    playbackRuntime.selectSubtitleTrack(it)
                }
            }
            is SubtitleTrackSelectionPreference.ExternalSource -> {
                val prefix = "external.subtitle.${resolvedSubPref.id}."
                playbackRuntime.availableSubtitleTracks.firstOrNull { it.id.startsWith(prefix) }?.let {
                    playbackRuntime.selectSubtitleTrack(it)
                }
            }
            null -> Unit
        }
    }

    suspend fun applyFormat(
        projection: PlaybackProjectionType,
        horizontalFieldOfViewDegrees: Int? = null,
        stereo: PlaybackStereoLayout,
        usesDolbyVisionFallback: Boolean = false
    ) {
        val currentLaunch = lastResolvedLaunch ?: return
        val sessionIdAtStart = playbackRuntime.activeSessionId
        val launchGenAtStart = generation
        mediaFormatRequestId += 1L
        val thisRequestId = mediaFormatRequestId

        playbackRuntime.setFormat(projection, horizontalFieldOfViewDegrees, stereo, usesDolbyVisionFallback)

        if (generation != launchGenAtStart ||
            playbackRuntime.activeSessionId != sessionIdAtStart ||
            mediaFormatRequestId != thisRequestId
        ) {
            return
        }
        val normalized = MediaFormat.normalized(projection, horizontalFieldOfViewDegrees, stereo, usesDolbyVisionFallback)
        currentLaunch.savedFormat = normalized
        currentLaunch.request.versionedIdentity?.let { mediaStateStore.saveFormat(normalized, it) }
    }

    suspend fun resetFormat() {
        val currentLaunch = lastResolvedLaunch ?: return
        val launchGenAtStart = generation
        mediaFormatRequestId += 1L
        val thisRequestId = mediaFormatRequestId
        playbackRuntime.useSourceFormat()
        if (generation != launchGenAtStart || mediaFormatRequestId != thisRequestId) return
        currentLaunch.savedFormat = null
        currentLaunch.request.versionedIdentity?.let { mediaStateStore.resetFormat(it) }
    }

    fun savePlaybackMode(mode: PersistedPlaybackMode) {
        val currentLaunch = lastResolvedLaunch ?: return
        currentLaunch.playbackMode = mode
        currentLaunch.request.versionedIdentity?.let { mediaStateStore.savePlaybackMode(mode, it) }
    }

    suspend fun selectAudioTrack(track: AudioTrackInfo) {
        playbackRuntime.selectAudioTrack(track)
        val currentLaunch = lastResolvedLaunch ?: return
        val existingPref = currentLaunch.trackSelectionPreference ?: TrackSelectionPreference()
        currentLaunch.trackSelectionPreference = existingPref.copy(audioTrackId = track.id)
        if (currentLaunch.request.viewingStateAuthority == ViewingStateAuthority.ENCHRON_PERSISTENCE) {
            currentLaunch.request.versionedIdentity?.let { mediaStateStore.saveAudioTrackSelection(track.id, it) }
        }
        currentLaunch.request.trackPreferenceScope?.let { scope ->
            mediaStateStore.saveScopedTrackPreference(scope) {
                it.copy(audio = TrackPreferenceDescriptor.audio(track))
            }
        }
        emitServerProgress(PlaybackProgressReason.AUDIO_TRACK_CHANGE)
    }

    suspend fun selectSubtitleTrack(track: SubtitleTrackInfo?) {
        playbackRuntime.selectSubtitleTrack(track)
        val currentLaunch = lastResolvedLaunch ?: return
        val selection = if (track == null) {
            SubtitleTrackSelectionPreference.Off
        } else {
            val extId = TrackPreferenceResolver.externalSourceId(track.id)
            if (extId != null) SubtitleTrackSelectionPreference.ExternalSource(extId)
            else SubtitleTrackSelectionPreference.Track(track.id)
        }
        val existingPref = currentLaunch.trackSelectionPreference ?: TrackSelectionPreference()
        currentLaunch.trackSelectionPreference = existingPref.copy(subtitleTrack = selection)
        if (currentLaunch.request.viewingStateAuthority == ViewingStateAuthority.ENCHRON_PERSISTENCE) {
            currentLaunch.request.versionedIdentity?.let { mediaStateStore.saveSubtitleTrackSelection(selection, it) }
        }
        currentLaunch.request.trackPreferenceScope?.let { scope ->
            mediaStateStore.saveScopedTrackPreference(scope) {
                it.copy(subtitle = TrackPreferenceDescriptor.subtitle(track))
            }
        }
        emitServerProgress(PlaybackProgressReason.SUBTITLE_TRACK_CHANGE)
    }

    fun flushViewingProgress() {
        val sr = serverReporting
        if (sr != null && sr.launchConfigurationCompleted && sr.started && !sr.finished) {
            val report = currentServerReport(isPaused = true)
            sr.lastReport = report
            sr.reporter.playbackProgressed(report, PlaybackProgressReason.PAUSE)
            return
        }
        persistLocalViewingProgress()
    }

    suspend fun retryPlayback() {
        val pendingResolve = pendingRequestResolution
        if (pendingResolve != null) {
            requestPlayback(pendingResolve)
            return
        }
        val recovery = activeFailureRecovery ?: return
        val issueFailure = playbackRuntime.userVisibleIssue?.activePlaybackFailure ?: return
        if (issueFailure != recovery.failure) return
        if (recovery.failure.runtimeGeneration != playbackRuntime.observationGeneration) return
        generation += 1
        val nextGen = generation
        val retryLaunch = recovery.resolvedLaunch.copy(launchGeneration = nextGen)
        activeFailureRetry = ActiveFailureRetry(
            recovery = recovery,
            launchGeneration = nextGen,
            runtimeGeneration = playbackRuntime.observationGeneration + 1L,
            request = retryLaunch.request,
            launchConfigurationCompleted = false
        )
        executeLaunch(
            launch = retryLaunch,
            startSeconds = recovery.failure.causalPosition.seconds,
            isColdLaunch = false,
            isRetry = true
        )
    }

    fun stopPlayback(reason: PlaybackLeaveReason) {
        pendingRequestResolution = null
        activeFailureRecovery = null
        activeFailureRetry = null
        pendingResumeDecision = null
        persistLocalViewingProgress()
        finishServerReportingIfNeeded()
        playbackRuntime.setUserVisibleIssue(null)
        playbackRuntime.leavePlayback(reason)
        lastResolvedLaunch = null
    }

    private fun persistLocalViewingProgress() {
        val launch = lastResolvedLaunch ?: return
        if (launch.request.viewingStateAuthority != ViewingStateAuthority.ENCHRON_PERSISTENCE) return
        val identity = launch.request.versionedIdentity ?: return
        val pos = playbackRuntime.playbackPosition
        val evidence = PlaybackSessionEvidence(
            durationSeconds = pos.duration,
            positionSeconds = pos.seconds,
            actualPlaybackSeconds = playbackRuntime.actualPlaybackSeconds,
            endedNaturally = playbackRuntime.didEndNaturally
        )
        val mutation = ViewingStatePolicy.mutation(evidence)
        mediaStateStore.applyViewingMutation(mutation, identity)
    }

    private fun receivePlaybackObservation(observation: PlaybackRuntimeObservation) {
        val sr = serverReporting
        when (val ev = observation.event) {
            is PlaybackRuntimeObservationEvent.ActiveFailure -> {
                val launch = lastResolvedLaunch
                if (launch != null && observation.generation == playbackRuntime.observationGeneration &&
                    ev.failure.requestId == launch.request.id
                ) {
                    activeFailureRecovery = ActiveFailureRecovery(ev.failure, launch)
                }
            }
            is PlaybackRuntimeObservationEvent.Lifecycle -> {
                if (ev.lifecycle == PlaybackProductLifecycle.READY) {
                    activeFailureRetry?.let { retry ->
                        if (retry.launchConfigurationCompleted) {
                            activeFailureRecovery = null
                            activeFailureRetry = null
                            playbackRuntime.setUserVisibleIssue(null)
                        }
                    }
                }
                if (sr != null && sr.runtimeGeneration == observation.generation && !sr.finished) {
                    sr.lastLifecycle = ev.lifecycle
                    when (ev.lifecycle) {
                        PlaybackProductLifecycle.PLAYING -> {
                            if (sr.launchConfigurationCompleted) {
                                val report = currentServerReport(isPaused = false)
                                if (!sr.started) {
                                    sr.started = true
                                    sr.lastReport = report
                                    sr.reporter.playbackStarted(report)
                                } else {
                                    sr.lastReport = report
                                    sr.reporter.playbackProgressed(report, PlaybackProgressReason.UNPAUSE)
                                }
                            }
                        }
                        PlaybackProductLifecycle.PAUSED -> {
                            if (sr.launchConfigurationCompleted && sr.started) {
                                val report = currentServerReport(isPaused = true)
                                sr.lastReport = report
                                sr.reporter.playbackProgressed(report, PlaybackProgressReason.PAUSE)
                            }
                        }
                        PlaybackProductLifecycle.ENDED,
                        PlaybackProductLifecycle.FAILED -> {
                            finishServerReportingIfNeeded()
                        }
                        else -> Unit
                    }
                }
            }
            is PlaybackRuntimeObservationEvent.Diagnostics -> {
                if (sr != null && sr.runtimeGeneration == observation.generation && sr.started && !sr.finished) {
                    if (ev.actualPlaybackSeconds >= sr.nextPeriodicThresholdSeconds) {
                        while (sr.nextPeriodicThresholdSeconds <= ev.actualPlaybackSeconds) {
                            sr.nextPeriodicThresholdSeconds += 10.0
                        }
                        val report = currentServerReport(isPaused = sr.lastLifecycle == PlaybackProductLifecycle.PAUSED)
                        sr.lastReport = report
                        sr.reporter.playbackProgressed(report, PlaybackProgressReason.TIME_UPDATE)
                    }
                }
            }
            is PlaybackRuntimeObservationEvent.SeekCompleted -> {
                if (sr != null && sr.runtimeGeneration == observation.generation && sr.started && !sr.finished) {
                    val report = currentServerReport(
                        isPaused = sr.lastLifecycle == PlaybackProductLifecycle.PAUSED,
                        overridePosition = ev.positionSeconds
                    )
                    sr.lastReport = report
                    sr.reporter.playbackProgressed(report, PlaybackProgressReason.TIME_UPDATE)
                }
            }
            PlaybackRuntimeObservationEvent.SubtitleSelectionChanged -> {
                if (sr != null && sr.runtimeGeneration == observation.generation && sr.started && !sr.finished) {
                    emitServerProgress(PlaybackProgressReason.SUBTITLE_TRACK_CHANGE)
                }
            }
            PlaybackRuntimeObservationEvent.Stopped -> {
                if (sr != null && sr.runtimeGeneration == observation.generation) {
                    finishServerReportingIfNeeded()
                }
            }
        }
    }

    private fun emitServerProgress(reason: PlaybackProgressReason) {
        val sr = serverReporting ?: return
        if (!sr.started || sr.finished) return
        val report = currentServerReport(isPaused = sr.lastLifecycle == PlaybackProductLifecycle.PAUSED)
        sr.lastReport = report
        sr.reporter.playbackProgressed(report, reason)
    }

    private fun finishServerReportingIfNeeded() {
        val sr = serverReporting ?: return
        if (sr.finished) return
        sr.finished = true
        val report = currentServerReport(isPaused = sr.lastLifecycle == PlaybackProductLifecycle.PAUSED)
        sr.lastReport = report
        sr.reporter.playbackStopped(report)
    }

    private fun currentServerReport(isPaused: Boolean, overridePosition: Double? = null): PlaybackSessionReport =
        PlaybackSessionReport(
            positionSeconds = overridePosition ?: playbackRuntime.playbackPosition.seconds,
            isPaused = isPaused,
            selectedAudioTrackId = playbackRuntime.currentAudioTrackId,
            selectedSubtitleTrackId = playbackRuntime.currentSubtitleTrackId
        )

    companion object {
        fun retryAttemptIsCurrent(
            expectedGeneration: Int,
            currentGeneration: Int,
            isCancelled: Boolean
        ): Boolean = !isCancelled && expectedGeneration == currentGeneration

        fun requestResolutionIssue(error: Throwable): PlaybackDomainIssue = when (error) {
            is java.net.SocketException,
            is java.net.SocketTimeoutException,
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is TimeoutCancellationException -> PlaybackDomainIssue.ConnectionFailed
            else -> PlaybackDomainIssue.MediaRequestFailed
        }
    }
}

private fun sha256Hex(input: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
    return bytes.joinToString("") { "%02x".format(it) }
}
