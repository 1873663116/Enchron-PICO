package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File

enum class MediaOriginKind {
    LOCAL_FILE,
    LOCAL_BLURAY,
    SMB,
    WEBDAV,
    EMBY,
    JELLYFIN,
    PLEX,
    MOONLIGHT_STREAM
}

data class PlaybackQueueItem(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val overview: String = "",
    val originKind: MediaOriginKind = MediaOriginKind.LOCAL_FILE,
    val localPath: String? = null,
    val seriesScopeKey: String? = null,
    val resumePositionUs: Long = 0L,
    val bluRayPlaylistId: Int? = null,
    val byteSourceFactory: (() -> MediaByteSource)? = null,
    val onPlaybackProgress: ((positionUs: Long, durationUs: Long, isPaused: Boolean) -> Unit)? = null
)

@Serializable
data class ViewingStateRecord(
    val mediaId: String,
    val positionUs: Long,
    val durationUs: Long,
    val watched: Boolean,
    val updatedAtEpochMs: Long
)

class ViewingStateStore(
    private val backingFile: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val records = LinkedHashMap<String, ViewingStateRecord>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun recordProgress(mediaId: String, positionUs: Long, durationUs: Long, nowMs: Long = System.currentTimeMillis()): ViewingStateRecord {
        val safePos = positionUs.coerceAtLeast(0L)
        val safeDur = durationUs.coerceAtLeast(0L)
        val fraction = if (safeDur > 0L) safePos.toDouble() / safeDur.toDouble() else 0.0
        val isWatched = safeDur > 0L && fraction >= WATCHED_FRACTION_THRESHOLD
        val effectivePos = when {
            isWatched -> 0L
            safePos < RESUME_MIN_US -> 0L
            else -> safePos
        }
        val rec = ViewingStateRecord(
            mediaId = mediaId,
            positionUs = effectivePos,
            durationUs = safeDur,
            watched = isWatched,
            updatedAtEpochMs = nowMs
        )
        records[mediaId] = rec
        persistToDisk()
        return rec
    }

    @Synchronized
    fun get(mediaId: String): ViewingStateRecord? = records[mediaId]

    @Synchronized
    fun allRecords(): List<ViewingStateRecord> = records.values.toList()

    @Synchronized
    fun clear() {
        records.clear()
        backingFile?.delete()
    }

    private fun loadFromDisk() {
        val file = backingFile ?: return
        if (!file.exists()) return
        runCatching {
            val list = json.decodeFromString<List<ViewingStateRecord>>(file.readText(Charsets.UTF_8))
            list.forEach { records[it.mediaId] = it }
        }
    }

    private fun persistToDisk() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                json.encodeToString(ListSerializer(ViewingStateRecord.serializer()), records.values.toList()),
                Charsets.UTF_8
            )
        }
    }

    companion object {
        const val WATCHED_FRACTION_THRESHOLD: Double = 0.95
        const val RESUME_MIN_US: Long = 10_000_000L
    }
}

@Serializable
data class TrackPreferenceRecord(
    val scopeKey: String,
    val preferredAudioLanguage: String? = null,
    val preferredAudioTitle: String? = null,
    val preferredSubtitleLanguage: String? = null,
    val preferredSubtitleTitle: String? = null,
    val subtitlesDisabled: Boolean = false
)

class TrackPreferenceStore(
    private val backingFile: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val prefs = LinkedHashMap<String, TrackPreferenceRecord>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun saveAudioPreference(scopeKey: String, language: String?, title: String?) {
        val prev = prefs[scopeKey] ?: TrackPreferenceRecord(scopeKey)
        prefs[scopeKey] = prev.copy(
            preferredAudioLanguage = language?.takeIf { it.isNotBlank() },
            preferredAudioTitle = title?.takeIf { it.isNotBlank() }
        )
        persistToDisk()
    }

    @Synchronized
    fun saveSubtitlePreference(scopeKey: String, language: String?, title: String?, disabled: Boolean) {
        val prev = prefs[scopeKey] ?: TrackPreferenceRecord(scopeKey)
        prefs[scopeKey] = prev.copy(
            preferredSubtitleLanguage = if (disabled) null else language?.takeIf { it.isNotBlank() },
            preferredSubtitleTitle = if (disabled) null else title?.takeIf { it.isNotBlank() },
            subtitlesDisabled = disabled
        )
        persistToDisk()
    }

    @Synchronized
    fun get(scopeKey: String): TrackPreferenceRecord? = prefs[scopeKey]

    @Synchronized
    fun clear() {
        prefs.clear()
        backingFile?.delete()
    }

    private fun loadFromDisk() {
        val file = backingFile ?: return
        if (!file.exists()) return
        runCatching {
            val list = json.decodeFromString<List<TrackPreferenceRecord>>(file.readText(Charsets.UTF_8))
            list.forEach { prefs[it.scopeKey] = it }
        }
    }

    private fun persistToDisk() {
        val file = backingFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                json.encodeToString(ListSerializer(TrackPreferenceRecord.serializer()), prefs.values.toList()),
                Charsets.UTF_8
            )
        }
    }
}

@Serializable
data class FormatPreferenceRecord(
    val mediaId: String,
    val projectionKind: String,
    val horizontalFieldOfViewDegrees: Int? = null,
    val viewPackingKind: String,
    val updatedAtEpochMs: Long
) {
    fun applyTo(source: VideoPictureFormat): VideoPictureFormat {
        val projection = runCatching { VideoProjectionKind.valueOf(projectionKind) }
            .getOrDefault(VideoProjectionKind.RECTANGULAR)
        val packing = runCatching { VideoViewPackingKind.valueOf(viewPackingKind) }
            .getOrDefault(VideoViewPackingKind.MONO)
        return source.copy(
            projectionKind = projection,
            horizontalFieldOfViewDegrees = VideoPictureFormat.normalizedHorizontalFovDegrees(
                projectionKind = projection,
                explicitDegrees = horizontalFieldOfViewDegrees
            ),
            viewPackingKind = packing,
            isUserOverride = true
        )
    }
}

class FormatPreferenceStore(
    private val backingFile: File? = null
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val records = LinkedHashMap<String, FormatPreferenceRecord>()

    init {
        loadFromDisk()
    }

    @Synchronized
    fun save(
        mediaId: String,
        format: VideoPictureFormat,
        nowMs: Long = System.currentTimeMillis()
    ): FormatPreferenceRecord {
        val normalized = format.normalized()
        val persistedFov = when (normalized.projectionKind) {
            VideoProjectionKind.RECTANGULAR -> null
            else -> normalized.horizontalFieldOfViewDegrees
        }
        val record = FormatPreferenceRecord(
            mediaId = mediaId,
            projectionKind = normalized.projectionKind.name,
            horizontalFieldOfViewDegrees = persistedFov,
            viewPackingKind = normalized.viewPackingKind.name,
            updatedAtEpochMs = nowMs
        )
        records[mediaId] = record
        persistToDisk()
        return record
    }

    @Synchronized
    fun remove(mediaId: String) {
        if (records.remove(mediaId) != null) {
            persistToDisk()
        }
    }

    @Synchronized
    fun get(mediaId: String): FormatPreferenceRecord? = records[mediaId]

    @Synchronized
    fun allRecords(): List<FormatPreferenceRecord> = records.values.toList()

    @Synchronized
    fun clear() {
        records.clear()
        backingFile?.delete()
    }

    private fun loadFromDisk() {
        val file = backingFile ?: return
        if (!file.exists()) return
        runCatching {
            val list = json.decodeFromString<List<FormatPreferenceRecord>>(file.readText(Charsets.UTF_8))
            list.forEach { records[it.mediaId] = it }
        }
    }

    private fun persistToDisk() {
        val file = backingFile ?: return
        runCatching {
            if (records.isEmpty()) {
                file.delete()
                return
            }
            file.parentFile?.mkdirs()
            file.writeText(
                json.encodeToString(ListSerializer(FormatPreferenceRecord.serializer()), records.values.toList()),
                Charsets.UTF_8
            )
        }
    }
}

sealed interface PlaybackUserVisibleIssue {
    val code: String
    val title: String
    val detail: String
    val locksPlaybackUntilStopped: Boolean

    data class ServerCertificateChanged(
        val host: String,
        val previousFingerprint: String,
        val observedFingerprint: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "ServerCertificateChanged"
        override val title: String = "Server certificate changed"
        override val detail: String = "Certificate fingerprint for $host changed from $previousFingerprint to $observedFingerprint. Stop playback and verify server trust."
        override val locksPlaybackUntilStopped: Boolean = true
    }

    data class SourceUnavailable(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "SourceUnavailable"
        override val locksPlaybackUntilStopped: Boolean = false
    }

    data class UnsupportedFormat(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "UnsupportedFormat"
        override val locksPlaybackUntilStopped: Boolean = false
    }

    data class NetworkInterrupted(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "NetworkInterrupted"
        override val locksPlaybackUntilStopped: Boolean = false
    }
}

data class ExternalVideoSessionDescriptor(
    val sessionId: String,
    val title: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val onSurfaceReady: (android.view.Surface) -> Unit,
    val onSurfaceDetached: () -> Unit,
    val onStopRequested: () -> Unit
)

enum class PlayerMenuRoute {
    NONE,
    ROOT,
    AUDIO_TRACKS,
    SUBTITLE_TRACKS,
    PICTURE_FORMAT,
    PLAYBACK_SPEED,
    ENVIRONMENTS
}

data class PlaybackUiState(
    val isActive: Boolean = false,
    val queue: List<PlaybackQueueItem> = emptyList(),
    val currentQueueIndex: Int = -1,
    val presentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val environment: CinemaEnvironmentId = CinemaEnvironmentId.QUIET_ROOM,
    val cardEnvironment: CinemaEnvironmentId = CinemaEnvironmentId.defaultCardEnvironment,
    val appearance: EnvironmentAppearance = EnvironmentAppearance.LIGHT,
    val dockedHeightMeters: Float = 0.5f,
    val dockedDistanceMeters: Float = 12.0f,
    val dockedElevationDegrees: Float = 0.0f,
    val reflectionLod: Float = 4.5f,
    val reflectionGain: Float = 0.88f,
    val autoHideSeconds: Int = 8,
    val playbackShortcutsEnabled: Boolean = true,
    val controlsVisible: Boolean = true,
    val precisionTimelineExpanded: Boolean = false,
    val activeMenu: PlayerMenuRoute = PlayerMenuRoute.NONE,
    val externalSession: ExternalVideoSessionDescriptor? = null,
    val activeIssue: PlaybackUserVisibleIssue? = null,
    val pipeline: PlaybackPipelineSnapshot = PlaybackPipelineSnapshot()
) {
    val currentItem: PlaybackQueueItem?
        get() = queue.getOrNull(currentQueueIndex)

    val isPlaybackLocked: Boolean
        get() = activeIssue?.locksPlaybackUntilStopped == true

    val hasNextInQueue: Boolean
        get() = currentQueueIndex >= 0 && currentQueueIndex + 1 < queue.size

    val hasPreviousInQueue: Boolean
        get() = currentQueueIndex > 0
}
