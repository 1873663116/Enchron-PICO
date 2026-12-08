package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

@Serializable
enum class PlaybackLifecycle(val rawValue: String) {
    @SerialName("idle")
    IDLE("idle"),

    @SerialName("opening")
    OPENING("opening"),

    @SerialName("ready")
    READY("ready"),

    @SerialName("playing")
    PLAYING("playing"),

    @SerialName("paused")
    PAUSED("paused"),

    @SerialName("ended")
    ENDED("ended"),

    @SerialName("failed")
    FAILED("failed")
}

@Serializable
enum class NodeOutcome(val rawValue: String) {
    @SerialName("succeeded")
    SUCCEEDED("succeeded"),

    @SerialName("failed")
    FAILED("failed"),

    @SerialName("terminatedByCleanup")
    TERMINATED_BY_CLEANUP("terminatedByCleanup")
}

@Serializable
enum class PlaybackNode(val rawValue: Int) {
    @SerialName("1")
    SOURCE_ACQUISITION(1),

    @SerialName("2")
    MEDIA_SESSION_BINDING(2),

    @SerialName("3")
    PROVIDER_OPEN(3),

    @SerialName("4")
    VIDEO_TRACK_MODEL(4),

    @SerialName("5")
    MEDIA_EVENT_STREAM(5),

    @SerialName("6")
    VIDEO_SAMPLE_STREAM(6),

    @SerialName("7")
    RENDERER_INPUT_COORDINATION(7),

    @SerialName("8")
    REALITY_KIT_RENDERER_BINDING(8),

    @SerialName("9")
    RENDERER_CONSUMER_BINDING(9)
}

@Serializable
enum class FactAvailability(val rawValue: String) {
    @SerialName("known")
    KNOWN("known"),

    @SerialName("none")
    NONE("none"),

    @SerialName("unknown")
    UNKNOWN("unknown"),

    @SerialName("notExposed")
    NOT_EXPOSED("notExposed"),

    @SerialName("unsupported")
    UNSUPPORTED("unsupported"),

    @SerialName("notAvailable")
    NOT_AVAILABLE("notAvailable");

    companion object {
        fun fromRaw(raw: String): FactAvailability {
            return entries.firstOrNull { it.rawValue == raw }
                ?: throw SerializationException("Unknown FactAvailability: $raw")
        }
    }
}

enum class FactUnavailability(val availability: FactAvailability) {
    NONE(FactAvailability.NONE),
    UNKNOWN(FactAvailability.UNKNOWN),
    NOT_EXPOSED(FactAvailability.NOT_EXPOSED),
    UNSUPPORTED(FactAvailability.UNSUPPORTED),
    NOT_AVAILABLE(FactAvailability.NOT_AVAILABLE);

    companion object {
        fun fromAvailability(availability: FactAvailability): FactUnavailability {
            return entries.firstOrNull { it.availability == availability }
                ?: error("Known facts require ObservedFact.known(value).")
        }
    }
}

@Serializable
enum class RendererInputKind(val rawValue: String) {
    @SerialName("compressed")
    COMPRESSED("compressed"),

    @SerialName("pixelBuffer")
    PIXEL_BUFFER("pixelBuffer")
}

@Serializable(with = ObservedStringFactSerializer::class)
data class ObservedStringFact(
    val availability: FactAvailability,
    val value: String?
) {
    init {
        if (availability == FactAvailability.KNOWN) {
            require(value != null) { "A known observed fact requires a value." }
        }
    }

    companion object {
        fun known(value: String): ObservedStringFact = ObservedStringFact(FactAvailability.KNOWN, value)
        fun unavailable(unavailability: FactUnavailability): ObservedStringFact =
            ObservedStringFact(unavailability.availability, null)
    }
}

@Serializable(with = ObservedBooleanFactSerializer::class)
data class ObservedBooleanFact(
    val availability: FactAvailability,
    val value: Boolean?
) {
    init {
        if (availability == FactAvailability.KNOWN) {
            require(value != null) { "A known observed fact requires a value." }
        }
    }

    companion object {
        fun known(value: Boolean): ObservedBooleanFact = ObservedBooleanFact(FactAvailability.KNOWN, value)
        fun unavailable(unavailability: FactUnavailability): ObservedBooleanFact =
            ObservedBooleanFact(unavailability.availability, null)
        fun presence(candidate: Any?): ObservedBooleanFact {
            return if (candidate == null) {
                unavailable(FactUnavailability.NONE)
            } else {
                known(true)
            }
        }
    }
}

object ObservedStringFactSerializer : KSerializer<ObservedStringFact> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ObservedStringFact") {
        element<String>("availability")
        element<String?>("value", isOptional = true)
    }

    override fun serialize(encoder: Encoder, value: ObservedStringFact) {
        val jsonEncoder = encoder as JsonEncoder
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(2)
        map["availability"] = JsonPrimitive(value.availability.rawValue)
        if (value.availability == FactAvailability.KNOWN && value.value != null) {
            map["value"] = JsonPrimitive(value.value)
        }
        jsonEncoder.encodeJsonElement(JsonObject(map))
    }

    override fun deserialize(decoder: Decoder): ObservedStringFact {
        val jsonDecoder = decoder as JsonDecoder
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val availRaw = (obj["availability"] as? JsonPrimitive)?.contentOrNull
            ?: throw SerializationException("Missing availability in ObservedStringFact")
        val availability = FactAvailability.fromRaw(availRaw)
        if (availability == FactAvailability.KNOWN) {
            val rawVal = obj["value"]
            if (rawVal == null || rawVal is JsonNull) {
                throw SerializationException("A known observed fact requires a value.")
            }
            val str = (rawVal as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw SerializationException("Expected string value for known ObservedStringFact.")
            return ObservedStringFact.known(str)
        }
        return ObservedStringFact.unavailable(FactUnavailability.fromAvailability(availability))
    }
}

object ObservedBooleanFactSerializer : KSerializer<ObservedBooleanFact> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("ObservedBooleanFact") {
        element<String>("availability")
        element<Boolean?>("value", isOptional = true)
    }

    override fun serialize(encoder: Encoder, value: ObservedBooleanFact) {
        val jsonEncoder = encoder as JsonEncoder
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(2)
        map["availability"] = JsonPrimitive(value.availability.rawValue)
        if (value.availability == FactAvailability.KNOWN && value.value != null) {
            map["value"] = JsonPrimitive(value.value)
        }
        jsonEncoder.encodeJsonElement(JsonObject(map))
    }

    override fun deserialize(decoder: Decoder): ObservedBooleanFact {
        val jsonDecoder = decoder as JsonDecoder
        val obj = jsonDecoder.decodeJsonElement().jsonObject
        val availRaw = (obj["availability"] as? JsonPrimitive)?.contentOrNull
            ?: throw SerializationException("Missing availability in ObservedBooleanFact")
        val availability = FactAvailability.fromRaw(availRaw)
        if (availability == FactAvailability.KNOWN) {
            val rawVal = obj["value"]
            if (rawVal == null || rawVal is JsonNull) {
                throw SerializationException("A known observed fact requires a value.")
            }
            val bool = (rawVal as? JsonPrimitive)?.booleanOrNull
                ?: throw SerializationException("Expected boolean value for known ObservedBooleanFact.")
            return ObservedBooleanFact.known(bool)
        }
        return ObservedBooleanFact.unavailable(FactUnavailability.fromAvailability(availability))
    }
}

@Serializable
data class VideoFormatSignalingSummary(
    val provenance: String,
    val colorPrimaries: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val transferFunction: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val yCbCrMatrix: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val range: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val projectionKind: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val viewPackingKind: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val hasLeftStereoEyeView: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val hasRightStereoEyeView: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val masteringDisplayMetadata: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val contentLightLevelMetadata: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val hvcC: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val lhvC: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val dvcC: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val dvvC: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val ambientViewingEnvironment: ObservedBooleanFact = ObservedBooleanFact.unavailable(FactUnavailability.NOT_EXPOSED)
)

data class PlaybackVideoGeometry(
    val encodedDimensions: EncodedDimensions,
    val sampleAspectRatio: SampleAspectRatio
) {
    data class EncodedDimensions(val width: Int, val height: Int) {
        val safeWidth: Int = width.coerceAtLeast(0)
        val safeHeight: Int = height.coerceAtLeast(0)
    }

    data class SampleAspectRatio(val horizontalSpacing: Int, val verticalSpacing: Int) {
        companion object {
            val SQUARE: SampleAspectRatio = SampleAspectRatio(1, 1)

            fun of(horizontal: Int, vertical: Int): SampleAspectRatio {
                return if (horizontal > 0 && vertical > 0) {
                    SampleAspectRatio(horizontal, vertical)
                } else {
                    SQUARE
                }
            }
        }
    }
}

data class PlaybackDiagnostics(
    var codecName: String = "unknown",
    var isMVHEVC: Boolean = false,
    var currentSeconds: Double = 0.0,
    var durationSeconds: Double = 0.0,
    var nominalFrameRate: Double = 0.0,
    var videoReorderDepth: Int = 0,
    var videoBitDepth: Int = 0,
    var decodedBytesPerPixel: Double = 0.0,
    var enqueuedSampleCount: Int = 0,
    var timelineConfiguredBeforeFirstEnqueue: Boolean? = null,
    var sourcePixelFormat: String = "----",
    var destinationPixelFormat: String = "----",
    var dimensions: String = "—",
    var videoPixelWidth: Int = 0,
    var videoPixelHeight: Int = 0,
    var videoGeometry: PlaybackVideoGeometry? = null,
    var colorPrimaries: String = "—",
    var transferFunction: String = "—",
    var yCbCrMatrix: String = "—",
    var range: String = "—",
    var projectionKind: String = "missing",
    var viewPackingKind: String = "missing",
    var hasLeftStereoEyeView: Boolean = false,
    var hasRightStereoEyeView: Boolean = false,
    var sourceBufferHasMasteringDisplayMetadata: Boolean = false,
    var sourceBufferHasContentLightLevelMetadata: Boolean = false,
    var trackFormatHasMasteringDisplayMetadata: Boolean = false,
    var trackFormatHasContentLightLevelMetadata: Boolean = false,
    var sourceFormatHasMasteringDisplayMetadata: Boolean = false,
    var sourceFormatHasContentLightLevelMetadata: Boolean = false,
    var destinationBufferHasMasteringDisplayMetadata: Boolean = false,
    var destinationBufferHasContentLightLevelMetadata: Boolean = false,
    var formatHasHvcC: Boolean = false,
    var formatHasLhvC: Boolean = false,
    var dolbyVisionProfile: Int = 0,
    var dolbyVisionCrossCompatibilityID: Int = 0,
    var dolbyVisionHasEnhancementLayer: Boolean = false,
    var formatHasDvcC: Boolean = false,
    var formatHasDvvC: Boolean = false,
    var formatHasAmbientViewingEnvironment: Boolean = false,
    var rendererStatus: String = "unknown",
    var rendererError: String = "none",
    var rendererInputIsMultiview: Boolean? = null,
    var readinessState: String = "loading",
    var audioRetired: Boolean = false,
    var audioRetirementReason: String? = null,
    var subtitlesRetired: Boolean = false,
    var subtitleRetirementReason: String? = null,
    var rendererFailedToDecode: Boolean = false,
    var rendererTotalFrameCount: Int? = null,
    var rendererDroppedFrameCount: Int? = null,
    var rendererCorruptedFrameCount: Int? = null,
    var rendererOptimizedCompositingFrameCount: Int? = null,
    var rendererAccumulatedFrameDelaySeconds: Double? = null,
    var rendererPerformanceMetricsObservationCount: Long = 0L,
    var videoLeadFramesBudget: Int? = null,
    var videoLeadFramesCeiling: Int? = null,
    var videoLeadMemoryPressure: String? = null,
    var videoEnqueueLeadMinSeconds: Double? = null,
    var videoEnqueueLeadLastSeconds: Double? = null,
    var videoEnqueueGapMaxSeconds: Double? = null,
    var lateVideoEnqueueCount: Long = 0L,
    var lastSeekFlushMilliseconds: String? = null,
    var lastSeekTotalMilliseconds: String? = null,
    var lastSeekFramesInFlight: Int? = null,
    var demuxBuffer: PlaybackDemuxBufferDiagnostics? = null
) {
    val estimatedFrameNumber: Int
        get() {
            val estimate = currentSeconds * nominalFrameRate
            if (nominalFrameRate <= 0.0 || !estimate.isFinite()) return 0
            return estimate.roundToInt()
        }

    val timecode: String
        get() = "${formatTime(currentSeconds)} / ${formatTime(durationSeconds)}"

    val compactSummary: String
        get() = "$timecode  •  frame ≈ $estimatedFrameNumber  •  $sourcePixelFormat → $destinationPixelFormat  •  $colorPrimaries / $transferFunction / $range"

    val snapshotText: String
        get() = buildString {
            appendLine("codec: $codecName")
            appendLine("mvHEVC: $isMVHEVC")
            appendLine("time: ${String.format(Locale.US, "%.6f", currentSeconds)} s / ${String.format(Locale.US, "%.6f", durationSeconds)} s")
            appendLine("estimatedFrame: $estimatedFrameNumber @ ${String.format(Locale.US, "%.3f", nominalFrameRate)} fps")
            appendLine("enqueuedSamples: $enqueuedSampleCount")
            appendLine("timelineConfiguredBeforeFirstEnqueue: ${timelineConfiguredBeforeFirstEnqueue?.toString() ?: "notObserved"}")
            appendLine("pixelFormat: $sourcePixelFormat -> $destinationPixelFormat")
            appendLine("dimensions: $dimensions")
            appendLine("sampleAspectRatio: ${videoGeometry?.let { "${it.sampleAspectRatio.horizontalSpacing}:${it.sampleAspectRatio.verticalSpacing}" } ?: "notObserved"}")
            appendLine("color: primaries=$colorPrimaries, transfer=$transferFunction, matrix=$yCbCrMatrix, range=$range")
            appendLine("spatialFormat: projection=$projectionKind, packing=$viewPackingKind, leftEye=$hasLeftStereoEyeView, rightEye=$hasRightStereoEyeView")
            appendLine("hdrMetadata.sourceBuffer: masteringDisplay=$sourceBufferHasMasteringDisplayMetadata, contentLightLevel=$sourceBufferHasContentLightLevelMetadata")
            appendLine("hdrMetadata.trackFormat: masteringDisplay=$trackFormatHasMasteringDisplayMetadata, contentLightLevel=$trackFormatHasContentLightLevelMetadata")
            appendLine("hdrMetadata.sourceFormat: masteringDisplay=$sourceFormatHasMasteringDisplayMetadata, contentLightLevel=$sourceFormatHasContentLightLevelMetadata")
            appendLine("hdrMetadata.destinationBuffer: masteringDisplay=$destinationBufferHasMasteringDisplayMetadata, contentLightLevel=$destinationBufferHasContentLightLevelMetadata")
            appendLine("compressedFormat: hvcC=$formatHasHvcC, lhvC=$formatHasLhvC, dvcC=$formatHasDvcC, dvvC=$formatHasDvvC, amve=$formatHasAmbientViewingEnvironment")
            appendLine("renderer: status=$rendererStatus, error=$rendererError")
            appendLine("rendererInputIsMultiview: ${rendererInputIsMultiview?.toString() ?: "notObserved"}")
            appendLine("audioRetired: $audioRetired, reason=${audioRetirementReason ?: "none"}")
            appendLine("subtitlesRetired: $subtitlesRetired, reason=${subtitleRetirementReason ?: "none"}")
            appendLine("rendererFailedToDecode: $rendererFailedToDecode")
            appendLine("rendererPerformance: ${rendererPerformanceSummary()}")
            append("demuxBuffer: ${demuxBufferSummary()}")
        }

    private fun demuxBufferSummary(): String {
        val buffer = demuxBuffer ?: return "notObserved"
        return "mode=${buffer.mode.rawValue}, durationSeconds=${buffer.bufferedDurationSeconds}, " +
            "targetSeconds=${buffer.targetDurationSeconds}, " +
            "forwardBytes=${buffer.forwardBufferedBytes}, " +
            "forwardLimitBytes=${buffer.forwardLimitBytes}, " +
            "auxiliaryBytes=${buffer.auxiliaryBufferedBytes}, " +
            "backwardBytes=${buffer.backwardBufferedBytes}, " +
            "backwardLimitBytes=${buffer.backwardLimitBytes}, " +
            "reconnects=${buffer.reconnectAttemptCount}, " +
            "readFrames=${buffer.readFrameCount}"
    }

    private fun rendererPerformanceSummary(): String {
        val total = rendererTotalFrameCount?.toString() ?: "notObserved"
        val dropped = rendererDroppedFrameCount?.toString() ?: "notObserved"
        val corrupted = rendererCorruptedFrameCount?.toString() ?: "notObserved"
        val optimized = rendererOptimizedCompositingFrameCount?.toString() ?: "notObserved"
        val delay = rendererAccumulatedFrameDelaySeconds?.toString() ?: "notObserved"
        return "totalFrames=$total, droppedFrames=$dropped, corruptedFrames=$corrupted, " +
            "optimizedCompositingFrames=$optimized, accumulatedFrameDelaySeconds=$delay, " +
            "observationCount=$rendererPerformanceMetricsObservationCount"
    }

    companion object {
        private fun formatTime(seconds: Double): String {
            if (!seconds.isFinite() || seconds < 0.0) return "--:--.---"
            val minutes = seconds.toInt() / 60
            return String.format(Locale.US, "%02d:%06.3f", minutes, seconds - (minutes * 60).toDouble())
        }
    }
}

@Serializable
enum class PlaybackOperationKind(val rawValue: String) {
    @SerialName("open")
    OPEN("open"),

    @SerialName("play")
    PLAY("play"),

    @SerialName("pause")
    PAUSE("pause"),

    @SerialName("setRate")
    SET_RATE("setRate"),

    @SerialName("setStereoLayout")
    SET_STEREO_LAYOUT("setStereoLayout"),

    @SerialName("setProjection")
    SET_PROJECTION("setProjection"),

    @SerialName("setFormatOverrides")
    SET_FORMAT_OVERRIDES("setFormatOverrides"),

    @SerialName("seek")
    SEEK("seek"),

    @SerialName("close")
    CLOSE("close")
}

@Serializable
enum class PlaybackOperationState(val rawValue: String) {
    @SerialName("running")
    RUNNING("running"),

    @SerialName("completed")
    COMPLETED("completed"),

    @SerialName("failed")
    FAILED("failed"),

    @SerialName("terminatedByCleanup")
    TERMINATED_BY_CLEANUP("terminatedByCleanup")
}

@Serializable
enum class MediaEventKind(val rawValue: String) {
    @SerialName("sample")
    SAMPLE("sample"),

    @SerialName("formatChanged")
    FORMAT_CHANGED("formatChanged"),

    @SerialName("flush")
    FLUSH("flush"),

    @SerialName("end")
    END("end"),

    @SerialName("error")
    ERROR("error")
}

data class PlaybackArtifactEventName(val rawValue: String) {
    companion object {
        fun operationStarted(kind: PlaybackOperationKind): PlaybackArtifactEventName {
            return PlaybackArtifactEventName("operation.${kind.rawValue}.started")
        }

        fun operationFinished(
            kind: PlaybackOperationKind,
            state: PlaybackOperationState
        ): PlaybackArtifactEventName {
            require(state != PlaybackOperationState.RUNNING) {
                "A running playback operation cannot be finished."
            }
            return PlaybackArtifactEventName("operation.${kind.rawValue}.${state.rawValue}")
        }

        fun controlRejected(kind: PlaybackOperationKind): PlaybackArtifactEventName {
            return PlaybackArtifactEventName("control.${kind.rawValue}.rejected")
        }

        fun providerControl(kind: MediaEventKind): PlaybackArtifactEventName {
            return when (kind) {
                MediaEventKind.FORMAT_CHANGED -> PlaybackArtifactEventName("provider.formatChanged")
                MediaEventKind.FLUSH -> PlaybackArtifactEventName("provider.flush")
                MediaEventKind.SAMPLE, MediaEventKind.END, MediaEventKind.ERROR ->
                    error("Only provider formatChanged and flush events are control events.")
            }
        }

        fun renderer(kind: RendererFailureKind, warning: Boolean): PlaybackArtifactEventName {
            val prefix = if (kind == RendererFailureKind.VIDEO) "videoRenderer" else "audioRenderer"
            val suffix = if (warning) "warning" else "failed"
            return PlaybackArtifactEventName("$prefix.$suffix")
        }
    }
}

@Serializable
data class PlaybackOperationRecord(
    val operationID: String = UUID.randomUUID().toString(),
    val mediaSessionID: String,
    val kind: PlaybackOperationKind,
    val state: PlaybackOperationState = PlaybackOperationState.RUNNING,
    val startedAtEpochMs: Long = System.currentTimeMillis(),
    val completedAtEpochMs: Long? = null,
    val targetTimeSeconds: Double? = null,
    val targetRate: Float? = null,
    val failure: String? = null
) {
    fun finishing(
        state: PlaybackOperationState,
        failure: String? = null,
        atEpochMs: Long = System.currentTimeMillis()
    ): PlaybackOperationRecord {
        return copy(state = state, completedAtEpochMs = atEpochMs, failure = failure)
    }
}

@Serializable
data class MediaSourceRecord(
    val locator: String,
    val provenance: String,
    val privacySafeSummary: String,
    val accessRequirement: String
)

@Serializable
data class MediaSessionRecord(
    val mediaSessionID: String,
    val source: MediaSourceRecord,
    val bluRayPlaylistID: Long? = null,
    val initialTimeSeconds: Double,
    val startsPaused: Boolean,
    val initialRate: Float = if (startsPaused) 0.0f else 1.0f,
    var lifecycle: PlaybackLifecycle = PlaybackLifecycle.OPENING
)

@Serializable
data class OpenRejectionRecord(
    val sourceSummary: String,
    val reason: String,
    val occupyingMediaSessionID: String? = null
)

@Serializable
data class ControlRejectionRecord(
    val mediaSessionID: String,
    val kind: PlaybackOperationKind,
    val reason: String,
    val targetTimeSeconds: Double? = null,
    val targetRate: Float? = null
)

@Serializable
data class PlaybackFailureRecord(
    val failureID: String = UUID.randomUUID().toString(),
    val mediaSessionID: String,
    val node: PlaybackNode,
    val stage: String,
    val errorType: String,
    val message: String,
    val recoverability: String,
    val rendererKind: String? = null,
    val requiresFlushToResumeDecoding: Boolean? = null,
    val progressAgeMilliseconds: Double? = null
)

sealed class OpenAdmission {
    data class Accepted(val session: MediaSessionRecord) : OpenAdmission()
    data class Rejected(val rejection: OpenRejectionRecord) : OpenAdmission()
}

class MediaSessionState {
    var current: MediaSessionRecord? = null
        private set
    var lastRejection: OpenRejectionRecord? = null
        private set
    var staleUpdateCount: Int = 0
        private set

    fun admitOpen(
        source: MediaSourceRecord,
        initialTimeSeconds: Double = 0.0,
        startsPaused: Boolean = false,
        initialRate: Float? = null,
        mediaSessionID: String = UUID.randomUUID().toString(),
        bluRayPlaylistID: Long? = null
    ): OpenAdmission {
        val occupying = current
        if (occupying != null) {
            val rejection = OpenRejectionRecord(
                sourceSummary = source.privacySafeSummary,
                reason = "currentMediaSlotOccupied",
                occupyingMediaSessionID = occupying.mediaSessionID
            )
            lastRejection = rejection
            return OpenAdmission.Rejected(rejection)
        }
        val session = MediaSessionRecord(
            mediaSessionID = mediaSessionID,
            source = source,
            bluRayPlaylistID = bluRayPlaylistID,
            initialTimeSeconds = initialTimeSeconds,
            startsPaused = startsPaused,
            initialRate = initialRate ?: if (startsPaused) 0.0f else 1.0f
        )
        current = session
        return OpenAdmission.Accepted(session)
    }

    fun updateLifecycle(lifecycle: PlaybackLifecycle, mediaSessionID: String): Boolean {
        val active = current
        if (active == null || active.mediaSessionID != mediaSessionID) {
            staleUpdateCount += 1
            return false
        }
        active.lifecycle = lifecycle
        return true
    }

    fun release(mediaSessionID: String): Boolean {
        val active = current
        if (active == null || active.mediaSessionID != mediaSessionID) {
            staleUpdateCount += 1
            return false
        }
        current = null
        return true
    }
}

@Serializable
data class MediaSessionDebugSummary(
    val mediaSessionID: String,
    val bluRayPlaylistID: Long? = null,
    val sourceSummary: String,
    val sourceProvenance: String,
    val accessRequirement: String,
    val initialTimeSeconds: Double,
    val startsPaused: Boolean,
    val initialRate: Float,
    val lifecycle: PlaybackLifecycle
) {
    companion object {
        fun from(session: MediaSessionRecord): MediaSessionDebugSummary {
            return MediaSessionDebugSummary(
                mediaSessionID = session.mediaSessionID,
                bluRayPlaylistID = session.bluRayPlaylistID,
                sourceSummary = session.source.privacySafeSummary,
                sourceProvenance = session.source.provenance,
                accessRequirement = session.source.accessRequirement,
                initialTimeSeconds = session.initialTimeSeconds,
                startsPaused = session.startsPaused,
                initialRate = session.initialRate,
                lifecycle = session.lifecycle
            )
        }
    }
}

@Serializable
data class ProviderOpenSnapshot(
    val schemaVersion: Int = 1,
    val snapshotID: String = UUID.randomUUID().toString(),
    val mediaSessionID: String,
    val sourceSummary: String = "unknown",
    val providerKind: String,
    val openStatus: String = "opened",
    val containerFormat: String = "unknown",
    val durationSeconds: Double = 0.0,
    val seekability: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.UNKNOWN),
    val observedVideoTrackCount: Int = 1,
    val selectedRawTrackMapping: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val codecName: String = "unknown",
    val codecTag: String = "unknown",
    val codecProfile: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val codecLevel: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val isMVHEVC: Boolean? = null,
    val dimensions: String = "unknown",
    val nominalFrameRate: Double = 0.0,
    val timebase: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val codecConfigurationSummary: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val formatSignaling: VideoFormatSignalingSummary = VideoFormatSignalingSummary(provenance = "providerOpen")
)

@Serializable
data class VideoTrackRecord(
    val mediaSessionID: String,
    val videoTrackID: String,
    val rawSourceMapping: String,
    val codecName: String,
    val sourceSnapshotID: String = "unknown",
    val dimensions: String = "unknown",
    val nominalFrameRate: Double = 0.0,
    val timebase: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val formatSummary: String = "unknown",
    val selected: Boolean,
    val notSelectedReason: String? = null
)

@Serializable
data class AudioTrackRecord(
    val mediaSessionID: String,
    val audioTrackID: String,
    val rawStreamIndex: Int,
    val codecName: String,
    val sampleRate: Int,
    val channelCount: Int,
    val selected: Boolean
)

@Serializable
data class SubtitleStateRecord(
    val availableTracks: List<PlaybackSubtitleTrack>,
    val selectedTrackID: String? = null,
    val activeCueIDs: List<String> = emptyList(),
    val streamEpoch: Long = 1L,
    val selectionGeneration: Long = 0L,
    val suppressesActiveCues: Boolean = false,
    val outcome: SubtitleTrackOutcome = SubtitleTrackOutcome.NOT_SELECTED
)

@Serializable
data class AudioDeliveryObservation(
    val providerKind: String,
    val sourceCodecName: String,
    val mediaSubtype: String,
    val formatID: String,
    val formatFlags: Long,
    val sourceSampleRate: Int,
    val deliveredSampleRate: Double,
    val sourceChannelCount: Int,
    val deliveredChannelCount: Int,
    val bitsPerChannel: Int,
    val bytesPerFrame: Int,
    val framesPerPacket: Int,
    val isFloatPCM: Boolean,
    val isInterleaved: Boolean? = null,
    val channelLayoutTag: Long? = null,
    val presentationTimestampsMonotonic: Boolean,
    val timestampObservationCount: Long,
    val trueHDDecoderInputPacketCount: Long? = null,
    val trueHDDecoderBatchCount: Long? = null,
    val trueHDAggregatedDecoderBatchCount: Long? = null,
    val trueHDOutputSampleBufferCount: Long? = null,
    val trueHDLastDecoderBatchInputPacketCount: Int? = null
)

@Serializable
data class AudioSampleRecord(
    val mediaSessionID: String,
    val audioTrackID: String,
    val streamEpoch: Long,
    val rawStreamIndex: Int = -1,
    val presentationTimeSeconds: Double,
    val durationSeconds: Double,
    val sampleRate: Int = 0,
    val channelCount: Int = 0,
    val sampleCount: Int,
    val payloadOwnershipState: String = "unknown",
    val deliveryObservation: AudioDeliveryObservation? = null
)

@Serializable
data class AudioRendererStateRecord(
    val mediaSessionID: String,
    val graphID: String = "unknown",
    val rendererIdentity: String,
    val videoRendererIdentity: String = "unknown",
    val synchronizerIdentity: String = "unknown",
    val streamEpoch: Long,
    val enqueuedSampleBufferCount: Long,
    val enqueuedAudioFrameCount: Long,
    val status: String = "unknown",
    val isReadyForMoreMediaData: Boolean = false,
    val hasSufficientMediaDataForReliablePlaybackStart: Boolean = false,
    val volume: Float,
    val muted: Boolean,
    val error: String? = null
)

@Serializable
data class MediaEventRecord(
    val eventID: String,
    val mediaSessionID: String,
    val videoTrackID: String,
    val streamEpoch: Long,
    val formatRevision: Long,
    val kind: MediaEventKind,
    val providerProvenance: String = "unknown"
)

@Serializable
data class VideoSampleRecord(
    val mediaSessionID: String,
    val videoTrackID: String,
    val sourceEventID: String,
    val streamEpoch: Long,
    val formatRevision: Long,
    val inputKind: RendererInputKind,
    val presentationTimeSeconds: Double,
    val decodeTimeSeconds: Double? = null,
    val durationSeconds: Double,
    val mediaSubtype: String,
    val dimensions: String,
    val sampleCount: Int = 1,
    val formatIdentity: String = "unknown",
    val syncSummary: String = "unknown",
    val dependencySummary: String = "unknown",
    val formatSignaling: VideoFormatSignalingSummary = VideoFormatSignalingSummary(provenance = "sample"),
    val payloadOwnershipState: String = "unknown"
)

@Serializable
enum class RendererInputOutcome(val rawValue: String) {
    @SerialName("accepted")
    ACCEPTED("accepted"),

    @SerialName("deferredByBackpressure")
    DEFERRED_BY_BACKPRESSURE("deferredByBackpressure"),

    @SerialName("rejectedAsStale")
    REJECTED_AS_STALE("rejectedAsStale"),

    @SerialName("failed")
    FAILED("failed")
}

@Serializable
data class DecoderBootstrapRecord(
    val mediaSessionID: String,
    val streamEpoch: Long,
    val targetDecodeTimeSeconds: Double,
    val lastDecodeTimeSeconds: Double? = null,
    val immediateEnqueueCount: Long = 0L,
    val targetRate: Float,
    val complete: Boolean
)

@Serializable
data class RendererInputRecord(
    val mediaSessionID: String,
    val sourceEventID: String,
    val videoTrackID: String = "unknown",
    val streamEpoch: Long,
    val formatRevision: Long = 1L,
    val graphRevision: Long,
    val inputKind: RendererInputKind = RendererInputKind.COMPRESSED,
    val timelineConfiguredBeforeFirstEnqueue: Boolean = false,
    val action: String,
    val outcome: RendererInputOutcome,
    val formatSignaling: VideoFormatSignalingSummary? = null
)

@Serializable
data class RendererStateRecord(
    val mediaSessionID: String,
    val graphID: String = "unknown",
    val graphRevision: Long,
    val streamEpoch: Long = 1L,
    val rendererIdentity: String = "unknown",
    val synchronizerIdentity: String = "unknown",
    val timelineConfigured: Boolean = false,
    val currentTimeSeconds: Double,
    val rate: Float,
    val actualTimebaseRate: Float? = null,
    val effectiveTimebaseRate: Float? = null,
    val timebaseSourceType: String? = null,
    val timebaseSourceTimeSeconds: Double? = null,
    val timebaseUltimateSourceTimeSeconds: Double? = null,
    val rendererStatus: String,
    val rendererError: String? = null,
    val inputModel: String? = null,
    val displayedPixelBuffer: Boolean,
    val displayedFrameObservationCount: Long? = null,
    val flushCount: Long
)

@Serializable
data class PlaybackCleanupStateRecord(
    val videoProviderCancelled: Boolean = false,
    val audioProviderCancelled: Boolean = false,
    val audioRendererFlushed: Boolean = false,
    val videoRendererFlushed: Boolean = false
)

@Serializable
data class RealityKitBindingRecord(
    val mediaSessionID: String,
    val bindingID: String,
    val graphID: String = "unknown",
    val rendererIdentity: String,
    val componentAttached: Boolean = true,
    val componentRendererIdentity: String = "unknown",
    val entityIdentity: String,
    val active: Boolean
)

@Serializable
data class PresentationBindingRecord(
    val mediaSessionID: String,
    val presentationBindingID: String,
    val rendererBindingID: String = "unknown",
    val realityViewIdentity: String,
    val entityAttached: Boolean,
    val platform: String,
    val provenance: String,
    val appAdapterKind: String = "unknown",
    val sceneContainer: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val sceneLifecycle: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED)
)

@Serializable
data class PresentationStateRecord(
    val mediaSessionID: String,
    val requestedMode: String,
    val phase: String,
    val platform: String,
    val sceneContainer: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val realityViewIdentity: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val entityParentIdentity: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val desiredImmersiveViewingMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val actualImmersiveViewingMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val desiredViewingMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val actualViewingMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val desiredSpatialVideoMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val actualSpatialVideoMode: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val componentRenderingStatus: ObservedStringFact? = null,
    val displayedPixelBuffer: Boolean? = null,
    val audioSessionActive: Boolean? = null,
    val transitionResult: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NOT_EXPOSED),
    val transitionError: ObservedStringFact = ObservedStringFact.unavailable(FactUnavailability.NONE)
)

@Serializable
data class PlaybackDebugEvent(
    val schemaVersion: Int,
    val sequenceNumber: Long,
    val timestampEpochMs: Long,
    val mediaSessionID: String? = null,
    val node: PlaybackNode? = null,
    val kind: String,
    val outcome: NodeOutcome? = null,
    val details: Map<String, String> = emptyMap()
)

@Serializable
enum class PlaybackActivationReapplyVerificationOutcome(val rawValue: String) {
    @SerialName("monitoring")
    MONITORING("monitoring"),

    @SerialName("waitingForSufficientMedia")
    WAITING_FOR_SUFFICIENT_MEDIA("waitingForSufficientMedia"),

    @SerialName("rateAlreadyActive")
    RATE_ALREADY_ACTIVE("rateAlreadyActive"),

    @SerialName("queued")
    QUEUED("queued"),

    @SerialName("reapplied")
    REAPPLIED("reapplied"),

    @SerialName("invalidatedByNewActivation")
    INVALIDATED_BY_NEW_ACTIVATION("invalidatedByNewActivation"),

    @SerialName("invalidatedBySeek")
    INVALIDATED_BY_SEEK("invalidatedBySeek"),

    @SerialName("invalidatedByPause")
    INVALIDATED_BY_PAUSE("invalidatedByPause"),

    @SerialName("invalidatedByRateChange")
    INVALIDATED_BY_RATE_CHANGE("invalidatedByRateChange"),

    @SerialName("invalidatedByEpochChange")
    INVALIDATED_BY_EPOCH_CHANGE("invalidatedByEpochChange"),

    @SerialName("invalidatedByStop")
    INVALIDATED_BY_STOP("invalidatedByStop"),

    @SerialName("invalidatedByClose")
    INVALIDATED_BY_CLOSE("invalidatedByClose"),

    @SerialName("staleBeforeReapply")
    STALE_BEFORE_REAPPLY("staleBeforeReapply"),

    @SerialName("timedOut")
    TIMED_OUT("timedOut")
}

@Serializable
data class PlaybackActivationReapplyVerificationRecord(
    val activationSequence: Long,
    val videoStreamEpoch: Long,
    val audioStreamEpoch: Long,
    val requestedRate: Float,
    val anchorValue: Long,
    val anchorTimescale: Int,
    val anchorFlags: Int,
    val anchorEpoch: Long,
    val audioRequired: Boolean,
    val videoHasSufficientMedia: Boolean,
    val audioHasSufficientMedia: Boolean,
    val directRate: Double,
    val effectiveRate: Double,
    val attemptCount: Int,
    val outcome: PlaybackActivationReapplyVerificationOutcome
)

@Serializable
enum class PlaybackTimelineProgressRecoveryOutcome(val rawValue: String) {
    @SerialName("stalled")
    STALLED("stalled"),

    @SerialName("reanchorApplied")
    REANCHOR_APPLIED("reanchorApplied"),

    @SerialName("resumed")
    RESUMED("resumed"),

    @SerialName("notResumed")
    NOT_RESUMED("notResumed")
}

@Serializable
enum class PlaybackTimelineProgressDetectionSource(val rawValue: String) {
    @SerialName("blockedLanes")
    BLOCKED_LANES("blockedLanes"),

    @SerialName("hostWatchdog")
    HOST_WATCHDOG("hostWatchdog")
}

@Serializable
data class PlaybackTimelineProgressRecoveryRecord(
    val incidentID: Long,
    val outcome: PlaybackTimelineProgressRecoveryOutcome,
    val detectionSource: PlaybackTimelineProgressDetectionSource? = null,
    val detectingLanes: List<String>,
    val watchdogCause: PlaybackTimelineHostWatchdogCause? = null,
    val watchdogConsecutiveObservationCount: Int? = null,
    val rateApplicationGeneration: Long,
    val videoStreamEpoch: Long,
    val audioStreamEpoch: Long,
    val requestedRate: Float,
    val frozenMediaTimeSeconds: Double,
    val previousUltimateSourceTimeSeconds: Double,
    val detectedUltimateSourceTimeSeconds: Double,
    val sourceTimeSeconds: Double,
    val directRate: Double,
    val effectiveRate: Double,
    val reanchorHostTimeSeconds: Double? = null,
    val postRecoveryMediaTimeSeconds: Double? = null,
    val postRecoveryUltimateSourceTimeSeconds: Double? = null,
    val attemptCount: Int,
    val videoSampleCount: Long,
    val acceptedRendererInputCount: Long,
    val audioSampleBufferCount: Long,
    val displayedFrameObservationCount: Long? = null,
    val flushCount: Long
)

@Serializable
enum class PlaybackTimelineControlReason(val rawValue: String) {
    @SerialName("activationReapply")
    ACTIVATION_REAPPLY("activationReapply"),

    @SerialName("audioTrackRollback")
    AUDIO_TRACK_ROLLBACK("audioTrackRollback"),

    @SerialName("audioTrackRollbackFailure")
    AUDIO_TRACK_ROLLBACK_FAILURE("audioTrackRollbackFailure"),

    @SerialName("audioTrackSelection")
    AUDIO_TRACK_SELECTION("audioTrackSelection"),

    @SerialName("close")
    CLOSE("close"),

    @SerialName("decoderBootstrap")
    DECODER_BOOTSTRAP("decoderBootstrap"),

    @SerialName("decoderBootstrapPreActivation")
    DECODER_BOOTSTRAP_PRE_ACTIVATION("decoderBootstrapPreActivation"),

    @SerialName("deliveryLagRecovery")
    DELIVERY_LAG_RECOVERY("deliveryLagRecovery"),

    @SerialName("displayStallRecovery")
    DISPLAY_STALL_RECOVERY("displayStallRecovery"),

    @SerialName("firstSample")
    FIRST_SAMPLE("firstSample"),

    @SerialName("initialTimelineAnchor")
    INITIAL_TIMELINE_ANCHOR("initialTimelineAnchor"),

    @SerialName("inputTruncated")
    INPUT_TRUNCATED("inputTruncated"),

    @SerialName("pause")
    PAUSE("pause"),

    @SerialName("play")
    PLAY("play"),

    @SerialName("playbackEnded")
    PLAYBACK_ENDED("playbackEnded"),

    @SerialName("rateChange")
    RATE_CHANGE("rateChange"),

    @SerialName("rendererFailure")
    RENDERER_FAILURE("rendererFailure"),

    @SerialName("restoreEndedPresentation")
    RESTORE_ENDED_PRESENTATION("restoreEndedPresentation"),

    @SerialName("seek")
    SEEK("seek"),

    @SerialName("seekToEnd")
    SEEK_TO_END("seekToEnd"),

    @SerialName("timelineProgressRecovery")
    TIMELINE_PROGRESS_RECOVERY("timelineProgressRecovery")
}

@Serializable
data class PlaybackTimelineRateActivationRecord(
    val reason: PlaybackTimelineControlReason,
    val mediaTimeSeconds: Double? = null,
    val hostTimeSeconds: Double? = null,
    val sequence: Long,
    val synchronousApplicationReturned: Boolean,
    val currentVideoDeliveryGeneration: Long,
    val capturedVideoDeliveryGeneration: Long? = null
)

@Serializable
data class PlaybackTimelineStopRecord(
    val reason: PlaybackTimelineControlReason,
    val mediaTimeSeconds: Double? = null,
    val sequence: Long,
    val currentVideoDeliveryGeneration: Long,
    val capturedVideoDeliveryGeneration: Long? = null
)

@Serializable
data class PlaybackTimelineControlStateRecord(
    val isPrerolling: Boolean,
    val hasStartedTimeline: Boolean,
    val timelineStartRate: Float,
    val requestedTimelineStartSeconds: Double? = null,
    val lastRateActivation: PlaybackTimelineRateActivationRecord? = null,
    val lastStop: PlaybackTimelineStopRecord? = null
)

@Serializable
data class PlaybackDebugSnapshotV1(
    val schemaVersion: Int = 1,
    val generatedAtEpochMs: Long = System.currentTimeMillis(),
    val lifecycle: PlaybackLifecycle = PlaybackLifecycle.IDLE,
    val readinessState: String? = null,
    val mediaSession: MediaSessionDebugSummary? = null,
    val lastMediaSession: MediaSessionDebugSummary? = null,
    val lastOpenRejection: OpenRejectionRecord? = null,
    val lastControlRejection: ControlRejectionRecord? = null,
    val lastFailure: PlaybackFailureRecord? = null,
    val currentOperation: PlaybackOperationRecord? = null,
    val lastCompletedOperation: PlaybackOperationRecord? = null,
    val lastOpenOperation: PlaybackOperationRecord? = null,
    val providerOpen: ProviderOpenSnapshot? = null,
    val videoTrack: VideoTrackRecord? = null,
    val availableAudioTracks: List<PlaybackAudioTrack> = emptyList(),
    val audioTrack: AudioTrackRecord? = null,
    val subtitleState: SubtitleStateRecord? = null,
    val lastMediaEvent: MediaEventRecord? = null,
    val lastVideoSample: VideoSampleRecord? = null,
    val lastAudioSample: AudioSampleRecord? = null,
    val lastRendererInput: RendererInputRecord? = null,
    val lastAcceptedRendererInput: RendererInputRecord? = null,
    val decoderBootstrap: DecoderBootstrapRecord? = null,
    val rendererState: RendererStateRecord? = null,
    val audioRendererState: AudioRendererStateRecord? = null,
    val activationReapplyVerification: PlaybackActivationReapplyVerificationRecord? = null,
    val timelineProgressRecovery: PlaybackTimelineProgressRecoveryRecord? = null,
    val deliveryContinuity: PlaybackDeliveryContinuityObservation? = null,
    val timelineControlState: PlaybackTimelineControlStateRecord? = null,
    val cleanupState: PlaybackCleanupStateRecord? = null,
    val realityKitBinding: RealityKitBindingRecord? = null,
    val presentationBinding: PresentationBindingRecord? = null,
    val presentationState: PresentationStateRecord? = null,
    val sourceReadObservation: PlaybackSourceReadObservation? = null,
    val platform: String? = null,
    val ffmpegBuildConfiguration: String? = null,
    val hardwareDisplayFacts: FactAvailability = FactAvailability.NOT_AVAILABLE,
    val evidenceCorrelationIDs: List<String> = emptyList(),
    val streamEpoch: Long = 0L,
    val formatRevision: Long = 0L,
    val sampleCount: Long = 0L,
    val audioSampleBufferCount: Long = 0L,
    val acceptedRendererInputCount: Long = 0L,
    val backpressureCount: Long = 0L,
    val staleRejectionCount: Long = 0L,
    val lastError: String? = null
)

enum class PlaybackCleanupStep {
    VIDEO_PROVIDER_CANCELLED,
    AUDIO_PROVIDER_CANCELLED,
    AUDIO_RENDERER_FLUSHED,
    VIDEO_RENDERER_FLUSHED
}

enum class PlaybackDebugRecorderMode {
    ENABLED,
    DISABLED;

    companion object {
        const val VERIFICATION_DISABLE_ENVIRONMENT_KEY: String =
            "ENCHRON_VERIFICATION_DISABLE_PLAYBACK_DEBUG_RECORDER"

        fun fromEnvironment(environment: Map<String, String>): PlaybackDebugRecorderMode {
            return if (environment[VERIFICATION_DISABLE_ENVIRONMENT_KEY] == "1") {
                DISABLED
            } else {
                ENABLED
            }
        }
    }
}

class PlaybackDiagnosticsStore {
    private val lock = Any()
    private var currentSnapshot = PlaybackDebugSnapshotV1()
    private val sequenceCounter = AtomicLong(0L)
    private var timelineControlSequence = 0L
    private val observers = LinkedHashMap<String, (PlaybackDebugEvent) -> Unit>()
    private val eventFlow = MutableSharedFlow<PlaybackDebugEvent>(
        replay = 0,
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    @Volatile
    private var activeObserverCount = 0

    @Volatile
    private var eventFlowExposed = false

    val hasActiveListeners: Boolean
        get() = activeObserverCount > 0 || (eventFlowExposed && eventFlow.subscriptionCount.value > 0)

    fun snapshot(): PlaybackDebugSnapshotV1 {
        synchronized(lock) {
            return currentSnapshot.copy(generatedAtEpochMs = System.currentTimeMillis())
        }
    }

    fun events(): Flow<PlaybackDebugEvent> {
        eventFlowExposed = true
        return eventFlow.asSharedFlow()
    }

    fun emit(
        mediaSessionID: String? = null,
        node: PlaybackNode? = null,
        kind: String,
        outcome: NodeOutcome? = null,
        details: Map<String, String> = emptyMap()
    ): PlaybackDebugEvent? {
        if (!hasActiveListeners) {
            sequenceCounter.incrementAndGet()
            return null
        }
        val seq = sequenceCounter.incrementAndGet()
        val event = PlaybackDebugEvent(
            schemaVersion = 1,
            sequenceNumber = seq,
            timestampEpochMs = System.currentTimeMillis(),
            mediaSessionID = mediaSessionID,
            node = node,
            kind = kind,
            outcome = outcome,
            details = details
        )
        val snapshotObservers: List<(PlaybackDebugEvent) -> Unit> = synchronized(lock) {
            if (observers.isEmpty()) emptyList() else ArrayList(observers.values)
        }
        eventFlow.tryEmit(event)
        for (observer in snapshotObservers) {
            observer(event)
        }
        return event
    }

    inline fun emitIfObserved(
        mediaSessionID: String? = null,
        node: PlaybackNode? = null,
        kind: String,
        outcome: NodeOutcome? = null,
        detailsProvider: () -> Map<String, String>
    ): PlaybackDebugEvent? {
        if (!hasActiveListeners) {
            recordUnobservedEmit()
            return null
        }
        return emit(
            mediaSessionID = mediaSessionID,
            node = node,
            kind = kind,
            outcome = outcome,
            details = detailsProvider()
        )
    }

    fun recordUnobservedEmit(): Long = sequenceCounter.incrementAndGet()

    fun currentSequenceNumber(): Long = sequenceCounter.get()

    fun addEventObserver(observer: (PlaybackDebugEvent) -> Unit): String {
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            observers[id] = observer
            activeObserverCount = observers.size
        }
        return id
    }

    fun removeEventObserver(id: String) {
        synchronized(lock) {
            observers.remove(id)
            activeObserverCount = observers.size
        }
    }

    fun recordSession(session: MediaSessionRecord?) {
        synchronized(lock) {
            currentSnapshot = if (session != null) {
                currentSnapshot.copy(
                    mediaSession = MediaSessionDebugSummary.from(session),
                    lifecycle = session.lifecycle
                )
            } else {
                currentSnapshot.copy(
                    lastMediaSession = currentSnapshot.mediaSession,
                    mediaSession = null,
                    lifecycle = PlaybackLifecycle.IDLE
                )
            }
        }
    }

    fun recordReadinessState(state: PlaybackReadinessState) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(readinessState = state.rawValue) }
    }

    fun recordProviderOpen(record: ProviderOpenSnapshot) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(providerOpen = record) }
    }

    fun recordOpenRejection(record: OpenRejectionRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(lastOpenRejection = record) }
    }

    fun recordControlRejection(record: ControlRejectionRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(lastControlRejection = record) }
    }

    fun recordFailure(record: PlaybackFailureRecord, recordsLastError: Boolean = true) {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                lastFailure = record,
                lastError = if (recordsLastError) record.message else currentSnapshot.lastError
            )
        }
    }

    fun recordOperation(record: PlaybackOperationRecord) {
        synchronized(lock) {
            currentSnapshot = if (record.state == PlaybackOperationState.RUNNING) {
                currentSnapshot.copy(currentOperation = record)
            } else {
                val clearedCurrent = if (currentSnapshot.currentOperation?.operationID == record.operationID) {
                    null
                } else {
                    currentSnapshot.currentOperation
                }
                val updatedOpen = if (record.kind == PlaybackOperationKind.OPEN) {
                    record
                } else {
                    currentSnapshot.lastOpenOperation
                }
                currentSnapshot.copy(
                    currentOperation = clearedCurrent,
                    lastCompletedOperation = record,
                    lastOpenOperation = updatedOpen
                )
            }
        }
    }

    fun recordVideoTrack(record: VideoTrackRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(videoTrack = record) }
    }

    fun recordAudioTrack(record: AudioTrackRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(audioTrack = record) }
    }

    fun recordAvailableAudioTracks(tracks: List<PlaybackAudioTrack>) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(availableAudioTracks = tracks) }
    }

    fun recordSubtitleState(record: SubtitleStateRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(subtitleState = record) }
    }

    fun recordMediaEvent(record: MediaEventRecord) {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                lastMediaEvent = record,
                streamEpoch = record.streamEpoch,
                formatRevision = record.formatRevision
            )
        }
    }

    fun recordVideoSample(record: VideoSampleRecord) {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                lastVideoSample = record,
                streamEpoch = record.streamEpoch,
                formatRevision = record.formatRevision,
                sampleCount = currentSnapshot.sampleCount + 1L
            )
        }
    }

    fun recordAudioSample(record: AudioSampleRecord) {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                lastAudioSample = record,
                audioSampleBufferCount = currentSnapshot.audioSampleBufferCount + 1L
            )
        }
    }

    fun recordRendererInput(record: RendererInputRecord) {
        synchronized(lock) {
            currentSnapshot = when (record.outcome) {
                RendererInputOutcome.ACCEPTED -> currentSnapshot.copy(
                    lastRendererInput = record,
                    lastAcceptedRendererInput = record,
                    acceptedRendererInputCount = currentSnapshot.acceptedRendererInputCount + 1L
                )
                RendererInputOutcome.DEFERRED_BY_BACKPRESSURE -> currentSnapshot.copy(
                    lastRendererInput = record,
                    backpressureCount = currentSnapshot.backpressureCount + 1L
                )
                RendererInputOutcome.REJECTED_AS_STALE -> currentSnapshot.copy(
                    lastRendererInput = record,
                    staleRejectionCount = currentSnapshot.staleRejectionCount + 1L
                )
                RendererInputOutcome.FAILED -> currentSnapshot.copy(lastRendererInput = record)
            }
        }
    }

    fun recordDecoderBootstrap(record: DecoderBootstrapRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(decoderBootstrap = record) }
    }

    fun recordRendererState(record: RendererStateRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(rendererState = record) }
    }

    fun recordAudioRendererState(record: AudioRendererStateRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(audioRendererState = record) }
    }

    fun recordActivationReapplyVerification(record: PlaybackActivationReapplyVerificationRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(activationReapplyVerification = record) }
    }

    fun recordTimelineProgressRecovery(record: PlaybackTimelineProgressRecoveryRecord) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(timelineProgressRecovery = record) }
    }

    fun recordDeliveryContinuity(observation: PlaybackDeliveryContinuityObservation) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(deliveryContinuity = observation) }
    }

    fun recordTimelineControlState(refreshedState: PlaybackTimelineControlStateRecord) {
        synchronized(lock) { refreshTimelineControlStateLocked(refreshedState) }
    }

    fun beginTimelineRateActivation(
        reason: PlaybackTimelineControlReason,
        mediaTimeSeconds: Double?,
        hostTimeSeconds: Double?,
        currentVideoDeliveryGeneration: Long,
        capturedVideoDeliveryGeneration: Long?,
        currentState: PlaybackTimelineControlStateRecord
    ): Long {
        synchronized(lock) {
            timelineControlSequence += 1L
            refreshTimelineControlStateLocked(currentState)
            val existing = currentSnapshot.timelineControlState
            if (existing != null) {
                currentSnapshot = currentSnapshot.copy(
                    timelineControlState = existing.copy(
                        lastRateActivation = PlaybackTimelineRateActivationRecord(
                            reason = reason,
                            mediaTimeSeconds = mediaTimeSeconds,
                            hostTimeSeconds = hostTimeSeconds,
                            sequence = timelineControlSequence,
                            synchronousApplicationReturned = false,
                            currentVideoDeliveryGeneration = currentVideoDeliveryGeneration,
                            capturedVideoDeliveryGeneration = capturedVideoDeliveryGeneration
                        )
                    )
                )
            }
            return timelineControlSequence
        }
    }

    fun recordTimelineRateActivationReturned(sequence: Long) {
        synchronized(lock) {
            val state = currentSnapshot.timelineControlState ?: return
            val activation = state.lastRateActivation ?: return
            if (activation.sequence != sequence) return
            currentSnapshot = currentSnapshot.copy(
                timelineControlState = state.copy(
                    lastRateActivation = activation.copy(synchronousApplicationReturned = true)
                )
            )
        }
    }

    fun recordTimelineStop(
        reason: PlaybackTimelineControlReason,
        mediaTimeSeconds: Double?,
        currentVideoDeliveryGeneration: Long,
        capturedVideoDeliveryGeneration: Long?,
        currentState: PlaybackTimelineControlStateRecord
    ) {
        synchronized(lock) {
            timelineControlSequence += 1L
            refreshTimelineControlStateLocked(currentState)
            val existing = currentSnapshot.timelineControlState ?: return
            currentSnapshot = currentSnapshot.copy(
                timelineControlState = existing.copy(
                    lastStop = PlaybackTimelineStopRecord(
                        reason = reason,
                        mediaTimeSeconds = mediaTimeSeconds,
                        sequence = timelineControlSequence,
                        currentVideoDeliveryGeneration = currentVideoDeliveryGeneration,
                        capturedVideoDeliveryGeneration = capturedVideoDeliveryGeneration
                    )
                )
            )
        }
    }

    fun recordCleanupStep(step: PlaybackCleanupStep) {
        synchronized(lock) {
            val base = currentSnapshot.cleanupState ?: PlaybackCleanupStateRecord()
            val updated = when (step) {
                PlaybackCleanupStep.VIDEO_PROVIDER_CANCELLED -> base.copy(videoProviderCancelled = true)
                PlaybackCleanupStep.AUDIO_PROVIDER_CANCELLED -> base.copy(audioProviderCancelled = true)
                PlaybackCleanupStep.AUDIO_RENDERER_FLUSHED -> base.copy(audioRendererFlushed = true)
                PlaybackCleanupStep.VIDEO_RENDERER_FLUSHED -> base.copy(videoRendererFlushed = true)
            }
            currentSnapshot = currentSnapshot.copy(cleanupState = updated)
        }
    }

    fun recordRealityKitBinding(record: RealityKitBindingRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(realityKitBinding = record) }
    }

    fun recordPresentationBinding(record: PresentationBindingRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(presentationBinding = record) }
    }

    fun recordPresentationState(record: PresentationStateRecord?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(presentationState = record) }
    }

    fun recordSourceReadObservation(observation: PlaybackSourceReadObservation?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(sourceReadObservation = observation) }
    }

    fun recordPlatform(
        platform: String,
        hardwareDisplayFacts: FactAvailability,
        ffmpegBuildConfiguration: String = DEFAULT_FFMPEG_BUILD_CONFIGURATION
    ) {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                platform = platform,
                ffmpegBuildConfiguration = ffmpegBuildConfiguration,
                hardwareDisplayFacts = hardwareDisplayFacts
            )
        }
    }

    fun recordError(message: String?) {
        synchronized(lock) { currentSnapshot = currentSnapshot.copy(lastError = message) }
    }

    fun recordStaleRejection() {
        synchronized(lock) {
            currentSnapshot = currentSnapshot.copy(
                staleRejectionCount = currentSnapshot.staleRejectionCount + 1L
            )
        }
    }

    fun reset() {
        synchronized(lock) { currentSnapshot = PlaybackDebugSnapshotV1() }
    }

    private fun refreshTimelineControlStateLocked(refreshedState: PlaybackTimelineControlStateRecord) {
        val prev = currentSnapshot.timelineControlState
        currentSnapshot = currentSnapshot.copy(
            timelineControlState = refreshedState.copy(
                lastRateActivation = prev?.lastRateActivation,
                lastStop = prev?.lastStop
            )
        )
    }

    companion object {
        const val DEFAULT_FFMPEG_BUILD_CONFIGURATION: String = "--enable-zlib --enable-demuxer=matroska"

        val JSON: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }
}
