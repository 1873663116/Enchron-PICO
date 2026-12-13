package com.xiongzhipeng.enchron.gamestreaming

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process

internal class StreamAudioRingBuffer {
    data class Stats(
        val bufferedMilliseconds: Double,
        val underruns: Long,
        val overflowFrames: Long,
        val trimmedFrames: Long,
        val priming: Boolean
    )

    private val lock = Object()
    private var storage: ShortArray = ShortArray(0)
    private var sampleRate: Int = 0
    private var channels: Int = 0
    private var capacityFrames: Int = 0
    private var primeFrames: Int = 0
    private var trimAboveFrames: Int = 0
    private var trimToFrames: Int = 0
    private var readFrame: Int = 0
    private var bufferedFrames: Int = 0
    private var priming: Boolean = true
    private var underruns: Long = 0L
    private var overflowFrames: Long = 0L
    private var trimmedFrames: Long = 0L
    private var closed: Boolean = false

    fun configure(
        sampleRate: Int,
        channels: Int,
        capacityMs: Int = DEFAULT_CAPACITY_MS,
        primeMs: Int = DEFAULT_PRIME_MS,
        trimAboveMs: Int = DEFAULT_TRIM_ABOVE_MS,
        trimToMs: Int = DEFAULT_TRIM_TO_MS
    ) {
        synchronized(lock) {
            this.sampleRate = maxOf(sampleRate, 1)
            this.channels = maxOf(channels, 1)
            this.capacityFrames = maxOf((this.sampleRate.toLong() * capacityMs / 1000L).toInt(), 1)
            this.primeFrames = ((this.sampleRate.toLong() * primeMs / 1000L).toInt()).coerceIn(1, this.capacityFrames)
            this.trimAboveFrames = ((this.sampleRate.toLong() * trimAboveMs / 1000L).toInt()).coerceIn(this.primeFrames, this.capacityFrames)
            this.trimToFrames = ((this.sampleRate.toLong() * trimToMs / 1000L).toInt()).coerceIn(1, this.trimAboveFrames)
            this.storage = ShortArray(this.capacityFrames * this.channels)
            this.readFrame = 0
            this.bufferedFrames = 0
            this.priming = true
            this.underruns = 0L
            this.overflowFrames = 0L
            this.trimmedFrames = 0L
            this.closed = false
            lock.notifyAll()
        }
    }

    fun write(pcm: ShortArray, sampleCount: Int = pcm.size): Int {
        synchronized(lock) {
            if (closed || channels <= 0 || capacityFrames <= 0) return 0
            val frames = sampleCount / channels
            if (frames <= 0) return 0
            val free = capacityFrames - bufferedFrames
            val accepted = minOf(frames, free)
            if (accepted < frames) {
                overflowFrames += (frames - accepted).toLong()
            }
            if (accepted > 0) {
                var writeFrame = (readFrame + bufferedFrames) % capacityFrames
                var srcOffset = 0
                var remaining = accepted
                while (remaining > 0) {
                    val contiguous = minOf(remaining, capacityFrames - writeFrame)
                    val samplesToCopy = contiguous * channels
                    System.arraycopy(pcm, srcOffset, storage, writeFrame * channels, samplesToCopy)
                    srcOffset += samplesToCopy
                    writeFrame = (writeFrame + contiguous) % capacityFrames
                    remaining -= contiguous
                }
                bufferedFrames += accepted
                if (bufferedFrames > trimAboveFrames) {
                    val excess = bufferedFrames - trimToFrames
                    readFrame = (readFrame + excess) % capacityFrames
                    bufferedFrames = trimToFrames
                    trimmedFrames += excess.toLong()
                }
                if (priming && bufferedFrames >= primeFrames) {
                    priming = false
                }
                lock.notifyAll()
            }
            return accepted
        }
    }

    fun read(dst: ShortArray, maxFrames: Int): Int {
        synchronized(lock) {
            if (closed || channels <= 0 || maxFrames <= 0) return 0
            if (priming) return 0
            if (bufferedFrames == 0) {
                underruns += 1L
                priming = true
                return 0
            }
            val available = minOf(maxFrames, bufferedFrames, dst.size / channels)
            if (available <= 0) return 0
            var dstOffset = 0
            var remaining = available
            while (remaining > 0) {
                val contiguous = minOf(remaining, capacityFrames - readFrame)
                val samplesToCopy = contiguous * channels
                System.arraycopy(storage, readFrame * channels, dst, dstOffset, samplesToCopy)
                dstOffset += samplesToCopy
                readFrame = (readFrame + contiguous) % capacityFrames
                remaining -= contiguous
            }
            bufferedFrames -= available
            if (bufferedFrames == 0) {
                priming = true
            }
            return available
        }
    }

    fun awaitReadableFrames(dst: ShortArray, maxFrames: Int, waitTimeoutMs: Long = 20L): Int {
        synchronized(lock) {
            while (!closed) {
                if (!priming && bufferedFrames > 0) {
                    val available = minOf(maxFrames, bufferedFrames, dst.size / channels)
                    if (available > 0) {
                        var dstOffset = 0
                        var remaining = available
                        while (remaining > 0) {
                            val contiguous = minOf(remaining, capacityFrames - readFrame)
                            val samplesToCopy = contiguous * channels
                            System.arraycopy(storage, readFrame * channels, dst, dstOffset, samplesToCopy)
                            dstOffset += samplesToCopy
                            readFrame = (readFrame + contiguous) % capacityFrames
                            remaining -= contiguous
                        }
                        bufferedFrames -= available
                        if (bufferedFrames == 0) {
                            underruns += 1L
                            priming = true
                        }
                        return available
                    }
                }
                lock.wait(waitTimeoutMs)
            }
            return 0
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            bufferedFrames = 0
            readFrame = 0
            lock.notifyAll()
        }
    }

    fun stats(): Stats = synchronized(lock) {
        Stats(
            bufferedMilliseconds = if (sampleRate > 0) bufferedFrames * 1000.0 / sampleRate.toDouble() else 0.0,
            underruns = underruns,
            overflowFrames = overflowFrames,
            trimmedFrames = trimmedFrames,
            priming = priming
        )
    }

    companion object {
        const val DEFAULT_CAPACITY_MS: Int = 100
        const val DEFAULT_PRIME_MS: Int = 20
        const val DEFAULT_TRIM_ABOVE_MS: Int = 60
        const val DEFAULT_TRIM_TO_MS: Int = 30
    }
}

class StreamAudioOutput {
    private val ring = StreamAudioRingBuffer()
    private val lifecycleLock = Any()
    @Volatile
    private var mutedForHostPlayback: Boolean = false
    @Volatile
    private var released: Boolean = false
    private var audioTrack: AudioTrack? = null
    private var writerThread: Thread? = null
    private var configuredChannels: Int = 2
    private var configuredSampleRate: Int = 48_000

    val isMutedForHostPlayback: Boolean
        get() = mutedForHostPlayback

    val activeChannels: Int
        get() = configuredChannels

    fun configure(
        sampleRate: Int,
        channels: Int,
        samplesPerFrame: Int,
        playAudioOnHost: Boolean
    ) {
        synchronized(lifecycleLock) {
            stopLocked()
            released = false
            configuredSampleRate = maxOf(sampleRate, 8_000)
            configuredChannels = channels.coerceIn(1, 8)
            mutedForHostPlayback = playAudioOnHost
            if (playAudioOnHost) {
                return
            }
            ring.configure(configuredSampleRate, configuredChannels)
            val channelMask = channelMaskFor(configuredChannels)
            val minBufBytes = runCatching {
                AudioTrack.getMinBufferSize(configuredSampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
            }.getOrDefault(0).coerceAtLeast(configuredChannels * 2 * maxOf(samplesPerFrame, 240))
            val targetBufBytes = maxOf(minBufBytes, (configuredSampleRate * 20 / 1000) * configuredChannels * 2)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(configuredSampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(channelMask)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .setBufferSizeInBytes(targetBufBytes)
                    .build()
            }.getOrNull() ?: return

            runCatching { track.play() }
            audioTrack = track
            val chunkFrames = maxOf(samplesPerFrame, configuredSampleRate / 200)
            val thread = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                    val scratch = ShortArray(chunkFrames * configuredChannels)
                    while (!released) {
                        val framesRead = ring.awaitReadableFrames(scratch, chunkFrames)
                        if (framesRead <= 0) continue
                        val sampleCount = framesRead * configuredChannels
                        val written = runCatching {
                            track.write(scratch, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
                        }.getOrDefault(-1)
                        if (written < 0 && !released) {
                            runCatching { track.play() }
                        }
                    }
                },
                "enchron-stream-audio"
            ).apply {
                isDaemon = true
                start()
            }
            writerThread = thread
        }
    }

    fun enqueuePcm16(pcm: ShortArray) {
        if (mutedForHostPlayback || released || pcm.isEmpty()) return
        ring.write(pcm, pcm.size)
    }

    internal fun stats(): StreamAudioRingBuffer.Stats = ring.stats()

    fun release() {
        synchronized(lifecycleLock) {
            released = true
            stopLocked()
        }
    }

    private fun stopLocked() {
        ring.close()
        val thread = writerThread
        writerThread = null
        val track = audioTrack
        audioTrack = null
        if (track != null) {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
        }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(500L) }
        }
        if (track != null) {
            runCatching { track.release() }
        }
    }

    companion object {
        fun channelMaskFor(channels: Int): Int = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            6 -> AudioFormat.CHANNEL_OUT_5POINT1
            8 -> AudioFormat.CHANNEL_OUT_7POINT1_SURROUND
            else -> AudioFormat.CHANNEL_OUT_STEREO
        }
    }
}
