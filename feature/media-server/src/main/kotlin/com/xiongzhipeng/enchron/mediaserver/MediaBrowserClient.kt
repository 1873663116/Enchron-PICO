package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.BufferedMediaByteSource
import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.ResilientMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

class MediaBrowserClient(
    private val config: MediaServerConfig,
    private val accessToken: String? = null,
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null,
    val dialect: MediaBrowserDialect = if (config.kind == MediaServerKind.JELLYFIN) MediaBrowserDialect.JELLYFIN else MediaBrowserDialect.EMBY,
    private val clientIdentity: MediaServerClientIdentity = MediaServerClientIdentity(deviceId = config.clientDeviceId),
    private val failureDiagnoser: RemoteConnectionFailureDiagnoser = RemoteConnectionFailureDiagnoser.DEFAULT
) : MediaServerClientProtocol {

    constructor(
        dialect: MediaBrowserDialect = MediaBrowserDialect.EMBY,
        clientIdentity: MediaServerClientIdentity = MediaServerClientIdentity(),
        httpClient: OkHttpClient? = null,
        trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
        cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
        failureDiagnoser: RemoteConnectionFailureDiagnoser = RemoteConnectionFailureDiagnoser.DEFAULT
    ) : this(
        config = MediaServerConfig(
            id = dialect.name.lowercase(Locale.US),
            kind = if (dialect == MediaBrowserDialect.EMBY) MediaServerKind.EMBY else MediaServerKind.JELLYFIN,
            displayName = if (dialect == MediaBrowserDialect.EMBY) "Emby" else "Jellyfin",
            baseUrl = "http://localhost",
            clientDeviceId = clientIdentity.deviceId
        ),
        accessToken = null,
        trustPolicy = trustPolicy,
        cleartextPolicy = cleartextPolicy,
        customClient = httpClient,
        dialect = dialect,
        clientIdentity = clientIdentity,
        failureDiagnoser = failureDiagnoser
    )

    override val kind: MediaServerKind
        get() = if (dialect == MediaBrowserDialect.EMBY) MediaServerKind.EMBY else MediaServerKind.JELLYFIN

    private val base: String = run {
        val trimmed = config.baseUrl.trim().trimEnd('/')
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        if (dialect == MediaBrowserDialect.EMBY && !withScheme.lowercase(Locale.US).endsWith("/emby")) {
            "$withScheme/emby"
        } else {
            withScheme
        }
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun clientFor(targetUrl: String): OkHttpClient {
        if (customClient != null) return customClient
        val uri = runCatching { URI(targetUrl) }.getOrNull() ?: throw MediaServerError.InvalidBaseAddress
        if (!cleartextPolicy.authorizeBlocking(uri)) {
            throw IOException("Cleartext exposure requires user confirmation for ${uri.host.orEmpty()}")
        }
        return trustPolicy.buildOkHttpClient(uri.host.orEmpty())
    }

    private fun authHeaderName(): String =
        if (dialect == MediaBrowserDialect.JELLYFIN) "Authorization" else "X-Emby-Authorization"

    fun authorizationHeader(tokenOverride: String? = accessToken, userIdOverride: String? = null): String {
        val parts = mutableListOf<String>()
        if (!userIdOverride.isNullOrBlank()) {
            parts.add("""UserId="$userIdOverride"""")
        }
        parts.add("""Client="${clientIdentity.name}"""")
        parts.add("""Device="${clientIdentity.deviceName}"""")
        parts.add("""DeviceId="${clientIdentity.deviceId}"""")
        parts.add("""Version="${clientIdentity.version}"""")
        if (!tokenOverride.isNullOrBlank()) {
            parts.add("""Token="$tokenOverride"""")
        }
        return "MediaBrowser " + parts.joinToString(", ")
    }

    private fun applyRequestHeaders(
        builder: Request.Builder,
        tokenOverride: String? = accessToken,
        userIdOverride: String? = null
    ): Request.Builder {
        val auth = authorizationHeader(tokenOverride, userIdOverride)
        builder.header(authHeaderName(), auth)
        if (!tokenOverride.isNullOrBlank()) {
            builder.header("X-Emby-Token", tokenOverride)
        }
        return builder
    }

    fun normalizeAddress(address: String): String {
        val parsed = address.trim().toHttpUrlOrNull() ?: throw MediaServerError.InvalidBaseAddress
        val scheme = parsed.scheme.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") throw MediaServerError.InvalidBaseAddress
        val builder = parsed.newBuilder().query(null).fragment(null)
        val normalized = builder.build().toString()
        val uri = URI(normalized)
        val path = uri.rawPath.orEmpty()
        return if (path.length > 1 && path.endsWith("/")) {
            normalized.trimEnd('/')
        } else {
            normalized
        }
    }

    fun buildUrl(
        address: String,
        path: String,
        queryItems: List<Pair<String, String>> = emptyList()
    ): String {
        val normalized = normalizeAddress(address)
        val baseHttp = normalized.toHttpUrlOrNull() ?: throw MediaServerError.InvalidBaseAddress
        var basePath = baseHttp.encodedPath.trimEnd('/')
        if (dialect == MediaBrowserDialect.EMBY && !basePath.lowercase(Locale.US).endsWith("/emby")) {
            basePath += "/emby"
        }
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val combinedPath = basePath + cleanPath
        val builder = baseHttp.newBuilder()
            .encodedPath(combinedPath)
            .query(null)
            .fragment(null)
        queryItems.forEach { (name, value) ->
            builder.addQueryParameter(name, value)
        }
        return builder.build().toString()
    }

    private fun executeRequest(req: Request): String {
        return clientFor(req.url.toString()).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
    }

    private fun buildUnauthenticatedRequest(
        address: String,
        path: String,
        method: String = "GET",
        queryItems: List<Pair<String, String>> = emptyList(),
        bodyJson: String? = null
    ): Request {
        val url = buildUrl(address, path, queryItems)
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header(authHeaderName(), authorizationHeader(tokenOverride = null, userIdOverride = null))
        if (bodyJson != null) {
            builder.method(method, bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            builder.header("Content-Type", "application/json")
        } else if (method != "GET") {
            builder.method(method, "".toRequestBody(null))
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun buildAuthorizedRequest(
        server: MediaServerAuthenticatedServer,
        path: String,
        method: String = "GET",
        queryItems: List<Pair<String, String>> = emptyList(),
        bodyJson: String? = null
    ): Request {
        val url = buildUrl(server.baseAddress, path, queryItems)
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Emby-Token", server.accessToken)
            .header(authHeaderName(), authorizationHeader(tokenOverride = server.accessToken, userIdOverride = server.userId))
        if (bodyJson != null) {
            builder.method(method, bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            builder.header("Content-Type", "application/json")
        } else if (method != "GET") {
            builder.method(method, "".toRequestBody(null))
        } else {
            builder.get()
        }
        return builder.build()
    }

    suspend fun publicSystemInfo(address: String): EmbyPublicSystemInfo = withContext(Dispatchers.IO) {
        val req = buildUnauthenticatedRequest(address, "/System/Info/Public")
        val body = executeRequest(req)
        json.decodeFromString(EmbyPublicSystemInfo.serializer(), body)
    }

    suspend fun publicUsers(address: String): List<EmbyPublicUser> = withContext(Dispatchers.IO) {
        val req = buildUnauthenticatedRequest(address, "/Users/Public")
        val body = executeRequest(req)
        json.decodeFromString(ListSerializer(EmbyPublicUser.serializer()), body)
    }

    override suspend fun authenticate(login: MediaServerLogin): MediaServerAuthenticatedServer {
        if (login !is MediaServerLogin.Password) throw MediaServerError.NotAuthenticated
        return try {
            withContext(Dispatchers.IO) {
                val normalized = normalizeAddress(login.address)
                val systemInfo = publicSystemInfo(normalized)
                val payload = buildJsonObject {
                    put("Username", login.username)
                    put("Pw", login.password)
                }.toString()
                val req = buildUnauthenticatedRequest(
                    address = normalized,
                    path = "/Users/AuthenticateByName",
                    method = "POST",
                    bodyJson = payload
                )
                val body = executeRequest(req)
                val root = json.parseToJsonElement(body).jsonObject
                val token = root.stringField("AccessToken")?.takeIf { it.isNotEmpty() }
                    ?: throw MediaServerError.MissingRequiredField("AccessToken")
                val userId = root.objectField("User")?.stringField("Id")?.takeIf { it.isNotEmpty() }
                    ?: throw MediaServerError.MissingRequiredField("User.Id")
                val serverId = root.stringField("ServerId")?.takeIf { it.isNotEmpty() } ?: systemInfo.id
                MediaServerAuthenticatedServer(
                    kind = kind,
                    id = serverId,
                    name = systemInfo.serverName,
                    baseAddress = normalized,
                    accessToken = token,
                    userId = userId
                )
            }
        } catch (err: Throwable) {
            if (err is RemoteConnectionFailureException) throw err
            if (err is MediaServerError) {
                when (err) {
                    is MediaServerError.InvalidBaseAddress -> throw RemoteConnectionFailure.INVALID_ADDRESS.asException()
                    is MediaServerError.HttpStatus -> if (err.statusCode == 401 || err.statusCode == 403) {
                        throw RemoteConnectionFailure.CREDENTIALS_REJECTED.asException()
                    }
                    else -> Unit
                }
            }
            val diagnosed = failureDiagnoser.diagnose(err, login.address)
            throw diagnosed.asException()
        }
    }

    override suspend fun views(server: MediaServerAuthenticatedServer): List<MediaServerLibraryView> = withContext(Dispatchers.IO) {
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Users/${server.userId}/Views",
            queryItems = listOf("IncludeExternalContent" to "false")
        )
        val root = json.parseToJsonElement(executeRequest(req)).jsonObject
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        items.map { el ->
            val obj = el.jsonObject
            val id = obj.stringField("Id")?.takeIf { it.isNotEmpty() }
                ?: throw MediaServerError.MissingRequiredField("Items[].Id")
            val name = obj.stringField("Name")?.takeIf { it.isNotEmpty() }
                ?: throw MediaServerError.MissingRequiredField("Items[].Name")
            MediaServerLibraryView(
                id = id,
                name = name,
                collectionType = obj.stringField("CollectionType"),
                imageTags = parseImageTags(obj)
            )
        }
    }

    override suspend fun items(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage = itemPage(
        path = "/Users/${server.userId}/Items",
        server = server,
        query = query,
        additionalQueryItems = listOf("ParentId" to viewId)
    )

    override suspend fun item(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): MediaServerLibraryItem = withContext(Dispatchers.IO) {
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Users/${server.userId}/Items/$itemId",
            queryItems = BASE_ITEM_QUERY
        )
        val obj = json.parseToJsonElement(executeRequest(req)).jsonObject
        mapLibraryItem(obj) ?: throw MediaServerError.MissingRequiredField("Item.Type")
    }

    override suspend fun children(
        parent: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        val (path, forcedTypes, parentQuery) = when (parent) {
            is MediaServerLibraryItem.Series -> Triple(
                "/Shows/${parent.metadata.id}/Seasons",
                "Season",
                listOf("UserId" to server.userId)
            )
            is MediaServerLibraryItem.Season -> Triple(
                "/Shows/${parent.season.seriesId}/Episodes",
                "Episode",
                listOf("UserId" to server.userId, "SeasonId" to parent.metadata.id)
            )
            is MediaServerLibraryItem.BoxSet -> Triple(
                "/Users/${server.userId}/Items",
                "Movie,Series,BoxSet",
                listOf("ParentId" to parent.metadata.id)
            )
            is MediaServerLibraryItem.Movie, is MediaServerLibraryItem.Episode ->
                throw MediaServerError.ChildrenUnavailable(parent.metadata.id)
        }
        return itemPage(
            path = path,
            server = server,
            query = query,
            additionalQueryItems = parentQuery,
            forcedItemTypes = forcedTypes
        )
    }

    override suspend fun resumeItems(
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage = itemPage(
        path = "/Users/${server.userId}/Items",
        server = server,
        query = query,
        additionalQueryItems = listOf("Filters" to "IsResumable")
    )

    override suspend fun latestItems(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): List<MediaServerLibraryItem> = withContext(Dispatchers.IO) {
        val queryItems = buildList {
            add("ParentId" to viewId)
            addAll(BASE_ITEM_QUERY)
            if (limit != null) add("Limit" to limit.toString())
        }
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Users/${server.userId}/Items/Latest",
            queryItems = queryItems
        )
        val el = json.parseToJsonElement(executeRequest(req))
        val arr = if (el is JsonArray) el else el.jsonObject.arrayField("Items") ?: JsonArray(emptyList())
        arr.mapNotNull { mapLibraryItem(it.jsonObject) }
    }

    override suspend fun nextUp(
        server: MediaServerAuthenticatedServer,
        seriesId: String?,
        startIndex: Int?,
        limit: Int?
    ): MediaServerItemPage = withContext(Dispatchers.IO) {
        val queryItems = buildList {
            add("UserId" to server.userId)
            if (seriesId != null) add("SeriesId" to seriesId)
            if (startIndex != null) add("StartIndex" to startIndex.toString())
            if (limit != null) add("Limit" to limit.toString())
            addAll(BASE_ITEM_QUERY)
        }
        val req = buildAuthorizedRequest(server = server, path = "/Shows/NextUp", queryItems = queryItems)
        val root = json.parseToJsonElement(executeRequest(req)).jsonObject
        val arr = root.arrayField("Items") ?: JsonArray(emptyList())
        val items = arr.mapNotNull { mapLibraryItem(it.jsonObject) }
        MediaServerItemPage(
            items = items,
            totalRecordCount = root.intField("TotalRecordCount") ?: items.size
        )
    }

    override suspend fun search(
        searchTerm: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage = itemPage(
        path = "/Users/${server.userId}/Items",
        server = server,
        query = query,
        additionalQueryItems = listOf("SearchTerm" to searchTerm)
    )

    override suspend fun specialFeatures(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): List<MediaServerLibraryItem> = withContext(Dispatchers.IO) {
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Users/${server.userId}/Items/$itemId/SpecialFeatures",
            queryItems = BASE_ITEM_QUERY
        )
        val el = json.parseToJsonElement(executeRequest(req))
        val arr = if (el is JsonArray) el else el.jsonObject.arrayField("Items") ?: JsonArray(emptyList())
        arr.mapNotNull { mapLibraryItem(it.jsonObject) }
    }

    override suspend fun similarItems(
        itemId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): MediaServerItemPage = withContext(Dispatchers.IO) {
        val queryItems = buildList {
            add("UserId" to server.userId)
            addAll(BASE_ITEM_QUERY)
            if (limit != null) add("Limit" to limit.toString())
        }
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Items/$itemId/Similar",
            queryItems = queryItems
        )
        val root = json.parseToJsonElement(executeRequest(req)).jsonObject
        val arr = root.arrayField("Items") ?: JsonArray(emptyList())
        val items = arr.mapNotNull { mapLibraryItem(it.jsonObject) }
        MediaServerItemPage(
            items = items,
            totalRecordCount = root.intField("TotalRecordCount") ?: items.size
        )
    }

    override fun imageUrl(
        itemId: String,
        type: MediaServerImageType,
        tag: String?,
        size: MediaServerImageSize?,
        server: MediaServerAuthenticatedServer
    ): String = buildTypedImageUrl(
        path = "/Items/$itemId/Images/${type.wireValue}",
        tag = tag,
        size = size,
        server = server
    )

    override fun backdropImageUrl(
        itemId: String,
        index: Int,
        tag: String?,
        size: MediaServerImageSize?,
        server: MediaServerAuthenticatedServer
    ): String = buildTypedImageUrl(
        path = "/Items/$itemId/Images/Backdrop/$index",
        tag = tag,
        size = size,
        server = server
    )

    private fun buildTypedImageUrl(
        path: String,
        tag: String?,
        size: MediaServerImageSize?,
        server: MediaServerAuthenticatedServer
    ): String {
        val queryItems = buildList {
            add("api_key" to server.accessToken)
            if (tag != null) add("Tag" to tag)
            size?.maxWidth?.let { add("MaxWidth" to it.toString()) }
            size?.maxHeight?.let { add("MaxHeight" to it.toString()) }
        }
        return buildUrl(server.baseAddress, path, queryItems)
    }

    override suspend fun playbackInfo(
        item: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer
    ): MediaServerPlaybackSession = withContext(Dispatchers.IO) {
        val itemId = item.metadata.id
        val payload = buildJsonObject {
            put("UserId", server.userId)
            put("EnableDirectPlay", true)
            put("EnableDirectStream", false)
            put("EnableTranscoding", false)
            put("IsPlayback", true)
        }.toString()
        val req = buildAuthorizedRequest(
            server = server,
            path = "/Items/$itemId/PlaybackInfo",
            method = "POST",
            bodyJson = payload
        )
        val root = json.parseToJsonElement(executeRequest(req)).jsonObject
        val playSessionId = root.stringField("PlaySessionId")?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.MissingRequiredField("PlaySessionId")
        val rawSources = root.arrayField("MediaSources") ?: JsonArray(emptyList())
        val sources = rawSources.mapNotNull { mapMediaSource(it.jsonObject, item, server) }
        if (sources.isEmpty()) throw MediaServerError.DirectPlayUnavailable(itemId)
        MediaServerPlaybackSession(id = playSessionId, mediaSources = sources)
    }

    override fun externalSubtitleUrl(
        stream: MediaServerMediaStream,
        server: MediaServerAuthenticatedServer
    ): String {
        val rawDelivery = stream.deliveryUrl?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.ExternalSubtitleUnavailable(stream.index)
        if (stream.kind != MediaServerMediaStreamKind.SUBTITLE || !stream.isExternal) {
            throw MediaServerError.ExternalSubtitleUnavailable(stream.index)
        }
        val absolute = rawDelivery.toHttpUrlOrNull()
        if (absolute != null) {
            val builder = absolute.newBuilder()
            if (absolute.queryParameter("api_key") == null) {
                builder.addQueryParameter("api_key", server.accessToken)
            }
            return builder.build().toString()
        }
        val synthetic = "http://placeholder.invalid${if (rawDelivery.startsWith("/")) rawDelivery else "/$rawDelivery"}".toHttpUrlOrNull()
            ?: throw MediaServerError.ExternalSubtitleUnavailable(stream.index)
        val queryItems = buildList {
            for (i in 0 until synthetic.querySize) {
                add(synthetic.queryParameterName(i) to synthetic.queryParameterValue(i).orEmpty())
            }
            if (none { it.first == "api_key" }) {
                add("api_key" to server.accessToken)
            }
        }
        return buildUrl(server.baseAddress, synthetic.encodedPath, queryItems)
    }

    override suspend fun sendPlayingStarted(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = sendReport(report, "/Sessions/Playing", isProgress = false, isStopped = false, server = server)

    override suspend fun sendProgress(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = sendReport(report, "/Sessions/Playing/Progress", isProgress = true, isStopped = false, server = server)

    override suspend fun sendStopped(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = sendReport(report, "/Sessions/Playing/Stopped", isProgress = false, isStopped = true, server = server)

    private suspend fun sendReport(
        report: MediaServerPlaybackReport,
        path: String,
        isProgress: Boolean,
        isStopped: Boolean,
        server: MediaServerAuthenticatedServer
    ) = withContext(Dispatchers.IO) {
        val payload = if (isStopped) {
            buildJsonObject {
                put("ItemId", report.itemId)
                put("MediaSourceId", report.mediaSourceId)
                put("PlaySessionId", report.playSessionId)
                put("PositionTicks", report.positionTicks)
            }.toString()
        } else {
            buildJsonObject {
                put("ItemId", report.itemId)
                put("MediaSourceId", report.mediaSourceId)
                put("PlaySessionId", report.playSessionId)
                put("PlayMethod", "DirectPlay")
                put("PositionTicks", report.positionTicks)
                report.audioStreamIndex?.let { put("AudioStreamIndex", it) }
                report.subtitleStreamIndex?.let { put("SubtitleStreamIndex", it) }
                put("IsPaused", report.isPaused)
                if (isProgress) {
                    val event = report.progressEvent ?: MediaServerPlaybackReport.ProgressEvent.TIME_UPDATE
                    put("EventName", event.wireValue)
                }
            }.toString()
        }
        val req = buildAuthorizedRequest(
            server = server,
            path = path,
            method = "POST",
            bodyJson = payload
        )
        executeRequest(req)
        Unit
    }

    private suspend fun itemPage(
        path: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery,
        additionalQueryItems: List<Pair<String, String>>,
        forcedItemTypes: String? = null
    ): MediaServerItemPage = withContext(Dispatchers.IO) {
        val queryItems = buildList {
            addAll(additionalQueryItems)
            if (query.sortBy.isNotEmpty()) {
                add("SortBy" to query.sortBy.joinToString(",") { it.wireValue })
            }
            add("SortOrder" to query.sortOrder.wireValue)
            query.startIndex?.let { add("StartIndex" to it.toString()) }
            query.limit?.let { add("Limit" to it.toString()) }
            val defaultTypes = (MediaServerItemKind.ALL_SUPPORTED.map { it.wireValue } + "Video").joinToString(",")
            val requestedTypes = query.includeItemTypes?.flatMap {
                if (it == MediaServerItemKind.MOVIE) listOf("Movie", "Video") else listOf(it.wireValue)
            }?.joinToString(",")
            add("IncludeItemTypes" to (forcedItemTypes ?: requestedTypes ?: defaultTypes))
            add("Recursive" to if (query.recursive) "true" else "false")
            addAll(BASE_ITEM_QUERY)
        }
        val req = buildAuthorizedRequest(server = server, path = path, queryItems = queryItems)
        val root = json.parseToJsonElement(executeRequest(req)).jsonObject
        val arr = root.arrayField("Items") ?: JsonArray(emptyList())
        val items = arr.mapNotNull { mapLibraryItem(it.jsonObject) }
        MediaServerItemPage(
            items = items,
            totalRecordCount = root.intField("TotalRecordCount") ?: items.size
        )
    }

    private fun mapMediaSource(
        source: JsonObject,
        item: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer
    ): MediaServerMediaSource? {
        if (source.booleanField("SupportsDirectPlay") != true) return null
        val id = source.stringField("Id")?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.MissingRequiredField("MediaSources[].Id")
        val itemId = item.metadata.id
        val directPlayUrl = buildUrl(
            address = server.baseAddress,
            path = "/Videos/$itemId/stream",
            queryItems = listOf(
                "Static" to "true",
                "MediaSourceId" to id,
                "api_key" to server.accessToken
            )
        )
        val streams = mapStreams(source.arrayField("MediaStreams"), subtitlePath = "/Videos/$itemId/$id")
        val videoIndex = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO && it.isDefault }?.index
            ?: streams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO }?.index
        val positiveSize = positiveByteCount(source.longField("Size"))
        return MediaServerMediaSource(
            id = id,
            displayName = resolveSourceDisplayName(source, fallback = "Video"),
            container = source.stringField("Container"),
            sizeInBytes = positiveSize,
            mediaStreams = streams,
            defaultStreamIndexes = MediaServerDefaultStreamIndexes(
                video = videoIndex,
                audio = source.intField("DefaultAudioStreamIndex"),
                subtitle = source.intField("DefaultSubtitleStreamIndex")
            ),
            directPlayUrl = directPlayUrl,
            versionedIdentity = MediaServerVersionedIdentity.mediaServer(
                provider = kind.rawValue,
                serverId = server.id,
                itemId = itemId,
                mediaSourceId = id,
                itemEntityTag = item.metadata.entityTag,
                sizeInBytes = positiveSize,
                runTimeTicks = item.metadata.runTimeTicks
            )
        )
    }

    fun mapStreams(
        sourceStreams: JsonArray?,
        subtitlePath: String? = null
    ): List<MediaServerMediaStream> {
        val raw = sourceStreams?.map { it.jsonObject }.orEmpty()
        return raw.map { st ->
            val index = st.intField("Index") ?: 0
            val isExternal = st.booleanField("IsExternal") == true
            val priorExternalCount = if (dialect == MediaBrowserDialect.JELLYFIN) {
                raw.count { other ->
                    other.booleanField("IsExternal") == true && (other.intField("Index") ?: 0) < index
                }
            } else {
                0
            }
            val computedPlaybackIndex = if (isExternal) {
                null
            } else if (dialect == MediaBrowserDialect.JELLYFIN) {
                index - priorExternalCount
            } else {
                index
            }
            val codec = st.stringField("Codec")
            val explicitDelivery = st.stringField("DeliveryUrl")
            val fallbackDelivery = if (explicitDelivery != null) {
                explicitDelivery
            } else if (subtitlePath != null && isExternal && codec != null) {
                val lowered = codec.lowercase(Locale.US)
                if (lowered in SUPPORTED_EXTERNAL_SUBTITLE_CODECS) {
                    val format = when (lowered) {
                        "subrip" -> "srt"
                        "webvtt" -> "vtt"
                        else -> lowered
                    }
                    "$subtitlePath/Subtitles/$index/Stream.$format"
                } else {
                    null
                }
            } else {
                null
            }
            MediaServerMediaStream(
                index = index,
                playbackIndex = computedPlaybackIndex,
                kind = MediaServerMediaStreamKind.fromWire(st.stringField("Type")),
                codec = codec,
                language = st.stringField("Language"),
                displayLanguage = st.stringField("DisplayLanguage"),
                displayTitle = st.stringField("DisplayTitle") ?: st.stringField("Title"),
                channels = st.intField("Channels"),
                channelLayout = st.stringField("ChannelLayout"),
                width = st.intField("Width"),
                height = st.intField("Height"),
                videoRange = st.stringField("VideoRange"),
                extendedVideoType = st.stringField("ExtendedVideoType"),
                extendedVideoSubTypeDescription = st.stringField("ExtendedVideoSubTypeDescription"),
                bitRate = st.intField("BitRate"),
                bitDepth = st.intField("BitDepth"),
                sampleRate = st.intField("SampleRate"),
                profile = st.stringField("Profile"),
                averageFrameRate = st.doubleField("AverageFrameRate"),
                aspectRatio = st.stringField("AspectRatio"),
                pixelFormat = st.stringField("PixelFormat"),
                title = st.stringField("Title"),
                isDefault = st.booleanField("IsDefault") == true,
                isForced = st.booleanField("IsForced") == true,
                isExternal = isExternal,
                isHearingImpaired = st.booleanField("IsHearingImpaired") == true,
                deliveryUrl = fallbackDelivery
            )
        }
    }

    private fun mapLibraryItem(obj: JsonObject): MediaServerLibraryItem? {
        val type = obj.stringField("Type")?.lowercase(Locale.US) ?: return null
        if (type !in SUPPORTED_ITEM_TYPES) return null
        val id = obj.stringField("Id")?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.MissingRequiredField("Items[].Id")
        val name = obj.stringField("Name")?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.MissingRequiredField("Items[].Name")
        val userDataObj = obj.objectField("UserData")
        val userData = userDataObj?.let { ud ->
            MediaServerUserData(
                playbackPositionTicks = ud.longField("PlaybackPositionTicks") ?: 0L,
                played = ud.booleanField("Played") == true,
                unplayedItemCount = ud.intField("UnplayedItemCount")
            )
        }
        val studios = obj.arrayField("Studios")?.mapNotNull { el ->
            el.jsonObject.stringField("Name")?.takeIf { it.isNotEmpty() }?.let { MediaServerStudio(it) }
        }.orEmpty()
        val people = obj.arrayField("People")?.mapNotNull { el ->
            val p = el.jsonObject
            val pName = p.stringField("Name")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MediaServerPerson(
                id = p.stringField("Id")?.takeIf { it.isNotEmpty() },
                name = pName,
                role = p.stringField("Role")?.takeIf { it.isNotEmpty() },
                type = p.stringField("Type")?.takeIf { it.isNotEmpty() },
                primaryImageTag = p.stringField("PrimaryImageTag")?.takeIf { it.isNotEmpty() }
            )
        }.orEmpty()
        val mediaSources = obj.arrayField("MediaSources")?.mapNotNull { el ->
            val src = el.jsonObject
            val sid = src.stringField("Id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            MediaServerMediaSourceDescription(
                id = sid,
                displayName = resolveSourceDisplayName(src, fallback = "Version"),
                container = src.stringField("Container"),
                sizeInBytes = positiveByteCount(src.longField("Size")),
                bitrate = src.intField("Bitrate"),
                mediaStreams = mapStreams(src.arrayField("MediaStreams"))
            )
        }.orEmpty()
        val metadata = MediaServerItemMetadata(
            id = id,
            name = name,
            imageTags = parseImageTags(obj),
            overview = obj.stringField("Overview"),
            runTimeTicks = obj.longField("RunTimeTicks"),
            userData = userData,
            entityTag = obj.stringField("Etag"),
            sizeInBytes = positiveByteCount(obj.longField("Size")),
            productionYear = obj.intField("ProductionYear"),
            officialRating = obj.stringField("OfficialRating"),
            communityRating = obj.doubleField("CommunityRating"),
            genres = obj.arrayField("Genres")?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            studios = studios,
            people = people,
            productionLocations = obj.arrayField("ProductionLocations")?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty(),
            mediaSources = mediaSources
        )
        return when (type) {
            "movie", "video" -> MediaServerLibraryItem.Movie(MediaServerMovie(metadata))
            "series" -> MediaServerLibraryItem.Series(MediaServerSeries(metadata))
            "season" -> {
                val seriesId = obj.stringField("SeriesId")?.takeIf { it.isNotEmpty() }
                    ?: throw MediaServerError.MissingRequiredField("Season.SeriesId")
                MediaServerLibraryItem.Season(
                    MediaServerSeason(metadata = metadata, seriesId = seriesId, indexNumber = obj.intField("IndexNumber"))
                )
            }
            "episode" -> {
                val seriesId = obj.stringField("SeriesId")?.takeIf { it.isNotEmpty() }
                    ?: throw MediaServerError.MissingRequiredField("Episode.SeriesId")
                MediaServerLibraryItem.Episode(
                    MediaServerEpisode(
                        metadata = metadata,
                        seriesId = seriesId,
                        seasonId = obj.stringField("SeasonId"),
                        seasonNumber = obj.intField("ParentIndexNumber"),
                        episodeNumber = obj.intField("IndexNumber")
                    )
                )
            }
            "boxset" -> MediaServerLibraryItem.BoxSet(MediaServerBoxSet(metadata))
            else -> null
        }
    }

    private fun parseImageTags(obj: JsonObject): MediaServerImageTags {
        val tagsObj = obj.objectField("ImageTags")
        val backdrops = obj.arrayField("BackdropImageTags")?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        return MediaServerImageTags(
            primary = tagsObj?.stringField("Primary"),
            logo = tagsObj?.stringField("Logo"),
            thumb = tagsObj?.stringField("Thumb"),
            backdrops = backdrops
        )
    }

    private fun resolveSourceDisplayName(src: JsonObject, fallback: String): String {
        src.stringField("Name")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        src.stringField("Path")?.replace('\\', '/')?.split('/')?.lastOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        src.stringField("Container")?.takeIf { it.isNotEmpty() }?.uppercase(Locale.US)?.let { return it }
        return fallback
    }

    fun authenticateByName(username: String, password: String): MediaServerAuthSession {
        val payload = buildJsonObject {
            put("Username", username)
            put("Pw", password)
        }.toString()
        val req = applyRequestHeaders(
            Request.Builder()
                .url("$base/Users/AuthenticateByName")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE)),
            tokenOverride = null,
            userIdOverride = null
        ).build()
        val body = clientFor(req.url.toString()).newCall(req).execute().use { resp ->
            if (resp.code == 401 || resp.code == 403) throw RemoteConnectionFailure.CREDENTIALS_REJECTED.asException()
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(body).jsonObject
        val token = root.stringField("AccessToken")?.takeIf { it.isNotEmpty() }
            ?: throw MediaServerError.MissingRequiredField("AccessToken")
        val userId = root.objectField("User")?.stringField("Id").orEmpty()
        val serverName = root.stringField("ServerName")
            ?: root.stringField("ServerId")
            ?: config.displayName
        return MediaServerAuthSession(userId = userId, accessToken = token, serverName = serverName)
    }

    fun listLibraries(userId: String = config.userId): List<MediaServerLibrary> {
        val root = getJson("$base/Users/$userId/Views?IncludeExternalContent=false", userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj.stringField("Id") ?: return@mapNotNull null
            MediaServerLibrary(
                id = id,
                title = obj.stringField("Name") ?: id,
                collectionType = obj.stringField("CollectionType").orEmpty()
            )
        }
    }

    fun listItems(
        userId: String = config.userId,
        parentId: String,
        sortAlphabetical: Boolean = false
    ): List<MediaServerItem> {
        val sortParams = if (sortAlphabetical) {
            "SortBy=SortName&SortOrder=Ascending"
        } else {
            "SortBy=DateCreated,SortName&SortOrder=Descending"
        }
        val url = "$base/Users/$userId/Items?ParentId=${encode(parentId)}&Recursive=true&IncludeItemTypes=Movie,Video,Series,BoxSet&$sortParams&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listContinueWatching(userId: String = config.userId): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items?Filters=IsResumable&SortBy=DatePlayed&SortOrder=Descending&Limit=24&Recursive=true&IncludeItemTypes=Movie,Video,Series,Season,Episode,BoxSet&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun getItemDetails(userId: String = config.userId, itemId: String): MediaServerItem? {
        val url = "$base/Users/$userId/Items/$itemId?Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        return parseItem(root)
    }

    fun resolvePlaybackVersions(userId: String = config.userId, itemId: String): List<MediaServerVersion> {
        val payload = buildJsonObject {
            put("UserId", userId)
            put("EnableDirectPlay", true)
            put("EnableDirectStream", false)
            put("EnableTranscoding", false)
            put("IsPlayback", true)
        }.toString()
        val req = applyRequestHeaders(
            Request.Builder()
                .url("$base/Items/$itemId/PlaybackInfo")
                .header("Accept", "application/json")
                .post(payload.toRequestBody(JSON_MEDIA_TYPE)),
            userIdOverride = userId
        ).build()
        val body = clientFor(req.url.toString()).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val playSessionId = root.stringField("PlaySessionId")?.takeIf { it.isNotBlank() }
        val mediaSources = root.arrayField("MediaSources") ?: return emptyList()
        return parseMediaSources(itemId, mediaSources, playSessionId)
    }

    fun downloadExternalSubtitle(url: String, userIdOverride: String = config.userId): ByteArray? {
        val req = applyRequestHeaders(
            Request.Builder().url(url).get(),
            userIdOverride = userIdOverride
        ).build()
        return runCatching {
            clientFor(req.url.toString()).newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull()
    }

    fun listSeasons(userId: String = config.userId, seriesId: String): List<MediaServerItem> {
        val url = "$base/Shows/$seriesId/Seasons?UserId=${encode(userId)}&IncludeItemTypes=Season&Recursive=false&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listEpisodes(
        userId: String = config.userId,
        seriesId: String,
        seasonId: String? = null
    ): List<MediaServerItem> {
        val seasonPart = seasonId?.takeIf { it.isNotBlank() }?.let { "&SeasonId=${encode(it)}" }.orEmpty()
        val url = "$base/Shows/$seriesId/Episodes?UserId=${encode(userId)}$seasonPart&IncludeItemTypes=Episode&Recursive=false&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listLatest(userId: String = config.userId, parentId: String, limit: Int = 20): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/Latest?ParentId=${encode(parentId)}&Limit=$limit&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val req = applyRequestHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get(),
            userIdOverride = userId
        ).build()
        val body = clientFor(url).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val el = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val arr = if (el is JsonArray) el else el.jsonObject.arrayField("Items") ?: JsonArray(emptyList())
        return arr.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listHomeNextUp(userId: String = config.userId, limit: Int = 20): List<MediaServerItem> {
        val url = "$base/Shows/NextUp?UserId=${encode(userId)}&Limit=$limit&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listNextUp(userId: String = config.userId, seriesId: String): MediaServerItem? {
        val url = "$base/Shows/NextUp?UserId=${encode(userId)}&SeriesId=${encode(seriesId)}&Limit=1&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.firstOrNull()?.let { parseItem(it.jsonObject) }
    }

    fun listSpecialFeatures(userId: String = config.userId, itemId: String): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/$itemId/SpecialFeatures?Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val req = applyRequestHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get(),
            userIdOverride = userId
        ).build()
        val body = clientFor(url).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val el = json.parseToJsonElement(body)
        val arr = if (el is JsonArray) el else el.jsonObject.arrayField("Items") ?: JsonArray(emptyList())
        return arr.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listSimilar(userId: String = config.userId, itemId: String): List<MediaServerItem> {
        val url = "$base/Items/$itemId/Similar?UserId=${encode(userId)}&Limit=12&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url, userId)
        val items = root.arrayField("Items") ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun reportPlaybackProgress(
        itemId: String,
        mediaSourceId: String,
        positionUs: Long,
        isPaused: Boolean,
        stopped: Boolean = false,
        playSessionId: String = mediaSourceId
    ) {
        val ticks = positionUs.coerceAtLeast(0L) * 10L
        val endpoint = if (stopped) "$base/Sessions/Playing/Stopped" else "$base/Sessions/Playing/Progress"
        val payload = if (stopped) {
            buildJsonObject {
                put("ItemId", itemId)
                put("MediaSourceId", mediaSourceId)
                put("PlaySessionId", playSessionId)
                put("PositionTicks", ticks)
            }.toString()
        } else {
            buildJsonObject {
                put("ItemId", itemId)
                put("MediaSourceId", mediaSourceId)
                put("PlaySessionId", playSessionId)
                put("PlayMethod", "DirectPlay")
                put("PositionTicks", ticks)
                put("IsPaused", isPaused)
                put("EventName", if (isPaused) "Pause" else "TimeUpdate")
            }.toString()
        }
        val req = applyRequestHeaders(
            Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody(JSON_MEDIA_TYPE)),
            userIdOverride = config.userId.takeIf { it.isNotBlank() }
        ).build()
        runCatching { clientFor(endpoint).newCall(req).execute().close() }
    }

    fun openStreamByteSource(version: MediaServerVersion): MediaByteSource {
        val raw = MediaServerByteSource(
            streamUrl = version.streamUrl,
            accessToken = accessToken.orEmpty(),
            kind = kind,
            contentLength = version.sizeBytes.takeIf { it > 0L },
            trustPolicy = trustPolicy,
            clientOverride = customClient,
            identifier = "${kind.rawValue}:${config.id}:${version.id}"
        )
        return BufferedMediaByteSource(ResilientMediaByteSource(raw), maxConcurrentReads = 4)
    }

    fun buildDirectPlayStreamUrl(itemId: String, mediaSourceId: String): String {
        val tokenPart = accessToken?.takeIf { it.isNotBlank() }?.let { "&api_key=${encode(it)}" }.orEmpty()
        return "$base/Videos/$itemId/stream?Static=true&MediaSourceId=${encode(mediaSourceId)}$tokenPart"
    }

    private fun buildImageUrl(itemId: String, type: String, tag: String?, maxWidth: Int?): String {
        val query = buildList {
            accessToken?.takeIf { it.isNotBlank() }?.let { add("api_key=${encode(it)}") }
            tag?.takeIf { it.isNotBlank() }?.let { add("Tag=${encode(it)}") }
            if (maxWidth != null) add("MaxWidth=$maxWidth")
        }.joinToString("&")
        val suffix = if (query.isNotEmpty()) "?$query" else ""
        return "$base/Items/$itemId/Images/$type$suffix"
    }

    private fun parseMediaSources(
        id: String,
        mediaSources: JsonArray,
        playSessionId: String? = null
    ): List<MediaServerVersion> {
        return mediaSources.mapNotNull { msEl ->
            val ms = msEl.jsonObject
            val supportsDirectPlay = ms.booleanField("SupportsDirectPlay") ?: true
            if (!supportsDirectPlay) return@mapNotNull null
            val msId = ms.stringField("Id") ?: id
            val streamsArr = ms.arrayField("MediaStreams") ?: JsonArray(emptyList())
            val mappedStreams = mapStreams(streamsArr, subtitlePath = "/Videos/$id/$msId")
            val externalSubs = mappedStreams.filter { it.kind == MediaServerMediaStreamKind.SUBTITLE && it.isExternal }.mapNotNull { sub ->
                val rawUrl = sub.deliveryUrl ?: return@mapNotNull null
                val resolvedUrl = when {
                    rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
                    else -> "$base/${rawUrl.trimStart('/')}"
                }
                MediaServerExternalSubtitle(
                    streamIndex = sub.index,
                    deliveryIndex = sub.index,
                    language = sub.language.orEmpty(),
                    title = sub.displayTitle ?: "Subtitle #${sub.index}",
                    codec = sub.codec?.lowercase(Locale.US)?.ifBlank { "srt" } ?: "srt",
                    deliveryUrl = resolvedUrl
                )
            }
            val videoStream = mappedStreams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO }
            val videoHeight = videoStream?.height
            val videoResolution = when {
                videoHeight == null -> ""
                videoHeight >= 2100 -> "4K"
                videoHeight >= 1000 -> "1080p"
                else -> "${videoHeight}p"
            }
            val videoCodec = videoStream?.codec?.uppercase(Locale.US).orEmpty()
            val videoRange = videoStream?.videoRange
                ?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }
                ?.uppercase(Locale.US).orEmpty()
            val audioTracks = mappedStreams.filter { it.kind == MediaServerMediaStreamKind.AUDIO }.map { s ->
                val lang = s.language?.uppercase(Locale.US).orEmpty()
                val codec = s.codec?.uppercase(Locale.US).orEmpty()
                val ch = s.channels?.let { "${it}ch" }.orEmpty()
                listOf(lang, codec, ch).filter { it.isNotBlank() }.joinToString(" ")
            }.distinct()
            val subtitleTracks = mappedStreams.filter { it.kind == MediaServerMediaStreamKind.SUBTITLE }.mapNotNull { s ->
                s.displayTitle ?: s.language?.uppercase(Locale.US)
            }.distinct()
            MediaServerVersion(
                id = msId,
                name = resolveSourceDisplayName(ms, fallback = "Direct"),
                container = ms.stringField("Container").orEmpty(),
                sizeBytes = positiveByteCount(ms.longField("Size")) ?: 0L,
                bitrate = ms.longField("Bitrate") ?: 0L,
                supportsDirectPlay = supportsDirectPlay,
                streamUrl = buildDirectPlayStreamUrl(id, msId),
                externalSubtitles = externalSubs,
                videoResolution = videoResolution,
                videoCodec = videoCodec,
                videoRange = videoRange,
                audioSummary = audioTracks.take(4).joinToString(", "),
                subtitleSummary = subtitleTracks.take(6).joinToString(", "),
                playSessionId = playSessionId,
                defaultAudioStreamIndex = ms.intField("DefaultAudioStreamIndex"),
                defaultSubtitleStreamIndex = ms.intField("DefaultSubtitleStreamIndex")
            )
        }
    }

    private fun parseItem(obj: JsonObject): MediaServerItem? {
        val id = obj.stringField("Id") ?: return null
        val typeRaw = obj.stringField("Type").orEmpty()
        val itemKind = when (typeRaw.lowercase(Locale.US)) {
            "movie", "video" -> MediaServerItemKind.MOVIE
            "series" -> MediaServerItemKind.SERIES
            "season" -> MediaServerItemKind.SEASON
            "episode" -> MediaServerItemKind.EPISODE
            "boxset" -> MediaServerItemKind.FOLDER
            "folder", "collectionfolder" -> return null
            else -> MediaServerItemKind.OTHER
        }
        val userData = obj.objectField("UserData")
        val resumeTicks = userData?.longField("PlaybackPositionTicks") ?: 0L
        val played = userData?.booleanField("Played") ?: false
        val unplayedCount = userData?.intField("UnplayedItemCount")
        val runtimeTicks = obj.longField("RunTimeTicks") ?: 0L
        val mediaSources = obj.arrayField("MediaSources") ?: JsonArray(emptyList())
        val parsedVersions = parseMediaSources(id, mediaSources)
        val versions = if (mediaSources.isEmpty() && (itemKind == MediaServerItemKind.MOVIE || itemKind == MediaServerItemKind.EPISODE)) {
            listOf(
                MediaServerVersion(
                    id = id,
                    name = "Direct",
                    container = "",
                    sizeBytes = 0L,
                    bitrate = 0L,
                    supportsDirectPlay = true,
                    streamUrl = buildDirectPlayStreamUrl(id, id)
                )
            )
        } else {
            parsedVersions
        }
        val imageTags = obj.objectField("ImageTags")
        val primaryTag = imageTags?.stringField("Primary")
        val thumbTag = imageTags?.stringField("Thumb")
        val logoTag = imageTags?.stringField("Logo")
        val backdropTags = obj.arrayField("BackdropImageTags")
        val parentBackdropTags = obj.arrayField("ParentBackdropImageTags")
        val firstBackdropTag = backdropTags?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?: parentBackdropTags?.firstOrNull()?.jsonPrimitive?.contentOrNull
        val hasBackdrop = (backdropTags?.isNotEmpty() == true) || (parentBackdropTags?.isNotEmpty() == true)
        val backdropItemId = if (backdropTags?.isNotEmpty() == true) {
            id
        } else {
            obj.stringField("ParentBackdropItemId") ?: id
        }
        val genres = obj.arrayField("Genres")?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val people = obj.arrayField("People")?.mapNotNull { el ->
            val pObj = el.jsonObject
            val pName = pObj.stringField("Name") ?: return@mapNotNull null
            val pId = pObj.stringField("Id")
            val pTag = pObj.stringField("PrimaryImageTag")
            MediaServerPerson(
                id = pId,
                name = pName,
                role = pObj.stringField("Role"),
                type = pObj.stringField("Type"),
                avatarUrl = if (!pId.isNullOrBlank() && !pTag.isNullOrBlank()) {
                    buildImageUrl(pId, "Primary", pTag, 320)
                } else null,
                primaryImageTag = pTag
            )
        } ?: emptyList()
        return MediaServerItem(
            id = id,
            serverId = config.id,
            serverKind = kind,
            title = obj.stringField("Name") ?: id,
            kind = itemKind,
            overview = obj.stringField("Overview").orEmpty(),
            year = obj.intField("ProductionYear"),
            runtimeUs = runtimeTicks / 10L,
            resumePositionUs = resumeTicks / 10L,
            watched = played,
            seriesId = obj.stringField("SeriesId"),
            seriesName = obj.stringField("SeriesName"),
            seasonNumber = obj.intField("ParentIndexNumber"),
            episodeNumber = obj.intField("IndexNumber"),
            versions = versions,
            primaryArtworkUrl = if (primaryTag != null || imageTags == null) {
                buildImageUrl(id, "Primary", primaryTag, 600)
            } else null,
            thumbUrl = if (thumbTag != null) buildImageUrl(id, "Thumb", thumbTag, 800) else null,
            backdropUrl = if (hasBackdrop || obj["BackdropImageTags"] == null) {
                buildImageUrl(backdropItemId, "Backdrop", firstBackdropTag, 2048)
            } else null,
            logoUrl = if (logoTag != null) buildImageUrl(id, "Logo", logoTag, 960) else null,
            genres = genres,
            officialRating = obj.stringField("OfficialRating"),
            communityRating = obj.doubleField("CommunityRating"),
            people = people,
            unplayedCount = unplayedCount
        )
    }

    private fun getJson(url: String, userId: String? = config.userId): JsonObject {
        val req = applyRequestHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get(),
            userIdOverride = userId?.takeIf { it.isNotBlank() }
        ).build()
        val body = clientFor(url).newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
        return json.parseToJsonElement(body).jsonObject
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun JsonObject.stringField(pascalKey: String): String? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        val el = this[pascalKey] ?: this[camelKey]
        return (el as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.intField(pascalKey: String): Int? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        val el = this[pascalKey] ?: this[camelKey]
        return (el as? JsonPrimitive)?.intOrNull
    }

    private fun JsonObject.longField(pascalKey: String): Long? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        val el = this[pascalKey] ?: this[camelKey]
        return (el as? JsonPrimitive)?.longOrNull
    }

    private fun JsonObject.doubleField(pascalKey: String): Double? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        val el = this[pascalKey] ?: this[camelKey]
        return (el as? JsonPrimitive)?.doubleOrNull
    }

    private fun JsonObject.booleanField(pascalKey: String): Boolean? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        val el = this[pascalKey] ?: this[camelKey]
        return (el as? JsonPrimitive)?.booleanOrNull
    }

    private fun JsonObject.objectField(pascalKey: String): JsonObject? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        return (this[pascalKey] ?: this[camelKey]) as? JsonObject
    }

    private fun JsonObject.arrayField(pascalKey: String): JsonArray? {
        val camelKey = pascalKey.replaceFirstChar { it.lowercase(Locale.US) }
        return (this[pascalKey] ?: this[camelKey]) as? JsonArray
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val ITEM_FIELDS: String =
            "Overview,MediaStreams,MediaSources,ProductionYear,OfficialRating,CommunityRating,Genres,Studios,People,ProductionLocations"
        private val BASE_ITEM_QUERY: List<Pair<String, String>> = listOf(
            "Fields" to ITEM_FIELDS,
            "EnableImages" to "true",
            "EnableUserData" to "true"
        )
        private val SUPPORTED_ITEM_TYPES: Set<String> = setOf("movie", "video", "series", "season", "episode", "boxset")
        private val SUPPORTED_EXTERNAL_SUBTITLE_CODECS: Set<String> = setOf("srt", "subrip", "ass", "ssa", "vtt", "webvtt")

        fun positiveByteCount(count: Long?): Long? = count?.takeIf { it > 0L }
    }
}
