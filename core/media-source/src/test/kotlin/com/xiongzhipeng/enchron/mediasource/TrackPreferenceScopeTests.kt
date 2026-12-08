package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class TrackPreferenceScopeTests {
    @Test
    fun seriesNameParsing() {
        val cases = listOf(
            "Paper.S01E02.1080p.mkv" to MediaSeriesName.Series("paper"),
            "Paper - 03.mkv" to MediaSeriesName.Series("paper"),
            "Paper 第05集.mkv" to MediaSeriesName.Series("paper"),
            "Paper 1x06.mkv" to MediaSeriesName.Series("paper"),
            "[Group] Paper 07 [1080p].mkv" to MediaSeriesName.Series("paper"),
            "Paper EP08.mkv" to MediaSeriesName.Series("paper"),
            "The Matrix.mkv" to null,
            "Blade Runner 2049.mkv" to null,
            "Trailer.1920x1080.mkv" to null,
            "01.mkv" to MediaSeriesName.EpisodeOnly,
            "E02.mkv" to MediaSeriesName.EpisodeOnly,
            "第03集.mkv" to MediaSeriesName.EpisodeOnly
        )
        for ((fileName, expected) in cases) {
            assertEquals("fileName=$fileName", expected, MediaSeriesName.parse(fileName))
        }
    }

    @Test
    fun preferenceScopeEquality() {
        val ep1 = TrackPreferenceScope.file("local", "/Shows/Paper/", "Paper.S01E01.mkv", null)
        val ep2 = TrackPreferenceScope.file("local", "/Shows/Paper", "Paper.S01E02.mkv", null)
        assertNotNull(ep1)
        assertEquals(ep1, ep2)

        val otherSeries = TrackPreferenceScope.file("local", "/Shows", "Other.S01E01.mkv", null)
        val sameDirPaper = TrackPreferenceScope.file("local", "/Shows", "Paper.S01E01.mkv", null)
        assertNotEquals(sameDirPaper, otherSeries)

        val otherDir = TrackPreferenceScope.file("local", "/Archive/Paper", "Paper.S01E01.mkv", null)
        val otherSource = TrackPreferenceScope.file("smb:nas", "/Shows/Paper", "Paper.S01E01.mkv", null)
        assertNotEquals(ep1, otherDir)
        assertNotEquals(ep1, otherSource)

        val identity = MediaIdentity.remote("local", "/Movies/The Matrix.mkv")
        assertEquals(
            TrackPreferenceScope.item(identity),
            TrackPreferenceScope.file("local", "/Movies", "The Matrix.mkv", identity)
        )
        assertNull(TrackPreferenceScope.file("local", "/Movies", "The Matrix.mkv", null))

        val serverScope = TrackPreferenceScope.mediaServer("emby", "server", "series")
        assertEquals(TrackPreferenceScope.mediaServer("emby", "server", "series"), serverScope)
        assertNotEquals(TrackPreferenceScope.mediaServer("emby", "server", "other"), serverScope)
    }
}
