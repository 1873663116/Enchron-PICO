package com.xiongzhipeng.enchron.mediaserver

import java.util.Locale
import kotlin.math.roundToLong

data class MediaServerTechnicalBadges(
    val resolution: String?,
    val videoRange: String?,
    val audioFormat: String?,
    val hasSubtitles: Boolean
) {
    val labels: List<String>
        get() = buildList {
            if (resolution != null) add(resolution)
            if (videoRange != null) add(videoRange)
            if (audioFormat != null) add(audioFormat)
            if (hasSubtitles) add("CC")
        }

    companion object {
        fun fromSource(source: MediaServerMediaSourceDescription?): MediaServerTechnicalBadges {
            val streams = source?.mediaStreams.orEmpty()
            val video = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO && it.isDefault }
                ?: streams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO }
            val audio = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.AUDIO && it.isDefault }
                ?: streams.firstOrNull { it.kind == MediaServerMediaStreamKind.AUDIO }
            return MediaServerTechnicalBadges(
                resolution = video?.width?.let(::resolutionLabel),
                videoRange = video?.videoRange?.let(::videoRangeLabel),
                audioFormat = audio?.let(::audioLabel),
                hasSubtitles = streams.any { it.kind == MediaServerMediaStreamKind.SUBTITLE }
            )
        }

        private fun resolutionLabel(width: Int): String? = when {
            width >= 7000 -> "8K"
            width in 3400 until 7000 -> "4K"
            width in 2000 until 3400 -> "2K"
            width in 1200 until 2000 -> "HD"
            width in 1 until 1200 -> "SD"
            else -> null
        }

        private fun videoRangeLabel(range: String): String? = when (range.lowercase(Locale.US)) {
            "dolbyvision" -> "Dolby Vision"
            "hdr", "hdr10" -> "HDR"
            "hdr10plus" -> "HDR10+"
            "hlg" -> "HLG"
            "sdr" -> null
            else -> range
        }

        private fun audioLabel(stream: MediaServerMediaStream): String {
            val codec = when ((stream.codec ?: "").lowercase(Locale.US)) {
                "truehd" -> "Dolby TrueHD"
                "eac3" -> "Dolby Digital Plus"
                "ac3" -> "Dolby Digital"
                "dts" -> "DTS"
                "flac" -> "FLAC"
                "aac" -> "AAC"
                else -> (stream.codec ?: "").uppercase(Locale.US)
            }
            val layout = stream.channelLayout
            return if (layout.isNullOrEmpty()) codec else "$codec $layout"
        }
    }
}

data class MediaServerAboutSections(
    val information: List<Entry>,
    val languages: List<Entry>,
    val accessibility: List<Entry>,
    val video: List<Entry>,
    val audio: List<Entry>,
    val subtitles: List<Entry>,
    val file: List<Entry>
) {
    data class Entry(
        val label: String,
        val value: String
    ) {
        val id: String get() = label + value
    }

    companion object {
        fun build(
            metadata: MediaServerItemMetadata,
            sources: List<MediaServerMediaSourceDescription>
        ): MediaServerAboutSections {
            val information = buildList {
                metadata.productionYear?.let { add(Entry("Released", it.toString())) }
                metadata.officialRating?.takeIf { it.isNotEmpty() }?.let { add(Entry("Rated", it)) }
                if (metadata.studios.isNotEmpty()) {
                    add(Entry("Studios", metadata.studios.joinToString(", ") { it.name }))
                }
                if (metadata.productionLocations.isNotEmpty()) {
                    add(Entry("Region", metadata.productionLocations.joinToString(", ")))
                }
            }

            val streams = sources.flatMap { it.mediaStreams }
            val audioStreams = streams.filter { it.kind == MediaServerMediaStreamKind.AUDIO }
            val subtitleStreams = streams.filter { it.kind == MediaServerMediaStreamKind.SUBTITLE }

            val languages = buildList {
                val original = audioStreams.firstOrNull { it.isDefault } ?: audioStreams.firstOrNull()
                original?.let(::languageName)?.let { add(Entry("Original Audio", it)) }
                if (audioStreams.isNotEmpty()) {
                    add(Entry("Audio", joined(audioStreams.mapNotNull(::languageName))))
                }
                if (subtitleStreams.isNotEmpty()) {
                    add(Entry("Subtitles", joined(subtitleStreams.mapNotNull(::languageName))))
                }
            }

            val accessibility = buildList {
                if (subtitleStreams.any { it.isHearingImpaired }) {
                    add(
                        Entry(
                            "SDH",
                            "Subtitles for the deaf and hard of hearing describe sounds beyond dialogue."
                        )
                    )
                }
                if (audioStreams.any(::isAudioDescription)) {
                    add(
                        Entry(
                            "AD",
                            "Audio description narrates what happens on screen between lines of dialogue."
                        )
                    )
                }
            }

            val video = videoEntries(streams.filter { it.kind == MediaServerMediaStreamKind.VIDEO })
            val audio = uniqued(
                audioStreams.map { stream ->
                    val name = trackName(stream)
                    Entry(name, audioDescription(stream, omittingLanguage = name))
                }
            )
            val subtitles = uniqued(
                subtitleStreams.map { stream ->
                    val name = trackName(stream)
                    Entry(name, subtitleDescription(stream, omittingLanguage = name))
                }
            )
            val file = fileEntries(sources)

            return MediaServerAboutSections(
                information = information,
                languages = languages,
                accessibility = accessibility,
                video = video,
                audio = audio,
                subtitles = subtitles,
                file = file
            )
        }

        private fun videoEntries(streams: List<MediaServerMediaStream>): List<Entry> {
            val entries = mutableListOf<Entry>()
            fun add(label: String, values: List<String?>) {
                val distinct = joined(values.filterNotNull())
                if (distinct.isNotEmpty()) entries.add(Entry(label, distinct))
            }
            add("Resolution", streams.map { stream ->
                val w = stream.width
                val h = stream.height
                if (w != null && h != null) "$w × $h" else null
            })
            add("Codec", streams.map { it.codec?.takeIf(String::isNotEmpty)?.uppercase(Locale.US) })
            add("Profile", streams.map { it.profile?.takeIf(String::isNotEmpty) })
            add("Dynamic Range", streams.map { it.videoRange?.takeIf(String::isNotEmpty)?.uppercase(Locale.US) })
            add("Dolby Vision", streams.map { stream ->
                if (!stream.extendedVideoType.equals("DolbyVision", ignoreCase = true)) {
                    null
                } else {
                    stream.extendedVideoSubTypeDescription?.takeIf(String::isNotEmpty)
                }
            })
            add("Bit Depth", streams.map { it.bitDepth?.let { d -> "$d-bit" } })
            add("Frame Rate", streams.map { it.averageFrameRate?.let(::frameRate) })
            add("Aspect Ratio", streams.map { it.aspectRatio?.takeIf(String::isNotEmpty) })
            add("Pixel Format", streams.map { it.pixelFormat?.takeIf(String::isNotEmpty) })
            add("Video Bitrate", streams.map { it.bitRate?.let(::bitrate) })
            return entries
        }

        private fun fileEntries(sources: List<MediaServerMediaSourceDescription>): List<Entry> {
            if (sources.isEmpty()) return emptyList()
            val entries = mutableListOf<Entry>()
            val containers = joined(sources.mapNotNull { it.container?.takeIf(String::isNotEmpty)?.uppercase(Locale.US) })
            if (containers.isNotEmpty()) {
                entries.add(Entry("Container", containers))
            }
            if (sources.size != 1) {
                entries.add(Entry("Files", sources.size.toString()))
                return entries
            }
            val source = sources.first()
            source.sizeInBytes?.let { entries.add(Entry("Size", formatFileSize(it))) }
            source.bitrate?.let { entries.add(Entry("Total Bitrate", bitrate(it))) }
            entries.add(Entry("Version", source.displayName))
            return entries
        }

        private fun trackName(stream: MediaServerMediaStream): String {
            return stream.title?.takeIf(String::isNotEmpty)
                ?: languageName(stream)
                ?: "Track ${stream.index}"
        }

        private fun bitrate(bitsPerSecond: Int): String {
            if (bitsPerSecond >= 10_000_000) {
                val mbps = (bitsPerSecond.toDouble() / 1_000_000.0).roundToLong()
                return "$mbps Mbps"
            }
            if (bitsPerSecond >= 1_000_000) {
                val formatted = String.format(Locale.US, "%.1f", bitsPerSecond.toDouble() / 1_000_000.0)
                return "$formatted Mbps"
            }
            return "${bitsPerSecond / 1000} kbps"
        }

        private fun frameRate(rate: Double): String {
            val formatted = String.format(Locale.US, "%.3f", rate)
                .trimEnd('0')
                .trimEnd('.')
            return "$formatted fps"
        }

        private fun formatFileSize(bytes: Long): String {
            return when {
                bytes >= 1_000_000_000L -> String.format(Locale.US, "%.2f GB", bytes.toDouble() / 1_000_000_000.0)
                bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes.toDouble() / 1_000_000.0)
                bytes >= 1_000L -> "${bytes / 1_000L} KB"
                else -> "$bytes B"
            }
        }

        private fun languageName(stream: MediaServerMediaStream): String? {
            return stream.displayLanguage?.takeIf(String::isNotEmpty)
                ?: stream.language?.takeIf(String::isNotEmpty)
        }

        private fun audioDescription(stream: MediaServerMediaStream, omittingLanguage: String): String {
            val parts = mutableListOf<String>()
            stream.codec?.takeIf(String::isNotEmpty)?.let { parts.add(it.uppercase(Locale.US)) }
            val layout = stream.channelLayout?.takeIf(String::isNotEmpty)
            if (layout != null) {
                parts.add(layout)
            } else if (stream.channels != null) {
                parts.add("${stream.channels} ch")
            }
            stream.bitDepth?.let { parts.add("$it-bit") }
            stream.bitRate?.let { parts.add(bitrate(it)) }
            stream.sampleRate?.let { parts.add("${it / 1000} kHz") }
            languageName(stream)?.takeIf { it != omittingLanguage }?.let { parts.add(it) }
            if (stream.isDefault) parts.add("Default")
            return if (parts.isEmpty()) "Undetermined" else parts.joinToString(" · ")
        }

        private fun subtitleDescription(stream: MediaServerMediaStream, omittingLanguage: String): String {
            val parts = mutableListOf<String>()
            stream.codec?.takeIf(String::isNotEmpty)?.let { parts.add(it.uppercase(Locale.US)) }
            languageName(stream)?.takeIf { it != omittingLanguage }?.let { parts.add(it) }
            if (stream.isExternal) parts.add("External")
            if (stream.isForced) parts.add("Forced")
            if (stream.isHearingImpaired) parts.add("SDH")
            if (stream.isDefault) parts.add("Default")
            return if (parts.isEmpty()) "Undetermined" else parts.joinToString(" · ")
        }

        private fun isAudioDescription(stream: MediaServerMediaStream): Boolean {
            val haystack = listOfNotNull(stream.displayTitle, stream.language).map { it.lowercase(Locale.US) }
            return haystack.any { it.contains("description") || it.contains(" ad") }
        }

        private fun joined(values: List<String>): String = uniqued(values).joinToString(", ")

        private fun <T> uniqued(values: List<T>): List<T> {
            val seen = LinkedHashSet<T>()
            return values.filter { seen.add(it) }
        }
    }
}
