package com.xiongzhipeng.enchron.playbackcore

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.PlaybackParams
import com.pico.spatial.audio.SpatialAudioTrackExtension
import com.pico.spatial.core.ecs.Entity
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioMasterClock {
    private var baseMediaUs: Long = 0L
    private var baseMonoNs: Long = 0L
    private var paused: Boolean = true
    private var playbackRate: Float = 1.0f

    @Synchronized
    fun reset(positionUs: Long, startPaused: Boolean) {
        baseMediaUs = positionUs.coerceAtLeast(0L)
        baseMonoNs = System.nanoTime()
        paused = startPaused
    }

    @Synchronized
    fun setPaused(isPaused: Boolean) {
        if (paused == isPaused) return
        val now = currentPositionUs()
        baseMediaUs = now
        baseMonoNs = System.nanoTime()
        paused = isPaused
    }

    @Synchronized
    fun setPlaybackRate(rate: Float) {
        val clamped = rate.coerceIn(0.25f, 5.0f)
        val now = currentPositionUs()
        baseMediaUs = now
        baseMonoNs = System.nanoTime()
        playbackRate = clamped
    }

    @Synchronized
    fun anchorHardwareTimestamp(mediaPositionUs: Long, monoNs: Long) {
        baseMediaUs = mediaPositionUs.coerceAtLeast(0L)
        baseMonoNs = monoNs
    }

    @Synchronized
    fun currentPositionUs(nowMonoNs: Long = System.nanoTime()): Long {
        if (paused) return baseMediaUs
        val elapsedUs = ((nowMonoNs - baseMonoNs) / 1_000L).coerceAtLeast(0L)
        return baseMediaUs + (elapsedUs.toDouble() * playbackRate.toDouble()).toLong()
    }
}

fun interface AudioPcmObserver {
    fun onPcmWritten(samples: FloatArray, count: Int, sampleRate: Int, channelCount: Int)
}

class AudioTrackClockOutput : AutoCloseable {
    companion object {
        @Volatile
        var pcmObserver: AudioPcmObserver? = null
    }
    private val lock = Any()
    private val clock = AudioMasterClock()
    private var audioTrack: AudioTrack? = null
    private var spatialExtension: SpatialAudioTrackExtension? = null
    private var sampleRate: Int = 48000
    private var channelCount: Int = 2
    private var framesWritten: Long = 0L
    private var firstAudioPtsUs: Long = Long.MIN_VALUE
    private var activeEpoch: Long = 0L
    private var muted: Boolean = false
    private var volume: Float = 1.0f
    private var rate: Float = 1.0f
    private val audioTimestamp = AudioTimestamp()
    private var scratchFloatBuffer: FloatArray = FloatArray(0)

    fun configure(
        outputSampleRate: Int,
        outputChannels: Int,
        spatialEntity: Entity? = null,
        containerContext: Context? = null,
        lowLatency: Boolean = false
    ): Boolean {
        synchronized(lock) {
            releaseTrackLocked()
            activeEpoch = 0L
            sampleRate = outputSampleRate.coerceIn(8000, 192000)
            channelCount = when {
                outputChannels >= 8 -> 8
                outputChannels >= 6 -> 6
                outputChannels == 1 -> 1
                else -> 2
            }
            val channelMask = when (channelCount) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                6 -> AudioFormat.CHANNEL_OUT_5POINT1
                8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
                else -> AudioFormat.CHANNEL_OUT_STEREO
            }
            val trackAndExt = runCatching {
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    channelMask,
                    AudioFormat.ENCODING_PCM_FLOAT
                ).coerceAtLeast(sampleRate * channelCount * 4 / 10)
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(channelMask)
                    .build()
                val builder = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(if (lowLatency) minBuf else minBuf * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                if (lowLatency) {
                    builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                }
                val activityContext = resolveActivityContext(containerContext)
                val ext = runCatching {
                    SpatialAudioTrackExtension().also { extension ->
                        when {
                            spatialEntity != null -> extension.attachToEntityWithBuilder(spatialEntity, builder)
                            activityContext != null -> extension.attachToContainerWithBuilder(activityContext, builder)
                        }
                    }
                }.getOrNull()
                val track = builder.build()
                if (ext != null && (spatialEntity != null || activityContext != null)) {
                    runCatching {
                        when {
                            spatialEntity != null -> ext.attachToEntityWithAudioTrack(spatialEntity, track)
                            activityContext != null -> ext.attachToContainerWithAudioTrack(activityContext, track)
                        }
                        ext.enableSpatialAudio(true, track)
                    }
                }
                ext to track
            }.getOrNull() ?: return false
            spatialExtension = trackAndExt.first
            audioTrack = trackAndExt.second
            framesWritten = 0L
            firstAudioPtsUs = Long.MIN_VALUE
            applyGainLocked()
            return true
        }
    }

    fun attachSpatialTarget(entity: Entity?, containerContext: Context?) {
        synchronized(lock) {
            val track = audioTrack ?: return
            val activityContext = resolveActivityContext(containerContext)
            if (entity == null && activityContext == null) {
                return
            }
            val ext = spatialExtension ?: runCatching { SpatialAudioTrackExtension() }.getOrNull() ?: return
            spatialExtension = ext
            runCatching {
                when {
                    entity != null -> ext.attachToEntityWithAudioTrack(entity, track)
                    activityContext != null -> ext.attachToContainerWithAudioTrack(activityContext, track)
                }
                ext.enableSpatialAudio(true, track)
            }
        }
    }

    private fun resolveActivityContext(context: Context?): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) {
                return current
            }
            current = current.baseContext
        }
        return current as? Activity
    }

    fun writeFloatPcm(
        directBuffer: ByteBuffer,
        byteCount: Int,
        ptsUs: Long,
        epoch: Long = Long.MAX_VALUE
    ): Int {
        val track: AudioTrack
        val channels: Int
        synchronized(lock) {
            if (epoch < activeEpoch) return 0
            track = audioTrack ?: return 0
            if (byteCount <= 0) return 0
            if (firstAudioPtsUs == Long.MIN_VALUE && ptsUs >= 0L) {
                firstAudioPtsUs = ptsUs
                clock.anchorHardwareTimestamp(ptsUs, System.nanoTime())
            }
            channels = channelCount
        }
        val floatCount = byteCount / 4
        val floatArr = if (scratchFloatBuffer.size >= floatCount) {
            scratchFloatBuffer
        } else {
            FloatArray(floatCount).also { scratchFloatBuffer = it }
        }
        val dup = directBuffer.duplicate().order(ByteOrder.nativeOrder())
        dup.position(0)
        dup.limit(byteCount)
        dup.asFloatBuffer().get(floatArr, 0, floatCount)
        val written = runCatching { track.write(floatArr, 0, floatCount, AudioTrack.WRITE_BLOCKING) }.getOrDefault(0)
        if (written > 0 && channels > 0) {
            pcmObserver?.onPcmWritten(floatArr, written, sampleRate, channels)
            synchronized(lock) {
                if (epoch < activeEpoch || audioTrack !== track) {
                    return written
                }
                framesWritten += (written / channels)
                refreshHardwareClockLocked(track)
            }
        }
        return written
    }

    fun writePcm16(samples: ShortArray): Int {
        synchronized(lock) {
            val track = audioTrack ?: return 0
            if (samples.isEmpty()) return 0
            val floats = FloatArray(samples.size) { i -> samples[i].toFloat() / 32768f }
            val written = track.write(floats, 0, floats.size, AudioTrack.WRITE_NON_BLOCKING)
            if (written > 0 && channelCount > 0) {
                pcmObserver?.onPcmWritten(floats, written, sampleRate, channelCount)
                framesWritten += (written / channelCount)
            }
            return written
        }
    }

    fun play(positionUs: Long? = null) {
        synchronized(lock) {
            if (positionUs != null) {
                clock.reset(positionUs, startPaused = false)
            } else {
                clock.setPaused(false)
            }
            runCatching { audioTrack?.play() }
        }
    }

    fun pause() {
        synchronized(lock) {
            clock.setPaused(true)
            runCatching { audioTrack?.pause() }
        }
    }

    fun flushForSeek(targetUs: Long, keepPaused: Boolean, epoch: Long = activeEpoch) {
        synchronized(lock) {
            if (epoch > activeEpoch) {
                activeEpoch = epoch
            }
            runCatching {
                audioTrack?.pause()
                audioTrack?.flush()
            }
            framesWritten = 0L
            firstAudioPtsUs = Long.MIN_VALUE
            clock.reset(targetUs, startPaused = keepPaused)
            if (!keepPaused) {
                runCatching { audioTrack?.play() }
            }
        }
    }

    fun anchorClockIfUnanchored(positionUs: Long, keepPaused: Boolean, epoch: Long = activeEpoch): Boolean {
        synchronized(lock) {
            if (epoch < activeEpoch || firstAudioPtsUs != Long.MIN_VALUE) {
                return false
            }
            clock.reset(positionUs, startPaused = keepPaused)
            return true
        }
    }

    fun setPlaybackRate(newRate: Float) {
        synchronized(lock) {
            rate = newRate.coerceIn(0.25f, 5.0f)
            clock.setPlaybackRate(rate)
            audioTrack?.let { track ->
                runCatching {
                    val params = PlaybackParams().setSpeed(rate.coerceIn(0.25f, 4.0f))
                    track.playbackParams = params
                }
            }
        }
    }

    fun setVolume(newVolume: Float, isMuted: Boolean) {
        synchronized(lock) {
            volume = newVolume.coerceIn(0f, 1f)
            muted = isMuted
            applyGainLocked()
        }
    }

    fun releaseTrack() {
        synchronized(lock) {
            releaseTrackLocked()
            framesWritten = 0L
            firstAudioPtsUs = Long.MIN_VALUE
        }
    }

    fun currentClockUs(): Long {
        return clock.currentPositionUs()
    }

    private fun refreshHardwareClockLocked(track: AudioTrack) {
        if (firstAudioPtsUs == Long.MIN_VALUE || sampleRate <= 0) return
        if (track.playState == AudioTrack.PLAYSTATE_PLAYING && track.getTimestamp(audioTimestamp)) {
            if (audioTimestamp.framePosition > 0L && audioTimestamp.nanoTime > 0L) {
                val playedUs = (audioTimestamp.framePosition * 1_000_000L) / sampleRate.toLong()
                clock.anchorHardwareTimestamp(firstAudioPtsUs + playedUs, audioTimestamp.nanoTime)
            }
        }
    }

    private fun applyGainLocked() {
        val gain = if (muted) 0f else volume
        runCatching { audioTrack?.setVolume(gain) }
    }

    private fun releaseTrackLocked() {
        runCatching { spatialExtension?.release() }
        spatialExtension = null
        val old = audioTrack
        audioTrack = null
        if (old != null) {
            runCatching { old.stop() }
            runCatching { old.release() }
        }
    }

    override fun close() {
        synchronized(lock) {
            releaseTrackLocked()
        }
    }
}
