package com.xiongzhipeng.enchron.playbackcore

import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class MeteredMediaByteSource(
    private val delegate: MediaByteSource,
    private val clockNanos: () -> Long = { System.nanoTime() }
) : MediaByteSource {
    private data class ReadSample(val finishedNanos: Long, val bytes: Long)

    private val lock = Any()
    private val samples = ArrayDeque<ReadSample>()
    private var windowBytes: Long = 0L
    private var firstSampleNanos: Long = 0L
    private val hasReadActivity = AtomicBoolean(false)
    private val inFlightStartNanos = AtomicLong(0L)

    override val identifier: String
        get() = delegate.identifier

    override val declaredLength: Long?
        get() = delegate.declaredLength

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        hasReadActivity.set(true)
        val started = clockNanos()
        inFlightStartNanos.compareAndSet(0L, started)
        return try {
            val read = delegate.readAt(offset, buffer, bufferOffset, length)
            if (read > 0) {
                recordBytes(clockNanos(), read.toLong())
            }
            read
        } finally {
            inFlightStartNanos.set(0L)
        }
    }

    override fun onSeek() {
        delegate.onSeek()
    }

    override fun cancel() {
        inFlightStartNanos.set(0L)
        delegate.cancel()
    }

    override fun finishContainerIndexOpen() {
        delegate.finishContainerIndexOpen()
    }

    override fun discardContainerIndexOpen() {
        delegate.discardContainerIndexOpen()
    }

    override fun close() {
        inFlightStartNanos.set(0L)
        delegate.close()
    }

    fun pendingReadSeconds(): Double {
        val started = inFlightStartNanos.get()
        if (started <= 0L) return 0.0
        val elapsedNanos = (clockNanos() - started).coerceAtLeast(0L)
        return elapsedNanos / 1_000_000_000.0
    }

    fun bytesPerSecond(): Long? {
        val now = clockNanos()
        synchronized(lock) {
            pruneLocked(now)
            if (samples.isEmpty()) {
                return if (hasReadActivity.get()) 0L else null
            }
            val oldest = samples.first().finishedNanos
            val spanNanos = (now - minOf(oldest, firstSampleNanos.takeIf { it > 0L } ?: oldest))
                .coerceIn(MIN_WINDOW_NANOS, WINDOW_NANOS)
            val seconds = spanNanos / 1_000_000_000.0
            return (windowBytes.toDouble() / seconds).toLong().coerceAtLeast(0L)
        }
    }

    private fun recordBytes(finishedNanos: Long, bytes: Long) {
        synchronized(lock) {
            if (firstSampleNanos == 0L) {
                firstSampleNanos = finishedNanos
            }
            samples.addLast(ReadSample(finishedNanos, bytes))
            windowBytes += bytes
            pruneLocked(finishedNanos)
        }
    }

    private fun pruneLocked(nowNanos: Long) {
        val cutoff = nowNanos - WINDOW_NANOS
        while (samples.isNotEmpty() && samples.first().finishedNanos < cutoff) {
            val removed = samples.removeFirst()
            windowBytes = (windowBytes - removed.bytes).coerceAtLeast(0L)
        }
        if (samples.isNotEmpty()) {
            firstSampleNanos = samples.first().finishedNanos
        }
    }

    private companion object {
        const val WINDOW_NANOS: Long = 2_000_000_000L
        const val MIN_WINDOW_NANOS: Long = 250_000_000L
    }
}

data class ResolvedSeekPlan(
    val enterEnded: Boolean,
    val clampedTargetUs: Long,
    val shouldPause: Boolean,
    val resumeAudioAfterSeek: Boolean
)

object PlaybackPipelineTransitionPolicy {
    const val EOF_AUDIO_MARGIN_US: Long = 1_000_000L
    const val EOF_DRAIN_TICK_LIMIT: Int = 4
    const val STARVATION_LAG_MS: Long = 1_000L
    const val STARVATION_LAG_EXIT_MS: Long = 350L
    const val STARVATION_LAG_CONFIRM_FRAME_MS: Long = 400L
    const val STARVATION_PENDING_READ_SECONDS: Double = 1.5
    const val STARVATION_PENDING_READ_EXIT_SECONDS: Double = 0.25
    const val STARVATION_FRAME_STALL_MS: Long = 1_000L
    const val STARVATION_FRAME_RECOVER_MS: Long = 350L
    const val STARVATION_RECOVERY_MIN_FRAMES: Long = 2L
    const val ENDED_FRAME_REFRESH_MARGIN_US: Long = 500_000L

    fun resolveSeek(
        targetUs: Long,
        durationUs: Long,
        currentStatus: PlaybackPipelineStatus,
        currentlyPaused: Boolean,
        pauseAfterSeek: Boolean,
        afterBehavior: PlaybackSeekAfterBehavior?
    ): ResolvedSeekPlan {
        val effective = afterBehavior ?: if (pauseAfterSeek) {
            PlaybackSeekAfterBehavior.PAUSE
        } else {
            PlaybackSeekAfterBehavior.PRESERVE
        }
        if (effective == PlaybackSeekAfterBehavior.END || (durationUs > 0L && targetUs >= durationUs)) {
            val endUs = if (durationUs > 0L) durationUs else targetUs.coerceAtLeast(0L)
            return ResolvedSeekPlan(
                enterEnded = true,
                clampedTargetUs = endUs,
                shouldPause = true,
                resumeAudioAfterSeek = false
            )
        }
        val clamped = if (durationUs > 0L) {
            targetUs.coerceIn(0L, durationUs)
        } else {
            targetUs.coerceAtLeast(0L)
        }
        val shouldPause = when (effective) {
            PlaybackSeekAfterBehavior.PLAY -> false
            PlaybackSeekAfterBehavior.PAUSE -> true
            PlaybackSeekAfterBehavior.PRESERVE -> currentlyPaused || currentStatus == PlaybackPipelineStatus.ENDED
            PlaybackSeekAfterBehavior.END -> true
        }
        val wasPausedOrEnded = currentlyPaused || currentStatus == PlaybackPipelineStatus.ENDED
        return ResolvedSeekPlan(
            enterEnded = false,
            clampedTargetUs = clamped,
            shouldPause = shouldPause,
            resumeAudioAfterSeek = !shouldPause && wasPausedOrEnded
        )
    }

    fun shouldEnterNaturalEndAfterVideoEof(
        selectedAudioStreamIndex: Int,
        audioEofReached: Boolean,
        audioClockUs: Long,
        durationUs: Long,
        videoEofDrainTicks: Int
    ): Boolean {
        if (selectedAudioStreamIndex < 0) return true
        if (audioEofReached) return true
        if (durationUs > 0L && audioClockUs >= durationUs - EOF_AUDIO_MARGIN_US) return true
        return videoEofDrainTicks >= EOF_DRAIN_TICK_LIMIT
    }

    fun shouldEnterStarved(
        status: PlaybackPipelineStatus,
        isPaused: Boolean,
        isOpening: Boolean,
        isSeekInProgress: Boolean,
        deliveryLagMs: Long,
        pendingReadSeconds: Double,
        hasVideo: Boolean,
        decodedVideoFrames: Long,
        millisSinceLastVideoFrame: Long
    ): Boolean {
        if (isPaused || isOpening || isSeekInProgress) return false
        if (status != PlaybackPipelineStatus.RUNNING) return false
        if (hasVideo) {
            if (decodedVideoFrames <= 0L) return false
            if (millisSinceLastVideoFrame >= STARVATION_FRAME_STALL_MS) return true
            return deliveryLagMs >= STARVATION_LAG_MS &&
                (millisSinceLastVideoFrame >= STARVATION_LAG_CONFIRM_FRAME_MS ||
                    pendingReadSeconds >= STARVATION_PENDING_READ_SECONDS)
        }
        return deliveryLagMs >= STARVATION_LAG_MS ||
            pendingReadSeconds >= STARVATION_PENDING_READ_SECONDS
    }

    fun shouldExitStarved(
        status: PlaybackPipelineStatus,
        isPaused: Boolean,
        deliveryLagMs: Long,
        pendingReadSeconds: Double,
        hasVideo: Boolean,
        decodedVideoFrames: Long,
        starvedBaselineDecodedFrames: Long,
        millisSinceLastVideoFrame: Long
    ): Boolean {
        if (isPaused || status != PlaybackPipelineStatus.STARVED) return false
        if (hasVideo) {
            val advancedFrames = decodedVideoFrames - starvedBaselineDecodedFrames
            return advancedFrames >= STARVATION_RECOVERY_MIN_FRAMES &&
                millisSinceLastVideoFrame < STARVATION_FRAME_RECOVER_MS &&
                deliveryLagMs < STARVATION_LAG_EXIT_MS
        }
        return deliveryLagMs < STARVATION_LAG_EXIT_MS &&
            pendingReadSeconds < STARVATION_PENDING_READ_EXIT_SECONDS
    }

    fun shouldFlushBeforeSurfaceSwitch(
        isPaused: Boolean,
        status: PlaybackPipelineStatus
    ): Boolean {
        return isPaused && (status == PlaybackPipelineStatus.PAUSED || status == PlaybackPipelineStatus.ENDED)
    }

    fun shouldRequestPausedFrameRefresh(
        isPaused: Boolean,
        status: PlaybackPipelineStatus,
        hasVideoStream: Boolean,
        isDecoderConfigured: Boolean
    ): Boolean {
        if (!hasVideoStream || !isDecoderConfigured) return false
        return isPaused && (status == PlaybackPipelineStatus.PAUSED || status == PlaybackPipelineStatus.ENDED)
    }

    fun resolvePausedRefreshTargetUs(
        displayedPtsUs: Long,
        positionUs: Long,
        durationUs: Long = 0L,
        status: PlaybackPipelineStatus = PlaybackPipelineStatus.PAUSED
    ): Long {
        val raw = (displayedPtsUs.takeIf { it > 0L } ?: positionUs).coerceAtLeast(0L)
        if (status == PlaybackPipelineStatus.ENDED && durationUs > 0L) {
            val safeEnd = (durationUs - ENDED_FRAME_REFRESH_MARGIN_US).coerceAtLeast(0L)
            return minOf(raw, safeEnd)
        }
        return raw
    }
}
