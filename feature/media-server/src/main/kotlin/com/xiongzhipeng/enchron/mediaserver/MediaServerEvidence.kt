package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.Locale

@Serializable
data class MediaServerSignInReceipt(
    val schema: String = SCHEMA_VALUE,
    val identityDigest: String,
    val serverID: String,
    val userID: String,
    val persisted: Boolean = true
) {
    companion object {
        const val SCHEMA_VALUE = "enchron.regression.emby-sign-in@1"
    }
}

sealed class MediaServerSignInError(message: String) : IOException(message) {
    data object IdentityDigestMismatch : MediaServerSignInError("The Emby runtime identity digest did not match.")
    data object InvalidIdentity : MediaServerSignInError("The Emby runtime identity document is invalid.")
    data object AuthenticatedIdentityMismatch : MediaServerSignInError("The authenticated Emby identity did not match the fixture authority.")
}

@Serializable
data class MediaServerAutomationRuntimeIdentity(
    val schema: String,
    val address: String,
    val username: String,
    val password: String,
    val serverID: String,
    val userID: String
) {
    companion object {
        const val SCHEMA_VALUE = "enchron.regression.emby-runtime-identity@1"
        val EXPECTED_KEYS: Set<String> = setOf("schema", "address", "username", "password", "serverID", "userID")
    }
}

@Serializable
data class MediaServerObservation<T>(
    val status: Status,
    val value: T? = null,
    val reason: String? = null
) {
    @Serializable
    enum class Status {
        OBSERVED,
        UNAVAILABLE,
        NOT_APPLICABLE
    }

    companion object {
        fun <T> observed(value: T): MediaServerObservation<T> =
            MediaServerObservation(status = Status.OBSERVED, value = value, reason = null)

        fun <T> unavailable(reason: String): MediaServerObservation<T> =
            MediaServerObservation(status = Status.UNAVAILABLE, value = null, reason = reason)

        fun <T> notApplicable(reason: String): MediaServerObservation<T> =
            MediaServerObservation(status = Status.NOT_APPLICABLE, value = null, reason = reason)
    }
}

enum class MediaServerHomeCardSurface(val rawValue: String) {
    POSTER("poster"),
    NEXT_UP("nextUp"),
    CONTINUE_WATCHING("continueWatching")
}

@Serializable
data class MediaServerHomeActivationEvidence(
    val surface: String,
    val cardIdentifier: String,
    val itemID: String,
    val itemKind: String,
    val resultingItemID: String
)

@Serializable
data class MediaServerDetailEvidence(
    val itemID: String,
    val itemKind: String,
    val seriesID: String?,
    val declaredSeasonIDs: List<String>,
    val selectedSeasonID: String?,
    val episodeIDs: List<String>,
    val playbackActionIDs: List<String>,
    val primaryPlaybackItemID: String?
)

@Serializable
data class MediaServerSeasonTransitionEvidence(
    val seriesID: String,
    val declaredSeasonIDs: List<String>,
    val requestedSeasonID: String,
    val beforeSelectedSeasonID: String?,
    val beforeEpisodeIDs: List<String>,
    val afterSelectedSeasonID: String?,
    val afterEpisodeIDs: List<String>
)

data class MediaServerArtworkLoadRequest(
    val itemId: String,
    val imageType: MediaServerImageType,
    val imageTag: String,
    val url: String
)

@Serializable
data class MediaServerArtworkNetworkEvidence(
    val statusCode: Int,
    val responseDigest: String,
    val responseBytes: Int,
    val sanitizedResponseURL: MediaServerObservation<String>
)

@Serializable
data class MediaServerArtworkPersistedEvidence(
    val artworkKey: String,
    val digest: String,
    val bytes: Int,
    val width: Int,
    val height: Int
)

@Serializable
data class MediaServerArtworkEvidence(
    val itemID: String,
    val imageType: String,
    val imageTag: String,
    val sanitizedRequestURL: String?,
    val cacheKey: String,
    val alternateTagCacheKey: String?,
    val cacheHit: MediaServerObservation<Boolean>,
    val network: MediaServerObservation<MediaServerArtworkNetworkEvidence>,
    val persistedCache: MediaServerObservation<MediaServerArtworkPersistedEvidence>,
    val loopbackHitCount: MediaServerObservation<Int>
)

data class MediaServerArtworkKey(val storageKey: String) {
    companion object {
        fun forRemoteImageUrl(url: String): MediaServerArtworkKey =
            MediaServerArtworkKey(sha256Hex("alpha-aware|$url".toByteArray(Charsets.UTF_8)))

        fun forNamespace(namespace: String, identity: String): MediaServerArtworkKey =
            MediaServerArtworkKey(sha256Hex("$namespace|$identity".toByteArray(Charsets.UTF_8)))

        fun forMediaServerItem(serverId: String, itemId: String, imageTag: String): MediaServerArtworkKey =
            MediaServerArtworkKey(sha256Hex("emby|$serverId|$itemId|$imageTag".toByteArray(Charsets.UTF_8)))
    }
}

data class DecodedArtworkImage(
    val width: Int,
    val height: Int,
    val hasAlpha: Boolean,
    val rawBytes: ByteArray
) {
    val estimatedMemoryBytes: Int
        get() = maxOf(1, width * height * 4)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DecodedArtworkImage) return false
        return width == other.width &&
            height == other.height &&
            hasAlpha == other.hasAlpha &&
            rawBytes.contentEquals(other.rawBytes)
    }

    override fun hashCode(): Int {
        var result = width
        result = 31 * result + height
        result = 31 * result + hasAlpha.hashCode()
        result = 31 * result + rawBytes.contentHashCode()
        return result
    }
}

data class MediaServerArtworkStoredIdentity(
    val artworkKey: String,
    val digest: String,
    val bytes: Int,
    val width: Int,
    val height: Int
)

object ArtworkImageCodec {
    fun decode(rawBytes: ByteArray, maxPixelSize: Int? = null): DecodedArtworkImage? {
        val png = parsePngHeader(rawBytes)
        val jpeg = if (png == null) parseJpegHeader(rawBytes) else null
        val header = png ?: jpeg ?: return null
        val (origW, origH, hasAlpha) = header
        if (origW <= 0 || origH <= 0) return null
        val (scaledW, scaledH) = if (maxPixelSize != null && maxPixelSize > 0 && maxOf(origW, origH) > maxPixelSize) {
            val scale = maxPixelSize.toDouble() / maxOf(origW, origH).toDouble()
            maxOf(1, (origW * scale).toInt()) to maxOf(1, (origH * scale).toInt())
        } else {
            origW to origH
        }
        return DecodedArtworkImage(
            width = scaledW,
            height = scaledH,
            hasAlpha = hasAlpha,
            rawBytes = rawBytes
        )
    }

    private fun parsePngHeader(data: ByteArray): Triple<Int, Int, Boolean>? {
        if (data.size < 26) return null
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in sig.indices) {
            if (data[i] != sig[i]) return null
        }
        val width = readInt32Be(data, 16)
        val height = readInt32Be(data, 20)
        val colorType = data[25].toInt() and 0xFF
        val hasAlpha = colorType == 4 || colorType == 6
        return Triple(width, height, hasAlpha)
    }

    private fun parseJpegHeader(data: ByteArray): Triple<Int, Int, Boolean>? {
        if (data.size < 4) return null
        if ((data[0].toInt() and 0xFF) != 0xFF || (data[1].toInt() and 0xFF) != 0xD8) return null
        var offset = 2
        while (offset + 4 < data.size) {
            if ((data[offset].toInt() and 0xFF) != 0xFF) {
                offset++
                continue
            }
            while (offset < data.size && (data[offset].toInt() and 0xFF) == 0xFF) {
                offset++
            }
            if (offset >= data.size) break
            val marker = data[offset].toInt() and 0xFF
            offset++
            if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || marker in 0xD0..0xD7) continue
            if (offset + 2 > data.size) break
            val length = readUInt16Be(data, offset)
            if (length < 2 || offset + length > data.size) break
            val isSof = marker in listOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)
            if (isSof && length >= 7) {
                val height = readUInt16Be(data, offset + 3)
                val width = readUInt16Be(data, offset + 5)
                return Triple(width, height, false)
            }
            offset += length
        }
        return null
    }

    private fun readInt32Be(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    private fun readUInt16Be(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }
}

class MediaServerArtworkCache(
    private val rootDir: File,
    val memoryTotalCostLimit: Int = MEMORY_COST_LIMIT
) {
    private val lock = Any()
    private val memory = LinkedHashMap<String, DecodedArtworkImage>(32, 0.75f, true)
    private var currentMemoryCost = 0

    init {
        if (!rootDir.exists()) {
            rootDir.mkdirs()
        }
    }

    fun store(image: DecodedArtworkImage, rawData: ByteArray = image.rawBytes, key: MediaServerArtworkKey) {
        val target = diskFile(key)
        target.parentFile?.mkdirs()
        target.writeBytes(rawData)
        putInMemory(memoryKey(key, null), image)
    }

    fun image(key: MediaServerArtworkKey, maxPixelSize: Int? = null): DecodedArtworkImage? {
        val mKey = memoryKey(key, maxPixelSize)
        synchronized(lock) {
            memory[mKey]?.let { return it }
        }
        val file = diskFile(key)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val decoded = ArtworkImageCodec.decode(bytes, maxPixelSize) ?: return null
        putInMemory(mKey, decoded)
        return decoded
    }

    suspend fun loadImage(key: MediaServerArtworkKey, maxPixelSize: Int? = null): DecodedArtworkImage? =
        withContext(Dispatchers.IO) {
            image(key, maxPixelSize)
        }

    fun storedIdentity(key: MediaServerArtworkKey): MediaServerArtworkStoredIdentity? {
        val file = diskFile(key)
        if (!file.isFile) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        val decoded = ArtworkImageCodec.decode(bytes) ?: return null
        return MediaServerArtworkStoredIdentity(
            artworkKey = key.storageKey,
            digest = "sha256:${sha256Hex(bytes)}",
            bytes = bytes.size,
            width = decoded.width,
            height = decoded.height
        )
    }

    private fun diskFile(key: MediaServerArtworkKey): File = File(rootDir, key.storageKey)

    private fun memoryKey(key: MediaServerArtworkKey, maxPixelSize: Int?): String =
        if (maxPixelSize == null) key.storageKey else "${key.storageKey}@$maxPixelSize"

    private fun putInMemory(mKey: String, image: DecodedArtworkImage) {
        synchronized(lock) {
            memory.remove(mKey)?.let { currentMemoryCost -= it.estimatedMemoryBytes }
            memory[mKey] = image
            currentMemoryCost += image.estimatedMemoryBytes
            val iter = memory.entries.iterator()
            while (currentMemoryCost > memoryTotalCostLimit && iter.hasNext()) {
                val eldest = iter.next()
                currentMemoryCost -= eldest.value.estimatedMemoryBytes
                iter.remove()
            }
        }
    }

    companion object {
        const val MEMORY_COST_LIMIT: Int = 64 * 1024 * 1024

        fun carriesAlpha(image: DecodedArtworkImage): Boolean = image.hasAlpha
    }
}

class MediaServerArtworkImageLoader(
    private val httpClient: OkHttpClient,
    private val imageProvider: (String) -> DecodedArtworkImage? = { null },
    private val imageStorer: (String, DecodedArtworkImage) -> Unit = { _, _ -> }
) {
    private val decodedCacheLock = Any()
    private val decodedCache = LinkedHashMap<String, DecodedArtworkImage>()
    private val coalescerMutex = Mutex()
    private val inFlight = HashMap<String, CompletableDeferred<DecodedArtworkImage>>()

    fun clearCache() {
        synchronized(decodedCacheLock) {
            decodedCache.clear()
        }
    }

    fun cachedImage(url: String, maxPixelSize: Int? = null): DecodedArtworkImage? {
        val key = cacheKey(url, maxPixelSize)
        return synchronized(decodedCacheLock) { decodedCache[key] }
    }

    suspend fun image(url: String, maxPixelSize: Int? = null): DecodedArtworkImage {
        val key = cacheKey(url, maxPixelSize)
        synchronized(decodedCacheLock) {
            decodedCache[key]?.let { return it }
        }
        val (deferred, isOwner) = coalescerMutex.withLock {
            val existing = inFlight[key]
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableDeferred<DecodedArtworkImage>()
                inFlight[key] = created
                created to true
            }
        }
        if (!isOwner) {
            return deferred.await()
        }
        return try {
            val resolved = withContext(Dispatchers.IO) {
                imageProvider(url)?.let { fromDisk ->
                    if (maxPixelSize != null) {
                        ArtworkImageCodec.decode(fromDisk.rawBytes, maxPixelSize) ?: fromDisk
                    } else {
                        fromDisk
                    }
                } ?: fetchFromNetwork(url, maxPixelSize)
            }
            synchronized(decodedCacheLock) {
                decodedCache[key] = resolved
            }
            deferred.complete(resolved)
            resolved
        } catch (err: Throwable) {
            deferred.completeExceptionally(err)
            throw err
        } finally {
            coalescerMutex.withLock {
                inFlight.remove(key)
            }
        }
    }

    private fun fetchFromNetwork(url: String, maxPixelSize: Int?): DecodedArtworkImage {
        val req = Request.Builder().url(url).get().build()
        val bytes = httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.bytes() ?: throw MediaServerError.InvalidResponse
        }
        val full = ArtworkImageCodec.decode(bytes) ?: throw MediaServerError.InvalidResponse
        imageStorer(url, full)
        return if (maxPixelSize != null) {
            ArtworkImageCodec.decode(bytes, maxPixelSize) ?: full
        } else {
            full
        }
    }

    private fun cacheKey(url: String, maxPixelSize: Int?): String =
        if (maxPixelSize == null) url else "$url#$maxPixelSize"
}

class MediaServerArtworkEvidenceLoader(
    private val cache: MediaServerArtworkCache,
    private val httpClient: OkHttpClient
) {
    suspend fun load(request: MediaServerArtworkLoadRequest): MediaServerArtworkEvidence {
        val key = MediaServerArtworkKey.forRemoteImageUrl(request.url)
        val sanitizedUrl = sanitizedUrl(request.url, request)
        val alternateKey = alternateTagCacheKey(request)
        if (sanitizedUrl == null) {
            return MediaServerArtworkEvidence(
                itemID = request.itemId,
                imageType = request.imageType.wireValue,
                imageTag = request.imageTag,
                sanitizedRequestURL = null,
                cacheKey = key.storageKey,
                alternateTagCacheKey = alternateKey,
                cacheHit = MediaServerObservation.unavailable("request-route-invalid"),
                network = MediaServerObservation.unavailable("request-route-invalid"),
                persistedCache = MediaServerObservation.unavailable("request-route-invalid"),
                loopbackHitCount = MediaServerObservation.unavailable("request-route-invalid")
            )
        }
        if (cache.image(key) != null) {
            return MediaServerArtworkEvidence(
                itemID = request.itemId,
                imageType = request.imageType.wireValue,
                imageTag = request.imageTag,
                sanitizedRequestURL = sanitizedUrl,
                cacheKey = key.storageKey,
                alternateTagCacheKey = alternateKey,
                cacheHit = MediaServerObservation.observed(true),
                network = MediaServerObservation.notApplicable("persisted-cache-hit"),
                persistedCache = persistedEvidence(key),
                loopbackHitCount = MediaServerObservation.notApplicable("no-network-request")
            )
        }
        return withContext(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(request.url).get().build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        return@withContext failure(
                            request = request,
                            key = key,
                            sanitizedUrl = sanitizedUrl,
                            alternateKey = alternateKey,
                            reason = "http-status-${resp.code}"
                        )
                    }
                    val bytes = resp.body?.bytes() ?: ByteArray(0)
                    val decoded = ArtworkImageCodec.decode(bytes)
                        ?: return@withContext failure(
                            request = request,
                            key = key,
                            sanitizedUrl = sanitizedUrl,
                            alternateKey = alternateKey,
                            reason = "response-image-invalid"
                        )
                    cache.store(decoded, bytes, key)
                    val digest = sha256Hex(bytes)
                    val respSanitized = sanitizedUrl(resp.request.url.toString(), request)
                    MediaServerArtworkEvidence(
                        itemID = request.itemId,
                        imageType = request.imageType.wireValue,
                        imageTag = request.imageTag,
                        sanitizedRequestURL = sanitizedUrl,
                        cacheKey = key.storageKey,
                        alternateTagCacheKey = alternateKey,
                        cacheHit = MediaServerObservation.observed(false),
                        network = MediaServerObservation.observed(
                            MediaServerArtworkNetworkEvidence(
                                statusCode = resp.code,
                                responseDigest = "sha256:$digest",
                                responseBytes = bytes.size,
                                sanitizedResponseURL = if (respSanitized != null) {
                                    MediaServerObservation.observed(respSanitized)
                                } else {
                                    MediaServerObservation.unavailable("response-route-cannot-be-safely-exposed")
                                }
                            )
                        ),
                        persistedCache = persistedEvidence(key),
                        loopbackHitCount = MediaServerObservation.observed(if (isLoopback(request.url)) 1 else 0)
                    )
                }
            } catch (_: Throwable) {
                failure(
                    request = request,
                    key = key,
                    sanitizedUrl = sanitizedUrl,
                    alternateKey = alternateKey,
                    reason = "request-failed-unknown",
                    responseWasObserved = false
                )
            }
        }
    }

    private fun persistedEvidence(key: MediaServerArtworkKey): MediaServerObservation<MediaServerArtworkPersistedEvidence> {
        val identity = cache.storedIdentity(key)
            ?: return MediaServerObservation.unavailable("persisted-cache-entry-missing")
        return MediaServerObservation.observed(
            MediaServerArtworkPersistedEvidence(
                artworkKey = identity.artworkKey,
                digest = identity.digest,
                bytes = identity.bytes,
                width = identity.width,
                height = identity.height
            )
        )
    }

    private fun failure(
        request: MediaServerArtworkLoadRequest,
        key: MediaServerArtworkKey,
        sanitizedUrl: String,
        alternateKey: String?,
        reason: String,
        responseWasObserved: Boolean = true
    ): MediaServerArtworkEvidence {
        val loopback = isLoopback(request.url)
        return MediaServerArtworkEvidence(
            itemID = request.itemId,
            imageType = request.imageType.wireValue,
            imageTag = request.imageTag,
            sanitizedRequestURL = sanitizedUrl,
            cacheKey = key.storageKey,
            alternateTagCacheKey = alternateKey,
            cacheHit = MediaServerObservation.observed(false),
            network = MediaServerObservation.unavailable(reason),
            persistedCache = MediaServerObservation.unavailable("network-load-did-not-persist"),
            loopbackHitCount = if (loopback && !responseWasObserved) {
                MediaServerObservation.unavailable("loopback-request-arrival-not-observed")
            } else {
                MediaServerObservation.observed(if (loopback) 1 else 0)
            }
        )
    }

    companion object {
        private val PLEX_ARTWORK_REGEX = Regex("""^/library/(metadata|collections)/[0-9]+/(thumb|art|clearLogo|squareArt)(/[0-9]+)?$""")
        private val PUBLIC_QUERY_NAMES = setOf("Tag", "MaxWidth", "MaxHeight")

        fun sanitizedUrl(rawUrl: String, request: MediaServerArtworkLoadRequest): String? {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "http" && parsed.scheme != "https") return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty() || parsed.fragment != null) return null
            if (parsed.encodedPath == request.imageTag && PLEX_ARTWORK_REGEX.matches(parsed.encodedPath)) {
                return parsed.newBuilder().query(null).build().toString()
            }
            val expectedSuffix = "/Items/${request.itemId}/Images/${request.imageType.wireValue}"
            if (!parsed.encodedPath.endsWith(expectedSuffix)) return null
            val builder = parsed.newBuilder().query(null)
            var matchedTag = false
            for (i in 0 until parsed.querySize) {
                val name = parsed.queryParameterName(i)
                val value = parsed.queryParameterValue(i)
                if (name in PUBLIC_QUERY_NAMES) {
                    builder.addQueryParameter(name, value)
                    if (name == "Tag" && value == request.imageTag) {
                        matchedTag = true
                    }
                }
            }
            return if (matchedTag) builder.build().toString() else null
        }

        fun alternateTagCacheKey(request: MediaServerArtworkLoadRequest): String? {
            val parsed = request.url.toHttpUrlOrNull() ?: return null
            if (parsed.encodedPath == request.imageTag && parsed.encodedPath.startsWith("/library/")) {
                val alt = parsed.newBuilder().encodedPath(parsed.encodedPath + "-alternate").build().toString()
                return MediaServerArtworkKey.forRemoteImageUrl(alt).storageKey
            }
            val hasTag = (0 until parsed.querySize).any { parsed.queryParameterName(it) == "Tag" }
            if (!hasTag) return null
            val builder = parsed.newBuilder().query(null)
            for (i in 0 until parsed.querySize) {
                val name = parsed.queryParameterName(i)
                val value = parsed.queryParameterValue(i).orEmpty()
                if (name == "Tag") {
                    builder.addQueryParameter("Tag", "$value-alternate")
                } else {
                    builder.addQueryParameter(name, value)
                }
            }
            return MediaServerArtworkKey.forRemoteImageUrl(builder.build().toString()).storageKey
        }

        private fun isLoopback(rawUrl: String): Boolean {
            val host = rawUrl.toHttpUrlOrNull()?.host?.lowercase(Locale.US) ?: return false
            return host == "localhost" || host == "127.0.0.1" || host == "::1"
        }
    }
}

class MediaServerPlaybackEvidence(report: MediaServerAcceptedPlaybackReport) {
    val serverId: String = report.serverId
    val userId: String = report.userId
    val itemId: String = report.itemId
    val mediaSourceId: String = report.mediaSourceId
    val playSessionId: String = report.playSessionId

    var activePositionTicks: Long? = if (report.event == MediaServerAcceptedPlaybackReport.Event.STARTED) report.positionTicks else null
        private set
    var latestPositionTicks: Long = report.positionTicks
        private set
    var exitPositionTicks: Long? = if (report.event == MediaServerAcceptedPlaybackReport.Event.STOPPED) report.positionTicks else null
        private set
    var acceptedProgressReportCount: Int = if (report.event == MediaServerAcceptedPlaybackReport.Event.PROGRESS) 1 else 0
        private set
    private val _acceptedReports = mutableListOf(report)
    val acceptedReports: List<MediaServerAcceptedPlaybackReport> get() = _acceptedReports.toList()
    var totalAcceptedReportCount: Int = 1
        private set

    val acceptedReportsWereTruncated: Boolean
        get() = totalAcceptedReportCount > _acceptedReports.size

    fun record(report: MediaServerAcceptedPlaybackReport) {
        if (report.serverId != serverId ||
            report.userId != userId ||
            report.itemId != itemId ||
            report.mediaSourceId != mediaSourceId ||
            report.playSessionId != playSessionId
        ) {
            return
        }
        if (report.event == MediaServerAcceptedPlaybackReport.Event.STARTED) {
            activePositionTicks = report.positionTicks
        }
        if (report.event == MediaServerAcceptedPlaybackReport.Event.PROGRESS) {
            acceptedProgressReportCount += 1
        }
        if (report.event == MediaServerAcceptedPlaybackReport.Event.STOPPED) {
            exitPositionTicks = report.positionTicks
        }
        latestPositionTicks = report.positionTicks
        totalAcceptedReportCount += 1
        _acceptedReports.add(report)
        if (_acceptedReports.size > RETAINED_REPORT_LIMIT) {
            _acceptedReports.removeAt(0)
        }
    }

    companion object {
        private const val RETAINED_REPORT_LIMIT = 64
    }
}

class MediaServerEvidenceJournal {
    private val _homeActivations = mutableListOf<MediaServerHomeActivationEvidence>()
    val homeActivations: List<MediaServerHomeActivationEvidence> get() = _homeActivations.toList()

    var detail: MediaServerDetailEvidence? = null
        private set

    private val _seasonTransitions = mutableListOf<MediaServerSeasonTransitionEvidence>()
    val seasonTransitions: List<MediaServerSeasonTransitionEvidence> get() = _seasonTransitions.toList()

    private val _preparedPlaybacks = mutableListOf<MediaServerPreparedPlaybackEvidence>()
    val preparedPlaybacks: List<MediaServerPreparedPlaybackEvidence> get() = _preparedPlaybacks.toList()

    private val _playbackSessions = mutableListOf<MediaServerPlaybackEvidence>()
    val playbackSessions: List<MediaServerPlaybackEvidence> get() = _playbackSessions.toList()

    private val _artworkLoads = mutableListOf<MediaServerArtworkEvidence>()
    val artworkLoads: List<MediaServerArtworkEvidence> get() = _artworkLoads.toList()

    fun recordHomeActivation(
        surface: MediaServerHomeCardSurface,
        cardIdentifier: String,
        item: MediaServerLibraryItem,
        resultingItemId: String
    ) {
        _homeActivations.add(
            MediaServerHomeActivationEvidence(
                surface = surface.rawValue,
                cardIdentifier = cardIdentifier,
                itemID = item.metadata.id,
                itemKind = item.evidenceKindName,
                resultingItemID = resultingItemId
            )
        )
        trim(_homeActivations)
    }

    fun recordDetail(
        item: MediaServerLibraryItem,
        children: MediaServerDetailChildren,
        primaryPlaybackItem: MediaServerLibraryItem?
    ) {
        val seasons: List<MediaServerSeason>
        val selectedSeasonId: String?
        val episodes: List<MediaServerEpisode>
        when (children) {
            is MediaServerDetailChildren.Seasons -> {
                seasons = children.all
                selectedSeasonId = children.selected
                episodes = children.episodes
            }
            is MediaServerDetailChildren.Episodes -> {
                seasons = emptyList()
                selectedSeasonId = item.seasonOrNull?.metadata?.id
                episodes = children.episodes
            }
            MediaServerDetailChildren.None, is MediaServerDetailChildren.Collection -> {
                seasons = emptyList()
                selectedSeasonId = null
                episodes = emptyList()
            }
        }
        val seriesId = when (item) {
            is MediaServerLibraryItem.Series -> item.metadata.id
            is MediaServerLibraryItem.Season -> item.season.seriesId
            is MediaServerLibraryItem.Episode -> item.episode.seriesId
            is MediaServerLibraryItem.Movie, is MediaServerLibraryItem.BoxSet -> null
        }
        val playbackActionIds = if (primaryPlaybackItem == null) emptyList() else listOf("Emby-Detail-Play")
        detail = MediaServerDetailEvidence(
            itemID = item.metadata.id,
            itemKind = item.evidenceKindName,
            seriesID = seriesId,
            declaredSeasonIDs = seasons.map { it.metadata.id },
            selectedSeasonID = selectedSeasonId,
            episodeIDs = episodes.map { it.metadata.id },
            playbackActionIDs = playbackActionIds,
            primaryPlaybackItemID = primaryPlaybackItem?.metadata?.id
        )
    }

    fun recordSeasonTransition(
        seriesId: String,
        declaredSeasons: List<MediaServerSeason>,
        requestedSeasonId: String,
        beforeSelectedSeasonId: String?,
        beforeEpisodes: List<MediaServerEpisode>,
        afterSelectedSeasonId: String?,
        afterEpisodes: List<MediaServerEpisode>
    ) {
        _seasonTransitions.add(
            MediaServerSeasonTransitionEvidence(
                seriesID = seriesId,
                declaredSeasonIDs = declaredSeasons.map { it.metadata.id },
                requestedSeasonID = requestedSeasonId,
                beforeSelectedSeasonID = beforeSelectedSeasonId,
                beforeEpisodeIDs = beforeEpisodes.map { it.metadata.id },
                afterSelectedSeasonID = afterSelectedSeasonId,
                afterEpisodeIDs = afterEpisodes.map { it.metadata.id }
            )
        )
        trim(_seasonTransitions)
    }

    fun recordPreparedPlayback(evidence: MediaServerPreparedPlaybackEvidence) {
        _preparedPlaybacks.add(evidence)
        trim(_preparedPlaybacks)
    }

    fun recordAcceptedPlaybackReport(report: MediaServerAcceptedPlaybackReport) {
        val existing = _playbackSessions.firstOrNull {
            it.serverId == report.serverId &&
                it.userId == report.userId &&
                it.itemId == report.itemId &&
                it.mediaSourceId == report.mediaSourceId &&
                it.playSessionId == report.playSessionId
        }
        if (existing != null) {
            existing.record(report)
        } else {
            _playbackSessions.add(MediaServerPlaybackEvidence(report))
            trim(_playbackSessions)
        }
    }

    fun recordArtwork(evidence: MediaServerArtworkEvidence) {
        _artworkLoads.add(evidence)
        trim(_artworkLoads)
    }

    private fun <T> trim(list: MutableList<T>) {
        if (list.size > RETAINED_ENTRY_LIMIT) {
            val excess = list.size - RETAINED_ENTRY_LIMIT
            repeat(excess) { list.removeAt(0) }
        }
    }

    companion object {
        private const val RETAINED_ENTRY_LIMIT = 64
    }
}

class MediaServerAccessibilityEvidence(
    server: MediaServerAuthenticatedServer,
    navigation: MediaServerNavigationModel,
    libraries: List<MediaServerLibraryView>,
    shelves: List<MediaServerDomainHomeShelf>,
    homeIsLoading: Boolean,
    homeErrorMessage: String?,
    journal: MediaServerEvidenceJournal
) {
    @Serializable
    data class Document(
        val schema: String,
        val account: Account,
        val navigation: Navigation,
        val libraries: List<Library>,
        val home: Home,
        val detail: MediaServerObservation<MediaServerDetailEvidence>,
        val seasonTransitions: List<MediaServerSeasonTransitionEvidence>,
        val preparedPlaybacks: List<PreparedPlayback>,
        val playbackSessions: List<PlaybackSession>,
        val artworkLoads: List<MediaServerArtworkEvidence>,
        val fixtureDigest: MediaServerObservation<String>,
        val localViewingStateWriteCount: MediaServerObservation<Int>,
        val productDeadlineSeconds: Int,
        val harnessLivenessDeadlineSeconds: Int
    ) {
        @Serializable
        data class Account(
            val provider: String,
            val serverID: String,
            val userID: String
        )

        @Serializable
        data class Navigation(
            val destination: String,
            val pathItemIDs: List<String>
        )

        @Serializable
        data class Library(
            val id: String,
            val name: String,
            val collectionType: MediaServerObservation<String>
        )

        @Serializable
        data class ShelfItem(
            val itemID: String,
            val itemKind: String,
            val serverProgressTicks: MediaServerObservation<Long>
        )

        @Serializable
        data class Shelf(
            val kind: String,
            val libraryID: String?,
            val title: String,
            val items: List<ShelfItem>
        )

        @Serializable
        data class Home(
            val isLoading: Boolean,
            val error: MediaServerObservation<String>,
            val shelves: List<Shelf>,
            val activations: List<MediaServerHomeActivationEvidence>
        )

        @Serializable
        data class PreparedPlayback(
            val serverID: String,
            val userID: String,
            val itemID: String,
            val mediaSourceID: String,
            val playSessionID: String,
            val requestedAction: String,
            val freshServerProgressTicks: MediaServerObservation<Long>,
            val appliedStartTicks: Long
        )

        @Serializable
        data class AcceptedReport(
            val event: String,
            val positionTicks: Long
        )

        @Serializable
        data class PlaybackSession(
            val serverID: String,
            val userID: String,
            val itemID: String,
            val mediaSourceID: String,
            val playSessionID: String,
            val acceptedReports: List<AcceptedReport>,
            val totalAcceptedReportCount: Int,
            val acceptedReportsWereTruncated: Boolean,
            val latestPositionTicks: Long,
            val exitPositionTicks: MediaServerObservation<Long>,
            val serverReadbackProgressTicks: MediaServerObservation<Long>
        )
    }

    val document: Document = Document(
        schema = SCHEMA_VALUE,
        account = Document.Account(
            provider = server.kind.rawValue,
            serverID = server.id,
            userID = server.userId
        ),
        navigation = Document.Navigation(
            destination = navigation.destination.id,
            pathItemIDs = navigation.path.map { it.metadata.id }
        ),
        libraries = libraries.map { lib ->
            Document.Library(
                id = lib.id,
                name = lib.name,
                collectionType = lib.collectionType?.let { MediaServerObservation.observed(it) }
                    ?: MediaServerObservation.unavailable("server-did-not-declare-collection-type")
            )
        },
        home = Document.Home(
            isLoading = homeIsLoading,
            error = homeErrorMessage?.let { MediaServerObservation.observed(it) }
                ?: MediaServerObservation.notApplicable("home-refresh-has-no-error"),
            shelves = shelves.map(::shelfDocument),
            activations = journal.homeActivations
        ),
        detail = journal.detail?.let { MediaServerObservation.observed(it) }
            ?: MediaServerObservation.unavailable("no-detail-refresh-observed"),
        seasonTransitions = journal.seasonTransitions,
        preparedPlaybacks = journal.preparedPlaybacks.map { e ->
            Document.PreparedPlayback(
                serverID = e.serverId,
                userID = e.userId,
                itemID = e.itemId,
                mediaSourceID = e.mediaSourceId,
                playSessionID = e.playSessionId,
                requestedAction = e.requestedAction.rawValue,
                freshServerProgressTicks = e.freshServerProgressTicks?.let { MediaServerObservation.observed(it) }
                    ?: MediaServerObservation.unavailable("fresh-item-response-omitted-user-progress"),
                appliedStartTicks = e.appliedStartTicks
            )
        },
        playbackSessions = journal.playbackSessions.map { e ->
            Document.PlaybackSession(
                serverID = e.serverId,
                userID = e.userId,
                itemID = e.itemId,
                mediaSourceID = e.mediaSourceId,
                playSessionID = e.playSessionId,
                acceptedReports = e.acceptedReports.map { r ->
                    Document.AcceptedReport(event = r.event.rawValue, positionTicks = r.positionTicks)
                },
                totalAcceptedReportCount = e.totalAcceptedReportCount,
                acceptedReportsWereTruncated = e.acceptedReportsWereTruncated,
                latestPositionTicks = e.latestPositionTicks,
                exitPositionTicks = e.exitPositionTicks?.let { MediaServerObservation.observed(it) }
                    ?: MediaServerObservation.unavailable("server-has-not-accepted-stopped-report"),
                serverReadbackProgressTicks = MediaServerObservation.unavailable("post-report-item-readback-not-observed")
            )
        },
        artworkLoads = journal.artworkLoads,
        fixtureDigest = MediaServerObservation.unavailable("fixture-identity-is-host-runner-authority"),
        localViewingStateWriteCount = MediaServerObservation.unavailable("local-viewing-storage-is-outside-emby-authority"),
        productDeadlineSeconds = PRODUCT_DEADLINE_SECONDS,
        harnessLivenessDeadlineSeconds = HARNESS_LIVENESS_DEADLINE_SECONDS
    )

    val accessibilityValue: String
        get() = json.encodeToString(document)

    private fun shelfDocument(shelf: MediaServerDomainHomeShelf): Document.Shelf {
        val (kindName, libraryId) = when (val k = shelf.kind) {
            MediaServerDomainHomeShelf.Kind.ContinueWatching -> "continueWatching" to null
            MediaServerDomainHomeShelf.Kind.NextUp -> "nextUp" to null
            is MediaServerDomainHomeShelf.Kind.RecentlyAdded -> "recentlyAdded" to k.libraryId
        }
        return Document.Shelf(
            kind = kindName,
            libraryID = libraryId,
            title = shelf.title,
            items = shelf.items.map { item ->
                Document.ShelfItem(
                    itemID = item.metadata.id,
                    itemKind = item.evidenceKindName,
                    serverProgressTicks = item.metadata.userData?.playbackPositionTicks
                        ?.let { MediaServerObservation.observed(it) }
                        ?: MediaServerObservation.unavailable("server-item-omitted-user-progress")
                )
            }
        )
    }

    companion object {
        const val SCHEMA_VALUE = "enchron.emby.accessibility-evidence@2"
        const val PRODUCT_DEADLINE_SECONDS = 45
        const val HARNESS_LIVENESS_DEADLINE_SECONDS = 90
        private val json = Json { encodeDefaults = true }
    }
}
