package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.MessageDigest
import javax.net.ssl.SSLException

enum class MediaServerKind {
    EMBY,
    JELLYFIN,
    PLEX;

    val rawValue: String
        get() = name.lowercase()

    val title: String
        get() = when (this) {
            EMBY -> "Emby"
            JELLYFIN -> "Jellyfin"
            PLEX -> "Plex"
        }

    val credentialKey: String
        get() = "com.enchron.$rawValue.authenticated-server"
}

enum class MediaBrowserDialect {
    EMBY,
    JELLYFIN
}

sealed interface MediaServerLogin {
    data class Password(val address: String, val username: String, val password: String) : MediaServerLogin
    data class PlexToken(val address: String, val token: String, val userId: String) : MediaServerLogin
}

data class MediaServerCapabilities(
    val nextUp: Boolean = true,
    val specialFeatures: Boolean = true,
    val similarItems: Boolean = true
) {
    companion object {
        val ALL = MediaServerCapabilities(nextUp = true, specialFeatures = true, similarItems = true)
    }
}

enum class MediaServerItemKind(val wireValue: String) {
    MOVIE("Movie"),
    SERIES("Series"),
    SEASON("Season"),
    EPISODE("Episode"),
    BOX_SET("BoxSet"),
    FOLDER("Folder"),
    OTHER("Other");

    companion object {
        val ALL_SUPPORTED: List<MediaServerItemKind> = listOf(MOVIE, SERIES, SEASON, EPISODE, BOX_SET)
    }
}

data class MediaServerClientIdentity(
    val name: String = "Enchron",
    val version: String = "1.0.0",
    val deviceName: String = "PICO Space Pro",
    val deviceId: String = "enchron-pico-01"
)

data class MediaServerAuthenticatedServer(
    val kind: MediaServerKind = MediaServerKind.EMBY,
    val id: String,
    val name: String,
    val baseAddress: String,
    val accessToken: String,
    val userId: String
)

@Serializable
data class EmbyPublicSystemInfo(
    @SerialName("Id") val id: String,
    @SerialName("ServerName") val serverName: String,
    @SerialName("Version") val version: String,
    @SerialName("LocalAddresses") val localAddresses: List<String> = emptyList(),
    @SerialName("RemoteAddresses") val remoteAddresses: List<String> = emptyList()
)

@Serializable
data class EmbyPublicUser(
    @SerialName("Id") val id: String,
    @SerialName("Name") val name: String,
    @SerialName("ServerId") val serverId: String,
    @SerialName("HasPassword") val hasPassword: Boolean,
    @SerialName("HasConfiguredPassword") val hasConfiguredPassword: Boolean
)

data class MediaServerImageTags(
    val primary: String? = null,
    val logo: String? = null,
    val thumb: String? = null,
    val backdrops: List<String> = emptyList()
)

data class MediaServerUserData(
    val playbackPositionTicks: Long,
    val played: Boolean,
    val unplayedItemCount: Int? = null
)

data class MediaServerStudio(
    val name: String
)

enum class MediaServerMediaStreamKind(val wireValue: String) {
    VIDEO("Video"),
    AUDIO("Audio"),
    SUBTITLE("Subtitle"),
    UNKNOWN("Unknown");

    companion object {
        fun fromWire(value: String?): MediaServerMediaStreamKind {
            return entries.firstOrNull { it.wireValue.equals(value, ignoreCase = true) } ?: UNKNOWN
        }
    }
}

data class MediaServerMediaStream(
    val index: Int,
    val playbackIndex: Int? = null,
    val kind: MediaServerMediaStreamKind,
    val codec: String? = null,
    val language: String? = null,
    val displayLanguage: String? = null,
    val displayTitle: String? = null,
    val channels: Int? = null,
    val channelLayout: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val videoRange: String? = null,
    val extendedVideoType: String? = null,
    val extendedVideoSubTypeDescription: String? = null,
    val bitRate: Int? = null,
    val bitDepth: Int? = null,
    val sampleRate: Int? = null,
    val profile: String? = null,
    val averageFrameRate: Double? = null,
    val aspectRatio: String? = null,
    val pixelFormat: String? = null,
    val title: String? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val isExternal: Boolean = false,
    val isHearingImpaired: Boolean = false,
    val deliveryUrl: String? = null
) {
    val resolvedPlaybackIndex: Int?
        get() = if (isExternal) null else (playbackIndex ?: index)
}

data class MediaServerDefaultStreamIndexes(
    val video: Int? = null,
    val audio: Int? = null,
    val subtitle: Int? = null
)

data class MediaServerMediaSourceDescription(
    val id: String,
    val displayName: String,
    val container: String? = null,
    val sizeInBytes: Long? = null,
    val bitrate: Int? = null,
    val mediaStreams: List<MediaServerMediaStream> = emptyList()
)

data class MediaServerItemMetadata(
    val id: String,
    val name: String,
    val imageTags: MediaServerImageTags = MediaServerImageTags(),
    val overview: String? = null,
    val runTimeTicks: Long? = null,
    val userData: MediaServerUserData? = null,
    val entityTag: String? = null,
    val sizeInBytes: Long? = null,
    val productionYear: Int? = null,
    val officialRating: String? = null,
    val communityRating: Double? = null,
    val genres: List<String> = emptyList(),
    val studios: List<MediaServerStudio> = emptyList(),
    val people: List<MediaServerPerson> = emptyList(),
    val productionLocations: List<String> = emptyList(),
    val mediaSources: List<MediaServerMediaSourceDescription> = emptyList()
)

data class MediaServerMovie(val metadata: MediaServerItemMetadata)
data class MediaServerSeries(val metadata: MediaServerItemMetadata)
data class MediaServerSeason(
    val metadata: MediaServerItemMetadata,
    val seriesId: String,
    val indexNumber: Int? = null
)
data class MediaServerEpisode(
    val metadata: MediaServerItemMetadata,
    val seriesId: String,
    val seasonId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null
)
data class MediaServerBoxSet(val metadata: MediaServerItemMetadata)

sealed interface MediaServerLibraryItem {
    val metadata: MediaServerItemMetadata

    data class Movie(val movie: MediaServerMovie) : MediaServerLibraryItem {
        override val metadata: MediaServerItemMetadata get() = movie.metadata
    }

    data class Series(val series: MediaServerSeries) : MediaServerLibraryItem {
        override val metadata: MediaServerItemMetadata get() = series.metadata
    }

    data class Season(val season: MediaServerSeason) : MediaServerLibraryItem {
        override val metadata: MediaServerItemMetadata get() = season.metadata
    }

    data class Episode(val episode: MediaServerEpisode) : MediaServerLibraryItem {
        override val metadata: MediaServerItemMetadata get() = episode.metadata
    }

    data class BoxSet(val boxSet: MediaServerBoxSet) : MediaServerLibraryItem {
        override val metadata: MediaServerItemMetadata get() = boxSet.metadata
    }

    val isPlayable: Boolean
        get() = this is Movie || this is Episode

    val seasonOrNull: MediaServerSeason?
        get() = (this as? Season)?.season

    val episodeOrNull: MediaServerEpisode?
        get() = (this as? Episode)?.episode

    val itemKind: MediaServerItemKind
        get() = when (this) {
            is Movie -> MediaServerItemKind.MOVIE
            is Series -> MediaServerItemKind.SERIES
            is Season -> MediaServerItemKind.SEASON
            is Episode -> MediaServerItemKind.EPISODE
            is BoxSet -> MediaServerItemKind.BOX_SET
        }

    val evidenceKindName: String
        get() = when (this) {
            is Movie -> "movie"
            is Series -> "series"
            is Season -> "season"
            is Episode -> "episode"
            is BoxSet -> "boxSet"
        }
}

data class MediaServerLibraryView(
    val id: String,
    val name: String,
    val collectionType: String? = null,
    val imageTags: MediaServerImageTags = MediaServerImageTags()
) {
    val topLevelItemKinds: List<MediaServerItemKind>
        get() = when (collectionType?.lowercase()) {
            "tvshows" -> listOf(MediaServerItemKind.SERIES)
            "movies" -> listOf(MediaServerItemKind.MOVIE, MediaServerItemKind.BOX_SET)
            else -> listOf(MediaServerItemKind.MOVIE, MediaServerItemKind.SERIES, MediaServerItemKind.BOX_SET)
        }
}

data class MediaServerItemPage(
    val items: List<MediaServerLibraryItem>,
    val totalRecordCount: Int
) {
    companion object {
        fun sliced(items: List<MediaServerLibraryItem>, startIndex: Int?, limit: Int?): MediaServerItemPage {
            val start = (startIndex ?: 0).coerceIn(0, items.size)
            val end = if (limit != null) (start + limit.coerceAtLeast(0)).coerceAtMost(items.size) else items.size
            return MediaServerItemPage(items = items.subList(start, end), totalRecordCount = items.size)
        }
    }
}

enum class MediaServerItemSort(val wireValue: String) {
    SORT_NAME("SortName"),
    INDEX_NUMBER("IndexNumber"),
    DATE_CREATED("DateCreated"),
    DATE_PLAYED("DatePlayed"),
    PREMIERE_DATE("PremiereDate"),
    COMMUNITY_RATING("CommunityRating"),
    RUNTIME("Runtime"),
    RANDOM("Random")
}

enum class MediaServerSortOrder(val wireValue: String) {
    ASCENDING("Ascending"),
    DESCENDING("Descending")
}

data class MediaServerItemQuery(
    val sortBy: List<MediaServerItemSort> = listOf(MediaServerItemSort.SORT_NAME),
    val sortOrder: MediaServerSortOrder = MediaServerSortOrder.ASCENDING,
    val startIndex: Int? = null,
    val limit: Int? = null,
    val includeItemTypes: List<MediaServerItemKind>? = null,
    val recursive: Boolean = true
)

enum class MediaServerImageType(val wireValue: String) {
    PRIMARY("Primary"),
    BACKDROP("Backdrop"),
    LOGO("Logo"),
    THUMB("Thumb")
}

@ConsistentCopyVisibility
data class MediaServerImageSize private constructor(
    val maxWidth: Int?,
    val maxHeight: Int?
) {
    companion object {
        fun width(value: Int): MediaServerImageSize {
            if (value <= 0) throw MediaServerError.InvalidImageSize
            return MediaServerImageSize(maxWidth = value, maxHeight = null)
        }

        fun height(value: Int): MediaServerImageSize {
            if (value <= 0) throw MediaServerError.InvalidImageSize
            return MediaServerImageSize(maxWidth = null, maxHeight = value)
        }

        fun fitting(maxWidth: Int, maxHeight: Int): MediaServerImageSize {
            if (maxWidth <= 0 || maxHeight <= 0) throw MediaServerError.InvalidImageSize
            return MediaServerImageSize(maxWidth = maxWidth, maxHeight = maxHeight)
        }
    }
}

data class MediaServerMediaIdentity(val storageKey: String) {
    companion object {
        fun emby(serverId: String, itemId: String, mediaSourceId: String): MediaServerMediaIdentity =
            make("emby", listOf(serverId, itemId, mediaSourceId))

        fun make(scope: String, components: List<String>): MediaServerMediaIdentity =
            MediaServerMediaIdentity(sha256Key(listOf(scope) + components))
    }
}

data class MediaServerContentRevision(val storageKey: String) {
    companion object {
        fun emby(itemEntityTag: String, sizeInBytes: Long): MediaServerContentRevision =
            make(listOf("emby", itemEntityTag, sizeInBytes.toString()))

        fun embyByDuration(itemEntityTag: String, runTimeTicks: Long): MediaServerContentRevision =
            make(listOf("emby-item", itemEntityTag, runTimeTicks.toString()))

        fun make(components: List<String>): MediaServerContentRevision =
            MediaServerContentRevision(sha256Key(components))
    }
}

data class MediaServerVersionedIdentity(
    val mediaIdentity: MediaServerMediaIdentity,
    val contentRevision: MediaServerContentRevision
) {
    companion object {
        fun emby(
            serverId: String,
            itemId: String,
            mediaSourceId: String,
            itemEntityTag: String?,
            sizeInBytes: Long?,
            runTimeTicks: Long?
        ): MediaServerVersionedIdentity? {
            val tag = itemEntityTag?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val revision = when {
                sizeInBytes != null -> MediaServerContentRevision.emby(tag, sizeInBytes)
                runTimeTicks != null -> MediaServerContentRevision.embyByDuration(tag, runTimeTicks)
                else -> return null
            }
            return MediaServerVersionedIdentity(
                mediaIdentity = MediaServerMediaIdentity.emby(serverId, itemId, mediaSourceId),
                contentRevision = revision
            )
        }

        fun mediaServer(
            provider: String,
            serverId: String,
            itemId: String,
            mediaSourceId: String,
            itemEntityTag: String?,
            sizeInBytes: Long?,
            runTimeTicks: Long?
        ): MediaServerVersionedIdentity? {
            if (provider == "emby") {
                return emby(serverId, itemId, mediaSourceId, itemEntityTag, sizeInBytes, runTimeTicks)
            }
            val tag = itemEntityTag?.takeIf { it.isNotEmpty() } ?: return null
            val revision = when {
                sizeInBytes != null -> MediaServerContentRevision.make(listOf(provider, tag, "size", sizeInBytes.toString()))
                runTimeTicks != null -> MediaServerContentRevision.make(listOf(provider, tag, "duration", runTimeTicks.toString()))
                else -> return null
            }
            return MediaServerVersionedIdentity(
                mediaIdentity = MediaServerMediaIdentity.make(provider, listOf(serverId, itemId, mediaSourceId)),
                contentRevision = revision
            )
        }
    }
}

internal fun sha256Hex(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun sha256Key(components: List<String>): String {
    return sha256Hex(components.joinToString("\u001f").toByteArray(Charsets.UTF_8))
}

data class MediaServerMediaSource(
    val id: String,
    val displayName: String,
    val container: String? = null,
    val sizeInBytes: Long? = null,
    val mediaStreams: List<MediaServerMediaStream> = emptyList(),
    val defaultStreamIndexes: MediaServerDefaultStreamIndexes = MediaServerDefaultStreamIndexes(),
    val directPlayUrl: String,
    val versionedIdentity: MediaServerVersionedIdentity? = null
)

data class MediaServerPlaybackSession(
    val id: String,
    val mediaSources: List<MediaServerMediaSource>
)

data class MediaServerPlaybackReport(
    val itemId: String,
    val mediaSourceId: String,
    val playSessionId: String,
    val positionTicks: Long,
    val durationTicks: Long? = null,
    val audioStreamIndex: Int? = null,
    val subtitleStreamIndex: Int? = null,
    val isPaused: Boolean = false,
    val progressEvent: ProgressEvent? = null
) {
    enum class ProgressEvent(val wireValue: String) {
        TIME_UPDATE("TimeUpdate"),
        PAUSE("Pause"),
        UNPAUSE("Unpause"),
        AUDIO_TRACK_CHANGE("AudioTrackChange"),
        SUBTITLE_TRACK_CHANGE("SubtitleTrackChange")
    }
}

sealed class MediaServerError(message: String) : IOException(message) {
    data object InvalidBaseAddress : MediaServerError("The media server address is invalid.")
    data object InvalidImageSize : MediaServerError("The requested media image size is invalid.")
    data object InvalidResponse : MediaServerError("The media server returned an invalid response.")
    data object NotAuthenticated : MediaServerError("Sign in to the media server before playing this item.")
    data class HttpStatus(val statusCode: Int) : MediaServerError("The media server returned HTTP status $statusCode.")
    data class MissingRequiredField(val field: String) : MediaServerError("The media response is missing $field.")
    data class ChildrenUnavailable(val itemId: String) : MediaServerError("The requested media collection is unavailable.")
    data class DirectPlayUnavailable(val itemId: String) : MediaServerError("The server did not provide a direct-play media source.")
    data class ExternalSubtitleUnavailable(val streamIndex: Int) : MediaServerError("The server did not provide external subtitle track $streamIndex.")
    data class MediaSourceUnavailable(val itemId: String, val mediaSourceId: String) : MediaServerError("The selected media source is unavailable.")
}

data class RemoteConnectionEndpoint(val host: String, val port: Int)

enum class RemoteConnectionFailure(val userMessage: String) {
    CREDENTIALS_REJECTED("Credentials rejected. Check your username and password."),
    SERVER_UNREACHABLE("Server unreachable. Check the address and your network connection."),
    INVALID_ADDRESS("Invalid address. Check the server address and try again."),
    REQUIRES_HTTPS("This server requires HTTPS. Add https:// to the address and try again.");

    fun asException(): RemoteConnectionFailureException = RemoteConnectionFailureException(this)
}

class RemoteConnectionFailureException(
    val failure: RemoteConnectionFailure
) : IOException(failure.userMessage)

class RemoteConnectionFailureDiagnoser(
    private val tlsProbe: suspend (RemoteConnectionEndpoint) -> Boolean = { false }
) {
    suspend fun diagnose(error: Throwable, attemptedUrl: String): RemoteConnectionFailure {
        if (error is RemoteConnectionFailureException) return error.failure
        val uri = runCatching { URI(attemptedUrl) }.getOrNull()
        if (uri != null && uri.scheme.equals("http", ignoreCase = true)) {
            val host = uri.host
            val port = if (uri.port > 0) uri.port else 80
            if (!host.isNullOrBlank() && port in 1..65535 && tlsProbe(RemoteConnectionEndpoint(host, port))) {
                return RemoteConnectionFailure.REQUIRES_HTTPS
            }
        }
        return RemoteConnectionFailure.SERVER_UNREACHABLE
    }

    companion object {
        val DEFAULT = RemoteConnectionFailureDiagnoser()
    }
}

enum class MediaSourceReadFailure {
    TRANSPORT_INTERRUPTED,
    RESOURCE_MISSING,
    ACCESS_DENIED,
    INVALID_DATA;

    fun asException(cause: Throwable? = null): MediaSourceReadFailureException =
        MediaSourceReadFailureException(this, cause)

    companion object {
        fun fromHttpStatus(statusCode: Int): MediaSourceReadFailure? = when (statusCode) {
            401, 403 -> ACCESS_DENIED
            404, 410 -> RESOURCE_MISSING
            408, 429, 500, 502, 503, 504 -> TRANSPORT_INTERRUPTED
            416 -> INVALID_DATA
            else -> null
        }

        fun classify(error: Throwable): MediaSourceReadFailure? {
            var current: Throwable? = error
            val visited = HashSet<Throwable>()
            while (current != null && visited.add(current)) {
                when (current) {
                    is MediaSourceReadFailureException -> return current.failure
                    is SSLException,
                    is SocketTimeoutException,
                    is ConnectException,
                    is UnknownHostException,
                    is NoRouteToHostException,
                    is SocketException -> return TRANSPORT_INTERRUPTED
                }
                current = current.cause
            }
            return null
        }
    }
}

class MediaSourceReadFailureException(
    val failure: MediaSourceReadFailure,
    cause: Throwable? = null
) : IOException(failure.name, cause)

object MediaServerCatalogOrder {
    fun <T> order(
        values: List<T>,
        numberOf: (T) -> Int?,
        nameOf: (T) -> String
    ): List<T> {
        val numbered = values.mapIndexedNotNull { index, value ->
            numberOf(value)?.let { Triple(index, it, value) }
        }
        if (numbered.isEmpty()) {
            return values.withIndex().sortedWith { left, right ->
                val cmp = NaturalMediaNameOrder.compare(nameOf(left.value), nameOf(right.value))
                if (cmp == 0) left.index.compareTo(right.index) else cmp
            }.map { it.value }
        }
        val sorted = numbered.sortedWith { left, right ->
            val cmp = left.second.compareTo(right.second)
            if (cmp == 0) left.first.compareTo(right.first) else cmp
        }
        var next = 0
        return values.map { value ->
            if (numberOf(value) == null) {
                value
            } else {
                sorted[next++].third
            }
        }
    }
}

@Serializable
data class MediaServerConfig(
    val id: String,
    val kind: MediaServerKind,
    val displayName: String,
    val baseUrl: String,
    val userId: String = "",
    val clientDeviceId: String = "enchron-pico-01"
)

data class MediaServerLibrary(
    val id: String,
    val title: String,
    val collectionType: String = ""
)

data class MediaServerExternalSubtitle(
    val streamIndex: Int,
    val deliveryIndex: Int,
    val language: String,
    val title: String,
    val codec: String,
    val deliveryUrl: String
)

data class MediaServerPerson(
    val id: String? = null,
    val name: String,
    val role: String? = null,
    val type: String? = null,
    val avatarUrl: String? = null,
    val primaryImageTag: String? = null
)

data class MediaServerVersion(
    val id: String,
    val name: String,
    val container: String,
    val sizeBytes: Long,
    val bitrate: Long,
    val supportsDirectPlay: Boolean,
    val streamUrl: String,
    val externalSubtitles: List<MediaServerExternalSubtitle> = emptyList(),
    val videoResolution: String = "",
    val videoCodec: String = "",
    val videoRange: String = "",
    val audioSummary: String = "",
    val subtitleSummary: String = "",
    val playSessionId: String? = null,
    val defaultAudioStreamIndex: Int? = null,
    val defaultSubtitleStreamIndex: Int? = null
)

data class MediaServerItem(
    val id: String,
    val serverId: String,
    val serverKind: MediaServerKind,
    val title: String,
    val kind: MediaServerItemKind,
    val overview: String = "",
    val year: Int? = null,
    val runtimeUs: Long = 0L,
    val resumePositionUs: Long = 0L,
    val watched: Boolean = false,
    val seriesId: String? = null,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val primaryExtraKey: String? = null,
    val versions: List<MediaServerVersion> = emptyList(),
    val primaryArtworkUrl: String? = null,
    val thumbUrl: String? = null,
    val backdropUrl: String? = null,
    val logoUrl: String? = null,
    val genres: List<String> = emptyList(),
    val officialRating: String? = null,
    val communityRating: Double? = null,
    val people: List<MediaServerPerson> = emptyList(),
    val unplayedCount: Int? = null
)

data class MediaServerDetailBundle(
    val item: MediaServerItem,
    val seasons: List<MediaServerItem> = emptyList(),
    val selectedSeasonId: String? = null,
    val episodes: List<MediaServerItem> = emptyList(),
    val specialFeatures: List<MediaServerItem> = emptyList(),
    val relatedItems: List<MediaServerItem> = emptyList(),
    val primaryPlaybackItem: MediaServerItem? = null,
    val isLoading: Boolean = false
)

data class MediaServerAuthSession(
    val userId: String,
    val accessToken: String,
    val serverName: String
)

data class PlexPinResponse(
    val id: Long,
    val code: String,
    val expiresAtEpochMs: Long,
    val authToken: String? = null
)
