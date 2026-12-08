package com.xiongzhipeng.enchron.mediaserver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyItemPresentationTests {
    @Test
    fun badgesFromStreams() {
        val rich = MediaServerTechnicalBadges.fromSource(
            source(
                listOf(
                    stream(MediaServerMediaStreamKind.VIDEO, codec = "hevc", width = 3840, height = 1604, videoRange = "DolbyVision"),
                    stream(MediaServerMediaStreamKind.AUDIO, codec = "eac3", language = "jpn", channelLayout = "5.1", isDefault = true),
                    stream(MediaServerMediaStreamKind.SUBTITLE, codec = "subrip", language = "eng")
                )
            )
        )
        assertEquals(listOf("4K", "Dolby Vision", "Dolby Digital Plus 5.1", "CC"), rich.labels)

        val neutral = MediaServerTechnicalBadges.fromSource(
            source(
                listOf(
                    stream(MediaServerMediaStreamKind.VIDEO, codec = "h264", width = 1920, height = 1080, videoRange = "SDR"),
                    stream(MediaServerMediaStreamKind.AUDIO, codec = "aac", language = "eng", channelLayout = "stereo", isDefault = true)
                )
            )
        )
        assertEquals(listOf("HD", "AAC stereo"), neutral.labels)
        assertFalse(neutral.hasSubtitles)
        assertTrue(MediaServerTechnicalBadges.fromSource(null).labels.isEmpty())
    }

    @Test
    fun aboutSections() {
        val sections = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                source(
                    listOf(
                        stream(MediaServerMediaStreamKind.AUDIO, codec = "eac3", language = "jpn", displayLanguage = "Japanese", channelLayout = "5.1", isDefault = true),
                        stream(MediaServerMediaStreamKind.AUDIO, codec = "eac3", language = "eng", displayLanguage = "English", channelLayout = "5.1"),
                        stream(MediaServerMediaStreamKind.SUBTITLE, codec = "subrip", language = "eng", displayLanguage = "English"),
                        stream(MediaServerMediaStreamKind.SUBTITLE, codec = "subrip", language = "eng", displayLanguage = "English", isHearingImpaired = true)
                    )
                )
            )
        )
        assertEquals(listOf("Released", "Rated", "Studios", "Region"), sections.information.map { it.label })
        assertEquals("2025", sections.information.first().value)
        assertEquals(listOf("Original Audio", "Audio", "Subtitles"), sections.languages.map { it.label })
        assertEquals("Japanese", sections.languages[0].value)
        assertEquals("Japanese, English", sections.languages[1].value)
        assertEquals("English", sections.languages[2].value)
        assertEquals(listOf("SDH"), sections.accessibility.map { it.label })
        assertTrue(
            MediaServerAboutSections.build(
                metadata(),
                listOf(source(listOf(stream(MediaServerMediaStreamKind.SUBTITLE, codec = "subrip", language = "eng"))))
            ).accessibility.isEmpty()
        )
    }

    @Test
    fun aboutTracks() {
        val sections = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                source(
                    listOf(
                        stream(MediaServerMediaStreamKind.AUDIO, codec = "dts", language = "jpn", displayLanguage = "Japanese", channelLayout = "5.1", bitRate = 1_536_000, sampleRate = 48000, isDefault = true),
                        stream(MediaServerMediaStreamKind.AUDIO, codec = "ac3", language = "chi", displayLanguage = "Chinese", channelLayout = "stereo", bitRate = 192_000, sampleRate = 48000, title = "Mandarin"),
                        stream(MediaServerMediaStreamKind.SUBTITLE, codec = "PGSSUB", language = "eng", displayLanguage = "English")
                    )
                )
            )
        )
        assertEquals(listOf("Japanese", "Mandarin"), sections.audio.map { it.label })
        assertEquals("DTS · 5.1 · 1.5 Mbps · 48 kHz · Default", sections.audio[0].value)
        assertEquals("AC3 · stereo · 192 kbps · 48 kHz · Chinese", sections.audio[1].value)
        assertEquals(listOf("English"), sections.subtitles.map { it.label })
        assertEquals("PGSSUB", sections.subtitles[0].value)
    }

    @Test
    fun aboutVideoAndFile() {
        val sdr = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                source(
                    listOf(
                        stream(
                            MediaServerMediaStreamKind.VIDEO,
                            codec = "hevc",
                            width = 1920,
                            height = 1080,
                            videoRange = "SDR",
                            bitRate = 7_638_461,
                            bitDepth = 10,
                            profile = "Main 10",
                            averageFrameRate = 23.976025,
                            aspectRatio = "16:9"
                        )
                    )
                )
            )
        )
        assertEquals(
            listOf("Resolution", "Codec", "Profile", "Dynamic Range", "Bit Depth", "Frame Rate", "Aspect Ratio", "Video Bitrate"),
            sdr.video.map { it.label }
        )
        assertEquals("1920 × 1080", sdr.video[0].value)
        assertEquals("23.976 fps", sdr.video[5].value)
        assertEquals("7.6 Mbps", sdr.video[7].value)

        val dv = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                source(
                    listOf(
                        stream(
                            MediaServerMediaStreamKind.VIDEO,
                            codec = "hevc",
                            videoRange = "DolbyVision",
                            extendedVideoType = "DolbyVision",
                            extendedVideoSubTypeDescription = "Profile 7.6 (Bluray)",
                            profile = "Main 10"
                        )
                    )
                )
            )
        )
        assertEquals(listOf("Codec", "Profile", "Dynamic Range", "Dolby Vision"), dv.video.map { it.label })
        assertEquals("Main 10", dv.video[1].value)
        assertEquals("Profile 7.6 (Bluray)", dv.video[3].value)

        val hdr10 = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                source(
                    listOf(
                        stream(
                            MediaServerMediaStreamKind.VIDEO,
                            codec = "hevc",
                            videoRange = "HDR 10",
                            extendedVideoType = "Hdr10",
                            extendedVideoSubTypeDescription = "HDR 10"
                        )
                    )
                )
            )
        )
        assertFalse(hdr10.video.map { it.label }.contains("Dolby Vision"))

        val file = MediaServerAboutSections.build(
            metadata = metadata(),
            sources = listOf(
                MediaServerMediaSourceDescription(
                    id = "source",
                    displayName = "Sample",
                    container = "mkv",
                    sizeInBytes = 3_595_581_174L,
                    bitrate = 7_638_461,
                    mediaStreams = emptyList()
                )
            )
        )
        assertEquals(listOf("Container", "Size", "Total Bitrate", "Version"), file.file.map { it.label })
        assertEquals("MKV", file.file[0].value)
        assertEquals("7.6 Mbps", file.file[2].value)
    }

    private fun metadata(): MediaServerItemMetadata = MediaServerItemMetadata(
        id = "1",
        name = "Sample",
        imageTags = MediaServerImageTags(),
        overview = "Overview",
        runTimeTicks = 59_400_000_000L,
        userData = null,
        entityTag = "etag",
        sizeInBytes = 1L,
        productionYear = 2025,
        officialRating = "R",
        communityRating = 8.5,
        genres = listOf("Animation", "Action"),
        studios = listOf(MediaServerStudio("MAPPA")),
        people = emptyList(),
        productionLocations = listOf("Japan")
    )

    private fun source(streams: List<MediaServerMediaStream>): MediaServerMediaSourceDescription =
        MediaServerMediaSourceDescription(id = "source", displayName = "Sample", container = "mkv", mediaStreams = streams)

    private fun stream(
        kind: MediaServerMediaStreamKind,
        codec: String,
        language: String? = null,
        displayLanguage: String? = null,
        channelLayout: String? = null,
        width: Int? = null,
        height: Int? = null,
        videoRange: String? = null,
        extendedVideoType: String? = null,
        extendedVideoSubTypeDescription: String? = null,
        bitRate: Int? = null,
        bitDepth: Int? = null,
        sampleRate: Int? = null,
        profile: String? = null,
        averageFrameRate: Double? = null,
        aspectRatio: String? = null,
        title: String? = null,
        isDefault: Boolean = false,
        isHearingImpaired: Boolean = false
    ): MediaServerMediaStream = MediaServerMediaStream(
        index = 0,
        kind = kind,
        codec = codec,
        language = language,
        displayLanguage = displayLanguage,
        displayTitle = null,
        channels = null,
        channelLayout = channelLayout,
        width = width,
        height = height,
        videoRange = videoRange,
        extendedVideoType = extendedVideoType,
        extendedVideoSubTypeDescription = extendedVideoSubTypeDescription,
        bitRate = bitRate,
        bitDepth = bitDepth,
        sampleRate = sampleRate,
        profile = profile,
        averageFrameRate = averageFrameRate,
        aspectRatio = aspectRatio,
        title = title,
        isDefault = isDefault,
        isForced = false,
        isExternal = false,
        isHearingImpaired = isHearingImpaired,
        deliveryUrl = null
    )
}
