package com.xiongzhipeng.enchron.debug

import com.xiongzhipeng.enchron.playbackcore.AudioPcmObserver
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

object DebugAudioPcmMeter : AudioPcmObserver {
    private val lock = Any()
    private var totalSamplesWritten: Long = 0L
    private var totalCallbacks: Long = 0L
    private var activeCallbacks: Long = 0L
    private var lastSampleRate: Int = 0
    private var lastChannelCount: Int = 0
    private var lastRmsDb: Double = -120.0
    private var peakRmsDb: Double = -120.0
    private var lastPeakLinear: Double = 0.0
    private var lastDominantHz: Double = 0.0
    private var lastUpdateMs: Long = 0L
    private var channelActiveMask: Int = 0

    override fun onPcmWritten(samples: FloatArray, count: Int, sampleRate: Int, channelCount: Int) {
        val n = count.coerceAtMost(samples.size)
        if (n <= 0 || channelCount <= 0) return
        var sumSq = 0.0
        var peak = 0.0
        var zeroCrossings = 0
        var prevCh0 = 0f
        var activeMask = 0
        val frames = n / channelCount
        for (f in 0 until frames) {
            for (c in 0 until channelCount) {
                val s = samples[f * channelCount + c].toDouble()
                val a = abs(s)
                sumSq += s * s
                if (a > peak) peak = a
                if (a > 0.0005 && c < 8) {
                    activeMask = activeMask or (1 shl c)
                }
                if (c == 0) {
                    val cur = samples[f * channelCount]
                    if (f > 0 && ((prevCh0 < 0f && cur >= 0f) || (prevCh0 >= 0f && cur < 0f))) {
                        zeroCrossings++
                    }
                    prevCh0 = cur
                }
            }
        }
        val rms = sqrt(sumSq / n.toDouble())
        val rmsDb = if (rms > 1e-6) 20.0 * log10(rms) else -120.0
        val durationSec = if (sampleRate > 0) frames.toDouble() / sampleRate.toDouble() else 0.0
        val estHz = if (durationSec > 0.0 && zeroCrossings > 1) (zeroCrossings / 2.0) / durationSec else 0.0
        val now = System.currentTimeMillis()
        synchronized(lock) {
            totalSamplesWritten += n.toLong()
            totalCallbacks++
            if (rmsDb > -75.0) activeCallbacks++
            lastSampleRate = sampleRate
            lastChannelCount = channelCount
            lastRmsDb = rmsDb
            if (rmsDb > peakRmsDb) peakRmsDb = rmsDb
            lastPeakLinear = peak
            lastDominantHz = estHz
            lastUpdateMs = now
            channelActiveMask = channelActiveMask or activeMask
        }
    }

    fun reset() {
        synchronized(lock) {
            totalSamplesWritten = 0L
            totalCallbacks = 0L
            activeCallbacks = 0L
            lastSampleRate = 0
            lastChannelCount = 0
            lastRmsDb = -120.0
            peakRmsDb = -120.0
            lastPeakLinear = 0.0
            lastDominantHz = 0.0
            lastUpdateMs = 0L
            channelActiveMask = 0
        }
    }

    fun snapshot(): JSONObject = synchronized(lock) {
        val activeChannels = JSONArray()
        for (c in 0 until lastChannelCount.coerceAtMost(8)) {
            if ((channelActiveMask and (1 shl c)) != 0) activeChannels.put(c)
        }
        JSONObject()
            .put("totalSamplesWritten", totalSamplesWritten)
            .put("totalCallbacks", totalCallbacks)
            .put("activeCallbacks", activeCallbacks)
            .put("audible", activeCallbacks > 0 && peakRmsDb > -75.0)
            .put("sampleRate", lastSampleRate)
            .put("channelCount", lastChannelCount)
            .put("lastRmsDb", lastRmsDb)
            .put("peakRmsDb", peakRmsDb)
            .put("lastPeakLinear", lastPeakLinear)
            .put("estimatedDominantHz", lastDominantHz)
            .put("activeChannels", activeChannels)
            .put("lastUpdateMs", lastUpdateMs)
    }
}
