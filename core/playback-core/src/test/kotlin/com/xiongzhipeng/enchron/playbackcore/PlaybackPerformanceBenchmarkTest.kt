package com.xiongzhipeng.enchron.playbackcore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.sin

class PlaybackPerformanceBenchmarkTest {

    private fun referenceSpectrum(samples: FloatArray): FloatArray {
        val n = samples.size
        if (n < 32) return FloatArray(AudioSpectrumAnalyzer.BAND_COUNT)
        val bandCount = AudioSpectrumAnalyzer.BAND_COUNT
        val upper = 0.45
        val lower = 2.0 / n.toDouble()
        val denom = (n - 1).toDouble()
        val windowed = DoubleArray(n) { i ->
            samples[i].toDouble() * (0.5 - 0.5 * cos(2.0 * PI * i.toDouble() / denom))
        }
        return FloatArray(bandCount) { band ->
            val t = band.toDouble() / (bandCount - 1).toDouble()
            val freq = lower * Math.pow(upper / lower, t)
            val omega = 2.0 * PI * freq
            var real = 0.0
            var imag = 0.0
            for (i in 0 until n) {
                val angle = omega * i.toDouble()
                val w = windowed[i]
                real += w * cos(angle)
                imag -= w * sin(angle)
            }
            val mag = hypot(real, imag) / n.toDouble()
            log10(1.0 + mag * 80.0).coerceIn(0.0, 1.0).toFloat()
        }
    }

    private fun makeSignal(n: Int): FloatArray {
        val sr = 48_000.0
        return FloatArray(n) { i ->
            (0.5 * sin(2.0 * PI * 440.0 * i / sr) +
                0.3 * sin(2.0 * PI * 2000.0 * i / sr) +
                0.2 * sin(2.0 * PI * 8000.0 * i / sr)).toFloat()
        }
    }

    @Test
    fun benchmarkAudioSpectrumAnalyze() {
        val sample = makeSignal(512)
        val iterations = 1_000
        var checksum = 0.0
        val startNs = System.nanoTime()
        repeat(iterations) {
            val bands = AudioSpectrumAnalyzer.analyze(sample)
            checksum += bands[0] + bands[bands.lastIndex]
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertTrue("checksum should be positive: $checksum", checksum > 0.0)
        assertTrue("1000 spectrum analyses should complete well within 5s (took ${elapsedMs}ms)", elapsedMs < 5_000.0)
    }

    @Test
    fun audioSpectrumAnalyzeMatchesReferenceDFT() {
        for (n in listOf(64, 128, 256, 512, 1024)) {
            val input = makeSignal(n)
            val expected = referenceSpectrum(input)
            val actual = AudioSpectrumAnalyzer.analyze(input)
            assertEquals(expected.size, actual.size)
            var maxDiff = 0.0
            for (i in actual.indices) {
                val d = abs(actual[i].toDouble() - expected[i].toDouble())
                if (d > maxDiff) maxDiff = d
            }
            assertTrue("N=$n maxDiff=$maxDiff must be < 1e-4", maxDiff < 1e-4)
        }
        val silent = AudioSpectrumAnalyzer.analyze(FloatArray(512))
        assertTrue(silent.all { it == 0f })
        val short = AudioSpectrumAnalyzer.analyze(FloatArray(1) { 0.5f })
        assertTrue(short.all { it == 0f })
    }

    @Test
    fun rendererFramesInFlightMinHeapMatchesOrdering() {
        val heap = RendererFramesInFlight()
        val endTimes = doubleArrayOf(5.0, 2.0, 4.0, 1.5, 3.5, 2.0, 6.0, 0.5)
        for (t in endTimes) {
            heap.record(t)
        }
        assertEquals(0.5, heap.earliestRetirement()!!, 1e-9)
        assertEquals(8, heap.count(0.4))
        assertEquals(7, heap.count(0.5))
        assertEquals(4, heap.count(2.0))
        assertEquals(2, heap.count(4.0))
        assertEquals(0, heap.count(6.0))
        assertNull(heap.earliestRetirement())

        val shuffled = (0 until 200).map { i -> ((i * 73) % 200) * 0.016 }
        val sortedReference = shuffled.sorted()
        for (t in shuffled) {
            heap.record(t)
        }
        for (probe in listOf(0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0)) {
            val expectedRemaining = sortedReference.count { it > probe }
            assertEquals("remaining at $probe", expectedRemaining, heap.count(probe))
        }
    }

    @Test
    fun benchmarkDeliveryDiagnosticsLoop6000Frames() {
        val store = PlaybackDiagnosticsStore()
        assertFalse(store.hasActiveListeners)
        val heap = RendererFramesInFlight()
        var detailsEvaluated = 0
        val startNs = System.nanoTime()
        for (frame in 0 until 6_000) {
            val pts = frame / 60.0
            heap.record(pts + (1.0 / 60.0))
            val inFlight = heap.count(pts - 0.1)
            assertTrue(inFlight <= 8)
            val emitted = store.emitIfObserved(
                mediaSessionID = "bench-session",
                node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                kind = "playbackDelivery.stage.video.enqueueImmediately.returned"
            ) {
                detailsEvaluated += 1
                mapOf("frame" to frame.toString())
            }
            assertNull(emitted)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertEquals("unobserved emitIfObserved must short-circuit details closure", 0, detailsEvaluated)
        assertEquals(6_000L, store.currentSequenceNumber())
        assertTrue("6000 unobserved frame loop should be fast (<2s), took ${elapsedMs}ms", elapsedMs < 2_000.0)

        var observedEvents = 0
        val token = store.addEventObserver { observedEvents += 1 }
        assertTrue(store.hasActiveListeners)
        val ev = store.emitIfObserved(kind = "observed.probe") {
            detailsEvaluated += 1
            mapOf("k" to "v")
        }
        assertNotNull(ev)
        assertEquals(1, detailsEvaluated)
        assertEquals(1, observedEvents)
        assertEquals(6_001L, ev!!.sequenceNumber)
        store.removeEventObserver(token)
        assertFalse(store.hasActiveListeners)
    }

    @Test
    fun benchmarkSubtitleSteadyTicks() {
        val cues = (0 until 1_000).map { idx ->
            PlaybackSubtitleCue(
                id = "c$idx",
                trackID = "sub:1",
                startSeconds = idx * 2.0,
                endSeconds = idx * 2.0 + 1.5,
                text = "Subtitle cue #$idx"
            )
        }
        val prefixMax = SubtitleCueIndex.buildPrefixMaxEnds(cues)
        var hits = 0
        val startNs = System.nanoTime()
        for (tick in 0 until 5_000) {
            val t = (tick % 2_000) * 1.0 + 0.5
            val active = SubtitleCueIndex.activeCues(cues, prefixMax, t)
            if (active.isNotEmpty()) hits += 1
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
        assertTrue("expected subtitle hits across steady ticks", hits > 2_000)
        assertTrue("5000 O(log N) steady ticks over 1000 cues should complete quickly (<1s), took ${elapsedMs}ms", elapsedMs < 1_000.0)

        val overlapCues = listOf(
            PlaybackSubtitleCue("o1", "sub:1", 0.0, 100.0, "Long background caption"),
            PlaybackSubtitleCue("o2", "sub:1", 10.0, 12.0, "Short foreground line"),
            PlaybackSubtitleCue("o3", "sub:1", 50.0, 55.0, "Later line")
        )
        val overlapPrefix = SubtitleCueIndex.buildPrefixMaxEnds(overlapCues)
        val at52 = SubtitleCueIndex.activeCues(overlapCues, overlapPrefix, 52.0)
        assertEquals(2, at52.size)
        assertEquals("Long background caption", at52[0].text)
        assertEquals("Later line", at52[1].text)
    }

    @Test
    fun benchmarkMeasuredHotPathSpeedupsBeforeVsAfter() {
        val samples = 7
        val warmup = 5

        fun medianMs(block: () -> Double): Pair<Double, Double> {
            var checksum = 0.0
            repeat(warmup) { checksum += block() }
            val runs = DoubleArray(samples)
            for (i in 0 until samples) {
                val t0 = System.nanoTime()
                checksum += block()
                runs[i] = (System.nanoTime() - t0) / 1_000_000.0
            }
            runs.sort()
            return runs[samples / 2] to checksum
        }

        val signal = makeSignal(512)
        val (specBeforeMs, specBeforeSum) = medianMs {
            var s = 0.0
            repeat(400) {
                val b = referenceSpectrum(signal)
                s += b[0] + b[b.lastIndex]
            }
            s
        }
        val (specAfterMs, specAfterSum) = medianMs {
            var s = 0.0
            repeat(400) {
                val b = AudioSpectrumAnalyzer.analyze(signal)
                s += b[0] + b[b.lastIndex]
            }
            s
        }
        val specSpeedup = specBeforeMs / specAfterMs.coerceAtLeast(1e-6)
        assertTrue("spectrum checksums should match closely", abs(specBeforeSum - specAfterSum) < 0.05)

        val unobservedStore = PlaybackDiagnosticsStore()
        val observedStore = PlaybackDiagnosticsStore()
        var eagerCount = 0
        observedStore.addEventObserver { eagerCount += 1 }
        val (diagBeforeMs, diagBeforeSum) = medianMs {
            var s = 0.0
            for (frame in 0 until 6_000) {
                val ev = observedStore.emit(
                    mediaSessionID = "bench-session",
                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                    kind = "playbackDelivery.stage.video.enqueueImmediately.returned",
                    details = mapOf(
                        "frame" to frame.toString(),
                        "pts" to (frame / 60.0).toString(),
                        "stage" to "enqueueImmediately"
                    )
                )
                s += (ev?.sequenceNumber ?: 0L).toDouble()
            }
            s
        }
        val (diagAfterMs, diagAfterSum) = medianMs {
            var s = 0.0
            for (frame in 0 until 6_000) {
                val ev = unobservedStore.emitIfObserved(
                    mediaSessionID = "bench-session",
                    node = PlaybackNode.RENDERER_INPUT_COORDINATION,
                    kind = "playbackDelivery.stage.video.enqueueImmediately.returned"
                ) {
                    mapOf(
                        "frame" to frame.toString(),
                        "pts" to (frame / 60.0).toString(),
                        "stage" to "enqueueImmediately"
                    )
                }
                if (ev == null) s += 1.0
            }
            s
        }
        val diagSpeedup = diagBeforeMs / diagAfterMs.coerceAtLeast(1e-6)
        assertTrue(eagerCount > 0 && diagBeforeSum > 0.0 && diagAfterSum > 0.0)

        val cues = (0 until 1_000).map { idx ->
            PlaybackSubtitleCue(
                id = "c$idx",
                trackID = "sub:1",
                startSeconds = idx * 2.0,
                endSeconds = idx * 2.0 + 1.5,
                text = "Subtitle cue #$idx"
            )
        }
        val prefixMax = SubtitleCueIndex.buildPrefixMaxEnds(cues)
        val (subBeforeMs, subBeforeSum) = medianMs {
            var hits = 0.0
            for (tick in 0 until 5_000) {
                val t = (tick % 2_000) * 1.0 + 0.5
                hits += cues.filter { t >= it.startSeconds && t < it.endSeconds }.size
            }
            hits
        }
        val (subAfterMs, subAfterSum) = medianMs {
            var hits = 0.0
            for (tick in 0 until 5_000) {
                val t = (tick % 2_000) * 1.0 + 0.5
                hits += SubtitleCueIndex.activeCues(cues, prefixMax, t).size
            }
            hits
        }
        val subSpeedup = subBeforeMs / subAfterMs.coerceAtLeast(1e-6)
        assertEquals(subBeforeSum, subAfterSum, 1e-6)

        val (heapBeforeMs, heapBeforeSum) = medianMs {
            val list = ArrayList<Double>(256)
            var total = 0.0
            for (frame in 0 until 6_000) {
                val pts = frame / 60.0
                list.add(pts + 0.5)
                list.removeAll { it <= pts }
                list.sort()
                total += list.size
            }
            total
        }
        val (heapAfterMs, heapAfterSum) = medianMs {
            val heap = RendererFramesInFlight(64)
            var total = 0.0
            for (frame in 0 until 6_000) {
                val pts = frame / 60.0
                heap.record(pts + 0.5)
                total += heap.count(pts)
            }
            total
        }
        val heapSpeedup = heapBeforeMs / heapAfterMs.coerceAtLeast(1e-6)
        assertEquals(heapBeforeSum, heapAfterSum, 1e-6)

        println(
            "JVM_BENCH_SPECTRUM before_ms=${"%.3f".format(specBeforeMs)} after_ms=${"%.3f".format(specAfterMs)} speedup=${"%.1f".format(specSpeedup)}x"
        )
        println(
            "JVM_BENCH_DIAG_UNOBSERVED before_ms=${"%.3f".format(diagBeforeMs)} after_ms=${"%.4f".format(diagAfterMs)} speedup=${"%.1f".format(diagSpeedup)}x"
        )
        println(
            "JVM_BENCH_SUBTITLE_INDEX before_ms=${"%.3f".format(subBeforeMs)} after_ms=${"%.3f".format(subAfterMs)} speedup=${"%.1f".format(subSpeedup)}x"
        )
        println(
            "JVM_BENCH_INFLIGHT_HEAP before_ms=${"%.3f".format(heapBeforeMs)} after_ms=${"%.3f".format(heapAfterMs)} speedup=${"%.1f".format(heapSpeedup)}x"
        )
        assertTrue("spectrum speedup should exceed 5x (was ${specSpeedup}x)", specSpeedup > 5.0)
        assertTrue("unobserved diagnostics speedup should exceed 4x (was ${diagSpeedup}x)", diagSpeedup > 4.0)
        assertTrue("subtitle binary search speedup should exceed 3x (was ${subSpeedup}x)", subSpeedup > 3.0)
        assertTrue("in-flight min-heap speedup should exceed 1.5x (was ${heapSpeedup}x)", heapSpeedup > 1.5)
    }
}
