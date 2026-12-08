package com.xiongzhipeng.enchron.playbackcore

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.max

@Serializable
enum class PlaybackDeliveryLane(val rawValue: String) {
    @SerialName("video")
    VIDEO("video"),

    @SerialName("audio")
    AUDIO("audio")
}

data class MediaTime(
    val value: Long,
    val timescale: Int = 1_000,
    val flags: Int = FLAG_VALID,
    val epoch: Long = 0L
) : Comparable<MediaTime> {
    val isValid: Boolean
        get() = (flags and FLAG_VALID) != 0 && timescale > 0

    val isNumeric: Boolean
        get() = isValid && (flags and (FLAG_POSITIVE_INFINITY or FLAG_NEGATIVE_INFINITY or FLAG_INDEFINITE)) == 0

    val seconds: Double
        get() = when {
            (flags and FLAG_POSITIVE_INFINITY) != 0 -> Double.POSITIVE_INFINITY
            (flags and FLAG_NEGATIVE_INFINITY) != 0 -> Double.NEGATIVE_INFINITY
            !isNumeric -> Double.NaN
            else -> value.toDouble() / timescale.toDouble()
        }

    override fun compareTo(other: MediaTime): Int {
        if (timescale == other.timescale && isNumeric && other.isNumeric) {
            return value.compareTo(other.value)
        }
        return seconds.compareTo(other.seconds)
    }

    operator fun minus(other: MediaTime): MediaTime {
        if (timescale == other.timescale && isNumeric && other.isNumeric) {
            return MediaTime(value - other.value, timescale)
        }
        return fromSeconds(seconds - other.seconds, max(timescale, other.timescale))
    }

    companion object {
        const val FLAG_VALID: Int = 1
        const val FLAG_HAS_BEEN_ROUNDED: Int = 2
        const val FLAG_POSITIVE_INFINITY: Int = 4
        const val FLAG_NEGATIVE_INFINITY: Int = 8
        const val FLAG_INDEFINITE: Int = 16

        val ZERO: MediaTime = MediaTime(0L, 600)
        val INVALID: MediaTime = MediaTime(0L, 0, flags = 0)
        val POSITIVE_INFINITY: MediaTime = MediaTime(0L, 1, flags = FLAG_VALID or FLAG_POSITIVE_INFINITY)
        val NEGATIVE_INFINITY: MediaTime = MediaTime(0L, 1, flags = FLAG_VALID or FLAG_NEGATIVE_INFINITY)
        val INDEFINITE: MediaTime = MediaTime(0L, 1, flags = FLAG_VALID or FLAG_INDEFINITE)

        fun fromSeconds(seconds: Double, timescale: Int = 60_000): MediaTime {
            return when {
                seconds.isNaN() -> INVALID
                seconds == Double.POSITIVE_INFINITY -> POSITIVE_INFINITY
                seconds == Double.NEGATIVE_INFINITY -> NEGATIVE_INFINITY
                else -> MediaTime(kotlin.math.round(seconds * timescale.toDouble()).toLong(), timescale)
            }
        }
    }
}

data class PlaybackTimelineProgressRun(
    val generation: Long,
    val videoStreamEpoch: Long,
    val audioStreamEpoch: Long,
    val requestedRate: Float,
    val applicationHostTime: MediaTime
)

data class PlaybackTimelineClockReading(
    val mediaTime: MediaTime,
    val sourceTime: MediaTime,
    val ultimateSourceTime: MediaTime,
    val directRate: Double,
    val effectiveRate: Double
)

data class PlaybackTimelineFrozenLane(
    val lane: PlaybackDeliveryLane,
    val blockedPresentationTime: MediaTime,
    val previous: PlaybackTimelineClockReading,
    val detected: PlaybackTimelineClockReading
)

@Serializable
enum class PlaybackTimelineHostWatchdogCause(val rawValue: String) {
    @SerialName("stoppedTimebase")
    STOPPED_TIMEBASE("stoppedTimebase"),

    @SerialName("frozenMediaClock")
    FROZEN_MEDIA_CLOCK("frozenMediaClock")
}

data class PlaybackTimelineHostWatchdogEvidence(
    val cause: PlaybackTimelineHostWatchdogCause,
    val first: PlaybackTimelineClockReading,
    val detected: PlaybackTimelineClockReading,
    val consecutiveObservationCount: Int
)

sealed class PlaybackTimelineProgressIncidentEvidence {
    data class BlockedLanes(val lanes: Map<PlaybackDeliveryLane, PlaybackTimelineFrozenLane>) :
        PlaybackTimelineProgressIncidentEvidence()

    data class HostWatchdog(val watchdog: PlaybackTimelineHostWatchdogEvidence) :
        PlaybackTimelineProgressIncidentEvidence()
}

data class PlaybackTimelineProgressIncident(
    val incidentID: Long,
    val run: PlaybackTimelineProgressRun,
    val frozenMediaTime: MediaTime,
    val evidence: PlaybackTimelineProgressIncidentEvidence,
    val reanchorHostTime: MediaTime? = null
) {
    val frozenLanes: Map<PlaybackDeliveryLane, PlaybackTimelineFrozenLane>
        get() = (evidence as? PlaybackTimelineProgressIncidentEvidence.BlockedLanes)?.lanes ?: emptyMap()
}

sealed class PlaybackTimelineProgressDecision {
    data object None : PlaybackTimelineProgressDecision()
    data class Reanchor(val incident: PlaybackTimelineProgressIncident) : PlaybackTimelineProgressDecision()
    data class Resumed(
        val incident: PlaybackTimelineProgressIncident,
        val reading: PlaybackTimelineClockReading
    ) : PlaybackTimelineProgressDecision()
    data class NotResumed(
        val incident: PlaybackTimelineProgressIncident,
        val reading: PlaybackTimelineClockReading
    ) : PlaybackTimelineProgressDecision()
}

fun timelineProgressHostWatchdogIsEligible(
    isClosed: Boolean,
    isResetting: Boolean,
    isCloseInProgress: Boolean,
    deliveryPrerollIsPending: Boolean,
    videoSampleDeliveryIsSuspended: Boolean,
    lifecycleIsPlaying: Boolean,
    timelineStartRate: Float,
    hasActiveOperation: Boolean
): Boolean {
    return !isClosed &&
        !isResetting &&
        !isCloseInProgress &&
        !videoSampleDeliveryIsSuspended &&
        lifecycleIsPlaying &&
        timelineStartRate > 0.0f &&
        !hasActiveOperation &&
        (deliveryPrerollIsPending || !deliveryPrerollIsPending)
}

fun timelineProgressDecisionIsEligible(
    incident: PlaybackTimelineProgressIncident,
    blockedLaneIsEligible: Boolean,
    hostWatchdogIsEligible: Boolean
): Boolean {
    return when (incident.evidence) {
        is PlaybackTimelineProgressIncidentEvidence.BlockedLanes -> blockedLaneIsEligible
        is PlaybackTimelineProgressIncidentEvidence.HostWatchdog -> hostWatchdogIsEligible
    }
}

class PlaybackTimelineProgressRecovery {
    private data class HostWatchdogState(
        var previous: PlaybackTimelineClockReading? = null,
        var firstQualifying: PlaybackTimelineClockReading? = null,
        var cause: PlaybackTimelineHostWatchdogCause? = null,
        var consecutiveObservationCount: Int = 0
    )

    private sealed class Phase {
        data object Inactive : Phase()
        data class Observing(
            val run: PlaybackTimelineProgressRun,
            val previousByLane: MutableMap<PlaybackDeliveryLane, PlaybackTimelineClockReading>,
            val frozenByLane: MutableMap<PlaybackDeliveryLane, PlaybackTimelineFrozenLane>,
            var hostWatchdog: HostWatchdogState
        ) : Phase()
        data class Claimed(val incident: PlaybackTimelineProgressIncident) : Phase()
        data class ReanchorApplied(val incident: PlaybackTimelineProgressIncident) : Phase()
        data class NotResumed(val incident: PlaybackTimelineProgressIncident) : Phase()
    }

    private var phase: Phase = Phase.Inactive
    private var nextGeneration: Long = 0L
    private var nextIncidentID: Long = 0L

    val currentRun: PlaybackTimelineProgressRun?
        get() = when (val current = phase) {
            Phase.Inactive -> null
            is Phase.Observing -> current.run
            is Phase.Claimed -> current.incident.run
            is Phase.ReanchorApplied -> current.incident.run
            is Phase.NotResumed -> current.incident.run
        }

    fun activate(
        requestedRate: Float,
        applicationHostTime: MediaTime,
        videoStreamEpoch: Long,
        audioStreamEpoch: Long
    ): PlaybackTimelineProgressRun {
        nextGeneration += 1L
        val run = PlaybackTimelineProgressRun(
            generation = nextGeneration,
            videoStreamEpoch = videoStreamEpoch,
            audioStreamEpoch = audioStreamEpoch,
            requestedRate = requestedRate,
            applicationHostTime = applicationHostTime
        )
        phase = Phase.Observing(
            run = run,
            previousByLane = HashMap(),
            frozenByLane = HashMap(),
            hostWatchdog = HostWatchdogState()
        )
        return run
    }

    fun invalidate() {
        phase = Phase.Inactive
    }

    fun matches(videoStreamEpoch: Long, audioStreamEpoch: Long, requestedRate: Float): Boolean {
        val run = currentRun ?: return false
        return run.videoStreamEpoch == videoStreamEpoch &&
            run.audioStreamEpoch == audioStreamEpoch &&
            run.requestedRate == requestedRate
    }

    fun matches(run: PlaybackTimelineProgressRun): Boolean {
        return currentRun == run
    }

    fun observeHostWatchdog(
        run: PlaybackTimelineProgressRun,
        reading: PlaybackTimelineClockReading
    ): PlaybackTimelineProgressDecision {
        return when (val current = phase) {
            Phase.Inactive, is Phase.Claimed -> PlaybackTimelineProgressDecision.None
            is Phase.ReanchorApplied -> {
                if (current.incident.run != run) PlaybackTimelineProgressDecision.None
                else observeAfterReanchor(current.incident, reading)
            }
            is Phase.NotResumed -> {
                if (current.incident.run != run) PlaybackTimelineProgressDecision.None
                else observeAfterReanchor(current.incident, reading)
            }
            is Phase.Observing -> {
                if (current.run != run) return PlaybackTimelineProgressDecision.None
                if (run.requestedRate <= 0.0f ||
                    !clockReadingIsValid(reading) ||
                    reading.ultimateSourceTime < run.applicationHostTime
                ) {
                    current.hostWatchdog = HostWatchdogState()
                    return PlaybackTimelineProgressDecision.None
                }
                val prev = current.hostWatchdog.previous
                if (prev != null && reading.mediaTime.compareTo(prev.mediaTime) != 0) {
                    current.hostWatchdog = HostWatchdogState(previous = reading)
                    return PlaybackTimelineProgressDecision.None
                }
                val timebaseIsStopped = reading.directRate == 0.0 || reading.effectiveRate == 0.0
                if (timebaseIsStopped) {
                    if (current.hostWatchdog.cause != PlaybackTimelineHostWatchdogCause.STOPPED_TIMEBASE) {
                        current.hostWatchdog.firstQualifying = null
                        current.hostWatchdog.consecutiveObservationCount = 0
                    }
                    current.hostWatchdog.previous = reading
                    current.hostWatchdog.cause = PlaybackTimelineHostWatchdogCause.STOPPED_TIMEBASE
                    if (current.hostWatchdog.firstQualifying == null) {
                        current.hostWatchdog.firstQualifying = reading
                    }
                    current.hostWatchdog.consecutiveObservationCount += 1
                } else {
                    if (reading.directRate <= 0.0 ||
                        reading.effectiveRate <= 0.0 ||
                        prev == null ||
                        reading.mediaTime.compareTo(prev.mediaTime) != 0 ||
                        reading.ultimateSourceTime <= prev.ultimateSourceTime
                    ) {
                        current.hostWatchdog = HostWatchdogState(previous = reading)
                        return PlaybackTimelineProgressDecision.None
                    }
                    if (current.hostWatchdog.cause != PlaybackTimelineHostWatchdogCause.FROZEN_MEDIA_CLOCK) {
                        current.hostWatchdog.firstQualifying = prev
                        current.hostWatchdog.consecutiveObservationCount = 0
                    }
                    current.hostWatchdog.previous = reading
                    current.hostWatchdog.cause = PlaybackTimelineHostWatchdogCause.FROZEN_MEDIA_CLOCK
                    if (current.hostWatchdog.firstQualifying == null) {
                        current.hostWatchdog.firstQualifying = prev
                    }
                    current.hostWatchdog.consecutiveObservationCount += 1
                }
                val cause = current.hostWatchdog.cause
                val first = current.hostWatchdog.firstQualifying
                if (current.hostWatchdog.consecutiveObservationCount != 3 || cause == null || first == null) {
                    return PlaybackTimelineProgressDecision.None
                }
                claim(
                    run = run,
                    frozenMediaTime = reading.mediaTime,
                    evidence = PlaybackTimelineProgressIncidentEvidence.HostWatchdog(
                        PlaybackTimelineHostWatchdogEvidence(
                            cause = cause,
                            first = first,
                            detected = reading,
                            consecutiveObservationCount = current.hostWatchdog.consecutiveObservationCount
                        )
                    )
                )
            }
        }
    }

    fun observeBlockedLane(
        lane: PlaybackDeliveryLane,
        blockedPresentationTime: MediaTime,
        reading: PlaybackTimelineClockReading,
        requiredLanes: Set<PlaybackDeliveryLane>
    ): PlaybackTimelineProgressDecision {
        return when (val current = phase) {
            Phase.Inactive, is Phase.Claimed -> PlaybackTimelineProgressDecision.None
            is Phase.ReanchorApplied -> observeAfterReanchor(current.incident, reading)
            is Phase.NotResumed -> observeAfterReanchor(current.incident, reading)
            is Phase.Observing -> {
                val run = current.run
                if (run.requestedRate <= 0.0f || reading.ultimateSourceTime < run.applicationHostTime) {
                    current.previousByLane[lane] = reading
                    current.frozenByLane.clear()
                    return PlaybackTimelineProgressDecision.None
                }
                val previous = current.previousByLane[lane]
                current.previousByLane[lane] = reading
                if (previous == null) {
                    return PlaybackTimelineProgressDecision.None
                }
                if (!clockProvesFrozen(previous, reading)) {
                    current.frozenByLane.clear()
                    return PlaybackTimelineProgressDecision.None
                }
                if (current.frozenByLane.values.any { it.detected.mediaTime.compareTo(reading.mediaTime) != 0 }) {
                    current.frozenByLane.clear()
                }
                current.frozenByLane[lane] = PlaybackTimelineFrozenLane(
                    lane = lane,
                    blockedPresentationTime = blockedPresentationTime,
                    previous = previous,
                    detected = reading
                )
                if (requiredLanes.isEmpty() || !current.frozenByLane.keys.containsAll(requiredLanes)) {
                    return PlaybackTimelineProgressDecision.None
                }
                claim(
                    run = run,
                    frozenMediaTime = reading.mediaTime,
                    evidence = PlaybackTimelineProgressIncidentEvidence.BlockedLanes(HashMap(current.frozenByLane))
                )
            }
        }
    }

    fun observeProgress(reading: PlaybackTimelineClockReading): PlaybackTimelineProgressDecision {
        return when (val current = phase) {
            is Phase.ReanchorApplied -> observeAfterReanchor(current.incident, reading)
            is Phase.NotResumed -> observeAfterReanchor(current.incident, reading)
            is Phase.Observing -> {
                phase = Phase.Observing(
                    run = current.run,
                    previousByLane = HashMap(),
                    frozenByLane = HashMap(),
                    hostWatchdog = HostWatchdogState()
                )
                PlaybackTimelineProgressDecision.None
            }
            Phase.Inactive, is Phase.Claimed -> PlaybackTimelineProgressDecision.None
        }
    }

    fun cancelClaim(incident: PlaybackTimelineProgressIncident) {
        val current = phase as? Phase.Claimed ?: return
        if (current.incident.incidentID != incident.incidentID) return
        phase = Phase.Observing(
            run = current.incident.run,
            previousByLane = HashMap(),
            frozenByLane = HashMap(),
            hostWatchdog = HostWatchdogState()
        )
    }

    fun didApplyReanchor(
        incident: PlaybackTimelineProgressIncident,
        hostTime: MediaTime
    ): PlaybackTimelineProgressIncident? {
        val current = phase as? Phase.Claimed ?: return null
        if (current.incident.incidentID != incident.incidentID) return null
        val applied = current.incident.copy(reanchorHostTime = hostTime)
        phase = Phase.ReanchorApplied(applied)
        return applied
    }

    private fun observeAfterReanchor(
        incident: PlaybackTimelineProgressIncident,
        reading: PlaybackTimelineClockReading
    ): PlaybackTimelineProgressDecision {
        if (reading.mediaTime > incident.frozenMediaTime) {
            phase = Phase.Observing(
                run = incident.run,
                previousByLane = HashMap(),
                frozenByLane = HashMap(),
                hostWatchdog = HostWatchdogState()
            )
            return PlaybackTimelineProgressDecision.Resumed(incident, reading)
        }
        if (phase is Phase.ReanchorApplied) {
            val reanchorHost = incident.reanchorHostTime
            if (reanchorHost != null && reading.ultimateSourceTime > reanchorHost) {
                phase = Phase.NotResumed(incident)
                return PlaybackTimelineProgressDecision.NotResumed(incident, reading)
            }
        }
        return PlaybackTimelineProgressDecision.None
    }

    private fun claim(
        run: PlaybackTimelineProgressRun,
        frozenMediaTime: MediaTime,
        evidence: PlaybackTimelineProgressIncidentEvidence
    ): PlaybackTimelineProgressDecision {
        nextIncidentID += 1L
        val incident = PlaybackTimelineProgressIncident(
            incidentID = nextIncidentID,
            run = run,
            frozenMediaTime = frozenMediaTime,
            evidence = evidence,
            reanchorHostTime = null
        )
        phase = Phase.Claimed(incident)
        return PlaybackTimelineProgressDecision.Reanchor(incident)
    }

    private fun clockReadingIsValid(reading: PlaybackTimelineClockReading): Boolean {
        return reading.mediaTime.isNumeric &&
            reading.sourceTime.isNumeric &&
            reading.ultimateSourceTime.isNumeric &&
            reading.directRate.isFinite() &&
            reading.effectiveRate.isFinite()
    }

    private fun clockProvesFrozen(
        previous: PlaybackTimelineClockReading,
        current: PlaybackTimelineClockReading
    ): Boolean {
        if (!previous.mediaTime.isNumeric ||
            !current.mediaTime.isNumeric ||
            !previous.ultimateSourceTime.isNumeric ||
            !current.ultimateSourceTime.isNumeric
        ) {
            return false
        }
        if (current.mediaTime.compareTo(previous.mediaTime) != 0) return false
        if (current.ultimateSourceTime <= previous.ultimateSourceTime) return false
        val mediaTick = MediaTime(1L, max(current.mediaTime.timescale, 1))
        return (current.ultimateSourceTime - previous.ultimateSourceTime) >= mediaTick
    }
}

@Serializable
enum class PlaybackDeliveryContinuityPhase(val rawValue: String) {
    @SerialName("inactive")
    INACTIVE("inactive"),

    @SerialName("starved")
    STARVED("starved"),

    @SerialName("recovered")
    RECOVERED("recovered")
}

@Serializable
enum class PlaybackDeliveryContinuityDetectionSource(val rawValue: String) {
    @SerialName("blockedLanes")
    BLOCKED_LANES("blockedLanes"),

    @SerialName("hostWatchdog")
    HOST_WATCHDOG("hostWatchdog"),

    @SerialName("deliveryLag")
    DELIVERY_LAG("deliveryLag"),

    @SerialName("displayStall")
    DISPLAY_STALL("displayStall"),

    @SerialName("decoderStall")
    DECODER_STALL("decoderStall")
}

@Serializable
data class PlaybackDeliveryContinuityEvidence(
    val incidentID: Long,
    val detectionSource: PlaybackDeliveryContinuityDetectionSource,
    val watchdogCause: PlaybackTimelineHostWatchdogCause? = null,
    val requiredLanes: List<String>,
    val rateApplicationGeneration: Long,
    val videoStreamEpoch: Long,
    val audioStreamEpoch: Long,
    val requestedRate: Float,
    val frozenMediaTimeSeconds: Double,
    val exhaustedPresentationEndSeconds: Map<String, Double>,
    val recoveredMediaTimeSeconds: Double? = null,
    val recoveredPresentationEndSeconds: Map<String, Double>? = null
)

@Serializable
data class PlaybackDeliveryContinuityObservation(
    val phase: PlaybackDeliveryContinuityPhase,
    val evidence: PlaybackDeliveryContinuityEvidence? = null
)

data class PlaybackDeliveryContinuityMediaState(
    val requiredLanes: Set<PlaybackDeliveryLane>,
    val providerEndedLanes: Set<PlaybackDeliveryLane>,
    val presentationEndByLane: Map<PlaybackDeliveryLane, MediaTime>
) {
    fun starvationTrigger(
        mediaTime: MediaTime,
        mediaKindIsAudioOnly: Boolean,
        triggerSeconds: Double
    ): Pair<PlaybackDeliveryLane, MediaTime>? {
        if (!mediaTime.isNumeric) return null
        val activeLanes = requiredLanes - providerEndedLanes
        val lane = if (!mediaKindIsAudioOnly && PlaybackDeliveryLane.VIDEO in activeLanes) {
            PlaybackDeliveryLane.VIDEO
        } else {
            PlaybackDeliveryLane.AUDIO
        }
        if (lane !in activeLanes) return null
        val presentationEnd = presentationEndByLane[lane] ?: return null
        if (!presentationEnd.isNumeric) return null
        if (mediaTime.seconds - presentationEnd.seconds < triggerSeconds) return null
        return lane to presentationEnd
    }
}

class PlaybackDeliveryContinuity {
    private data class Starvation(
        val run: PlaybackTimelineProgressRun,
        val frozenMediaTime: MediaTime,
        val baselinePresentationEndByLane: Map<PlaybackDeliveryLane, MediaTime>,
        val evidence: PlaybackDeliveryContinuityEvidence
    )

    private sealed class Phase {
        data object Inactive : Phase()
        data class Monitoring(val run: PlaybackTimelineProgressRun) : Phase()
        data class Starved(val starvation: Starvation) : Phase()
    }

    private var phase: Phase = Phase.Inactive
    private var lagStarvation: PlaybackDeliveryContinuityEvidence? = null
    private var nextLagIncidentID: Long = 0L

    val isStarved: Boolean
        get() = lagStarvation != null || phase is Phase.Starved

    val currentRun: PlaybackTimelineProgressRun?
        get() = when (val current = phase) {
            Phase.Inactive -> null
            is Phase.Monitoring -> current.run
            is Phase.Starved -> current.starvation.run
        }

    fun activate(run: PlaybackTimelineProgressRun) {
        phase = Phase.Monitoring(run)
    }

    fun invalidate(): PlaybackDeliveryContinuityObservation? {
        val wasStarved = isStarved
        phase = Phase.Inactive
        lagStarvation = null
        return if (wasStarved) {
            PlaybackDeliveryContinuityObservation(phase = PlaybackDeliveryContinuityPhase.INACTIVE)
        } else {
            null
        }
    }

    fun observeDeliveryLag(
        frozenMediaTime: MediaTime,
        mediaState: PlaybackDeliveryContinuityMediaState,
        rateApplicationGeneration: Long,
        videoStreamEpoch: Long,
        audioStreamEpoch: Long,
        requestedRate: Float,
        detectionSource: PlaybackDeliveryContinuityDetectionSource =
            PlaybackDeliveryContinuityDetectionSource.DELIVERY_LAG
    ): PlaybackDeliveryContinuityObservation? {
        if (lagStarvation != null || !frozenMediaTime.isNumeric) return null
        val activeRequiredLanes = mediaState.requiredLanes - mediaState.providerEndedLanes
        val exhaustedEnds = LinkedHashMap<PlaybackDeliveryLane, MediaTime>()
        for (lane in activeRequiredLanes) {
            val end = mediaState.presentationEndByLane[lane] ?: continue
            if (!end.isNumeric) continue
            exhaustedEnds[lane] = end
        }
        nextLagIncidentID += 1L
        val evidence = PlaybackDeliveryContinuityEvidence(
            incidentID = nextLagIncidentID,
            detectionSource = detectionSource,
            watchdogCause = null,
            requiredLanes = activeRequiredLanes.map { it.rawValue }.sorted(),
            rateApplicationGeneration = rateApplicationGeneration,
            videoStreamEpoch = videoStreamEpoch,
            audioStreamEpoch = audioStreamEpoch,
            requestedRate = requestedRate,
            frozenMediaTimeSeconds = frozenMediaTime.seconds,
            exhaustedPresentationEndSeconds = secondsByLane(exhaustedEnds)
        )
        lagStarvation = evidence
        return PlaybackDeliveryContinuityObservation(
            phase = PlaybackDeliveryContinuityPhase.STARVED,
            evidence = evidence
        )
    }

    fun observeIncident(
        incident: PlaybackTimelineProgressIncident,
        mediaState: PlaybackDeliveryContinuityMediaState
    ): PlaybackDeliveryContinuityObservation? {
        val activeRequiredLanes = mediaState.requiredLanes - mediaState.providerEndedLanes
        val monitoring = phase as? Phase.Monitoring ?: return null
        if (monitoring.run != incident.run || activeRequiredLanes.isEmpty()) return null
        val exhaustedEnds = LinkedHashMap<PlaybackDeliveryLane, MediaTime>()
        for (lane in activeRequiredLanes) {
            val end = mediaState.presentationEndByLane[lane] ?: return null
            if (!end.isNumeric || end > incident.frozenMediaTime) return null
            exhaustedEnds[lane] = end
        }
        val detectionSource: PlaybackDeliveryContinuityDetectionSource
        val watchdogCause: PlaybackTimelineHostWatchdogCause?
        when (val ev = incident.evidence) {
            is PlaybackTimelineProgressIncidentEvidence.BlockedLanes -> {
                detectionSource = PlaybackDeliveryContinuityDetectionSource.BLOCKED_LANES
                watchdogCause = null
            }
            is PlaybackTimelineProgressIncidentEvidence.HostWatchdog -> {
                detectionSource = PlaybackDeliveryContinuityDetectionSource.HOST_WATCHDOG
                watchdogCause = ev.watchdog.cause
            }
        }
        val run = monitoring.run
        val evidence = PlaybackDeliveryContinuityEvidence(
            incidentID = incident.incidentID,
            detectionSource = detectionSource,
            watchdogCause = watchdogCause,
            requiredLanes = activeRequiredLanes.map { it.rawValue }.sorted(),
            rateApplicationGeneration = run.generation,
            videoStreamEpoch = run.videoStreamEpoch,
            audioStreamEpoch = run.audioStreamEpoch,
            requestedRate = run.requestedRate,
            frozenMediaTimeSeconds = incident.frozenMediaTime.seconds,
            exhaustedPresentationEndSeconds = secondsByLane(exhaustedEnds)
        )
        phase = Phase.Starved(
            Starvation(
                run = run,
                frozenMediaTime = incident.frozenMediaTime,
                baselinePresentationEndByLane = exhaustedEnds,
                evidence = evidence
            )
        )
        return PlaybackDeliveryContinuityObservation(
            phase = PlaybackDeliveryContinuityPhase.STARVED,
            evidence = evidence
        )
    }

    fun observeProgress(
        run: PlaybackTimelineProgressRun,
        reading: PlaybackTimelineClockReading,
        mediaState: PlaybackDeliveryContinuityMediaState
    ): PlaybackDeliveryContinuityObservation? {
        val activeRequiredLanes = mediaState.requiredLanes - mediaState.providerEndedLanes
        val starved = (phase as? Phase.Starved)?.starvation ?: return null
        if (starved.run != run ||
            !reading.mediaTime.isNumeric ||
            reading.mediaTime <= starved.frozenMediaTime ||
            activeRequiredLanes != starved.baselinePresentationEndByLane.keys
        ) {
            return null
        }
        val recoveredEnds = LinkedHashMap<PlaybackDeliveryLane, MediaTime>()
        for (lane in activeRequiredLanes) {
            val baseline = starved.baselinePresentationEndByLane[lane] ?: return null
            val current = mediaState.presentationEndByLane[lane] ?: return null
            if (!current.isNumeric || current <= baseline || current <= reading.mediaTime) {
                return null
            }
            recoveredEnds[lane] = current
        }
        val updatedEvidence = starved.evidence.copy(
            recoveredMediaTimeSeconds = reading.mediaTime.seconds,
            recoveredPresentationEndSeconds = secondsByLane(recoveredEnds)
        )
        phase = Phase.Monitoring(run)
        return PlaybackDeliveryContinuityObservation(
            phase = PlaybackDeliveryContinuityPhase.RECOVERED,
            evidence = updatedEvidence
        )
    }

    private fun secondsByLane(values: Map<PlaybackDeliveryLane, MediaTime>): Map<String, Double> {
        return values.entries.associate { (lane, time) -> lane.rawValue to time.seconds }
    }
}

@Serializable
data class PlaybackSourceReadObservation(
    val totalBytesRead: Long,
    val bytesPerSecond: Long,
    val pendingReadSeconds: Double = 0.0
)

class PlaybackSourceReadRateSampler(startedAt: Double) {
    private var sampleStartedAt: Double = startedAt
    private var sampledBytesRead: Long = 0L
    private var publishedBytesPerSecond: Long = 0L

    fun observe(totalBytesRead: Long, atUptime: Double): Long {
        val elapsed = atUptime - sampleStartedAt
        if (elapsed < REFRESH_INTERVAL) {
            if (elapsed < 0.0) {
                sampleStartedAt = atUptime
                sampledBytesRead = totalBytesRead
                publishedBytesPerSecond = 0L
            }
            return publishedBytesPerSecond
        }
        val byteDelta = if (totalBytesRead >= sampledBytesRead) {
            totalBytesRead - sampledBytesRead
        } else {
            0L
        }
        sampleStartedAt = atUptime
        sampledBytesRead = totalBytesRead
        publishedBytesPerSecond = (byteDelta.toDouble() / elapsed).toLong()
        return publishedBytesPerSecond
    }

    companion object {
        const val REFRESH_INTERVAL: Double = 1.0
    }
}

@Serializable
data class RendererGraphPlaybackObservation(
    val graphRevision: Long,
    val acceptedInputCount: Long,
    val actualTimebaseRate: Float,
    val displayedFrameObservationCount: Long
)

@Serializable
enum class RendererGraphPlaybackContinuity(val rawValue: String) {
    @SerialName("ready")
    READY("ready"),

    @SerialName("wrongGraphRevision")
    WRONG_GRAPH_REVISION("wrongGraphRevision"),

    @SerialName("awaitingAcceptedSample")
    AWAITING_ACCEPTED_SAMPLE("awaitingAcceptedSample"),

    @SerialName("awaitingActualTimebaseRate")
    AWAITING_ACTUAL_TIMEBASE_RATE("awaitingActualTimebaseRate"),

    @SerialName("awaitingDisplayedFrameAdvance")
    AWAITING_DISPLAYED_FRAME_ADVANCE("awaitingDisplayedFrameAdvance"),

    @SerialName("supersededByPause")
    SUPERSEDED_BY_PAUSE("supersededByPause");

    val explicitPlayMayContinue: Boolean
        get() = when (this) {
            READY, AWAITING_DISPLAYED_FRAME_ADVANCE, SUPERSEDED_BY_PAUSE -> true
            WRONG_GRAPH_REVISION, AWAITING_ACCEPTED_SAMPLE, AWAITING_ACTUAL_TIMEBASE_RATE -> false
        }

    companion object {
        fun evaluate(
            baseline: RendererGraphPlaybackObservation,
            current: RendererGraphPlaybackObservation,
            requiredGraphRevision: Long,
            requiredDisplayedFrameAdvances: Long = 2L
        ): RendererGraphPlaybackContinuity {
            if (baseline.graphRevision != requiredGraphRevision ||
                current.graphRevision != requiredGraphRevision
            ) {
                return WRONG_GRAPH_REVISION
            }
            if (current.acceptedInputCount <= baseline.acceptedInputCount) {
                return AWAITING_ACCEPTED_SAMPLE
            }
            if (current.actualTimebaseRate <= 0.0f) {
                return AWAITING_ACTUAL_TIMEBASE_RATE
            }
            if (current.displayedFrameObservationCount < baseline.displayedFrameObservationCount + requiredDisplayedFrameAdvances) {
                return AWAITING_DISPLAYED_FRAME_ADVANCE
            }
            return READY
        }
    }
}

@Serializable
enum class PlaybackSwitchSampleTrigger(val rawValue: String) {
    @SerialName("periodic")
    PERIODIC("periodic"),

    @SerialName("graphChanged")
    GRAPH_CHANGED("graphChanged"),

    @SerialName("lifecycleChanged")
    LIFECYCLE_CHANGED("lifecycleChanged"),

    @SerialName("firstInputAccepted")
    FIRST_INPUT_ACCEPTED("firstInputAccepted"),

    @SerialName("inputAccepted")
    INPUT_ACCEPTED("inputAccepted")
}

@Serializable
data class PlaybackSwitchRendererSample(
    val monotonicNanoseconds: Long,
    val trigger: PlaybackSwitchSampleTrigger,
    val technicalSessionID: String,
    val rendererIdentity: Long,
    val departingRendererIdentity: Long? = null,
    val graphRevision: Long,
    val lifecycle: PlaybackLifecycle,
    val acceptedInputCount: Long,
    val displayedFrameObservationCount: Long,
    val requestedRate: Float,
    val actualTimebaseRate: Float,
    val effectiveTimebaseRate: Float,
    val streamEpoch: Long,
    val flushCount: Long
)

fun interface PlaybackSwitchRendererSampleSink {
    fun recordPlaybackSwitchRendererSample(sample: PlaybackSwitchRendererSample)
}

data class PlaybackActivationObservationPhase(
    val phase: String,
    val delayMilliseconds: Int
)

data class PlaybackActivationReapplyVerificationConfiguration(
    val isEnabled: Boolean,
    val pollIntervalMilliseconds: Int = 10,
    val timeoutMilliseconds: Int = 2_000
) {
    companion object {
        const val ENVIRONMENT_KEY: String = "ENCHRON_VERIFY_SUFFICIENT_RATE_REAPPLY"
        val DISABLED: PlaybackActivationReapplyVerificationConfiguration =
            PlaybackActivationReapplyVerificationConfiguration(false, 10, 2_000)

        fun fromEnvironment(environment: Map<String, String>): PlaybackActivationReapplyVerificationConfiguration {
            return PlaybackActivationReapplyVerificationConfiguration(
                isEnabled = environment[ENVIRONMENT_KEY] == "1"
            )
        }
    }
}

data class PlaybackActivationReapplyVerificationFacts(
    val videoHasSufficientMedia: Boolean,
    val audioHasSufficientMedia: Boolean,
    val directRate: Double,
    val effectiveRate: Double
)

class PlaybackActivationObservationEngine(
    private val debugStore: PlaybackDiagnosticsStore,
    private val mediaSessionID: String,
    private val videoStreamEpochProvider: () -> Long,
    private val audioStreamEpochProvider: () -> Long,
    private val hasAudioProvider: () -> Boolean,
    private val isClosedProvider: () -> Boolean,
    private val isResettingProvider: () -> Boolean,
    private val isClosingProvider: () -> Boolean,
    private val lifecycleProvider: () -> PlaybackLifecycle,
    private val timelineStartRateProvider: () -> Float,
    private val reapplyConfiguration: PlaybackActivationReapplyVerificationConfiguration =
        PlaybackActivationReapplyVerificationConfiguration.DISABLED,
    private val uptimeNanoseconds: () -> Long = { System.nanoTime() },
    private val readFacts: () -> PlaybackActivationReapplyVerificationFacts = {
        PlaybackActivationReapplyVerificationFacts(true, true, 0.0, 0.0)
    },
    private val enqueueOnDeliveryQueue: (() -> Unit) -> Unit = { it() },
    private val reapplyRate: (Float, MediaTime) -> Unit = { _, _ -> }
) {
    private data class LaneCoverage(
        var epoch: Long = 0L,
        var count: Long = 0L,
        var firstPresentationTime: MediaTime? = null,
        var firstDecodeTime: MediaTime? = null,
        var minimumPresentationTime: MediaTime? = null,
        var maximumPresentationTime: MediaTime? = null,
        var minimumDecodeTime: MediaTime? = null,
        var maximumDecodeTime: MediaTime? = null,
        var maximumPresentationEnd: MediaTime? = null
    ) {
        fun record(epoch: Long, pts: MediaTime, dts: MediaTime?, end: MediaTime) {
            if (this.epoch != epoch) {
                this.epoch = epoch
                this.count = 0L
                this.firstPresentationTime = null
                this.firstDecodeTime = null
                this.minimumPresentationTime = null
                this.maximumPresentationTime = null
                this.minimumDecodeTime = null
                this.maximumDecodeTime = null
                this.maximumPresentationEnd = null
            }
            count += 1L
            if (pts.isNumeric) {
                if (firstPresentationTime == null) firstPresentationTime = pts
                if (minimumPresentationTime == null || pts < minimumPresentationTime!!) minimumPresentationTime = pts
                if (maximumPresentationTime == null || pts > maximumPresentationTime!!) maximumPresentationTime = pts
            }
            if (dts != null && dts.isNumeric) {
                if (firstDecodeTime == null) firstDecodeTime = dts
                if (minimumDecodeTime == null || dts < minimumDecodeTime!!) minimumDecodeTime = dts
                if (maximumDecodeTime == null || dts > maximumDecodeTime!!) maximumDecodeTime = dts
            }
            if (end.isNumeric) {
                if (maximumPresentationEnd == null || end > maximumPresentationEnd!!) maximumPresentationEnd = end
            }
        }
    }

    private data class ActivationContext(
        val sequence: Long,
        val videoStreamEpoch: Long,
        val audioStreamEpoch: Long,
        val requestedRate: Float,
        val anchorTime: MediaTime,
        val startUptimeNanoseconds: Long
    )

    private data class ReapplyVerificationContext(
        val activationSequence: Long,
        val videoStreamEpoch: Long,
        val audioStreamEpoch: Long,
        val requestedRate: Float,
        val anchorTime: MediaTime,
        val startUptimeNanoseconds: Long,
        var attemptCount: Int = 0,
        var isQueued: Boolean = false,
        var isClaimed: Boolean = false
    )

    private val lock = Any()
    private var context: ActivationContext? = null
    private var sequence: Long = 0L
    private var isStopped: Boolean = false
    private var videoCoverage = LaneCoverage()
    private var audioCoverage = LaneCoverage()
    private var reapplyVerificationContext: ReapplyVerificationContext? = null
    private var lastReapplyStartedSequence: Long? = null
    private var notificationRegistered: Boolean = false

    fun start() {
        synchronized(lock) {
            if (!isStopped) {
                notificationRegistered = true
            }
        }
    }

    fun stop() {
        invalidateReapplyVerification(PlaybackActivationReapplyVerificationOutcome.INVALIDATED_BY_STOP)
        synchronized(lock) {
            isStopped = true
            context = null
            notificationRegistered = false
        }
    }

    fun beginActivation(requestedRate: Float, anchorTime: MediaTime): Long? {
        invalidateReapplyVerification(PlaybackActivationReapplyVerificationOutcome.INVALIDATED_BY_NEW_ACTIVATION)
        val newContext = synchronized(lock) {
            if (isStopped) return null
            sequence += 1L
            val created = ActivationContext(
                sequence = sequence,
                videoStreamEpoch = videoStreamEpochProvider(),
                audioStreamEpoch = audioStreamEpochProvider(),
                requestedRate = requestedRate,
                anchorTime = anchorTime,
                startUptimeNanoseconds = uptimeNanoseconds()
            )
            context = created
            created
        }
        val phase = IMMEDIATE_PHASES[0]
        recordObservation(newContext, phase.phase, phase.delayMilliseconds)
        return newContext.sequence
    }

    fun rateApplicationReturned(sequence: Long) {
        val active = currentContext(sequence) ?: return
        val phase = IMMEDIATE_PHASES[1]
        recordObservation(active, phase.phase, phase.delayMilliseconds)
        beginReapplyVerification(active)
    }

    fun invalidateReapplyVerification(outcome: PlaybackActivationReapplyVerificationOutcome) {
        if (!reapplyConfiguration.isEnabled) return
        val existing = synchronized(lock) {
            val ctx = reapplyVerificationContext
            reapplyVerificationContext = null
            ctx
        } ?: return
        recordReapplyVerification(existing, readFacts(), outcome)
    }

    fun fireReapplyVerificationTimer() {
        val seq = synchronized(lock) { reapplyVerificationContext?.activationSequence } ?: return
        reapplyVerificationTimerFired(seq)
    }

    fun recordAcceptedVideo(epoch: Long, pts: MediaTime, dts: MediaTime, end: MediaTime) {
        synchronized(lock) { videoCoverage.record(epoch, pts, dts, end) }
    }

    fun earliestAcceptedVideoPresentationTime(epoch: Long): MediaTime? {
        return synchronized(lock) {
            if (videoCoverage.epoch == epoch) videoCoverage.minimumPresentationTime else null
        }
    }

    fun recordAcceptedAudio(epoch: Long, pts: MediaTime, end: MediaTime) {
        synchronized(lock) { audioCoverage.record(epoch, pts, null, end) }
    }

    fun recordNotification(phase: String) {
        val active = synchronized(lock) {
            if (isStopped || !notificationRegistered) null else context
        } ?: return
        val current = currentContext(active.sequence) ?: return
        val elapsedMs = ((uptimeNanoseconds() - current.startUptimeNanoseconds) / 1_000_000L).toInt().coerceAtLeast(0)
        recordObservation(current, phase, elapsedMs)
    }

    fun recordScheduledSample(sequence: Long, delayMilliseconds: Int) {
        val active = currentContext(sequence) ?: return
        recordObservation(active, "scheduledSample", delayMilliseconds)
    }

    fun recordStageMarkerIfCurrent(sequence: Long, phase: String, delayMilliseconds: Int): Boolean {
        if (isClosedProvider() || currentContext(sequence) == null) return false
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            node = PlaybackNode.RENDERER_INPUT_COORDINATION,
            kind = "playbackActivation.stageMarker",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf(
                "streamEpoch" to videoStreamEpochProvider().toString(),
                "audioStreamEpoch" to audioStreamEpochProvider().toString(),
                "activationSequence" to sequence.toString(),
                "phase" to phase,
                "delayMs" to delayMilliseconds.toString()
            )
        )
        return true
    }

    private fun beginReapplyVerification(ctx: ActivationContext) {
        if (!reapplyConfiguration.isEnabled || ctx.requestedRate <= 0.0f) return
        val verification = ReapplyVerificationContext(
            activationSequence = ctx.sequence,
            videoStreamEpoch = ctx.videoStreamEpoch,
            audioStreamEpoch = ctx.audioStreamEpoch,
            requestedRate = ctx.requestedRate,
            anchorTime = ctx.anchorTime,
            startUptimeNanoseconds = uptimeNanoseconds()
        )
        val installed = synchronized(lock) {
            if (isStopped || context?.sequence != ctx.sequence || lastReapplyStartedSequence == ctx.sequence) {
                false
            } else {
                lastReapplyStartedSequence = ctx.sequence
                reapplyVerificationContext = verification
                true
            }
        }
        if (!installed) return
        recordReapplyVerification(verification, readFacts(), PlaybackActivationReapplyVerificationOutcome.MONITORING)
    }

    private fun reapplyVerificationTimerFired(sequence: Long) {
        if (!reapplyConfiguration.isEnabled) return
        val ctx = synchronized(lock) {
            if (!isStopped && reapplyVerificationContext?.activationSequence == sequence) {
                reapplyVerificationContext
            } else {
                null
            }
        } ?: return
        if (ctx.videoStreamEpoch != videoStreamEpochProvider() ||
            ctx.audioStreamEpoch != audioStreamEpochProvider()
        ) {
            invalidateReapplyVerification(PlaybackActivationReapplyVerificationOutcome.INVALIDATED_BY_EPOCH_CHANGE)
            return
        }
        val elapsedNs = uptimeNanoseconds() - ctx.startUptimeNanoseconds
        if (elapsedNs / 1_000_000L >= reapplyConfiguration.timeoutMilliseconds.toLong()) {
            invalidateReapplyVerification(PlaybackActivationReapplyVerificationOutcome.TIMED_OUT)
            return
        }
        val facts = readFacts()
        val hasAudio = hasAudioProvider()
        val sufficient = facts.videoHasSufficientMedia && (!hasAudio || facts.audioHasSufficientMedia)
        if (!sufficient) {
            recordReapplyVerification(
                ctx,
                facts,
                PlaybackActivationReapplyVerificationOutcome.WAITING_FOR_SUFFICIENT_MEDIA
            )
            return
        }
        if (facts.directRate != 0.0 || facts.effectiveRate != 0.0) {
            finishQueuedVerificationIfCurrent(
                ctx,
                facts,
                PlaybackActivationReapplyVerificationOutcome.RATE_ALREADY_ACTIVE
            )
            return
        }
        val queuedContext = synchronized(lock) {
            val current = reapplyVerificationContext ?: return@synchronized null
            if (current.activationSequence != sequence || current.isQueued || current.isClaimed) {
                return@synchronized null
            }
            val updated = current.copy(isQueued = true)
            reapplyVerificationContext = updated
            updated
        } ?: return
        recordReapplyVerification(queuedContext, facts, PlaybackActivationReapplyVerificationOutcome.QUEUED)
        enqueueOnDeliveryQueue {
            reapplyOnDeliveryQueueIfStillValid(queuedContext)
        }
    }

    private fun reapplyOnDeliveryQueueIfStillValid(ctx: ReapplyVerificationContext) {
        if (!reapplyConfiguration.isEnabled) return
        if (ctx.videoStreamEpoch != videoStreamEpochProvider() ||
            ctx.audioStreamEpoch != audioStreamEpochProvider()
        ) {
            finishQueuedVerificationIfCurrent(
                ctx,
                null,
                PlaybackActivationReapplyVerificationOutcome.INVALIDATED_BY_EPOCH_CHANGE
            )
            return
        }
        if (isClosedProvider() ||
            isResettingProvider() ||
            isClosingProvider() ||
            lifecycleProvider() != PlaybackLifecycle.PLAYING ||
            timelineStartRateProvider() != ctx.requestedRate
        ) {
            finishQueuedVerificationIfCurrent(
                ctx,
                null,
                PlaybackActivationReapplyVerificationOutcome.STALE_BEFORE_REAPPLY
            )
            return
        }
        val facts = readFacts()
        val hasAudio = hasAudioProvider()
        val sufficient = facts.videoHasSufficientMedia && (!hasAudio || facts.audioHasSufficientMedia)
        if (!sufficient || facts.directRate != 0.0 || facts.effectiveRate != 0.0) {
            val outcome = if (facts.directRate == 0.0 && facts.effectiveRate == 0.0) {
                PlaybackActivationReapplyVerificationOutcome.STALE_BEFORE_REAPPLY
            } else {
                PlaybackActivationReapplyVerificationOutcome.RATE_ALREADY_ACTIVE
            }
            finishQueuedVerificationIfCurrent(ctx, facts, outcome)
            return
        }
        val claimed = synchronized(lock) {
            val current = reapplyVerificationContext ?: return@synchronized null
            if (current.activationSequence != ctx.activationSequence ||
                current.videoStreamEpoch != ctx.videoStreamEpoch ||
                current.audioStreamEpoch != ctx.audioStreamEpoch ||
                current.requestedRate != ctx.requestedRate ||
                current.anchorTime != ctx.anchorTime ||
                !current.isQueued ||
                current.isClaimed
            ) {
                return@synchronized null
            }
            val updated = current.copy(isClaimed = true, attemptCount = current.attemptCount + 1)
            reapplyVerificationContext = null
            updated
        } ?: return
        reapplyRate(claimed.requestedRate, claimed.anchorTime)
        recordReapplyVerification(claimed, facts, PlaybackActivationReapplyVerificationOutcome.REAPPLIED)
    }

    private fun finishQueuedVerificationIfCurrent(
        ctx: ReapplyVerificationContext,
        facts: PlaybackActivationReapplyVerificationFacts?,
        outcome: PlaybackActivationReapplyVerificationOutcome
    ) {
        val finished = synchronized(lock) {
            val current = reapplyVerificationContext ?: return@synchronized null
            if (current.activationSequence != ctx.activationSequence) return@synchronized null
            reapplyVerificationContext = null
            current
        } ?: return
        recordReapplyVerification(finished, facts ?: readFacts(), outcome)
    }

    private fun recordReapplyVerification(
        ctx: ReapplyVerificationContext,
        facts: PlaybackActivationReapplyVerificationFacts,
        outcome: PlaybackActivationReapplyVerificationOutcome
    ) {
        val hasAudio = hasAudioProvider()
        debugStore.recordActivationReapplyVerification(
            PlaybackActivationReapplyVerificationRecord(
                activationSequence = ctx.activationSequence,
                videoStreamEpoch = ctx.videoStreamEpoch,
                audioStreamEpoch = ctx.audioStreamEpoch,
                requestedRate = ctx.requestedRate,
                anchorValue = ctx.anchorTime.value,
                anchorTimescale = ctx.anchorTime.timescale,
                anchorFlags = ctx.anchorTime.flags,
                anchorEpoch = ctx.anchorTime.epoch,
                audioRequired = hasAudio,
                videoHasSufficientMedia = facts.videoHasSufficientMedia,
                audioHasSufficientMedia = !hasAudio || facts.audioHasSufficientMedia,
                directRate = facts.directRate,
                effectiveRate = facts.effectiveRate,
                attemptCount = ctx.attemptCount,
                outcome = outcome
            )
        )
    }

    private fun currentContext(sequence: Long): ActivationContext? {
        return synchronized(lock) {
            val ctx = context ?: return@synchronized null
            if (isStopped ||
                ctx.sequence != sequence ||
                ctx.videoStreamEpoch != videoStreamEpochProvider() ||
                ctx.audioStreamEpoch != audioStreamEpochProvider()
            ) {
                null
            } else {
                ctx
            }
        }
    }

    private fun recordObservation(ctx: ActivationContext, phase: String, delayMilliseconds: Int) {
        if (isClosedProvider() || currentContext(ctx.sequence) == null) return
        val vEpoch = videoStreamEpochProvider()
        val aEpoch = audioStreamEpochProvider()
        val (video, audio) = synchronized(lock) {
            val v = if (videoCoverage.epoch == vEpoch) videoCoverage.copy() else LaneCoverage(epoch = vEpoch)
            val a = if (audioCoverage.epoch == aEpoch) audioCoverage.copy() else LaneCoverage(epoch = aEpoch)
            v to a
        }
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            node = PlaybackNode.RENDERER_INPUT_COORDINATION,
            kind = "playbackActivation.observation",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf(
                "streamEpoch" to vEpoch.toString(),
                "audioStreamEpoch" to aEpoch.toString(),
                "activationSequence" to ctx.sequence.toString(),
                "phase" to phase,
                "delayMs" to delayMilliseconds.toString(),
                "requestedRate" to ctx.requestedRate.toString(),
                "anchorTimeSeconds" to formatSeconds(ctx.anchorTime),
                "delaysRateChangeUntilHasSufficientMediaData" to "false",
                "videoAcceptedEpoch" to video.epoch.toString(),
                "videoAcceptedFirstPTSSeconds" to formatSeconds(video.firstPresentationTime),
                "videoAcceptedFirstDTSSeconds" to formatSeconds(video.firstDecodeTime),
                "videoAcceptedMinPTSSeconds" to formatSeconds(video.minimumPresentationTime),
                "videoAcceptedMaxPTSSeconds" to formatSeconds(video.maximumPresentationTime),
                "videoAcceptedMinDTSSeconds" to formatSeconds(video.minimumDecodeTime),
                "videoAcceptedMaxDTSSeconds" to formatSeconds(video.maximumDecodeTime),
                "videoAcceptedMaxEndSeconds" to formatSeconds(video.maximumPresentationEnd),
                "videoAcceptedCount" to video.count.toString(),
                "audioAcceptedEpoch" to audio.epoch.toString(),
                "audioAcceptedMinPTSSeconds" to formatSeconds(audio.minimumPresentationTime),
                "audioAcceptedMaxEndSeconds" to formatSeconds(audio.maximumPresentationEnd),
                "audioAcceptedCount" to audio.count.toString()
            )
        )
    }

    private fun formatSeconds(time: MediaTime?): String {
        if (time == null || !time.isNumeric) return "invalid"
        return time.seconds.toString()
    }

    companion object {
        val DELAYED_TASK_MARKER_PHASES: List<String> = listOf(
            "delayedTask.enter",
            "delayedTask.sleepReturned",
            "delayedTask.beforeStateRead"
        )
        val IMMEDIATE_PHASES: List<PlaybackActivationObservationPhase> = listOf(
            PlaybackActivationObservationPhase("call.before", 0),
            PlaybackActivationObservationPhase("call.returned", 0)
        )
        val DELAYED_PHASES: List<PlaybackActivationObservationPhase> =
            listOf(10, 50, 100, 500, 2_000).map { PlaybackActivationObservationPhase("scheduledSample", it) }
        val SAMPLING_PHASES: List<PlaybackActivationObservationPhase> = IMMEDIATE_PHASES + DELAYED_PHASES
    }
}
