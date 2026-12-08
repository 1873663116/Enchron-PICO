package com.xiongzhipeng.enchron.mediasource

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MediaSourceGoldenVectorsTest {
    private fun loadVectorsFile(): File {
        var dir: File? = File(System.getProperty("user.dir")).canonicalFile
        while (dir != null) {
            val candidate = File(dir, "config/upstream/vectors/media-source.json")
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        error("Unable to locate config/upstream/vectors/media-source.json from ${System.getProperty("user.dir")}")
    }

    private fun resolveHost(obj: JsonObject): String {
        obj["host"]?.jsonPrimitive?.contentOrNull?.let { return it }
        obj["ipv4Octets"]?.jsonArray?.let { arr ->
            return arr.joinToString(".") { it.jsonPrimitive.int.toString() }
        }
        obj["ipv4MappedOctets"]?.jsonArray?.let { arr ->
            return "::ffff:${arr.joinToString(".") { it.jsonPrimitive.int.toString() }}"
        }
        error("Missing host in vector entry: $obj")
    }

    private fun resolveUrl(obj: JsonObject): String {
        obj["url"]?.jsonPrimitive?.contentOrNull?.let { return it }
        val scheme = obj["scheme"]!!.jsonPrimitive.content
        val host = obj["hostOctets"]!!.jsonArray.joinToString(".") { it.jsonPrimitive.int.toString() }
        val port = obj["port"]?.jsonPrimitive?.int
        return if (port != null) "$scheme://$host:$port" else "$scheme://$host"
    }

    @Test
    fun goldenVectorsMatchProductionSemantics() {
        val file = loadVectorsFile()
        val root = Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
        assertEquals("enchron-pico.golden-vectors@1", root["schema"]?.jsonPrimitive?.content)

        val scopeVectors = root["remoteAddressScope"]!!.jsonArray
        assertTrue(scopeVectors.isNotEmpty())
        for (item in scopeVectors) {
            val obj = item.jsonObject
            val host = resolveHost(obj)
            val expectedScope = RemoteAddressScope.valueOf(obj["scope"]!!.jsonPrimitive.content)
            val expectedContained = obj["keepsCleartextOffThePublicInternet"]!!.jsonPrimitive.boolean
            val actual = RemoteAddressScope.classify(host)
            assertEquals("host=$host", expectedScope, actual)
            assertEquals("containment host=$host", expectedContained, actual.keepsCleartextOffThePublicInternet)
        }

        val cleartextVectors = root["cleartextExposurePolicy"]!!.jsonArray
        assertTrue(cleartextVectors.isNotEmpty())
        for (item in cleartextVectors) {
            val obj = item.jsonObject
            val url = resolveUrl(obj)
            val expectedKind = obj["decision"]!!.jsonPrimitive.content
            val expectedHost = obj["askHost"]?.jsonPrimitive?.contentOrNull
            val actual = CleartextExposurePolicy().decision(url)
            if (expectedKind == "proceed") {
                assertEquals("url=$url", CleartextDecision.Proceed, actual)
            } else {
                assertEquals("url=$url", CleartextDecision.AskBeforeSending(expectedHost!!), actual)
            }
        }

        val seriesVectors = root["trackPreferenceScope"]!!.jsonObject["seriesNameParsing"]!!.jsonArray
        assertTrue(seriesVectors.isNotEmpty())
        for (item in seriesVectors) {
            val obj = item.jsonObject
            val fileName = obj["fileName"]!!.jsonPrimitive.content
            val expectedKind = obj["kind"]!!.jsonPrimitive.content
            val expectedSeries = obj["seriesName"]?.jsonPrimitive?.contentOrNull
            val expected = when (expectedKind) {
                "series" -> MediaSeriesName.Series(expectedSeries!!)
                "episodeOnly" -> MediaSeriesName.EpisodeOnly
                else -> null
            }
            assertEquals("fileName=$fileName", expected, MediaSeriesName.parse(fileName))
        }

        val failureVectors = root["readFailureClassification"]!!.jsonArray
        assertTrue(failureVectors.isNotEmpty())
        for (item in failureVectors) {
            val obj = item.jsonObject
            val status = obj["httpStatusCode"]!!.jsonPrimitive.int
            val expectedName = obj["expected"]?.jsonPrimitive?.contentOrNull
            val expected = expectedName?.let { MediaSourceReadFailure.valueOf(it) }
            assertEquals("status=$status", expected, MediaSourceReadFailure.fromHttpStatusCode(status))
        }

        val backoff = root["reconnectBackoff"]!!.jsonObject
        assertEquals(
            backoff["circuitBreakerThreshold"]!!.jsonPrimitive.int,
            ReconnectBackoffPolicy.CIRCUIT_BREAKER_THRESHOLD
        )
        assertEquals(
            backoff["maxTransportRetries"]!!.jsonPrimitive.int,
            ReconnectBackoffPolicy.MAX_TRANSPORT_RETRIES
        )
        for (item in backoff["retryDelays"]!!.jsonArray) {
            val obj = item.jsonObject
            val actual = ReconnectBackoffPolicy.retryDelaySeconds(
                obj["latencySeconds"]!!.jsonPrimitive.double,
                obj["attempt"]!!.jsonPrimitive.int
            )
            assertEquals(obj["expectedSeconds"]!!.jsonPrimitive.double, actual, 1e-9)
        }
        for (item in backoff["breakerCooldowns"]!!.jsonArray) {
            val obj = item.jsonObject
            val actual = ReconnectBackoffPolicy.breakerCooldownSeconds(obj["latencySeconds"]!!.jsonPrimitive.double)
            assertEquals(obj["expectedSeconds"]!!.jsonPrimitive.double, actual, 1e-9)
        }
        for (item in backoff["hedgeDelays"]!!.jsonArray) {
            val obj = item.jsonObject
            val actual = ReconnectBackoffPolicy.hedgeDelaySeconds(obj["latencySeconds"]!!.jsonPrimitive.double)
            assertEquals(obj["expectedSeconds"]!!.jsonPrimitive.double, actual, 1e-9)
        }
        for (item in backoff["silenceTimeouts"]!!.jsonArray) {
            val obj = item.jsonObject
            val actual = ReconnectBackoffPolicy.silenceTimeoutSeconds(
                obj["baseTimeoutSeconds"]!!.jsonPrimitive.double,
                obj["latencySeconds"]!!.jsonPrimitive.double
            )
            assertEquals(obj["expectedSeconds"]!!.jsonPrimitive.double, actual, 1e-9)
        }
        assertNotNull(root["upstreamCommit"])
    }
}
