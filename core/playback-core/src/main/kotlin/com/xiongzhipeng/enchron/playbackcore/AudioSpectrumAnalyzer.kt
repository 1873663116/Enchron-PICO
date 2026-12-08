package com.xiongzhipeng.enchron.playbackcore

import java.util.concurrent.Executor
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

data class AudioSpectrumFrame(
    val presentationTimeSeconds: Double,
    val bands: FloatArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioSpectrumFrame) return false
        return presentationTimeSeconds == other.presentationTimeSeconds &&
            bands.contentEquals(other.bands)
    }

    override fun hashCode(): Int {
        return 31 * presentationTimeSeconds.hashCode() + bands.contentHashCode()
    }

    companion object {
        val SILENT: AudioSpectrumFrame = AudioSpectrumFrame(
            presentationTimeSeconds = 0.0,
            bands = FloatArray(AudioSpectrumAnalyzer.BAND_COUNT)
        )
    }
}

class AudioSpectrumAnalyzer(
    private val executor: Executor = Executor { it.run() }
) {
    private val stateLock = Any()
    private var isAnalysisPending = false
    private var lastSubmittedTime = Double.NEGATIVE_INFINITY
    private var generation = 0L

    fun submit(
        interleavedSamples: FloatArray,
        channelCount: Int,
        frameCount: Int,
        presentationTimeSeconds: Double,
        handler: (AudioSpectrumFrame) -> Unit
    ) {
        if (!presentationTimeSeconds.isFinite() || frameCount < MIN_SUBMIT_SAMPLES || channelCount <= 0) {
            return
        }
        val claimedGeneration: Long
        val previousTime: Double
        synchronized(stateLock) {
            if (isAnalysisPending || presentationTimeSeconds - lastSubmittedTime < MINIMUM_FRAME_INTERVAL) {
                return
            }
            previousTime = lastSubmittedTime
            isAnalysisPending = true
            lastSubmittedTime = presentationTimeSeconds
            claimedGeneration = generation
        }
        val mono = extractMonoSamples(interleavedSamples, channelCount, min(frameCount, FAST_SAMPLE_COUNT))
        if (mono.size < MIN_SUBMIT_SAMPLES) {
            synchronized(stateLock) {
                if (generation == claimedGeneration) {
                    isAnalysisPending = false
                    lastSubmittedTime = previousTime
                }
            }
            return
        }
        executor.execute {
            val frame = AudioSpectrumFrame(
                presentationTimeSeconds = presentationTimeSeconds,
                bands = analyze(mono)
            )
            val shouldPublish = synchronized(stateLock) {
                if (generation != claimedGeneration) {
                    false
                } else {
                    isAnalysisPending = false
                    true
                }
            }
            if (shouldPublish) {
                handler(frame)
            }
        }
    }

    fun reset() {
        synchronized(stateLock) {
            generation += 1L
            isAnalysisPending = false
            lastSubmittedTime = Double.NEGATIVE_INFINITY
        }
    }

    companion object {
        const val BAND_COUNT: Int = 24
        const val FAST_SAMPLE_COUNT: Int = 512
        const val MIN_SUBMIT_SAMPLES: Int = 32
        const val MINIMUM_FRAME_INTERVAL: Double = 1.0 / 30.0
        private const val UPPER_FREQUENCY_RATIO: Double = 0.45

        private val dftMatrix512: FloatArray = buildDftMatrix512()

        private fun buildDftMatrix512(): FloatArray {
            val count = FAST_SAMPLE_COUNT
            val lowerFrequencyRatio = 2.0 / count.toDouble()
            val denom = (count - 1).toDouble()
            val matrix = FloatArray(BAND_COUNT * 2 * count)
            val bandDenom = max(1, BAND_COUNT - 1).toDouble()
            val ratio = UPPER_FREQUENCY_RATIO / lowerFrequencyRatio
            for (band in 0 until BAND_COUNT) {
                val progress = band.toDouble() / bandDenom
                val frequency = lowerFrequencyRatio * ratio.pow(progress)
                val realRow = (band * 2) * count
                val imagRow = (band * 2 + 1) * count
                for (index in 0 until count) {
                    val window = 0.5 - 0.5 * cos(2.0 * PI * index.toDouble() / denom)
                    val phase = 2.0 * PI * frequency * index.toDouble()
                    matrix[realRow + index] = (window * cos(phase)).toFloat()
                    matrix[imagRow + index] = (-window * sin(phase)).toFloat()
                }
            }
            return matrix
        }

        fun extractMonoSamples(interleaved: FloatArray, channelCount: Int, limitFrames: Int): FloatArray {
            if (channelCount <= 0 || limitFrames <= 0) return FloatArray(0)
            val availableFrames = min(limitFrames, interleaved.size / channelCount)
            if (availableFrames <= 0) return FloatArray(0)
            if (channelCount == 1) {
                return interleaved.copyOf(availableFrames)
            }
            val invChannels = 1.0f / channelCount.toFloat()
            val out = FloatArray(availableFrames)
            var base = 0
            for (frame in 0 until availableFrames) {
                var total = 0.0f
                for (ch in 0 until channelCount) {
                    total += interleaved[base + ch]
                }
                out[frame] = total * invChannels
                base += channelCount
            }
            return out
        }

        fun analyze(samples: FloatArray): FloatArray {
            val count = samples.size
            if (count < 2) return FloatArray(BAND_COUNT)
            val bands = FloatArray(BAND_COUNT)
            if (count == FAST_SAMPLE_COUNT) {
                val matrix = dftMatrix512
                val invCount = 1.0f / FAST_SAMPLE_COUNT.toFloat()
                for (band in 0 until BAND_COUNT) {
                    val realRow = (band * 2) * FAST_SAMPLE_COUNT
                    val imagRow = (band * 2 + 1) * FAST_SAMPLE_COUNT
                    var real = 0.0f
                    var imag = 0.0f
                    var i = 0
                    while (i < FAST_SAMPLE_COUNT) {
                        val s0 = samples[i]
                        val s1 = samples[i + 1]
                        val s2 = samples[i + 2]
                        val s3 = samples[i + 3]
                        real += matrix[realRow + i] * s0 +
                            matrix[realRow + i + 1] * s1 +
                            matrix[realRow + i + 2] * s2 +
                            matrix[realRow + i + 3] * s3
                        imag += matrix[imagRow + i] * s0 +
                            matrix[imagRow + i + 1] * s1 +
                            matrix[imagRow + i + 2] * s2 +
                            matrix[imagRow + i + 3] * s3
                        i += 4
                    }
                    val magnitude = hypot(real.toDouble(), imag.toDouble()).toFloat() * invCount
                    val scaled = log10(1.0 + magnitude.toDouble() * 80.0).toFloat()
                    bands[band] = min(1.0f, max(0.0f, scaled))
                }
                return bands
            }

            val windowed = FloatArray(count)
            val denom = (count - 1).toDouble()
            for (index in 0 until count) {
                val w = (0.5 - 0.5 * cos(2.0 * PI * index.toDouble() / denom)).toFloat()
                windowed[index] = samples[index] * w
            }
            val lowerFrequencyRatio = 2.0 / count.toDouble()
            val invCount = 1.0 / count.toDouble()
            val bandDenom = max(1, BAND_COUNT - 1).toDouble()
            val ratio = UPPER_FREQUENCY_RATIO / lowerFrequencyRatio
            for (band in 0 until BAND_COUNT) {
                val progress = band.toDouble() / bandDenom
                val frequency = lowerFrequencyRatio * ratio.pow(progress)
                val omega = 2.0 * PI * frequency
                val cosW = cos(omega)
                val sinW = sin(omega)
                val coeff = 2.0 * cosW
                var s1 = 0.0
                var s2 = 0.0
                for (index in 0 until count) {
                    val s0 = windowed[index].toDouble() + coeff * s1 - s2
                    s2 = s1
                    s1 = s0
                }
                val real = s1 - s2 * cosW
                val imag = s2 * sinW
                val magnitude = hypot(real, imag) * invCount
                val scaled = log10(1.0 + magnitude * 80.0)
                bands[band] = min(1.0, max(0.0, scaled)).toFloat()
            }
            return bands
        }
    }
}

class AudioSpectrumFrameBuffer(private val maxCapacity: Int = 90) {
    private val lock = Any()
    private val frames = ArrayDeque<AudioSpectrumFrame>(maxCapacity)

    fun enqueue(frame: AudioSpectrumFrame) {
        synchronized(lock) {
            frames.addLast(frame)
            while (frames.size > maxCapacity) {
                frames.removeFirst()
            }
        }
    }

    fun publishAt(timeSeconds: Double): AudioSpectrumFrame? {
        if (!timeSeconds.isFinite()) return null
        synchronized(lock) {
            var matchIndex = -1
            for (i in frames.indices) {
                if (frames[i].presentationTimeSeconds <= timeSeconds + 0.03) {
                    matchIndex = i
                }
            }
            if (matchIndex < 0) return null
            val frame = frames[matchIndex]
            repeat(matchIndex) { frames.removeFirst() }
            return frame
        }
    }

    fun reset() {
        synchronized(lock) {
            frames.clear()
        }
    }
}
