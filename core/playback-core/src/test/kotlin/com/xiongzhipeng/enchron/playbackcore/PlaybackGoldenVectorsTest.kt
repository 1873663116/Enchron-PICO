package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PlaybackGoldenVectorsTest {

    private fun loadVectors(): JsonObject {
        val candidates = listOf(
            File("config/upstream/vectors/playback-core.json"),
            File("../../config/upstream/vectors/playback-core.json"),
            File("../config/upstream/vectors/playback-core.json")
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate config/upstream/vectors/playback-core.json from ${File(".").absolutePath}")
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length / 2
        return ByteArray(len) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun makeCompositeSignal(n: Int, sr: Double): FloatArray {
        return FloatArray(n) { i ->
            (0.5 * sin(2.0 * PI * 440.0 * i / sr) +
                0.3 * sin(2.0 * PI * 2000.0 * i / sr) +
                0.2 * sin(2.0 * PI * 8000.0 * i / sr)).toFloat()
        }
    }

    @Test
    fun goldenVectorsSchemaAndMetadataMatchUpstream() {
        val root = loadVectors()
        assertEquals("enchron-pico.golden-vectors@1", root["schema"]!!.jsonPrimitive.content)
        assertEquals("bc0d2ebb02bb541317c79b9ed6469797125aca7d", root["upstreamCommit"]!!.jsonPrimitive.content)
        assertEquals("playback-core", root["suite"]!!.jsonPrimitive.content)
    }

    @Test
    fun goldenVectorsDolbyVisionProfilesAndBoxParsing() {
        val root = loadVectors()
        val profiles = root["dolbyVisionProfiles"]!!.jsonArray
        assertTrue(profiles.isNotEmpty())
        for (item in profiles) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val profile = obj["profile"]!!.jsonPrimitive.int
            val compatId = obj["compatId"]!!.jsonPrimitive.int
            val hasEl = obj["hasEnhancementLayer"]!!.jsonPrimitive.boolean
            val expectedKind = obj["expectedKind"]!!.jsonPrimitive.content
            val expectedIsHdr = obj["expectedIsHdr"]!!.jsonPrimitive.boolean
            val expectedCanFallback = obj["expectedCanFallback"]!!.jsonPrimitive.boolean
            val expectedRequiresSplit = obj["expectedRequiresSplit"]!!.jsonPrimitive.boolean
            val expectedFallback = obj["expectedFallback"]!!.jsonPrimitive.content

            val classified = DolbyVisionProfileClassifier.classify(
                profile = profile,
                crossCompatibilityId = compatId,
                hasEnhancementLayer = hasEl
            )
            assertEquals("profileClass for $name", expectedKind, classified.profileClass.name)
            assertEquals("supportsHdrFallback for $name", expectedCanFallback, classified.supportsHdrFallback)
            assertEquals("requiresBaseLayerSplit for $name", expectedRequiresSplit, classified.requiresBaseLayerSplit)

            val pic = VideoPictureFormat.resolveFromProbe(
                probeProjection = "rectangular",
                probeViewPacking = "mono",
                colorTransfer = "bt709",
                dolbyVisionProfile = profile,
                dolbyVisionCrossCompatibilityId = compatId,
                dolbyVisionHasEnhancementLayer = hasEl
            )
            assertEquals("VideoPictureFormat.isHdr for $name", expectedIsHdr, pic.isHdr)

            val actualFallback = when {
                !classified.supportsHdrFallback -> "NONE"
                classified.fallbackTransfer == "SMPTE_ST_2084_PQ" -> "BT2020_PQ"
                classified.fallbackTransfer == "ITU_R_2100_HLG" -> "BT2020_HLG"
                classified.fallbackTransfer == "ITU_R_709_2" -> "BT709_SDR"
                else -> "OTHER:${classified.fallbackTransfer}"
            }
            assertEquals("fallback for $name", expectedFallback, actualFallback)
        }

        val boxes = root["doviBoxParsing"]!!.jsonArray
        assertTrue(boxes.isNotEmpty())
        for (item in boxes) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val bytes = hexToBytes(obj["bytesHex"]!!.jsonPrimitive.content)
            val expected = obj["expectedCompatId"]!!.jsonPrimitive.intOrNull
            assertEquals("box $name", expected, DolbyVisionProfileClassifier.extractCrossCompatibilityId(bytes))
        }
    }

    @Test
    fun goldenVectorsHdrColorInterpretation() {
        val root = loadVectors()
        val cases = root["hdrColorInterpretation"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (item in cases) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val transfer = obj["transfer"]!!.jsonPrimitive.content
            val doviProfile = obj["doviProfile"]!!.jsonPrimitive.int
            val expectedIsHdr = obj["expectedIsHdr"]!!.jsonPrimitive.boolean
            val format = VideoPictureFormat.resolveFromProbe(
                probeProjection = "rectangular",
                probeViewPacking = "mono",
                colorTransfer = transfer,
                dolbyVisionProfile = doviProfile
            )
            assertEquals("isHdr for $name", expectedIsHdr, format.isHdr)
        }
    }

    @Test
    fun goldenVectorsLeadBudgetAndFramesInFlightMinHeap() {
        val root = loadVectors()
        RendererLeadBudget.setFixedFramesOverride(null)
        for (item in root["leadBudget"]!!.jsonArray) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val fps = obj["frameRate"]!!.jsonPrimitive.double
            val isRemote = obj["isRemote"]!!.jsonPrimitive.boolean
            val pressure = when (obj["pressure"]?.jsonPrimitive?.content) {
                "WARNING" -> RendererLeadBudget.MemoryPressure.WARNING
                "CRITICAL" -> RendererLeadBudget.MemoryPressure.CRITICAL
                else -> RendererLeadBudget.MemoryPressure.NORMAL
            }
            val expectedFloor = obj["expectedFloor"]!!.jsonPrimitive.int
            val expectedCeiling = obj["expectedCeiling"]!!.jsonPrimitive.int
            val expectedStart = obj["expectedTargetStart"]!!.jsonPrimitive.int
            val expectedRamped = obj["expectedTargetRamped"]!!.jsonPrimitive.int

            val reorderDepth = if (fps >= 59.0) 6 else 2
            val floor = RendererLeadBudget.floorFrames(reorderDepth)
            val ceiling = RendererLeadBudget.ceilingFrames(
                reorderDepth = reorderDepth,
                isRemoteSource = isRemote,
                memoryPressure = pressure
            )
            val start = RendererLeadBudget.frames(
                reorderDepth = reorderDepth,
                isRemoteSource = isRemote,
                secondsSinceDeliveryStart = 0.0,
                memoryPressure = pressure
            )
            val ramped = RendererLeadBudget.frames(
                reorderDepth = reorderDepth,
                isRemoteSource = isRemote,
                secondsSinceDeliveryStart = 2.0,
                memoryPressure = pressure
            )
            assertEquals("floor $name", expectedFloor, floor)
            assertEquals("ceiling $name", expectedCeiling, ceiling)
            assertEquals("start $name", expectedStart, start)
            assertEquals("ramped $name", expectedRamped, ramped)
        }

        val heapSpec = root["framesInFlightMinHeap"]!!.jsonObject
        val heap = RendererFramesInFlight()
        for (endTime in heapSpec["insertEndTimes"]!!.jsonArray) {
            heap.record(endTime.jsonPrimitive.double)
        }
        for (query in heapSpec["queries"]!!.jsonArray) {
            val qObj = query.jsonObject
            val now = qObj["nowSeconds"]!!.jsonPrimitive.double
            val expected = qObj["expectedCount"]!!.jsonPrimitive.int
            assertEquals("in-flight at $now", expected, heap.count(now))
        }
    }

    @Test
    fun goldenVectorsSeekPolicyAndFailureMapping() {
        val root = loadVectors()
        val seekPolicy = root["seekPolicy"]!!.jsonObject
        for (item in seekPolicy["afterSeekMatrix"]!!.jsonArray) {
            val obj = item.jsonObject
            val wasPlaying = obj["wasPlaying"]!!.jsonPrimitive.boolean
            val mode = when (obj["mode"]!!.jsonPrimitive.content) {
                "ALWAYS_PLAY" -> PlaybackAfterSeekBehavior.PLAY
                else -> PlaybackAfterSeekBehavior.PRESERVE_CURRENT_PAUSE_STATE
            }
            val expectedShouldPlay = obj["expectedShouldPlay"]!!.jsonPrimitive.boolean
            val status = if (wasPlaying) PlaybackStatus.Playing else PlaybackStatus.Paused
            assertEquals(!expectedShouldPlay, mode.resolvesStartsPaused(status))
        }

        val lag = seekPolicy["deliveryLagLead"]!!.jsonObject
        assertEquals(lag["seekAudioLeadSeconds"]!!.jsonPrimitive.double, PlaybackBufferingPolicy.SEEK_AUDIO_LEAD_SECONDS, 1e-9)
        assertEquals(lag["deliveryLagTriggerSeconds"]!!.jsonPrimitive.double, PlaybackBufferingPolicy.DELIVERY_LAG_RECOVERY_TRIGGER_SECONDS, 1e-9)
        assertEquals(lag["deliveryLagLeadSeconds"]!!.jsonPrimitive.double, PlaybackBufferingPolicy.DELIVERY_LAG_RECOVERY_LEAD_SECONDS, 1e-9)
        assertEquals(lag["endOfMediaToleranceSeconds"]!!.jsonPrimitive.double, PlaybackBufferingPolicy.END_OF_MEDIA_TOLERANCE_SECONDS, 1e-9)

        for (item in seekPolicy["clampingCases"]!!.jsonArray) {
            val obj = item.jsonObject
            val targetUs = obj["targetUs"]!!.jsonPrimitive.long
            val durationUs = obj["durationUs"]!!.jsonPrimitive.long
            val expectedUs = obj["expectedUs"]!!.jsonPrimitive.long
            val clamped = if (durationUs > 0L) targetUs.coerceIn(0L, durationUs) else targetUs.coerceAtLeast(0L)
            assertEquals(expectedUs, clamped)
        }

        for (item in root["retiredCodecs"]!!.jsonArray) {
            val obj = item.jsonObject
            val codec = obj["codec"]!!.jsonPrimitive.content
            val pixFmt = obj["pixelFormat"]?.jsonPrimitive?.content
            val bits = if (pixFmt != null && pixFmt.contains("10")) 10 else 8
            val expectedRetired = obj["expectedRetired"]!!.jsonPrimitive.boolean
            val thrown = runCatching { RetiredVideoCodecPolicy.checkSupported(codec, bits) }.isFailure
            assertEquals("retired check for $codec/$pixFmt", expectedRetired, thrown)
        }
    }

    @Test
    fun goldenVectorsAudioSpectrumDftReferenceMatchesWithinTolerance() {
        val root = loadVectors()
        val cases = root["audioSpectrumDftReference"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (item in cases) {
            val obj = item.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val sampleCount = obj["sampleCount"]!!.jsonPrimitive.int
            val sampleRateHz = obj["sampleRateHz"]!!.jsonPrimitive.double
            val tolerance = obj["tolerance"]!!.jsonPrimitive.double
            val expected = obj["expectedBands"]!!.jsonArray.map { it.jsonPrimitive.double.toFloat() }
            val input = if (name.startsWith("silence")) {
                FloatArray(sampleCount)
            } else {
                makeCompositeSignal(sampleCount, sampleRateHz)
            }
            val actual = AudioSpectrumAnalyzer.analyze(input)
            assertEquals("band count for $name", expected.size, actual.size)
            var maxErr = 0.0
            for (i in actual.indices) {
                val err = abs(actual[i].toDouble() - expected[i].toDouble())
                if (err > maxErr) maxErr = err
            }
            assertTrue("Spectrum $name maxErr=$maxErr exceeded tolerance=$tolerance", maxErr < tolerance)
        }
    }
}
