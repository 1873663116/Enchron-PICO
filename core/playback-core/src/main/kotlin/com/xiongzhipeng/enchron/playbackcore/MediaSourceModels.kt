package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.net.URI
import java.util.Locale

@Serializable
enum class MediaSourceStreamCategory {
    @SerialName("video")
    VIDEO,

    @SerialName("audio")
    AUDIO,

    @SerialName("subtitle")
    SUBTITLE,

    @SerialName("other")
    OTHER
}

@Serializable
enum class PlaybackMediaKind {
    @SerialName("video")
    VIDEO,

    @SerialName("audioOnly")
    AUDIO_ONLY,

    @SerialName("unsupported")
    UNSUPPORTED
}

@Serializable
data class MediaSourceVideoInformation(
    val width: Int,
    val height: Int,
    val nominalFrameRate: Double,
    val reorderDepth: Int = 0,
    val decodedBytesPerPixel: Double = 0.0,
    val bitsPerRawSample: Int = 0,
    val colorPrimaries: String,
    val transferFunction: String,
    val yCbCrMatrix: String,
    val colorRange: String,
    val projectionKind: String
)

@Serializable
data class MediaSourceAudioInformation(
    val sampleRate: Int,
    val channelCount: Int
)

@Serializable
data class MediaSourceStreamInformation(
    val streamIndex: Int,
    val streamID: Int? = null,
    val category: MediaSourceStreamCategory,
    val codecID: Int,
    val codecName: String,
    val codecTag: Long,
    val language: String? = null,
    val title: String? = null,
    val disposition: Int,
    val video: MediaSourceVideoInformation? = null,
    val audio: MediaSourceAudioInformation? = null
) {
    val id: Int
        get() = streamIndex

    fun replacingLanguage(newLanguage: String): MediaSourceStreamInformation {
        return copy(language = newLanguage)
    }

    val codecTagString: String
        get() {
            val bytes = ByteArray(4) { shift ->
                ((codecTag ushr (shift * 8)) and 0xFFL).toByte()
            }
            val zeroIdx = bytes.indexOf(0)
            val end = if (zeroIdx >= 0) zeroIdx else bytes.size
            return bytes.copyOfRange(0, end).decodeToString()
        }

    val supportsPlaybackAudio: Boolean
        get() {
            val info = audio ?: return false
            if (info.sampleRate <= 0 || info.channelCount <= 0) return false
            return codecName in SUPPORTED_AUDIO_CODECS || codecName.startsWith("pcm_")
        }

    val supportsPlaybackSubtitle: Boolean
        get() = codecName in SUPPORTED_SUBTITLE_CODECS

    companion object {
        private val SUPPORTED_AUDIO_CODECS = setOf(
            "aac", "ac3", "eac3", "mp2", "mp3", "alac", "opus", "vorbis", "flac",
            "dca", "dts", "truehd", "apac"
        )

        private val SUPPORTED_SUBTITLE_CODECS = setOf(
            "ass", "ssa", "subrip", "webvtt", "mov_text",
            "hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle"
        )
    }
}

@Serializable
data class MediaSourceInformation(
    val containerFormat: String,
    val durationSeconds: Double,
    val streams: List<MediaSourceStreamInformation>,
    val containerSupportsSourceFormatDescription: Boolean = false,
    val dolbyVisionProfile: Int = 0,
    val dolbyVisionCrossCompatibilityID: Int = 0,
    val dolbyVisionHasEnhancementLayer: Boolean = false,
    val hasStereoVideoEnhancementLayer: Boolean = false
) {
    fun fillingStreamLanguages(languages: Map<Int, String>): MediaSourceInformation {
        if (languages.isEmpty()) return this
        return copy(
            streams = streams.map { stream ->
                val sid = stream.streamID
                if (stream.language == null &&
                    (stream.category == MediaSourceStreamCategory.AUDIO ||
                        stream.category == MediaSourceStreamCategory.SUBTITLE) &&
                    sid != null &&
                    languages.containsKey(sid)
                ) {
                    stream.replacingLanguage(languages.getValue(sid))
                } else {
                    stream
                }
            }
        )
    }

    val firstUnsupportedVideoStream: MediaSourceStreamInformation?
        get() = streams.firstOrNull { stream ->
            stream.category == MediaSourceStreamCategory.VIDEO &&
                stream.codecName == "h264" &&
                (stream.video?.bitsPerRawSample ?: 0) > 8
        }

    val playbackMediaKind: PlaybackMediaKind
        get() = when {
            streams.any { it.category == MediaSourceStreamCategory.VIDEO } -> PlaybackMediaKind.VIDEO
            streams.any { it.category == MediaSourceStreamCategory.AUDIO } -> PlaybackMediaKind.AUDIO_ONLY
            else -> PlaybackMediaKind.UNSUPPORTED
        }

    val playbackAudioTracks: List<PlaybackAudioTrack>
        get() = streams.mapNotNull { stream ->
            val audio = stream.audio
            if (stream.category != MediaSourceStreamCategory.AUDIO || !stream.supportsPlaybackAudio || audio == null) {
                null
            } else {
                PlaybackAudioTrack(
                    streamIndex = stream.streamIndex,
                    codecName = stream.codecName,
                    sampleRate = audio.sampleRate,
                    channelCount = audio.channelCount,
                    language = stream.language,
                    title = stream.title
                )
            }
        }

    val playbackSubtitleTracks: List<PlaybackSubtitleTrack>
        get() = streams.mapNotNull { stream ->
            if (stream.category != MediaSourceStreamCategory.SUBTITLE || !stream.supportsPlaybackSubtitle) {
                null
            } else {
                PlaybackSubtitleTrack(
                    id = "ffmpeg.subtitle.${stream.streamIndex}",
                    streamIndex = stream.streamIndex,
                    codecName = stream.codecName,
                    language = stream.language,
                    title = stream.title
                )
            }
        }
}

object PlaybackLanguageName {
    private val ISO639_2_TO_1 = mapOf(
        "eng" to "en",
        "fra" to "fr",
        "fre" to "fr",
        "deu" to "de",
        "ger" to "de",
        "spa" to "es",
        "ita" to "it",
        "jpn" to "ja",
        "kor" to "ko",
        "zho" to "zh",
        "chi" to "zh",
        "por" to "pt",
        "rus" to "ru",
        "ara" to "ar",
        "hin" to "hi",
        "nld" to "nl",
        "dut" to "nl",
        "pol" to "pl",
        "swe" to "sv",
        "nor" to "no",
        "dan" to "da",
        "fin" to "fi",
        "tur" to "tr",
        "ces" to "cs",
        "cze" to "cs",
        "ell" to "el",
        "gre" to "el",
        "heb" to "he",
        "tha" to "th",
        "vie" to "vi",
        "ind" to "id",
        "ukr" to "uk"
    )

    private val KNOWN_ISO_LANGUAGES: Set<String> = Locale.getISOLanguages().toSet()

    fun display(code: String, displayLocale: Locale = Locale.ENGLISH): String? {
        val trimmed = code.trim()
        if (trimmed.isEmpty() || trimmed.equals("und", ignoreCase = true)) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        val normalized = ISO639_2_TO_1[lower] ?: lower
        if (normalized in KNOWN_ISO_LANGUAGES) {
            val localized = Locale.forLanguageTag(normalized).getDisplayLanguage(displayLocale)
            if (localized.isNotBlank() && !localized.equals(normalized, ignoreCase = true)) {
                return localized.replaceFirstChar { ch ->
                    if (ch.isLowerCase()) ch.titlecase(displayLocale) else ch.toString()
                }
            }
        }
        return trimmed.uppercase(Locale.ROOT)
    }
}

@Serializable
data class PlaybackAudioTrack(
    val streamIndex: Int,
    val codecName: String,
    val sampleRate: Int,
    val channelCount: Int,
    val language: String? = null,
    val title: String? = null
) {
    val label: String
        get() {
            val prefix = title?.takeIf { it.isNotBlank() }
                ?: language?.let { PlaybackLanguageName.display(it) }
                ?: "Track $streamIndex"
            return "$prefix · $codecName · ${channelCount}ch"
        }
}

@Serializable
data class PlaybackSubtitleTrack(
    val id: String,
    val streamIndex: Int,
    val codecName: String,
    val language: String? = null,
    val title: String? = null
) {
    val label: String
        get() = title?.takeIf { it.isNotBlank() }
            ?: language?.let { PlaybackLanguageName.display(it) }
            ?: "Subtitle $streamIndex"

    fun externalTrack(source: PlaybackExternalSubtitleSource): PlaybackSubtitleTrack {
        return PlaybackSubtitleTrack(
            id = "external.subtitle.${source.id}.$streamIndex",
            streamIndex = streamIndex,
            codecName = codecName,
            language = language,
            title = title ?: source.displayName
        )
    }
}

data class PlaybackExternalSubtitleSource(
    val id: String,
    val locator: String,
    val displayName: String
)

data class PlaybackSubtitleCue(
    val id: String,
    val trackID: String,
    val startSeconds: Double,
    val endSeconds: Double,
    val text: String
) {
    val durationSeconds: Double
        get() = (endSeconds - startSeconds).coerceAtLeast(0.0)
}

enum class PlaybackSubtitleFrameKind {
    BITMAP,
    LIBASS,
    TEXT
}

data class PlaybackSubtitleFrame(
    val kind: PlaybackSubtitleFrameKind,
    val canvasWidth: Int,
    val canvasHeight: Int,
    val contentX: Int,
    val contentY: Int,
    val contentWidth: Int,
    val contentHeight: Int,
    val bytesPerRow: Int,
    val premultipliedBGRA: ByteArray,
    val changeIdentifier: Long
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PlaybackSubtitleFrame) return false
        return kind == other.kind &&
            canvasWidth == other.canvasWidth &&
            canvasHeight == other.canvasHeight &&
            contentX == other.contentX &&
            contentY == other.contentY &&
            contentWidth == other.contentWidth &&
            contentHeight == other.contentHeight &&
            bytesPerRow == other.bytesPerRow &&
            changeIdentifier == other.changeIdentifier &&
            premultipliedBGRA.contentEquals(other.premultipliedBGRA)
    }

    override fun hashCode(): Int {
        var result = kind.hashCode()
        result = 31 * result + changeIdentifier.hashCode()
        result = 31 * result + contentWidth
        result = 31 * result + contentHeight
        return result
    }
}

data class PlaybackAudioTrackPreference(
    val languageCode: String? = null,
    val displayName: String? = null,
    val codecName: String? = null,
    val channelCount: Int? = null
)

sealed class PlaybackInitialAudioSelection {
    data class StreamIndex(val index: Int) : PlaybackInitialAudioSelection()
    data class Preference(val preference: PlaybackAudioTrackPreference) : PlaybackInitialAudioSelection()
}

object PlaybackAudioTrackMatcher {
    fun streamIndex(
        selection: PlaybackInitialAudioSelection,
        tracks: List<PlaybackAudioTrack>
    ): Int? {
        return when (selection) {
            is PlaybackInitialAudioSelection.StreamIndex ->
                if (tracks.any { it.streamIndex == selection.index }) selection.index else null
            is PlaybackInitialAudioSelection.Preference ->
                bestTrack(selection.preference, tracks)?.streamIndex
        }
    }

    private fun bestTrack(
        preference: PlaybackAudioTrackPreference,
        tracks: List<PlaybackAudioTrack>
    ): PlaybackAudioTrack? {
        if (tracks.isEmpty()) return null
        val language = normalizedLanguage(preference.languageCode)
        val name = normalizedName(preference.displayName)
        if (language == null && name == null) return null
        val candidates = when {
            language != null -> {
                val matches = tracks.filter { normalizedLanguage(it.language) == language }
                when {
                    matches.isNotEmpty() -> matches
                    name != null -> tracks.filter { normalizedName(it.label) == name }
                    else -> return null
                }
            }
            name != null -> tracks.filter { normalizedName(it.label) == name }
            else -> return null
        }
        if (candidates.isEmpty()) return null
        val codec = normalizedName(preference.codecName)
        val channels = preference.channelCount
        return candidates.withIndex().maxWithOrNull(
            compareBy<IndexedValue<PlaybackAudioTrack>>(
                { item ->
                    var score = 0
                    if (name != null && normalizedName(item.value.label) == name) score += 8
                    if (channels != null && item.value.channelCount == channels) score += 4
                    if (codec != null && normalizedName(item.value.codecName) == codec) score += 2
                    score
                },
                { -it.index }
            )
        )?.value
    }

    private fun normalizedLanguage(value: String?): String? {
        val trimmed = value?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (trimmed.isEmpty() || trimmed == "und" || trimmed == "unknown") return null
        return trimmed
    }

    private fun normalizedName(value: String?): String? {
        val trimmed = value?.trim()?.lowercase(Locale.ROOT) ?: return null
        return trimmed.ifEmpty { null }
    }
}

object FFmpegSourceLocator {
    fun argument(uriString: String): String {
        val uri = runCatching { URI(uriString) }.getOrNull() ?: return uriString
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path ?: uriString
        }
        return uriString
    }

    fun isMovFamilyContainer(information: MediaSourceInformation?): Boolean {
        val format = information?.containerFormat ?: return false
        val tokens = format.split(',').map { it.trim().lowercase(Locale.ROOT) }
        return tokens.any { it in MOV_FAMILY_TOKENS }
    }

    fun containerMimeOverride(information: MediaSourceInformation?): String? {
        return if (isMovFamilyContainer(information)) "video/mp4" else null
    }

    private val MOV_FAMILY_TOKENS = setOf("mov", "mp4", "m4a", "3gp", "3g2", "mj2")
}

data class PlaybackSourceDescription(
    val epoch: Long?,
    val information: MediaSourceInformation,
    val audioTracks: List<PlaybackAudioTrack>,
    val subtitleTracks: List<PlaybackSubtitleTrack>
) {
    val mediaKind: PlaybackMediaKind
        get() = information.playbackMediaKind

    val durationSeconds: Double
        get() = information.durationSeconds

    val streamCount: Int
        get() = information.streams.size
}
