package com.xiongzhipeng.enchron.playback

import androidx.compose.runtime.Immutable
import com.xiongzhipeng.enchron.environment.CinemaEnvironmentId
import com.xiongzhipeng.enchron.environment.EnvironmentAppearance
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineSnapshot
import com.xiongzhipeng.enchron.playbackcore.PlaybackPipelineStatus
import com.xiongzhipeng.enchron.playbackcore.SurfaceOwnerKind
import com.xiongzhipeng.enchron.playbackcore.VideoPictureFormat
import com.xiongzhipeng.enchron.playbackcore.VideoProjectionKind
import com.xiongzhipeng.enchron.playbackcore.VideoViewPackingKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

enum class PlaybackProgressEventName(val wireValue: String) {
    TIME_UPDATE("TimeUpdate"),
    PAUSE("Pause"),
    UNPAUSE("Unpause"),
    AUDIO_TRACK_CHANGE("AudioTrackChange"),
    SUBTITLE_TRACK_CHANGE("SubtitleTrackChange")
}

data class ExternalSubtitleCandidate(
    val id: String,
    val name: String,
    val language: String?,
    val format: String,
    val serverStreamIndex: Int? = null,
    val loader: suspend () -> ByteArray?
)

interface PlaybackSessionProgressReporter {
    fun onStarted(
        positionUs: Long,
        durationUs: Long,
        isPaused: Boolean,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?
    )

    fun onProgress(
        positionUs: Long,
        durationUs: Long,
        isPaused: Boolean,
        audioStreamIndex: Int?,
        subtitleStreamIndex: Int?,
        event: PlaybackProgressEventName
    )

    fun onStopped(
        positionUs: Long,
        durationUs: Long
    )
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
    val startPositionUs: Long? = null,
    val viewingStateAuthority: ViewingStateAuthority = ViewingStateAuthority.ENCHRON_PERSISTENCE,
    val artworkStorageKey: String? = null,
    val bluRayPlaylistId: Int? = null,
    val serverDefaultAudioIndex: Int? = null,
    val serverDefaultSubtitleIndex: Int? = null,
    val externalSubtitles: List<ExternalSubtitleCandidate> = emptyList(),
    val byteSourceFactory: (() -> MediaByteSource)? = null,
    val onPlaybackProgress: ((positionUs: Long, durationUs: Long, isPaused: Boolean) -> Unit)? = null,
    val progressReporter: PlaybackSessionProgressReporter? = null
)

data class PlaybackLaunchQueue(
    val items: List<PlaybackQueueItem>,
    val startIndex: Int = 0
) {
    val targetItem: PlaybackQueueItem?
        get() = items.getOrNull(startIndex)

    fun withTargetStartPosition(positionUs: Long): PlaybackLaunchQueue {
        val clamped = positionUs.coerceAtLeast(0L)
        if (startIndex !in items.indices) return this
        val updated = items.toMutableList()
        updated[startIndex] = updated[startIndex].copy(
            startPositionUs = clamped,
            resumePositionUs = clamped
        )
        return copy(items = updated)
    }
}

@Serializable
data class ViewingStateRecord(
    val mediaId: String,
    val positionUs: Long,
    val durationUs: Long,
    val watched: Boolean,
    val updatedAtEpochMs: Long
)

class ViewingStateStore(
    private val backingFile: File? = null,
    deferInitialLoad: Boolean = false
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val records = LinkedHashMap<String, ViewingStateRecord>()
    private var loaded: Boolean = false
    private val _recordsFlow = MutableStateFlow<Map<String, ViewingStateRecord>>(emptyMap())
    val recordsFlow: StateFlow<Map<String, ViewingStateRecord>> = _recordsFlow.asStateFlow()

    init {
        if (!deferInitialLoad) {
            ensureLoadedLocked()
        }
    }

    @Synchronized
    fun prewarm() {
        ensureLoadedLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        loadFromDisk()
        _recordsFlow.value = records.toMap()
    }

    @Synchronized
    fun recordProgress(mediaId: String, positionUs: Long, durationUs: Long, nowMs: Long = System.currentTimeMillis()): ViewingStateRecord {
        ensureLoadedLocked()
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
        _recordsFlow.value = records.toMap()
        persistToDisk()
        return rec
    }

    @Synchronized
    fun recordCompleted(mediaId: String, durationUs: Long, nowMs: Long = System.currentTimeMillis()): ViewingStateRecord {
        ensureLoadedLocked()
        val safeDur = durationUs.coerceAtLeast(0L)
        val rec = ViewingStateRecord(
            mediaId = mediaId,
            positionUs = 0L,
            durationUs = safeDur,
            watched = true,
            updatedAtEpochMs = nowMs
        )
        records[mediaId] = rec
        _recordsFlow.value = records.toMap()
        persistToDisk()
        return rec
    }

    @Synchronized
    fun applySessionEvidence(
        mediaId: String,
        evidence: PlaybackSessionEvidence,
        nowMs: Long = System.currentTimeMillis()
    ): ViewingStateMutation {
        ensureLoadedLocked()
        val mutation = ViewingStatePolicy.mutation(evidence)
        when (mutation) {
            ViewingStateMutation.Unchanged -> return mutation
            ViewingStateMutation.Remove -> {
                val removed = records.remove(mediaId)
                if (removed != null) {
                    _recordsFlow.value = records.toMap()
                    persistToDisk()
                }
            }
            is ViewingStateMutation.Save -> {
                val rec = when (val status = mutation.status) {
                    is ViewingStatus.Completed -> ViewingStateRecord(
                        mediaId = mediaId,
                        positionUs = 0L,
                        durationUs = (status.durationSeconds * 1_000_000.0).toLong().coerceAtLeast(0L),
                        watched = true,
                        updatedAtEpochMs = nowMs
                    )
                    is ViewingStatus.Resumable -> ViewingStateRecord(
                        mediaId = mediaId,
                        positionUs = (status.positionSeconds * 1_000_000.0).toLong().coerceAtLeast(0L),
                        durationUs = (status.durationSeconds * 1_000_000.0).toLong().coerceAtLeast(0L),
                        watched = false,
                        updatedAtEpochMs = nowMs
                    )
                }
                records[mediaId] = rec
                _recordsFlow.value = records.toMap()
                persistToDisk()
            }
        }
        return mutation
    }

    @Synchronized
    fun get(mediaId: String): ViewingStateRecord? {
        ensureLoadedLocked()
        return records[mediaId]
    }

    @Synchronized
    fun allRecords(): List<ViewingStateRecord> {
        ensureLoadedLocked()
        return records.values.toList()
    }

    @Synchronized
    fun clear() {
        loaded = true
        records.clear()
        _recordsFlow.value = emptyMap()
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
    val preferredAudioCodec: String? = null,
    val preferredAudioChannels: Int? = null,
    val preferredSubtitleLanguage: String? = null,
    val preferredSubtitleTitle: String? = null,
    val preferredSubtitleIsExternal: Boolean? = null,
    val subtitlesDisabled: Boolean = false
)

class TrackPreferenceStore(
    private val backingFile: File? = null,
    deferInitialLoad: Boolean = false
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val prefs = LinkedHashMap<String, TrackPreferenceRecord>()
    private var loaded: Boolean = false

    init {
        if (!deferInitialLoad) {
            ensureLoadedLocked()
        }
    }

    @Synchronized
    fun prewarm() {
        ensureLoadedLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        loadFromDisk()
    }

    @Synchronized
    fun saveAudioPreference(
        scopeKey: String,
        language: String?,
        title: String?,
        codec: String? = null,
        channels: Int? = null
    ) {
        ensureLoadedLocked()
        val prev = prefs[scopeKey] ?: TrackPreferenceRecord(scopeKey)
        prefs[scopeKey] = prev.copy(
            preferredAudioLanguage = normalizeLanguageTag(language),
            preferredAudioTitle = title?.trim()?.takeIf { it.isNotEmpty() },
            preferredAudioCodec = codec?.trim()?.takeIf { it.isNotEmpty() },
            preferredAudioChannels = channels?.takeIf { it > 0 }
        )
        persistToDisk()
    }

    @Synchronized
    fun saveSubtitlePreference(
        scopeKey: String,
        language: String?,
        title: String?,
        disabled: Boolean,
        isExternal: Boolean? = null
    ) {
        ensureLoadedLocked()
        val prev = prefs[scopeKey] ?: TrackPreferenceRecord(scopeKey)
        prefs[scopeKey] = prev.copy(
            preferredSubtitleLanguage = if (disabled) null else normalizeLanguageTag(language),
            preferredSubtitleTitle = if (disabled) null else title?.trim()?.takeIf { it.isNotEmpty() },
            preferredSubtitleIsExternal = if (disabled) null else isExternal,
            subtitlesDisabled = disabled
        )
        persistToDisk()
    }

    private fun normalizeLanguageTag(raw: String?): String? {
        val trimmed = raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return if (trimmed == "und" || trimmed == "unknown") null else trimmed
    }

    @Synchronized
    fun get(scopeKey: String): TrackPreferenceRecord? {
        ensureLoadedLocked()
        return prefs[scopeKey]
    }

    @Synchronized
    fun clear() {
        loaded = true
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
    private val backingFile: File? = null,
    deferInitialLoad: Boolean = false
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val records = LinkedHashMap<String, FormatPreferenceRecord>()
    private var loaded: Boolean = false

    init {
        if (!deferInitialLoad) {
            ensureLoadedLocked()
        }
    }

    @Synchronized
    fun prewarm() {
        ensureLoadedLocked()
    }

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        loadFromDisk()
    }

    @Synchronized
    fun save(
        mediaId: String,
        format: VideoPictureFormat,
        nowMs: Long = System.currentTimeMillis()
    ): FormatPreferenceRecord {
        ensureLoadedLocked()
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
        ensureLoadedLocked()
        if (records.remove(mediaId) != null) {
            persistToDisk()
        }
    }

    @Synchronized
    fun get(mediaId: String): FormatPreferenceRecord? {
        ensureLoadedLocked()
        return records[mediaId]
    }

    @Synchronized
    fun allRecords(): List<FormatPreferenceRecord> {
        ensureLoadedLocked()
        return records.values.toList()
    }

    @Synchronized
    fun clear() {
        loaded = true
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

enum class PlaybackUserVisibleIssueCategory(val rawValue: String) {
    MEDIA_OPENING_FAILED("mediaOpeningFailed"),
    MEDIA_REQUEST_FAILED("mediaRequestFailed"),
    UNSUPPORTED_VIDEO_CODEC("unsupportedVideoCodec"),
    SOURCE_ACCESS_UNAVAILABLE("sourceAccessUnavailable"),
    PLAYBACK_FAILED("playbackFailed"),
    SERVER_CERTIFICATE_CHANGED("server-certificate-changed"),
    CONNECTION_INTERRUPTED("connection-interrupted"),
    CONNECTION_FAILED("connection-failed"),
    SOURCE_FILE_MISSING("source-file-missing"),
    SOURCE_ACCESS_DENIED("source-access-denied"),
    MEDIA_DATA_CORRUPT("media-data-corrupt"),
    RENDERER_REQUIRES_FLUSH("renderer-requires-flush"),
    MEDIA_SERVICES_RESET("media-services-reset"),
    RENDERER_FAILED("renderer-failed"),
    PLAYBACK_CONTROL_FAILED("playbackControlFailed"),
    MEDIA_FORMAT_CHANGE_FAILED("mediaFormatChangeFailed"),
    AUDIO_TRACK_SELECTION_FAILED("audioTrackSelectionFailed"),
    SUBTITLE_TRACK_SELECTION_FAILED("subtitleTrackSelectionFailed"),
    PRESENTATION_TRANSITION_FAILED("presentationTransitionFailed"),
    PRESENTATION_CONVERSION_FAILED("presentationConversionFailed"),
    SURFACE_ATTACHMENT_FAILED("surfaceAttachmentFailed"),
    ENVIRONMENT_LOADING_FAILED("environmentLoadingFailed"),
    CAPABILITY_UNAVAILABLE("capabilityUnavailable")
}

sealed interface PlaybackUserVisibleIssue {
    val code: String
    val title: String
    val detail: String
    val locksPlaybackUntilStopped: Boolean
    val category: PlaybackUserVisibleIssueCategory

    data class ServerCertificateChanged(
        val host: String,
        val previousFingerprint: String,
        val observedFingerprint: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "ServerCertificateChanged"
        override val title: String = "Server certificate changed"
        override val detail: String = "Certificate fingerprint for $host changed from $previousFingerprint to $observedFingerprint. Stop playback and verify server trust."
        override val locksPlaybackUntilStopped: Boolean = true
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.SERVER_CERTIFICATE_CHANGED
    }

    data class SourceUnavailable(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "SourceUnavailable"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.SOURCE_ACCESS_UNAVAILABLE
    }

    data class UnsupportedFormat(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "UnsupportedFormat"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.UNSUPPORTED_VIDEO_CODEC
    }

    data class NetworkInterrupted(
        override val title: String,
        override val detail: String
    ) : PlaybackUserVisibleIssue {
        override val code: String = "NetworkInterrupted"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.CONNECTION_INTERRUPTED
    }

    data class PlaybackControlFailed(
        override val title: String = "Playback Error",
        override val detail: String = "The playback command could not be completed."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "PlaybackControlFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.PLAYBACK_CONTROL_FAILED
    }

    data class MediaFormatChangeFailed(
        override val title: String = "Unable to Change Format",
        override val detail: String = "The video format could not be changed."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "MediaFormatChangeFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.MEDIA_FORMAT_CHANGE_FAILED
    }

    data class AudioTrackSelectionFailed(
        override val title: String = "Audio Error",
        override val detail: String = "The audio track could not be changed."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "AudioTrackSelectionFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.AUDIO_TRACK_SELECTION_FAILED
    }

    data class SubtitleTrackSelectionFailed(
        override val title: String = "Subtitle Error",
        override val detail: String = "The subtitle track could not be changed."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "SubtitleTrackSelectionFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.SUBTITLE_TRACK_SELECTION_FAILED
    }

    data class PresentationTransitionFailed(
        override val title: String = "Unable to Change Display",
        override val detail: String = "The playback display could not be changed."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "PresentationTransitionFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.PRESENTATION_TRANSITION_FAILED
    }

    data class PresentationConversionFailed(
        override val title: String = "Conversion Failed",
        override val detail: String = "The playback display could not be changed. Enchron returned to the Media Library."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "PresentationConversionFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.PRESENTATION_CONVERSION_FAILED
    }

    data class SurfaceAttachmentFailed(
        override val title: String = "Playback Error",
        override val detail: String = "The video surface could not be attached."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "SurfaceAttachmentFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.SURFACE_ATTACHMENT_FAILED
    }

    data class EnvironmentLoadingFailed(
        override val title: String = "Playback Error",
        override val detail: String = "The selected environment could not be loaded."
    ) : PlaybackUserVisibleIssue {
        override val code: String = "EnvironmentLoadingFailed"
        override val locksPlaybackUntilStopped: Boolean = false
        override val category: PlaybackUserVisibleIssueCategory = PlaybackUserVisibleIssueCategory.ENVIRONMENT_LOADING_FAILED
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
    val onStopRequested: () -> Unit,
    val isLoadingProvider: (() -> Boolean)? = null,
    val statusLinesProvider: (() -> List<String>)? = null,
    val isLoadingFlow: StateFlow<Boolean>? = null,
    val statusLinesFlow: StateFlow<List<String>>? = null,
    val onSurfaceReadyWithOwner: ((SurfaceOwnerKind, android.view.Surface) -> Unit)? = null,
    val onSurfaceDetachedWithOwner: ((SurfaceOwnerKind) -> Unit)? = null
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

@Immutable
data class PlaybackUiState(
    val isActive: Boolean = false,
    val queue: List<PlaybackQueueItem> = emptyList(),
    val currentQueueIndex: Int = -1,
    val presentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val settledPresentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val presentationTransition: PlaybackPresentationTransition? = null,
    val visualCutoverMayBegin: Boolean = true,
    val sourceRendererMayRelease: Boolean = false,
    val targetRendererMayBind: Boolean = true,
    val environmentContext: EnvironmentContext = EnvironmentContext.None,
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
    val holdPlaybackSpeed: Float = 2.0f,
    val endBehavior: PlaybackEndBehavior = PlaybackEndBehavior.REPEAT_ONE,
    val loadingStage: PlaybackLoadingStage? = null,
    val isWaitingForData: Boolean = false,
    val endedRecoveryInFlight: Boolean = false,
    val windowRigGeneration: Long = 0L,
    val controlsVisible: Boolean = true,
    val precisionTimelineExpanded: Boolean = false,
    val surfaceGesturePreview: PlaybackSurfaceGesturePreview? = null,
    val surfaceGesturePhase: PlaybackSurfaceGesturePhase = PlaybackSurfaceGesturePhase.IDLE,
    val activeMenu: PlayerMenuRoute = PlayerMenuRoute.NONE,
    val externalSession: ExternalVideoSessionDescriptor? = null,
    val activeIssue: PlaybackUserVisibleIssue? = null,
    val pipeline: PlaybackPipelineSnapshot = PlaybackPipelineSnapshot()
) {
    val currentItem: PlaybackQueueItem?
        get() = queue.getOrNull(currentQueueIndex)

    val isPlaybackLocked: Boolean
        get() = activeIssue?.locksPlaybackUntilStopped == true

    val isPresentationTransitionActive: Boolean
        get() = presentationTransition != null

    val isRevealingPlayerWindow: Boolean
        get() = SpatialPlatformImmersiveExitWindowRevealPolicy.isRevealingMainWindow(presentationTransition)

    val showsWindowBottomChrome: Boolean
        get() = PlayerWindowChromeHostingPolicy.hostsPlaybackOrnament(
            settledPresentationUsesMainWindow = settledPresentation.usesPlayerWindow,
            isRevealingPlayerWindow = isRevealingPlayerWindow,
            visualCutoverMayBegin = visualCutoverMayBegin
        )

    val hasNextInQueue: Boolean
        get() = currentQueueIndex >= 0 && currentQueueIndex + 1 < queue.size

    val hasPreviousInQueue: Boolean
        get() = currentQueueIndex > 0

    val productLifecycle: PlaybackProductLifecycle
        get() = when (pipeline.status) {
            PlaybackPipelineStatus.RUNNING,
            PlaybackPipelineStatus.STARVED,
            PlaybackPipelineStatus.FLUSHING -> PlaybackProductLifecycle.PLAYING
            PlaybackPipelineStatus.PAUSED -> PlaybackProductLifecycle.PAUSED
            PlaybackPipelineStatus.ENDED -> if (endedRecoveryInFlight) {
                PlaybackProductLifecycle.PAUSED
            } else {
                PlaybackProductLifecycle.ENDED
            }
            PlaybackPipelineStatus.PREPARING -> if (!pipeline.isOpening && pipeline.decodedVideoFrames > 0L) {
                PlaybackProductLifecycle.PLAYING
            } else {
                PlaybackProductLifecycle.LOADING
            }
            PlaybackPipelineStatus.FAILED -> PlaybackProductLifecycle.FAILED
            PlaybackPipelineStatus.IDLE,
            PlaybackPipelineStatus.STOPPED -> PlaybackProductLifecycle.IDLE
        }

    val transportAvailability: PlaybackTransportAvailability
        get() = PlaybackTransportAvailability(
            lifecycle = productLifecycle,
            endedAffordance = PlaybackEndPolicy.affordance(endBehavior, hasNextInQueue),
            dataIsReady = !isWaitingForData
        )

    fun toPlayerWindowContainerSlice(): PlayerWindowContainerSlice = PlayerWindowContainerSlice(
        isActive = isActive,
        presentation = presentation,
        settledPresentation = settledPresentation,
        presentationTransition = presentationTransition,
        pictureFormat = pipeline.pictureFormat,
        videoWidth = pipeline.metadata.width,
        videoHeight = pipeline.metadata.height,
        pixelAspectRatioNum = pipeline.metadata.pixelAspectRatioNum,
        pixelAspectRatioDen = pipeline.metadata.pixelAspectRatioDen,
        externalWidth = externalSession?.width,
        externalHeight = externalSession?.height,
        hasExternalSession = externalSession != null,
        visualCutoverMayBegin = visualCutoverMayBegin,
        sourceRendererMayRelease = sourceRendererMayRelease,
        targetRendererMayBind = targetRendererMayBind
    )

    fun toStageContainerSlice(): StageContainerSlice = StageContainerSlice(
        isActive = isActive,
        presentation = presentation,
        settledPresentation = settledPresentation,
        presentationTransition = presentationTransition,
        environment = environment,
        appearance = appearance,
        visualCutoverMayBegin = visualCutoverMayBegin,
        sourceRendererMayRelease = sourceRendererMayRelease,
        targetRendererMayBind = targetRendererMayBind
    )

    fun toWindowVideoSurfaceState(): WindowVideoSurfaceState = WindowVideoSurfaceState(
        windowRigGeneration = windowRigGeneration,
        presentation = presentation,
        presentationTransition = presentationTransition,
        isRevealingPlayerWindow = isRevealingPlayerWindow,
        visualCutoverMayBegin = visualCutoverMayBegin,
        targetRendererMayBind = targetRendererMayBind,
        pictureFormat = pipeline.pictureFormat,
        surfaceOwner = pipeline.surfaceOwner,
        dragRotationEnabled = pipeline.pictureFormat.projectionKind.isPanoramic &&
            (!playbackShortcutsEnabled || controlsVisible)
    )

    fun toTimelineTick(): PlaybackTimelineTick = PlaybackTimelineTick(
        positionUs = pipeline.positionUs,
        durationUs = pipeline.durationUs
    )

    fun toLoadingSlice(): PlaybackLoadingSlice = PlaybackLoadingSlice(
        loadingStage = loadingStage,
        isPresentationTransitionActive = isPresentationTransitionActive,
        activeIssue = activeIssue
    )

    fun structuralChromeSlice(): PlaybackUiState {
        val normalizedStatus = if (!isWaitingForData &&
            (pipeline.status == PlaybackPipelineStatus.FLUSHING || pipeline.status == PlaybackPipelineStatus.STARVED)
        ) {
            PlaybackPipelineStatus.RUNNING
        } else {
            pipeline.status
        }
        return copy(
            loadingStage = null,
            pipeline = pipeline.copy(
                epoch = 0L,
                status = normalizedStatus,
                positionUs = 0L,
                audioClockUs = 0L,
                displayedPtsUs = 0L,
                activeSubtitleChangeId = 0L,
                decodedVideoFrames = if (pipeline.decodedVideoFrames > 0L) 1L else 0L,
                droppedVideoFrames = 0L,
                deliveryLagMs = 0L,
                readVideoPackets = 0L,
                queuedVideoPackets = 0L,
                lastVideoPacketStatus = "",
                lastCodecOutputCode = 0,
                isSeekInProgress = false,
                isStarved = isWaitingForData && pipeline.isStarved,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0
            )
        )
    }
}

@Immutable
data class PlaybackLoadingSlice(
    val loadingStage: PlaybackLoadingStage? = null,
    val isPresentationTransitionActive: Boolean = false,
    val activeIssue: PlaybackUserVisibleIssue? = null
)

@Immutable
data class PlayerWindowContainerSlice(
    val isActive: Boolean = false,
    val presentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val settledPresentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val presentationTransition: PlaybackPresentationTransition? = null,
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val pixelAspectRatioNum: Int = 1,
    val pixelAspectRatioDen: Int = 1,
    val externalWidth: Int? = null,
    val externalHeight: Int? = null,
    val hasExternalSession: Boolean = false,
    val visualCutoverMayBegin: Boolean = true,
    val sourceRendererMayRelease: Boolean = false,
    val targetRendererMayBind: Boolean = true
)

@Immutable
data class StageContainerSlice(
    val isActive: Boolean = false,
    val presentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val settledPresentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val presentationTransition: PlaybackPresentationTransition? = null,
    val environment: CinemaEnvironmentId = CinemaEnvironmentId.QUIET_ROOM,
    val appearance: EnvironmentAppearance = EnvironmentAppearance.LIGHT,
    val visualCutoverMayBegin: Boolean = true,
    val sourceRendererMayRelease: Boolean = false,
    val targetRendererMayBind: Boolean = true
)

@Immutable
data class WindowVideoSurfaceState(
    val windowRigGeneration: Long = 0L,
    val presentation: PlaybackPresentation = PlaybackPresentation.WINDOW,
    val presentationTransition: PlaybackPresentationTransition? = null,
    val isRevealingPlayerWindow: Boolean = false,
    val visualCutoverMayBegin: Boolean = true,
    val targetRendererMayBind: Boolean = true,
    val pictureFormat: VideoPictureFormat = VideoPictureFormat(),
    val surfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE,
    val dragRotationEnabled: Boolean = false
)

@Immutable
data class PlaybackTimelineTick(
    val positionUs: Long = 0L,
    val durationUs: Long = 0L
)
