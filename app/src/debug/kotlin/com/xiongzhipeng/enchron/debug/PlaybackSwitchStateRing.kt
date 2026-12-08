package com.xiongzhipeng.enchron.debug

import com.xiongzhipeng.enchron.playback.PlaybackPresentation

data class PlaybackSwitchTraceContext(
    val logicalSessionId: String,
    val settledPresentation: PlaybackPresentation,
    val targetPresentation: PlaybackPresentation? = null
)

data class PlaybackSwitchByteStreamCounters(
    val scope: Long,
    val acceptedConnectionCount: Long,
    val requestCount: Long
)

enum class PlaybackSwitchKind {
    PRESENTATION,
    FORMAT
}

enum class PlaybackSwitchStateRecordEvent {
    RENDERER_SAMPLE,
    PRESENTATION_CHANGED,
    FORMAT_CHANGED
}

enum class PlaybackSwitchSampleTrigger {
    PERIODIC,
    EVENT
}

enum class PlaybackSwitchLifecycle {
    IDLE,
    PREPARING,
    PLAYING,
    PAUSED,
    ENDED,
    FAILED
}

data class PlaybackSwitchRendererSample(
    val monotonicNanoseconds: Long,
    val trigger: PlaybackSwitchSampleTrigger = PlaybackSwitchSampleTrigger.PERIODIC,
    val technicalSessionId: String,
    val rendererIdentity: Long,
    val departingRendererIdentity: Long? = null,
    val graphRevision: Long,
    val lifecycle: PlaybackSwitchLifecycle = PlaybackSwitchLifecycle.PLAYING,
    val acceptedInputCount: Long = 0L,
    val displayedFrameObservationCount: Long = 0L,
    val requestedRate: Float = 1f,
    val actualTimebaseRate: Float = 1f,
    val effectiveTimebaseRate: Float = 1f,
    val streamEpoch: Long = 1L,
    val flushCount: Long = 0L
)

data class PlaybackSwitchStateRecord(
    val sequence: Long,
    val monotonicNanoseconds: Long,
    val event: PlaybackSwitchStateRecordEvent,
    val sampleTrigger: PlaybackSwitchSampleTrigger,
    val switchId: Long?,
    val switchKind: PlaybackSwitchKind?,
    val logicalSessionId: String,
    val settledPresentation: PlaybackPresentation,
    val targetPresentation: PlaybackPresentation?,
    val technicalSessionId: String,
    val rendererIdentity: Long,
    val departingRendererIdentity: Long?,
    val graphRevision: Long,
    val lifecycle: PlaybackSwitchLifecycle,
    val acceptedInputCount: Long,
    val displayedFrameObservationCount: Long,
    val requestedRate: Float,
    val actualTimebaseRate: Float,
    val effectiveTimebaseRate: Float,
    val streamEpoch: Long,
    val flushCount: Long,
    val byteStreamCounters: PlaybackSwitchByteStreamCounters?
)

data class PlaybackSwitchStateSnapshot(
    val capacity: Int,
    val generation: Long,
    val isArmed: Boolean,
    val overwrittenRecordCount: Long,
    val records: List<PlaybackSwitchStateRecord>
)

class PlaybackSwitchStateRing(
    private val capacity: Int
) {
    private val lock = Any()
    private var storage: Array<PlaybackSwitchStateRecord?>
    private var writeIndex = 0
    private var count = 0
    private var generation = 0L
    private var armed = false
    private var overwrittenRecordCount = 0L
    private var nextSequence = 0L
    private var nextSwitchId = 0L
    private var context: PlaybackSwitchTraceContext? = null
    private var byteStreamCounters: PlaybackSwitchByteStreamCounters? = null
    private var lastRendererSample: PlaybackSwitchRendererSample? = null
    private var activeSwitchId: Long? = null
    private var activeSwitchKind: PlaybackSwitchKind? = null

    init {
        require(capacity > 0)
        storage = arrayOfNulls(capacity)
    }

    fun arm(
        context: PlaybackSwitchTraceContext,
        byteStreamCounters: PlaybackSwitchByteStreamCounters? = null
    ): Long = synchronized(lock) {
        generation += 1L
        armed = true
        storage = arrayOfNulls(capacity)
        writeIndex = 0
        count = 0
        overwrittenRecordCount = 0L
        nextSequence = 0L
        nextSwitchId = 0L
        this.context = context
        this.byteStreamCounters = byteStreamCounters
        lastRendererSample = null
        activeSwitchId = null
        activeSwitchKind = null
        generation
    }

    fun disarm(generation: Long): Boolean = synchronized(lock) {
        if (!armed || this.generation != generation) return@synchronized false
        armed = false
        true
    }

    fun record(
        sample: PlaybackSwitchRendererSample,
        byteStreamCounters: PlaybackSwitchByteStreamCounters? = null
    ) = synchronized(lock) {
        val ctx = context
        if (!armed || ctx == null) return@synchronized
        if (byteStreamCounters != null) {
            this.byteStreamCounters = byteStreamCounters
        }
        lastRendererSample = sample
        append(
            makeRecord(
                event = PlaybackSwitchStateRecordEvent.RENDERER_SAMPLE,
                sample = sample,
                context = ctx
            )
        )
    }

    fun updateByteStreamCounters(counters: PlaybackSwitchByteStreamCounters) = synchronized(lock) {
        if (!armed) return@synchronized
        byteStreamCounters = counters
    }

    fun settlePresentation(presentation: PlaybackPresentation) = synchronized(lock) {
        val ctx = context
        if (!armed || ctx == null) return@synchronized
        context = ctx.copy(settledPresentation = presentation, targetPresentation = null)
        activeSwitchId = null
        activeSwitchKind = null
    }

    fun beginSwitch(
        kind: PlaybackSwitchKind,
        targetPresentation: PlaybackPresentation?,
        atMonotonicNanoseconds: Long
    ): Long? = synchronized(lock) {
        val ctx = context
        val last = lastRendererSample
        if (!armed || ctx == null || last == null) return@synchronized null
        nextSwitchId += 1L
        activeSwitchId = nextSwitchId
        activeSwitchKind = kind
        val nextCtx = ctx.copy(targetPresentation = targetPresentation)
        context = nextCtx
        val markerSample = last.copy(monotonicNanoseconds = atMonotonicNanoseconds)
        append(
            makeRecord(
                event = if (kind == PlaybackSwitchKind.PRESENTATION) {
                    PlaybackSwitchStateRecordEvent.PRESENTATION_CHANGED
                } else {
                    PlaybackSwitchStateRecordEvent.FORMAT_CHANGED
                },
                sample = markerSample,
                context = nextCtx
            )
        )
        nextSwitchId
    }

    fun snapshot(): PlaybackSwitchStateSnapshot = synchronized(lock) {
        val start = if (count == capacity) writeIndex else 0
        val out = ArrayList<PlaybackSwitchStateRecord>(count)
        for (offset in 0 until count) {
            storage[(start + offset) % capacity]?.let { out.add(it) }
        }
        PlaybackSwitchStateSnapshot(
            capacity = capacity,
            generation = generation,
            isArmed = armed,
            overwrittenRecordCount = overwrittenRecordCount,
            records = out
        )
    }

    private fun makeRecord(
        event: PlaybackSwitchStateRecordEvent,
        sample: PlaybackSwitchRendererSample,
        context: PlaybackSwitchTraceContext
    ): PlaybackSwitchStateRecord {
        val rec = PlaybackSwitchStateRecord(
            sequence = nextSequence,
            monotonicNanoseconds = sample.monotonicNanoseconds,
            event = event,
            sampleTrigger = sample.trigger,
            switchId = activeSwitchId,
            switchKind = activeSwitchKind,
            logicalSessionId = context.logicalSessionId,
            settledPresentation = context.settledPresentation,
            targetPresentation = context.targetPresentation,
            technicalSessionId = sample.technicalSessionId,
            rendererIdentity = sample.rendererIdentity,
            departingRendererIdentity = sample.departingRendererIdentity,
            graphRevision = sample.graphRevision,
            lifecycle = sample.lifecycle,
            acceptedInputCount = sample.acceptedInputCount,
            displayedFrameObservationCount = sample.displayedFrameObservationCount,
            requestedRate = sample.requestedRate,
            actualTimebaseRate = sample.actualTimebaseRate,
            effectiveTimebaseRate = sample.effectiveTimebaseRate,
            streamEpoch = sample.streamEpoch,
            flushCount = sample.flushCount,
            byteStreamCounters = byteStreamCounters
        )
        nextSequence += 1L
        return rec
    }

    private fun append(record: PlaybackSwitchStateRecord) {
        storage[writeIndex] = record
        writeIndex = (writeIndex + 1) % capacity
        if (count < capacity) {
            count += 1
        } else {
            overwrittenRecordCount += 1L
        }
    }
}

data class PlaybackSwitchDerivedMetrics(
    val switchId: Long,
    val switchDurationNanoseconds: Long?,
    val longestDisplayProgressStallNanoseconds: Long?,
    val timebaseRateReachedZero: Boolean,
    val timebaseRateZeroDurationNanoseconds: Long,
    val graphChangeCount: Int,
    val byteStreamAcceptedConnectionDelta: Long?,
    val byteStreamRequestDelta: Long?,
    val isLeftCensored: Boolean,
    val isRightCensored: Boolean
)

data class PlaybackSwitchStateAnalysis(
    val switches: List<PlaybackSwitchDerivedMetrics>
) {
    private data class GraphKey(
        val technicalSessionId: String,
        val rendererIdentity: Long,
        val graphRevision: Long
    )

    companion object {
        fun derive(snapshot: PlaybackSwitchStateSnapshot): PlaybackSwitchStateAnalysis {
            val markers = snapshot.records.indices.filter {
                snapshot.records[it].event != PlaybackSwitchStateRecordEvent.RENDERER_SAMPLE
            }
            return PlaybackSwitchStateAnalysis(
                switches = markers.mapNotNull { deriveSwitch(snapshot, it) }
            )
        }

        private fun deriveSwitch(
            snapshot: PlaybackSwitchStateSnapshot,
            markerIndex: Int
        ): PlaybackSwitchDerivedMetrics? {
            val marker = snapshot.records[markerIndex]
            val switchId = marker.switchId ?: return null
            val records = snapshot.records.subList(markerIndex, snapshot.records.size)
            val baselineGraph = graphKey(marker)
            val endIndex = (1 until records.size).firstOrNull { idx ->
                graphKey(records[idx]) != baselineGraph && records[idx].displayedFrameObservationCount > 0L
            }
            val analyzedRecords = if (endIndex != null) records.subList(0, endIndex + 1) else records

            val seenGraphs = linkedSetOf(baselineGraph)
            val lastDisplayedByGraph = hashMapOf(baselineGraph to marker.displayedFrameObservationCount)
            var lastDisplayProgressAt = marker.monotonicNanoseconds
            var longestStall = 0L
            var zeroDuration = 0L

            for (index in 1 until analyzedRecords.size) {
                val previous = analyzedRecords[index - 1]
                val current = analyzedRecords[index]
                if (previous.lifecycle == PlaybackSwitchLifecycle.PLAYING &&
                    previous.requestedRate > 0f &&
                    previous.actualTimebaseRate == 0f
                ) {
                    zeroDuration += current.monotonicNanoseconds - previous.monotonicNanoseconds
                }
                val currentGraph = graphKey(current)
                seenGraphs.add(currentGraph)
                val priorDisplayCount = lastDisplayedByGraph[currentGraph]
                val displayAdvanced = if (priorDisplayCount != null) {
                    current.displayedFrameObservationCount > priorDisplayCount
                } else {
                    current.displayedFrameObservationCount > 0L
                }
                if (displayAdvanced) {
                    longestStall = maxOf(longestStall, current.monotonicNanoseconds - lastDisplayProgressAt)
                    lastDisplayProgressAt = current.monotonicNanoseconds
                }
                lastDisplayedByGraph[currentGraph] = current.displayedFrameObservationCount
            }
            analyzedRecords.lastOrNull()?.let { last ->
                longestStall = maxOf(longestStall, last.monotonicNanoseconds - lastDisplayProgressAt)
            }

            val firstCounters = analyzedRecords.firstOrNull()?.byteStreamCounters
            val lastCounters = analyzedRecords.lastOrNull()?.byteStreamCounters
            val (connDelta, reqDelta) = if (
                firstCounters != null &&
                lastCounters != null &&
                firstCounters.scope == lastCounters.scope &&
                lastCounters.acceptedConnectionCount >= firstCounters.acceptedConnectionCount &&
                lastCounters.requestCount >= firstCounters.requestCount
            ) {
                (lastCounters.acceptedConnectionCount - firstCounters.acceptedConnectionCount) to
                    (lastCounters.requestCount - firstCounters.requestCount)
            } else {
                null to null
            }

            val endRecord = endIndex?.let { records[it] }
            return PlaybackSwitchDerivedMetrics(
                switchId = switchId,
                switchDurationNanoseconds = endRecord?.let { it.monotonicNanoseconds - marker.monotonicNanoseconds },
                longestDisplayProgressStallNanoseconds = if (analyzedRecords.isEmpty()) null else longestStall,
                timebaseRateReachedZero = zeroDuration > 0L,
                timebaseRateZeroDurationNanoseconds = zeroDuration,
                graphChangeCount = maxOf(0, seenGraphs.size - 1),
                byteStreamAcceptedConnectionDelta = connDelta,
                byteStreamRequestDelta = reqDelta,
                isLeftCensored = snapshot.overwrittenRecordCount > 0L,
                isRightCensored = endRecord == null
            )
        }

        private fun graphKey(record: PlaybackSwitchStateRecord): GraphKey {
            return GraphKey(
                technicalSessionId = record.technicalSessionId,
                rendererIdentity = record.rendererIdentity,
                graphRevision = record.graphRevision
            )
        }
    }
}
