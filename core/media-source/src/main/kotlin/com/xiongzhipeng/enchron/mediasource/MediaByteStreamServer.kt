package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class MediaByteStreamDebugCounters(
    val scope: Long,
    val acceptedConnectionCount: Long,
    val requestCount: Long,
    val containerIndexOpen: MediaByteStreamContainerIndexDebugSnapshot? = null
)

object DebugThrottle {
    private val lock = Any()
    private var rate: Double = 0.0

    fun set(bytesPerSecond: Double) {
        synchronized(lock) { rate = max(0.0, bytesPerSecond) }
    }

    fun current(): Double = synchronized(lock) { rate }
}

class MediaByteStreamHandle internal constructor(
    val url: URI,
    val preferredBufferDepth: MediaByteBufferDepth,
    internal val token: String,
    private val readFailureState: MediaSourceReadFailureState,
    server: MediaByteStreamServer
) : AutoCloseable {
    private val lock = Any()
    private var serverStorage: MediaByteStreamServer? = server
    private var retainCount = 1

    internal val server: MediaByteStreamServer?
        get() = synchronized(lock) { serverStorage }

    fun latestReadFailure(): MediaSourceReadFailureObservation? = readFailureState.snapshot()

    suspend fun measureLatency(): Double? = server?.measureLatency(token)
    suspend fun measureCapacity(blocks: Int): Double? = server?.measureCapacity(token, blocks)
    suspend fun setSpeculativePrefetch(enabled: Boolean) {
        server?.setSpeculativePrefetch(token, enabled)
    }

    suspend fun prefetchBlockSize(): Long = server?.prefetchBlockSize(token) ?: 0L

    suspend fun prewarm(byteCount: Long) {
        val srv = server ?: throw MediaByteStreamServer.ServerException.ListenerStopped()
        srv.prewarm(token, byteCount)
    }

    fun useContainerIndex(revision: ContentRevision?) {
        server?.configureContainerIndex(token, revision)
    }

    fun finishContainerIndex() {
        server?.updateContainerIndex(token, finish = true)
    }

    fun discardContainerIndex() {
        server?.updateContainerIndex(token, finish = false)
    }

    fun debugCounters(): MediaByteStreamDebugCounters? = server?.debugCounters(token)

    fun retain() {
        synchronized(lock) {
            if (serverStorage != null) retainCount += 1
        }
    }

    fun release() {
        val owner = synchronized(lock) {
            retainCount -= 1
            if (retainCount > 0) return@synchronized null
            val srv = serverStorage
            serverStorage = null
            srv
        }
        owner?.unregister(token)
    }

    override fun close() {
        release()
    }

    companion object {
        suspend fun refreshing(
            handles: List<MediaByteStreamHandle>,
            restartingListeners: Boolean
        ): List<MediaByteStreamHandle> {
            val restarted = LinkedHashSet<MediaByteStreamServer>()
            val result = ArrayList<MediaByteStreamHandle>(handles.size)
            for (handle in handles) {
                val srv = handle.server ?: throw MediaByteStreamServer.ServerException.ListenerStopped()
                if (restartingListeners && restarted.add(srv)) {
                    srv.stopTransfers(preservingRegistrations = true)
                }
                result.add(srv.refreshedHandle(handle.token))
            }
            return result
        }
    }
}

class MediaByteStreamServer(
    readChunkSize: Long = 1_048_576L,
    silentReadTimeoutMs: Long = 30_000L,
    silentReadRetryLimit: Int = 1,
    degradedReadTimeoutMs: Long = 10_000L,
    private val containerIndexCache: ContainerIndexCache = ContainerIndexCache.shared
) {
    sealed class ServerException(message: String) : Exception(message) {
        class ListenerFailed(reason: String) : ServerException("Unable to start the private media stream: $reason")
        class ListenerStopped : ServerException("The private media stream stopped before it became ready.")
        class UnknownRegistration : ServerException("The private media stream no longer holds the requested media.")
    }

    data class Statistics(
        var acceptedConnectionCount: Int = 0,
        var requestCount: Int = 0,
        var bytesRead: Long = 0L,
        var largestRequest: Long = 0L
    )

    class SourceThrottle(
        private val liveRateProvider: () -> Double = { DebugThrottle.current() }
    ) {
        private val lock = Any()
        private var rate: Double = 0.0
        private var capacity: Double = 0.0
        private var tokens: Double = 0.0
        private var lastSeconds: Double = nowSeconds()

        val isActive: Boolean
            get() = synchronized(lock) { rate > 0.0 }

        fun configure(bytesPerSecond: Double) {
            synchronized(lock) {
                rate = max(0.0, bytesPerSecond)
                capacity = max(rate, 1.0)
                tokens = capacity
                lastSeconds = nowSeconds()
            }
        }

        fun configureIfNeeded(bytesPerSecond: Double) {
            val shouldUpdate = synchronized(lock) { abs(rate - bytesPerSecond) > 0.5 }
            if (shouldUpdate) configure(bytesPerSecond)
        }

        suspend fun consume(bytes: Int) {
            if (bytes <= 0) return
            while (true) {
                val waitSeconds = synchronized(lock) {
                    val live = max(rate, liveRateProvider()).let {
                        if (rate == 0.0 && liveRateProvider() == 0.0) 0.0 else if (rate > 0.0) rate else liveRateProvider()
                    }
                    if (live <= 0.0) return@synchronized null
                    val now = nowSeconds()
                    tokens = min(max(bytes, live.toInt()).toDouble(), tokens + (now - lastSeconds) * live)
                    lastSeconds = now
                    if (tokens >= bytes.toDouble()) {
                        tokens -= bytes.toDouble()
                        return@synchronized null
                    }
                    (bytes.toDouble() - tokens) / live
                } ?: return
                val sleepMs = max(1L, (min(max(waitSeconds, 0.001), 0.05) * 1000.0).toLong())
                delay(sleepMs)
            }
        }

        private fun nowSeconds(): Double = System.nanoTime() / 1_000_000_000.0
    }

    private class Registration(
        val source: MediaByteRangeSource,
        val filename: String,
        val token: String,
        val preferredBufferDepth: MediaByteBufferDepth,
        var readChunkSize: Long
    ) {
        var pipeline: MediaReadPipeline? = null
        val readFailureState = MediaSourceReadFailureState()
        val throttle = SourceThrottle()
        val containerIndexDebugState = MediaByteStreamContainerIndexDebugState("media-byte-stream:${token.lowercase()}")
        val lock = Any()
        var indexSession: ContainerIndexSession? = null
        var authoritativeContentLength: Long? = null
        var degradedReadMode = false
        private var failureStreak = 0
        private var breakerOpenUntilNanos = 0L

        fun breakerAllows(nowNanos: Long): Boolean = synchronized(lock) {
            breakerOpenUntilNanos <= nowNanos
        }

        fun breakerSucceeded() {
            synchronized(lock) {
                failureStreak = 0
                breakerOpenUntilNanos = 0L
            }
        }

        fun breakerFailed(cooldownSeconds: Double) {
            synchronized(lock) {
                failureStreak += 1
                if (failureStreak < ReconnectBackoffPolicy.CIRCUIT_BREAKER_THRESHOLD) return
                breakerOpenUntilNanos = System.nanoTime() + (max(cooldownSeconds, 0.01) * 1_000_000_000.0).toLong()
                failureStreak = 0
            }
        }

        fun withActiveIndexDebug(session: ContainerIndexSession?, mutate: (MediaByteStreamContainerIndexDebugState) -> Unit) {
            if (session == null) return
            synchronized(lock) {
                if (indexSession === session) {
                    mutate(containerIndexDebugState)
                }
            }
        }
    }

    private sealed interface ByteRangeRequest {
        data object EntireRepresentation : ByteRangeRequest
        data class Bounded(val start: Long, val end: Long) : ByteRangeRequest
        data class OpenEnded(val start: Long) : ByteRangeRequest
        data class Suffix(val length: Long) : ByteRangeRequest
        data object Rejected : ByteRangeRequest

        val isPartial: Boolean
            get() = this !is EntireRepresentation

        val canUseSequentialTransfer: Boolean
            get() = when (this) {
                EntireRepresentation -> true
                is OpenEnded -> start == 0L
                is Bounded -> start == 0L
                is Suffix, Rejected -> false
            }

        fun discoveryRange(chunkSize: Long, lengthHint: Long?): LongRange? {
            val positiveHint = lengthHint?.takeIf { it > 0L }
            return when (this) {
                EntireRepresentation -> {
                    val end = min(chunkSize, positiveHint ?: chunkSize)
                    if (end <= 0L) null else 0L until end
                }
                is Suffix -> {
                    if (positiveHint == null) {
                        0L until chunkSize
                    } else {
                        val start = max(0L, positiveHint - length)
                        val chunkEnd = checkedAdd(start, chunkSize) ?: return null
                        start until min(positiveHint, chunkEnd)
                    }
                }
                is Bounded -> {
                    val chunkEnd = checkedAdd(start, chunkSize) ?: return null
                    val requestedEnd = checkedAdd(end, 1L) ?: Long.MAX_VALUE
                    val hintedEnd = positiveHint?.takeIf { it > start } ?: Long.MAX_VALUE
                    val upper = min(chunkEnd, min(requestedEnd, hintedEnd))
                    if (upper <= start) null else start until upper
                }
                is OpenEnded -> {
                    val chunkEnd = checkedAdd(start, chunkSize) ?: return null
                    val hintedEnd = positiveHint?.takeIf { it > start } ?: Long.MAX_VALUE
                    val upper = min(chunkEnd, hintedEnd)
                    if (upper <= start) null else start until upper
                }
                Rejected -> null
            }
        }

        fun resolvedRange(contentLength: Long): LongRange? {
            if (contentLength < 0L) return null
            return when (this) {
                EntireRepresentation -> if (contentLength == 0L) LongRange.EMPTY else 0L until contentLength
                is Bounded -> {
                    if (start >= contentLength) return null
                    start..min(end, contentLength - 1L)
                }
                is OpenEnded -> {
                    if (start >= contentLength) return null
                    start until contentLength
                }
                is Suffix -> {
                    if (contentLength <= 0L) return null
                    max(0L, contentLength - length) until contentLength
                }
                Rejected -> null
            }
        }

        companion object {
            fun parse(header: String?): ByteRangeRequest {
                if (header == null) return EntireRepresentation
                if (header.contains(',')) return Rejected
                val sep = header.indexOf('=')
                if (sep < 0) return Rejected
                if (!header.substring(0, sep).equals("bytes", ignoreCase = true)) return Rejected
                val spec = header.substring(sep + 1)
                val dash = spec.indexOf('-')
                if (dash < 0) return Rejected
                val left = spec.substring(0, dash)
                val right = spec.substring(dash + 1)
                if (right.contains('-')) return Rejected
                if (left.isEmpty()) {
                    val length = right.toLongOrNull() ?: return Rejected
                    return if (length > 0L) Suffix(length) else Rejected
                }
                val start = left.toLongOrNull() ?: return Rejected
                if (start < 0L) return Rejected
                if (right.isEmpty()) return OpenEnded(start)
                val end = right.toLongOrNull() ?: return Rejected
                return if (end >= start) Bounded(start, end) else Rejected
            }

            private fun checkedAdd(a: Long, b: Long): Long? {
                val r = a + b
                return if (((a xor r) and (b xor r)) < 0L) null else r
            }
        }
    }

    private class SilenceReadExhaustedException : Exception()

    private val readChunkSize = max(1L, readChunkSize)
    private val silentReadTimeoutMs = max(1L, silentReadTimeoutMs)
    private val silentReadRetryLimit = max(0, silentReadRetryLimit)
    private val degradedReadTimeoutMs = max(1L, degradedReadTimeoutMs)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var boundPort: Int? = null
    private val registrations = LinkedHashMap<String, Registration>()
    private val connections = LinkedHashMap<Int, Socket>()
    private val transferTasks = LinkedHashMap<Int, Job>()
    private val transferTokens = LinkedHashMap<Int, String>()
    private val statistics = Statistics()
    private var acceptedCounter = 0L
    private var requestCounter = 0L

    suspend fun register(
        source: MediaByteRangeSource,
        filename: String,
        preferredBufferDepth: MediaByteBufferDepth = MediaByteBufferDepth.None
    ): MediaByteStreamHandle {
        coroutineContext.ensureActive()
        val prepResources = coroutineContext[MediaSourcePreparationResources.Key]
        prepResources?.hold(this)
        val port = ensureStarted()
        coroutineContext.ensureActive()
        val token = UUID.randomUUID().toString()
        val registration = Registration(source, filename, token, preferredBufferDepth, readChunkSize)
        attachPipeline(registration)
        synchronized(lock) { registrations[token] = registration }
        registration.pipeline?.setSpeculativePrefetch(false)
        registration.pipeline?.primeProbe()
        val pipeline = registration.pipeline
        if (pipeline != null && pipeline.cachesBlocks) {
            val block = pipeline.snapshot().blockSize
            if (block > 0L) {
                registration.readChunkSize = block
            }
        }
        MediaSourceDebugTrace.event { "bytestream.register token=${token.take(8)} name=$filename" }
        val handle = makeHandle(registration, port, unregisterOnFailure = true)
        prepResources?.hold(handle)
        return handle
    }

    suspend fun refreshedHandle(token: String): MediaByteStreamHandle {
        val port = ensureStarted()
        coroutineContext.ensureActive()
        val existing = synchronized(lock) { registrations[token] } ?: throw ServerException.UnknownRegistration()
        val refreshedToken = UUID.randomUUID().toString()
        val refreshed = Registration(
            source = existing.source,
            filename = existing.filename,
            token = refreshedToken,
            preferredBufferDepth = existing.preferredBufferDepth,
            readChunkSize = existing.readChunkSize
        )
        attachPipeline(refreshed)
        synchronized(lock) { registrations[refreshedToken] = refreshed }
        MediaSourceDebugTrace.event { "bytestream.register refreshed token=${refreshedToken.take(8)} name=${existing.filename} port=$port" }
        return makeHandle(refreshed, port, unregisterOnFailure = false)
    }

    private fun makeHandle(registration: Registration, port: Int, unregisterOnFailure: Boolean): MediaByteStreamHandle {
        val escapedName = runCatching {
            URLEncoder.encode(registration.filename, Charsets.UTF_8.name()).replace("+", "%20")
        }.getOrDefault("media")
        val uri = runCatching { URI("http://127.0.0.1:$port/${registration.token}/$escapedName") }.getOrNull()
        if (uri == null) {
            if (unregisterOnFailure) {
                unregister(registration.token)
            } else {
                synchronized(lock) { registrations.remove(registration.token) }
            }
            throw ServerException.ListenerFailed("Invalid loopback URL.")
        }
        return MediaByteStreamHandle(
            url = uri,
            preferredBufferDepth = registration.preferredBufferDepth,
            token = registration.token,
            readFailureState = registration.readFailureState,
            server = this
        )
    }

    suspend fun measureLatency(token: String): Double? =
        synchronized(lock) { registrations[token]?.pipeline }?.measureLatency()

    suspend fun measureCapacity(token: String, blocks: Int): Double? =
        synchronized(lock) { registrations[token]?.pipeline }?.measureCapacity(blocks)

    suspend fun setSpeculativePrefetch(token: String, enabled: Boolean) {
        synchronized(lock) { registrations[token]?.pipeline }?.setSpeculativePrefetch(enabled)
    }

    suspend fun prefetchBlockSize(token: String): Long =
        synchronized(lock) { registrations[token]?.pipeline }?.snapshot()?.blockSize ?: 0L

    suspend fun prewarm(token: String, byteCount: Long) {
        val registration = synchronized(lock) { registrations[token] } ?: throw ServerException.UnknownRegistration()
        val pipeline = registration.pipeline ?: throw ServerException.UnknownRegistration()
        val end = min(max(0L, byteCount), registration.source.byteStreamAttributes.contentLength ?: byteCount)
        if (end <= 0L) return
        pipeline.preload(0L until end)
    }

    private fun attachPipeline(registration: Registration) {
        registration.pipeline = MediaReadPipeline(
            contentLength = registration.source.byteStreamAttributes.contentLength,
            backendRead = { range -> read(range, registration) }
        )
    }

    fun snapshot(): Statistics = synchronized(lock) { statistics.copy() }

    internal fun debugCounters(token: String): MediaByteStreamDebugCounters {
        val containerIndexOpen = synchronized(lock) { registrations[token] }?.let { reg ->
            synchronized(reg.lock) { reg.containerIndexDebugState.snapshot() }
        }
        return synchronized(lock) {
            MediaByteStreamDebugCounters(
                scope = System.identityHashCode(this).toLong() and 0xFFFFFFFFL,
                acceptedConnectionCount = acceptedCounter,
                requestCount = requestCounter,
                containerIndexOpen = containerIndexOpen
            )
        }
    }

    suspend fun debugCancelListener() {
        val (sock, job) = synchronized(lock) {
            val s = serverSocket
            val j = acceptJob
            serverSocket = null
            acceptJob = null
            boundPort = null
            Pair(s, j)
        }
        runCatching { sock?.close() }
        job?.cancel()
        job?.join()
    }

    fun stop() {
        stopTransfers(preservingRegistrations = false)
    }

    suspend fun stopAndWait() {
        val jobs = stopTransfers(preservingRegistrations = false)
        jobs.forEach { it.join() }
    }

    internal fun stopTransfers(preservingRegistrations: Boolean = false): List<Job> {
        MediaSourceDebugTrace.event { "bytestream.stopTransfers preservingRegistrations=$preservingRegistrations" }
        val teardown = synchronized(lock) {
            val sock = serverSocket
            val aJob = acceptJob
            val conns = connections.values.toList()
            val tasks = transferTasks.values.toList()
            val pipelines = if (!preservingRegistrations) registrations.values.mapNotNull { it.pipeline } else emptyList()
            serverSocket = null
            acceptJob = null
            boundPort = null
            if (!preservingRegistrations) registrations.clear()
            connections.clear()
            transferTasks.clear()
            transferTokens.clear()
            Triple(Pair(sock, aJob), Pair(conns, tasks), pipelines)
        }
        runCatching { teardown.first.first?.close() }
        teardown.first.second?.cancel()
        teardown.second.first.forEach { runCatching { it.close() } }
        teardown.second.second.forEach { it.cancel() }
        teardown.third.forEach { pipeline -> scope.launch { pipeline.cancelAll() } }
        MediaSourceDebugTrace.event { "bytestream.stopped listenerReleased=true" }
        return teardown.second.second
    }

    internal fun configureContainerIndex(token: String, revision: ContentRevision?) {
        val registration = synchronized(lock) { registrations[token] } ?: return
        synchronized(registration.lock) {
            registration.indexSession = revision?.let { containerIndexCache.session(it) }
            registration.containerIndexDebugState.configure(revision)
        }
    }

    internal fun updateContainerIndex(token: String, finish: Boolean) {
        val registration = synchronized(lock) { registrations[token] } ?: return
        val session = synchronized(registration.lock) { registration.indexSession } ?: return
        if (finish) session.finish() else session.discard()
        registration.withActiveIndexDebug(session) { it.containerIndexFinished = finish }
    }

    internal fun unregister(token: String) {
        val removed = synchronized(lock) { registrations.remove(token) }
        removed?.pipeline?.let { pipeline -> scope.launch { pipeline.cancelAll() } }
        val orphans = synchronized(lock) {
            val ids = transferTokens.filterValues { it == token }.keys.toList()
            ids.map { id ->
                transferTokens.remove(id)
                Pair(transferTasks.remove(id), connections.remove(id))
            }
        }
        for ((task, socket) in orphans) {
            task?.cancel()
            runCatching { socket?.close() }
        }
        val live = synchronized(lock) { Triple(registrations.size, transferTasks.size, connections.size) }
        MediaSourceDebugTrace.event { "bytestream.unregister token=${token.take(8)} registrations=${live.first} transfers=${live.second} connections=${live.third}" }
    }

    private fun ensureStarted(): Int {
        synchronized(lock) {
            val existing = boundPort
            val sock = serverSocket
            if (existing != null && sock != null && !sock.isClosed) return existing
            val created = try {
                ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            } catch (err: Throwable) {
                throw ServerException.ListenerFailed(err.message ?: err.javaClass.simpleName)
            }
            val port = created.localPort
            serverSocket = created
            boundPort = port
            acceptJob = scope.launch { acceptLoop(created) }
            return port
        }
    }

    private suspend fun acceptLoop(sock: ServerSocket) {
        while (!sock.isClosed) {
            val client = try {
                sock.accept()
            } catch (_: Throwable) {
                break
            }
            handleConnection(client)
        }
        synchronized(lock) {
            if (serverSocket === sock) {
                serverSocket = null
                boundPort = null
            }
        }
    }

    private fun handleConnection(socket: Socket) {
        val connId = System.identityHashCode(socket)
        synchronized(lock) {
            connections[connId] = socket
            statistics.acceptedConnectionCount += 1
            acceptedCounter += 1
        }
        val job = scope.launch {
            try {
                socket.tcpNoDelay = true
                val input = BufferedInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                while (!socket.isClosed) {
                    val rawRequest = readHttpRequestHeader(input) ?: break
                    val keepAlive = processRequest(rawRequest, connId, socket, output)
                    if (!keepAlive) break
                }
            } catch (_: Throwable) {
            } finally {
                synchronized(lock) {
                    connections.remove(connId)
                    transferTasks.remove(connId)
                    transferTokens.remove(connId)
                }
                runCatching { socket.close() }
            }
        }
        synchronized(lock) {
            transferTasks[connId] = job
        }
    }

    private fun readHttpRequestHeader(input: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        while (buf.size() < 65_536) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matched = when {
                (matched == 0 || matched == 2) && b == '\r'.code -> matched + 1
                (matched == 1 || matched == 3) && b == '\n'.code -> matched + 1
                b == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) {
                return buf.toString(Charsets.UTF_8.name())
            }
        }
        return null
    }

    private suspend fun processRequest(
        rawRequest: String,
        connId: Int,
        socket: Socket,
        output: OutputStream
    ): Boolean {
        val lines = rawRequest.split("\r\n")
        val firstLine = lines.firstOrNull()
        if (firstLine.isNullOrBlank()) {
            sendError(400, "Bad Request", output)
            return false
        }
        val parts = firstLine.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) {
            sendError(400, "Bad Request", output)
            return false
        }
        val method = parts[0]
        val path = parts[1]
        val token = path.split('/').firstOrNull { it.isNotEmpty() }
        val registration = if ((method == "GET" || method == "HEAD") && token != null) {
            synchronized(lock) { registrations[token] }
        } else {
            null
        }
        if (registration == null || token == null) {
            sendError(404, "Not Found", output)
            return false
        }
        val headers = parseHeaders(lines.drop(1))
        val rangeHeader = headers["range"]
        synchronized(lock) { transferTokens[connId] = token }
        return try {
            respond(method, rangeHeader, registration, socket, output)
        } finally {
            synchronized(lock) { transferTokens.remove(connId) }
        }
    }

    private suspend fun respond(
        method: String,
        rangeHeader: String?,
        registration: Registration,
        socket: Socket,
        output: OutputStream
    ): Boolean {
        val attributes = registration.source.byteStreamAttributes
        val knownLength = synchronized(registration.lock) { registration.authoritativeContentLength }
        if (method == "HEAD") {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 200 OK\r\n")
            sb.append("Accept-Ranges: ").append(if (attributes.supportsSeeking) "bytes" else "none").append("\r\n")
            sb.append("Content-Type: application/octet-stream\r\n")
            if (knownLength != null) {
                sb.append("Content-Length: ").append(knownLength).append("\r\n")
            }
            sb.append("\r\n")
            writeBytes(sb.toString().toByteArray(Charsets.UTF_8), output)
            return true
        }
        val request = ByteRangeRequest.parse(rangeHeader)
        if (request is ByteRangeRequest.Rejected) {
            sendRangeNotSatisfiable(knownLength, output)
            return true
        }
        if (!attributes.supportsSeeking) {
            if (!request.canUseSequentialTransfer) {
                sendRangeNotSatisfiable(null, output)
                return true
            }
            return sendChunked(registration, initial = null, output = output)
        }
        val hasIndexSession = synchronized(registration.lock) { registration.indexSession != null }
        val initialRange: LongRange
        if (knownLength != null) {
            val requestedRange = request.resolvedRange(knownLength)
            if (requestedRange == null) {
                sendRangeNotSatisfiable(knownLength, output)
                return true
            }
            val requestedCount = if (requestedRange.isEmpty()) 0L else requestedRange.last - requestedRange.first + 1L
            val initialChunk = min(requestedCount, 2_097_152L)
            initialRange = if (initialChunk <= 0L) LongRange.EMPTY else requestedRange.first until (requestedRange.first + initialChunk)
        } else {
            val discovery = request.discoveryRange(registration.readChunkSize, attributes.contentLength)
            if (discovery == null) {
                sendRangeNotSatisfiable(null, output)
                return true
            }
            initialRange = discovery
        }
        val first = try {
            val bypassPipeline = hasIndexSession || (knownLength == null && !initialRange.isEmpty() && initialRange.first > 0L)
            if (bypassPipeline) {
                read(initialRange, registration)
            } else {
                pipelineRead(initialRange, registration)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            sendError(502, "Bad Gateway", output)
            return false
        }
        try {
            val actualLength = first.contentLength ?: knownLength
            if (actualLength == null || actualLength < 0L || !first.supportsSeeking) {
                val failLength = (first.contentLength ?: knownLength)?.takeIf { it >= 0L }
                if (!request.canUseSequentialTransfer || initialRange.first != 0L) {
                    sendRangeNotSatisfiable(failLength, output)
                    return true
                }
                return sendChunked(registration, initial = first, output = output)
            }
            val requestedRange = request.resolvedRange(actualLength)
            if (requestedRange == null) {
                sendRangeNotSatisfiable(actualLength, output)
                return true
            }
            val responseLength = if (requestedRange.isEmpty()) 0L else requestedRange.last - requestedRange.first + 1L
            synchronized(lock) {
                statistics.requestCount += 1
                statistics.largestRequest = max(statistics.largestRequest, responseLength)
                requestCounter += 1
            }
            val snap = registration.pipeline?.snapshot()
            val readAhead = max(
                262_144L,
                min(16_777_216L, (snap?.prefetchBlocks ?: 4).toLong() * (snap?.blockSize ?: 262_144L))
            )
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(if (request.isPartial) "206 Partial Content" else "200 OK").append("\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Type: application/octet-stream\r\n")
            sb.append("X-Enchron-Read-Ahead: ").append(readAhead).append("\r\n")
            sb.append("Content-Length: ").append(responseLength).append("\r\n")
            if (request.isPartial) {
                sb.append("Content-Range: bytes ")
                    .append(requestedRange.first)
                    .append('-')
                    .append(requestedRange.last)
                    .append('/')
                    .append(actualLength)
                    .append("\r\n")
            }
            sb.append("\r\n")
            writeBytes(sb.toString().toByteArray(Charsets.UTF_8), output)

            val upperExclusive = if (requestedRange.isEmpty()) 0L else requestedRange.last + 1L
            var offset = if (requestedRange.isEmpty()) 0L else requestedRange.first
            if (!initialRange.isEmpty() && initialRange.first == offset && first.data.isNotEmpty()) {
                val toSend = min(first.data.size.toLong(), upperExclusive - offset).toInt()
                if (toSend > 0) {
                    writeBytes(first.data, 0, toSend, output)
                    offset += toSend.toLong()
                    recordSentBytes(toSend)
                }
            }
            while (offset < upperExclusive) {
                coroutineContext.ensureActive()
                val chunkEnd = min(offset + registration.readChunkSize, upperExclusive)
                val range = offset until chunkEnd
                val result = if (hasIndexSession) {
                    read(range, registration)
                } else {
                    pipelineRead(range, registration)
                }
                if (result.data.isEmpty() || !result.supportsSeeking || (result.contentLength != null && result.contentLength != actualLength)) {
                    runCatching { socket.close() }
                    return false
                }
                val toSend = min(result.data.size.toLong(), upperExclusive - offset).toInt()
                writeBytes(result.data, 0, toSend, output)
                offset += toSend.toLong()
                recordSentBytes(toSend)
            }
            return true
        } catch (_: Throwable) {
            runCatching { socket.close() }
            return false
        }
    }

    private suspend fun pipelineRead(range: LongRange, registration: Registration): MediaByteRangeRead {
        val pipeline = registration.pipeline ?: throw ServerException.UnknownRegistration()
        return pipeline.read(range)
    }

    private suspend fun read(range: LongRange, registration: Registration): MediaByteRangeRead {
        val session = synchronized(registration.lock) { registration.indexSession }
        val cached = session?.data(range)
        if (cached != null) {
            registration.withActiveIndexDebug(session) { it.recordCacheHit(range.first, cached.first.size) }
            val len = cached.second ?: synchronized(registration.lock) { registration.authoritativeContentLength }
            return MediaByteRangeRead(cached.first, len, true)
        }
        val result = try {
            val debugRate = DebugThrottle.current()
            registration.throttle.configureIfNeeded(debugRate)
            if (debugRate > 0.0) {
                val count = if (range.isEmpty()) 0 else (range.last - range.first + 1L).toInt()
                registration.throttle.consume(count)
            }
            readSource(range, registration)
        } catch (err: Throwable) {
            val classified = MediaSourceReadFailure.classify(err)
            if (classified != null) {
                registration.readFailureState.record(classified)
            }
            throw err
        }
        if (result.contentLength != null && result.contentLength >= 0L) {
            synchronized(registration.lock) {
                registration.authoritativeContentLength = result.contentLength
            }
        }
        registration.withActiveIndexDebug(session) { it.recordSourceRead(range.first, result.data.size) }
        val recorded = session?.record(result.data, range.first, result.contentLength) ?: false
        if (recorded) {
            registration.withActiveIndexDebug(session) { it.recordIndexWrite(range.first, result.data.size) }
        }
        return result
    }

    private suspend fun readSource(range: LongRange, registration: Registration): MediaByteRangeRead {
        if (!registration.breakerAllows(System.nanoTime())) {
            throw MediaSourceReadFailureException(MediaSourceReadFailure.TRANSPORT_INTERRUPTED)
        }
        var attempt = 0
        while (true) {
            val latency = registration.pipeline?.snapshot()?.latencySeconds ?: 0.1
            try {
                val degraded = synchronized(registration.lock) { registration.degradedReadMode }
                val hasMeasured = registration.pipeline?.hasMeasuredLatency() == true
                val result = if (!degraded && hasMeasured) {
                    val hedgeDelayMs = max(1L, (ReconnectBackoffPolicy.hedgeDelaySeconds(latency) * 1000.0).toLong())
                    readHedged(range, registration, hedgeDelayMs)
                } else {
                    readWithSilenceRetry(range, registration)
                }
                registration.breakerSucceeded()
                return result
            } catch (_: SilenceReadExhaustedException) {
                registration.breakerFailed(ReconnectBackoffPolicy.breakerCooldownSeconds(latency))
                throw MediaSourceReadFailureException(MediaSourceReadFailure.TRANSPORT_INTERRUPTED)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                if (MediaSourceReadFailure.classify(err) != MediaSourceReadFailure.TRANSPORT_INTERRUPTED) {
                    throw err
                }
                registration.breakerFailed(ReconnectBackoffPolicy.breakerCooldownSeconds(latency))
                if (attempt >= ReconnectBackoffPolicy.MAX_TRANSPORT_RETRIES) {
                    throw err
                }
                attempt += 1
                val delayMs = max(1L, (ReconnectBackoffPolicy.retryDelaySeconds(latency, attempt) * 1000.0).toLong())
                delay(delayMs)
            }
        }
    }

    private suspend fun readHedged(
        range: LongRange,
        registration: Registration,
        hedgeDelayMs: Long
    ): MediaByteRangeRead = coroutineScope {
        val primary = async { runCatching { readWithSilenceRetry(range, registration) } }
        val backup = async {
            delay(hedgeDelayMs)
            runCatching { readWithSilenceRetry(range, registration) }
        }
        try {
            val firstResult = select<Pair<Int, Result<MediaByteRangeRead>>> {
                primary.onAwait { Pair(0, it) }
                backup.onAwait { Pair(1, it) }
            }
            if (firstResult.second.isSuccess) {
                primary.cancel()
                backup.cancel()
                return@coroutineScope firstResult.second.getOrThrow()
            }
            val firstErr = firstResult.second.exceptionOrNull()!!
            if (firstErr !is SilenceReadExhaustedException &&
                firstErr !is CancellationException &&
                MediaSourceReadFailure.classify(firstErr) != MediaSourceReadFailure.TRANSPORT_INTERRUPTED
            ) {
                primary.cancel()
                backup.cancel()
                throw firstErr
            }
            val secondResult = if (firstResult.first == 0) backup.await() else primary.await()
            if (secondResult.isSuccess) {
                return@coroutineScope secondResult.getOrThrow()
            }
            val secondErr = secondResult.exceptionOrNull()!!
            if (secondErr is SilenceReadExhaustedException) {
                throw MediaSourceReadFailureException(MediaSourceReadFailure.TRANSPORT_INTERRUPTED)
            }
            throw secondErr
        } finally {
            primary.cancel()
            backup.cancel()
        }
    }

    private suspend fun readWithSilenceRetry(range: LongRange, registration: Registration): MediaByteRangeRead {
        val degraded = synchronized(registration.lock) { registration.degradedReadMode }
        val timeoutMs = if (degraded) {
            degradedReadTimeoutMs
        } else {
            val baseSeconds = silentReadTimeoutMs / 1000.0
            val latency = registration.pipeline?.snapshot()?.latencySeconds ?: baseSeconds
            (ReconnectBackoffPolicy.silenceTimeoutSeconds(baseSeconds, latency) * 1000.0).toLong()
        }
        val retryLimit = if (degraded) 0 else silentReadRetryLimit
        var attempt = 0
        while (true) {
            coroutineContext.ensureActive()
            try {
                val result = withTimeout(timeoutMs) {
                    registration.source.read(range)
                }
                synchronized(registration.lock) { registration.degradedReadMode = false }
                return result
            } catch (timeout: TimeoutCancellationException) {
                coroutineContext.ensureActive()
                attempt += 1
                if (attempt > retryLimit) {
                    synchronized(registration.lock) { registration.degradedReadMode = true }
                    MediaSourceDebugTrace.event { "bytestream.read.exhausted token=${registration.token.take(8)} offset=${range.first}" }
                    throw SilenceReadExhaustedException()
                }
                MediaSourceDebugTrace.event { "bytestream.read.retry token=${registration.token.take(8)} offset=${range.first} attempt=${attempt + 1}" }
            }
        }
    }

    private suspend fun sendChunked(
        registration: Registration,
        initial: MediaByteRangeRead?,
        output: OutputStream
    ): Boolean {
        return try {
            val header = "HTTP/1.1 200 OK\r\nAccept-Ranges: none\r\nContent-Type: application/octet-stream\r\nTransfer-Encoding: chunked\r\n\r\n"
            writeBytes(header.toByteArray(Charsets.UTF_8), output)
            var offset = 0L
            if (initial != null && initial.data.isNotEmpty()) {
                writeChunk(initial.data, output)
                offset = initial.data.size.toLong()
                recordSentBytes(initial.data.size)
                val len = initial.contentLength
                if (len != null && offset >= len) {
                    writeBytes("0\r\n\r\n".toByteArray(Charsets.UTF_8), output)
                    return true
                }
            }
            while (true) {
                coroutineContext.ensureActive()
                val result = pipelineRead(offset until (offset + registration.readChunkSize), registration)
                if (result.data.isEmpty()) break
                writeChunk(result.data, output)
                offset += result.data.size.toLong()
                recordSentBytes(result.data.size)
                val len = result.contentLength
                if (len != null && offset >= len) break
            }
            writeBytes("0\r\n\r\n".toByteArray(Charsets.UTF_8), output)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun writeChunk(data: ByteArray, output: OutputStream) {
        val prefix = "${data.size.toString(16)}\r\n".toByteArray(Charsets.UTF_8)
        output.write(prefix)
        output.write(data)
        output.write("\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeBytes(bytes: ByteArray, output: OutputStream) {
        output.write(bytes)
        output.flush()
    }

    private fun writeBytes(bytes: ByteArray, offset: Int, length: Int, output: OutputStream) {
        output.write(bytes, offset, length)
        output.flush()
    }

    private fun recordSentBytes(count: Int) {
        synchronized(lock) { statistics.bytesRead += count.toLong() }
    }

    private fun sendRangeNotSatisfiable(length: Long?, output: OutputStream) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 416 Range Not Satisfiable\r\n")
        if (length != null) {
            sb.append("Content-Range: bytes */").append(length).append("\r\n")
        }
        sb.append("Content-Length: 0\r\n\r\n")
        runCatching { writeBytes(sb.toString().toByteArray(Charsets.UTF_8), output) }
    }

    private fun sendError(status: Int, message: String, output: OutputStream) {
        val response = "HTTP/1.1 $status $message\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching { writeBytes(response.toByteArray(Charsets.UTF_8), output) }
    }

    private fun parseHeaders(lines: List<String>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (line in lines) {
            val sep = line.indexOf(':')
            if (sep <= 0) continue
            val name = line.substring(0, sep).trim().lowercase()
            val value = line.substring(sep + 1).trim()
            result[name] = value
        }
        return result
    }
}
