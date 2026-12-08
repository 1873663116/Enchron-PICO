package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

data class MediaByteRangeRead(
    val data: ByteArray,
    val contentLength: Long?,
    val supportsSeeking: Boolean
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaByteRangeRead) return false
        return data.contentEquals(other.data) &&
            contentLength == other.contentLength &&
            supportsSeeking == other.supportsSeeking
    }

    override fun hashCode(): Int {
        var result = data.contentHashCode()
        result = 31 * result + (contentLength?.hashCode() ?: 0)
        result = 31 * result + supportsSeeking.hashCode()
        return result
    }
}

class MediaServerByteSource(
    streamUrl: String,
    private val accessToken: String,
    private val kind: MediaServerKind = MediaServerKind.EMBY,
    contentLength: Long? = null,
    trustPolicy: ServerTrustPolicy = MediaServerNetworkDefaults.trustPolicy,
    clientOverride: OkHttpClient? = null,
    override val identifier: String = "${kind.rawValue}:$streamUrl"
) : MediaByteSource {
    private data class ContentRange(val start: Long, val end: Long, val totalLength: Long)

    val resolvedStreamUrl: String = if (kind == MediaServerKind.PLEX) {
        streamUrl
    } else {
        authenticatedUrl(streamUrl, accessToken)
    }

    val usesTrustedPolicyClient: Boolean = clientOverride == null

    val httpClient: OkHttpClient = clientOverride ?: run {
        val host = runCatching { URI(resolvedStreamUrl).host }.getOrNull().orEmpty()
        trustPolicy.buildOkHttpClient(host)
    }

    private val cancelled = AtomicBoolean(false)
    @Volatile
    private var serverLength: Long? = contentLength?.takeIf { it > 0L }
    @Volatile
    private var activeCall: Call? = null

    val currentContentLength: Long?
        get() = serverLength

    override val declaredLength: Long?
        get() = serverLength

    fun readRange(startInclusive: Long, endExclusive: Long): MediaByteRangeRead {
        if (startInclusive < 0L || endExclusive <= startInclusive) {
            throw MediaSourceReadFailure.INVALID_DATA.asException()
        }
        val reqBuilder = Request.Builder()
            .url(resolvedStreamUrl)
            .header("Range", "bytes=$startInclusive-${endExclusive - 1L}")
            .header("Accept-Encoding", "identity")
            .get()
        when (kind) {
            MediaServerKind.EMBY -> reqBuilder.header("X-Emby-Token", accessToken)
            MediaServerKind.JELLYFIN -> reqBuilder.header("Authorization", """MediaBrowser Token="$accessToken"""")
            MediaServerKind.PLEX -> reqBuilder.header("X-Plex-Token", accessToken)
        }
        val call = httpClient.newCall(reqBuilder.build())
        activeCall = call
        val response = try {
            call.execute()
        } catch (err: Throwable) {
            activeCall = null
            val classified = MediaSourceReadFailure.classify(err)
            if (classified != null) throw classified.asException(err)
            throw err
        }
        return try {
            response.use { resp ->
                if (resp.code == 416) {
                    val unsatisfied = parseUnsatisfiedLength(resp.header("Content-Range"))
                    if (unsatisfied != null) {
                        serverLength = unsatisfied
                        return MediaByteRangeRead(
                            data = ByteArray(0),
                            contentLength = unsatisfied,
                            supportsSeeking = true
                        )
                    }
                    throw MediaSourceReadFailure.INVALID_DATA.asException()
                }
                if (resp.code != 206) {
                    val failure = MediaSourceReadFailure.fromHttpStatus(resp.code)
                    if (failure != null) throw failure.asException()
                    throw MediaServerError.HttpStatus(resp.code)
                }
                val contentRange = parseContentRange(resp.header("Content-Range"))
                    ?: throw MediaSourceReadFailure.INVALID_DATA.asException()
                serverLength = contentRange.totalLength
                val expectedEnd = min(endExclusive - 1L, contentRange.totalLength - 1L)
                if (contentRange.start != startInclusive ||
                    contentRange.end != expectedEnd ||
                    contentRange.end >= contentRange.totalLength
                ) {
                    throw MediaSourceReadFailure.INVALID_DATA.asException()
                }
                val expectedCount = (contentRange.end - contentRange.start + 1L).toInt()
                val bodyBytes = resp.body?.bytes() ?: ByteArray(0)
                if (bodyBytes.size != expectedCount) {
                    throw MediaSourceReadFailure.INVALID_DATA.asException()
                }
                MediaByteRangeRead(
                    data = bodyBytes,
                    contentLength = contentRange.totalLength,
                    supportsSeeking = true
                )
            }
        } finally {
            activeCall = null
        }
    }

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get() || offset < 0L || length <= 0) return -1
        val known = serverLength
        if (known != null && offset >= known) return 0
        val endExclusive = if (known != null) {
            min(offset + length.toLong(), known)
        } else {
            offset + length.toLong()
        }
        val read = try {
            readRange(offset, endExclusive)
        } catch (err: IOException) {
            throw err
        }
        val copied = min(read.data.size, length)
        if (copied > 0) {
            System.arraycopy(read.data, 0, buffer, bufferOffset, copied)
        }
        return copied
    }

    override fun cancel() {
        cancelled.set(true)
        activeCall?.cancel()
    }

    override fun close() {
        cancel()
    }

    companion object {
        fun authenticatedUrl(url: String, accessToken: String): String {
            if (accessToken.isBlank()) return url
            val parsed = url.toHttpUrlOrNull() ?: return url
            val builder = parsed.newBuilder()
            val names = parsed.queryParameterNames.filter { it.equals("api_key", ignoreCase = true) }
            names.forEach { builder.removeAllQueryParameters(it) }
            builder.addQueryParameter("api_key", accessToken)
            return builder.build().toString()
        }

        private fun parseContentRange(value: String?): ContentRange? {
            if (value.isNullOrBlank()) return null
            val fields = value.trim().split(Regex("\\s+"))
            if (fields.size != 2 || !fields[0].equals("bytes", ignoreCase = true)) return null
            val rangeAndLength = fields[1].split('/', limit = 2)
            if (rangeAndLength.size != 2) return null
            val totalLength = rangeAndLength[1].toLongOrNull() ?: return null
            if (totalLength < 0L) return null
            val bounds = rangeAndLength[0].split('-', limit = 2)
            if (bounds.size != 2) return null
            val start = bounds[0].toLongOrNull() ?: return null
            val end = bounds[1].toLongOrNull() ?: return null
            if (start < 0L || end < start) return null
            return ContentRange(start = start, end = end, totalLength = totalLength)
        }

        private fun parseUnsatisfiedLength(value: String?): Long? {
            if (value.isNullOrBlank()) return null
            val fields = value.trim().split(Regex("\\s+"))
            if (fields.size != 2 || !fields[0].equals("bytes", ignoreCase = true)) return null
            val rangeAndLength = fields[1].split('/', limit = 2)
            if (rangeAndLength.size != 2 || rangeAndLength[0] != "*") return null
            val totalLength = rangeAndLength[1].toLongOrNull() ?: return null
            return if (totalLength >= 0L) totalLength else null
        }
    }
}

object MediaServerNetworkDefaults {
    val trustPolicy: ServerTrustPolicy = ServerTrustPolicy()
    val trustedSessionClient: OkHttpClient by lazy { trustPolicy.buildOkHttpClient("") }
}
