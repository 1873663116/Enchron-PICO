package com.xiongzhipeng.enchron.playbackcore

import com.xiongzhipeng.enchron.nativemedia.NativeAssSubtitleRenderer
import com.xiongzhipeng.enchron.nativemedia.NativeBitmapSubtitleDecoder
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

class SubtitleOutcomeStateMachine {
    private var outcome: SubtitleTrackOutcome = SubtitleTrackOutcome.NOT_SELECTED
    private var selectedTrackId: String? = null
    private var lastEvaluationWallMs: Long = 0L

    @Synchronized
    fun currentOutcome(): SubtitleTrackOutcome = outcome

    @Synchronized
    fun selectTrack(trackId: String?, supported: Boolean): SubtitleTrackOutcome {
        selectedTrackId = trackId
        outcome = when {
            trackId == null -> SubtitleTrackOutcome.NOT_SELECTED
            !supported -> SubtitleTrackOutcome.UNSUPPORTED
            else -> SubtitleTrackOutcome.SELECTED
        }
        return outcome
    }

    @Synchronized
    fun onFrameEvaluated(
        producedPixels: Boolean,
        nowWallMs: Long,
        holdsUndecodablePackets: Boolean = false
    ): SubtitleTrackOutcome {
        lastEvaluationWallMs = nowWallMs
        if (selectedTrackId == null || outcome == SubtitleTrackOutcome.UNSUPPORTED || outcome == SubtitleTrackOutcome.RETIRED) {
            return outcome
        }
        if (producedPixels) {
            outcome = SubtitleTrackOutcome.PRODUCING
        } else if (outcome != SubtitleTrackOutcome.PRODUCING &&
            (holdsUndecodablePackets || outcome == SubtitleTrackOutcome.SELECTED)
        ) {
            outcome = SubtitleTrackOutcome.PRODUCED_NOTHING
        }
        return outcome
    }

    @Synchronized
    fun shouldReevaluate(nowWallMs: Long, minBeatMs: Long = EVALUATION_BEAT_MS): Boolean {
        return nowWallMs - lastEvaluationWallMs >= minBeatMs
    }

    @Synchronized
    fun retire(): SubtitleTrackOutcome {
        selectedTrackId = null
        outcome = SubtitleTrackOutcome.RETIRED
        return outcome
    }

    companion object {
        const val EVALUATION_BEAT_MS: Long = 100L
    }
}

class SubtitleTrackScheduler(
    private val canvasWidth: Int = 1280,
    private val canvasHeight: Int = 720
) : AutoCloseable {

    private val lock = Any()
    private val stateMachine = SubtitleOutcomeStateMachine()
    private val changeCounter = AtomicLong(0L)
    private var assRenderer: NativeAssSubtitleRenderer? = null
    private var bitmapDecoder: NativeBitmapSubtitleDecoder? = null
    private var isBitmapMode: Boolean = false
    private var isPlainTextPackets: Boolean = false
    private var rgbaBuffer: ByteBuffer = ByteBuffer.allocateDirect(canvasWidth * canvasHeight * 4)
    private var activeBitmapFrame: SubtitleOverlayFrame? = null
    private var lastEvaluatedFrame: SubtitleOverlayFrame? = null
    private var activeBitmapStartMs: Long = -1L
    private var activeBitmapEndMs: Long = -1L

    fun outcome(): SubtitleTrackOutcome = stateMachine.currentOutcome()

    fun configureAssTrack(
        trackId: String,
        headerBytes: ByteArray?,
        fonts: List<Pair<String, ByteArray>> = emptyList(),
        plainTextPackets: Boolean = false,
        extraFontDir: String? = null
    ): SubtitleTrackOutcome {
        synchronized(lock) {
            releaseRenderersLocked()
            isBitmapMode = false
            isPlainTextPackets = plainTextPackets
            val renderer = NativeAssSubtitleRenderer.create(canvasWidth, canvasHeight, headerBytes, extraFontDir)
            if (renderer == null) {
                return stateMachine.selectTrack(trackId, supported = false)
            }
            fonts.forEach { (name, data) -> renderer.addFont(name, data) }
            assRenderer = renderer
            return stateMachine.selectTrack(trackId, supported = true)
        }
    }

    fun configureExternalTrack(
        trackId: String,
        format: String,
        scriptBytes: ByteArray,
        extraFontDir: String? = null
    ): SubtitleTrackOutcome {
        synchronized(lock) {
            releaseRenderersLocked()
            isBitmapMode = false
            isPlainTextPackets = false
            val renderer = NativeAssSubtitleRenderer.create(canvasWidth, canvasHeight, null, extraFontDir)
                ?: return stateMachine.selectTrack(trackId, supported = false)
            renderer.loadExternalScript(format, scriptBytes)
            assRenderer = renderer
            return stateMachine.selectTrack(trackId, supported = true)
        }
    }

    fun configureBitmapTrack(
        trackId: String,
        codecId: Int,
        extradata: ByteArray?
    ): SubtitleTrackOutcome {
        synchronized(lock) {
            releaseRenderersLocked()
            isBitmapMode = true
            val decoder = NativeBitmapSubtitleDecoder.create(codecId, extradata, canvasWidth, canvasHeight)
                ?: return stateMachine.selectTrack(trackId, supported = false)
            bitmapDecoder = decoder
            return stateMachine.selectTrack(trackId, supported = true)
        }
    }

    fun clearSelection(): SubtitleTrackOutcome {
        synchronized(lock) {
            releaseRenderersLocked()
            return stateMachine.selectTrack(null, supported = true)
        }
    }

    fun flushForSeek() {
        synchronized(lock) {
            assRenderer?.flushEvents()
            activeBitmapFrame = null
            lastEvaluatedFrame = null
            activeBitmapStartMs = -1L
            activeBitmapEndMs = -1L
        }
    }

    fun ingestPacket(data: ByteArray, ptsUs: Long, durationUs: Long) {
        synchronized(lock) {
            if (isBitmapMode) {
                val decoder = bitmapDecoder ?: return
                val meta = decoder.decodePacket(data, ptsUs, durationUs, rgbaBuffer)
                if (meta.hasFrame) {
                    val bytes = ByteArray(canvasWidth * canvasHeight * 4)
                    val dup = rgbaBuffer.duplicate()
                    dup.position(0)
                    dup.get(bytes)
                    activeBitmapStartMs = meta.startMs
                    activeBitmapEndMs = meta.endMs
                    activeBitmapFrame = SubtitleOverlayFrame(
                        rgbaBytes = bytes,
                        canvasWidth = meta.canvasWidth,
                        canvasHeight = meta.canvasHeight,
                        contentX = meta.contentX,
                        contentY = meta.contentY,
                        contentWidth = meta.contentWidth,
                        contentHeight = meta.contentHeight,
                        changeId = changeCounter.incrementAndGet()
                    )
                } else if (meta.isClearEvent) {
                    activeBitmapFrame = null
                }
            } else {
                assRenderer?.ingestPacket(data, ptsUs, durationUs, isPlainTextPackets)
            }
        }
    }

    fun evaluateAt(playbackTimeMs: Long, nowWallMs: Long = System.currentTimeMillis()): SubtitleOverlayFrame? {
        synchronized(lock) {
            if (!stateMachine.shouldReevaluate(nowWallMs)) {
                return lastEvaluatedFrame
            }
            if (isBitmapMode) {
                val frame = activeBitmapFrame
                val visible = frame != null &&
                    (activeBitmapEndMs <= activeBitmapStartMs || playbackTimeMs in activeBitmapStartMs..activeBitmapEndMs)
                stateMachine.onFrameEvaluated(visible, nowWallMs)
                lastEvaluatedFrame = if (visible) frame else null
                return lastEvaluatedFrame
            }
            val renderer = assRenderer ?: return null
            val meta = renderer.renderFrame(playbackTimeMs, rgbaBuffer)
            if (!meta.hasFrame) {
                stateMachine.onFrameEvaluated(false, nowWallMs)
                lastEvaluatedFrame = null
                return null
            }
            val cached = lastEvaluatedFrame
            if (!meta.changed && cached != null) {
                stateMachine.onFrameEvaluated(true, nowWallMs)
                return cached
            }
            val bytes = ByteArray(canvasWidth * canvasHeight * 4)
            val dup = rgbaBuffer.duplicate()
            dup.position(0)
            dup.get(bytes)
            val id = changeCounter.incrementAndGet()
            stateMachine.onFrameEvaluated(true, nowWallMs)
            val rendered = SubtitleOverlayFrame(
                rgbaBytes = bytes,
                canvasWidth = meta.canvasWidth,
                canvasHeight = meta.canvasHeight,
                contentX = meta.contentX,
                contentY = meta.contentY,
                contentWidth = meta.contentWidth,
                contentHeight = meta.contentHeight,
                changeId = id
            )
            lastEvaluatedFrame = rendered
            return rendered
        }
    }

    private fun releaseRenderersLocked() {
        assRenderer?.close()
        assRenderer = null
        bitmapDecoder?.close()
        bitmapDecoder = null
        activeBitmapFrame = null
        lastEvaluatedFrame = null
        activeBitmapStartMs = -1L
        activeBitmapEndMs = -1L
    }

    override fun close() {
        synchronized(lock) {
            releaseRenderersLocked()
            stateMachine.retire()
        }
    }
}
