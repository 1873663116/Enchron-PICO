package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

object RendererLeadBudget {
    enum class MemoryPressure {
        NORMAL,
        WARNING,
        CRITICAL
    }

    const val SCHEDULING_SLACK_FRAMES: Int = 2
    const val MINIMUM_OUTPUT_LAG_FRAMES: Int = 2
    const val LOCAL_MAXIMUM_FRAMES: Int = 32
    const val REMOTE_MAXIMUM_FRAMES: Int = 48
    const val RAMP_SECONDS: Double = 1.5
    const val WARNING_CEILING_FRAMES: Int = 24
    const val CRITICAL_CEILING_FRAMES: Int = 16

    private val overrideLock = Any()
    private var fixedFramesOverrideValue: Int? = null

    fun setFixedFramesOverride(frames: Int?) {
        synchronized(overrideLock) {
            fixedFramesOverrideValue = frames?.let { max(1, it) }
        }
    }

    fun currentFixedFramesOverride(): Int? = synchronized(overrideLock) { fixedFramesOverrideValue }

    fun outputLagFrames(reorderDepth: Int): Int = max(reorderDepth, MINIMUM_OUTPUT_LAG_FRAMES)

    fun floorFrames(reorderDepth: Int): Int = outputLagFrames(reorderDepth) + SCHEDULING_SLACK_FRAMES

    fun maximumFrames(isRemoteSource: Boolean): Int {
        return if (isRemoteSource) REMOTE_MAXIMUM_FRAMES else LOCAL_MAXIMUM_FRAMES
    }

    fun ceilingFrames(
        reorderDepth: Int,
        isRemoteSource: Boolean,
        memoryPressure: MemoryPressure
    ): Int {
        val floor = floorFrames(reorderDepth)
        val sourceCeiling = max(floor, maximumFrames(isRemoteSource))
        val step = when (memoryPressure) {
            MemoryPressure.NORMAL -> sourceCeiling
            MemoryPressure.WARNING -> max(WARNING_CEILING_FRAMES, floor)
            MemoryPressure.CRITICAL -> max(CRITICAL_CEILING_FRAMES, floor)
        }
        return min(sourceCeiling, step)
    }

    fun frames(
        reorderDepth: Int,
        isRemoteSource: Boolean,
        secondsSinceDeliveryStart: Double?,
        memoryPressure: MemoryPressure
    ): Int {
        currentFixedFramesOverride()?.let { return it }
        val floor = floorFrames(reorderDepth)
        val ceiling = ceilingFrames(reorderDepth, isRemoteSource, memoryPressure)
        if (secondsSinceDeliveryStart == null || !secondsSinceDeliveryStart.isFinite() || secondsSinceDeliveryStart <= 0.0) {
            return floor
        }
        val progress = min(1.0, secondsSinceDeliveryStart / RAMP_SECONDS)
        return floor + floor((ceiling - floor).toDouble() * progress).toInt()
    }
}

class RendererFramesInFlight(initialCapacity: Int = 64) {
    private var heap = DoubleArray(max(8, initialCapacity))
    private var countValue = 0

    val size: Int
        get() = countValue

    fun record(presentationEnd: Double) {
        if (!presentationEnd.isFinite()) return
        if (countValue == heap.size) {
            heap = heap.copyOf(heap.size * 2)
        }
        var index = countValue
        countValue += 1
        while (index > 0) {
            val parent = (index - 1) ushr 1
            val parentValue = heap[parent]
            if (parentValue <= presentationEnd) break
            heap[index] = parentValue
            index = parent
        }
        heap[index] = presentationEnd
    }

    fun count(timelineSeconds: Double): Int {
        while (countValue > 0 && heap[0] <= timelineSeconds) {
            popMin()
        }
        return countValue
    }

    fun earliestRetirement(): Double? {
        return if (countValue > 0) heap[0] else null
    }

    fun removeAll() {
        countValue = 0
    }

    private fun popMin() {
        countValue -= 1
        if (countValue == 0) return
        val last = heap[countValue]
        var index = 0
        val count = countValue
        while (true) {
            val left = (index shl 1) + 1
            if (left >= count) break
            val right = left + 1
            val smallest = if (right < count && heap[right] < heap[left]) right else left
            val smallestValue = heap[smallest]
            if (last <= smallestValue) break
            heap[index] = smallestValue
            index = smallest
        }
        heap[index] = last
    }
}

data class PlaybackPrerollRequirement(
    val timelineStartSeconds: Double,
    val videoEndSeconds: Double,
    val audioEndSeconds: Double
)

object PlaybackBufferingPolicy {
    const val SEEK_AUDIO_LEAD_SECONDS: Double = 0.2
    const val DELIVERY_LAG_RECOVERY_TRIGGER_SECONDS: Double = 0.5
    const val DELIVERY_LAG_RECOVERY_LEAD_SECONDS: Double = 1.0
    const val END_OF_MEDIA_TOLERANCE_SECONDS: Double = 1.0
    const val OPPORTUNISTIC_AUDIO_MAXIMUM_LEAD_SECONDS: Double = 6.0
    const val AUDIO_PREROLL_TIMEOUT_MS: Long = 5_000L
    const val AUDIO_PREROLL_POLL_INTERVAL_MS: Long = 5L
    const val SEEK_PROGRESS_STALL_TIMEOUT_MS: Long = 5_000L
    const val TRANSPORT_BOUND_STALL_LIMIT_MS: Long = 120_000L
    const val PENDING_READ_POLL_INTERVAL_MS: Long = 1_000L
    const val RENDERER_FLUSH_PROBE_BUDGET_MS: Long = 250L

    @Volatile
    var stallLimitOverrideMs: Long? = null

    val effectiveStallLimitMs: Long
        get() = stallLimitOverrideMs ?: TRANSPORT_BOUND_STALL_LIMIT_MS

    fun seekRequirement(
        targetSeconds: Double,
        durationSeconds: Double
    ): PlaybackPrerollRequirement {
        return PlaybackPrerollRequirement(
            timelineStartSeconds = targetSeconds,
            videoEndSeconds = targetSeconds,
            audioEndSeconds = clampedEnd(targetSeconds, SEEK_AUDIO_LEAD_SECONDS, durationSeconds)
        )
    }

    fun deliveryLagRecoveryRequirement(
        timelineSeconds: Double,
        durationSeconds: Double,
        leadFrames: Int,
        nominalFrameRate: Double
    ): PlaybackPrerollRequirement {
        var videoLeadSeconds = DELIVERY_LAG_RECOVERY_LEAD_SECONDS
        if (nominalFrameRate > 0.0 && leadFrames > 1) {
            videoLeadSeconds = min(videoLeadSeconds, (leadFrames - 1).toDouble() / nominalFrameRate)
        }
        return PlaybackPrerollRequirement(
            timelineStartSeconds = timelineSeconds,
            videoEndSeconds = clampedEnd(timelineSeconds, videoLeadSeconds, durationSeconds),
            audioEndSeconds = clampedEnd(timelineSeconds, DELIVERY_LAG_RECOVERY_LEAD_SECONDS, durationSeconds)
        )
    }

    private fun clampedEnd(
        startSeconds: Double,
        leadSeconds: Double,
        durationSeconds: Double
    ): Double {
        val unbounded = startSeconds + leadSeconds
        return if (durationSeconds.isFinite() && durationSeconds > 0.0) {
            min(unbounded, durationSeconds)
        } else {
            unbounded
        }
    }
}

sealed class PlaybackDemuxBufferPreference {
    data object None : PlaybackDemuxBufferPreference()
    data object Automatic : PlaybackDemuxBufferPreference()
    data class Bytes(val byteLimit: Long) : PlaybackDemuxBufferPreference()
}

sealed class PlaybackSourceTransport {
    data object LocalFile : PlaybackSourceTransport()
    data class RemoteByteStream(val buffering: PlaybackDemuxBufferPreference) : PlaybackSourceTransport()

    val isRemote: Boolean
        get() = this is RemoteByteStream

    val bufferPreference: PlaybackDemuxBufferPreference
        get() = when (this) {
            LocalFile -> PlaybackDemuxBufferPreference.None
            is RemoteByteStream -> buffering
        }
}

@Serializable
enum class PlaybackDemuxBufferMode(val rawValue: String) {
    @SerialName("none")
    NONE("none"),

    @SerialName("automatic")
    AUTOMATIC("automatic"),

    @SerialName("bytes")
    BYTES("bytes")
}

data class PlaybackDemuxBufferConfiguration(
    val mode: PlaybackDemuxBufferMode,
    val forwardByteLimit: Long,
    val backwardByteLimit: Long,
    val targetDurationSeconds: Double
) {
    companion object {
        const val DEFAULT_FORWARD_BYTE_LIMIT: Long = 150L * 1024L * 1024L
        const val DEFAULT_BACKWARD_BYTE_LIMIT: Long = 50L * 1024L * 1024L
        const val DEFAULT_NON_CACHE_TARGET_SECONDS: Double = 1.0
        const val UNCAPPED_CACHE_TARGET_SECONDS: Double = 1_000.0 * 60.0 * 60.0
        val RECONNECT_BACKOFF_MS: LongArray = longArrayOf(250L, 500L, 1_000L)

        fun make(
            mode: PlaybackDemuxBufferMode,
            explicitForwardByteLimit: Long = 0L
        ): PlaybackDemuxBufferConfiguration {
            val forward = if (mode == PlaybackDemuxBufferMode.BYTES) {
                explicitForwardByteLimit
            } else {
                DEFAULT_FORWARD_BYTE_LIMIT
            }
            val targetSeconds = if (mode == PlaybackDemuxBufferMode.NONE) {
                DEFAULT_NON_CACHE_TARGET_SECONDS
            } else {
                UNCAPPED_CACHE_TARGET_SECONDS
            }
            return PlaybackDemuxBufferConfiguration(
                mode = mode,
                forwardByteLimit = forward,
                backwardByteLimit = DEFAULT_BACKWARD_BYTE_LIMIT,
                targetDurationSeconds = targetSeconds
            )
        }

        fun playbackConfiguration(
            preference: PlaybackDemuxBufferPreference,
            environment: Map<String, String> = emptyMap()
        ): PlaybackDemuxBufferConfiguration {
            val base = when (preference) {
                PlaybackDemuxBufferPreference.None -> make(PlaybackDemuxBufferMode.NONE, 0L)
                PlaybackDemuxBufferPreference.Automatic -> make(PlaybackDemuxBufferMode.AUTOMATIC, 0L)
                is PlaybackDemuxBufferPreference.Bytes -> {
                    if (preference.byteLimit <= 0L) {
                        throw PlaybackDemuxBufferConfigurationError.InvalidExplicitByteLimit(preference.byteLimit)
                    }
                    make(PlaybackDemuxBufferMode.BYTES, preference.byteLimit)
                }
            }
            val forward = parsePositiveLongOverride(
                "ENCHRON_DEMUX_FORWARD_BUFFER_BYTES",
                environment,
                base.forwardByteLimit
            )
            val backward = parseNonNegativeLongOverride(
                "ENCHRON_DEMUX_BACKWARD_BUFFER_BYTES",
                environment,
                base.backwardByteLimit
            )
            val durationKey = if (base.mode == PlaybackDemuxBufferMode.NONE) {
                "ENCHRON_DEMUX_NON_CACHE_SECONDS"
            } else {
                "ENCHRON_DEMUX_CACHE_SECONDS"
            }
            val targetDuration = parsePositiveDoubleOverride(
                durationKey,
                environment,
                base.targetDurationSeconds
            )
            return base.copy(
                forwardByteLimit = forward,
                backwardByteLimit = backward,
                targetDurationSeconds = targetDuration
            )
        }

        private fun parsePositiveLongOverride(
            name: String,
            environment: Map<String, String>,
            fallback: Long
        ): Long {
            val raw = environment[name] ?: return fallback
            val parsed = raw.toLongOrNull()
            if (parsed == null || parsed <= 0L) {
                throw PlaybackDemuxBufferConfigurationError.InvalidOverride(name, raw)
            }
            return parsed
        }

        private fun parseNonNegativeLongOverride(
            name: String,
            environment: Map<String, String>,
            fallback: Long
        ): Long {
            val raw = environment[name] ?: return fallback
            val parsed = raw.toLongOrNull()
            if (parsed == null || parsed < 0L) {
                throw PlaybackDemuxBufferConfigurationError.InvalidOverride(name, raw)
            }
            return parsed
        }

        private fun parsePositiveDoubleOverride(
            name: String,
            environment: Map<String, String>,
            fallback: Double
        ): Double {
            val raw = environment[name] ?: return fallback
            val parsed = raw.toDoubleOrNull()
            if (parsed == null || !parsed.isFinite() || parsed <= 0.0) {
                throw PlaybackDemuxBufferConfigurationError.InvalidOverride(name, raw)
            }
            return parsed
        }
    }
}

@Serializable
data class PlaybackDemuxBufferDiagnostics(
    val mode: PlaybackDemuxBufferMode,
    val bufferedDurationSeconds: Double,
    val targetDurationSeconds: Double,
    val forwardBufferedBytes: Long,
    val forwardLimitBytes: Long,
    val auxiliaryBufferedBytes: Long,
    val backwardBufferedBytes: Long,
    val backwardLimitBytes: Long,
    val reconnectAttemptCount: Int,
    val subscriberCount: Int,
    val readFrameCount: Long
)
