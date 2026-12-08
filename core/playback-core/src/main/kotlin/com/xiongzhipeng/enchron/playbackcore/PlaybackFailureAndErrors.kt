package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
enum class PlaybackCoreActiveFailureCause(val rawValue: String) {
    @SerialName("connectionInterrupted")
    CONNECTION_INTERRUPTED("connectionInterrupted"),

    @SerialName("sourceFileMissing")
    SOURCE_FILE_MISSING("sourceFileMissing"),

    @SerialName("sourceAccessDenied")
    SOURCE_ACCESS_DENIED("sourceAccessDenied"),

    @SerialName("mediaDataCorrupt")
    MEDIA_DATA_CORRUPT("mediaDataCorrupt"),

    @SerialName("rendererRequiresFlush")
    RENDERER_REQUIRES_FLUSH("rendererRequiresFlush"),

    @SerialName("mediaServicesReset")
    MEDIA_SERVICES_RESET("mediaServicesReset"),

    @SerialName("rendererFailed")
    RENDERER_FAILED("rendererFailed")
}

sealed class PlaybackCoreActiveFailureContext {
    data class SourceRead(val cause: PlaybackCoreActiveFailureCause?) : PlaybackCoreActiveFailureContext()
    data class Decoder(val cause: PlaybackCoreActiveFailureCause) : PlaybackCoreActiveFailureContext()
}

enum class FFmpegBridgeActiveFailureCause {
    NONE,
    CONNECTION_INTERRUPTED,
    SOURCE_FILE_MISSING,
    SOURCE_ACCESS_DENIED,
    MEDIA_DATA_CORRUPT
}

data class PlaybackProviderError(
    val activeFailureCause: PlaybackCoreActiveFailureCause?,
    override val message: String
) : Exception(message) {
    companion object {
        fun fromBridgeCause(
            bridgeCause: FFmpegBridgeActiveFailureCause,
            message: String
        ): PlaybackProviderError? {
            val mapped = when (bridgeCause) {
                FFmpegBridgeActiveFailureCause.NONE -> return null
                FFmpegBridgeActiveFailureCause.CONNECTION_INTERRUPTED ->
                    PlaybackCoreActiveFailureCause.CONNECTION_INTERRUPTED
                FFmpegBridgeActiveFailureCause.SOURCE_FILE_MISSING ->
                    PlaybackCoreActiveFailureCause.SOURCE_FILE_MISSING
                FFmpegBridgeActiveFailureCause.SOURCE_ACCESS_DENIED ->
                    PlaybackCoreActiveFailureCause.SOURCE_ACCESS_DENIED
                FFmpegBridgeActiveFailureCause.MEDIA_DATA_CORRUPT ->
                    PlaybackCoreActiveFailureCause.MEDIA_DATA_CORRUPT
            }
            return PlaybackProviderError(mapped, message)
        }

        fun ffmpeg(message: String): PlaybackProviderError = PlaybackProviderError(null, message)
    }
}

enum class RendererFailureKind(val rawValue: String) {
    VIDEO("video"),
    AUDIO("audio")
}

data class RendererFailureFact(
    val rendererKind: RendererFailureKind,
    val errorType: String,
    val message: String,
    val requiresFlushToResumeDecoding: Boolean?
)

object RendererFailureClassifier {
    fun activeFailureCause(fact: RendererFailureFact): PlaybackCoreActiveFailureCause {
        if (fact.requiresFlushToResumeDecoding == true) {
            return PlaybackCoreActiveFailureCause.RENDERER_REQUIRES_FLUSH
        }
        val evidence = "${fact.errorType} ${fact.message}".lowercase(Locale.ROOT)
        val isReset = evidence.contains("mediaserviceswerereset") ||
            (evidence.contains("avfoundationerrordomain") && evidence.contains("-11819")) ||
            evidence.contains("mediaserver died") ||
            evidence.contains("error_reclaimed")
        return if (isReset) {
            PlaybackCoreActiveFailureCause.MEDIA_SERVICES_RESET
        } else {
            PlaybackCoreActiveFailureCause.RENDERER_FAILED
        }
    }
}

sealed class PlaybackDemuxBufferConfigurationError(message: String) : Exception(message) {
    data class InvalidExplicitByteLimit(val value: Long) :
        PlaybackDemuxBufferConfigurationError("The demux buffer byte limit must be positive, not $value.")

    data class InvalidOverride(val name: String, val value: String) :
        PlaybackDemuxBufferConfigurationError("The demux buffer override $name=$value is invalid.")
}

sealed class CorePlaybackError(message: String) : Exception(message) {
    data object NoPlayableMediaStream :
        CorePlaybackError("The selected source has no playable audio or video stream.")

    data class UnsupportedVideoEncoding(val codec: String, val bitsPerRawSample: Int) :
        CorePlaybackError("This file uses $codec at $bitsPerRawSample bits per sample, which this device cannot decode.")

    data class MediaInputTruncated(val deliveredEndSeconds: Double?, val declaredDurationSeconds: Double) :
        CorePlaybackError(
            "Media input ended at ${deliveredEndSeconds?.let { formatNumber(it) } ?: "unknown"} seconds, " +
                "before the declared duration of ${formatNumber(declaredDurationSeconds)} seconds."
        )

    data class AudioPrerollTimedOut(val seconds: Double) :
        CorePlaybackError("Audio did not preroll through the timeline start at $seconds seconds.")

    data class SourceStalled(val seconds: Double) :
        CorePlaybackError("The source stopped delivering data before $seconds seconds of playback.")

    data class FirstVideoFrameTimedOut(val seconds: Double, val rendererError: String?) :
        CorePlaybackError(
            if (!rendererError.isNullOrEmpty()) {
                rendererError
            } else {
                "No video frame was displayed within ${formatNumber(seconds)} seconds after playback started."
            }
        )

    data class VideoDecoderStalled(val attempts: Int) :
        CorePlaybackError("Video decoding produced no frames after $attempts recovery attempts.")

    data class SeekTimedOut(val seconds: Double) :
        CorePlaybackError("Seek to $seconds seconds did not reach renderer input coordination.")

    data class SeekSuperseded(val seconds: Double) :
        CorePlaybackError("Seek to $seconds seconds was superseded by a newer request.")

    data class StereoOverrideUnavailable(val layout: VideoStereoLayout?) :
        CorePlaybackError("Stereo layout ${layout?.wireValue ?: "source"} cannot be applied after the video input ended.")

    data class StereoOverrideTimedOut(val layout: VideoStereoLayout?) :
        CorePlaybackError("Stereo layout ${layout?.wireValue ?: "source"} did not reach renderer input coordination.")

    data class ProjectionOverrideUnavailable(val projection: VideoProjectionOverride?) :
        CorePlaybackError("Projection ${projection?.diagnosticLabel ?: "source"} cannot be applied after the video input ended.")

    data class ProjectionOverrideTimedOut(val projection: VideoProjectionOverride?) :
        CorePlaybackError("Projection ${projection?.diagnosticLabel ?: "source"} did not reach renderer input coordination.")

    data class FormatOverridesUnavailable(
        val stereo: VideoStereoLayout?,
        val projection: VideoProjectionOverride?
    ) : CorePlaybackError(
        "Media format ${stereo?.wireValue ?: "source"} / ${projection?.diagnosticLabel ?: "source"} cannot be applied after the video input ended."
    )

    data class FormatOverridesTimedOut(
        val stereo: VideoStereoLayout?,
        val projection: VideoProjectionOverride?
    ) : CorePlaybackError(
        "Media format ${stereo?.wireValue ?: "source"} / ${projection?.diagnosticLabel ?: "source"} did not reach renderer input coordination."
    )

    companion object {
        private fun formatNumber(value: Double): String {
            val formatted = String.format(Locale.US, "%.3f", value)
            return formatted.trimEnd('0').trimEnd('.')
        }
    }
}

sealed class PlaybackControlError(message: String) : Exception(message) {
    data object NoActiveMediaSession : PlaybackControlError("No active media session.")
    data object MediaSessionClosed : PlaybackControlError("Media session is closed.")
    data object OpenTerminatedByCleanup : PlaybackControlError("Open terminated by cleanup.")
    data object PresentationNotAttached : PlaybackControlError("Presentation is not attached.")
    data object TimelineNotReady : PlaybackControlError("Timeline is not ready.")
    data class OpenRejected(val rejection: OpenRejectionRecord) :
        PlaybackControlError("Open rejected: ${rejection.reason}")
    data class SeekSuperseded(val targetSeconds: Double) :
        PlaybackControlError("Seek to $targetSeconds seconds was superseded.")
    data class InvalidSeekTime(val requestedSeconds: Double) :
        PlaybackControlError("Invalid seek time: $requestedSeconds")
    data class InvalidRate(val rate: Float) :
        PlaybackControlError("Invalid playback rate: $rate")
    data class InvalidVolume(val volume: Float) :
        PlaybackControlError("Invalid volume: $volume")
    data class InvalidAudioTrack(val streamIndex: Int) :
        PlaybackControlError("Invalid audio track: $streamIndex")
    data class InvalidSubtitleTrack(val trackID: String) :
        PlaybackControlError("Invalid subtitle track: $trackID")
    data class UnsupportedVideoCodec(val codecName: String) :
        PlaybackControlError("Unsupported video codec: $codecName")
    data class ExternalSubtitleHasNoSupportedTracks(val displayName: String) :
        PlaybackControlError("External subtitle $displayName has no supported tracks.")
}

sealed class SubtitleProviderError(message: String) : Exception(message) {
    data class Open(val detail: String) : SubtitleProviderError("Open subtitle: $detail")
    data class Read(val detail: String) : SubtitleProviderError("Read subtitle: $detail")
    data object PreparationTimedOut : SubtitleProviderError("External subtitle preparation timed out.")
    data object EpochMoved : SubtitleProviderError("Subtitle demux source epoch moved.")
}

sealed class FFmpegDemuxSessionError(message: String) : Exception(message) {
    data object NotOpen : FFmpegDemuxSessionError("The shared FFmpeg source is not open")
    data object SourceChanged : FFmpegDemuxSessionError("The shared FFmpeg source cannot change while readers are attached")
    data class Open(val detail: String) : FFmpegDemuxSessionError("Open shared FFmpeg source: $detail")
    data class Seek(val detail: String) : FFmpegDemuxSessionError("Seek shared FFmpeg source: $detail")
    data object EpochMoved : FFmpegDemuxSessionError("The shared FFmpeg source epoch moved")
}

@Serializable
enum class PlaybackReadinessState(val rawValue: String) {
    @SerialName("loading")
    LOADING("loading"),

    @SerialName("playable")
    PLAYABLE("playable"),

    @SerialName("stalled")
    STALLED("stalled"),

    @SerialName("failed")
    FAILED("failed")
}

@Serializable
enum class PlaybackEndReason(val rawValue: String) {
    @SerialName("naturalCompletion")
    NATURAL_COMPLETION("naturalCompletion"),

    @SerialName("seekToEnd")
    SEEK_TO_END("seekToEnd")
}

data class PlaybackEndedContinuity(
    val reason: PlaybackEndReason,
    val logicalPositionSeconds: Double,
    val finalVideoPresentationTimeSeconds: Double
)

data class PlaybackEndReceipt(
    val reason: PlaybackEndReason,
    val deliveredEndSeconds: Double?,
    val provenance: Provenance
) {
    enum class Provenance {
        NATURAL_COMPLETION,
        SEEK_TO_END,
        RESTORED
    }

    companion object {
        fun completion(
            reason: PlaybackEndReason,
            deliveredEndSeconds: Double?,
            declaredDurationSeconds: Double?
        ): PlaybackEndReceipt? {
            if (declaredDurationSeconds != null &&
                declaredDurationSeconds.isFinite() &&
                declaredDurationSeconds > 0.0
            ) {
                if (deliveredEndSeconds == null ||
                    deliveredEndSeconds < declaredDurationSeconds - PlaybackBufferingPolicy.END_OF_MEDIA_TOLERANCE_SECONDS
                ) {
                    return null
                }
            }
            return PlaybackEndReceipt(
                reason = reason,
                deliveredEndSeconds = deliveredEndSeconds,
                provenance = if (reason == PlaybackEndReason.SEEK_TO_END) {
                    Provenance.SEEK_TO_END
                } else {
                    Provenance.NATURAL_COMPLETION
                }
            )
        }

        fun seekToEnd(endSeconds: Double): PlaybackEndReceipt {
            return PlaybackEndReceipt(
                reason = PlaybackEndReason.SEEK_TO_END,
                deliveredEndSeconds = endSeconds,
                provenance = Provenance.SEEK_TO_END
            )
        }

        fun restoring(continuity: PlaybackEndedContinuity): PlaybackEndReceipt {
            return PlaybackEndReceipt(
                reason = continuity.reason,
                deliveredEndSeconds = continuity.finalVideoPresentationTimeSeconds.takeIf { it.isFinite() },
                provenance = Provenance.RESTORED
            )
        }
    }
}

sealed class PlaybackEndClaim {
    data object Pending : PlaybackEndClaim()
    data class Completed(val receipt: PlaybackEndReceipt) : PlaybackEndClaim()
    data class Truncated(val deliveredEndSeconds: Double?, val declaredDurationSeconds: Double) : PlaybackEndClaim()
}

sealed class PlaybackStatus {
    data object Idle : PlaybackStatus()
    data object Loading : PlaybackStatus()
    data object Ready : PlaybackStatus()
    data object Playing : PlaybackStatus()
    data object Paused : PlaybackStatus()
    data class Ended(val receipt: PlaybackEndReceipt) : PlaybackStatus()
    data class Failed(val message: String) : PlaybackStatus()

    val label: String
        get() = when (this) {
            Idle -> "No video"
            Loading -> "Loading"
            Ready -> "Ready"
            Playing -> "Playing"
            Paused -> "Paused"
            is Ended -> "Ended"
            is Failed -> "Failed: $message"
        }
}

enum class PlaybackAfterSeekBehavior {
    PRESERVE_CURRENT_PAUSE_STATE,
    PLAY,
    PAUSE,
    END;

    val endsPlayback: Boolean
        get() = this == END

    fun resolvesStartsPaused(
        status: PlaybackStatus,
        wantsPlaybackStartOnReady: Boolean = false
    ): Boolean {
        return when (this) {
            PRESERVE_CURRENT_PAUSE_STATE -> when (status) {
                PlaybackStatus.Playing -> false
                PlaybackStatus.Ready -> !wantsPlaybackStartOnReady
                PlaybackStatus.Idle,
                PlaybackStatus.Loading,
                PlaybackStatus.Paused,
                is PlaybackStatus.Ended,
                is PlaybackStatus.Failed -> true
            }
            PLAY -> false
            PAUSE, END -> true
        }
    }
}

enum class PlaybackFrameStepDirection {
    FORWARD,
    BACKWARD
}

object RetiredVideoCodecPolicy {
    private val RETIRED_CODECS = setOf("vp9", "mpeg4")

    fun checkSupported(codecName: String, bitsPerRawSample: Int = 8) {
        val lower = codecName.lowercase(Locale.ROOT)
        if (lower in RETIRED_CODECS) {
            throw PlaybackControlError.UnsupportedVideoCodec(lower)
        }
        if (lower == "h264" && bitsPerRawSample > 8) {
            throw CorePlaybackError.UnsupportedVideoEncoding(lower, bitsPerRawSample)
        }
    }
}
