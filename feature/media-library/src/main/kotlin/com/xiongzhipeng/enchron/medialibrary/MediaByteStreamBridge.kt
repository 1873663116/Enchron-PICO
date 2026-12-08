package com.xiongzhipeng.enchron.medialibrary

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class MediaByteStreamAttributes(
    val contentLength: Long? = null,
    val supportsSeeking: Boolean = true,
    val isLive: Boolean = false
)

data class MediaByteRangeRead(
    val data: ByteArray,
    val contentLength: Long? = null,
    val supportsSeeking: Boolean = true
)

interface MediaByteRangeSource {
    val byteStreamAttributes: MediaByteStreamAttributes
    suspend fun read(startInclusive: Long, endExclusive: Long): MediaByteRangeRead
}

data class MediaByteStreamStats(
    val requestCount: Int,
    val acceptedConnectionCount: Int
)

private object MediaContainerIndexCache {
    private val cache = ConcurrentHashMap<String, ConcurrentHashMap<LongRange, ByteArray>>()

    fun get(revisionKey: String, range: LongRange): ByteArray? {
        return cache[revisionKey]?.get(range)?.copyOf()
    }

    fun put(revisionKey: String, range: LongRange, bytes: ByteArray) {
        cache.computeIfAbsent(revisionKey) { ConcurrentHashMap() }[range] = bytes.copyOf()
    }
}

class MediaByteStreamHandle internal constructor(
    val url: String,
    private val token: String,
    private val server: MediaByteStreamServer
) {
    @Volatile
    private var containerRevisionKey: String? = null
    private val failureSequence = AtomicLong(0L)
    @Volatile
    private var latestFailure: MediaSourceReadFailureObservation? = null

    fun useContainerIndex(revision: LibraryContentRevision) {
        containerRevisionKey = revision.storageKey
    }

    fun finishContainerIndex() {
        containerRevisionKey = null
    }

    internal fun activeContainerRevisionKey(): String? = containerRevisionKey

    internal fun recordFailure(failure: MediaSourceReadFailure) {
        val seq = failureSequence.incrementAndGet()
        latestFailure = MediaSourceReadFailureObservation(sequence = seq, failure = failure)
    }

    fun latestReadFailure(): MediaSourceReadFailureObservation? = latestFailure

    fun release() {
        server.unregister(token)
    }
}

class MediaByteStreamServer(
    private val readChunkSize: Int = 65_536
) {
    private data class Registration(
        val source: MediaByteRangeSource,
        val handle: MediaByteStreamHandle
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val registrations = ConcurrentHashMap<String, Registration>()
    private val activeSockets = CopyOnWriteArrayList<Socket>()
    private val activeJobs = CopyOnWriteArrayList<Job>()
    private val requestCounter = AtomicInteger(0)
    private val connectionCounter = AtomicInteger(0)
    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var acceptJob: Job? = null
    @Volatile
    private var stopped = false

    @Synchronized
    private fun ensureStarted(): Int {
        val existing = serverSocket
        if (existing != null && !existing.isClosed) return existing.localPort
        val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        acceptJob = scope.launch {
            while (!stopped && !ss.isClosed) {
                val client = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                connectionCounter.incrementAndGet()
                activeSockets.add(client)
                val job = scope.launch {
                    try {
                        handleClient(client)
                    } finally {
                        activeSockets.remove(client)
                        runCatching { client.close() }
                    }
                }
                activeJobs.add(job)
                job.invokeOnCompletion { activeJobs.remove(job) }
            }
        }
        return ss.localPort
    }

    fun register(source: MediaByteRangeSource, filename: String): MediaByteStreamHandle {
        val port = ensureStarted()
        val token = UUID.randomUUID().toString()
        val encodedName = URI(null, null, "/$filename", null).rawPath.removePrefix("/")
        val url = "http://127.0.0.1:$port/$token/$encodedName"
        val handle = MediaByteStreamHandle(url = url, token = token, server = this)
        registrations[token] = Registration(source = source, handle = handle)
        return handle
    }

    internal fun unregister(token: String) {
        registrations.remove(token)
    }

    fun snapshot(): MediaByteStreamStats {
        return MediaByteStreamStats(
            requestCount = requestCounter.get(),
            acceptedConnectionCount = connectionCounter.get()
        )
    }

    suspend fun stopAndWait() {
        stopped = true
        runCatching { serverSocket?.close() }
        for (socket in activeSockets) {
            runCatching { socket.close() }
        }
        val jobs = activeJobs.toList()
        for (job in jobs) {
            job.cancelAndJoin()
        }
        acceptJob?.cancelAndJoin()
    }

    fun stop() {
        runBlocking { stopAndWait() }
    }

    private suspend fun handleClient(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val output = BufferedOutputStream(socket.getOutputStream())
        while (!stopped && !socket.isClosed) {
            val requestLine = readLine(input) ?: break
            if (requestLine.isEmpty()) continue
            val parts = requestLine.split(" ")
            if (parts.size < 2) break
            val method = parts[0].uppercase()
            val targetPath = parts[1]
            val headers = linkedMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }
            requestCounter.incrementAndGet()
            val connectionHeader = headers["connection"]?.lowercase()
            val keepAlive = connectionHeader != "close"
            val token = targetPath.trimStart('/').substringBefore('/')
            val reg = registrations[token]
            if (reg == null) {
                writeSimpleResponse(output, 404, "Not Found", keepAlive)
                if (!keepAlive) break
                continue
            }
            val shouldClose = !serveRequest(method, headers["range"], reg, output, keepAlive)
            if (shouldClose || !keepAlive) break
        }
    }

    private suspend fun serveRequest(
        method: String,
        rangeHeader: String?,
        reg: Registration,
        output: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val attrs = reg.source.byteStreamAttributes
        if (method == "HEAD") {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Accept-Ranges: ").append(if (attrs.supportsSeeking) "bytes" else "none").append("\r\n")
            sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
            sb.append("\r\n")
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))
            output.flush()
            return true
        }
        val parsedRange = parseRangeHeader(rangeHeader, attrs.contentLength)
        if (rangeHeader != null && parsedRange == null) {
            writeSimpleResponse(output, 416, "Range Not Satisfiable", keepAlive)
            return true
        }
        if (!attrs.supportsSeeking) {
            if (parsedRange != null && (parsedRange.start > 0L || parsedRange.isSuffix)) {
                writeSimpleResponse(output, 416, "Range Not Satisfiable", keepAlive)
                return true
            }
            return streamSequentialUnknownLength(reg, output, keepAlive)
        }
        if (parsedRange != null) {
            return serveRange(reg, parsedRange, output, keepAlive)
        }
        val knownLen = attrs.contentLength
        if (knownLen != null) {
            val payload = readFullBounded(reg, 0L, knownLen) ?: run {
                writeSimpleResponse(output, 502, "Bad Gateway", keepAlive)
                return false
            }
            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Length: ").append(payload.size).append("\r\n")
            sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
            sb.append("\r\n")
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
            return true
        }
        return streamSequentialUnknownLength(reg, output, keepAlive)
    }

    private suspend fun serveRange(
        reg: Registration,
        parsed: ParsedRange,
        output: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val attrs = reg.source.byteStreamAttributes
        val revisionKey = reg.handle.activeContainerRevisionKey()
        val knownLen = attrs.contentLength
        val start: Long
        val endExclusive: Long
        if (parsed.isSuffix) {
            val total = knownLen ?: run {
                writeSimpleResponse(output, 416, "Range Not Satisfiable", keepAlive)
                return true
            }
            start = (total - parsed.suffixLength).coerceAtLeast(0L)
            endExclusive = total
        } else {
            start = parsed.start
            endExclusive = when {
                parsed.endInclusive != null -> {
                    val requestedEnd = parsed.endInclusive + 1L
                    if (knownLen != null) minOf(requestedEnd, knownLen) else requestedEnd
                }
                knownLen != null -> knownLen
                else -> start + readChunkSize.toLong()
            }
        }
        if (start < 0L || (knownLen != null && start >= knownLen) || endExclusive <= start) {
            writeSimpleResponse(output, 416, "Range Not Satisfiable", keepAlive)
            return true
        }
        val cacheKeyRange = start until endExclusive
        if (revisionKey != null) {
            val cached = MediaContainerIndexCache.get(revisionKey, cacheKeyRange)
            if (cached != null) {
                val totalLen = knownLen ?: (start + cached.size.toLong())
                writePartialResponse(output, cached, start, totalLen, keepAlive)
                return true
            }
        }
        val readResult = try {
            readRangeFromSource(reg, start, endExclusive)
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            recordFailureIfMapped(reg.handle, err)
            writeSimpleResponse(output, 502, "Bad Gateway", keepAlive)
            return false
        }
        val totalLen = readResult.contentLength ?: knownLen ?: (start + readResult.data.size.toLong())
        if (revisionKey != null) {
            MediaContainerIndexCache.put(revisionKey, cacheKeyRange, readResult.data)
        }
        writePartialResponse(output, readResult.data, start, totalLen, keepAlive)
        return true
    }

    private suspend fun readRangeFromSource(
        reg: Registration,
        start: Long,
        endExclusive: Long
    ): MediaByteRangeRead {
        val buffer = ByteArrayOutputStream()
        var cursor = start
        var discoveredLength: Long? = reg.source.byteStreamAttributes.contentLength
        while (cursor < endExclusive) {
            val targetEnd = if (discoveredLength != null) {
                minOf(endExclusive, discoveredLength, cursor + readChunkSize.toLong())
            } else {
                minOf(endExclusive, cursor + readChunkSize.toLong())
            }
            if (cursor >= targetEnd) break
            val read = reg.source.read(cursor, targetEnd)
            if (read.contentLength != null) {
                discoveredLength = read.contentLength
            }
            if (read.data.isEmpty()) break
            buffer.write(read.data)
            cursor += read.data.size.toLong()
            if (discoveredLength != null && cursor >= discoveredLength) break
        }
        return MediaByteRangeRead(data = buffer.toByteArray(), contentLength = discoveredLength, supportsSeeking = true)
    }

    private suspend fun readFullBounded(reg: Registration, start: Long, totalLength: Long): ByteArray? {
        return try {
            readRangeFromSource(reg, start, totalLength).data
        } catch (ce: CancellationException) {
            throw ce
        } catch (err: Throwable) {
            recordFailureIfMapped(reg.handle, err)
            null
        }
    }

    private suspend fun streamSequentialUnknownLength(
        reg: Registration,
        output: BufferedOutputStream,
        keepAlive: Boolean
    ): Boolean {
        val allBytes = ByteArrayOutputStream()
        var cursor = 0L
        while (true) {
            val read = try {
                reg.source.read(cursor, cursor + readChunkSize.toLong())
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Throwable) {
                recordFailureIfMapped(reg.handle, err)
                writeSimpleResponse(output, 502, "Bad Gateway", keepAlive)
                return false
            }
            if (read.data.isEmpty()) break
            allBytes.write(read.data)
            cursor += read.data.size.toLong()
            val len = read.contentLength
            if (len != null && cursor >= len) break
        }
        val payload = allBytes.toByteArray()
        val sb = StringBuilder()
        sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Accept-Ranges: none\r\n")
        sb.append("Transfer-Encoding: chunked\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (payload.isNotEmpty()) {
            output.write("${payload.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
        }
        output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.flush()
        return true
    }

    private fun writePartialResponse(
        output: BufferedOutputStream,
        data: ByteArray,
        start: Long,
        totalLength: Long,
        keepAlive: Boolean
    ) {
        val endInclusive = start + data.size.toLong() - 1L
        val sb = StringBuilder()
        sb.append("HTTP/1.1 206 Partial Content\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        sb.append("Content-Range: bytes ").append(start).append("-").append(endInclusive).append("/").append(totalLength).append("\r\n")
        sb.append("Content-Length: ").append(data.size).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.US_ASCII))
        output.write(data)
        output.flush()
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, code: Int, reason: String, keepAlive: Boolean) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(" ").append(reason).append("\r\n")
        sb.append("Content-Length: 0\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        sb.append("\r\n")
        runCatching {
            output.write(sb.toString().toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun recordFailureIfMapped(handle: MediaByteStreamHandle, err: Throwable) {
        val failure = when (err) {
            is MediaSourceReadFailureException -> err.failure
            is WebDavError.RequestFailed -> MediaSourceReadFailure.fromHttpStatusCode(err.statusCode)
            else -> null
        }
        if (failure != null) {
            handle.recordFailure(failure)
        }
    }

    private data class ParsedRange(
        val start: Long,
        val endInclusive: Long?,
        val isSuffix: Boolean = false,
        val suffixLength: Long = 0L
    )

    private fun parseRangeHeader(header: String?, contentLength: Long?): ParsedRange? {
        if (header == null) return null
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        if (left.isEmpty()) {
            val suffix = right.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            return ParsedRange(start = 0L, endInclusive = null, isSuffix = true, suffixLength = suffix)
        }
        val start = left.toLongOrNull() ?: return null
        if (start < 0L) return null
        val end = if (right.isEmpty()) null else right.toLongOrNull() ?: return null
        if (end != null && end < start) return null
        if (contentLength != null && start >= contentLength) return null
        return ParsedRange(start = start, endInclusive = end)
    }

    private fun readLine(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var seen = false
        while (true) {
            val b = input.read()
            if (b == -1) return if (seen) buf.toString(Charsets.US_ASCII.name()) else null
            seen = true
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
        }
        return buf.toString(Charsets.US_ASCII.name())
    }
}

class MediaSourceReadFailureException(
    val failure: MediaSourceReadFailure,
    message: String = failure.name
) : Exception(message)
