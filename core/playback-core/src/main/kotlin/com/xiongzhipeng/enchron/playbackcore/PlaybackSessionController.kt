package com.xiongzhipeng.enchron.playbackcore

import android.content.Context
import android.hardware.display.DisplayManager
import android.media.MediaCodec
import android.util.Log
import android.view.Display
import android.view.Surface
import com.pico.spatial.core.ecs.Entity
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.nativemedia.NativeAudioFrameMeta
import com.xiongzhipeng.enchron.nativemedia.NativeAudioOutputInfo
import com.xiongzhipeng.enchron.nativemedia.NativeBluRayPlaylistReader
import com.xiongzhipeng.enchron.nativemedia.NativeByteSourceCallback
import com.xiongzhipeng.enchron.nativemedia.NativeFfmpegSession
import com.xiongzhipeng.enchron.nativemedia.NativeMediaProbe
import com.xiongzhipeng.enchron.nativemedia.NativePacketStatus
import com.xiongzhipeng.enchron.nativemedia.NativeSubtitlePacketMeta
import com.xiongzhipeng.enchron.nativemedia.NativeVideoPacketMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal interface FfmpegDemuxBackend : AutoCloseable {
    fun probe(): NativeMediaProbe
    fun copyStreamExtradata(streamIndex: Int): ByteArray?
    fun selectVideoStream(streamIndex: Int): Boolean
    fun getVideoAnnexBCsd(): ByteArray?
    fun selectAudioStream(streamIndex: Int, maxChannels: Int = 8, minPtsUs: Long = -1L): Long
    fun audioOutputInfo(): NativeAudioOutputInfo
    fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long = -1L): Long
    fun releaseStream(streamIndex: Int, token: Long)
    fun seek(targetUs: Long, newEpoch: Long): Boolean
    fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta
    fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta
    fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta
    fun interrupt()
}

private class NativeFfmpegDemuxBackend(
    private val delegate: NativeFfmpegSession
) : FfmpegDemuxBackend {
    override fun probe(): NativeMediaProbe = delegate.probe()
    override fun copyStreamExtradata(streamIndex: Int): ByteArray? = delegate.copyStreamExtradata(streamIndex)
    override fun selectVideoStream(streamIndex: Int): Boolean = delegate.selectVideoStream(streamIndex)
    override fun getVideoAnnexBCsd(): ByteArray? = delegate.getVideoAnnexBCsd()
    override fun selectAudioStream(streamIndex: Int, maxChannels: Int, minPtsUs: Long): Long =
        delegate.selectAudioStream(streamIndex, maxChannels, minPtsUs)
    override fun audioOutputInfo(): NativeAudioOutputInfo = delegate.audioOutputInfo()
    override fun takeOverSubtitleStream(streamIndex: Int, minPtsUs: Long): Long =
        delegate.takeOverSubtitleStream(streamIndex, minPtsUs)
    override fun releaseStream(streamIndex: Int, token: Long) = delegate.releaseStream(streamIndex, token)
    override fun seek(targetUs: Long, newEpoch: Long): Boolean = delegate.seek(targetUs, newEpoch)
    override fun readVideoPacket(directBuffer: ByteBuffer): NativeVideoPacketMeta = delegate.readVideoPacket(directBuffer)
    override fun decodeAudioFrame(directBuffer: ByteBuffer): NativeAudioFrameMeta = delegate.decodeAudioFrame(directBuffer)
    override fun pollSubtitlePacket(directBuffer: ByteBuffer): NativeSubtitlePacketMeta = delegate.pollSubtitlePacket(directBuffer)
    override fun interrupt() = delegate.interrupt()
    override fun close() = delegate.close()
}

internal data class PausedSeekState(
    val epoch: Long,
    val targetUs: Long,
    val internalRefresh: Boolean = false,
    val forceDrain: Boolean = false
)

internal enum class PausedSeekEofAction {
    NONE,
    ENABLE_FORCE_DRAIN,
    COMPLETE_EOF
}

internal data class PausedSeekRenderSettlement(
    val settled: Boolean,
    val targetUs: Long = Long.MIN_VALUE,
    val internalRefresh: Boolean = false
)

internal class PausedSeekTracker {
    private val stateRef = AtomicReference<PausedSeekState?>(null)

    fun current(): PausedSeekState? = stateRef.get()

    fun isPending(): Boolean = stateRef.get() != null

    fun clear() {
        stateRef.set(null)
    }

    fun activate(epoch: Long, targetUs: Long, internalRefresh: Boolean) {
        stateRef.set(
            PausedSeekState(
                epoch = epoch,
                targetUs = targetUs,
                internalRefresh = internalRefresh,
                forceDrain = false
            )
        )
    }

    fun activateIfAbsent(epoch: Long, targetUs: Long) {
        if (stateRef.get() == null) {
            activate(epoch = epoch, targetUs = targetUs, internalRefresh = false)
        }
    }

    fun enableForceDrainForEpoch(expectedEpoch: Long): Boolean {
        val current = stateRef.get() ?: return false
        if (current.epoch != expectedEpoch || current.forceDrain) return false
        stateRef.set(current.copy(forceDrain = true))
        return true
    }

    fun targetUsForDrain(isPaused: Boolean, currentEpoch: Long): Long {
        if (!isPaused) return Long.MIN_VALUE
        val current = stateRef.get() ?: return Long.MIN_VALUE
        if (current.epoch != currentEpoch || current.forceDrain) return Long.MIN_VALUE
        return current.targetUs
    }

    fun settleRenderedFrame(
        renderedEpoch: Long,
        currentEpoch: Long,
        hasPendingSeek: Boolean,
        isPaused: Boolean
    ): PausedSeekRenderSettlement {
        if (hasPendingSeek || renderedEpoch != currentEpoch || !isPaused) {
            return PausedSeekRenderSettlement(settled = false)
        }
        val current = stateRef.get() ?: return PausedSeekRenderSettlement(settled = false)
        if (current.epoch != renderedEpoch) {
            return PausedSeekRenderSettlement(settled = false)
        }
        stateRef.set(null)
        return PausedSeekRenderSettlement(
            settled = true,
            targetUs = current.targetUs,
            internalRefresh = current.internalRefresh
        )
    }

    fun handleVideoEof(
        eofEpoch: Long,
        currentEpoch: Long,
        hasPendingSeek: Boolean,
        isPaused: Boolean
    ): Pair<PausedSeekEofAction, Long> {
        if (hasPendingSeek || eofEpoch != currentEpoch || !isPaused) {
            return PausedSeekEofAction.NONE to Long.MIN_VALUE
        }
        val current = stateRef.get() ?: return PausedSeekEofAction.NONE to Long.MIN_VALUE
        if (current.epoch != eofEpoch) {
            return PausedSeekEofAction.NONE to Long.MIN_VALUE
        }
        if (!current.forceDrain) {
            stateRef.set(current.copy(forceDrain = true))
            return PausedSeekEofAction.ENABLE_FORCE_DRAIN to current.targetUs
        }
        stateRef.set(null)
        return PausedSeekEofAction.COMPLETE_EOF to current.targetUs
    }
}

class PlaybackSessionController internal constructor(
    private val containerContext: Context?,
    private val ownershipMachine: SpatialSurfaceOwnershipMachine,
    private val videoDecoder: MediaCodecVideoDecoder
) : AutoCloseable {

    constructor(
        containerContext: Context?,
        ownershipMachine: SpatialSurfaceOwnershipMachine
    ) : this(containerContext, ownershipMachine, MediaCodecVideoDecoder(ownershipMachine))

    constructor(
        containerContext: Context? = null
    ) : this(containerContext, SpatialSurfaceOwnershipMachine())

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioOutput = AudioTrackClockOutput()
    private val subtitleScheduler = SubtitleTrackScheduler()

    private val _snapshot = MutableStateFlow(PlaybackPipelineSnapshot())
    val snapshot: StateFlow<PlaybackPipelineSnapshot> = _snapshot.asStateFlow()

    private val _subtitleFrame = MutableStateFlow<SubtitleOverlayFrame?>(null)
    val subtitleFrame: StateFlow<SubtitleOverlayFrame?> = _subtitleFrame.asStateFlow()

    fun liveSnapshot(): PlaybackPipelineSnapshot {
        val snap = _snapshot.value
        val decoded = videoDecoder.decodedFrameCount
        val dropped = videoDecoder.droppedFrameCount
        val displayedPts = videoDecoder.lastDisplayedPtsUs
        val queued = videoDecoder.currentQueuedCount()
        val outputCode = videoDecoder.lastOutputCode
        val readPackets = readVideoPacketsCount.get()
        val packetStatus = lastVideoPacketStatusRef.get()
        val liveCodec = videoDecoder.currentCodecName().ifBlank { snap.activeVideoCodec }
        val isRunning = snap.status == PlaybackPipelineStatus.RUNNING
        val liveAudioClock = if (isRunning) audioOutput.currentClockUs() else snap.audioClockUs
        val livePosition = if (isRunning && decoded > 0L) {
            liveAudioClock.coerceAtLeast(displayedPts)
        } else {
            snap.positionUs
        }
        val liveLagMs = if (isRunning && decoded > 0L) {
            ((liveAudioClock - displayedPts) / 1000L).coerceAtLeast(0L)
        } else {
            snap.deliveryLagMs
        }
        return snap.copy(
            positionUs = livePosition,
            audioClockUs = liveAudioClock,
            displayedPtsUs = if (decoded > 0L) displayedPts else snap.displayedPtsUs,
            decodedVideoFrames = decoded,
            droppedVideoFrames = dropped,
            deliveryLagMs = liveLagMs,
            activeVideoCodec = liveCodec,
            readVideoPackets = readPackets,
            queuedVideoPackets = queued,
            lastVideoPacketStatus = packetStatus.ifEmpty { snap.lastVideoPacketStatus },
            lastCodecOutputCode = outputCode
        )
    }

    private val epochCounter = AtomicLong(1L)
    private val settledSeekEpoch = AtomicLong(1L)
    private val seekStateLock = Any()
    private val seekExecLock = Any()
    private val pausedFlag = AtomicBoolean(true)
    private val stepFrameCredit = AtomicLong(0L)
    private val pendingSeek = AtomicReference<PendingSeekRequest?>(null)
    private val seekExecutionInFlight = AtomicBoolean(false)
    private val pausedSeekTracker = PausedSeekTracker()
    private val decodedCountAtLastSeek = AtomicLong(0L)
    private val videoEofReached = AtomicBoolean(false)
    private val audioEofReached = AtomicBoolean(false)
    private val videoEofDrainTicks = AtomicInteger(0)
    private val lastVideoFrameRenderedMs = AtomicLong(0L)
    private val starvedBaselineDecodedFrames = AtomicLong(0L)
    private val readVideoPacketsCount = AtomicLong(0L)
    private val queuedVideoPacketsCount = AtomicLong(0L)
    private val lastVideoPacketStatusRef = AtomicReference("")
    private val deliveryStartNanos = AtomicLong(0L)
    private val lastSnapshotPublishNanos = AtomicLong(0L)
    private val surfaceOpMutex = Mutex()
    private val surfaceIntentLock = Any()
    private val surfaceRequestSeq = AtomicLong(0L)
    private val sessionGeneration = AtomicLong(0L)

    private data class PendingSeekRequest(
        val targetUs: Long,
        val epoch: Long,
        val pauseAfterSeek: Boolean,
        val resumeAudioAfterSeek: Boolean,
        val internalRefresh: Boolean = false
    )

    @Volatile
    private var ffmpegSession: FfmpegDemuxBackend? = null

    @Volatile
    private var activeByteSource: MediaByteSource? = null

    @Volatile
    private var meteredByteSource: MeteredMediaByteSource? = null

    @Volatile
    private var currentProbe: NativeMediaProbe? = null

    private var desiredSurface: Surface? = null
    private var desiredSurfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var activeSurfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE

    @Volatile
    private var activeSpatialAudioEntity: Entity? = null

    @Volatile
    private var activeSpatialAudioContext: Context? = null

    @Volatile
    private var audioStreamToken: Long = 0L

    @Volatile
    private var subtitleStreamToken: Long = 0L

    @Volatile
    private var latestKeyframeBytes: ByteArray? = null

    @Volatile
    private var latestVideoAnnexBCsd: ByteArray? = null

    private var videoJob: Job? = null
    private var videoDrainJob: Job? = null
    private var audioJob: Job? = null
    private var subtitleJob: Job? = null
    private var watchdogJob: Job? = null
    private val firstFrameDeadlineMs = AtomicLong(0L)

    private companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 20_000L
        const val MAX_CACHED_KEYFRAME_BYTES = 4 * 1024 * 1024
        const val SNAPSHOT_PUBLISH_INTERVAL_NS = 100_000_000L
    }
    private val externalSubtitles = mutableListOf<ExternalSubtitleEntry>()

    private data class ExternalSubtitleEntry(
        val id: String,
        val streamIndex: Int,
        val name: String,
        val format: String,
        val language: String,
        val bytes: ByteArray
    )

    fun openPath(path: String, autoPlay: Boolean = true, startPositionUs: Long = 0L): Boolean {
        stop()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.PREPARING,
                endReason = null,
                isOpening = true,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0,
                lastError = null
            )
        }
        val session = NativeFfmpegSession.openPath(path) ?: return failOpen("Failed to open path: $path")
        return finishOpen(NativeFfmpegDemuxBackend(session), path, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openFd(fd: Int, declaredLength: Long, sourceId: String, autoPlay: Boolean = true, startPositionUs: Long = 0L): Boolean {
        stop()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.PREPARING,
                endReason = null,
                isOpening = true,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0,
                lastError = null
            )
        }
        val session = NativeFfmpegSession.openFd(fd, declaredLength) ?: return failOpen("Failed to open fd for $sourceId")
        return finishOpen(NativeFfmpegDemuxBackend(session), sourceId, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openByteSource(source: MediaByteSource, autoPlay: Boolean = true, startPositionUs: Long = 0L): Boolean {
        stop()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.PREPARING,
                endReason = null,
                isOpening = true,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0,
                lastError = null
            )
        }
        val metered = MeteredMediaByteSource(source)
        activeByteSource = metered
        meteredByteSource = metered
        val callback = object : NativeByteSourceCallback {
            private val cancelled = AtomicBoolean(false)
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                return runCatching { metered.readAt(offset, buffer, 0, length) }.getOrDefault(-1)
            }
            override fun isCancelled(): Boolean = cancelled.get()
        }
        val session = NativeFfmpegSession.openByteSource(callback, metered.declaredLength ?: -1L)
        if (session == null) {
            metered.discardContainerIndexOpen()
            activeByteSource = null
            meteredByteSource = null
            runCatching { metered.close() }
            return failOpen("Failed to open byte source: ${source.identifier}")
        }
        metered.finishContainerIndexOpen()
        return finishOpen(NativeFfmpegDemuxBackend(session), source.identifier, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openBluRayPath(
        path: String,
        playlistId: Int? = null,
        autoPlay: Boolean = true,
        startPositionUs: Long = 0L
    ): Boolean {
        stop()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.PREPARING,
                endReason = null,
                isOpening = true,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0,
                lastError = null
            )
        }
        val catalog = NativeBluRayPlaylistReader.inspectCatalogPath(path)
        val chosenPlaylist = playlistId ?: catalog.mainTitle?.playlistId
            ?: return failOpen("No playable Blu-ray playlist found in $path")
        val session = NativeFfmpegSession.openBluRayPath(path, chosenPlaylist)
            ?: return failOpen("Failed to demux Blu-ray playlist $chosenPlaylist")
        return finishOpen(NativeFfmpegDemuxBackend(session), "$path#playlist=$chosenPlaylist", autoPlay, startPositionUs, bluRayPlaylistId = chosenPlaylist)
    }

    internal fun openDemuxBackendForTesting(
        backend: FfmpegDemuxBackend,
        sourceId: String,
        autoPlay: Boolean = true,
        startPositionUs: Long = 0L
    ): Boolean {
        stop()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.PREPARING,
                endReason = null,
                isOpening = true,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0,
                lastError = null
            )
        }
        return finishOpen(backend, sourceId, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun beginSurfaceHandoff(targetOwner: SurfaceOwnerKind): SurfaceOwnershipState {
        val state = videoDecoder.beginSurfaceHandoff(targetOwner)
        updateSnapshot {
            it.copy(
                surfaceOwner = state.activeOwner,
                surfaceSwitchFallbackCount = state.fallbackCount
            )
        }
        return state
    }

    fun cancelSurfaceHandoff(): SurfaceOwnershipState {
        val state = videoDecoder.cancelSurfaceHandoff()
        updateSnapshot {
            it.copy(
                surfaceOwner = state.activeOwner,
                surfaceSwitchFallbackCount = state.fallbackCount
            )
        }
        return state
    }

    fun attachOutputSurface(owner: SurfaceOwnerKind, surface: Surface) {
        val seq: Long
        synchronized(surfaceIntentLock) {
            if (desiredSurface === surface &&
                desiredSurfaceOwner == owner &&
                activeSurface === surface &&
                activeSurfaceOwner == owner &&
                ownershipMachine.currentState().phase == SurfaceOwnershipPhase.ATTACHED &&
                videoDecoder.isConfigured()
            ) {
                return
            }
            val currentOwnership = ownershipMachine.currentState()
            if (owner != SurfaceOwnerKind.NONE &&
                currentOwnership.activeOwner != SurfaceOwnerKind.NONE &&
                currentOwnership.activeOwner != owner
            ) {
                ownershipMachine.beginDynamicSwitch(owner)
            }
            desiredSurface = surface
            desiredSurfaceOwner = owner
            seq = surfaceRequestSeq.incrementAndGet()
        }
        scope.launch {
            surfaceOpMutex.withLock {
                applyAttachOutputSurfaceLocked(owner, surface, seq)
            }
        }
    }

    private fun applyAttachOutputSurfaceLocked(
        owner: SurfaceOwnerKind,
        surface: Surface,
        seq: Long
    ) {
        if (surfaceRequestSeq.get() != seq) {
            return
        }
        val probe = currentProbe
        val session = ffmpegSession
        val surfaceChanged = activeSurface !== surface || activeSurfaceOwner != owner
        activeSurface = surface
        activeSurfaceOwner = owner
        val snapBefore = _snapshot.value
        val flushBeforeSwitch = PlaybackPipelineTransitionPolicy.shouldFlushBeforeSurfaceSwitch(
            isPaused = pausedFlag.get(),
            status = snapBefore.status
        )
        var didConfigureOrSwitch = false
        if (probe != null && session != null && probe.defaultVideoStreamIndex >= 0) {
            val vStream = probe.streams.firstOrNull { it.index == probe.defaultVideoStreamIndex }
                ?: probe.videoStreams.firstOrNull()
            if (ownershipMachine.currentState().activeOwner == SurfaceOwnerKind.NONE || !videoDecoder.isConfigured()) {
                val picture = _snapshot.value.pictureFormat
                val codecName = vStream?.codecName.orEmpty()
                val vWidth = vStream?.width ?: 1920
                val vHeight = vStream?.height ?: 1080
                val bitDepth = resolvedVideoBitDepth(vStream?.bitsPerSample ?: 0, picture)
                val configured = videoDecoder.configure(
                    codecName = codecName,
                    videoWidth = vWidth,
                    videoHeight = vHeight,
                    annexBCsd = session.getVideoAnnexBCsd(),
                    outputSurface = surface,
                    owner = owner,
                    initialEpoch = epochCounter.get(),
                    videoBitDepth = bitDepth,
                    requestSdrToneMapping = shouldRequestSdrToneMapping(bitDepth, picture),
                    videoColorTransfer = picture.colorTransfer,
                    videoColorPrimaries = picture.colorPrimaries,
                    videoColorRange = picture.colorRange
                )
                if (!configured) {
                    val label = codecName.ifBlank { "unknown" }
                    failPipeline(
                        PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                        "No device video decoder for $label at ${vWidth}x$vHeight bitDepth=$bitDepth"
                    )
                } else {
                    didConfigureOrSwitch = true
                    audioOutput.flushForSeek(_snapshot.value.positionUs, keepPaused = pausedFlag.get())
                }
            } else if (surfaceChanged) {
                didConfigureOrSwitch = videoDecoder.switchSurface(
                    owner = owner,
                    newSurface = surface,
                    flushBeforeSwitch = flushBeforeSwitch
                )
            } else if (ownershipMachine.currentState().phase == SurfaceOwnershipPhase.SWITCHING_DYNAMIC &&
                ownershipMachine.currentState().activeOwner == owner
            ) {
                videoDecoder.cancelSurfaceHandoff()
            }
        }
        val ownership = ownershipMachine.currentState()
        updateSnapshot {
            it.copy(
                activeVideoCodec = videoDecoder.currentCodecName(),
                surfaceOwner = ownership.activeOwner,
                surfaceSwitchFallbackCount = ownership.fallbackCount
            )
        }
        val snapAfter = _snapshot.value
        if (didConfigureOrSwitch &&
            session != null &&
            probe != null &&
            PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = pausedFlag.get(),
                status = snapAfter.status,
                hasVideoStream = probe.defaultVideoStreamIndex >= 0,
                isDecoderConfigured = videoDecoder.isConfigured()
            )
        ) {
            val targetUs = PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
                displayedPtsUs = snapAfter.displayedPtsUs,
                positionUs = snapAfter.positionUs,
                durationUs = snapAfter.durationUs,
                status = snapAfter.status
            )
            scheduleInternalPausedFrameRefresh(session, targetUs)
        }
    }

    fun detachOutputSurface(owner: SurfaceOwnerKind, surface: Surface? = null) {
        val seq: Long
        synchronized(surfaceIntentLock) {
            if (desiredSurfaceOwner != owner) {
                return
            }
            if (surface != null && desiredSurface != null && desiredSurface !== surface) {
                return
            }
            desiredSurface = null
            desiredSurfaceOwner = SurfaceOwnerKind.NONE
            seq = surfaceRequestSeq.incrementAndGet()
        }
        scope.launch {
            surfaceOpMutex.withLock {
                applyDetachOutputSurfaceLocked(owner, surface, seq)
            }
        }
    }

    private fun applyDetachOutputSurfaceLocked(
        owner: SurfaceOwnerKind,
        surface: Surface?,
        seq: Long
    ) {
        if (surfaceRequestSeq.get() != seq) {
            return
        }
        if (activeSurfaceOwner != owner) {
            return
        }
        if (surface != null && activeSurface != null && activeSurface !== surface) {
            return
        }
        activeSurface = null
        activeSurfaceOwner = SurfaceOwnerKind.NONE
        videoDecoder.detachSurface(owner, surface)
        val ownership = ownershipMachine.currentState()
        updateSnapshot {
            it.copy(
                surfaceOwner = ownership.activeOwner,
                surfaceSwitchFallbackCount = ownership.fallbackCount
            )
        }
    }

    fun attachSpatialAudioTarget(entity: Entity?, activityContext: Context? = null) {
        activeSpatialAudioEntity = entity
        if (activityContext != null) {
            activeSpatialAudioContext = activityContext
        }
        audioOutput.attachSpatialTarget(entity, activeSpatialAudioContext ?: containerContext)
    }

    fun detachSpatialAudioTarget(entity: Entity) {
        if (activeSpatialAudioEntity === entity) {
            activeSpatialAudioEntity = null
        }
    }

    fun play() {
        if (_snapshot.value.status == PlaybackPipelineStatus.ENDED) return
        synchronized(seekStateLock) {
            pausedSeekTracker.clear()
            pausedFlag.set(false)
        }
        lastVideoFrameRenderedMs.set(System.currentTimeMillis())
        audioOutput.play()
        updateSnapshot {
            if (it.status == PlaybackPipelineStatus.PAUSED ||
                it.status == PlaybackPipelineStatus.PREPARING ||
                it.status == PlaybackPipelineStatus.STARVED
            ) {
                it.copy(status = PlaybackPipelineStatus.RUNNING, isStarved = false)
            } else {
                it
            }
        }
    }

    fun pause() {
        audioOutput.pause()
        synchronized(seekStateLock) {
            pausedFlag.set(true)
            val snap = _snapshot.value
            if (snap.isSeekInProgress && pendingSeek.get() == null && !seekExecutionInFlight.get()) {
                pausedSeekTracker.activateIfAbsent(
                    epoch = epochCounter.get(),
                    targetUs = snap.positionUs.coerceAtLeast(0L)
                )
            }
        }
        updateSnapshot {
            if (it.status == PlaybackPipelineStatus.RUNNING || it.status == PlaybackPipelineStatus.STARVED) {
                it.copy(status = PlaybackPipelineStatus.PAUSED, isStarved = false)
            } else if (it.isStarved) {
                it.copy(isStarved = false)
            } else {
                it
            }
        }
    }

    fun replay(): Boolean {
        return seek(0L, afterBehavior = PlaybackSeekAfterBehavior.PLAY)
    }

    fun togglePlayPause() {
        if (_snapshot.value.status == PlaybackPipelineStatus.ENDED) {
            replay()
            return
        }
        if (pausedFlag.get()) play() else pause()
    }

    fun enterEndedState(reason: PlaybackEndReason) {
        pausedFlag.set(true)
        audioOutput.pause()
        synchronized(seekStateLock) {
            pendingSeek.set(null)
            seekExecutionInFlight.set(false)
            pausedSeekTracker.clear()
            settledSeekEpoch.set(epochCounter.get())
        }
        stepFrameCredit.set(0L)
        val snap = _snapshot.value
        val endUs = snap.durationUs.coerceAtLeast(snap.positionUs)
        audioOutput.flushForSeek(endUs, keepPaused = true, epoch = epochCounter.get())
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.ENDED,
                endReason = reason,
                positionUs = endUs,
                audioClockUs = endUs,
                isOpening = false,
                isSeekInProgress = false,
                isStarved = false,
                deliveryLagMs = 0L
            )
        }
    }

    fun seek(
        targetUs: Long,
        pauseAfterSeek: Boolean = false,
        afterBehavior: PlaybackSeekAfterBehavior? = null
    ): Boolean {
        val session = ffmpegSession ?: return false
        val currentSnap = _snapshot.value
        val plan = PlaybackPipelineTransitionPolicy.resolveSeek(
            targetUs = targetUs,
            durationUs = currentSnap.durationUs,
            currentStatus = currentSnap.status,
            currentlyPaused = pausedFlag.get(),
            pauseAfterSeek = pauseAfterSeek,
            afterBehavior = afterBehavior
        )
        if (plan.enterEnded) {
            val nextEpoch = synchronized(seekStateLock) {
                val ep = epochCounter.incrementAndGet()
                pendingSeek.set(null)
                pausedSeekTracker.clear()
                settledSeekEpoch.set(ep)
                ep
            }
            videoDecoder.flushForSeek(nextEpoch)
            audioOutput.flushForSeek(plan.clampedTargetUs, keepPaused = true, epoch = nextEpoch)
            subtitleScheduler.flushForSeek()
            _subtitleFrame.value = null
            videoEofReached.set(true)
            audioEofReached.set(true)
            videoEofDrainTicks.set(0)
            updateSnapshot { it.copy(epoch = nextEpoch, positionUs = plan.clampedTargetUs) }
            enterEndedState(PlaybackEndReason.SEEK_TO_END)
            return true
        }
        if (plan.shouldPause) {
            audioOutput.pause()
        }
        synchronized(seekStateLock) {
            pausedFlag.set(plan.shouldPause)
            videoEofReached.set(false)
            audioEofReached.set(false)
            pausedSeekTracker.clear()
            videoEofDrainTicks.set(0)
            lastVideoFrameRenderedMs.set(System.currentTimeMillis())
            val nextEpoch = epochCounter.incrementAndGet()
            videoDecoder.advanceEpoch(nextEpoch)
            pendingSeek.set(
                PendingSeekRequest(
                    targetUs = plan.clampedTargetUs,
                    epoch = nextEpoch,
                    pauseAfterSeek = plan.shouldPause,
                    resumeAudioAfterSeek = plan.resumeAudioAfterSeek
                )
            )
            _subtitleFrame.value = null
            updateSnapshot {
                it.copy(
                    epoch = nextEpoch,
                    positionUs = plan.clampedTargetUs,
                    audioClockUs = plan.clampedTargetUs,
                    status = if (plan.shouldPause) PlaybackPipelineStatus.PAUSED else PlaybackPipelineStatus.RUNNING,
                    endReason = null,
                    isSeekInProgress = true,
                    isStarved = false
                )
            }
        }
        activeByteSource?.onSeek()
        if (videoJob?.isActive != true) {
            scope.launch {
                if (ffmpegSession === session) {
                    executePendingSeekIfAny(session)
                }
            }
        }
        return true
    }

    fun refreshPausedFrameIfNeeded() {
        val session = ffmpegSession ?: return
        val probe = currentProbe ?: return
        val snap = _snapshot.value
        if (!PlaybackPipelineTransitionPolicy.shouldRequestPausedFrameRefresh(
                isPaused = pausedFlag.get(),
                status = snap.status,
                hasVideoStream = probe.defaultVideoStreamIndex >= 0,
                isDecoderConfigured = videoDecoder.isConfigured()
            )
        ) {
            return
        }
        val targetUs = PlaybackPipelineTransitionPolicy.resolvePausedRefreshTargetUs(
            displayedPtsUs = snap.displayedPtsUs,
            positionUs = snap.positionUs,
            durationUs = snap.durationUs,
            status = snap.status
        )
        scheduleInternalPausedFrameRefresh(session, targetUs)
    }

    private fun scheduleInternalPausedFrameRefresh(
        session: FfmpegDemuxBackend,
        targetUs: Long
    ) {
        if (ffmpegSession !== session) return
        if (!pausedFlag.get()) return
        synchronized(seekStateLock) {
            val existingPending = pendingSeek.get()
            if (existingPending != null && !existingPending.internalRefresh) {
                return
            }
            val activePaused = pausedSeekTracker.current()
            val preserveUserSeek = _snapshot.value.isSeekInProgress &&
                activePaused != null &&
                !activePaused.internalRefresh
            val resolvedTargetUs = (if (preserveUserSeek) activePaused.targetUs else targetUs).coerceAtLeast(0L)
            val nextEpoch = epochCounter.incrementAndGet()
            if (!preserveUserSeek) {
                videoDecoder.advanceEpoch(nextEpoch)
            }
            videoEofReached.set(false)
            audioEofReached.set(false)
            pausedSeekTracker.clear()
            videoEofDrainTicks.set(0)
            pendingSeek.set(
                PendingSeekRequest(
                    targetUs = resolvedTargetUs,
                    epoch = nextEpoch,
                    pauseAfterSeek = true,
                    resumeAudioAfterSeek = false,
                    internalRefresh = !preserveUserSeek
                )
            )
            updateSnapshot { it.copy(epoch = nextEpoch) }
        }
        if (videoJob?.isActive != true) {
            scope.launch {
                if (ffmpegSession === session) {
                    executePendingSeekIfAny(session)
                }
            }
        }
    }

    private fun executePendingSeekIfAny(session: FfmpegDemuxBackend): Boolean {
        synchronized(seekExecLock) {
            var req = synchronized(seekStateLock) {
                pendingSeek.getAndSet(null)?.also {
                    seekExecutionInFlight.set(true)
                }
            } ?: return false
            try {
                while (true) {
                    session.seek(req.targetUs, req.epoch)
                    val newer = pendingSeek.getAndSet(null)
                    if (newer != null) {
                        req = newer
                        continue
                    }
                    break
                }
                videoDecoder.flushForSeek(req.epoch)
                decodedCountAtLastSeek.set(videoDecoder.decodedFrameCount)
                deliveryStartNanos.set(0L)
                val keepPaused = pausedFlag.get()
                audioOutput.flushForSeek(
                    req.targetUs,
                    keepPaused = keepPaused,
                    epoch = req.epoch
                )
                if (!req.internalRefresh) {
                    if (req.resumeAudioAfterSeek && !keepPaused) {
                        audioOutput.play(req.targetUs)
                    }
                    subtitleScheduler.flushForSeek()
                    _subtitleFrame.value = null
                }
                val completedEpoch = req.epoch
                synchronized(seekStateLock) {
                    seekExecutionInFlight.set(false)
                    if (pendingSeek.get() == null && epochCounter.get() == completedEpoch) {
                        if (pausedFlag.get()) {
                            pausedSeekTracker.activate(
                                epoch = completedEpoch,
                                targetUs = req.targetUs,
                                internalRefresh = req.internalRefresh
                            )
                        } else {
                            pausedSeekTracker.clear()
                        }
                        if (!req.internalRefresh && _snapshot.value.metadata.width <= 0) {
                            settledSeekEpoch.set(completedEpoch)
                            updateSnapshot { it.copy(isSeekInProgress = false) }
                        }
                    }
                }
                return true
            } finally {
                if (seekExecutionInFlight.get()) {
                    synchronized(seekStateLock) {
                        seekExecutionInFlight.set(false)
                    }
                }
            }
        }
    }

    fun stepFrames(deltaFrames: Int) {
        if (deltaFrames == 0) return
        pause()
        val fps = _snapshot.value.metadata.fps.takeIf { it > 1.0 } ?: 24.0
        if (deltaFrames > 0) {
            synchronized(seekStateLock) {
                pausedSeekTracker.clear()
            }
            stepFrameCredit.addAndGet(deltaFrames.toLong())
        } else {
            val frameUs = (1_000_000.0 / fps).toLong()
            val target = (_snapshot.value.positionUs + deltaFrames * frameUs).coerceAtLeast(0L)
            seek(target, pauseAfterSeek = true)
        }
    }

    fun setPlaybackRate(rate: Float) {
        val clamped = rate.coerceIn(0.25f, 5.0f)
        audioOutput.setPlaybackRate(clamped)
        updateSnapshot { it.copy(playbackRate = clamped) }
    }

    fun setVolume(volume: Float, muted: Boolean) {
        val clamped = volume.coerceIn(0f, 1f)
        audioOutput.setVolume(clamped, muted)
        updateSnapshot { it.copy(volume = clamped, isMuted = muted) }
    }

    fun selectAudioTrack(streamIndex: Int): Boolean {
        val session = ffmpegSession ?: return false
        val playheadUs = audioOutput.currentClockUs()
        val prevStream = _snapshot.value.selectedAudioStreamIndex
        if (prevStream >= 0 && audioStreamToken != 0L) {
            session.releaseStream(prevStream, audioStreamToken)
            audioStreamToken = 0L
        }
        if (streamIndex < 0) {
            updateSnapshot { it.copy(selectedAudioStreamIndex = -1) }
            return true
        }
        val token = session.selectAudioStream(streamIndex, maxChannels = 8, minPtsUs = playheadUs)
        if (token == 0L) return false
        audioStreamToken = token
        val info = session.audioOutputInfo()
        audioOutput.configure(
            outputSampleRate = info.sampleRate,
            outputChannels = info.channels,
            spatialEntity = activeSpatialAudioEntity,
            containerContext = activeSpatialAudioContext ?: containerContext
        )
        if (!pausedFlag.get()) {
            audioOutput.play(playheadUs)
        }
        updateSnapshot { it.copy(selectedAudioStreamIndex = streamIndex) }
        return true
    }

    fun selectSubtitleTrack(streamIndex: Int?, minPtsUsOverride: Long? = null): SubtitleTrackOutcome {
        val session = ffmpegSession
        val probe = currentProbe
        val prevStream = _snapshot.value.selectedSubtitleStreamIndex
        if (session != null && prevStream >= 0 && subtitleStreamToken != 0L) {
            session.releaseStream(prevStream, subtitleStreamToken)
            subtitleStreamToken = 0L
        }
        if (streamIndex == null || streamIndex == -1) {
            val outcome = subtitleScheduler.clearSelection()
            _subtitleFrame.value = null
            updateSnapshot {
                it.copy(
                    selectedSubtitleStreamIndex = -1,
                    subtitleOutcome = outcome,
                    activeSubtitleChangeId = 0L
                )
            }
            return outcome
        }
        if (streamIndex <= -100) {
            val external = externalSubtitles.firstOrNull { it.streamIndex == streamIndex }
                ?: return SubtitleTrackOutcome.UNSUPPORTED
            val configuredOutcome = subtitleScheduler.configureExternalTrack(
                trackId = external.id,
                format = external.format,
                scriptBytes = external.bytes,
                languageHint = external.language
            )
            if (configuredOutcome == SubtitleTrackOutcome.UNSUPPORTED) {
                return configuredOutcome
            }
            val clockMs = audioOutput.currentClockUs() / 1000L
            val evaluated = subtitleScheduler.evaluateAt(clockMs)
            _subtitleFrame.value = evaluated
            val finalOutcome = subtitleScheduler.outcome()
            updateSnapshot {
                it.copy(
                    selectedSubtitleStreamIndex = streamIndex,
                    subtitleOutcome = finalOutcome,
                    activeSubtitleChangeId = evaluated?.changeId ?: 0L
                )
            }
            return finalOutcome
        }
        if (streamIndex < 0 || session == null || probe == null) {
            return SubtitleTrackOutcome.NOT_SELECTED
        }
        val stream = probe.subtitleStreams.firstOrNull { it.index == streamIndex }
            ?: return SubtitleTrackOutcome.UNSUPPORTED
        val extradata = session.copyStreamExtradata(streamIndex)
        val fonts = probe.fontAttachments.mapNotNull { att ->
            val data = session.copyStreamExtradata(att.index)
            if (data != null && data.isNotEmpty()) (att.filename.ifBlank { "font_${att.index}.ttf" } to data) else null
        }
        val outcome = if (stream.isBitmapSubtitle) {
            subtitleScheduler.configureBitmapTrack("stream:$streamIndex", stream.codecId, extradata)
        } else {
            val isAssLike = stream.codecName.equals("ass", ignoreCase = true) ||
                stream.codecName.equals("ssa", ignoreCase = true)
            val isMovText = stream.codecName.equals("mov_text", ignoreCase = true)
            subtitleScheduler.configureAssTrack(
                trackId = "stream:$streamIndex",
                headerBytes = if (isAssLike) extradata else null,
                fonts = fonts,
                plainTextPackets = !isAssLike,
                movTextPackets = isMovText,
                languageHint = stream.language
            )
        }
        val minPtsUs = minPtsUsOverride ?: audioOutput.currentClockUs()
        subtitleStreamToken = session.takeOverSubtitleStream(streamIndex, minPtsUs = minPtsUs)
        var drainBuf = ByteBuffer.allocateDirect(512 * 1024)
        var drained = 0
        while (drained < 32) {
            val pkt = session.pollSubtitlePacket(drainBuf)
            if (pkt.status == NativePacketStatus.BUFFER_TOO_SMALL && pkt.size > 0) {
                drainBuf = ByteBuffer.allocateDirect(pkt.size + 65536)
                continue
            }
            if (pkt.status == NativePacketStatus.SAMPLE && pkt.size > 0) {
                val copy = ByteArray(pkt.size)
                val dup = drainBuf.duplicate()
                dup.position(0)
                dup.get(copy)
                subtitleScheduler.ingestPacket(copy, pkt.ptsUs, pkt.durationUs)
                drained++
            } else {
                break
            }
        }
        val clockMs = audioOutput.currentClockUs() / 1000L
        val evaluated = subtitleScheduler.evaluateAt(clockMs)
        if (evaluated != _subtitleFrame.value) {
            _subtitleFrame.value = evaluated
        }
        val finalOutcome = subtitleScheduler.outcome()
        updateSnapshot {
            it.copy(
                selectedSubtitleStreamIndex = streamIndex,
                subtitleOutcome = finalOutcome,
                activeSubtitleChangeId = evaluated?.changeId ?: it.activeSubtitleChangeId
            )
        }
        return finalOutcome
    }

    fun addExternalSubtitle(
        name: String,
        format: String,
        bytes: ByteArray,
        language: String = "und"
    ): SubtitleTrackOutcome {
        val session = ffmpegSession
        val prevStream = _snapshot.value.selectedSubtitleStreamIndex
        if (session != null && prevStream >= 0 && subtitleStreamToken != 0L) {
            session.releaseStream(prevStream, subtitleStreamToken)
            subtitleStreamToken = 0L
        }
        val streamIndex = -100 - (externalSubtitles.size + 1)
        val entry = ExternalSubtitleEntry("ext:${externalSubtitles.size}", streamIndex, name, format, language, bytes)
        externalSubtitles.add(entry)
        val configuredOutcome = subtitleScheduler.configureExternalTrack(
            trackId = entry.id,
            format = format,
            scriptBytes = bytes,
            languageHint = language
        )
        val clockMs = audioOutput.currentClockUs() / 1000L
        val evaluated = if (configuredOutcome == SubtitleTrackOutcome.UNSUPPORTED) null else subtitleScheduler.evaluateAt(clockMs)
        _subtitleFrame.value = evaluated
        val finalOutcome = if (configuredOutcome == SubtitleTrackOutcome.UNSUPPORTED) configuredOutcome else subtitleScheduler.outcome()
        val descriptor = PlaybackTrackDescriptor(
            streamIndex = streamIndex,
            kind = PlaybackTrackKind.SUBTITLE,
            codecName = format.lowercase(),
            language = language,
            title = name,
            isExternal = true,
            externalId = entry.id
        )
        updateSnapshot { snap ->
            snap.copy(
                selectedSubtitleStreamIndex = descriptor.streamIndex,
                subtitleOutcome = finalOutcome,
                activeSubtitleChangeId = evaluated?.changeId ?: 0L,
                metadata = snap.metadata.copy(subtitleTracks = snap.metadata.subtitleTracks + descriptor)
            )
        }
        return finalOutcome
    }

    fun setPictureFormatOverride(overrideFormat: VideoPictureFormat) {
        updateSnapshot { it.copy(pictureFormat = overrideFormat) }
    }

    fun snapshotLatestKeyframeForThumbnail(): VideoThumbnailPayload? {
        val keyframe = latestKeyframeBytes ?: return null
        val probe = currentProbe ?: return null
        val vStream = probe.streams.firstOrNull { it.index == probe.defaultVideoStreamIndex } ?: return null
        val picture = _snapshot.value.pictureFormat
        val bitDepth = resolvedVideoBitDepth(vStream.bitsPerSample, picture)
        return VideoThumbnailPayload(
            codecName = vStream.codecName,
            width = vStream.width,
            height = vStream.height,
            bitDepth = bitDepth,
            annexBCsd = latestVideoAnnexBCsd?.copyOf(),
            keyframeBytes = keyframe,
            viewPackingKind = picture.viewPackingKind,
            colorTransfer = picture.colorTransfer,
            colorPrimaries = picture.colorPrimaries,
            colorRange = picture.colorRange
        )
    }

    fun stop() {
        val stopGen = sessionGeneration.incrementAndGet()
        surfaceRequestSeq.incrementAndGet()
        pausedFlag.set(true)
        synchronized(seekStateLock) {
            pendingSeek.set(null)
            seekExecutionInFlight.set(false)
            pausedSeekTracker.clear()
            settledSeekEpoch.set(epochCounter.get())
        }
        latestKeyframeBytes = null
        latestVideoAnnexBCsd = null
        val oldVideoJob = videoJob
        val oldVideoDrainJob = videoDrainJob
        val oldAudioJob = audioJob
        val oldSubtitleJob = subtitleJob
        val oldWatchdogJob = watchdogJob
        videoJob = null
        videoDrainJob = null
        audioJob = null
        subtitleJob = null
        watchdogJob = null
        val oldSession = ffmpegSession
        ffmpegSession = null
        val oldByteSource = activeByteSource
        activeByteSource = null
        meteredByteSource = null
        videoEofReached.set(false)
        audioEofReached.set(false)
        decodedCountAtLastSeek.set(0L)
        videoEofDrainTicks.set(0)
        lastVideoFrameRenderedMs.set(0L)
        starvedBaselineDecodedFrames.set(0L)
        readVideoPacketsCount.set(0L)
        queuedVideoPacketsCount.set(0L)
        lastVideoPacketStatusRef.set("")
        deliveryStartNanos.set(0L)
        lastSnapshotPublishNanos.set(0L)
        oldVideoJob?.cancel()
        oldVideoDrainJob?.cancel()
        oldAudioJob?.cancel()
        oldSubtitleJob?.cancel()
        oldWatchdogJob?.cancel()
        firstFrameDeadlineMs.set(0L)
        oldSession?.interrupt()
        oldByteSource?.cancel()
        audioOutput.pause()
        subtitleScheduler.clearSelection()
        _subtitleFrame.value = null
        externalSubtitles.clear()
        currentProbe = null
        audioStreamToken = 0L
        subtitleStreamToken = 0L
        val needsCodecRelease = videoDecoder.isConfigured()
        if (needsCodecRelease || oldSession != null || oldByteSource != null) {
            scope.launch {
                runCatching { oldVideoJob?.join() }
                runCatching { oldVideoDrainJob?.join() }
                runCatching { oldAudioJob?.join() }
                runCatching { oldSubtitleJob?.join() }
                runCatching { oldWatchdogJob?.join() }
                runCatching { oldSession?.close() }
                runCatching { oldByteSource?.close() }
                surfaceOpMutex.withLock {
                    if (sessionGeneration.get() == stopGen) {
                        videoDecoder.releaseCodec()
                    }
                }
            }
        }
        videoDecoder.resetSessionCounters()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.STOPPED,
                displayedPtsUs = 0L,
                decodedVideoFrames = 0L,
                droppedVideoFrames = 0L,
                subtitleOutcome = SubtitleTrackOutcome.NOT_SELECTED,
                activeSubtitleChangeId = 0L,
                failureKind = PlaybackFailureKind.NONE,
                endReason = null,
                isOpening = false,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = null,
                sourceReadPendingSeconds = 0.0
            )
        }
    }

    override fun close() {
        stop()
        scope.cancel()
        videoDecoder.close()
        audioOutput.close()
        subtitleScheduler.close()
    }

    private fun finishOpen(
        session: FfmpegDemuxBackend,
        sourceId: String,
        autoPlay: Boolean,
        startPositionUs: Long,
        bluRayPlaylistId: Int?
    ): Boolean {
        sessionGeneration.incrementAndGet()
        ffmpegSession = session
        val probe = session.probe()
        currentProbe = probe

        val vStream = probe.streams.firstOrNull { it.index == probe.defaultVideoStreamIndex }
            ?: probe.videoStreams.firstOrNull()
        val picture = VideoPictureFormat.resolveFromProbe(
            probeProjection = vStream?.projectionKind,
            probeViewPacking = vStream?.viewPackingKind,
            dolbyVisionProfile = probe.dolbyVisionProfile,
            colorPrimaries = vStream?.colorPrimaries ?: "unknown",
            colorTransfer = vStream?.colorTransfer ?: "unknown",
            colorMatrix = vStream?.colorMatrix ?: "unknown",
            colorRange = vStream?.colorRange ?: "unknown",
            dolbyVisionCrossCompatibilityId = probe.dolbyVisionCrossCompatibilityId,
            dolbyVisionHasEnhancementLayer = probe.dolbyVisionHasEnhancementLayer
        )
        val audioTracks = probe.audioStreams.map {
            PlaybackTrackDescriptor(
                streamIndex = it.index,
                kind = PlaybackTrackKind.AUDIO,
                codecName = it.codecName,
                language = it.language,
                title = it.title.ifBlank { "${it.language.ifBlank { "und" }} ${it.codecName} ${it.channels}ch" },
                sampleRate = it.sampleRate,
                channels = it.channels,
                isDefault = it.isDefault,
                isForced = it.isForced
            )
        }
        val subtitleTracks = probe.subtitleStreams.map {
            PlaybackTrackDescriptor(
                streamIndex = it.index,
                kind = PlaybackTrackKind.SUBTITLE,
                codecName = it.codecName,
                language = it.language,
                title = it.title.ifBlank { "${it.language.ifBlank { "und" }} ${it.codecName}" },
                isDefault = it.isDefault,
                isForced = it.isForced,
                isBitmap = it.isBitmapSubtitle
            )
        }
        val metadata = PlaybackMediaMetadata(
            sourceIdentifier = sourceId,
            containerFormat = probe.containerFormat,
            durationUs = probe.durationUs,
            width = vStream?.width ?: 0,
            height = vStream?.height ?: 0,
            fps = vStream?.fps ?: 0.0,
            videoCodec = vStream?.codecName ?: "unknown",
            pictureFormat = picture,
            audioTracks = audioTracks,
            subtitleTracks = subtitleTracks,
            fontAttachmentCount = probe.fontAttachments.size,
            bluRayPlaylistId = bluRayPlaylistId
        )

        val epoch = if (startPositionUs > 0L) 2L else 1L
        synchronized(seekStateLock) {
            epochCounter.set(epoch)
            settledSeekEpoch.set(epoch)
            pendingSeek.set(null)
            seekExecutionInFlight.set(false)
            pausedSeekTracker.clear()
        }
        if (vStream != null) {
            session.selectVideoStream(vStream.index)
            val annexBCsd = session.getVideoAnnexBCsd()
            latestVideoAnnexBCsd = annexBCsd?.copyOf()
            latestKeyframeBytes = null
            val (surface, owner, reqSeq) = synchronized(surfaceIntentLock) {
                Triple(desiredSurface, desiredSurfaceOwner, surfaceRequestSeq.incrementAndGet())
            }
            if (surface != null && owner != SurfaceOwnerKind.NONE) {
                runBlocking {
                    surfaceOpMutex.withLock {
                        if (surfaceRequestSeq.get() == reqSeq && ffmpegSession === session) {
                            activeSurface = surface
                            activeSurfaceOwner = owner
                            val bitDepth = resolvedVideoBitDepth(vStream.bitsPerSample, picture)
                            val configured = videoDecoder.configure(
                                codecName = vStream.codecName,
                                videoWidth = vStream.width,
                                videoHeight = vStream.height,
                                annexBCsd = annexBCsd,
                                outputSurface = surface,
                                owner = owner,
                                initialEpoch = epoch,
                                videoBitDepth = bitDepth,
                                requestSdrToneMapping = shouldRequestSdrToneMapping(bitDepth, picture),
                                videoColorTransfer = picture.colorTransfer,
                                videoColorPrimaries = picture.colorPrimaries,
                                videoColorRange = picture.colorRange
                            )
                            if (!configured) {
                                val label = vStream.codecName.ifBlank { "unknown" }
                                failPipeline(
                                    PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                                    "No device video decoder for $label at ${vStream.width}x${vStream.height} bitDepth=$bitDepth"
                                )
                            }
                        }
                    }
                }
            }
        }

        val defaultAudio = audioTracks.firstOrNull { it.isDefault } ?: audioTracks.firstOrNull()
        var chosenAudio = -1
        if (defaultAudio != null) {
            val token = session.selectAudioStream(defaultAudio.streamIndex, maxChannels = 8, minPtsUs = -1L)
            if (token != 0L) {
                audioStreamToken = token
                chosenAudio = defaultAudio.streamIndex
                val info = session.audioOutputInfo()
                audioOutput.configure(
                    outputSampleRate = info.sampleRate,
                    outputChannels = info.channels,
                    spatialEntity = activeSpatialAudioEntity,
                    containerContext = activeSpatialAudioContext ?: containerContext
                )
            }
        } else {
            audioOutput.releaseTrack()
        }

        if (startPositionUs > 0L) {
            session.seek(startPositionUs, epoch)
        }
        pausedFlag.set(!autoPlay)
        audioOutput.flushForSeek(startPositionUs, keepPaused = !autoPlay)

        val defaultSub = subtitleTracks.firstOrNull { it.isDefault || it.isForced }
        var chosenSub = -1
        var subOutcome = SubtitleTrackOutcome.NOT_SELECTED
        if (defaultSub != null) {
            chosenSub = defaultSub.streamIndex
            subOutcome = selectSubtitleTrack(defaultSub.streamIndex, minPtsUsOverride = startPositionUs)
        }

        videoEofReached.set(false)
        audioEofReached.set(false)
        decodedCountAtLastSeek.set(0L)
        videoEofDrainTicks.set(0)
        lastVideoFrameRenderedMs.set(0L)
        starvedBaselineDecodedFrames.set(0L)
        readVideoPacketsCount.set(0L)
        queuedVideoPacketsCount.set(0L)
        lastVideoPacketStatusRef.set("")
        deliveryStartNanos.set(0L)
        lastSnapshotPublishNanos.set(0L)
        val isAudioOnly = metadata.width <= 0

        videoDecoder.resetSessionCounters()
        updateSnapshot {
            it.copy(
                epoch = epoch,
                status = if (autoPlay) PlaybackPipelineStatus.RUNNING else PlaybackPipelineStatus.PAUSED,
                positionUs = startPositionUs,
                durationUs = metadata.durationUs,
                audioClockUs = startPositionUs,
                displayedPtsUs = 0L,
                decodedVideoFrames = 0L,
                droppedVideoFrames = 0L,
                deliveryLagMs = 0L,
                activeVideoCodec = videoDecoder.currentCodecName(),
                readVideoPackets = 0L,
                queuedVideoPackets = 0L,
                selectedAudioStreamIndex = chosenAudio,
                selectedSubtitleStreamIndex = chosenSub,
                subtitleOutcome = subOutcome,
                metadata = metadata,
                pictureFormat = picture,
                surfaceOwner = ownershipMachine.currentState().activeOwner,
                failureKind = PlaybackFailureKind.NONE,
                lastError = null,
                endReason = null,
                isOpening = !isAudioOnly,
                isSeekInProgress = false,
                isStarved = false,
                sourceReadBytesPerSecond = meteredByteSource?.bytesPerSecond(),
                sourceReadPendingSeconds = meteredByteSource?.pendingReadSeconds() ?: 0.0
            )
        }

        firstFrameDeadlineMs.set(System.currentTimeMillis() + FIRST_FRAME_TIMEOUT_MS)
        startPumpLoops(session)
        if (!autoPlay &&
            vStream != null &&
            activeSurface != null &&
            videoDecoder.isConfigured()
        ) {
            scheduleInternalPausedFrameRefresh(session, startPositionUs.coerceAtLeast(0L))
        }
        return true
    }

    private fun startPumpLoops(session: FfmpegDemuxBackend) {
        videoJob = scope.launch {
            var directBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            try {
                while (isActive && ffmpegSession === session) {
                    if (executePendingSeekIfAny(session)) {
                        continue
                    }
                    if (!VideoPacketDeliveryPolicy.shouldPumpVideo(
                            isPaused = pausedFlag.get(),
                            stepFrameCredit = stepFrameCredit.get(),
                            pausedSeekPending = pausedSeekTracker.isPending()
                        )
                    ) {
                        delay(16L)
                        continue
                    }
                    if (activeSurface == null || !videoDecoder.isConfigured()) {
                        delay(16L)
                        continue
                    }
                    val meta = session.readVideoPacket(directBuf)
                    readVideoPacketsCount.incrementAndGet()
                    lastVideoPacketStatusRef.set(meta.status.name)
                    if (pendingSeek.get() != null) {
                        continue
                    }
                    if (meta.status == NativePacketStatus.BUFFER_TOO_SMALL && meta.size > 0) {
                        directBuf = ByteBuffer.allocateDirect(meta.size + 65536)
                        continue
                    }
                    if (meta.status == NativePacketStatus.EOF) {
                        synchronized(seekStateLock) {
                            if (pendingSeek.get() == null && !seekExecutionInFlight.get()) {
                                if (pausedFlag.get()) {
                                    pausedSeekTracker.enableForceDrainForEpoch(epochCounter.get())
                                }
                                videoEofReached.set(true)
                            }
                        }
                        delay(50L)
                        continue
                    }
                    if (meta.status != NativePacketStatus.SAMPLE) {
                        delay(10L)
                        continue
                    }
                    if (meta.isKeyframe && meta.size in 1..MAX_CACHED_KEYFRAME_BYTES) {
                        val copy = ByteArray(meta.size)
                        val dup = directBuf.duplicate()
                        dup.position(0)
                        dup.get(copy)
                        latestKeyframeBytes = copy
                    }
                    if (videoDecoder.isAwaitingKeyframe() && !meta.isKeyframe) {
                        videoDecoder.queueDirectBuffer(
                            directBuffer = directBuf,
                            size = meta.size,
                            ptsUs = meta.ptsUs,
                            isKeyframe = false,
                            epoch = meta.epoch
                        )
                        continue
                    }
                    if (!_snapshot.value.isSeekInProgress &&
                        VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                            decodedFrameCount = videoDecoder.decodedFrameCount,
                            isPaused = pausedFlag.get(),
                            stepFrameCredit = stepFrameCredit.get()
                        )
                    ) {
                        val nominalFps = _snapshot.value.metadata.fps.takeIf { it > 1.0 } ?: 60.0
                        val startNs = deliveryStartNanos.get()
                        val secondsSinceStart = if (startNs > 0L) {
                            ((System.nanoTime() - startNs) / 1_000_000_000.0).coerceAtLeast(0.0)
                        } else {
                            0.0
                        }
                        val leadBudgetUs = VideoPacketDeliveryPolicy.videoLeadBudgetUs(
                            nominalFps = nominalFps,
                            isRemoteSource = activeByteSource != null,
                            secondsSinceDeliveryStart = secondsSinceStart
                        )
                        val resumeThresholdUs = (leadBudgetUs - 40_000L).coerceAtLeast(100_000L)
                        var paceLoops = 0
                        while (paceLoops < 80 && isActive && ffmpegSession === session && !pausedFlag.get() && pendingSeek.get() == null) {
                            val leadUs = meta.ptsUs - audioOutput.currentClockUs()
                            if (leadUs <= leadBudgetUs) {
                                break
                            }
                            delay(((leadUs - resumeThresholdUs) / 1000L).coerceIn(2L, 12L))
                            paceLoops++
                        }
                    }
                    while (isActive && ffmpegSession === session) {
                        if (pendingSeek.get() != null) {
                            break
                        }
                        if (!VideoPacketDeliveryPolicy.shouldPumpVideo(
                                isPaused = pausedFlag.get(),
                                stepFrameCredit = stepFrameCredit.get(),
                                pausedSeekPending = pausedSeekTracker.isPending()
                            )
                        ) {
                            if (_snapshot.value.failureKind != PlaybackFailureKind.NONE ||
                                meta.epoch < epochCounter.get()
                            ) {
                                break
                            }
                            delay(16L)
                            continue
                        }
                        val outcome = videoDecoder.queueDirectBuffer(
                            directBuffer = directBuf,
                            size = meta.size,
                            ptsUs = meta.ptsUs,
                            isKeyframe = meta.isKeyframe,
                            epoch = meta.epoch
                        )
                        if (outcome == VideoQueueOutcome.QUEUED) {
                            queuedVideoPacketsCount.set(videoDecoder.currentQueuedCount())
                            if (deliveryStartNanos.get() == 0L) {
                                deliveryStartNanos.compareAndSet(0L, System.nanoTime())
                            }
                            break
                        }
                        if (!VideoPacketDeliveryPolicy.shouldContinueBackpressureWait(
                                outcome = outcome,
                                packetEpoch = meta.epoch,
                                currentEpoch = epochCounter.get(),
                                hasSurface = activeSurface != null,
                                isDecoderConfigured = videoDecoder.isConfigured(),
                                isFailed = _snapshot.value.failureKind != PlaybackFailureKind.NONE
                            )
                        ) {
                            break
                        }
                        delay(4L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                runCatching { Log.e("EnchronPlayback", "videoJob failed: ${t.message}", t) }
            }
        }

        videoDrainJob = scope.launch {
            try {
                while (isActive && ffmpegSession === session) {
                    if (pendingSeek.get() != null || seekExecutionInFlight.get()) {
                        delay(4L)
                        continue
                    }
                    if (!VideoPacketDeliveryPolicy.shouldPumpVideo(
                            isPaused = pausedFlag.get(),
                            stepFrameCredit = stepFrameCredit.get(),
                            pausedSeekPending = pausedSeekTracker.isPending()
                        )
                    ) {
                        delay(16L)
                        continue
                    }
                    if (activeSurface == null || !videoDecoder.isConfigured()) {
                        delay(16L)
                        continue
                    }
                    val drainEpoch = epochCounter.get()
                    val seekTarget = pausedSeekTracker.targetUsForDrain(
                        isPaused = pausedFlag.get(),
                        currentEpoch = drainEpoch
                    )
                    val minRenderPts = if (seekTarget != Long.MIN_VALUE) (seekTarget - 20_000L).coerceAtLeast(0L) else Long.MIN_VALUE
                    val prevDecoded = videoDecoder.decodedFrameCount
                    val seekingImmediate = _snapshot.value.isSeekInProgress
                    val result = videoDecoder.drainOutputForSeek(
                        audioClockUs = audioOutput.currentClockUs(),
                        isPaused = pausedFlag.get(),
                        lowLatencyImmediate = seekingImmediate,
                        renderAtOrAfterPtsUs = minRenderPts,
                        dequeueTimeoutUs = 4_000L
                    )
                    when (result.kind) {
                        VideoDrainKind.EARLY_WAIT -> {
                            val waitMs = if (result.waitMs > 0L) {
                                result.waitMs
                            } else {
                                VideoPacketDeliveryPolicy.earlyWaitDelayMs(
                                    ptsUs = result.ptsUs,
                                    audioClockUs = audioOutput.currentClockUs()
                                )
                            }
                            delay(waitMs)
                        }
                        VideoDrainKind.SKIPPED_FOR_SEEK -> Unit
                        VideoDrainKind.NONE -> {
                            if (videoEofReached.get() && pendingSeek.get() == null && !seekExecutionInFlight.get()) {
                                val eofEpoch = drainEpoch
                                val snapNow = _snapshot.value
                                val wasSeeking = snapNow.isSeekInProgress
                                var eofAction = PausedSeekEofAction.NONE
                                var activePausedTarget = Long.MIN_VALUE
                                synchronized(seekStateLock) {
                                    if (videoEofReached.get() && !seekExecutionInFlight.get()) {
                                        val handled = pausedSeekTracker.handleVideoEof(
                                            eofEpoch = eofEpoch,
                                            currentEpoch = epochCounter.get(),
                                            hasPendingSeek = pendingSeek.get() != null,
                                            isPaused = pausedFlag.get()
                                        )
                                        eofAction = handled.first
                                        activePausedTarget = handled.second
                                        if (eofAction == PausedSeekEofAction.COMPLETE_EOF) {
                                            stepFrameCredit.set(0L)
                                        }
                                    }
                                }
                                if (eofAction == PausedSeekEofAction.ENABLE_FORCE_DRAIN) {
                                    continue
                                }
                                val decodedAfter = videoDecoder.decodedFrameCount
                                val nearEndTarget = if (activePausedTarget != Long.MIN_VALUE) activePausedTarget else snapNow.positionUs
                                if (wasSeeking &&
                                    pendingSeek.get() == null &&
                                    !seekExecutionInFlight.get() &&
                                    epochCounter.get() == eofEpoch &&
                                    decodedAfter == decodedCountAtLastSeek.get() &&
                                    snapNow.durationUs > 0L &&
                                    nearEndTarget >= snapNow.durationUs - PlaybackPipelineTransitionPolicy.EOF_AUDIO_MARGIN_US
                                ) {
                                    enterEndedState(PlaybackEndReason.SEEK_TO_END)
                                    delay(50L)
                                    continue
                                }
                                if (wasSeeking) {
                                    synchronized(seekStateLock) {
                                        if (pendingSeek.get() == null &&
                                            !seekExecutionInFlight.get() &&
                                            epochCounter.get() == eofEpoch &&
                                            videoEofReached.get()
                                        ) {
                                            settledSeekEpoch.set(eofEpoch)
                                            updateSnapshot { it.copy(isSeekInProgress = false) }
                                        }
                                    }
                                }
                                val currentSnap = _snapshot.value
                                if (!pausedFlag.get() &&
                                    pendingSeek.get() == null &&
                                    !seekExecutionInFlight.get() &&
                                    epochCounter.get() == eofEpoch &&
                                    currentSnap.status != PlaybackPipelineStatus.ENDED
                                ) {
                                    val ticks = videoEofDrainTicks.incrementAndGet()
                                    if (PlaybackPipelineTransitionPolicy.shouldEnterNaturalEndAfterVideoEof(
                                            selectedAudioStreamIndex = currentSnap.selectedAudioStreamIndex,
                                            audioEofReached = audioEofReached.get(),
                                            audioClockUs = audioOutput.currentClockUs(),
                                            durationUs = currentSnap.durationUs,
                                            videoEofDrainTicks = ticks
                                        )
                                    ) {
                                        enterEndedState(PlaybackEndReason.NATURAL_COMPLETION)
                                        delay(50L)
                                        continue
                                    }
                                }
                                delay(50L)
                            } else if (videoDecoder.lastOutputCode < 0 &&
                                videoDecoder.lastOutputCode != MediaCodec.INFO_TRY_AGAIN_LATER
                            ) {
                                delay(4L)
                            }
                        }
                        VideoDrainKind.RENDERED -> {
                            val renderedPts = result.ptsUs
                            val renderedEpoch = result.epoch
                            if (renderedEpoch < epochCounter.get() || pendingSeek.get() != null || seekExecutionInFlight.get()) {
                                continue
                            }
                            lastVideoFrameRenderedMs.set(System.currentTimeMillis())
                            val readRate = meteredByteSource?.bytesPerSecond()
                            val pendingReadSec = meteredByteSource?.pendingReadSeconds() ?: 0.0
                            val pausedSettlement = synchronized(seekStateLock) {
                                val settlement = pausedSeekTracker.settleRenderedFrame(
                                    renderedEpoch = renderedEpoch,
                                    currentEpoch = epochCounter.get(),
                                    hasPendingSeek = pendingSeek.get() != null || seekExecutionInFlight.get(),
                                    isPaused = pausedFlag.get()
                                )
                                if (settlement.settled) {
                                    settledSeekEpoch.set(renderedEpoch)
                                    lastSnapshotPublishNanos.set(System.nanoTime())
                                    updateSnapshot {
                                        it.copy(
                                            positionUs = if (settlement.internalRefresh) {
                                                it.positionUs
                                            } else if (settlement.targetUs != Long.MIN_VALUE) {
                                                settlement.targetUs
                                            } else {
                                                renderedPts
                                            },
                                            audioClockUs = if (settlement.internalRefresh) it.audioClockUs else renderedPts,
                                            displayedPtsUs = renderedPts,
                                            decodedVideoFrames = videoDecoder.decodedFrameCount,
                                            droppedVideoFrames = videoDecoder.droppedFrameCount,
                                            deliveryLagMs = 0L,
                                            activeVideoCodec = videoDecoder.currentCodecName().ifBlank { it.activeVideoCodec },
                                            readVideoPackets = readVideoPacketsCount.get(),
                                            queuedVideoPackets = videoDecoder.currentQueuedCount(),
                                            lastVideoPacketStatus = lastVideoPacketStatusRef.get().ifEmpty { it.lastVideoPacketStatus },
                                            lastCodecOutputCode = videoDecoder.lastOutputCode,
                                            isOpening = false,
                                            isSeekInProgress = false,
                                            isStarved = false,
                                            sourceReadBytesPerSecond = readRate,
                                            sourceReadPendingSeconds = pendingReadSec
                                        )
                                    }
                                }
                                settlement
                            }
                            if (pausedSettlement.settled) {
                                audioOutput.flushForSeek(
                                    renderedPts.coerceAtLeast(0L),
                                    keepPaused = true,
                                    epoch = renderedEpoch
                                )
                                continue
                            }
                            if (pendingSeek.get() != null || seekExecutionInFlight.get() || epochCounter.get() != renderedEpoch) {
                                continue
                            }
                            val isFirstFrame = prevDecoded == 0L && videoDecoder.decodedFrameCount == 1L
                            if (isFirstFrame) {
                                val clk = audioOutput.currentClockUs()
                                if (kotlin.math.abs(clk - renderedPts) > 250_000L) {
                                    audioOutput.flushForSeek(renderedPts, keepPaused = pausedFlag.get(), epoch = renderedEpoch)
                                }
                            } else if (seekingImmediate && !pausedFlag.get()) {
                                val clk = audioOutput.currentClockUs()
                                if (kotlin.math.abs(clk - renderedPts) > 250_000L) {
                                    audioOutput.anchorClockIfUnanchored(
                                        positionUs = renderedPts,
                                        keepPaused = false,
                                        epoch = renderedEpoch
                                    )
                                }
                            }
                            var consumedStepCredit = false
                            if (stepFrameCredit.get() > 0L) {
                                stepFrameCredit.decrementAndGet()
                                consumedStepCredit = true
                            }
                            if (pendingSeek.get() == null && epochCounter.get() == renderedEpoch) {
                                val clockUs = audioOutput.currentClockUs()
                                val lagMs = ((clockUs - renderedPts) / 1000L).coerceAtLeast(0L)
                                val snapNow = _snapshot.value
                                val nowNs = System.nanoTime()
                                val pendingReadSec = meteredByteSource?.pendingReadSeconds() ?: 0.0
                                val nowMs = System.currentTimeMillis()
                                val lastFrameMs = lastVideoFrameRenderedMs.get()
                                val sinceLastFrameMs = if (lastFrameMs > 0L) (nowMs - lastFrameMs).coerceAtLeast(0L) else 0L
                                val liveDecoded = videoDecoder.decodedFrameCount
                                val shouldClearStarved = snapNow.isStarved &&
                                    PlaybackPipelineTransitionPolicy.shouldExitStarved(
                                        status = snapNow.status,
                                        isPaused = pausedFlag.get(),
                                        deliveryLagMs = lagMs,
                                        pendingReadSeconds = pendingReadSec,
                                        hasVideo = snapNow.metadata.width > 0,
                                        decodedVideoFrames = liveDecoded,
                                        starvedBaselineDecodedFrames = starvedBaselineDecodedFrames.get(),
                                        millisSinceLastVideoFrame = sinceLastFrameMs
                                    )
                                val isStateTransition = isFirstFrame ||
                                    snapNow.isOpening ||
                                    snapNow.isSeekInProgress ||
                                    shouldClearStarved ||
                                    consumedStepCredit ||
                                    pausedFlag.get()
                                val throttleElapsed = nowNs - lastSnapshotPublishNanos.get() >= SNAPSHOT_PUBLISH_INTERVAL_NS
                                if (isStateTransition || throttleElapsed) {
                                    val readRate = meteredByteSource?.bytesPerSecond()
                                    if (shouldClearStarved) {
                                        starvedBaselineDecodedFrames.set(0L)
                                    }
                                    synchronized(seekStateLock) {
                                        if (pendingSeek.get() == null && epochCounter.get() == renderedEpoch) {
                                            settledSeekEpoch.set(renderedEpoch)
                                            lastSnapshotPublishNanos.set(nowNs)
                                            updateSnapshot {
                                                val nextStatus = if (shouldClearStarved && it.status == PlaybackPipelineStatus.STARVED && !pausedFlag.get()) {
                                                    PlaybackPipelineStatus.RUNNING
                                                } else {
                                                    it.status
                                                }
                                                it.copy(
                                                    status = nextStatus,
                                                    positionUs = clockUs.coerceAtLeast(renderedPts),
                                                    audioClockUs = clockUs,
                                                    displayedPtsUs = renderedPts,
                                                    decodedVideoFrames = videoDecoder.decodedFrameCount,
                                                    droppedVideoFrames = videoDecoder.droppedFrameCount,
                                                    deliveryLagMs = lagMs,
                                                    activeVideoCodec = videoDecoder.currentCodecName().ifBlank { it.activeVideoCodec },
                                                    readVideoPackets = readVideoPacketsCount.get(),
                                                    queuedVideoPackets = videoDecoder.currentQueuedCount(),
                                                    lastVideoPacketStatus = lastVideoPacketStatusRef.get().ifEmpty { it.lastVideoPacketStatus },
                                                    lastCodecOutputCode = videoDecoder.lastOutputCode,
                                                    isOpening = false,
                                                    isSeekInProgress = false,
                                                    isStarved = if (shouldClearStarved) false else it.isStarved,
                                                    sourceReadBytesPerSecond = readRate,
                                                    sourceReadPendingSeconds = pendingReadSec
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                runCatching { Log.e("EnchronPlayback", "videoDrainJob failed: ${t.message}", t) }
            }
        }

        watchdogJob = scope.launch {
            while (isActive && ffmpegSession === session) {
                delay(250L)
                val metered = meteredByteSource
                val readRate = metered?.bytesPerSecond()
                val pendingReadSec = metered?.pendingReadSeconds() ?: 0.0
                if (metered != null) {
                    updateSnapshot {
                        it.copy(
                            sourceReadBytesPerSecond = readRate,
                            sourceReadPendingSeconds = pendingReadSec
                        )
                    }
                }
                val snap = _snapshot.value
                if (snap.status == PlaybackPipelineStatus.ENDED ||
                    snap.status == PlaybackPipelineStatus.STOPPED ||
                    snap.status == PlaybackPipelineStatus.FAILED
                ) {
                    continue
                }
                val nowMs = System.currentTimeMillis()
                val lastFrameMs = lastVideoFrameRenderedMs.get()
                val sinceLastFrameMs = if (lastFrameMs > 0L) (nowMs - lastFrameMs).coerceAtLeast(0L) else 0L
                val liveDecodedFrames = videoDecoder.decodedFrameCount
                val hasVideo = snap.metadata.width > 0
                if (!snap.isStarved) {
                    val enterStarved = PlaybackPipelineTransitionPolicy.shouldEnterStarved(
                        status = snap.status,
                        isPaused = pausedFlag.get(),
                        isOpening = snap.isOpening,
                        isSeekInProgress = snap.isSeekInProgress,
                        deliveryLagMs = snap.deliveryLagMs,
                        pendingReadSeconds = pendingReadSec,
                        hasVideo = hasVideo,
                        decodedVideoFrames = liveDecodedFrames,
                        millisSinceLastVideoFrame = sinceLastFrameMs
                    )
                    if (enterStarved) {
                        starvedBaselineDecodedFrames.set(liveDecodedFrames)
                        updateSnapshot {
                            if (it.status == PlaybackPipelineStatus.RUNNING &&
                                !pausedFlag.get() &&
                                !it.isOpening &&
                                !it.isSeekInProgress
                            ) {
                                it.copy(status = PlaybackPipelineStatus.STARVED, isStarved = true)
                            } else {
                                it
                            }
                        }
                    }
                } else if (snap.status == PlaybackPipelineStatus.STARVED) {
                    val exitStarved = PlaybackPipelineTransitionPolicy.shouldExitStarved(
                        status = snap.status,
                        isPaused = pausedFlag.get(),
                        deliveryLagMs = snap.deliveryLagMs,
                        pendingReadSeconds = pendingReadSec,
                        hasVideo = hasVideo,
                        decodedVideoFrames = liveDecodedFrames,
                        starvedBaselineDecodedFrames = starvedBaselineDecodedFrames.get(),
                        millisSinceLastVideoFrame = sinceLastFrameMs
                    )
                    if (exitStarved) {
                        starvedBaselineDecodedFrames.set(0L)
                        updateSnapshot {
                            if (it.status == PlaybackPipelineStatus.STARVED && !pausedFlag.get()) {
                                it.copy(status = PlaybackPipelineStatus.RUNNING, isStarved = false)
                            } else {
                                it
                            }
                        }
                    }
                }
                if (snap.status != PlaybackPipelineStatus.RUNNING || liveDecodedFrames > 0L) continue
                if (pausedFlag.get()) {
                    firstFrameDeadlineMs.set(nowMs + FIRST_FRAME_TIMEOUT_MS)
                    continue
                }
                if (snap.metadata.width <= 0) continue
                if (nowMs < firstFrameDeadlineMs.get()) continue
                if (!videoDecoder.isConfigured() || activeSurface == null) {
                    failPipeline(
                        PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                        "No video render surface attached within ${FIRST_FRAME_TIMEOUT_MS / 1000}s"
                    )
                    break
                }
                if (videoDecoder.currentQueuedCount() <= 0L) continue
                val activeCodec = videoDecoder.currentCodecName().ifBlank { snap.activeVideoCodec }.ifBlank { "unknown" }
                failPipeline(
                    PlaybackFailureKind.VIDEO_DECODER_STALLED,
                    "Video decoder $activeCodec produced no frame within ${FIRST_FRAME_TIMEOUT_MS / 1000}s at ${snap.metadata.width}x${snap.metadata.height}"
                )
                break
            }
        }

        audioJob = scope.launch {
            val pcmBuf = ByteBuffer.allocateDirect(256 * 1024)
            while (isActive && ffmpegSession === session) {
                if (pendingSeek.get() != null) {
                    delay(10L)
                    continue
                }
                if (pausedFlag.get() || _snapshot.value.selectedAudioStreamIndex < 0 ||
                    (activeSurface == null && _snapshot.value.metadata.width > 0)
                ) {
                    delay(20L)
                    continue
                }
                val frame = session.decodeAudioFrame(pcmBuf)
                if (frame.status == NativePacketStatus.SAMPLE && frame.byteCount > 0) {
                    if (pendingSeek.get() == null && frame.epoch >= epochCounter.get()) {
                        audioOutput.writeFloatPcm(pcmBuf, frame.byteCount, frame.ptsUs, frame.epoch)
                    }
                } else if (frame.status == NativePacketStatus.EOF) {
                    audioEofReached.set(true)
                    val snapNow = _snapshot.value
                    if (snapNow.metadata.width <= 0 &&
                        !pausedFlag.get() &&
                        pendingSeek.get() == null &&
                        snapNow.status != PlaybackPipelineStatus.ENDED
                    ) {
                        enterEndedState(PlaybackEndReason.NATURAL_COMPLETION)
                    }
                    delay(50L)
                } else {
                    delay(15L)
                }
            }
        }

        subtitleJob = scope.launch {
            var subBuf = ByteBuffer.allocateDirect(512 * 1024)
            while (isActive && ffmpegSession === session) {
                if (_snapshot.value.selectedSubtitleStreamIndex >= 0) {
                    var drained = 0
                    while (drained < 32 && isActive && ffmpegSession === session) {
                        val pkt = session.pollSubtitlePacket(subBuf)
                        if (pkt.status == NativePacketStatus.BUFFER_TOO_SMALL && pkt.size > 0) {
                            subBuf = ByteBuffer.allocateDirect(pkt.size + 65536)
                            continue
                        }
                        if (pkt.status == NativePacketStatus.SAMPLE && pkt.size > 0) {
                            val copy = ByteArray(pkt.size)
                            val dup = subBuf.duplicate()
                            dup.position(0)
                            dup.get(copy)
                            subtitleScheduler.ingestPacket(copy, pkt.ptsUs, pkt.durationUs)
                            drained++
                        } else {
                            break
                        }
                    }
                }
                val clockMs = audioOutput.currentClockUs() / 1000L
                val frame = subtitleScheduler.evaluateAt(clockMs)
                if (frame != _subtitleFrame.value) {
                    _subtitleFrame.value = frame
                }
                val outcome = subtitleScheduler.outcome()
                if (outcome != _snapshot.value.subtitleOutcome || (frame?.changeId ?: 0L) != _snapshot.value.activeSubtitleChangeId) {
                    updateSnapshot {
                        it.copy(
                            subtitleOutcome = outcome,
                            activeSubtitleChangeId = frame?.changeId ?: it.activeSubtitleChangeId
                        )
                    }
                }
                delay(SubtitleOutcomeStateMachine.EVALUATION_BEAT_MS)
            }
        }
    }

    private fun resolvedVideoBitDepth(bitsPerSample: Int, picture: VideoPictureFormat): Int {
        if (bitsPerSample >= 10) return bitsPerSample
        if (picture.isHdr) return 10
        return 8
    }

    private fun displaySupportsHdr(): Boolean {
        val ctx = containerContext ?: return false
        return runCatching {
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return@runCatching false
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return@runCatching false
            display.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true
        }.getOrDefault(false)
    }

    private fun shouldRequestSdrToneMapping(bitDepth: Int, picture: VideoPictureFormat): Boolean {
        if (bitDepth <= 8 && !picture.isHdr) return false
        return !displaySupportsHdr()
    }

    private fun failOpen(message: String): Boolean {
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.FAILED,
                endReason = null,
                isOpening = false,
                isSeekInProgress = false,
                isStarved = false,
                lastError = message
            )
        }
        return false
    }

    private fun failPipeline(kind: PlaybackFailureKind, message: String) {
        if (_snapshot.value.failureKind != PlaybackFailureKind.NONE) return
        pausedFlag.set(true)
        synchronized(seekStateLock) {
            pendingSeek.set(null)
            seekExecutionInFlight.set(false)
            pausedSeekTracker.clear()
            settledSeekEpoch.set(epochCounter.get())
        }
        audioOutput.pause()
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.FAILED,
                failureKind = kind,
                endReason = null,
                isOpening = false,
                isSeekInProgress = false,
                isStarved = false,
                lastError = message
            )
        }
    }

    private inline fun updateSnapshot(transform: (PlaybackPipelineSnapshot) -> PlaybackPipelineSnapshot) {
        _snapshot.update(transform)
    }
}
