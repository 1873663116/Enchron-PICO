package com.xiongzhipeng.enchron.playbackcore

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.Log
import android.view.Display
import android.view.Surface
import com.pico.spatial.core.ecs.Entity
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.nativemedia.NativeBluRayPlaylistReader
import com.xiongzhipeng.enchron.nativemedia.NativeByteSourceCallback
import com.xiongzhipeng.enchron.nativemedia.NativeFfmpegSession
import com.xiongzhipeng.enchron.nativemedia.NativeMediaProbe
import com.xiongzhipeng.enchron.nativemedia.NativePacketStatus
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class PlaybackSessionController(
    private val containerContext: Context? = null
) : AutoCloseable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ownershipMachine = SpatialSurfaceOwnershipMachine()
    private val videoDecoder = MediaCodecVideoDecoder(ownershipMachine)
    private val audioOutput = AudioTrackClockOutput()
    private val subtitleScheduler = SubtitleTrackScheduler()

    private val _snapshot = MutableStateFlow(PlaybackPipelineSnapshot())
    val snapshot: StateFlow<PlaybackPipelineSnapshot> = _snapshot.asStateFlow()

    private val _subtitleFrame = MutableStateFlow<SubtitleOverlayFrame?>(null)
    val subtitleFrame: StateFlow<SubtitleOverlayFrame?> = _subtitleFrame.asStateFlow()

    private val epochCounter = AtomicLong(1L)
    private val pausedFlag = AtomicBoolean(true)
    private val stepFrameCredit = AtomicLong(0L)

    @Volatile
    private var ffmpegSession: NativeFfmpegSession? = null

    @Volatile
    private var bluRayReader: NativeBluRayPlaylistReader? = null

    @Volatile
    private var activeByteSource: MediaByteSource? = null

    @Volatile
    private var currentProbe: NativeMediaProbe? = null

    @Volatile
    private var activeSurface: Surface? = null

    @Volatile
    private var activeSurfaceOwner: SurfaceOwnerKind = SurfaceOwnerKind.NONE

    @Volatile
    private var audioStreamToken: Long = 0L

    @Volatile
    private var subtitleStreamToken: Long = 0L

    @Volatile
    private var latestKeyframeBytes: ByteArray? = null

    @Volatile
    private var latestVideoAnnexBCsd: ByteArray? = null

    private var videoJob: Job? = null
    private var audioJob: Job? = null
    private var subtitleJob: Job? = null
    private var watchdogJob: Job? = null
    private val firstFrameDeadlineMs = AtomicLong(0L)

    private companion object {
        const val FIRST_FRAME_TIMEOUT_MS = 20_000L
        const val MAX_CACHED_KEYFRAME_BYTES = 4 * 1024 * 1024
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
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.PREPARING, lastError = null) }
        val session = NativeFfmpegSession.openPath(path) ?: return failOpen("Failed to open path: $path")
        return finishOpen(session, path, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openFd(fd: Int, declaredLength: Long, sourceId: String, autoPlay: Boolean = true, startPositionUs: Long = 0L): Boolean {
        stop()
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.PREPARING, lastError = null) }
        val session = NativeFfmpegSession.openFd(fd, declaredLength) ?: return failOpen("Failed to open fd for $sourceId")
        return finishOpen(session, sourceId, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openByteSource(source: MediaByteSource, autoPlay: Boolean = true, startPositionUs: Long = 0L): Boolean {
        stop()
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.PREPARING, lastError = null) }
        activeByteSource = source
        val callback = object : NativeByteSourceCallback {
            private val cancelled = AtomicBoolean(false)
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int {
                return runCatching { source.readAt(offset, buffer, 0, length) }.getOrDefault(-1)
            }
            override fun isCancelled(): Boolean = cancelled.get()
        }
        val session = NativeFfmpegSession.openByteSource(callback, source.declaredLength ?: -1L)
            ?: return failOpen("Failed to open byte source: ${source.identifier}")
        return finishOpen(session, source.identifier, autoPlay, startPositionUs, bluRayPlaylistId = null)
    }

    fun openBluRayPath(
        path: String,
        playlistId: Int? = null,
        autoPlay: Boolean = true,
        startPositionUs: Long = 0L
    ): Boolean {
        stop()
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.PREPARING, lastError = null) }
        val catalog = NativeBluRayPlaylistReader.inspectCatalogPath(path)
        val chosenPlaylist = playlistId ?: catalog.mainTitle?.playlistId
            ?: return failOpen("No playable Blu-ray playlist found in $path")
        val reader = NativeBluRayPlaylistReader.openPath(path, chosenPlaylist)
            ?: return failOpen("Failed to open Blu-ray playlist $chosenPlaylist")
        bluRayReader = reader
        val callback = object : NativeByteSourceCallback {
            override fun readAt(offset: Long, buffer: ByteArray, length: Int): Int = reader.readAt(offset, buffer, length)
            override fun isCancelled(): Boolean = false
        }
        val session = NativeFfmpegSession.openByteSource(callback, reader.byteSize)
            ?: return failOpen("Failed to demux Blu-ray playlist $chosenPlaylist")
        return finishOpen(session, "$path#playlist=$chosenPlaylist", autoPlay, startPositionUs, bluRayPlaylistId = chosenPlaylist)
    }

    fun attachOutputSurface(owner: SurfaceOwnerKind, surface: Surface) {
        if (activeSurface === surface && activeSurfaceOwner == owner && videoDecoder.isConfigured()) {
            return
        }
        activeSurface = surface
        activeSurfaceOwner = owner
        val probe = currentProbe
        val session = ffmpegSession
        if (probe != null && session != null && probe.defaultVideoStreamIndex >= 0) {
            val vStream = probe.streams.firstOrNull { it.index == probe.defaultVideoStreamIndex }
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
                }
                audioOutput.flushForSeek(_snapshot.value.positionUs, keepPaused = pausedFlag.get())
            } else {
                videoDecoder.switchSurface(owner, surface)
            }
        }
        updateSnapshot {
            it.copy(
                surfaceOwner = ownershipMachine.currentState().activeOwner,
                surfaceSwitchFallbackCount = ownershipMachine.currentState().fallbackCount
            )
        }
    }

    fun detachOutputSurface(owner: SurfaceOwnerKind, surface: Surface? = null) {
        if (activeSurfaceOwner != owner) {
            return
        }
        if (surface != null && activeSurface != null && activeSurface !== surface) {
            return
        }
        activeSurface = null
        activeSurfaceOwner = SurfaceOwnerKind.NONE
        videoDecoder.detachSurface(owner, surface)
        updateSnapshot {
            it.copy(
                surfaceOwner = ownershipMachine.currentState().activeOwner,
                surfaceSwitchFallbackCount = ownershipMachine.currentState().fallbackCount
            )
        }
    }

    fun attachSpatialAudioTarget(entity: Entity?) {
        audioOutput.attachSpatialTarget(entity, containerContext)
    }

    fun play() {
        pausedFlag.set(false)
        audioOutput.play()
        updateSnapshot {
            if (it.status == PlaybackPipelineStatus.PAUSED || it.status == PlaybackPipelineStatus.PREPARING) {
                it.copy(status = PlaybackPipelineStatus.RUNNING)
            } else {
                it
            }
        }
    }

    fun pause() {
        pausedFlag.set(true)
        audioOutput.pause()
        updateSnapshot {
            if (it.status == PlaybackPipelineStatus.RUNNING) {
                it.copy(status = PlaybackPipelineStatus.PAUSED)
            } else {
                it
            }
        }
    }

    fun togglePlayPause() {
        if (pausedFlag.get()) play() else pause()
    }

    fun seek(targetUs: Long): Boolean {
        val session = ffmpegSession ?: return false
        val durationUs = _snapshot.value.durationUs
        val clamped = if (durationUs > 0L) {
            targetUs.coerceIn(0L, durationUs)
        } else {
            targetUs.coerceAtLeast(0L)
        }
        val nextEpoch = epochCounter.incrementAndGet()
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.FLUSHING, epoch = nextEpoch) }
        val ok = session.seek(clamped, nextEpoch)
        videoDecoder.flushForSeek(nextEpoch)
        audioOutput.flushForSeek(clamped, keepPaused = pausedFlag.get())
        subtitleScheduler.flushForSeek()
        _subtitleFrame.value = null
        updateSnapshot {
            it.copy(
                epoch = nextEpoch,
                positionUs = clamped,
                audioClockUs = clamped,
                status = if (pausedFlag.get()) PlaybackPipelineStatus.PAUSED else PlaybackPipelineStatus.RUNNING
            )
        }
        return ok
    }

    fun stepFrames(deltaFrames: Int) {
        if (deltaFrames == 0) return
        pause()
        val fps = _snapshot.value.metadata.fps.takeIf { it > 1.0 } ?: 24.0
        if (deltaFrames > 0) {
            stepFrameCredit.addAndGet(deltaFrames.toLong())
        } else {
            val frameUs = (1_000_000.0 / fps).toLong()
            val target = (_snapshot.value.positionUs + deltaFrames * frameUs).coerceAtLeast(0L)
            seek(target)
            stepFrameCredit.set(1L)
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
        audioOutput.configure(info.sampleRate, info.channels, containerContext = containerContext)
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
        pausedFlag.set(true)
        latestKeyframeBytes = null
        latestVideoAnnexBCsd = null
        videoJob?.cancel()
        audioJob?.cancel()
        subtitleJob?.cancel()
        watchdogJob?.cancel()
        videoJob = null
        audioJob = null
        subtitleJob = null
        watchdogJob = null
        firstFrameDeadlineMs.set(0L)
        videoDecoder.releaseCodec()
        ffmpegSession?.interrupt()
        ffmpegSession?.close()
        ffmpegSession = null
        bluRayReader?.setInterrupted(true)
        bluRayReader?.close()
        bluRayReader = null
        activeByteSource?.cancel()
        runCatching { activeByteSource?.close() }
        activeByteSource = null
        audioOutput.pause()
        subtitleScheduler.clearSelection()
        _subtitleFrame.value = null
        externalSubtitles.clear()
        currentProbe = null
        audioStreamToken = 0L
        subtitleStreamToken = 0L
        updateSnapshot {
            it.copy(
                status = PlaybackPipelineStatus.STOPPED,
                subtitleOutcome = SubtitleTrackOutcome.NOT_SELECTED,
                activeSubtitleChangeId = 0L,
                failureKind = PlaybackFailureKind.NONE
            )
        }
    }

    override fun close() {
        stop()
        videoDecoder.close()
        audioOutput.close()
        subtitleScheduler.close()
        scope.cancel()
    }

    private fun finishOpen(
        session: NativeFfmpegSession,
        sourceId: String,
        autoPlay: Boolean,
        startPositionUs: Long,
        bluRayPlaylistId: Int?
    ): Boolean {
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
        epochCounter.set(epoch)
        if (vStream != null) {
            session.selectVideoStream(vStream.index)
            val annexBCsd = session.getVideoAnnexBCsd()
            latestVideoAnnexBCsd = annexBCsd?.copyOf()
            latestKeyframeBytes = null
            val surface = activeSurface
            if (surface != null) {
                val bitDepth = resolvedVideoBitDepth(vStream.bitsPerSample, picture)
                val configured = videoDecoder.configure(
                    codecName = vStream.codecName,
                    videoWidth = vStream.width,
                    videoHeight = vStream.height,
                    annexBCsd = annexBCsd,
                    outputSurface = surface,
                    owner = activeSurfaceOwner,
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

        val defaultAudio = audioTracks.firstOrNull { it.isDefault } ?: audioTracks.firstOrNull()
        var chosenAudio = -1
        if (defaultAudio != null) {
            val token = session.selectAudioStream(defaultAudio.streamIndex, maxChannels = 8, minPtsUs = -1L)
            if (token != 0L) {
                audioStreamToken = token
                chosenAudio = defaultAudio.streamIndex
                val info = session.audioOutputInfo()
                audioOutput.configure(info.sampleRate, info.channels, containerContext = containerContext)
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
                lastError = null
            )
        }

        firstFrameDeadlineMs.set(System.currentTimeMillis() + FIRST_FRAME_TIMEOUT_MS)
        startPumpLoops(session)
        return true
    }

    private fun startPumpLoops(session: NativeFfmpegSession) {
        videoJob = scope.launch {
            var directBuf = ByteBuffer.allocateDirect(2 * 1024 * 1024)
            var readCount = 0L
            try {
                while (isActive && ffmpegSession === session) {
                    if (pausedFlag.get() && stepFrameCredit.get() <= 0L) {
                        delay(16L)
                        continue
                    }
                    if (activeSurface == null || !videoDecoder.isConfigured()) {
                        delay(16L)
                        continue
                    }
                    val meta = session.readVideoPacket(directBuf)
                    readCount++
                    updateSnapshot {
                        it.copy(
                            activeVideoCodec = videoDecoder.currentCodecName(),
                            readVideoPackets = readCount,
                            queuedVideoPackets = videoDecoder.currentQueuedCount(),
                            lastVideoPacketStatus = meta.status.name,
                            lastCodecOutputCode = videoDecoder.lastOutputCode
                        )
                    }
                    if (meta.status == NativePacketStatus.BUFFER_TOO_SMALL && meta.size > 0) {
                        directBuf = ByteBuffer.allocateDirect(meta.size + 65536)
                        continue
                    }
                    if (meta.status == NativePacketStatus.EOF) {
                        drainAllReadyVideoFrames()
                        if (!pausedFlag.get()) {
                            delay(50L)
                        }
                        continue
                    }
                    if (meta.status != NativePacketStatus.SAMPLE) {
                        drainAllReadyVideoFrames()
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
                    if (VideoPacketDeliveryPolicy.shouldPaceVideoPacket(
                            decodedFrameCount = videoDecoder.decodedFrameCount,
                            isPaused = pausedFlag.get(),
                            stepFrameCredit = stepFrameCredit.get()
                        )
                    ) {
                        var paceLoops = 0
                        while (paceLoops < 80 && isActive && ffmpegSession === session && !pausedFlag.get()) {
                            drainAllReadyVideoFrames()
                            val leadUs = meta.ptsUs - audioOutput.currentClockUs()
                            if (leadUs <= 200_000L) {
                                break
                            }
                            delay(((leadUs - 160_000L) / 1000L).coerceIn(2L, 12L))
                            paceLoops++
                        }
                    }
                    while (isActive && ffmpegSession === session) {
                        if (pausedFlag.get() && stepFrameCredit.get() <= 0L) {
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
                        drainAllReadyVideoFrames()
                        if (outcome == VideoQueueOutcome.QUEUED) {
                            updateSnapshot {
                                it.copy(
                                    activeVideoCodec = videoDecoder.currentCodecName(),
                                    queuedVideoPackets = videoDecoder.currentQueuedCount(),
                                    lastCodecOutputCode = videoDecoder.lastOutputCode
                                )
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
                Log.e("EnchronPlayback", "videoJob failed: ${t.message}", t)
            }
        }

        watchdogJob = scope.launch {
            while (isActive && ffmpegSession === session) {
                delay(250L)
                val snap = _snapshot.value
                if (snap.status != PlaybackPipelineStatus.RUNNING || snap.decodedVideoFrames > 0L) continue
                if (pausedFlag.get()) {
                    firstFrameDeadlineMs.set(System.currentTimeMillis() + FIRST_FRAME_TIMEOUT_MS)
                    continue
                }
                if (snap.metadata.width <= 0) continue
                if (System.currentTimeMillis() < firstFrameDeadlineMs.get()) continue
                if (!videoDecoder.isConfigured() || activeSurface == null) {
                    failPipeline(
                        PlaybackFailureKind.VIDEO_DECODER_UNAVAILABLE,
                        "No video render surface attached within ${FIRST_FRAME_TIMEOUT_MS / 1000}s"
                    )
                    break
                }
                if (snap.queuedVideoPackets <= 0L) continue
                failPipeline(
                    PlaybackFailureKind.VIDEO_DECODER_STALLED,
                    "Video decoder ${snap.activeVideoCodec.ifBlank { "unknown" }} produced no frame within ${FIRST_FRAME_TIMEOUT_MS / 1000}s at ${snap.metadata.width}x${snap.metadata.height}"
                )
                break
            }
        }

        audioJob = scope.launch {
            val pcmBuf = ByteBuffer.allocateDirect(256 * 1024)
            while (isActive && ffmpegSession === session) {
                if (pausedFlag.get() || _snapshot.value.selectedAudioStreamIndex < 0 ||
                    (activeSurface == null && _snapshot.value.metadata.width > 0)
                ) {
                    delay(20L)
                    continue
                }
                val frame = session.decodeAudioFrame(pcmBuf)
                if (frame.status == NativePacketStatus.SAMPLE && frame.byteCount > 0) {
                    audioOutput.writeFloatPcm(pcmBuf, frame.byteCount, frame.ptsUs)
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

    private fun drainAllReadyVideoFrames() {
        var drained = 0
        while (drained < 8) {
            val prevDecoded = videoDecoder.decodedFrameCount
            val renderedPts = videoDecoder.drainOutput(
                audioClockUs = audioOutput.currentClockUs(),
                isPaused = pausedFlag.get()
            ) ?: break
            drained++
            if (prevDecoded == 0L && videoDecoder.decodedFrameCount == 1L) {
                val clk = audioOutput.currentClockUs()
                if (kotlin.math.abs(clk - renderedPts) > 250_000L) {
                    audioOutput.flushForSeek(renderedPts, keepPaused = pausedFlag.get())
                }
            }
            if (stepFrameCredit.get() > 0L) {
                stepFrameCredit.decrementAndGet()
            }
            val clockUs = audioOutput.currentClockUs()
            val lagMs = ((clockUs - renderedPts) / 1000L).coerceAtLeast(0L)
            updateSnapshot {
                it.copy(
                    positionUs = clockUs.coerceAtLeast(renderedPts),
                    audioClockUs = clockUs,
                    displayedPtsUs = renderedPts,
                    decodedVideoFrames = videoDecoder.decodedFrameCount,
                    droppedVideoFrames = videoDecoder.droppedFrameCount,
                    deliveryLagMs = lagMs
                )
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
        updateSnapshot { it.copy(status = PlaybackPipelineStatus.FAILED, lastError = message) }
        return false
    }

    private fun failPipeline(kind: PlaybackFailureKind, message: String) {
        if (_snapshot.value.failureKind != PlaybackFailureKind.NONE) return
        pausedFlag.set(true)
        audioOutput.pause()
        updateSnapshot {
            it.copy(status = PlaybackPipelineStatus.FAILED, failureKind = kind, lastError = message)
        }
    }

    private inline fun updateSnapshot(transform: (PlaybackPipelineSnapshot) -> PlaybackPipelineSnapshot) {
        _snapshot.value = transform(_snapshot.value)
    }
}
