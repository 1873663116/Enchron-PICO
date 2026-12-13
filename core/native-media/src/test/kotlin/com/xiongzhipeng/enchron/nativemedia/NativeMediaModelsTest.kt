package com.xiongzhipeng.enchron.nativemedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeMediaModelsTest {
    @Test
    fun parsesFfmpegProbeJsonWithVideoAudioSubtitleAndFontAttachments() {
        val raw = """
            {
              "containerFormat": "matroska,webm",
              "durationUs": 1440000000,
              "startTimeUs": 0,
              "dolbyVisionProfile": 8,
              "dolbyVisionLevel": 6,
              "dolbyVisionCrossCompatibilityId": 1,
              "dolbyVisionHasEnhancementLayer": false,
              "dolbyVisionRpuPresent": true,
              "dolbyVisionBlPresent": true,
              "defaultVideoStreamIndex": 0,
              "streams": [
                {"index":0,"category":"VIDEO","codecName":"hevc","codecTag":"dvh1","width":3840,"height":2160,"fps":23.976,"projectionKind":"rectangular","viewPackingKind":"mono"},
                {"index":1,"category":"AUDIO","codecName":"flac","sampleRate":48000,"channels":6,"language":"jpn","title":"Japanese 5.1","disposition":1},
                {"index":2,"category":"SUBTITLE","codecName":"ass","language":"chi","title":"Simplified Chinese","disposition":1},
                {"index":3,"category":"SUBTITLE","codecName":"hdmv_pgs_subtitle","language":"eng","title":"English PGS","disposition":0},
                {"index":4,"category":"ATTACHMENT","filename":"NotoSansCJK.otf","mimetype":"application/vnd.ms-opentype"}
              ]
            }
        """.trimIndent()
        val probe = NativeFfmpegJsonParser.parseProbe(raw)
        assertEquals("matroska,webm", probe.containerFormat)
        assertEquals(8, probe.dolbyVisionProfile)
        assertEquals(6, probe.dolbyVisionLevel)
        assertTrue(probe.dolbyVisionRpuPresent)
        assertTrue(probe.dolbyVisionBlPresent)
        assertEquals("dvh1", probe.videoStreams.first().codecTag)
        assertEquals("", probe.audioStreams.first().codecTag)
        assertEquals(1, probe.videoStreams.size)
        assertEquals(1, probe.audioStreams.size)
        assertEquals(2, probe.subtitleStreams.size)
        assertEquals(1, probe.fontAttachments.size)
        assertTrue(probe.audioStreams.first().isDefault)
        assertFalse(probe.subtitleStreams[0].isBitmapSubtitle)
        assertTrue(probe.subtitleStreams[1].isBitmapSubtitle)
    }

    @Test
    fun probeDefaultsAndJvmVulkanP010CapabilityFallback() {
        val minimal = NativeFfmpegJsonParser.parseProbe("""{"containerFormat":"mov,mp4"}""")
        assertEquals(-1, minimal.dolbyVisionProfile)
        assertEquals(0, minimal.dolbyVisionLevel)
        assertFalse(minimal.dolbyVisionRpuPresent)
        assertTrue(minimal.dolbyVisionBlPresent)
        assertTrue(NativeFfmpegBridge.supportsVulkanP010Import())
    }

    @Test
    fun parsesBluRayCatalogAndSelectsMainPlaylist() {
        val raw = """
            {
              "ok": true,
              "titles": [
                {"playlistId": 1, "duration90k": 900000, "clipCount": 1, "chapterCount": 2, "isMain": false, "name": "Trailer"},
                {"playlistId": 800, "duration90k": 540000000, "clipCount": 3, "chapterCount": 18, "isMain": true, "name": "Main Feature"}
              ]
            }
        """.trimIndent()
        val catalog = NativeBluRayJsonParser.parseCatalog(raw)
        assertTrue(catalog.ok)
        assertEquals(2, catalog.titles.size)
        assertNotNull(catalog.mainTitle)
        assertEquals(800, catalog.mainTitle?.playlistId)
        assertEquals(6000.0, catalog.mainTitle!!.durationSeconds, 0.01)
    }

    @Test
    fun parsesSmbShareAndDirectoryJson() {
        val shares = NativeSmb2JsonParser.parseShareList("""{"ok":true,"shares":["Movies","Series"]}""")
        assertTrue(shares.ok)
        assertEquals(listOf("Movies", "Series"), shares.shares)

        val dir = NativeSmb2JsonParser.parseDirectoryListing(
            """{"ok":true,"entries":[{"name":"Sintel.mkv","isDirectory":false,"size":1048576,"mtimeSec":1700000000}]}"""
        )
        assertTrue(dir.ok)
        assertEquals(1, dir.entries.size)
        assertEquals("Sintel.mkv", dir.entries.first().name)
        assertFalse(dir.entries.first().isDirectory)
    }
}
