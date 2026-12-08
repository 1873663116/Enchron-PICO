package com.xiongzhipeng.enchron.mediasource

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

class SimulatedTestClock(
    initialStep: Double,
    private val stepTransform: ((calls: Int, step: Double) -> Double)? = null
) {
    private val lock = Any()
    private var value = 0.0
    private var step = initialStep
    private var calls = 0

    fun now(): Double = synchronized(lock) { value }

    fun setStep(next: Double) {
        synchronized(lock) { step = next }
    }

    fun advance() {
        synchronized(lock) {
            val delta = stepTransform?.invoke(calls, step) ?: step
            value += delta
            calls += 1
        }
    }
}

fun makeSimulatedPipeline(
    clock: SimulatedTestClock,
    configuration: MediaReadPipeline.Configuration = MediaReadPipeline.Configuration(),
    contentLength: Long = 512L * 1_024L * 1_024L,
    shouldAdvance: ((LongRange) -> Boolean)? = null
): MediaReadPipeline = MediaReadPipeline(
    configuration = configuration,
    contentLength = contentLength,
    clock = { clock.now() },
    backendRead = { range ->
        if (shouldAdvance?.invoke(range) != false) {
            clock.advance()
        }
        val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
        MediaByteRangeRead(ByteArray(count), null, true)
    }
)

class DomainByteRangeSource(
    private val data: ByteArray
) : MediaByteRangeSource {
    override val byteStreamAttributes: MediaByteStreamAttributes =
        MediaByteStreamAttributes(contentLength = data.size.toLong(), supportsSeeking = true, isLive = false)

    override suspend fun read(range: LongRange): MediaByteRangeRead {
        val count = data.size.toLong()
        val lower = min(max(0L, range.first), count)
        val upperExclusive = if (range.isEmpty()) lower else min(max(lower, range.last + 1L), count)
        return MediaByteRangeRead(
            data = data.copyOfRange(lower.toInt(), upperExclusive.toInt()),
            contentLength = count,
            supportsSeeking = true
        )
    }
}

data class ConformanceHttpObservation(
    val statusCode: Int,
    val contentRange: String?,
    val contentLength: Int?,
    val body: ByteArray
)

sealed interface ConformanceHttpRequest {
    data object Get : ConformanceHttpRequest
    data object Head : ConformanceHttpRequest
    data class Range(val value: String) : ConformanceHttpRequest
}

fun fetchByteRange(value: String, url: URI, timeoutSeconds: Long = 3L): Pair<Int, ByteArray> {
    val obs = sendConformanceRequest(ConformanceHttpRequest.Range(value), url, timeoutSeconds)
    return Pair(obs.statusCode, obs.body)
}

fun sendConformanceRequest(
    shape: ConformanceHttpRequest,
    url: URI,
    timeoutSeconds: Long = 3L
): ConformanceHttpObservation {
    val client = OkHttpClient.Builder()
        .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .writeTimeout(timeoutSeconds, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
        .build()
    try {
        val builder = Request.Builder().url(url.toString())
        when (shape) {
            ConformanceHttpRequest.Get -> builder.get()
            ConformanceHttpRequest.Head -> builder.head()
            is ConformanceHttpRequest.Range -> builder.get().header("Range", shape.value)
        }
        client.newCall(builder.build()).execute().use { resp ->
            val body = if (shape is ConformanceHttpRequest.Head) {
                ByteArray(0)
            } else {
                resp.body?.bytes() ?: ByteArray(0)
            }
            return ConformanceHttpObservation(
                statusCode = resp.code,
                contentRange = resp.header("Content-Range"),
                contentLength = resp.header("Content-Length")?.toIntOrNull(),
                body = body
            )
        }
    } finally {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
    }
}

enum class ConformanceSourceShape {
    KNOWN_LENGTH,
    UNKNOWN_LENGTH_SEEKABLE,
    ZERO_LENGTH_HINT,
    SMALL_LENGTH_HINT,
    LARGE_LENGTH_HINT,
    SEQUENTIAL;

    fun attributes(actualLength: Long): MediaByteStreamAttributes {
        val hinted = when (this) {
            KNOWN_LENGTH -> actualLength
            UNKNOWN_LENGTH_SEEKABLE, SEQUENTIAL -> null
            ZERO_LENGTH_HINT -> 0L
            SMALL_LENGTH_HINT -> 6L
            LARGE_LENGTH_HINT -> 14L
        }
        return MediaByteStreamAttributes(
            contentLength = hinted,
            supportsSeeking = this != SEQUENTIAL,
            isLive = this == SEQUENTIAL
        )
    }
}

sealed interface ConformanceSourceBehavior {
    data object Normal : ConformanceSourceBehavior
    data class LimitEveryRead(val limit: Int) : ConformanceSourceBehavior
    data class PadPastEnd(val padByte: Byte) : ConformanceSourceBehavior
    data class TruncateAndFail(val at: Long) : ConformanceSourceBehavior
}

class ConformanceByteRangeSource(
    payload: String = "0123456789",
    private val shape: ConformanceSourceShape = ConformanceSourceShape.KNOWN_LENGTH,
    announcedLength: Long? = null,
    private val behavior: ConformanceSourceBehavior = ConformanceSourceBehavior.Normal,
    private val customRead: (suspend (LongRange) -> MediaByteRangeRead)? = null
) : MediaByteRangeSource {
    class TruncationException : Exception("upstreamTruncated")

    private val payloadBytes = payload.toByteArray(Charsets.UTF_8)
    override val byteStreamAttributes: MediaByteStreamAttributes =
        shape.attributes(announcedLength ?: payloadBytes.size.toLong())

    private val lock = Any()
    private val ranges = ArrayList<LongRange>()

    val requestedRanges: List<LongRange>
        get() = synchronized(lock) { ranges.toList() }

    override suspend fun read(range: LongRange): MediaByteRangeRead {
        synchronized(lock) { ranges.add(range) }
        if (customRead != null) return customRead.invoke(range)
        if (behavior is ConformanceSourceBehavior.TruncateAndFail && range.first >= behavior.at) {
            throw TruncationException()
        }
        val actualUpper = payloadBytes.size.toLong()
        val readableUpper = if (behavior is ConformanceSourceBehavior.TruncateAndFail) {
            min(actualUpper, behavior.at)
        } else {
            actualUpper
        }
        val lower = min(max(0L, range.first), readableUpper)
        val requestedUpper = if (range.isEmpty()) lower else range.last + 1L
        var upper = min(max(lower, requestedUpper), readableUpper)
        if (behavior is ConformanceSourceBehavior.LimitEveryRead) {
            upper = min(upper, lower + behavior.limit.toLong())
        }
        var data = payloadBytes.copyOfRange(lower.toInt(), upper.toInt())
        val requestedCount = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
        if (behavior is ConformanceSourceBehavior.PadPastEnd && data.size < requestedCount) {
            val padded = ByteArray(requestedCount) { behavior.padByte }
            System.arraycopy(data, 0, padded, 0, data.size)
            data = padded
        }
        return MediaByteRangeRead(
            data = data,
            contentLength = if (shape == ConformanceSourceShape.SEQUENTIAL) null else actualUpper,
            supportsSeeking = shape != ConformanceSourceShape.SEQUENTIAL
        )
    }
}
