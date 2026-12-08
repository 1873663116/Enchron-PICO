package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.playback.PlaybackPresentation
import kotlinx.coroutines.CompletableDeferred
import java.net.URI

data class PlaybackCapabilityDiagnostics(
    val codecName: String = "",
    val isMVHEVC: Boolean = false,
    val rendererInputIsMultiview: Boolean? = null,
    val audioRetired: Boolean = false,
    val audioRetirementReason: String? = null,
    val rendererFailedToDecode: Boolean = false,
    val rendererError: String? = null
)

data class PlaybackCapabilityFacts(
    val codecName: String,
    val sourceIsMultiview: Boolean,
    val deliveredIsMultiview: Boolean?,
    val audioRetired: Boolean,
    val audioRetirementReason: String?,
    val rendererFailedToDecode: Boolean
)

enum class CapabilityUnavailableKind {
    VIDEO_DECODER_UNAVAILABLE,
    STEREOSCOPIC_DOWNGRADE,
    AUDIO_RETIRED
}

data class UnmetCapability(
    val kind: CapabilityUnavailableKind,
    val reason: String,
    val preventsPlayback: Boolean
) {
    companion object {
        fun factsFrom(diagnostics: PlaybackCapabilityDiagnostics): PlaybackCapabilityFacts {
            return PlaybackCapabilityFacts(
                codecName = diagnostics.codecName,
                sourceIsMultiview = diagnostics.isMVHEVC,
                deliveredIsMultiview = diagnostics.rendererInputIsMultiview,
                audioRetired = diagnostics.audioRetired,
                audioRetirementReason = diagnostics.audioRetirementReason,
                rendererFailedToDecode = diagnostics.rendererFailedToDecode
            )
        }

        fun all(facts: PlaybackCapabilityFacts): List<UnmetCapability> {
            val out = mutableListOf<UnmetCapability>()
            if (facts.rendererFailedToDecode) {
                val reason = if (facts.codecName.equals("prores", ignoreCase = true)) {
                    "This device does not provide a ProRes decoder."
                } else {
                    "The video decoder for ${facts.codecName.ifBlank { "this format" }} is unavailable."
                }
                out.add(
                    UnmetCapability(
                        kind = CapabilityUnavailableKind.VIDEO_DECODER_UNAVAILABLE,
                        reason = reason,
                        preventsPlayback = true
                    )
                )
            }
            if (facts.sourceIsMultiview && facts.deliveredIsMultiview == false) {
                out.add(
                    UnmetCapability(
                        kind = CapabilityUnavailableKind.STEREOSCOPIC_DOWNGRADE,
                        reason = "Stereoscopic multiview output is unavailable; playing in 2D.",
                        preventsPlayback = false
                    )
                )
            }
            if (facts.audioRetired) {
                out.add(
                    UnmetCapability(
                        kind = CapabilityUnavailableKind.AUDIO_RETIRED,
                        reason = facts.audioRetirementReason ?: "The selected audio track could not be decoded.",
                        preventsPlayback = false
                    )
                )
            }
            return out
        }
    }
}

sealed interface AppSingleSlotIssue {
    val priority: Int
    val locksPlaybackUntilStopped: Boolean

    data class ServerCertificateChanged(
        val host: String,
        val previousFingerprint: String,
        val observedFingerprint: String
    ) : AppSingleSlotIssue {
        override val priority: Int = 100
        override val locksPlaybackUntilStopped: Boolean = true
    }

    data class CapabilityUnavailable(
        val kind: CapabilityUnavailableKind
    ) : AppSingleSlotIssue {
        override val priority: Int = 80
        override val locksPlaybackUntilStopped: Boolean = false
    }

    data object MediaOpeningFailed : AppSingleSlotIssue {
        override val priority: Int = 60
        override val locksPlaybackUntilStopped: Boolean = false
    }

    data class ActivePlaybackFailure(
        val detail: String
    ) : AppSingleSlotIssue {
        override val priority: Int = 50
        override val locksPlaybackUntilStopped: Boolean = false
    }

    data class SourceUnavailable(
        val detail: String
    ) : AppSingleSlotIssue {
        override val priority: Int = 40
        override val locksPlaybackUntilStopped: Boolean = false
    }
}

object AppIssueSingleSlotPolicy {
    fun resolve(current: AppSingleSlotIssue?, incoming: AppSingleSlotIssue): AppSingleSlotIssue {
        if (current == null) return incoming
        if (current.locksPlaybackUntilStopped) return current
        return if (incoming.priority >= current.priority) incoming else current
    }
}

class UnmetCapabilityRuntimeCoordinator {
    var diagnostics: PlaybackCapabilityDiagnostics = PlaybackCapabilityDiagnostics()
        private set
    var unmetCapabilities: List<UnmetCapability> = emptyList()
        private set
    var userVisibleIssue: AppSingleSlotIssue? = null
        private set
    var overview: String? = null
        private set
    var hasActivePlaybackRequest: Boolean = false
        private set
    var currentDisplayName: String? = null
        private set
    var activeSessionId: String? = null
        private set
    var isFailed: Boolean = false
        private set

    fun onDiagnosticsChange(next: PlaybackCapabilityDiagnostics) {
        diagnostics = next
        unmetCapabilities = UnmetCapability.all(UnmetCapability.factsFrom(next))
        val preventing = unmetCapabilities.firstOrNull { it.preventsPlayback }
        if (preventing != null) {
            userVisibleIssue = AppIssueSingleSlotPolicy.resolve(
                userVisibleIssue,
                AppSingleSlotIssue.CapabilityUnavailable(preventing.kind)
            )
        }
    }

    fun onFailureStatus(detail: String) {
        isFailed = true
        val preventing = unmetCapabilities.firstOrNull { it.preventsPlayback }
        val candidate = if (preventing != null) {
            AppSingleSlotIssue.CapabilityUnavailable(preventing.kind)
        } else if (activeSessionId == null) {
            AppSingleSlotIssue.MediaOpeningFailed
        } else {
            AppSingleSlotIssue.ActivePlaybackFailure(detail)
        }
        userVisibleIssue = AppIssueSingleSlotPolicy.resolve(userVisibleIssue, candidate)
    }

    fun prepareForPlayback(displayName: String, initialOverview: String? = null) {
        unmetCapabilities = emptyList()
        userVisibleIssue = null
        overview = initialOverview
        hasActivePlaybackRequest = true
        currentDisplayName = displayName
        activeSessionId = null
        isFailed = false
    }

    fun stopPlaybackAndClearProjection() {
        unmetCapabilities = emptyList()
        userVisibleIssue = null
        overview = null
        hasActivePlaybackRequest = false
        currentDisplayName = null
        activeSessionId = null
        isFailed = false
    }
}

enum class VideoFormatEditorMenu {
    VIDEO_FORMAT,
    AUDIO_TRACKS,
    SUBTITLE_TRACKS,
    PLAYBACK_SPEED
}

enum class VideoEditorProjection {
    FLAT,
    EQUIRECTANGULAR_180,
    EQUIRECTANGULAR_360
}

enum class VideoEditorStereoLayout {
    MONO,
    SIDE_BY_SIDE,
    OVER_UNDER
}

data class PlaybackTopActionsState(
    var presentedMenu: VideoFormatEditorMenu? = null,
    var projection: VideoEditorProjection = VideoEditorProjection.FLAT,
    var stereoLayout: VideoEditorStereoLayout = VideoEditorStereoLayout.MONO
) {
    fun toggleMenu(menu: VideoFormatEditorMenu) {
        presentedMenu = if (presentedMenu == menu) null else menu
    }

    fun restoreAutomaticFormat(): Boolean {
        presentedMenu = null
        projection = VideoEditorProjection.FLAT
        stereoLayout = VideoEditorStereoLayout.MONO
        return true
    }
}

enum class PlaybackSurfaceInputOwner {
    WINDOW_INTERACTION_SURFACE,
    DOCKED_INTERACTION_SURFACE,
    PANORAMA_INTERACTION_SURFACE
}

enum class PlaybackSurfaceTapTarget {
    WINDOW_SURFACE,
    DOCKED_SURFACE,
    PANORAMA_PANEL,
    UNRELATED
}

object PlaybackSurfaceInputOwnership {
    fun owner(presentation: PlaybackPresentation, isStreamingPlayback: Boolean): PlaybackSurfaceInputOwner? {
        return when (presentation) {
            PlaybackPresentation.WINDOW,
            PlaybackPresentation.PORTAL -> PlaybackSurfaceInputOwner.WINDOW_INTERACTION_SURFACE
            PlaybackPresentation.DOCKED -> if (isStreamingPlayback) null else PlaybackSurfaceInputOwner.DOCKED_INTERACTION_SURFACE
            PlaybackPresentation.PANORAMA -> PlaybackSurfaceInputOwner.PANORAMA_INTERACTION_SURFACE
        }
    }

    fun acceptsSpatialTapTarget(
        target: PlaybackSurfaceTapTarget,
        presentation: PlaybackPresentation,
        isStreamingPlayback: Boolean
    ): Boolean {
        val required = owner(presentation, isStreamingPlayback) ?: return false
        return when (required) {
            PlaybackSurfaceInputOwner.WINDOW_INTERACTION_SURFACE -> target == PlaybackSurfaceTapTarget.WINDOW_SURFACE
            PlaybackSurfaceInputOwner.DOCKED_INTERACTION_SURFACE -> target == PlaybackSurfaceTapTarget.DOCKED_SURFACE
            PlaybackSurfaceInputOwner.PANORAMA_INTERACTION_SURFACE -> target == PlaybackSurfaceTapTarget.PANORAMA_PANEL
        }
    }
}

enum class PlaybackSurfaceInputSource {
    WINDOW_UI,
    SPATIAL_TAP,
    ACCESSIBILITY_ACTIVATE
}

class PlaybackSurfaceControlsModel {
    var showControls: Boolean = false
        private set
    var windowSecondaryMenuIsPresented: Boolean = false
        private set
    var isControlsFocused: Boolean = false
        private set
    var lastControlsInteractionEpochMs: Long = 0L
        private set

    fun setWindowSecondaryMenuPresented(presented: Boolean) {
        windowSecondaryMenuIsPresented = presented
    }

    fun setControlsFocused(focused: Boolean, atEpochMs: Long) {
        isControlsFocused = focused
        if (!focused) {
            lastControlsInteractionEpochMs = atEpochMs
        }
    }

    fun toggleControlsFromPlaybackSurface(atEpochMs: Long) {
        lastControlsInteractionEpochMs = atEpochMs
        if (windowSecondaryMenuIsPresented) {
            windowSecondaryMenuIsPresented = false
            isControlsFocused = false
            return
        }
        showControls = !showControls
    }
}

object PlaybackSurfaceInputAction {
    fun perform(source: PlaybackSurfaceInputSource, model: PlaybackSurfaceControlsModel, atEpochMs: Long) {
        when (source) {
            PlaybackSurfaceInputSource.WINDOW_UI,
            PlaybackSurfaceInputSource.SPATIAL_TAP,
            PlaybackSurfaceInputSource.ACCESSIBILITY_ACTIVATE ->
                model.toggleControlsFromPlaybackSurface(atEpochMs)
        }
    }
}

interface PlaybackAudioSessionManaging {
    suspend fun activateForMoviePlayback()
    suspend fun deactivate()
}

class PlaybackAudioSessionLifecycle(
    private val session: PlaybackAudioSessionManaging
) {
    private val lock = Any()
    private var active: Boolean = false
    private var pendingActivation: CompletableDeferred<Result<Unit>>? = null

    val isActive: Boolean
        get() = synchronized(lock) { active }

    suspend fun activateIfNeeded(hasAudio: Boolean) {
        if (!hasAudio) return
        val existingOrNew: Pair<CompletableDeferred<Result<Unit>>, Boolean> = synchronized(lock) {
            if (active) return
            val existing = pendingActivation
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableDeferred<Result<Unit>>()
                pendingActivation = created
                created to true
            }
        }
        if (!existingOrNew.second) {
            existingOrNew.first.await().getOrThrow()
            return
        }
        val outcome = runCatching { session.activateForMoviePlayback() }
        synchronized(lock) {
            if (outcome.isSuccess) {
                active = true
            }
            pendingActivation = null
        }
        existingOrNew.first.complete(outcome)
        outcome.getOrThrow()
    }

    suspend fun deactivate() {
        val pending = synchronized(lock) { pendingActivation }
        if (pending != null) {
            runCatching { pending.await() }
        }
        val shouldDeactivate = synchronized(lock) {
            if (!active) {
                false
            } else {
                active = false
                true
            }
        }
        if (shouldDeactivate) {
            runCatching { session.deactivate() }
        }
    }
}

data class ParsedVideoResolution(val width: Int, val height: Int)

object PlaybackResolutionParser {
    fun parseResolution(raw: String): ParsedVideoResolution? {
        val parts = raw.trim().split('x', '×', 'X')
        if (parts.size != 2) return null
        val w = parts[0].trim().toIntOrNull() ?: return null
        val h = parts[1].trim().toIntOrNull() ?: return null
        if (w <= 0 || h <= 0) return null
        return ParsedVideoResolution(w, h)
    }
}

class AcceptedFormatRevisionTracker {
    var effectiveVideoFormatRevision: Long? = null
        private set
    var videoComponentRevision: Long = 0L
        private set

    fun onAcceptedVideoFormatRevisionChange(revision: Long) {
        val current = effectiveVideoFormatRevision
        if (current == null || revision > current) {
            effectiveVideoFormatRevision = revision
        }
    }

    fun resetForNewRequest() {
        effectiveVideoFormatRevision = null
    }
}

data class RemoteConnectionEndpoint(
    val host: String,
    val port: Int
)

enum class RemoteConnectionErrorKind {
    APP_TRANSPORT_SECURITY_REQUIRES_SECURE_CONNECTION,
    CANNOT_CONNECT_TO_HOST,
    TIMED_OUT,
    USER_AUTHENTICATION_REQUIRED,
    BAD_URL,
    OTHER
}

enum class RemoteConnectionFailure(val sourceConnectionMessage: String) {
    CREDENTIALS_REJECTED("Credentials rejected. Check your username and password."),
    SERVER_UNREACHABLE("Server unreachable. Check the address and your network connection."),
    INVALID_ADDRESS("Invalid address. Check the server address and try again."),
    REQUIRES_HTTPS("This server requires HTTPS. Add https:// to the address and try again.")
}

class RemoteConnectionFailureDiagnoser(
    private val probeHttpsOnSameEndpoint: suspend (RemoteConnectionEndpoint) -> Boolean
) {
    suspend fun diagnose(errorKind: RemoteConnectionErrorKind, attemptedUrl: String): RemoteConnectionFailure {
        return when (errorKind) {
            RemoteConnectionErrorKind.USER_AUTHENTICATION_REQUIRED -> RemoteConnectionFailure.CREDENTIALS_REJECTED
            RemoteConnectionErrorKind.BAD_URL -> RemoteConnectionFailure.INVALID_ADDRESS
            RemoteConnectionErrorKind.APP_TRANSPORT_SECURITY_REQUIRES_SECURE_CONNECTION,
            RemoteConnectionErrorKind.CANNOT_CONNECT_TO_HOST,
            RemoteConnectionErrorKind.TIMED_OUT -> {
                val uri = runCatching { URI(attemptedUrl) }.getOrNull()
                val scheme = uri?.scheme?.lowercase()
                val host = uri?.host
                if (scheme == "http" && !host.isNullOrBlank()) {
                    val port = if (uri.port > 0) uri.port else 80
                    val speaksHttps = probeHttpsOnSameEndpoint(RemoteConnectionEndpoint(host = host, port = port))
                    if (speaksHttps) {
                        return RemoteConnectionFailure.REQUIRES_HTTPS
                    }
                }
                RemoteConnectionFailure.SERVER_UNREACHABLE
            }
            RemoteConnectionErrorKind.OTHER -> RemoteConnectionFailure.SERVER_UNREACHABLE
        }
    }
}

data class SourceConnectionDraft(
    var name: String = "",
    var address: String = "",
    var username: String = "",
    var password: String = "",
    var connectsAsGuest: Boolean = false
) {
    fun clearAfterDismissal() {
        password = ""
    }

    fun clearAfterSuccessfulConnection() {
        name = ""
        address = ""
        username = ""
        password = ""
        connectsAsGuest = false
    }
}
