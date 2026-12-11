package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.BufferedMediaByteSource
import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.NaturalMediaNameOrder
import com.xiongzhipeng.enchron.mediasource.ResilientMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

class PlexClient(
    private val config: MediaServerConfig,
    private val token: String? = null,
    private val plexTvBaseUrl: String = "https://plex.tv",
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null,
    val clientIdentity: MediaServerClientIdentity = MediaServerClientIdentity(deviceId = config.clientDeviceId)
) : MediaServerClientProtocol {

    constructor(
        clientIdentity: MediaServerClientIdentity = MediaServerClientIdentity(),
        httpClient: OkHttpClient? = null,
        plexTvBaseUrl: String = "https://plex.tv",
        trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
        cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy()
    ) : this(
        config = MediaServerConfig(
            id = "plex",
            kind = MediaServerKind.PLEX,
            displayName = "Plex",
            baseUrl = "http://localhost",
            clientDeviceId = clientIdentity.deviceId
        ),
        token = null,
        plexTvBaseUrl = plexTvBaseUrl,
        trustPolicy = trustPolicy,
        cleartextPolicy = cleartextPolicy,
        customClient = httpClient,
        clientIdentity = clientIdentity
    )

    override val kind: MediaServerKind = MediaServerKind.PLEX

    private val base = config.baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun client(targetBase: String = base): OkHttpClient {
        if (customClient != null) return customClient
        val uri = URI(targetBase)
        if (!cleartextPolicy.authorizeBlocking(uri)) {
            throw IOException("Cleartext exposure requires user confirmation for ${uri.host.orEmpty()}")
        }
        return trustPolicy.buildOkHttpClient(uri.host.orEmpty())
    }

    private fun plexHeaders(includeToken: Boolean = true): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Accept"] = "application/json"
        map["X-Plex-Client-Identifier"] = clientIdentity.deviceId
        map["X-Plex-Product"] = clientIdentity.name
        map["X-Plex-Version"] = clientIdentity.version
        map["X-Plex-Device"] = clientIdentity.deviceName
        if (includeToken && !token.isNullOrBlank()) {
            map["X-Plex-Token"] = token
        }
        return map
    }

    fun buildPlexUrl(
        path: String,
        server: MediaServerAuthenticatedServer,
        parameters: List<Pair<String, String>> = emptyList()
    ): String {
        val baseHttp = server.baseAddress.toHttpUrlOrNull() ?: throw MediaServerError.InvalidBaseAddress
        val scheme = baseHttp.scheme.lowercase(Locale.US)
        if (scheme != "http" && scheme != "https") throw MediaServerError.InvalidBaseAddress
        if (path.contains("://")) throw MediaServerError.InvalidBaseAddress
        val synthetic = "http://placeholder.invalid/${path.trimStart('/')}".toHttpUrlOrNull()
            ?: throw MediaServerError.InvalidBaseAddress
        val basePrefix = baseHttp.encodedPath.trim('/')
        val relPath = synthetic.encodedPath.trim('/')
        val combined = buildString {
            append('/')
            if (basePrefix.isNotEmpty()) {
                append(basePrefix)
                if (relPath.isNotEmpty()) {
                    append('/')
                    append(relPath)
                }
            } else {
                append(relPath)
            }
        }
        val builder = baseHttp.newBuilder()
            .encodedPath(combined)
            .query(null)
            .fragment(null)
        for (i in 0 until synthetic.querySize) {
            builder.addQueryParameter(synthetic.queryParameterName(i), synthetic.queryParameterValue(i))
        }
        parameters.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        builder.addQueryParameter("X-Plex-Token", server.accessToken)
        return builder.build().toString()
    }

    private fun executePlexData(
        path: String,
        server: MediaServerAuthenticatedServer,
        parameters: List<Pair<String, String>> = emptyList(),
        method: String = "GET"
    ): String {
        val url = buildPlexUrl(path, server, parameters)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Plex-Client-Identifier", clientIdentity.deviceId)
            .header("X-Plex-Product", clientIdentity.name)
            .header("X-Plex-Version", clientIdentity.version)
        if (method == "GET") {
            reqBuilder.get()
        } else {
            reqBuilder.method(method, "".toRequestBody(null))
        }
        return client(server.baseAddress).newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
    }

    private fun fetchContainer(
        path: String,
        server: MediaServerAuthenticatedServer,
        parameters: List<Pair<String, String>> = emptyList()
    ): JsonObject {
        val body = executePlexData(path, server, parameters)
        val root = json.parseToJsonElement(body).jsonObject
        return root["MediaContainer"]?.jsonObject ?: throw MediaServerError.InvalidResponse
    }

    private suspend fun allMetadata(
        path: String,
        server: MediaServerAuthenticatedServer,
        parameters: List<Pair<String, String>> = emptyList()
    ): List<JsonObject> = withContext(Dispatchers.IO) {
        val values = mutableListOf<JsonObject>()
        var offset = 0
        while (true) {
            coroutineContext.ensureActive()
            val result = fetchContainer(
                path = path,
                server = server,
                parameters = parameters + listOf(
                    "X-Plex-Container-Start" to offset.toString(),
                    "X-Plex-Container-Size" to "200"
                )
            )
            val actualOffset = result["offset"]?.jsonPrimitive?.intOrNull
            if (actualOffset != null && actualOffset != offset) {
                throw MediaServerError.InvalidResponse
            }
            val meta = result["Metadata"]?.jsonArray?.map { it.jsonObject }.orEmpty()
            values.addAll(meta)
            val dirCount = result["Directory"]?.jsonArray?.size ?: 0
            val count = result["size"]?.jsonPrimitive?.intOrNull ?: (meta.size + dirCount)
            offset += count
            val total = result["totalSize"]?.jsonPrimitive?.intOrNull
            if (count <= 0 || total == null || offset >= total) {
                return@withContext values
            }
        }
        values
    }

    private suspend fun page(
        path: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery,
        parameters: List<Pair<String, String>> = emptyList()
    ): MediaServerItemPage = withContext(Dispatchers.IO) {
        val result = fetchContainer(
            path = path,
            server = server,
            parameters = parameters + listOf(
                "X-Plex-Container-Start" to (query.startIndex ?: 0).toString(),
                "X-Plex-Container-Size" to (query.limit ?: 200).toString()
            )
        )
        val items = result["Metadata"]?.jsonArray?.mapNotNull { mapLibraryItem(it.jsonObject) }.orEmpty()
        val total = result["totalSize"]?.jsonPrimitive?.intOrNull
            ?: result["size"]?.jsonPrimitive?.intOrNull
            ?: items.size
        MediaServerItemPage(items = items, totalRecordCount = total)
    }

    private fun sortParameters(query: MediaServerItemQuery): List<Pair<String, String>> {
        val suffix = if (query.sortOrder == MediaServerSortOrder.DESCENDING) ":desc" else ":asc"
        val fields = query.sortBy.mapNotNull { PLEX_SORT_KEYS[it]?.plus(suffix) }
        return listOf("sort" to fields.joinToString(","))
    }

    override suspend fun authenticate(login: MediaServerLogin): MediaServerAuthenticatedServer {
        if (login !is MediaServerLogin.PlexToken) throw MediaServerError.NotAuthenticated
        return withContext(Dispatchers.IO) {
            val provisional = MediaServerAuthenticatedServer(
                kind = MediaServerKind.PLEX,
                id = "",
                name = "Plex",
                baseAddress = login.address,
                accessToken = login.token,
                userId = login.userId
            )
            val root = fetchContainer("/", provisional)
            val identifier = root["machineIdentifier"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }
                ?: throw MediaServerError.MissingRequiredField("machineIdentifier")
            MediaServerAuthenticatedServer(
                kind = MediaServerKind.PLEX,
                id = identifier,
                name = root["friendlyName"]?.jsonPrimitive?.contentOrNull ?: "Plex",
                baseAddress = login.address,
                accessToken = login.token,
                userId = login.userId
            )
        }
    }

    override suspend fun views(server: MediaServerAuthenticatedServer): List<MediaServerLibraryView> = withContext(Dispatchers.IO) {
        val dirs = fetchContainer("/library/sections", server)["Directory"]?.jsonArray.orEmpty()
        dirs.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val title = obj["title"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            if (type != "movie" && type != "show") return@mapNotNull null
            MediaServerLibraryView(
                id = id,
                name = title,
                collectionType = if (type == "movie") "movies" else "tvshows",
                imageTags = MediaServerImageTags()
            )
        }
    }

    override suspend fun items(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        val params = mutableListOf<Pair<String, String>>()
        params.addAll(sortParameters(query))
        query.includeItemTypes?.let { kinds ->
            val typeList = kinds.mapNotNull { PLEX_TYPE_CODES[it] }.joinToString(",")
            params.add("type" to typeList)
        }
        return page("/library/sections/$viewId/all", server, query, params)
    }

    override suspend fun item(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): MediaServerLibraryItem = withContext(Dispatchers.IO) {
        val result = fetchContainer("/library/metadata/$itemId", server, listOf("includeExtras" to "1"))
        val first = result["Metadata"]?.jsonArray?.firstOrNull()?.jsonObject
            ?: throw MediaServerError.MissingRequiredField("Metadata")
        mapLibraryItem(first) ?: throw MediaServerError.MissingRequiredField("Metadata")
    }

    override suspend fun children(
        parent: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage = page("/library/metadata/${parent.metadata.id}/children", server, query)

    override suspend fun resumeItems(
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        val items = allMetadata("/hubs/home/continueWatching", server)
            .mapNotNull { mapLibraryItem(it) }
            .filter { (it.metadata.userData?.playbackPositionTicks ?: 0L) > 0L }
        return MediaServerItemPage.sliced(items, query.startIndex, query.limit)
    }

    override suspend fun latestItems(
        viewId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): List<MediaServerLibraryItem> = page(
        path = "/library/sections/$viewId/recentlyAdded",
        server = server,
        query = MediaServerItemQuery(limit = limit)
    ).items

    override suspend fun nextUp(
        server: MediaServerAuthenticatedServer,
        seriesId: String?,
        startIndex: Int?,
        limit: Int?
    ): MediaServerItemPage {
        val items = allMetadata("/library/onDeck", server)
            .mapNotNull { mapLibraryItem(it) }
            .filter { item ->
                val ep = item.episodeOrNull ?: return@filter false
                (seriesId == null || ep.seriesId == seriesId) &&
                    (item.metadata.userData?.playbackPositionTicks ?: 0L) == 0L
            }
        return MediaServerItemPage.sliced(items, startIndex, limit)
    }

    override suspend fun search(
        searchTerm: String,
        server: MediaServerAuthenticatedServer,
        query: MediaServerItemQuery
    ): MediaServerItemPage {
        val values = mutableListOf<JsonObject>()
        values.addAll(allMetadata("/search", server, listOf("query" to searchTerm)))
        if (query.includeItemTypes == null || MediaServerItemKind.BOX_SET in query.includeItemTypes) {
            values.addAll(allMetadata("/library/all", server, listOf("type" to "18", "title" to searchTerm)))
        }
        val seen = HashSet<String>()
        val items = values.mapNotNull { mapLibraryItem(it) }
            .filter { item ->
                (query.includeItemTypes == null || item.itemKind in query.includeItemTypes) &&
                    seen.add(item.metadata.id)
            }
            .sortedWith { left, right ->
                val cmp = NaturalMediaNameOrder.compare(left.metadata.name, right.metadata.name)
                if (query.sortOrder == MediaServerSortOrder.ASCENDING) cmp else -cmp
            }
        return MediaServerItemPage.sliced(items, query.startIndex, query.limit)
    }

    override suspend fun specialFeatures(
        itemId: String,
        server: MediaServerAuthenticatedServer
    ): List<MediaServerLibraryItem> = withContext(Dispatchers.IO) {
        val result = fetchContainer("/library/metadata/$itemId", server, listOf("includeExtras" to "1"))
        val first = result["Metadata"]?.jsonArray?.firstOrNull()?.jsonObject
        val extras = mutableListOf<JsonObject>()
        first?.get("Extras")?.jsonObject?.get("Metadata")?.jsonArray?.forEach { extras.add(it.jsonObject) }
        val primaryExtraKey = first?.get("primaryExtraKey")?.jsonPrimitive?.contentOrNull
        if (!primaryExtraKey.isNullOrBlank()) {
            val alreadyPresent = extras.any {
                primaryExtraKey == "/library/metadata/" + (it["ratingKey"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
            if (!alreadyPresent) {
                fetchContainer(primaryExtraKey, server)["Metadata"]?.jsonArray?.forEach { extras.add(it.jsonObject) }
            }
        }
        extras.mapNotNull { mapLibraryItem(it) }
    }

    override suspend fun similarItems(
        itemId: String,
        server: MediaServerAuthenticatedServer,
        limit: Int?
    ): MediaServerItemPage = withContext(Dispatchers.IO) {
        val hubs = fetchContainer("/library/metadata/$itemId/related", server)["Hub"]?.jsonArray.orEmpty()
        val items = hubs.map { it.jsonObject }
            .filter { it["hubIdentifier"]?.jsonPrimitive?.contentOrNull?.contains("similar") == true }
            .flatMap { it["Metadata"]?.jsonArray.orEmpty() }
            .mapNotNull { mapLibraryItem(it.jsonObject) }
        MediaServerItemPage.sliced(items, 0, limit)
    }

    override fun imageUrl(
        itemId: String,
        type: MediaServerImageType,
        tag: String?,
        size: MediaServerImageSize?,
        server: MediaServerAuthenticatedServer
    ): String {
        val path = tag ?: "/library/metadata/$itemId/thumb"
        if (path.contains("://")) {
            val external = path.toHttpUrlOrNull() ?: throw MediaServerError.InvalidResponse
            if (external.scheme != "http" && external.scheme != "https") throw MediaServerError.InvalidResponse
            return external.toString()
        }
        return buildPlexUrl(path, server)
    }

    override suspend fun playbackInfo(
        item: MediaServerLibraryItem,
        server: MediaServerAuthenticatedServer
    ): MediaServerPlaybackSession = withContext(Dispatchers.IO) {
        val meta = fetchContainer("/library/metadata/${item.metadata.id}", server)["Metadata"]
            ?.jsonArray?.firstOrNull()?.jsonObject ?: throw MediaServerError.InvalidResponse
        val medias = meta["Media"]?.jsonArray.orEmpty()
        val updatedAt = meta["updatedAt"]?.jsonPrimitive?.longOrNull?.toString()
        val durationTicks = meta["duration"]?.jsonPrimitive?.longOrNull?.times(10_000L)
        val sources = medias.mapNotNull { mediaEl ->
            val m = mediaEl.jsonObject
            val mediaId = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val parts = m["Part"]?.jsonArray ?: return@mapNotNull null
            if (parts.size != 1) return@mapNotNull null
            val part = parts.first().jsonObject
            val partKey = part["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val streams = mapPlexStreams(part["Stream"]?.jsonArray)
            val partSize = part["size"]?.jsonPrimitive?.longOrNull
            MediaServerMediaSource(
                id = mediaId,
                displayName = mediaLabel(m),
                container = m["container"]?.jsonPrimitive?.contentOrNull,
                sizeInBytes = partSize,
                mediaStreams = streams,
                defaultStreamIndexes = MediaServerDefaultStreamIndexes(
                    video = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.VIDEO }?.index,
                    audio = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.AUDIO && it.isDefault }?.index,
                    subtitle = streams.firstOrNull { it.kind == MediaServerMediaStreamKind.SUBTITLE && it.isDefault }?.index
                ),
                directPlayUrl = buildPlexUrl(partKey, server),
                versionedIdentity = MediaServerVersionedIdentity.mediaServer(
                    provider = "plex",
                    serverId = server.id,
                    itemId = item.metadata.id,
                    mediaSourceId = mediaId,
                    itemEntityTag = updatedAt,
                    sizeInBytes = partSize,
                    runTimeTicks = durationTicks
                )
            )
        }
        if (sources.isEmpty()) throw MediaServerError.DirectPlayUnavailable(item.metadata.id)
        MediaServerPlaybackSession(id = UUID.randomUUID().toString(), mediaSources = sources)
    }

    override fun externalSubtitleUrl(
        stream: MediaServerMediaStream,
        server: MediaServerAuthenticatedServer
    ): String {
        val path = stream.deliveryUrl ?: throw MediaServerError.ExternalSubtitleUnavailable(stream.index)
        return buildPlexUrl(path, server)
    }

    override suspend fun sendPlayingStarted(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = sendTimeline(report, state = "playing", server = server)

    override suspend fun sendProgress(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) {
        if (report.progressEvent == MediaServerPlaybackReport.ProgressEvent.AUDIO_TRACK_CHANGE ||
            report.progressEvent == MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE
        ) {
            persistTrackSelection(report, server)
        }
        sendTimeline(report, state = if (report.isPaused) "paused" else "playing", server = server)
    }

    override suspend fun sendStopped(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = sendTimeline(report, state = "stopped", server = server)

    private suspend fun persistTrackSelection(
        report: MediaServerPlaybackReport,
        server: MediaServerAuthenticatedServer
    ) = withContext(Dispatchers.IO) {
        val result = fetchContainer("/library/metadata/${report.itemId}", server)
        val media = result["Metadata"]?.jsonArray?.firstOrNull()?.jsonObject
            ?.get("Media")?.jsonArray?.map { it.jsonObject }
            ?.firstOrNull { it["id"]?.jsonPrimitive?.contentOrNull == report.mediaSourceId }
            ?: throw MediaServerError.InvalidResponse
        val part = media["Part"]?.jsonArray?.firstOrNull()?.jsonObject ?: throw MediaServerError.InvalidResponse
        val partId = part["id"]?.jsonPrimitive?.contentOrNull ?: throw MediaServerError.InvalidResponse
        val streams = part["Stream"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val parameter = when (report.progressEvent) {
            MediaServerPlaybackReport.ProgressEvent.AUDIO_TRACK_CHANGE -> {
                val idx = report.audioStreamIndex ?: return@withContext
                val streamId = streams.firstOrNull {
                    it["streamType"]?.jsonPrimitive?.intOrNull == 2 && it["index"]?.jsonPrimitive?.intOrNull == idx
                }?.get("id")?.jsonPrimitive?.contentOrNull ?: return@withContext
                "audioStreamID" to streamId
            }
            MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE -> {
                val idx = report.subtitleStreamIndex ?: -1
                if (idx < 0) {
                    "subtitleStreamID" to "0"
                } else {
                    val streamId = streams.firstOrNull {
                        it["streamType"]?.jsonPrimitive?.intOrNull == 3 &&
                            (it["index"]?.jsonPrimitive?.intOrNull ?: it["id"]?.jsonPrimitive?.intOrNull) == idx
                    }?.get("id")?.jsonPrimitive?.contentOrNull ?: return@withContext
                    "subtitleStreamID" to streamId
                }
            }
            else -> return@withContext
        }
        executePlexData(
            path = "/library/parts/$partId",
            server = server,
            parameters = listOf(parameter, "allParts" to "1"),
            method = "PUT"
        )
    }

    private suspend fun sendTimeline(
        report: MediaServerPlaybackReport,
        state: String,
        server: MediaServerAuthenticatedServer
    ) = withContext(Dispatchers.IO) {
        val durationMs = if (report.durationTicks != null) {
            report.durationTicks / 10_000L
        } else {
            (item(report.itemId, server).metadata.runTimeTicks ?: 0L) / 10_000L
        }
        val timeMs = (report.positionTicks / 10_000L).toString()
        executePlexData(
            path = "/:/timeline",
            server = server,
            parameters = listOf(
                "ratingKey" to report.itemId,
                "key" to "/library/metadata/${report.itemId}",
                "duration" to durationMs.toString(),
                "state" to state,
                "time" to timeMs,
                "playbackTime" to timeMs,
                "session" to report.playSessionId
            )
        )
        Unit
    }

    private fun mapLibraryItem(obj: JsonObject): MediaServerLibraryItem? {
        val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: return null
        if (type !in SUPPORTED_PLEX_TYPES) return null
        val id = obj["ratingKey"]?.jsonPrimitive?.contentOrNull
            ?: throw MediaServerError.MissingRequiredField("ratingKey/title")
        val name = obj["title"]?.jsonPrimitive?.contentOrNull
            ?: throw MediaServerError.MissingRequiredField("ratingKey/title")
        val sources = obj["Media"]?.jsonArray?.mapNotNull { el ->
            val m = el.jsonObject
            val mid = m["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val firstPart = m["Part"]?.jsonArray?.firstOrNull()?.jsonObject
            MediaServerMediaSourceDescription(
                id = mid,
                displayName = mediaLabel(m),
                container = m["container"]?.jsonPrimitive?.contentOrNull,
                sizeInBytes = firstPart?.get("size")?.jsonPrimitive?.longOrNull,
                bitrate = m["bitrate"]?.jsonPrimitive?.intOrNull?.times(1000),
                mediaStreams = mapPlexStreams(firstPart?.get("Stream")?.jsonArray)
            )
        }.orEmpty()
        val thumb = obj["thumb"]?.jsonPrimitive?.contentOrNull
        val clearLogo = obj["Image"]?.jsonArray?.map { it.jsonObject }
            ?.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "clearLogo" }
            ?.get("url")?.jsonPrimitive?.contentOrNull
        val art = obj["art"]?.jsonPrimitive?.contentOrNull
        val leafCount = obj["leafCount"]?.jsonPrimitive?.intOrNull
        val viewedLeafCount = obj["viewedLeafCount"]?.jsonPrimitive?.intOrNull ?: 0
        val unplayed = leafCount?.let { maxOf(0, it - viewedLeafCount) }
        val metadata = MediaServerItemMetadata(
            id = id,
            name = name,
            imageTags = MediaServerImageTags(
                primary = thumb,
                logo = clearLogo,
                thumb = thumb,
                backdrops = listOfNotNull(art)
            ),
            overview = obj["summary"]?.jsonPrimitive?.contentOrNull,
            runTimeTicks = obj["duration"]?.jsonPrimitive?.longOrNull?.times(10_000L),
            userData = MediaServerUserData(
                playbackPositionTicks = (obj["viewOffset"]?.jsonPrimitive?.longOrNull ?: 0L) * 10_000L,
                played = (obj["viewCount"]?.jsonPrimitive?.intOrNull ?: 0) > 0,
                unplayedItemCount = unplayed
            ),
            entityTag = obj["updatedAt"]?.jsonPrimitive?.longOrNull?.toString(),
            sizeInBytes = obj["Media"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("Part")?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("size")?.jsonPrimitive?.longOrNull,
            productionYear = obj["year"]?.jsonPrimitive?.intOrNull,
            officialRating = obj["contentRating"]?.jsonPrimitive?.contentOrNull,
            communityRating = obj["rating"]?.jsonPrimitive?.doubleOrNull,
            genres = obj["Genre"]?.jsonArray?.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull }.orEmpty(),
            studios = obj["studio"]?.jsonPrimitive?.contentOrNull?.let { listOf(MediaServerStudio(it)) }.orEmpty(),
            people = obj["Role"]?.jsonArray?.mapNotNull { el ->
                val p = el.jsonObject
                val tag = p["tag"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                MediaServerPerson(
                    id = p["id"]?.jsonPrimitive?.contentOrNull,
                    name = tag,
                    role = p["role"]?.jsonPrimitive?.contentOrNull,
                    type = "Actor",
                    primaryImageTag = p["thumb"]?.jsonPrimitive?.contentOrNull
                )
            }.orEmpty(),
            productionLocations = obj["Country"]?.jsonArray?.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull }.orEmpty(),
            mediaSources = sources
        )
        return when (type) {
            "movie", "clip" -> MediaServerLibraryItem.Movie(MediaServerMovie(metadata))
            "show" -> MediaServerLibraryItem.Series(MediaServerSeries(metadata))
            "season" -> {
                val parent = obj["parentRatingKey"]?.jsonPrimitive?.contentOrNull
                    ?: throw MediaServerError.MissingRequiredField("parentRatingKey")
                MediaServerLibraryItem.Season(
                    MediaServerSeason(metadata = metadata, seriesId = parent, indexNumber = obj["index"]?.jsonPrimitive?.intOrNull)
                )
            }
            "episode" -> {
                val series = obj["grandparentRatingKey"]?.jsonPrimitive?.contentOrNull
                    ?: throw MediaServerError.MissingRequiredField("grandparentRatingKey")
                MediaServerLibraryItem.Episode(
                    MediaServerEpisode(
                        metadata = metadata,
                        seriesId = series,
                        seasonId = obj["parentRatingKey"]?.jsonPrimitive?.contentOrNull,
                        seasonNumber = obj["parentIndex"]?.jsonPrimitive?.intOrNull,
                        episodeNumber = obj["index"]?.jsonPrimitive?.intOrNull
                    )
                )
            }
            "collection" -> MediaServerLibraryItem.BoxSet(MediaServerBoxSet(metadata))
            else -> null
        }
    }

    private fun mediaLabel(media: JsonObject): String {
        val res = media["videoResolution"]?.jsonPrimitive?.contentOrNull?.let { r ->
            if (r.toIntOrNull() == null) r.uppercase(Locale.US) else "${r}p"
        }
        val codec = media["videoCodec"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)
        val container = media["container"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US)
        return listOfNotNull(res, codec, container).joinToString(" · ")
    }

    private fun mapPlexStreams(array: JsonArray?): List<MediaServerMediaStream> {
        val raw = array?.map { it.jsonObject }.orEmpty()
        return raw.mapNotNull { st ->
            val streamType = st["streamType"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
            val kind = when (streamType) {
                1 -> MediaServerMediaStreamKind.VIDEO
                2 -> MediaServerMediaStreamKind.AUDIO
                3 -> MediaServerMediaStreamKind.SUBTITLE
                else -> return@mapNotNull null
            }
            val key = st["key"]?.jsonPrimitive?.contentOrNull
            val index = st["index"]?.jsonPrimitive?.intOrNull
                ?: (if (key != null) st["id"]?.jsonPrimitive?.intOrNull else null)
                ?: return@mapNotNull null
            val selected = st["selected"]?.jsonPrimitive?.booleanOrNull == true
            val isDefaultFlag = st["default"]?.jsonPrimitive?.booleanOrNull == true
            val anySelectedOfType = raw.any {
                it["streamType"]?.jsonPrimitive?.intOrNull == streamType &&
                    it["selected"]?.jsonPrimitive?.booleanOrNull == true
            }
            val isDefault = selected || (streamType != 3 && isDefaultFlag && !anySelectedOfType)
            MediaServerMediaStream(
                index = index,
                kind = kind,
                codec = st["codec"]?.jsonPrimitive?.contentOrNull,
                language = st["languageCode"]?.jsonPrimitive?.contentOrNull,
                displayLanguage = st["language"]?.jsonPrimitive?.contentOrNull,
                displayTitle = st["displayTitle"]?.jsonPrimitive?.contentOrNull,
                channels = st["channels"]?.jsonPrimitive?.intOrNull,
                width = st["width"]?.jsonPrimitive?.intOrNull,
                height = st["height"]?.jsonPrimitive?.intOrNull,
                bitRate = st["bitrate"]?.jsonPrimitive?.intOrNull?.times(1000),
                isDefault = isDefault,
                isForced = st["forced"]?.jsonPrimitive?.booleanOrNull == true,
                isExternal = key != null,
                deliveryUrl = key
            )
        }
    }

    fun requestPin(nowMs: Long = System.currentTimeMillis()): PlexPinResponse {
        val reqBuilder = Request.Builder()
            .url("${plexTvBaseUrl.trimEnd('/')}/api/v2/pins?strong=true")
            .post("".toRequestBody())
        plexHeaders(includeToken = false).forEach { (k, v) -> reqBuilder.header(k, v) }
        val body = client(plexTvBaseUrl).newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
        val obj = json.parseToJsonElement(body).jsonObject
        val id = obj["id"]?.jsonPrimitive?.longOrNull ?: throw MediaServerError.MissingRequiredField("id")
        val code = obj["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val expiresIn = obj["expiresIn"]?.jsonPrimitive?.longOrNull ?: 300L
        return PlexPinResponse(
            id = id,
            code = code,
            expiresAtEpochMs = nowMs + expiresIn * 1000L,
            authToken = obj["authToken"]?.jsonPrimitive?.contentOrNull
        )
    }

    fun pollPin(pin: PlexPinResponse, nowMs: Long = System.currentTimeMillis()): PlexPinResponse? {
        if (nowMs >= pin.expiresAtEpochMs) {
            throw IOException("Plex sign-in expired. Please try again.")
        }
        val reqBuilder = Request.Builder()
            .url("${plexTvBaseUrl.trimEnd('/')}/api/v2/pins/${pin.id}?code=${encode(pin.code)}")
            .get()
        plexHeaders(includeToken = false).forEach { (k, v) -> reqBuilder.header(k, v) }
        return client(plexTvBaseUrl).newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 404) {
                return@use null
            }
            if (!resp.isSuccessful) {
                throw MediaServerError.HttpStatus(resp.code)
            }
            val obj = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
            val authToken = obj["authToken"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            pin.copy(authToken = authToken)
        }
    }

    fun listLibraries(): List<MediaServerLibrary> {
        val container = getMediaContainer("$base/library/sections")
        val dirs = container["Directory"]?.jsonArray ?: JsonArray(emptyList())
        return dirs.mapNotNull { el ->
            val obj = el.jsonObject
            val key = obj["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val type = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (type.isNotEmpty() && type != "movie" && type != "show") return@mapNotNull null
            MediaServerLibrary(
                id = key,
                title = obj["title"]?.jsonPrimitive?.contentOrNull ?: key,
                collectionType = when (type) {
                    "movie" -> "movies"
                    "show" -> "tvshows"
                    else -> type
                }
            )
        }
    }

    fun listSectionItems(sectionKey: String): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/sections/$sectionKey/all")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
    }

    fun listLatest(sectionKey: String, limit: Int = 20): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/sections/$sectionKey/recentlyAdded?X-Plex-Container-Start=0&X-Plex-Container-Size=$limit")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
    }

    fun listContinueWatching(): List<MediaServerItem> {
        val container = getMediaContainer("$base/hubs/home/continueWatching")
        return parseMetadataArray(container["Metadata"]?.jsonArray).filter { it.resumePositionUs > 0L }
    }

    fun listOnDeck(): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/onDeck")
        return parseMetadataArray(container["Metadata"]?.jsonArray).filter {
            it.kind == MediaServerItemKind.EPISODE && it.resumePositionUs == 0L
        }
    }

    fun getItemDetails(ratingKey: String): MediaServerItem? {
        val container = getMediaContainer("$base/library/metadata/$ratingKey?includeExtras=1")
        return parseMetadataArray(container["Metadata"]?.jsonArray).firstOrNull()
    }

    fun listChildren(ratingKey: String): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/metadata/$ratingKey/children")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
    }

    fun listRelatedItems(ratingKey: String): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/metadata/$ratingKey/related")
        val hubs = container["Hub"]?.jsonArray ?: JsonArray(emptyList())
        return hubs.map { it.jsonObject }
            .filter { it["hubIdentifier"]?.jsonPrimitive?.contentOrNull?.contains("similar") == true }
            .flatMap { hub -> parseMetadataArray(hub["Metadata"]?.jsonArray) }
    }

    fun reportTimeline(
        ratingKey: String,
        state: String,
        positionMs: Long,
        durationMs: Long,
        sessionId: String = "enchron-session"
    ): Boolean {
        val safeDuration = durationMs.coerceAtLeast(1L)
        val safeTime = positionMs.coerceIn(0L, safeDuration)
        val url = "$base/:/timeline?ratingKey=${encode(ratingKey)}&key=${encode("/library/metadata/$ratingKey")}&duration=$safeDuration&state=${encode(state)}&time=$safeTime&playbackTime=$safeTime&session=${encode(sessionId)}"
        val reqBuilder = Request.Builder().url(url).get()
        plexHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        return client().newCall(reqBuilder.build()).execute().use { it.isSuccessful }
    }

    fun downloadExternalSubtitle(url: String): ByteArray? {
        val reqBuilder = Request.Builder().url(url).get()
        plexHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        return runCatching {
            client().newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.bytes()
            }
        }.getOrNull()
    }

    fun openStreamByteSource(version: MediaServerVersion): MediaByteSource {
        val raw = MediaServerByteSource(
            streamUrl = version.streamUrl,
            accessToken = token.orEmpty(),
            kind = MediaServerKind.PLEX,
            contentLength = version.sizeBytes.takeIf { it > 0L },
            trustPolicy = trustPolicy,
            clientOverride = customClient,
            identifier = "plex:${config.id}:${version.id}"
        )
        return BufferedMediaByteSource(ResilientMediaByteSource(raw), maxConcurrentReads = 4)
    }

    private fun parseMetadataArray(array: JsonArray?): List<MediaServerItem> {
        if (array == null) return emptyList()
        return array.mapNotNull { el ->
            val obj = el.jsonObject
            val ratingKey = obj["ratingKey"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val typeStr = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val itemKind = when (typeStr.lowercase(Locale.US)) {
                "movie", "clip" -> MediaServerItemKind.MOVIE
                "show" -> MediaServerItemKind.SERIES
                "season" -> MediaServerItemKind.SEASON
                "episode" -> MediaServerItemKind.EPISODE
                "collection" -> MediaServerItemKind.FOLDER
                else -> MediaServerItemKind.OTHER
            }
            val durationMs = obj["duration"]?.jsonPrimitive?.longOrNull ?: 0L
            val viewOffsetMs = obj["viewOffset"]?.jsonPrimitive?.longOrNull ?: 0L
            val viewCount = obj["viewCount"]?.jsonPrimitive?.intOrNull ?: 0
            val medias = obj["Media"]?.jsonArray ?: JsonArray(emptyList())
            val versions = medias.mapNotNull { mediaEl ->
                val m = mediaEl.jsonObject
                val part = m["Part"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@mapNotNull null
                val partKey = part["key"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val tokenQuery = token?.takeIf { it.isNotBlank() }?.let { "?X-Plex-Token=${encode(it)}" }.orEmpty()
                MediaServerVersion(
                    id = m["id"]?.jsonPrimitive?.contentOrNull ?: partKey,
                    name = mediaLabel(m).ifBlank { "Direct" },
                    container = m["container"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sizeBytes = part["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                    bitrate = (m["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L) * 1000L,
                    supportsDirectPlay = true,
                    streamUrl = "$base$partKey$tokenQuery",
                    videoResolution = m["videoResolution"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US).orEmpty(),
                    videoCodec = m["videoCodec"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US).orEmpty(),
                    audioSummary = m["audioCodec"]?.jsonPrimitive?.contentOrNull?.uppercase(Locale.US).orEmpty()
                )
            }
            val thumb = obj["thumb"]?.jsonPrimitive?.contentOrNull
            val art = obj["art"]?.jsonPrimitive?.contentOrNull
            val logo = obj["Image"]?.jsonArray?.map { it.jsonObject }
                ?.firstOrNull { it["type"]?.jsonPrimitive?.contentOrNull == "clearLogo" }
                ?.get("url")?.jsonPrimitive?.contentOrNull
            val tokenSuffix = token?.takeIf { it.isNotBlank() }?.let { "?X-Plex-Token=${encode(it)}" }.orEmpty()
            val genres = obj["Genre"]?.jsonArray?.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull } ?: emptyList()
            val people = buildList {
                obj["Role"]?.jsonArray?.forEach { roleEl ->
                    val r = roleEl.jsonObject
                    val name = r["tag"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    add(
                        MediaServerPerson(
                            id = r["id"]?.jsonPrimitive?.contentOrNull,
                            name = name,
                            role = r["role"]?.jsonPrimitive?.contentOrNull,
                            type = "Actor",
                            avatarUrl = r["thumb"]?.jsonPrimitive?.contentOrNull
                        )
                    )
                }
                obj["Director"]?.jsonArray?.forEach { dirEl ->
                    val d = dirEl.jsonObject
                    val name = d["tag"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    add(
                        MediaServerPerson(
                            id = d["id"]?.jsonPrimitive?.contentOrNull,
                            name = name,
                            role = "Director",
                            type = "Director",
                            avatarUrl = d["thumb"]?.jsonPrimitive?.contentOrNull
                        )
                    )
                }
            }
            val leafCount = obj["leafCount"]?.jsonPrimitive?.intOrNull
            val viewedLeafCount = obj["viewedLeafCount"]?.jsonPrimitive?.intOrNull ?: 0
            MediaServerItem(
                id = ratingKey,
                serverId = config.id,
                serverKind = MediaServerKind.PLEX,
                title = obj["title"]?.jsonPrimitive?.contentOrNull ?: ratingKey,
                kind = itemKind,
                overview = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                year = obj["year"]?.jsonPrimitive?.intOrNull,
                runtimeUs = durationMs * 1000L,
                resumePositionUs = viewOffsetMs * 1000L,
                watched = viewCount > 0 && viewOffsetMs == 0L,
                seriesId = obj["grandparentRatingKey"]?.jsonPrimitive?.contentOrNull,
                seriesName = obj["grandparentTitle"]?.jsonPrimitive?.contentOrNull,
                seasonNumber = obj["parentIndex"]?.jsonPrimitive?.intOrNull,
                episodeNumber = obj["index"]?.jsonPrimitive?.intOrNull,
                primaryExtraKey = obj["primaryExtraKey"]?.jsonPrimitive?.contentOrNull,
                versions = versions,
                primaryArtworkUrl = thumb?.let { "$base$it$tokenSuffix" },
                thumbUrl = thumb?.let { "$base$it$tokenSuffix" },
                backdropUrl = art?.let { "$base$it$tokenSuffix" },
                logoUrl = logo?.let { if (it.contains("://")) it else "$base$it$tokenSuffix" },
                genres = genres,
                officialRating = obj["contentRating"]?.jsonPrimitive?.contentOrNull,
                communityRating = obj["audienceRating"]?.jsonPrimitive?.doubleOrNull
                    ?: obj["rating"]?.jsonPrimitive?.doubleOrNull,
                people = people,
                unplayedCount = leafCount?.let { maxOf(0, it - viewedLeafCount) }
            )
        }
    }

    private fun getMediaContainer(url: String): JsonObject {
        val reqBuilder = Request.Builder().url(url).get()
        plexHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        val body = client().newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(body).jsonObject
        return root["MediaContainer"]?.jsonObject ?: root
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    companion object {
        private val SUPPORTED_PLEX_TYPES: Set<String> = setOf("movie", "show", "season", "episode", "collection", "clip")
        private val PLEX_TYPE_CODES: Map<MediaServerItemKind, String> = mapOf(
            MediaServerItemKind.MOVIE to "1",
            MediaServerItemKind.SERIES to "2",
            MediaServerItemKind.SEASON to "3",
            MediaServerItemKind.EPISODE to "4",
            MediaServerItemKind.BOX_SET to "18"
        )
        private val PLEX_SORT_KEYS: Map<MediaServerItemSort, String> = mapOf(
            MediaServerItemSort.SORT_NAME to "titleSort",
            MediaServerItemSort.INDEX_NUMBER to "index",
            MediaServerItemSort.DATE_CREATED to "addedAt",
            MediaServerItemSort.DATE_PLAYED to "lastViewedAt",
            MediaServerItemSort.PREMIERE_DATE to "originallyAvailableAt",
            MediaServerItemSort.COMMUNITY_RATING to "rating",
            MediaServerItemSort.RUNTIME to "duration",
            MediaServerItemSort.RANDOM to "random"
        )
    }
}

@Serializable
data class PlexPinDto(
    val id: Long,
    val code: String,
    val authToken: String? = null,
    val expiresIn: Int? = null
)

@Serializable
data class PlexResource(
    val name: String,
    val clientIdentifier: String,
    val provides: String,
    val accessToken: String? = null,
    val connections: List<Connection> = emptyList()
) {
    val id: String get() = clientIdentifier

    @Serializable
    data class Connection(
        val uri: String,
        val local: Boolean,
        val relay: Boolean? = null
    )
}

@Serializable
private data class PlexUserDto(val id: Long)

class PlexAccount(
    private val client: PlexClient,
    private val session: MediaServerSessionViewModel,
    private val httpClient: OkHttpClient,
    private val plexTvBaseUrl: String = "https://plex.tv",
    private val pollIntervalMs: Long = 1_000L,
    private val authorizeCleartext: suspend (String) -> Boolean = { true }
) {
    sealed interface State {
        data object Idle : State
        data class Authorizing(val authUrl: String) : State
        data class Servers(val servers: List<PlexResource>, val userId: String) : State
        data object Connecting : State
    }

    @Volatile
    var state: State = State.Idle
        private set

    @Volatile
    var error: String? = null
        private set

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private var activeJob: Job? = null

    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        state = State.Idle
    }

    fun start(scope: CoroutineScope, open: (String) -> Unit): Job {
        cancel()
        error = null
        val job = scope.launch {
            try {
                val pin = requestPin()
                val authUrl = buildAuthUrl(pin.code)
                ensureActive()
                state = State.Authorizing(authUrl)
                open(authUrl)
                val deadlineMs = System.currentTimeMillis() + (pin.expiresIn ?: 300).toLong() * 1000L
                while (System.currentTimeMillis() < deadlineMs) {
                    delay(pollIntervalMs)
                    val polled = try {
                        pollPin(pin.id, pin.code)
                    } catch (err: MediaServerError.HttpStatus) {
                        if (err.statusCode == 404) continue else throw err
                    }
                    val token = polled.authToken?.takeIf { it.isNotEmpty() }
                    if (token != null) {
                        val (user, resources) = coroutineScope {
                            val userDeferred = async { fetchUser(token) }
                            val resourcesDeferred = async { fetchResources(token) }
                            userDeferred.await() to resourcesDeferred.await()
                        }
                        val servers = resources.filter { res ->
                            res.provides.split(',').contains("server") && res.accessToken != null
                        }
                        ensureActive()
                        state = State.Servers(servers = servers, userId = user.id.toString())
                        return@launch
                    }
                }
                error = "Plex sign-in expired. Please try again."
                state = State.Idle
            } catch (_: CancellationException) {
            } catch (err: Throwable) {
                error = err.message ?: err.javaClass.simpleName
                state = State.Idle
            }
        }
        activeJob = job
        return job
    }

    fun connect(scope: CoroutineScope, resource: PlexResource, userId: String): Job {
        activeJob?.cancel()
        val job = scope.launch {
            connectToServer(resource, userId)
        }
        activeJob = job
        return job
    }

    suspend fun connectToServer(resource: PlexResource, userId: String) {
        val token = resource.accessToken ?: return
        state = State.Connecting
        error = null
        var lastError: Throwable? = null
        val ranked = rankConnections(resource.connections)
        for (connection in ranked) {
            try {
                if (!authorizeCleartext(connection.uri)) continue
                val authenticated = client.authenticate(
                    MediaServerLogin.PlexToken(address = connection.uri, token = token, userId = userId)
                )
                if (authenticated.id != resource.clientIdentifier) {
                    throw MediaServerError.InvalidResponse
                }
                session.install(authenticated)
                state = State.Idle
                return
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                lastError = err
            }
        }
        error = lastError?.message ?: "No available connection to this Plex server."
        state = State.Servers(listOf(resource), userId)
    }

    private fun buildAuthUrl(code: String): String {
        val q = listOf(
            "clientID" to client.clientIdentity.deviceId,
            "code" to code,
            "context[device][product]" to client.clientIdentity.name
        ).joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "https://app.plex.tv/auth#?$q"
    }

    private suspend fun requestPin(): PlexPinDto = withContext(Dispatchers.IO) {
        val body = executePlexTv(path = "/api/v2/pins", method = "POST", parameters = listOf("strong" to "true"))
        json.decodeFromString(PlexPinDto.serializer(), body)
    }

    private suspend fun pollPin(id: Long, code: String): PlexPinDto = withContext(Dispatchers.IO) {
        val body = executePlexTv(path = "/api/v2/pins/$id", parameters = listOf("code" to code))
        json.decodeFromString(PlexPinDto.serializer(), body)
    }

    private suspend fun fetchUser(token: String): PlexUserDto = withContext(Dispatchers.IO) {
        val body = executePlexTv(path = "/api/v2/user", token = token)
        json.decodeFromString(PlexUserDto.serializer(), body)
    }

    private suspend fun fetchResources(token: String): List<PlexResource> = withContext(Dispatchers.IO) {
        val body = executePlexTv(path = "/api/v2/resources", token = token, parameters = listOf("includeHttps" to "1"))
        json.decodeFromString(ListSerializer(PlexResource.serializer()), body)
    }

    private fun executePlexTv(
        path: String,
        method: String = "GET",
        token: String? = null,
        parameters: List<Pair<String, String>> = emptyList()
    ): String {
        val baseHttp = plexTvBaseUrl.toHttpUrlOrNull() ?: throw MediaServerError.InvalidBaseAddress
        val builder = baseHttp.newBuilder().encodedPath(path).query(null)
        parameters.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        val reqBuilder = Request.Builder()
            .url(builder.build())
            .header("Accept", "application/json")
            .header("X-Plex-Product", client.clientIdentity.name)
            .header("X-Plex-Client-Identifier", client.clientIdentity.deviceId)
        if (token != null) reqBuilder.header("X-Plex-Token", token)
        if (method == "GET") {
            reqBuilder.get()
        } else {
            reqBuilder.method(method, "".toRequestBody(null))
        }
        return httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw MediaServerError.HttpStatus(resp.code)
            resp.body?.string().orEmpty()
        }
    }

    companion object {
        fun rankConnections(connections: List<PlexResource.Connection>): List<PlexResource.Connection> {
            fun rank(c: PlexResource.Connection): Int {
                val httpsBonus = if (c.uri.lowercase(Locale.US).startsWith("https://")) 4 else 0
                val localBonus = if (c.local) 2 else 0
                val nonRelayBonus = if (c.relay == true) 0 else 1
                return httpsBonus + localBonus + nonRelayBonus
            }
            return connections.sortedByDescending { rank(it) }
        }
    }
}
