package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.playback.PlaybackUserVisibleIssue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@JvmInline
value class AppModalPresentationId(val rawValue: String) {
    companion object {
        val SOURCE_CONNECTION = AppModalPresentationId("source-connection")
        val OPEN_SOURCE_LICENSES = AppModalPresentationId("open-source-licenses")
    }
}

class AppModalPresentationCoordinator {
    private data class PresentedModal(
        val id: AppModalPresentationId,
        val dismiss: () -> Unit
    )

    private val lock = Any()
    private var presentedModal: PresentedModal? = null
    private val dismissalWaiters = LinkedHashMap<AppModalPresentationId, MutableList<CompletableDeferred<Unit>>>()

    fun modalDidPresent(id: AppModalPresentationId, dismiss: () -> Unit) {
        synchronized(lock) {
            val current = presentedModal
            if (current != null && current.id != id) return
            presentedModal = PresentedModal(id, dismiss)
        }
    }

    fun modalDidDismiss(id: AppModalPresentationId) {
        val waiters: List<CompletableDeferred<Unit>> = synchronized(lock) {
            if (presentedModal?.id == id) {
                presentedModal = null
            }
            dismissalWaiters.remove(id).orEmpty()
        }
        waiters.forEach { it.complete(Unit) }
    }

    suspend fun dismissPresentedModalBeforePresentingNext() {
        val pair: Pair<CompletableDeferred<Unit>, () -> Unit>? = synchronized(lock) {
            val current = presentedModal ?: return@synchronized null
            val deferred = CompletableDeferred<Unit>()
            dismissalWaiters.getOrPut(current.id) { mutableListOf() }.add(deferred)
            deferred to current.dismiss
        }
        if (pair != null) {
            pair.second.invoke()
            pair.first.await()
        }
    }
}

data class ServerCertificateInfo(
    val address: String,
    val certificateName: String,
    val sha256Fingerprint: String,
    val validFrom: String? = null,
    val validUntil: String? = null
) {
    val summary: String
        get() {
            val from = validFrom ?: "Unknown"
            val until = validUntil ?: "Unknown"
            return "Address: $address\nCertificate: $certificateName\nFingerprint: $sha256Fingerprint\nValid: $from – $until"
        }
}

sealed interface ServerCertificateApproval {
    val certificate: ServerCertificateInfo

    data class FirstContact(
        override val certificate: ServerCertificateInfo
    ) : ServerCertificateApproval

    data class Replacement(
        override val certificate: ServerCertificateInfo,
        val previousFingerprint: String
    ) : ServerCertificateApproval
}

sealed interface ConnectionSecurityQuestion {
    data class UnverifiedCertificate(val approval: ServerCertificateApproval) : ConnectionSecurityQuestion
    data class CleartextCredentials(val host: String) : ConnectionSecurityQuestion

    val probeIdentity: String
        get() = when (this) {
            is UnverifiedCertificate ->
                "certificateBoundary address=${approval.certificate.address} fingerprint=${approval.certificate.sha256Fingerprint}"
            is CleartextCredentials ->
                "cleartextBoundary host=$host"
        }

    val title: String
        get() = when (this) {
            is CleartextCredentials -> "This address will not encrypt your password"
            is UnverifiedCertificate -> when (approval) {
                is ServerCertificateApproval.Replacement -> "The server certificate has changed"
                is ServerCertificateApproval.FirstContact -> "Cannot verify the server certificate"
            }
        }

    val message: String
        get() = when (this) {
            is CleartextCredentials ->
                "$host is outside your local network, so requests to its http:// address travel over the public internet. Your username and password are sent unencrypted, and any device on the path can read them. Use https:// or a private encrypted network instead."
            is UnverifiedCertificate -> when (val a = approval) {
                is ServerCertificateApproval.FirstContact -> a.certificate.summary
                is ServerCertificateApproval.Replacement ->
                    "You approved a different certificate for this address before. Unless the server changed certificates recently, this one may come from something impersonating it.\n\n" +
                        a.certificate.summary +
                        "\n\nPreviously approved fingerprint: ${a.previousFingerprint}"
            }
        }
}

class ConnectionSecurityPrompt(
    private val modalPresentationCoordinator: AppModalPresentationCoordinator,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
) {
    private data class PendingRequest(
        val question: ConnectionSecurityQuestion,
        val deferred: CompletableDeferred<Boolean>
    )

    private val lock = Any()
    private val queue = ArrayDeque<PendingRequest>()
    private var active: PendingRequest? = null
    private var isPreparingPresentation = false

    private val _question = MutableStateFlow<ConnectionSecurityQuestion?>(null)
    val questionFlow: StateFlow<ConnectionSecurityQuestion?> = _question.asStateFlow()

    val question: ConnectionSecurityQuestion?
        get() = _question.value

    suspend fun requestApproval(question: ConnectionSecurityQuestion): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        val shouldStart = synchronized(lock) {
            queue.addLast(PendingRequest(question, deferred))
            if (active == null && !isPreparingPresentation) {
                isPreparingPresentation = true
                true
            } else {
                false
            }
        }
        if (shouldStart) {
            presentNextAsync()
        }
        return deferred.await()
    }

    fun resolve(approved: Boolean) {
        val current: PendingRequest?
        val shouldStartNext: Boolean
        synchronized(lock) {
            current = active ?: return
            active = null
            _question.value = null
            shouldStartNext = !isPreparingPresentation && queue.isNotEmpty()
            if (shouldStartNext) {
                isPreparingPresentation = true
            }
        }
        current?.deferred?.complete(approved)
        if (shouldStartNext) {
            presentNextAsync()
        }
    }

    private fun presentNextAsync() {
        scope.launch {
            modalPresentationCoordinator.dismissPresentedModalBeforePresentingNext()
            synchronized(lock) {
                if (active == null && queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    active = next
                    _question.value = next.question
                }
                isPreparingPresentation = false
            }
        }
    }
}

data class ServerCertificateChange(
    val address: String,
    val previousFingerprint: String,
    val currentFingerprint: String
)

sealed interface PlaybackBoundaryObservationEvent {
    data class ActiveFailure(val issue: PlaybackUserVisibleIssue) : PlaybackBoundaryObservationEvent
    data object Stopped : PlaybackBoundaryObservationEvent
    data object Diagnostics : PlaybackBoundaryObservationEvent
    data object Lifecycle : PlaybackBoundaryObservationEvent
    data object SeekCompleted : PlaybackBoundaryObservationEvent
    data object SubtitleSelectionChanged : PlaybackBoundaryObservationEvent
}

data class PlaybackBoundaryObservation(
    val generation: Long,
    val event: PlaybackBoundaryObservationEvent
)

class ServerCertificateChangePlaybackBoundary(
    private val hasActivePlayback: () -> Boolean,
    private val isPlaybackPlaying: () -> Boolean,
    private val pausePlayback: () -> Unit,
    private val setUserVisibleIssue: (PlaybackUserVisibleIssue?) -> Unit,
    private val recordDiagnostic: (String) -> Unit
) {
    private var protectsCertificateChangeIssue = false
    private var lockedIssue: PlaybackUserVisibleIssue.ServerCertificateChanged? = null

    fun receive(change: ServerCertificateChange) {
        val issue = PlaybackUserVisibleIssue.ServerCertificateChanged(
            host = change.address,
            previousFingerprint = change.previousFingerprint,
            observedFingerprint = change.currentFingerprint
        )
        protectsCertificateChangeIssue = hasActivePlayback()
        lockedIssue = if (protectsCertificateChangeIssue) issue else null
        recordDiagnostic("certificateBoundary changed previous=${change.previousFingerprint} new=${change.currentFingerprint}")
        if (isPlaybackPlaying()) {
            pausePlayback()
        }
        setUserVisibleIssue(issue)
    }

    fun receive(observation: PlaybackBoundaryObservation) {
        when (observation.event) {
            is PlaybackBoundaryObservationEvent.ActiveFailure -> {
                if (protectsCertificateChangeIssue && lockedIssue != null) {
                    setUserVisibleIssue(lockedIssue)
                }
            }
            PlaybackBoundaryObservationEvent.Stopped -> {
                protectsCertificateChangeIssue = false
                lockedIssue = null
            }
            PlaybackBoundaryObservationEvent.Diagnostics,
            PlaybackBoundaryObservationEvent.Lifecycle,
            PlaybackBoundaryObservationEvent.SeekCompleted,
            PlaybackBoundaryObservationEvent.SubtitleSelectionChanged -> Unit
        }
    }
}
