package com.xiongzhipeng.enchron.playback

import com.xiongzhipeng.enchron.environment.Quat4f
import com.xiongzhipeng.enchron.environment.Vec3f
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.Locale
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class PlaybackLoadingVisibility {
    NONE,
    LOADING
}

enum class PlaybackLoadingStage {
    OPENING,
    STARVED,
    SEEKING,
    RECOVERING,
    SWITCHING_AUDIO_TRACK
}

enum class PlaybackDeliveryContinuityPhase {
    INACTIVE,
    STARVED,
    RECOVERED
}

enum class PlaybackDeliveryDetectionSource {
    HOST_WATCHDOG,
    DELIVERY_LAG
}

enum class PlaybackDeliveryWatchdogCause {
    FROZEN_MEDIA_CLOCK
}

data class PlaybackDeliveryContinuityEvidence(
    val incidentId: Long,
    val detectionSource: PlaybackDeliveryDetectionSource = PlaybackDeliveryDetectionSource.HOST_WATCHDOG,
    val watchdogCause: PlaybackDeliveryWatchdogCause? = PlaybackDeliveryWatchdogCause.FROZEN_MEDIA_CLOCK
)

data class PlaybackDeliveryContinuityObservation(
    val phase: PlaybackDeliveryContinuityPhase,
    val evidence: PlaybackDeliveryContinuityEvidence? = null
)

sealed interface PlaybackLoadingCausalEvidence {
    val stage: PlaybackLoadingStage

    data class Opening(
        val runtimeGeneration: Long,
        val requestId: String,
        val technicalSessionId: String?
    ) : PlaybackLoadingCausalEvidence {
        override val stage = PlaybackLoadingStage.OPENING
    }

    data class Starved(
        val runtimeGeneration: Long,
        val technicalSessionId: String,
        val deliveryContinuity: PlaybackDeliveryContinuityEvidence
    ) : PlaybackLoadingCausalEvidence {
        override val stage = PlaybackLoadingStage.STARVED
    }

    data class Seeking(
        val runtimeGeneration: Long,
        val technicalSessionId: String,
        val targetSeconds: Double,
        val startedAtMillis: Long
    ) : PlaybackLoadingCausalEvidence {
        override val stage = PlaybackLoadingStage.SEEKING
    }

    data class Recovering(
        val runtimeGeneration: Long,
        val technicalSessionId: String,
        val startedAtMillis: Long
    ) : PlaybackLoadingCausalEvidence {
        override val stage = PlaybackLoadingStage.RECOVERING
    }

    data class SwitchingAudioTrack(
        val runtimeGeneration: Long,
        val technicalSessionId: String,
        val fromTrackId: String?,
        val targetSeconds: Double,
        val startedAtMillis: Long
    ) : PlaybackLoadingCausalEvidence {
        override val stage = PlaybackLoadingStage.SWITCHING_AUDIO_TRACK
    }
}

sealed interface PlaybackLoadingState {
    val visibility: PlaybackLoadingVisibility
    val stage: PlaybackLoadingStage?
    val causalEvidence: PlaybackLoadingCausalEvidence?

    data object None : PlaybackLoadingState {
        override val visibility = PlaybackLoadingVisibility.NONE
        override val stage: PlaybackLoadingStage? = null
        override val causalEvidence: PlaybackLoadingCausalEvidence? = null
    }

    data class Loading(val evidence: PlaybackLoadingCausalEvidence) : PlaybackLoadingState {
        override val visibility = PlaybackLoadingVisibility.LOADING
        override val stage: PlaybackLoadingStage = evidence.stage
        override val causalEvidence: PlaybackLoadingCausalEvidence = evidence
    }
}

class PlaybackLoadingStateMachine(
    private val uptimeMillis: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    var state: PlaybackLoadingState = PlaybackLoadingState.None
        private set
    private var runtimeGeneration: Long? = null
    private var requestId: String = ""
    private var technicalSessionId: String? = null
    private var activeAudioSwitchToken: Long? = null

    fun beginOpening(
        runtimeGeneration: Long,
        requestId: String,
        technicalSessionId: String? = null
    ) {
        this.runtimeGeneration = runtimeGeneration
        this.requestId = requestId
        this.technicalSessionId = technicalSessionId
        activeAudioSwitchToken = null
        state = PlaybackLoadingState.Loading(
            PlaybackLoadingCausalEvidence.Opening(runtimeGeneration, requestId, technicalSessionId)
        )
    }

    fun bindTechnicalSession(technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration) return
        this.technicalSessionId = technicalSessionId
        if (state.stage != PlaybackLoadingStage.OPENING) return
        state = PlaybackLoadingState.Loading(
            PlaybackLoadingCausalEvidence.Opening(runtimeGeneration, requestId, technicalSessionId)
        )
    }

    fun beginSeek(targetSeconds: Double, technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration || this.technicalSessionId != technicalSessionId) return
        state = PlaybackLoadingState.Loading(
            PlaybackLoadingCausalEvidence.Seeking(
                runtimeGeneration = runtimeGeneration,
                technicalSessionId = technicalSessionId,
                targetSeconds = targetSeconds,
                startedAtMillis = max(1L, uptimeMillis())
            )
        )
    }

    fun endSeek(technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration ||
            this.technicalSessionId != technicalSessionId ||
            state.stage != PlaybackLoadingStage.SEEKING
        ) return
        state = PlaybackLoadingState.None
    }

    fun beginRecovery(technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration || this.technicalSessionId != technicalSessionId) return
        state = PlaybackLoadingState.Loading(
            PlaybackLoadingCausalEvidence.Recovering(
                runtimeGeneration = runtimeGeneration,
                technicalSessionId = technicalSessionId,
                startedAtMillis = max(1L, uptimeMillis())
            )
        )
    }

    fun endRecovery(technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration ||
            this.technicalSessionId != technicalSessionId ||
            state.stage != PlaybackLoadingStage.RECOVERING
        ) return
        state = PlaybackLoadingState.None
    }

    fun beginAudioTrackSwitch(
        fromTrackId: String?,
        targetSeconds: Double,
        technicalSessionId: String,
        runtimeGeneration: Long,
        token: Long? = null
    ) {
        if (this.runtimeGeneration != runtimeGeneration || this.technicalSessionId != technicalSessionId) return
        activeAudioSwitchToken = token
        state = PlaybackLoadingState.Loading(
            PlaybackLoadingCausalEvidence.SwitchingAudioTrack(
                runtimeGeneration = runtimeGeneration,
                technicalSessionId = technicalSessionId,
                fromTrackId = fromTrackId,
                targetSeconds = targetSeconds,
                startedAtMillis = max(1L, uptimeMillis())
            )
        )
    }

    fun endAudioTrackSwitch(
        technicalSessionId: String,
        runtimeGeneration: Long,
        token: Long? = null
    ) {
        if (this.runtimeGeneration != runtimeGeneration ||
            this.technicalSessionId != technicalSessionId ||
            state.stage != PlaybackLoadingStage.SWITCHING_AUDIO_TRACK
        ) return
        if (token != null && activeAudioSwitchToken != null && token != activeAudioSwitchToken) return
        activeAudioSwitchToken = null
        state = PlaybackLoadingState.None
    }

    fun presentationBecameUsable(technicalSessionId: String, runtimeGeneration: Long) {
        if (this.runtimeGeneration != runtimeGeneration ||
            this.technicalSessionId != technicalSessionId ||
            state.stage != PlaybackLoadingStage.OPENING
        ) return
        state = PlaybackLoadingState.None
    }

    fun receive(
        observation: PlaybackDeliveryContinuityObservation,
        technicalSessionId: String,
        runtimeGeneration: Long,
        lifecycle: PlaybackProductLifecycle
    ) {
        if (this.runtimeGeneration != runtimeGeneration || this.technicalSessionId != technicalSessionId) return
        when (observation.phase) {
            PlaybackDeliveryContinuityPhase.STARVED -> {
                if (state.stage == PlaybackLoadingStage.SEEKING ||
                    state.stage == PlaybackLoadingStage.SWITCHING_AUDIO_TRACK ||
                    state.stage == PlaybackLoadingStage.OPENING ||
                    lifecycle != PlaybackProductLifecycle.PLAYING
                ) return
                val ev = observation.evidence ?: return
                state = PlaybackLoadingState.Loading(
                    PlaybackLoadingCausalEvidence.Starved(runtimeGeneration, technicalSessionId, ev)
                )
            }
            PlaybackDeliveryContinuityPhase.RECOVERED -> {
                if (state.stage == PlaybackLoadingStage.RECOVERING) {
                    state = PlaybackLoadingState.None
                    return
                }
                val current = (state as? PlaybackLoadingState.Loading)?.evidence as? PlaybackLoadingCausalEvidence.Starved
                    ?: return
                if (current.technicalSessionId == technicalSessionId &&
                    current.deliveryContinuity.incidentId == observation.evidence?.incidentId
                ) {
                    state = PlaybackLoadingState.None
                }
            }
            PlaybackDeliveryContinuityPhase.INACTIVE -> clearTransientLoading()
        }
    }

    fun clearTransientLoading() {
        if (state.stage == PlaybackLoadingStage.STARVED || state.stage == PlaybackLoadingStage.RECOVERING) {
            state = PlaybackLoadingState.None
        }
    }

    fun clearStage() {
        state = PlaybackLoadingState.None
    }

    fun clear() {
        state = PlaybackLoadingState.None
        runtimeGeneration = null
        requestId = ""
        technicalSessionId = null
        activeAudioSwitchToken = null
    }
}

class PlaybackSeekIndicationController(
    private val loadingStateMachine: PlaybackLoadingStateMachine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val onStateChanged: (() -> Unit)? = null
) {
    var seekIndicationDelayMs: Long = 500L
    var seekIsInProgress: Boolean = false
        private set
    private var seekToken: Long = 0L
    private var delayJob: Job? = null

    fun beginSeek(
        targetSeconds: Double,
        technicalSessionId: String,
        runtimeGeneration: Long
    ): Long {
        seekToken += 1L
        val token = seekToken
        seekIsInProgress = true
        delayJob?.cancel()
        delayJob = scope.launch {
            delay(seekIndicationDelayMs)
            if (seekToken == token && seekIsInProgress) {
                loadingStateMachine.beginSeek(targetSeconds, technicalSessionId, runtimeGeneration)
                onStateChanged?.invoke()
            }
        }
        return token
    }

    fun completeSeek(
        token: Long,
        technicalSessionId: String,
        runtimeGeneration: Long
    ) {
        if (token != seekToken) return
        seekIsInProgress = false
        delayJob?.cancel()
        delayJob = null
        loadingStateMachine.endSeek(technicalSessionId, runtimeGeneration)
        onStateChanged?.invoke()
    }

    fun cancelAll() {
        seekToken += 1L
        seekIsInProgress = false
        delayJob?.cancel()
        delayJob = null
    }
}

data class PlaybackSurfaceGesturePreview(
    val originSeconds: Double,
    val offsetSeconds: Double,
    val targetSeconds: Double,
    val lowerReachableOffsetSeconds: Double,
    val upperReachableOffsetSeconds: Double
) {
    companion object {
        fun compute(
            originSeconds: Double,
            durationSeconds: Double,
            translation: Double,
            width: Double
        ): PlaybackSurfaceGesturePreview {
            val durFloor = floor(durationSeconds)
            val origin = min(max(0.0, floor(originSeconds)), durFloor)
            val lower = -min(30.0, origin)
            val upper = min(30.0, max(0.0, durFloor - origin))
            val normalized = min(1.0, abs(translation) / (width / 2.0))
            val damped = 30.0 * sin(normalized * PI / 2.0) * (if (translation < 0.0) -1.0 else 1.0)
            val offset = min(upper, max(lower, kotlin.math.round(damped)))
            return PlaybackSurfaceGesturePreview(
                originSeconds = origin,
                offsetSeconds = offset,
                targetSeconds = origin + offset,
                lowerReachableOffsetSeconds = lower,
                upperReachableOffsetSeconds = upper
            )
        }
    }
}

enum class PlaybackSurfaceGesturePhase {
    IDLE,
    PRESSING,
    WAITING_FOR_SECOND_TAP,
    HOLDING,
    SEEKING,
    REJECTED
}

data class PlaybackSurfaceGestureContext(
    var controlsVisible: Boolean = false,
    var enabled: Boolean = true,
    var isPlaying: Boolean = true,
    var positionSeconds: Double = 0.0,
    var durationSeconds: Double = 0.0,
    var playbackRate: Double = 1.0,
    var holdPlaybackRate: Double = 2.0,
    var transportSettled: Boolean = true
)

sealed interface PlaybackSurfaceGestureEffect {
    data object ToggleControls : PlaybackSurfaceGestureEffect
    data object DismissControls : PlaybackSurfaceGestureEffect
    data object TogglePlayback : PlaybackSurfaceGestureEffect
    data class SetRate(val rate: Double) : PlaybackSurfaceGestureEffect
    data class SeekPreviewActive(val active: Boolean) : PlaybackSurfaceGestureEffect
    data class Seek(val targetSeconds: Double, val wasPlaying: Boolean) : PlaybackSurfaceGestureEffect
}

class PlaybackSurfaceGestureState(
    val doubleTapInterval: Double = 0.3,
    val holdInterval: Double = 0.35
) {
    private data class Press(
        val startedAt: Double,
        val width: Double,
        val controlsVisible: Boolean,
        val enabled: Boolean,
        val isSecondTap: Boolean,
        var stationary: Boolean = true
    )

    private data class PendingTap(
        val deadline: Double,
        val controlsVisible: Boolean
    )

    private sealed interface Contact {
        data object Idle : Contact
        data class Pressing(val press: Press) : Contact
        data class Holding(val originalRate: Double) : Contact
        data class Seeking(val origin: Double, val duration: Double, val width: Double, val wasPlaying: Boolean) : Contact
        data object Rejected : Contact
    }

    private var contact: Contact = Contact.Idle
    private var pendingTap: PendingTap? = null
    var preview: PlaybackSurfaceGesturePreview? = null
        private set

    val phase: PlaybackSurfaceGesturePhase
        get() = when (contact) {
            Contact.Idle -> if (pendingTap == null) PlaybackSurfaceGesturePhase.IDLE else PlaybackSurfaceGesturePhase.WAITING_FOR_SECOND_TAP
            is Contact.Pressing -> PlaybackSurfaceGesturePhase.PRESSING
            is Contact.Holding -> PlaybackSurfaceGesturePhase.HOLDING
            is Contact.Seeking -> PlaybackSurfaceGesturePhase.SEEKING
            Contact.Rejected -> PlaybackSurfaceGesturePhase.REJECTED
        }

    val isShortcutSequence: Boolean
        get() = when (val c = contact) {
            is Contact.Pressing -> c.press.enabled && !c.press.controlsVisible
            is Contact.Holding, is Contact.Seeking -> true
            Contact.Idle -> pendingTap?.controlsVisible == false
            Contact.Rejected -> false
        }

    val deadline: Double?
        get() = when (val c = contact) {
            Contact.Idle -> pendingTap?.deadline
            is Contact.Pressing -> if (c.press.enabled && !c.press.controlsVisible && c.press.stationary) {
                c.press.startedAt + holdInterval
            } else {
                null
            }
            is Contact.Holding, is Contact.Seeking, Contact.Rejected -> null
        }

    fun begin(at: Double, width: Double, context: PlaybackSurfaceGestureContext): List<PlaybackSurfaceGestureEffect> {
        if (contact !is Contact.Idle) return emptyList()
        val effects = advance(to = at, context = context)
        val pending = pendingTap
        contact = Contact.Pressing(
            Press(
                startedAt = at,
                width = max(width, 0.0001),
                controlsVisible = pending?.controlsVisible
                    ?: if (effects.contains(PlaybackSurfaceGestureEffect.ToggleControls)) !context.controlsVisible else context.controlsVisible,
                enabled = context.enabled,
                isSecondTap = pending != null
            )
        )
        return effects
    }

    fun update(
        horizontal: Double,
        vertical: Double,
        at: Double,
        context: PlaybackSurfaceGestureContext
    ): List<PlaybackSurfaceGestureEffect> = when (val c = contact) {
        is Contact.Pressing -> {
            val press = c.press
            val threshold = min(12.0, press.width * 0.025)
            if (!press.enabled || press.controlsVisible) {
                if (max(abs(horizontal), abs(vertical)) >= threshold) {
                    contact = Contact.Rejected
                }
                emptyList()
            } else if (at > press.startedAt + holdInterval && press.stationary && context.isPlaying) {
                advance(to = at, context = context)
            } else if (abs(horizontal) >= threshold && abs(horizontal) >= abs(vertical)) {
                pendingTap = null
                if (context.durationSeconds <= 0.0) {
                    contact = Contact.Rejected
                    emptyList()
                } else {
                    val origin = min(context.durationSeconds, context.positionSeconds)
                    contact = Contact.Seeking(origin, context.durationSeconds, press.width, context.isPlaying)
                    preview = PlaybackSurfaceGesturePreview.compute(origin, context.durationSeconds, horizontal, press.width)
                    listOf(PlaybackSurfaceGestureEffect.SeekPreviewActive(true))
                }
            } else if (abs(vertical) >= threshold || abs(horizontal) >= threshold) {
                press.stationary = false
                pendingTap = null
                contact = Contact.Rejected
                emptyList()
            } else {
                advance(to = at, context = context)
            }
        }
        is Contact.Seeking -> {
            preview = PlaybackSurfaceGesturePreview.compute(c.origin, c.duration, horizontal, c.width)
            emptyList()
        }
        Contact.Idle, is Contact.Holding, Contact.Rejected -> emptyList()
    }

    fun advance(to: Double, context: PlaybackSurfaceGestureContext): List<PlaybackSurfaceGestureEffect> = when (val c = contact) {
        Contact.Idle -> {
            val tap = pendingTap
            if (tap != null && to >= tap.deadline) {
                pendingTap = null
                if (tap.controlsVisible) emptyList() else listOf(PlaybackSurfaceGestureEffect.ToggleControls)
            } else {
                emptyList()
            }
        }
        is Contact.Pressing -> {
            val press = c.press
            if (!press.enabled || press.controlsVisible || !press.stationary || to < press.startedAt + holdInterval) {
                emptyList()
            } else {
                pendingTap = null
                if (!context.isPlaying) {
                    contact = Contact.Pressing(press.copy(stationary = false))
                    emptyList()
                } else {
                    contact = Contact.Holding(context.playbackRate)
                    listOf(PlaybackSurfaceGestureEffect.SetRate(context.holdPlaybackRate))
                }
            }
        }
        is Contact.Holding, is Contact.Seeking, Contact.Rejected -> emptyList()
    }

    fun end(at: Double, context: PlaybackSurfaceGestureContext): List<PlaybackSurfaceGestureEffect> = when (val c = contact) {
        is Contact.Pressing -> {
            val press = c.press
            contact = Contact.Idle
            when {
                at - press.startedAt >= holdInterval -> {
                    pendingTap = null
                    emptyList()
                }
                press.enabled && !press.controlsVisible && !press.stationary -> {
                    pendingTap = null
                    emptyList()
                }
                !press.enabled -> {
                    pendingTap = null
                    if (press.controlsVisible) listOf(PlaybackSurfaceGestureEffect.DismissControls)
                    else listOf(PlaybackSurfaceGestureEffect.ToggleControls)
                }
                press.isSecondTap -> {
                    pendingTap = null
                    if (!context.transportSettled) {
                        if (press.controlsVisible) emptyList() else listOf(PlaybackSurfaceGestureEffect.ToggleControls)
                    } else {
                        if (press.controlsVisible) emptyList() else listOf(PlaybackSurfaceGestureEffect.TogglePlayback)
                    }
                }
                else -> {
                    pendingTap = PendingTap(deadline = at + doubleTapInterval, controlsVisible = press.controlsVisible)
                    if (press.controlsVisible) listOf(PlaybackSurfaceGestureEffect.DismissControls) else emptyList()
                }
            }
        }
        is Contact.Holding -> {
            contact = Contact.Idle
            listOf(PlaybackSurfaceGestureEffect.SetRate(c.originalRate))
        }
        is Contact.Seeking -> {
            val target = preview
            preview = null
            contact = Contact.Idle
            if (target != null && target.offsetSeconds != 0.0) {
                listOf(
                    PlaybackSurfaceGestureEffect.Seek(target.targetSeconds, c.wasPlaying),
                    PlaybackSurfaceGestureEffect.SeekPreviewActive(false)
                )
            } else {
                listOf(PlaybackSurfaceGestureEffect.SeekPreviewActive(false))
            }
        }
        Contact.Rejected -> {
            contact = Contact.Idle
            pendingTap = null
            emptyList()
        }
        Contact.Idle -> emptyList()
    }

    fun cancel(): List<PlaybackSurfaceGestureEffect> {
        val effects = when (val c = contact) {
            is Contact.Holding -> listOf(PlaybackSurfaceGestureEffect.SetRate(c.originalRate))
            is Contact.Seeking -> listOf(PlaybackSurfaceGestureEffect.SeekPreviewActive(false))
            Contact.Idle, is Contact.Pressing, Contact.Rejected -> emptyList()
        }
        contact = Contact.Idle
        pendingTap = null
        preview = null
        return effects
    }
}

class PlaybackSurfaceTransportIntent {
    var revision: Long = 0L
        private set
    var desiredPlaying: Boolean? = null
        private set
    var desiredRate: Double? = null
        private set

    fun toggle(isPlaying: Boolean, settled: Boolean = true): Boolean? {
        if (!settled) return null
        val desired = !(desiredPlaying ?: isPlaying)
        desiredPlaying = desired
        revision += 1L
        return desired
    }

    fun preservePlayback(isPlaying: Boolean, settled: Boolean = true) {
        if (desiredPlaying == null) {
            desiredPlaying = if (settled) isPlaying else null
        }
        revision += 1L
    }

    fun setRate(rate: Double) {
        desiredRate = rate
        revision += 1L
    }

    fun clear() {
        desiredPlaying = null
        desiredRate = null
        revision += 1L
    }
}

object PlaybackSurfaceSeekTravel {
    const val WINDOW_WIDTH: Double = 1200.0
    const val IMMERSIVE_SCALE: Double = 8.0
    val IMMERSIVE_WIDTH: Double = WINDOW_WIDTH * IMMERSIVE_SCALE

    fun width(presentation: PlaybackPresentation): Double = when (presentation) {
        PlaybackPresentation.DOCKED, PlaybackPresentation.PANORAMA -> IMMERSIVE_WIDTH
        PlaybackPresentation.WINDOW, PlaybackPresentation.PORTAL -> WINDOW_WIDTH
    }
}

data class MappedImmersiveTranslation(
    val horizontal: Double,
    val vertical: Double,
    val crossedDeadzone: Boolean
)

object ImmersiveSurfaceGestureMapper {
    const val WINDOW_EQUIVALENT_ANGULAR_WIDTH_RADIANS: Double = 0.54
    const val ENTRY_DEADZONE_FRACTION: Double = 0.01

    fun mapTranslation(
        startHitX: Double,
        startHitY: Double,
        startHitZ: Double,
        currentHitX: Double,
        currentHitY: Double,
        currentHitZ: Double,
        viewportWidthPx: Double,
        alreadyCrossedDeadzone: Boolean
    ): MappedImmersiveTranslation {
        val normalizedX: Double
        val normalizedY: Double
        val startRadius = sqrt(startHitX * startHitX + startHitY * startHitY + startHitZ * startHitZ)
        val currentRadius = sqrt(currentHitX * currentHitX + currentHitY * currentHitY + currentHitZ * currentHitZ)
        val isSpatialHit = abs(startHitZ) > 1.0 || abs(currentHitZ) > 1.0 || startRadius > max(viewportWidthPx * 2.0, 4096.0)
        if (isSpatialHit && startRadius > 1.0 && currentRadius > 1.0) {
            val fx = startHitX / startRadius
            val fy = startHitY / startRadius
            val fz = startHitZ / startRadius
            val horizLen = hypot(fx, fz)
            val rx: Double
            val rz: Double
            if (horizLen > 1e-4) {
                rx = -fz / horizLen
                rz = fx / horizLen
            } else {
                rx = 1.0
                rz = 0.0
            }
            val vx = -rz * fy
            val vy = rz * fx - rx * fz
            val vz = rx * fy
            val ux = currentHitX / currentRadius
            val uy = currentHitY / currentRadius
            val uz = currentHitZ / currentRadius
            val forwardDot = (ux * fx + uy * fy + uz * fz).coerceAtLeast(1e-4)
            val rightDot = ux * rx + uz * rz
            val downDot = ux * vx + uy * vy + uz * vz
            val angleX = atan2(rightDot, forwardDot)
            val angleY = atan2(downDot, forwardDot)
            normalizedX = angleX / WINDOW_EQUIVALENT_ANGULAR_WIDTH_RADIANS
            normalizedY = angleY / WINDOW_EQUIVALENT_ANGULAR_WIDTH_RADIANS
        } else {
            val safeWidth = max(viewportWidthPx, 1.0)
            normalizedX = (currentHitX - startHitX) / safeWidth
            normalizedY = (currentHitY - startHitY) / safeWidth
        }
        val magnitude = hypot(normalizedX, normalizedY)
        val crossed = alreadyCrossedDeadzone || magnitude >= ENTRY_DEADZONE_FRACTION
        if (!crossed) {
            return MappedImmersiveTranslation(0.0, 0.0, false)
        }
        return MappedImmersiveTranslation(
            horizontal = normalizedX * PlaybackSurfaceSeekTravel.IMMERSIVE_WIDTH,
            vertical = normalizedY * PlaybackSurfaceSeekTravel.IMMERSIVE_WIDTH,
            crossedDeadzone = true
        )
    }
}

object PlaybackSurfaceSeekFeedbackGeometry {
    const val WIDTH: Double = 320.0
    const val VIEWPORT_SECONDS: Double = 60.0
    const val HORIZONTAL_PADDING: Double = 16.0

    val pixelsPerSecond: Double = (WIDTH - HORIZONTAL_PADDING * 2.0) / VIEWPORT_SECONDS

    fun position(offsetSeconds: Double, selectedOffsetSeconds: Double): Double =
        WIDTH / 2.0 + (offsetSeconds - selectedOffsetSeconds) * pixelsPerSecond

    fun ticks(range: ClosedFloatingPointRange<Double>, interval: Double): List<Double> {
        val first = ceil(range.start / interval) * interval
        val out = mutableListOf<Double>()
        var current = first
        while (current <= range.endInclusive + 1e-9) {
            out.add(current)
            current += interval
        }
        return out
    }

    fun signedOffset(seconds: Double): String {
        val rounded = abs(seconds).roundToInt()
        val sign = if (seconds < 0.0) "−" else "+"
        return "$sign$rounded S"
    }
}

data class ImmersiveSeekFeedbackScreenPose(
    val center: Vec3f,
    val forward: Vec3f,
    val rotation: Quat4f,
    val widthMeters: Float,
    val heightMeters: Float
)

data class ImmersiveSeekFeedbackTransform(
    val position: Vec3f,
    val rotation: Quat4f,
    val scale: Float
)

object ImmersiveSeekFeedbackPlacement {
    const val PICO_ATTACHMENT_SCALE_TO_VISIONOS: Float = 0.832f
    const val DOCKED_LOCAL_LIFT_METERS: Float = 0.04f
    const val PANORAMA_FORWARD_OFFSET_METERS: Float = -2.0f
    const val PANORAMA_PANEL_SCALE: Float = 2.43f
    const val PANORAMA_EYE_HEIGHT_METERS: Float = 1.60f

    fun resolve(
        isPanorama: Boolean,
        screenPose: ImmersiveSeekFeedbackScreenPose?,
        dockedElevationDegrees: Float
    ): ImmersiveSeekFeedbackTransform {
        if (isPanorama) {
            return ImmersiveSeekFeedbackTransform(
                position = Vec3f(0f, PANORAMA_EYE_HEIGHT_METERS, PANORAMA_FORWARD_OFFSET_METERS),
                rotation = Quat4f.IDENTITY,
                scale = PANORAMA_PANEL_SCALE * PICO_ATTACHMENT_SCALE_TO_VISIONOS
            )
        }
        if (screenPose != null && screenPose.widthMeters > 0f && screenPose.heightMeters > 0f) {
            val meshScale = max(screenPose.widthMeters, screenPose.heightMeters)
            val lift = DOCKED_LOCAL_LIFT_METERS * meshScale
            return ImmersiveSeekFeedbackTransform(
                position = Vec3f(
                    screenPose.center.x + screenPose.forward.x * lift,
                    screenPose.center.y + screenPose.forward.y * lift,
                    screenPose.center.z + screenPose.forward.z * lift
                ),
                rotation = screenPose.rotation,
                scale = meshScale * PICO_ATTACHMENT_SCALE_TO_VISIONOS
            )
        }
        val theta = Math.toRadians(dockedElevationDegrees.toDouble()).toFloat()
        val fallbackDistance = 2.0f
        return ImmersiveSeekFeedbackTransform(
            position = Vec3f(
                0f,
                PANORAMA_EYE_HEIGHT_METERS + fallbackDistance * sin(theta),
                -fallbackDistance * cos(theta)
            ),
            rotation = Quat4f.fromAxisAngle(theta, Vec3f(1f, 0f, 0f)),
            scale = PANORAMA_PANEL_SCALE * PICO_ATTACHMENT_SCALE_TO_VISIONOS
        )
    }
}

interface GestureControllerRuntimeHost {
    val observationGeneration: Long
    val isStreamingPlayback: Boolean
    val productLifecycle: PlaybackProductLifecycle
    val playbackPosition: PlaybackPosition
    val currentPlaybackRate: Double
    val surfaceTransportIsSettled: Boolean
    fun togglePlaybackFromSurfaceGesture()
    fun setRateFromSurfaceGesture(rate: Double)
    fun setSurfaceGestureSeekPreviewActive(active: Boolean)
    fun seekFromSurfaceGesture(targetSeconds: Double, wasPlaying: Boolean)
    fun discardSurfaceTransportIntent()
}

interface GestureControllerSessionHost {
    val playbackPresentation: PlaybackPresentation
    val playbackShortcutsEnabled: Boolean
    val presentationTransition: PlaybackPresentationTransition?
    val showControls: Boolean
    val holdPlaybackSpeed: Double
    val windowSecondaryMenuIsPresented: Boolean
    fun toggleControlsFromSurfaceGesture()
}

class PlaybackSurfaceGestureController(
    private val runtime: GestureControllerRuntimeHost,
    private val session: GestureControllerSessionHost,
    private val clockSeconds: () -> Double = { System.nanoTime() / 1_000_000_000.0 }
) {
    var preview: PlaybackSurfaceGesturePreview? = null
        private set
    var phase: PlaybackSurfaceGesturePhase = PlaybackSurfaceGesturePhase.IDLE
        private set
    var originalPlaybackRate: Double? = null
        private set
    val deadlineSeconds: Double?
        get() = state.deadline

    private var inputOwner: UUID? = null
    private val state = PlaybackSurfaceGestureState()
    private var runtimeGeneration: Long = runtime.observationGeneration
    private var presentation: PlaybackPresentation = session.playbackPresentation

    private val extraGesturesEnabled: Boolean
        get() = !runtime.isStreamingPlayback && session.playbackShortcutsEnabled

    fun begin(owner: UUID): Boolean {
        synchronize()
        if (inputOwner != null && inputOwner != owner) cancel()
        if (phase != PlaybackSurfaceGesturePhase.IDLE && phase != PlaybackSurfaceGesturePhase.WAITING_FOR_SECOND_TAP) {
            return false
        }
        inputOwner = owner
        apply(
            state.begin(
                at = clockSeconds(),
                width = PlaybackSurfaceSeekTravel.width(presentation),
                context = currentContext()
            )
        )
        return true
    }

    fun update(horizontalTranslation: Double, verticalTranslation: Double = 0.0, owner: UUID) {
        synchronize()
        if (inputOwner != owner) return
        apply(state.update(horizontalTranslation, verticalTranslation, clockSeconds(), currentContext()))
    }

    fun advanceToNow() {
        synchronize()
        apply(state.advance(clockSeconds(), currentContext()))
    }

    fun end(owner: UUID) {
        synchronize()
        if (inputOwner != owner) return
        apply(state.end(clockSeconds(), currentContext()))
    }

    fun tap() {
        cancel()
        session.toggleControlsFromSurfaceGesture()
    }

    fun cancel(owner: UUID) {
        if (inputOwner != owner) return
        cancel()
    }

    fun cancel() {
        inputOwner = null
        apply(state.cancel())
    }

    fun synchronize() {
        if (runtimeGeneration != runtime.observationGeneration || presentation != session.playbackPresentation) {
            runtime.discardSurfaceTransportIntent()
            cancel()
            runtimeGeneration = runtime.observationGeneration
            presentation = session.playbackPresentation
        }
        if ((!session.playbackShortcutsEnabled && state.isShortcutSequence) || session.presentationTransition != null) {
            cancel()
        } else if (session.showControls && state.isShortcutSequence) {
            cancel()
        }
    }

    private fun currentContext(): PlaybackSurfaceGestureContext = PlaybackSurfaceGestureContext(
        controlsVisible = session.showControls,
        enabled = session.playbackShortcutsEnabled && session.presentationTransition == null,
        isPlaying = runtime.productLifecycle == PlaybackProductLifecycle.PLAYING,
        positionSeconds = runtime.playbackPosition.seconds,
        durationSeconds = runtime.playbackPosition.duration,
        playbackRate = runtime.currentPlaybackRate,
        holdPlaybackRate = session.holdPlaybackSpeed,
        transportSettled = runtime.surfaceTransportIsSettled
    )

    private fun apply(effects: List<PlaybackSurfaceGestureEffect>) {
        for (effect in effects) {
            when (effect) {
                PlaybackSurfaceGestureEffect.ToggleControls -> session.toggleControlsFromSurfaceGesture()
                PlaybackSurfaceGestureEffect.DismissControls -> {
                    if (session.showControls || session.windowSecondaryMenuIsPresented) {
                        session.toggleControlsFromSurfaceGesture()
                    }
                }
                PlaybackSurfaceGestureEffect.TogglePlayback -> {
                    if (extraGesturesEnabled) runtime.togglePlaybackFromSurfaceGesture()
                }
                is PlaybackSurfaceGestureEffect.SetRate -> {
                    if (extraGesturesEnabled) {
                        if (state.phase == PlaybackSurfaceGesturePhase.HOLDING) {
                            originalPlaybackRate = runtime.currentPlaybackRate
                        }
                        runtime.setRateFromSurfaceGesture(effect.rate)
                    }
                }
                is PlaybackSurfaceGestureEffect.SeekPreviewActive -> {
                    if (extraGesturesEnabled) runtime.setSurfaceGestureSeekPreviewActive(effect.active)
                }
                is PlaybackSurfaceGestureEffect.Seek -> {
                    if (extraGesturesEnabled) runtime.seekFromSurfaceGesture(effect.targetSeconds, effect.wasPlaying)
                }
            }
        }
        preview = state.preview
        phase = state.phase
        if (phase == PlaybackSurfaceGesturePhase.IDLE) inputOwner = null
        if (phase != PlaybackSurfaceGesturePhase.HOLDING) originalPlaybackRate = null
    }
}

enum class PlaybackHost(val rawValue: String) {
    WINDOW("window"),
    IMMERSIVE_SPACE("immersiveSpace")
}

enum class PlaybackLeaveReason(val rawValue: String) {
    BACK_BUTTON("backButton"),
    WINDOW_CLOSED_BY_WEARER("windowClosedByWearer"),
    APPLICATION_BACKGROUNDED("applicationBackgrounded"),
    FAILURE("failure")
}

sealed interface PlaybackResidency {
    val probeDescription: String

    data object Browsing : PlaybackResidency {
        override val probeDescription: String = "browsing"
    }

    data class Playing(val host: PlaybackHost) : PlaybackResidency {
        override val probeDescription: String = "playing:${host.rawValue}"
    }

    data class Closing(val sinceNanos: Long, val reason: PlaybackLeaveReason) : PlaybackResidency {
        override val probeDescription: String = "closing:${reason.rawValue}"
    }
}

object PlaybackCloseBudget {
    const val DEADLINE_MS: Long = 1_000L
}

data class ExternalSubtitleLease(
    val id: String,
    val displayName: String,
    val url: String,
    private val onRelease: () -> Unit = {}
) {
    private var released = false

    fun release() {
        if (released) return
        released = true
        onRelease()
    }
}

interface MediaSessionDriverPort {
    val activeSessionId: String?
    var onStatusChange: ((PlaybackProductLifecycle) -> Unit)?
    var onDiagnosticsChange: ((PlaybackPosition) -> Unit)?
    var onDeliveryContinuityChange: ((PlaybackDeliveryContinuityObservation) -> Unit)?
    var onAcceptedVideoFormatRevisionChange: ((Long) -> Unit)?
    suspend fun open(request: PlaybackLaunchRequest): String
    suspend fun addExternalSubtitle(lease: ExternalSubtitleLease): List<SubtitleTrackInfo>
    suspend fun close(clearSource: Boolean)
    fun abandon()
}

interface AudioSessionLifecyclePort {
    suspend fun activateForMoviePlayback()
    suspend fun deactivate()
}

class PlaybackResidencySessionManager(
    private val driverFactory: () -> MediaSessionDriverPort,
    private val audioSession: AudioSessionLifecyclePort,
    private val closeBudgetMs: Long = PlaybackCloseBudget.DEADLINE_MS
) {
    var residency: PlaybackResidency = PlaybackResidency.Browsing
        private set
    var activeSessionId: String? = null
        private set
    var currentLaunchRequest: PlaybackLaunchRequest? = null
        private set
    var productLifecycle: PlaybackProductLifecycle = PlaybackProductLifecycle.IDLE
        private set
    var playbackPosition: PlaybackPosition = PlaybackPosition()
        private set
    var effectiveVideoFormatRevision: Long = 0L
        private set
    var userVisibleIssue: PlaybackDomainIssue? = null
        private set
    var liveTechnicalSessionCount: Int = 0
        private set
    var retiringTechnicalSessionCount: Int = 0
        private set
    var availableSubtitleTracks: List<SubtitleTrackInfo> = emptyList()
        private set
    var currentSubtitleTrackId: String? = null
        private set
    var observationGeneration: Long = 0L
        private set

    val hasActivePlaybackRequest: Boolean get() = currentLaunchRequest != null
    val traceEvents: MutableList<String> = mutableListOf()
    var onPlaybackObservation: ((PlaybackRuntimeObservation) -> Unit)? = null
    var onResumeHealingRequired: (() -> Boolean)? = null

    private var activeDriver: MediaSessionDriverPort? = null
    private var openEpoch: Long = 0L
    private var activeSubtitleLeases: MutableList<ExternalSubtitleLease> = mutableListOf()
    private var subtitleIntent = SubtitleSelectionIntent()
    private var deferredNaturalEndPending: Boolean = false
    private var seekPreviewActive: Boolean = false
    var onPlaybackEnded: (() -> Unit)? = null

    fun prepareForPlayback(request: PlaybackLaunchRequest) {
        if (currentLaunchRequest == null || currentLaunchRequest != request) {
            observationGeneration += 1L
        }
        currentLaunchRequest = request
        productLifecycle = PlaybackProductLifecycle.LOADING
        if (residency !is PlaybackResidency.Playing) {
            residency = PlaybackResidency.Playing(PlaybackHost.WINDOW)
        }
    }

    fun recordPlaybackHost(host: PlaybackHost) {
        if (residency is PlaybackResidency.Playing) {
            residency = PlaybackResidency.Playing(host)
        }
    }

    suspend fun open(
        request: PlaybackLaunchRequest,
        initialSubtitleSources: List<ExternalSubtitleLease> = emptyList(),
        delayedSubtitleDiscovery: (suspend () -> List<ExternalSubtitleLease>)? = null,
        initialSubtitlePreference: SubtitleTrackSelectionPreference? = null,
        discoveryScope: CoroutineScope? = null
    ) {
        prepareForPlayback(request)
        openEpoch += 1L
        val myEpoch = openEpoch
        subtitleIntent = SubtitleSelectionIntent(initialSubtitlePreference)
        availableSubtitleTracks = emptyList()
        currentSubtitleTrackId = null
        userVisibleIssue = null

        val driver = driverFactory()
        bindDriverCallbacks(driver, myEpoch)
        try {
            audioSession.activateForMoviePlayback()
            val sid = driver.open(request)
            activeDriver = driver
            activeSessionId = sid
            liveTechnicalSessionCount = 1
            productLifecycle = PlaybackProductLifecycle.PLAYING
            residency = PlaybackResidency.Playing(PlaybackHost.WINDOW)

            for (source in initialSubtitleSources) {
                activeSubtitleLeases.add(source)
                runCatching {
                    val tracks = driver.addExternalSubtitle(source)
                    mergeDiscoveredSubtitles(tracks)
                }
            }

            if (delayedSubtitleDiscovery != null && discoveryScope != null) {
                discoveryScope.launch {
                    val discovered = runCatching { delayedSubtitleDiscovery() }.getOrDefault(emptyList())
                    if (openEpoch != myEpoch || activeDriver !== driver) {
                        for (lease in discovered) {
                            if (activeSubtitleLeases.none { it === lease }) {
                                lease.release()
                            }
                        }
                        return@launch
                    }
                    for (lease in discovered) {
                        if (activeSubtitleLeases.none { it === lease }) {
                            activeSubtitleLeases.add(lease)
                        }
                        runCatching {
                            val tracks = driver.addExternalSubtitle(lease)
                            if (openEpoch == myEpoch && activeDriver === driver) {
                                mergeDiscoveredSubtitles(tracks)
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            unbindDriverCallbacks(driver)
            activeDriver = null
            activeSessionId = null
            liveTechnicalSessionCount = 0
            userVisibleIssue = PlaybackDomainIssue.MediaOpeningFailed
            throw e
        }
    }

    fun selectSubtitleTrack(trackId: String?) {
        val pref = if (trackId == null) {
            SubtitleTrackSelectionPreference.Off
        } else {
            SubtitleTrackSelectionPreference.Track(trackId)
        }
        subtitleIntent.select(pref)
        currentSubtitleTrackId = trackId
        emit(PlaybackRuntimeObservationEvent.SubtitleSelectionChanged)
    }

    fun setSeekPreviewActive(active: Boolean) {
        seekPreviewActive = active
        if (!active && deferredNaturalEndPending) {
            deferredNaturalEndPending = false
            onPlaybackEnded?.invoke()
        }
    }

    fun deliverNaturalEnd() {
        productLifecycle = PlaybackProductLifecycle.ENDED
        emit(PlaybackRuntimeObservationEvent.Lifecycle(PlaybackProductLifecycle.ENDED))
        if (seekPreviewActive) {
            deferredNaturalEndPending = true
        } else {
            onPlaybackEnded?.invoke()
        }
    }

    fun resume() {
        if (productLifecycle == PlaybackProductLifecycle.FAILED) {
            onResumeHealingRequired?.invoke()
            return
        }
        productLifecycle = PlaybackProductLifecycle.PLAYING
    }

    fun setUserVisibleIssue(issue: PlaybackDomainIssue?) {
        userVisibleIssue = issue
    }

    fun stopForNextRequest() {
        val prev = activeDriver
        activeDriver = null
        activeSessionId = null
        liveTechnicalSessionCount = 0
        if (prev != null) unbindDriverCallbacks(prev)
        releaseActiveLeases()
    }

    suspend fun leavePlayback(reason: PlaybackLeaveReason, backgroundScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)) {
        openEpoch += 1L
        val closeEpoch = openEpoch
        deferredNaturalEndPending = false
        seekPreviewActive = false
        residency = PlaybackResidency.Closing(System.nanoTime(), reason)
        val departingDriver = activeDriver
        activeDriver = null
        activeSessionId = null
        currentLaunchRequest = null
        availableSubtitleTracks = emptyList()
        currentSubtitleTrackId = null
        userVisibleIssue = null
        productLifecycle = PlaybackProductLifecycle.IDLE
        if (departingDriver != null) {
            liveTechnicalSessionCount = 0
            retiringTechnicalSessionCount += 1
            unbindDriverCallbacks(departingDriver)
        }
        releaseActiveLeases()

        var overran = false
        try {
            withTimeout(closeBudgetMs) {
                departingDriver?.close(clearSource = true)
                if (openEpoch == closeEpoch) {
                    audioSession.deactivate()
                }
            }
            if (departingDriver != null) {
                retiringTechnicalSessionCount = max(0, retiringTechnicalSessionCount - 1)
            }
        } catch (_: TimeoutCancellationException) {
            overran = true
            if (departingDriver != null) {
                departingDriver.abandon()
                traceEvents.add("controller.close.abandoned abandonedDrivers=1")
                backgroundScope.launch {
                    runCatching { departingDriver.close(clearSource = true) }
                    retiringTechnicalSessionCount = max(0, retiringTechnicalSessionCount - 1)
                    if (openEpoch == closeEpoch) {
                        runCatching { audioSession.deactivate() }
                    }
                    traceEvents.add("runtime.close.lateSettled")
                }
            }
            traceEvents.add("runtime.close.overran")
        }
        residency = PlaybackResidency.Browsing
        if (!overran) {
            traceEvents.add("runtime.close.completed")
        }
    }

    private fun mergeDiscoveredSubtitles(newTracks: List<SubtitleTrackInfo>) {
        if (newTracks.isEmpty()) return
        val merged = availableSubtitleTracks.toMutableList()
        for (t in newTracks) {
            if (merged.none { it.id == t.id }) merged.add(t)
        }
        availableSubtitleTracks = merged
        val resolved = subtitleIntent.trackId(merged)
        if (resolved != null && currentSubtitleTrackId != resolved) {
            currentSubtitleTrackId = resolved
            emit(PlaybackRuntimeObservationEvent.SubtitleSelectionChanged)
        }
    }

    private fun releaseActiveLeases() {
        val toRelease = activeSubtitleLeases.toList()
        activeSubtitleLeases.clear()
        toRelease.forEach { it.release() }
    }

    private fun bindDriverCallbacks(driver: MediaSessionDriverPort, epoch: Long) {
        driver.onStatusChange = { status ->
            if (openEpoch == epoch) {
                productLifecycle = status
                if (status == PlaybackProductLifecycle.FAILED && userVisibleIssue == null) {
                    userVisibleIssue = PlaybackDomainIssue.PlaybackFailed
                }
                emit(PlaybackRuntimeObservationEvent.Lifecycle(status))
            }
        }
        driver.onDiagnosticsChange = { pos ->
            if (openEpoch == epoch) {
                playbackPosition = pos
                emit(PlaybackRuntimeObservationEvent.Diagnostics(pos, 0.0))
            }
        }
        driver.onAcceptedVideoFormatRevisionChange = { rev ->
            if (openEpoch == epoch) {
                effectiveVideoFormatRevision = rev
            }
        }
    }

    private fun unbindDriverCallbacks(driver: MediaSessionDriverPort) {
        driver.onStatusChange = null
        driver.onDiagnosticsChange = null
        driver.onDeliveryContinuityChange = null
        driver.onAcceptedVideoFormatRevisionChange = null
    }

    private fun emit(event: PlaybackRuntimeObservationEvent) {
        onPlaybackObservation?.invoke(PlaybackRuntimeObservation(observationGeneration, event))
    }
}

class RendererTransferCoordinator<Driver : Any, Renderer : Any>(
    private val onCloseDriver: suspend (Driver) -> Unit = {},
    private val onRestartVideoDelivery: (Driver, Renderer) -> Unit = { _, _ -> }
) {
    enum class Phase {
        EMPTY,
        ACTIVE,
        PREPARING,
        PREPARED,
        CUTOVER,
        SETTLED,
        CLOSING
    }

    enum class TransferMode {
        TECHNICAL_SESSION,
        RENDERER_GRAPH
    }

    data class TransferKey(
        val generation: Long,
        val logicalSessionId: String,
        val sourceTechnicalSessionId: String
    )

    data class SessionResource<D : Any, R : Any>(
        val sessionId: String,
        val driver: D,
        val renderer: R
    )

    data class ConsumerSnapshot(
        val presentation: PlaybackPresentation? = null,
        val entityId: String? = null,
        val boundVideoComponentRevision: Long? = null
    )

    sealed interface ConsumerClaimResult {
        data class Granted(val discarded: ConsumerSnapshot?) : ConsumerClaimResult
    }

    data class Activation<D : Any, R : Any>(
        val token: UUID,
        val activeResource: SessionResource<D, R>,
        val continuity: String
    )

    data class CutoverSnapshot(
        val token: UUID,
        val deliveryPending: Boolean,
        val continuity: String
    )

    class StaleTransferException : IllegalStateException("Stale transfer")

    var phase: Phase = Phase.EMPTY
        private set
    var activeResource: SessionResource<Driver, Renderer>? = null
        private set
    var consumerSnapshot: ConsumerSnapshot = ConsumerSnapshot()
        private set
    var videoDeliveryRecoveryCount: Int = 0
        private set

    val activeDriver: Driver? get() = activeResource?.driver
    val activeRenderer: Renderer? get() = activeResource?.renderer
    val transferIsInFlight: Boolean
        get() = phase == Phase.PREPARING || phase == Phase.PREPARED || phase == Phase.CUTOVER

    private var pendingKey: TransferKey? = null
    private var pendingMode: TransferMode? = null
    private var preparedReplacement: SessionResource<Driver, Renderer>? = null
    private var departingResource: SessionResource<Driver, Renderer>? = null
    private var installedGraphReplacement: Renderer? = null
    private var activeCutoverToken: UUID? = null
    private var activeCutoverContinuity: String? = null
    private var closeJob: Job? = null

    fun installActive(resource: SessionResource<Driver, Renderer>) {
        activeResource = resource
        phase = Phase.ACTIVE
    }

    fun claimConsumer(presentation: PlaybackPresentation, entityId: String): ConsumerClaimResult {
        val previous = consumerSnapshot.takeIf { it.presentation != null || it.entityId != null }
        consumerSnapshot = ConsumerSnapshot(presentation = presentation, entityId = entityId, boundVideoComponentRevision = null)
        return ConsumerClaimResult.Granted(discarded = previous)
    }

    fun recordRendererTargetBinding(revision: Long, currentRevision: Long, entityId: String): ConsumerSnapshot? {
        if (revision != currentRevision || consumerSnapshot.entityId != entityId) return null
        consumerSnapshot = consumerSnapshot.copy(boundVideoComponentRevision = revision)
        return consumerSnapshot
    }

    fun beginTransfer(key: TransferKey, mode: TransferMode) {
        if (phase != Phase.ACTIVE) throw StaleTransferException()
        pendingKey = key
        pendingMode = mode
        preparedReplacement = null
        installedGraphReplacement = null
        phase = Phase.PREPARING
    }

    fun finishTechnicalSessionPreparation(key: TransferKey, replacement: SessionResource<Driver, Renderer>) {
        if (phase != Phase.PREPARING || pendingKey != key || pendingMode != TransferMode.TECHNICAL_SESSION) {
            throw StaleTransferException()
        }
        val current = activeResource
        if (current != null && (replacement.driver === current.driver || replacement.renderer === current.renderer)) {
            throw StaleTransferException()
        }
        preparedReplacement = replacement
        phase = Phase.PREPARED
    }

    fun finishRendererGraphPreparation(key: TransferKey) {
        if (phase != Phase.PREPARING || pendingKey != key || pendingMode != TransferMode.RENDERER_GRAPH) {
            throw StaleTransferException()
        }
        phase = Phase.PREPARED
    }

    fun installRendererGraphReplacement(renderer: Renderer) {
        installedGraphReplacement = renderer
    }

    fun activateTechnicalSession(
        key: TransferKey,
        cutoverTimeSeconds: Double,
        beforeCutover: () -> Unit = {}
    ): Activation<Driver, Renderer> {
        if (phase != Phase.PREPARED || pendingKey != key || pendingMode != TransferMode.TECHNICAL_SESSION) {
            throw StaleTransferException()
        }
        val replacement = preparedReplacement ?: throw StaleTransferException()
        beforeCutover()
        departingResource = activeResource
        activeResource = replacement
        consumerSnapshot = ConsumerSnapshot()
        preparedReplacement = null
        val token = UUID.randomUUID()
        val continuity = "cutover:${cutoverTimeSeconds}"
        activeCutoverToken = token
        activeCutoverContinuity = continuity
        phase = Phase.CUTOVER
        return Activation(token, replacement, continuity)
    }

    fun activateRendererGraph(
        key: TransferKey,
        replacementRenderer: Renderer,
        cutoverTimeSeconds: Double,
        beforeCutover: () -> Unit = {}
    ): Activation<Driver, Renderer> {
        if (phase != Phase.PREPARED || pendingKey != key || pendingMode != TransferMode.RENDERER_GRAPH) {
            throw StaleTransferException()
        }
        val current = activeResource ?: throw StaleTransferException()
        beforeCutover()
        departingResource = current
        val next = current.copy(renderer = replacementRenderer)
        activeResource = next
        installedGraphReplacement = null
        consumerSnapshot = ConsumerSnapshot()
        val token = UUID.randomUUID()
        val continuity = "cutover:${cutoverTimeSeconds}"
        activeCutoverToken = token
        activeCutoverContinuity = continuity
        phase = Phase.CUTOVER
        return Activation(token, next, continuity)
    }

    fun cutoverSnapshot(generation: Long, logicalSessionId: String, activeTechnicalSessionId: String): CutoverSnapshot? {
        val token = activeCutoverToken ?: return null
        val key = pendingKey ?: return null
        if (key.generation != generation || key.logicalSessionId != logicalSessionId ||
            activeResource?.sessionId != activeTechnicalSessionId
        ) return null
        return CutoverSnapshot(token, phase == Phase.CUTOVER, activeCutoverContinuity.orEmpty())
    }

    fun cutoverIsCurrent(token: UUID, generation: Long, logicalSessionId: String, activeTechnicalSessionId: String): Boolean {
        val key = pendingKey ?: return false
        return activeCutoverToken == token &&
            phase == Phase.CUTOVER &&
            key.generation == generation &&
            key.logicalSessionId == logicalSessionId &&
            activeResource?.sessionId == activeTechnicalSessionId
    }

    fun completeCutover(token: UUID): Boolean {
        if (phase != Phase.CUTOVER || activeCutoverToken != token) return false
        phase = Phase.SETTLED
        return true
    }

    suspend fun retireDepartingAfterSceneDisappearance(): TransferMode? {
        if (phase != Phase.SETTLED) return null
        val mode = pendingMode
        val departing = departingResource
        departingResource = null
        pendingKey = null
        pendingMode = null
        activeCutoverToken = null
        activeCutoverContinuity = null
        if (mode == TransferMode.TECHNICAL_SESSION && departing != null) {
            onCloseDriver(departing.driver)
        }
        phase = Phase.ACTIVE
        return mode
    }

    suspend fun cancelPreparedTransfer(): Boolean {
        if (phase != Phase.PREPARING && phase != Phase.PREPARED) return false
        val mode = pendingMode
        val rep = preparedReplacement
        val graphRep = installedGraphReplacement
        preparedReplacement = null
        installedGraphReplacement = null
        pendingKey = null
        pendingMode = null
        phase = Phase.ACTIVE
        if (mode == TransferMode.TECHNICAL_SESSION && rep != null) {
            onCloseDriver(rep.driver)
        } else if (mode == TransferMode.RENDERER_GRAPH && graphRep != null) {
            val current = activeResource
            if (current != null) {
                activeResource = current.copy(renderer = graphRep)
                videoDeliveryRecoveryCount += 1
                onRestartVideoDelivery(current.driver, graphRep)
            }
        }
        return true
    }

    suspend fun abandonInstalledRendererGraph(key: TransferKey, replacementRenderer: Renderer): Boolean {
        if (phase != Phase.PREPARED || pendingKey != key || pendingMode != TransferMode.RENDERER_GRAPH) return false
        val current = activeResource ?: return false
        activeResource = current.copy(renderer = replacementRenderer)
        installedGraphReplacement = null
        pendingKey = null
        pendingMode = null
        phase = Phase.ACTIVE
        videoDeliveryRecoveryCount += 1
        onRestartVideoDelivery(current.driver, replacementRenderer)
        return true
    }

    suspend fun recoverAbortedCutover(): Boolean {
        if (phase != Phase.CUTOVER) return false
        val current = activeResource ?: return false
        departingResource = null
        pendingKey = null
        pendingMode = null
        activeCutoverToken = null
        activeCutoverContinuity = null
        phase = Phase.ACTIVE
        videoDeliveryRecoveryCount += 1
        onRestartVideoDelivery(current.driver, current.renderer)
        return true
    }

    suspend fun close(): Boolean {
        if (phase == Phase.EMPTY || phase == Phase.CLOSING) return false
        phase = Phase.CLOSING
        val active = activeResource
        val prepared = preparedReplacement
        val departing = departingResource
        activeResource = null
        preparedReplacement = null
        departingResource = null
        installedGraphReplacement = null
        pendingKey = null
        pendingMode = null
        activeCutoverToken = null
        activeCutoverContinuity = null
        consumerSnapshot = ConsumerSnapshot()
        if (active != null) onCloseDriver(active.driver)
        if (prepared != null && prepared.driver !== active?.driver) onCloseDriver(prepared.driver)
        if (departing != null && departing.driver !== active?.driver) onCloseDriver(departing.driver)
        phase = Phase.EMPTY
        return true
    }
}

data class DeveloperProcessMetrics(
    val footprintBytes: Long = 0L,
    val limitBytes: Long = 0L,
    val limitIsReported: Boolean = false,
    val graphicsFootprintBytes: Long? = null,
    val internalBytes: Long = 0L,
    val untaggedResidualBytes: Long? = null,
    val ioSurfaceResidentBytes: Long? = null,
    val ioAcceleratorResidentBytes: Long? = null,
    val coreMediaResidentBytes: Long? = null,
    val videoBitstreamResidentBytes: Long? = null,
    val refreshHz: Double? = null,
    val stallCount: Int = 0
)

data class ProcessMemoryFootprintReading(
    val footprintBytes: Long,
    val availableBytes: Long,
    val mediaFootprintBytes: Long,
    val graphicsFootprintBytes: Long,
    val compressedBytes: Long,
    val internalBytes: Long,
    val externalBytes: Long,
    val purgeableNonvolatileBytes: Long
) {
    val untaggedResidualBytes: Long
        get() = footprintBytes - mediaFootprintBytes - graphicsFootprintBytes - compressedBytes - internalBytes - externalBytes - purgeableNonvolatileBytes
}

data class DeveloperStatsDiagnostics(
    val nominalFrameRate: Double = 0.0,
    val videoPixelWidth: Int = 0,
    val videoPixelHeight: Int = 0,
    val decodedBytesPerPixel: Int = 0,
    val videoReorderDepth: Int = 0,
    val rendererDroppedFrameCount: Int? = null
)

data class DeveloperStatsField(
    val key: String,
    val value: String,
    val unit: String? = null,
    val denominator: String? = null,
    val suffix: String? = null
)

data class DeveloperStatsGroup(
    val id: String,
    val fields: List<DeveloperStatsField>
)

object DeveloperStatsLine {
    private const val MIB: Long = 1_048_576L

    fun groups(
        metrics: DeveloperProcessMetrics,
        sceneUpdatesPerSecond: Double? = null,
        enqueuedSamplesPerSecond: Double? = null,
        playback: DeveloperStatsDiagnostics? = null,
        sessionIsActive: Boolean = false,
        requestedRefreshHz: Float? = null,
        requestStatus: String = "Not requested",
        showsDetails: Boolean = false
    ): List<DeveloperStatsGroup> {
        val result = mutableListOf<DeveloperStatsGroup>()
        val allMemory = mutableListOf(
            DeveloperStatsField(
                key = "Memory",
                value = megabytes(metrics.footprintBytes),
                unit = "MB",
                denominator = if (metrics.limitIsReported) megabytes(metrics.limitBytes) else null
            ),
            DeveloperStatsField(
                key = "Internal",
                value = megabytes(metrics.internalBytes),
                unit = "MB"
            )
        )
        metrics.graphicsFootprintBytes?.let { graphics ->
            allMemory.add(DeveloperStatsField("Graphics", megabytes(max(graphics, 0L)), "MB"))
        }
        val optionalTags = listOf(
            "IOSurface" to metrics.ioSurfaceResidentBytes,
            "GPU buffers" to metrics.ioAcceleratorResidentBytes,
            "CoreMedia" to metrics.coreMediaResidentBytes,
            "Bitstream" to metrics.videoBitstreamResidentBytes
        )
        for ((tag, bytes) in optionalTags) {
            if (bytes != null && bytes > 0L) {
                allMemory.add(DeveloperStatsField(tag, megabytes(bytes), "MB"))
            }
        }
        val memoryDetails = allMemory.drop(1)
        val appFields = mutableListOf(allMemory.first())
        if (sceneUpdatesPerSecond != null) {
            appFields.add(DeveloperStatsField("Scene updates", sceneUpdatesPerSecond.roundToInt().toString(), "Hz"))
        }

        val cadence = listOf(
            DeveloperStatsField(
                key = "Video",
                value = playback?.takeIf { it.nominalFrameRate > 0.0 }?.let { String.format(Locale.US, "%.3f", it.nominalFrameRate) } ?: "—",
                unit = "fps"
            ),
            DeveloperStatsField(
                key = "Requested",
                value = requestedRefreshHz?.let { String.format(Locale.US, "%.0f", it) } ?: requestStatus,
                unit = if (requestedRefreshHz == null) null else "Hz"
            ),
            DeveloperStatsField(
                key = "DisplayLink",
                value = metrics.refreshHz?.let { String.format(Locale.US, "%.3f", it) } ?: "—",
                unit = "Hz",
                suffix = "(app updates)"
            )
        )
        result.add(DeveloperStatsGroup("cadence", cadence))

        if (sessionIsActive && playback != null) {
            val sessionFields = mutableListOf<DeveloperStatsField>()
            if (playback.nominalFrameRate > 0.0) {
                sessionFields.add(
                    DeveloperStatsField(
                        key = "Enqueued",
                        value = enqueuedSamplesPerSecond?.let { String.format(Locale.US, "%.2f", it) } ?: "—",
                        unit = " frames/s"
                    )
                )
            }
            sessionFields.add(
                DeveloperStatsField(
                    key = "Dropped",
                    value = playback.rendererDroppedFrameCount?.toString() ?: "—",
                    unit = " frames"
                )
            )
            result.add(DeveloperStatsGroup("session", sessionFields))
        }

        result.add(DeveloperStatsGroup("application", appFields))
        if (showsDetails) {
            for (start in memoryDetails.indices step 3) {
                result.add(
                    DeveloperStatsGroup(
                        id = "memory-details-$start",
                        fields = memoryDetails.subList(start, min(start + 3, memoryDetails.size))
                    )
                )
            }
        }
        return result
    }

    fun text(
        metrics: DeveloperProcessMetrics,
        sceneUpdatesPerSecond: Double? = null,
        enqueuedSamplesPerSecond: Double? = null,
        playback: DeveloperStatsDiagnostics? = null,
        sessionIsActive: Boolean = false,
        requestedRefreshHz: Float? = null,
        requestStatus: String = "Not requested",
        showsDetails: Boolean = false
    ): String {
        val gs = groups(
            metrics = metrics,
            sceneUpdatesPerSecond = sceneUpdatesPerSecond,
            enqueuedSamplesPerSecond = enqueuedSamplesPerSecond,
            playback = playback,
            sessionIsActive = sessionIsActive,
            requestedRefreshHz = requestedRefreshHz,
            requestStatus = requestStatus,
            showsDetails = showsDetails
        )
        return gs.joinToString(" | ") { group ->
            group.fields.joinToString(" · ") { f ->
                buildString {
                    append(f.key)
                    append(' ')
                    append(f.value)
                    if (f.denominator != null) {
                        append('/')
                        append(f.denominator)
                    }
                    if (f.unit != null) append(f.unit)
                    if (f.suffix != null) {
                        append(' ')
                        append(f.suffix)
                    }
                }
            }
        }
    }

    private fun megabytes(bytes: Long): String = (bytes / MIB).toString()
}

data class AudioDeliveryObservation(
    val providerKind: String,
    val sourceCodecName: String,
    val isFloatPcm: Boolean,
    val isInterleaved: Boolean,
    val sampleCount: Int,
    val presentationTimestampsMonotonic: Boolean,
    val timestampObservationCount: Int,
    val trueHdDecoderInputPacketCount: Int = 0,
    val trueHdDecoderBatchCount: Int = 0,
    val trueHdAggregatedDecoderBatchCount: Int = 0,
    val trueHdOutputSampleBufferCount: Int = 0,
    val trueHdLastDecoderBatchInputPacketCount: Int = 0
)

object PlaybackDeliveryAccessibility {
    fun fields(
        sourcePixelFormat: String?,
        destinationPixelFormat: String?,
        dolbyVisionProfile: Int?,
        dolbyVisionCrossCompatibilityId: Int?,
        audioDelivery: AudioDeliveryObservation?
    ): List<String> {
        val out = mutableListOf<String>()
        sourcePixelFormat?.let { out.add("sourcePixelFormat=$it") }
        destinationPixelFormat?.let { out.add("destinationPixelFormat=$it") }
        dolbyVisionProfile?.let { out.add("dolbyVisionProfile=$it") }
        dolbyVisionCrossCompatibilityId?.let { out.add("dolbyVisionCrossCompatibilityID=$it") }
        audioDelivery?.let { a ->
            out.add("audioProviderKind=${a.providerKind}")
            out.add("audioSourceCodec=${a.sourceCodecName}")
            out.add("audioDeliveryIsFloatPCM=${a.isFloatPcm}")
            out.add("audioDeliveryIsInterleaved=${a.isInterleaved}")
            out.add("audioDeliverySampleCount=${a.sampleCount}")
            out.add("audioDeliveryTimestampsMonotonic=${a.presentationTimestampsMonotonic}")
            out.add("audioDeliveryTimestampObservationCount=${a.timestampObservationCount}")
            out.add("audioTrueHDDecoderInputPacketCount=${a.trueHdDecoderInputPacketCount}")
            out.add("audioTrueHDDecoderBatchCount=${a.trueHdDecoderBatchCount}")
            out.add("audioTrueHDAggregatedDecoderBatchCount=${a.trueHdAggregatedDecoderBatchCount}")
            out.add("audioTrueHDOutputSampleBufferCount=${a.trueHdOutputSampleBufferCount}")
            out.add("audioTrueHDLastDecoderBatchInputPacketCount=${a.trueHdLastDecoderBatchInputPacketCount}")
        }
        return out
    }
}

enum class PlaybackOutputBoundary {
    MEDIA_SESSION,
    VIDEO_SAMPLE_STREAM,
    RENDERER_INPUT,
    DECODER_BOOTSTRAP,
    TIMELINE_RATE,
    REALITY_KIT_BINDING,
    VIDEO_COMPONENT,
    DISPLAYED_VIDEO,
    ENDED_IMAGE_CLEARANCE,
    AUDIO_SAMPLE_STREAM,
    AUDIO_RENDERER,
    AUDIO_SESSION,
    AUDIO_ROUTE,
    ENDED_AUDIO_SESSION_DEACTIVATION,
    SECOND_OBSERVATION,
    TIMELINE_ADVANCEMENT,
    VIDEO_SAMPLE_ADVANCEMENT,
    AUDIO_SAMPLE_ADVANCEMENT,
    READY
}

data class PlaybackOutputObservation(
    val capturedAtSeconds: Double,
    val mediaSessionId: String?,
    val streamEpoch: Long,
    val lifecycle: PlaybackProductLifecycle,
    val positionSeconds: Double,
    val videoSampleCount: Long,
    val acceptedRendererInputCount: Long,
    val decoderBootstrapComplete: Boolean,
    val requestedPlaybackRate: Float,
    val actualTimebaseRate: Float,
    val realityKitRendererBound: Boolean,
    val videoComponentReady: Boolean,
    val displayedPixelBuffer: Boolean,
    val hasAudio: Boolean,
    val audioSampleBufferCount: Long,
    val audioRendererSampleBufferCount: Long,
    val audioRendererStreamEpoch: Long,
    val audioRendererStatus: String,
    val audioRendererVolume: Float,
    val audioRendererMuted: Boolean,
    val audioRendererError: String?,
    val audioSessionActive: Boolean,
    val audioSessionCategory: String,
    val audioSessionMode: String,
    val audioSessionOutputPortTypes: List<String>,
    val systemOutputVolume: Float
)

object PlaybackOutputVerification {
    fun firstIncompleteBoundary(
        current: PlaybackOutputObservation,
        previous: PlaybackOutputObservation? = null
    ): PlaybackOutputBoundary {
        if (current.mediaSessionId == null) return PlaybackOutputBoundary.MEDIA_SESSION
        if (current.videoSampleCount <= 0L) return PlaybackOutputBoundary.VIDEO_SAMPLE_STREAM
        if (current.acceptedRendererInputCount <= 0L) return PlaybackOutputBoundary.RENDERER_INPUT
        if (current.lifecycle == PlaybackProductLifecycle.ENDED) {
            if (!current.realityKitRendererBound) return PlaybackOutputBoundary.REALITY_KIT_BINDING
            if (current.displayedPixelBuffer) return PlaybackOutputBoundary.ENDED_IMAGE_CLEARANCE
            if (current.audioSessionActive) return PlaybackOutputBoundary.ENDED_AUDIO_SESSION_DEACTIVATION
            return PlaybackOutputBoundary.READY
        }
        if (!current.decoderBootstrapComplete) return PlaybackOutputBoundary.DECODER_BOOTSTRAP
        if (current.lifecycle == PlaybackProductLifecycle.PLAYING &&
            current.requestedPlaybackRate > 0f &&
            current.actualTimebaseRate <= 0f
        ) {
            return PlaybackOutputBoundary.TIMELINE_RATE
        }
        if (!current.realityKitRendererBound) return PlaybackOutputBoundary.REALITY_KIT_BINDING
        if (!current.videoComponentReady) return PlaybackOutputBoundary.VIDEO_COMPONENT
        if (!current.displayedPixelBuffer) return PlaybackOutputBoundary.DISPLAYED_VIDEO

        if (current.hasAudio && current.lifecycle == PlaybackProductLifecycle.PLAYING) {
            if (current.audioSampleBufferCount <= 0L) return PlaybackOutputBoundary.AUDIO_SAMPLE_STREAM
            if (current.audioRendererSampleBufferCount <= 0L ||
                current.audioRendererStatus != "rendering" ||
                current.audioRendererVolume <= 0f ||
                current.audioRendererMuted ||
                current.audioRendererError != null
            ) {
                return PlaybackOutputBoundary.AUDIO_RENDERER
            }
            if (!current.audioSessionActive) return PlaybackOutputBoundary.AUDIO_SESSION
            if (current.audioSessionCategory != "AVAudioSessionCategoryPlayback" ||
                current.audioSessionMode != "AVAudioSessionModeMoviePlayback" ||
                current.audioSessionOutputPortTypes.isEmpty() ||
                current.systemOutputVolume <= 0f
            ) {
                return PlaybackOutputBoundary.AUDIO_ROUTE
            }
        }

        if (current.lifecycle != PlaybackProductLifecycle.PLAYING) return PlaybackOutputBoundary.READY
        if (previous == null ||
            previous.mediaSessionId != current.mediaSessionId ||
            previous.streamEpoch != current.streamEpoch ||
            previous.capturedAtSeconds >= current.capturedAtSeconds
        ) {
            return PlaybackOutputBoundary.SECOND_OBSERVATION
        }
        if (current.positionSeconds <= previous.positionSeconds) return PlaybackOutputBoundary.TIMELINE_ADVANCEMENT
        if (current.videoSampleCount <= previous.videoSampleCount) return PlaybackOutputBoundary.VIDEO_SAMPLE_ADVANCEMENT
        if (current.hasAudio && current.audioSampleBufferCount <= previous.audioSampleBufferCount) {
            return PlaybackOutputBoundary.AUDIO_SAMPLE_ADVANCEMENT
        }
        return PlaybackOutputBoundary.READY
    }
}
