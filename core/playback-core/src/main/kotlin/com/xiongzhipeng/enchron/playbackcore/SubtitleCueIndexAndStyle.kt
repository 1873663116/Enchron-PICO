package com.xiongzhipeng.enchron.playbackcore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.math.max

object SubtitleCueIndex {
    fun buildPrefixMaxEnds(sortedCues: List<PlaybackSubtitleCue>): DoubleArray {
        if (sortedCues.isEmpty()) return DoubleArray(0)
        val result = DoubleArray(sortedCues.size)
        var runningMax = sortedCues[0].endSeconds
        for (i in sortedCues.indices) {
            val end = sortedCues[i].endSeconds
            if (end > runningMax) {
                runningMax = end
            }
            result[i] = runningMax
        }
        return result
    }

    fun activeCueRange(
        sortedCues: List<PlaybackSubtitleCue>,
        prefixMaxEnds: DoubleArray,
        timeSeconds: Double
    ): IntRange {
        if (sortedCues.isEmpty() || sortedCues.size != prefixMaxEnds.size || !timeSeconds.isFinite()) {
            return IntRange.EMPTY
        }
        var low = 0
        var high = sortedCues.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sortedCues[mid].startSeconds <= timeSeconds) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        val upperBound = low
        if (upperBound <= 0) return IntRange.EMPTY
        low = 0
        high = upperBound
        while (low < high) {
            val mid = (low + high) ushr 1
            if (prefixMaxEnds[mid] <= timeSeconds) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return if (low < upperBound) low until upperBound else IntRange.EMPTY
    }

    fun activeCues(
        sortedCues: List<PlaybackSubtitleCue>,
        prefixMaxEnds: DoubleArray,
        timeSeconds: Double
    ): List<PlaybackSubtitleCue> {
        val size = sortedCues.size
        if (size == 0 || size != prefixMaxEnds.size || !timeSeconds.isFinite()) return emptyList()
        var low = 0
        var high = size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (sortedCues[mid].startSeconds <= timeSeconds) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        val upperBound = low
        if (upperBound <= 0) return emptyList()
        low = 0
        high = upperBound
        while (low < high) {
            val mid = (low + high) ushr 1
            if (prefixMaxEnds[mid] <= timeSeconds) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        if (low >= upperBound) return emptyList()
        var first: PlaybackSubtitleCue? = null
        var result: ArrayList<PlaybackSubtitleCue>? = null
        for (index in low until upperBound) {
            val cue = sortedCues[index]
            if (timeSeconds >= cue.startSeconds && timeSeconds < cue.endSeconds) {
                if (first == null) {
                    first = cue
                } else {
                    if (result == null) {
                        result = ArrayList(upperBound - index + 1)
                        result.add(first)
                    }
                    result.add(cue)
                }
            }
        }
        return result ?: if (first != null) listOf(first) else emptyList()
    }

    fun activeText(
        sortedCues: List<PlaybackSubtitleCue>,
        prefixMaxEnds: DoubleArray,
        timeSeconds: Double
    ): String {
        val range = activeCueRange(sortedCues, prefixMaxEnds, timeSeconds)
        if (range.isEmpty()) return ""
        var first: String? = null
        var combined: MutableList<String>? = null
        for (index in range) {
            val cue = sortedCues[index]
            if (timeSeconds < cue.endSeconds && cue.text.isNotEmpty()) {
                if (first == null) {
                    first = cue.text
                } else {
                    if (combined == null) {
                        combined = mutableListOf(first, cue.text)
                    } else {
                        combined.add(cue.text)
                    }
                }
            }
        }
        return combined?.joinToString("\n") ?: first.orEmpty()
    }
}

enum class SubtitleEdgeShadow {
    NONE,
    RAISED,
    DEPRESSED,
    DROP_SHADOW
}

data class SubtitleShadowOffset(val width: Double, val height: Double)

data class SubtitleTextStyle(
    val relativeCharacterSize: Double = 1.0,
    val edgeShadow: SubtitleEdgeShadow = SubtitleEdgeShadow.NONE,
    val fillAlpha: Double = 1.0
) {
    fun emSize(canvasHeight: Int): Double = canvasHeight.toDouble() * EM_FRACTION * relativeCharacterSize

    fun lineAdvance(emSize: Double): Double = emSize * LINE_ADVANCE_EM_MULTIPLE

    fun outlineWidth(emSize: Double): Double = emSize * OUTLINE_EM_FRACTION

    fun shadowOffset(emSize: Double): SubtitleShadowOffset? {
        val distance = emSize * SHADOW_OFFSET_EM_FRACTION
        return when (edgeShadow) {
            SubtitleEdgeShadow.NONE -> null
            SubtitleEdgeShadow.RAISED -> SubtitleShadowOffset(-distance, distance)
            SubtitleEdgeShadow.DEPRESSED -> SubtitleShadowOffset(distance, -distance)
            SubtitleEdgeShadow.DROP_SHADOW -> SubtitleShadowOffset(0.0, -distance)
        }
    }

    fun shadowBlur(emSize: Double): Double {
        return if (edgeShadow == SubtitleEdgeShadow.NONE) 0.0 else emSize * SHADOW_BLUR_EM_FRACTION
    }

    fun shadowExtent(emSize: Double): Double {
        return if (edgeShadow == SubtitleEdgeShadow.NONE) {
            0.0
        } else {
            emSize * (SHADOW_OFFSET_EM_FRACTION + SHADOW_BLUR_EM_FRACTION)
        }
    }

    fun clampLines(text: String): List<String> {
        val raw = text.split('\n')
        return if (raw.size <= MAXIMUM_LINES) raw else raw.take(MAXIMUM_LINES)
    }

    companion object {
        const val EM_FRACTION: Double = 0.05
        const val LINE_ADVANCE_EM_MULTIPLE: Double = 1.2
        const val OUTLINE_EM_FRACTION: Double = 0.06
        const val MARGIN_FRACTION: Double = 0.05
        const val MAXIMUM_LINES: Int = 3
        const val SHADOW_OFFSET_EM_FRACTION: Double = 0.1
        const val SHADOW_BLUR_EM_FRACTION: Double = 0.16

        fun horizontalMargin(canvasWidth: Int): Double = canvasWidth.toDouble() * MARGIN_FRACTION

        fun bottomMargin(canvasHeight: Int): Double = canvasHeight.toDouble() * MARGIN_FRACTION
    }
}

interface SubtitleFrameRendererPort {
    val stateDescription: String
        get() = ""
    val holdsUndecodablePackets: Boolean
        get() = false

    fun frame(timeSeconds: Double, viewportWidth: Int, viewportHeight: Int): PlaybackSubtitleFrame?
    fun ingestPendingCues(track: PlaybackSubtitleTrack): List<PlaybackSubtitleCue> = emptyList()
}

data class PreparedSubtitleTrack(
    val track: PlaybackSubtitleTrack,
    val cues: List<PlaybackSubtitleCue>,
    val renderer: SubtitleFrameRendererPort?
)

data class PreparedExternalSubtitleSource(
    val source: PlaybackExternalSubtitleSource,
    val tracks: List<PreparedSubtitleTrack>
)

interface SubtitleProviderPort {
    suspend fun probeTracks(locator: String): List<PlaybackSubtitleTrack>
    suspend fun tracks(locator: String, description: PlaybackSourceDescription?): List<PlaybackSubtitleTrack> {
        return description?.subtitleTracks ?: probeTracks(locator)
    }
    suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double = 0.0): List<PlaybackSubtitleCue>
    suspend fun frameRenderer(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double = 0.0): SubtitleFrameRendererPort? = null
    suspend fun prepareExternalSource(source: PlaybackExternalSubtitleSource): PreparedExternalSubtitleSource {
        val probed = probeTracks(source.locator)
        if (probed.isEmpty()) {
            throw PlaybackControlError.ExternalSubtitleHasNoSupportedTracks(source.displayName)
        }
        val prepared = probed.map { track ->
            val external = track.externalTrack(source)
            PreparedSubtitleTrack(
                track = external,
                cues = cues(source.locator, external, 0.0),
                renderer = frameRenderer(source.locator, external, 0.0)
            )
        }
        return PreparedExternalSubtitleSource(source, prepared)
    }
    fun discardFrameRenderer(trackID: String) {}
    fun cancel() {}
}

class NoSubtitleProviderPort : SubtitleProviderPort {
    override suspend fun probeTracks(locator: String): List<PlaybackSubtitleTrack> = emptyList()
    override suspend fun cues(locator: String, track: PlaybackSubtitleTrack, startSeconds: Double): List<PlaybackSubtitleCue> = emptyList()
}

class SubtitleSessionCoordinator(
    private val debugStore: PlaybackDiagnosticsStore,
    private val mediaSessionID: String,
    private val subtitleProvider: SubtitleProviderPort,
    private val currentTimeSecondsProvider: () -> Double,
    private val externalPreparationDeadlineMs: Long = 10_000L
) {
    private data class ExternalPreparation(
        val id: String,
        val deferred: Deferred<PreparedExternalSubtitleSource>
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private var sourceLocator: String? = null
    private val availableTracksList = ArrayList<PlaybackSubtitleTrack>()
    private val sourceLocatorByTrackID = HashMap<String, String>()
    private val externalSourceIDByTrackID = HashMap<String, String>()
    private val preparedExternalTracks = HashMap<String, PreparedSubtitleTrack>()
    private val externalPreparations = HashMap<String, ExternalPreparation>()
    private val externalPreparationIDBySource = HashMap<String, String>()
    private var selectedTrackIDValue: String? = null
    private var pendingSelectionTrackID: String? = null
    private var sortedCues: List<PlaybackSubtitleCue> = emptyList()
    private var prefixMaxEnds: DoubleArray = DoubleArray(0)
    private var frameRenderer: SubtitleFrameRendererPort? = null
    private var activeFrameValue: PlaybackSubtitleFrame? = null
    private var outcomeValue: SubtitleTrackOutcome = SubtitleTrackOutcome.NOT_SELECTED
    private var streamEpoch: Long = 1L
    private var selectionGeneration: Long = 0L
    private var suppressesActiveCues: Boolean = false
    private var isClosed: Boolean = false
    private var lastPublishedCueIDs: List<String> = emptyList()

    var onSubtitleCuesChange: ((List<PlaybackSubtitleCue>) -> Unit)? = null
    var onSubtitleFrameChange: ((PlaybackSubtitleFrame?) -> Unit)? = null

    val availableTracks: List<PlaybackSubtitleTrack>
        get() = synchronized(lock) { ArrayList(availableTracksList) }

    val selectedTrackID: String?
        get() = synchronized(lock) { selectedTrackIDValue }

    val activeFrame: PlaybackSubtitleFrame?
        get() = synchronized(lock) { activeFrameValue }

    fun activeCues(timeSeconds: Double = currentTimeSecondsProvider()): List<PlaybackSubtitleCue> {
        return synchronized(lock) { activeCuesLocked(timeSeconds) }
    }

    fun initializeTracks(locator: String, tracks: List<PlaybackSubtitleTrack>) {
        synchronized(lock) {
            sourceLocator = locator
            availableTracksList.clear()
            availableTracksList.addAll(tracks)
            for (track in tracks) {
                sourceLocatorByTrackID[track.id] = locator
            }
            outcomeValue = SubtitleTrackOutcome.NOT_SELECTED
        }
        recordState(currentTimeSecondsProvider())
    }

    suspend fun addExternalSource(source: PlaybackExternalSubtitleSource): List<PlaybackSubtitleTrack> {
        val preparation = synchronized(lock) {
            if (isClosed) throw PlaybackControlError.MediaSessionClosed
            externalPreparationIDBySource[source.id]?.let { prevId ->
                externalPreparations[prevId]?.deferred?.cancel()
            }
            val prepId = UUID.randomUUID().toString()
            val deferred = scope.async {
                val result = withTimeoutOrNull(externalPreparationDeadlineMs) {
                    subtitleProvider.prepareExternalSource(source)
                }
                result ?: throw SubtitleProviderError.PreparationTimedOut
            }
            val prep = ExternalPreparation(prepId, deferred)
            externalPreparations[prepId] = prep
            externalPreparationIDBySource[source.id] = prepId
            prep
        }
        val prepared = try {
            preparation.deferred.await()
        } catch (t: Throwable) {
            synchronized(lock) {
                externalPreparations.remove(preparation.id)
                if (externalPreparationIDBySource[source.id] == preparation.id) {
                    externalPreparationIDBySource.remove(source.id)
                }
            }
            throw t
        }
        val externalTracks = prepared.tracks.map { it.track }
        val clearedSelected = synchronized(lock) {
            externalPreparations.remove(preparation.id)
            if (isClosed) throw PlaybackControlError.MediaSessionClosed
            if (externalPreparationIDBySource[source.id] != preparation.id) {
                throw CancellationException("External subtitle preparation superseded")
            }
            externalPreparationIDBySource.remove(source.id)
            val replacedTrackIDs = externalSourceIDByTrackID.entries
                .filter { it.value == source.id }
                .map { it.key }
                .toSet()
            val selectedWasReplaced = selectedTrackIDValue != null && selectedTrackIDValue in replacedTrackIDs
            val pendingWasReplaced = pendingSelectionTrackID != null && pendingSelectionTrackID in replacedTrackIDs
            availableTracksList.removeAll { it.id in replacedTrackIDs }
            for (tid in replacedTrackIDs) {
                sourceLocatorByTrackID.remove(tid)
                externalSourceIDByTrackID.remove(tid)
                preparedExternalTracks.remove(tid)
            }
            availableTracksList.addAll(externalTracks)
            for (ready in prepared.tracks) {
                sourceLocatorByTrackID[ready.track.id] = source.locator
                externalSourceIDByTrackID[ready.track.id] = source.id
                preparedExternalTracks[ready.track.id] = ready
            }
            if (selectedWasReplaced || pendingWasReplaced) {
                selectionGeneration += 1L
                streamEpoch += 1L
                selectedTrackIDValue = null
                pendingSelectionTrackID = null
                sortedCues = emptyList()
                prefixMaxEnds = DoubleArray(0)
                frameRenderer = null
                activeFrameValue = null
                suppressesActiveCues = false
            }
            selectedWasReplaced
        }
        val now = currentTimeSecondsProvider()
        recordState(now)
        if (clearedSelected) {
            publishSubtitleCues(now)
        }
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            kind = "subtitle.externalSource.added",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("sourceID" to source.id, "trackCount" to externalTracks.size.toString())
        )
        return externalTracks
    }

    fun removeExternalSource(sourceID: String) {
        val (removedCount, clearedSelected) = synchronized(lock) {
            if (isClosed) throw PlaybackControlError.MediaSessionClosed
            externalPreparationIDBySource.remove(sourceID)?.let { prepId ->
                externalPreparations[prepId]?.deferred?.cancel()
            }
            val removedTrackIDs = externalSourceIDByTrackID.entries
                .filter { it.value == sourceID }
                .map { it.key }
                .toSet()
            if (removedTrackIDs.isEmpty()) return@synchronized (0 to false)
            val selectedWasRemoved = selectedTrackIDValue != null && selectedTrackIDValue in removedTrackIDs
            val pendingWasRemoved = pendingSelectionTrackID != null && pendingSelectionTrackID in removedTrackIDs
            availableTracksList.removeAll { it.id in removedTrackIDs }
            for (tid in removedTrackIDs) {
                sourceLocatorByTrackID.remove(tid)
                externalSourceIDByTrackID.remove(tid)
                preparedExternalTracks.remove(tid)
            }
            if (selectedWasRemoved || pendingWasRemoved) {
                selectionGeneration += 1L
                streamEpoch += 1L
                selectedTrackIDValue = null
                pendingSelectionTrackID = null
                sortedCues = emptyList()
                prefixMaxEnds = DoubleArray(0)
                frameRenderer = null
                activeFrameValue = null
                suppressesActiveCues = false
            }
            removedTrackIDs.size to selectedWasRemoved
        }
        if (removedCount <= 0) return
        val now = currentTimeSecondsProvider()
        recordState(now)
        if (clearedSelected) {
            publishSubtitleCues(now)
        }
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            kind = "subtitle.externalSource.removed",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("sourceID" to sourceID, "trackCount" to removedCount.toString())
        )
    }

    suspend fun selectTrack(trackID: String?) {
        val baseLocator = synchronized(lock) { sourceLocator }
            ?: throw PlaybackControlError.NoActiveMediaSession
        if (trackID == null) {
            val (gen, epoch) = synchronized(lock) {
                if (isClosed) throw PlaybackControlError.MediaSessionClosed
                selectionGeneration += 1L
                streamEpoch += 1L
                selectedTrackIDValue = null
                pendingSelectionTrackID = null
                sortedCues = emptyList()
                prefixMaxEnds = DoubleArray(0)
                frameRenderer = null
                activeFrameValue = null
                suppressesActiveCues = false
                outcomeValue = SubtitleTrackOutcome.NOT_SELECTED
                selectionGeneration to streamEpoch
            }
            val now = currentTimeSecondsProvider()
            recordState(now)
            publishSubtitleCues(now)
            debugStore.emit(
                mediaSessionID = mediaSessionID,
                kind = "subtitle.selection.off",
                outcome = NodeOutcome.SUCCEEDED,
                details = mapOf("generation" to gen.toString(), "subtitleEpoch" to epoch.toString())
            )
            return
        }
        val selection = synchronized(lock) {
            if (isClosed) throw PlaybackControlError.MediaSessionClosed
            val track = availableTracksList.firstOrNull { it.id == trackID }
                ?: throw PlaybackControlError.InvalidSubtitleTrack(trackID)
            selectionGeneration += 1L
            streamEpoch += 1L
            selectedTrackIDValue = null
            pendingSelectionTrackID = trackID
            sortedCues = emptyList()
            prefixMaxEnds = DoubleArray(0)
            frameRenderer = null
            activeFrameValue = null
            suppressesActiveCues = true
            outcomeValue = SubtitleTrackOutcome.NOT_SELECTED
            SelectionTicket(
                track = track,
                locator = sourceLocatorByTrackID[track.id] ?: baseLocator,
                generation = selectionGeneration,
                epoch = streamEpoch,
                prepared = preparedExternalTracks[track.id]
            )
        }
        val startNow = currentTimeSecondsProvider()
        recordState(startNow)
        publishSubtitleCues(startNow)
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            kind = "subtitle.selection.started",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf(
                "trackID" to selection.track.id,
                "generation" to selection.generation.toString(),
                "subtitleEpoch" to selection.epoch.toString()
            )
        )
        try {
            val loadedCues: List<PlaybackSubtitleCue>
            val loadedRenderer: SubtitleFrameRendererPort?
            if (selection.prepared != null) {
                loadedCues = selection.prepared.cues
                loadedRenderer = selection.prepared.renderer
            } else {
                val startSec = currentTimeSecondsProvider()
                loadedCues = subtitleProvider.cues(selection.locator, selection.track, startSec)
                loadedRenderer = subtitleProvider.frameRenderer(selection.locator, selection.track, startSec)
            }
            val sorted = loadedCues.sortedBy { it.startSeconds }
            val prefix = SubtitleCueIndex.buildPrefixMaxEnds(sorted)
            val committed = synchronized(lock) {
                if (isClosed ||
                    selectionGeneration != selection.generation ||
                    streamEpoch != selection.epoch
                ) {
                    false
                } else {
                    selectedTrackIDValue = selection.track.id
                    pendingSelectionTrackID = null
                    sortedCues = sorted
                    prefixMaxEnds = prefix
                    frameRenderer = loadedRenderer
                    activeFrameValue = null
                    suppressesActiveCues = false
                    outcomeValue = if (sorted.isEmpty() && loadedRenderer == null) {
                        SubtitleTrackOutcome.UNSUPPORTED
                    } else {
                        SubtitleTrackOutcome.SELECTED
                    }
                    true
                }
            }
            if (!committed) throw CancellationException("Subtitle selection superseded")
            val commitNow = currentTimeSecondsProvider()
            recordState(commitNow)
            publishSubtitleCues(commitNow)
            debugStore.emit(
                mediaSessionID = mediaSessionID,
                kind = "subtitle.selection.completed",
                outcome = NodeOutcome.SUCCEEDED,
                details = mapOf(
                    "trackID" to selection.track.id,
                    "cueCount" to sorted.size.toString(),
                    "generation" to selection.generation.toString(),
                    "subtitleEpoch" to selection.epoch.toString()
                )
            )
        } catch (t: Throwable) {
            synchronized(lock) {
                if (selectionGeneration == selection.generation) {
                    selectedTrackIDValue = null
                    pendingSelectionTrackID = null
                    sortedCues = emptyList()
                    prefixMaxEnds = DoubleArray(0)
                    frameRenderer = null
                    activeFrameValue = null
                    suppressesActiveCues = false
                    outcomeValue = SubtitleTrackOutcome.NOT_SELECTED
                }
            }
            val failNow = currentTimeSecondsProvider()
            recordState(failNow)
            publishSubtitleCues(failNow)
            throw t
        }
    }

    fun beginTimelineDiscontinuity(): Long {
        val (gen, epoch, discardedTrackId) = synchronized(lock) {
            selectionGeneration += 1L
            streamEpoch += 1L
            pendingSelectionTrackID = null
            val prevTrackId = if (frameRenderer != null) selectedTrackIDValue else null
            frameRenderer = null
            suppressesActiveCues = true
            Triple(selectionGeneration, streamEpoch, prevTrackId)
        }
        if (discardedTrackId != null) {
            subtitleProvider.discardFrameRenderer(discardedTrackId)
        }
        val now = currentTimeSecondsProvider()
        recordState(now)
        publishSubtitleCues(now)
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            kind = "subtitle.cues.clearedForSeek",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf("generation" to gen.toString(), "subtitleEpoch" to epoch.toString())
        )
        return epoch
    }

    suspend fun completeTimelineDiscontinuity(epoch: Long, targetSeconds: Double) {
        val pending = synchronized(lock) {
            if (isClosed || streamEpoch != epoch) return
            val trackId = selectedTrackIDValue
            if (trackId == null) {
                suppressesActiveCues = false
                return@synchronized null
            }
            sortedCues = emptyList()
            prefixMaxEnds = DoubleArray(0)
            activeFrameValue = null
            val track = availableTracksList.firstOrNull { it.id == trackId } ?: return@synchronized null
            val locator = sourceLocatorByTrackID[trackId] ?: sourceLocator ?: return@synchronized null
            Triple(track, locator, selectionGeneration)
        }
        if (pending != null) {
            val (track, locator, gen) = pending
            subtitleProvider.discardFrameRenderer(track.id)
            val renderer = runCatching { subtitleProvider.frameRenderer(locator, track, targetSeconds) }.getOrNull()
            val cues = runCatching { subtitleProvider.cues(locator, track, targetSeconds) }.getOrDefault(emptyList())
            val sorted = cues.sortedBy { it.startSeconds }
            val prefix = SubtitleCueIndex.buildPrefixMaxEnds(sorted)
            val installed = synchronized(lock) {
                if (isClosed || selectionGeneration != gen || selectedTrackIDValue != track.id) {
                    false
                } else {
                    frameRenderer = renderer
                    sortedCues = sorted
                    prefixMaxEnds = prefix
                    activeFrameValue = null
                    suppressesActiveCues = false
                    selectionGeneration += 1L
                    true
                }
            }
            if (installed) {
                publishSubtitleCues(currentTimeSecondsProvider())
            }
        }
        recordState(currentTimeSecondsProvider())
    }

    fun ingestPendingCues() {
        val snapshot = synchronized(lock) {
            if (isClosed) return
            val trackId = selectedTrackIDValue ?: return
            val renderer = frameRenderer ?: return
            val track = availableTracksList.firstOrNull { it.id == trackId } ?: return
            Triple(renderer, track, selectionGeneration)
        }
        val (renderer, track, generation) = snapshot
        val arrived = try {
            renderer.ingestPendingCues(track)
        } catch (t: Throwable) {
            discardFailedExternalTrack(generation)
            debugStore.emit(
                mediaSessionID = mediaSessionID,
                kind = "subtitle.cues.ingestFailed",
                outcome = NodeOutcome.FAILED,
                details = mapOf("trackID" to track.id, "error" to (t.message ?: "unknown"))
            )
            return
        }
        if (arrived.isEmpty()) return
        val total = synchronized(lock) {
            if (selectionGeneration != generation || selectedTrackIDValue != track.id) return
            val seen = HashSet<String>(sortedCues.size + arrived.size)
            val deduped = ArrayList<PlaybackSubtitleCue>(sortedCues.size + arrived.size)
            for (existing in sortedCues) {
                val key = "${existing.id}|${existing.startSeconds}|${existing.endSeconds}|${existing.text}"
                if (seen.add(key)) deduped.add(existing)
            }
            for (cue in arrived) {
                val key = "${cue.id}|${cue.startSeconds}|${cue.endSeconds}|${cue.text}"
                if (seen.add(key)) deduped.add(cue)
            }
            val merged = deduped.sortedBy { it.startSeconds }
            sortedCues = merged
            prefixMaxEnds = SubtitleCueIndex.buildPrefixMaxEnds(merged)
            merged.size
        }
        debugStore.emit(
            mediaSessionID = mediaSessionID,
            kind = "subtitle.cues.ingested",
            outcome = NodeOutcome.SUCCEEDED,
            details = mapOf(
                "trackID" to track.id,
                "arrived" to arrived.size.toString(),
                "total" to total.toString()
            )
        )
    }

    fun publishSubtitleCues(timeSeconds: Double) {
        ingestPendingCues()
        val published = synchronized(lock) {
            val active = activeCuesLocked(timeSeconds)
            val ids = active.map { it.id }
            if (ids == lastPublishedCueIDs) null
            else {
                lastPublishedCueIDs = ids
                active to selectionGeneration
            }
        }
        if (published != null) {
            onSubtitleCuesChange?.invoke(published.first)
            if (published.first.isNotEmpty()) {
                noteOutcome(SubtitleTrackOutcome.PRODUCING, published.second)
            }
        }
        publishSubtitleFrame(timeSeconds)
    }

    fun publishSubtitleFrame(timeSeconds: Double) {
        val (renderer, generation) = synchronized(lock) {
            if (!timeSeconds.isFinite() || isClosed || suppressesActiveCues || selectedTrackIDValue == null) {
                null to selectionGeneration
            } else {
                frameRenderer to selectionGeneration
            }
        }
        val frame = try {
            renderer?.frame(timeSeconds, 1_920, 1_080)?.let { rendered ->
                rendered.copy(
                    changeIdentifier = (generation shl 32) or (rendered.changeIdentifier and 0xFFFF_FFFFL)
                )
            }
        } catch (t: Throwable) {
            discardFailedExternalTrack(generation)
            debugStore.emit(
                mediaSessionID = mediaSessionID,
                kind = "subtitle.frame.failed",
                outcome = NodeOutcome.FAILED,
                details = mapOf("error" to (t.message ?: "unknown"))
            )
            null
        }
        if (frame != null) {
            noteOutcome(SubtitleTrackOutcome.PRODUCING, generation)
        } else if (renderer != null && renderer.holdsUndecodablePackets) {
            noteOutcome(SubtitleTrackOutcome.PRODUCED_NOTHING, generation)
        }
        val shouldPublish = synchronized(lock) {
            if (selectionGeneration != generation) false
            else {
                val current = activeFrameValue
                val changed = current?.changeIdentifier != frame?.changeIdentifier || current?.kind != frame?.kind
                if (!changed) false
                else {
                    activeFrameValue = frame
                    true
                }
            }
        }
        if (shouldPublish) {
            onSubtitleFrameChange?.invoke(frame)
        }
    }

    suspend fun closeAndWait() {
        val inFlight = synchronized(lock) {
            val preps = ArrayList(externalPreparations.values)
            selectionGeneration += 1L
            streamEpoch += 1L
            availableTracksList.clear()
            sourceLocatorByTrackID.clear()
            externalSourceIDByTrackID.clear()
            preparedExternalTracks.clear()
            for (prep in preps) {
                prep.deferred.cancel()
            }
            externalPreparationIDBySource.clear()
            pendingSelectionTrackID = null
            selectedTrackIDValue = null
            sortedCues = emptyList()
            prefixMaxEnds = DoubleArray(0)
            frameRenderer = null
            activeFrameValue = null
            suppressesActiveCues = true
            isClosed = true
            preps
        }
        subtitleProvider.cancel()
        val now = currentTimeSecondsProvider()
        recordState(now)
        publishSubtitleCues(now)
        for (prep in inFlight) {
            runCatching { prep.deferred.await() }
        }
        scope.cancel()
    }

    fun recordState(timeSeconds: Double) {
        val record = synchronized(lock) {
            SubtitleStateRecord(
                availableTracks = ArrayList(availableTracksList),
                selectedTrackID = selectedTrackIDValue,
                activeCueIDs = activeCuesLocked(timeSeconds).map { it.id },
                streamEpoch = streamEpoch,
                selectionGeneration = selectionGeneration,
                suppressesActiveCues = suppressesActiveCues,
                outcome = outcomeValue
            )
        }
        debugStore.recordSubtitleState(record)
    }

    private fun discardFailedExternalTrack(generation: Long) {
        val discarded = synchronized(lock) {
            val tid = selectedTrackIDValue ?: return@synchronized false
            if (selectionGeneration != generation || !preparedExternalTracks.containsKey(tid)) {
                return@synchronized false
            }
            availableTracksList.removeAll { it.id == tid }
            preparedExternalTracks.remove(tid)
            sourceLocatorByTrackID.remove(tid)
            externalSourceIDByTrackID.remove(tid)
            selectionGeneration += 1L
            streamEpoch += 1L
            selectedTrackIDValue = null
            pendingSelectionTrackID = null
            sortedCues = emptyList()
            prefixMaxEnds = DoubleArray(0)
            frameRenderer = null
            activeFrameValue = null
            suppressesActiveCues = false
            outcomeValue = SubtitleTrackOutcome.UNSUPPORTED
            true
        }
        if (!discarded) return
        recordState(currentTimeSecondsProvider())
        onSubtitleCuesChange?.invoke(emptyList())
        onSubtitleFrameChange?.invoke(null)
    }

    private fun noteOutcome(outcome: SubtitleTrackOutcome, generation: Long) {
        val changed = synchronized(lock) {
            if (selectionGeneration != generation ||
                outcomeValue == outcome ||
                outcomeValue == SubtitleTrackOutcome.PRODUCING
            ) {
                false
            } else {
                outcomeValue = outcome
                true
            }
        }
        if (changed) {
            recordState(currentTimeSecondsProvider())
        }
    }

    private fun activeCuesLocked(timeSeconds: Double): List<PlaybackSubtitleCue> {
        if (!timeSeconds.isFinite() || isClosed || suppressesActiveCues || selectedTrackIDValue == null) {
            return emptyList()
        }
        return SubtitleCueIndex.activeCues(sortedCues, prefixMaxEnds, timeSeconds)
    }

    private data class SelectionTicket(
        val track: PlaybackSubtitleTrack,
        val locator: String,
        val generation: Long,
        val epoch: Long,
        val prepared: PreparedSubtitleTrack?
    )
}
