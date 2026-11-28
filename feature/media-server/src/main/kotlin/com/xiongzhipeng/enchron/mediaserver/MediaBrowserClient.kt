package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.mediasource.CleartextDecision
import com.xiongzhipeng.enchron.mediasource.CleartextExposurePolicy
import com.xiongzhipeng.enchron.mediasource.HttpRangeByteSource
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import com.xiongzhipeng.enchron.mediasource.ResilientMediaByteSource
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

class MediaBrowserClient(
    private val config: MediaServerConfig,
    private val accessToken: String? = null,
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null
) {
    private val base: String = run {
        val trimmed = config.baseUrl.trim().trimEnd('/')
        val withScheme = if (trimmed.contains("://")) trimmed else "http://$trimmed"
        if (config.kind == MediaServerKind.EMBY && !withScheme.lowercase().endsWith("/emby")) {
            "$withScheme/emby"
        } else {
            withScheme
        }
    }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun applyAuthHeaders(builder: Request.Builder, tokenOverride: String? = accessToken): Request.Builder {
        val auth = authorizationHeader(tokenOverride)
        if (config.kind == MediaServerKind.EMBY) {
            builder.header("X-Emby-Authorization", auth)
            if (!tokenOverride.isNullOrBlank()) {
                builder.header("X-Emby-Token", tokenOverride)
            }
        }
        builder.header("Authorization", auth)
        return builder
    }

    private fun client(): OkHttpClient {
        if (customClient != null) return customClient
        val uri = URI(base)
        val decision = cleartextPolicy.decision(uri.scheme.orEmpty(), uri.host.orEmpty())
        if (decision is CleartextDecision.AskBeforeSending) {
            throw IOException("Cleartext exposure requires user confirmation for ${decision.host}")
        }
        return trustPolicy.buildOkHttpClient(uri.host.orEmpty())
    }

    fun authorizationHeader(tokenOverride: String? = accessToken): String {
        val baseHeader = """MediaBrowser Client="Enchron", Device="PICO Space Pro", DeviceId="${config.clientDeviceId}", Version="1.0.0""""
        return if (!tokenOverride.isNullOrBlank()) {
            """$baseHeader, Token="$tokenOverride""""
        } else {
            baseHeader
        }
    }

    fun authenticateByName(username: String, password: String): MediaServerAuthSession {
        val payload = """{"Username":${jsonQuote(username)},"Pw":${jsonQuote(password)}}"""
        val req = applyAuthHeaders(
            Request.Builder()
                .url("$base/Users/AuthenticateByName")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType())),
            tokenOverride = null
        ).build()
        val body = client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Authentication failed with HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(body).jsonObject
        val token = root["AccessToken"]?.jsonPrimitive?.contentOrNull
            ?: throw IOException("Missing AccessToken in authentication response")
        val userId = root["User"]?.jsonObject?.get("Id")?.jsonPrimitive?.contentOrNull.orEmpty()
        val serverName = root["ServerId"]?.jsonPrimitive?.contentOrNull ?: config.displayName
        return MediaServerAuthSession(userId = userId, accessToken = token, serverName = serverName)
    }

    fun listLibraries(userId: String = config.userId): List<MediaServerLibrary> {
        val root = getJson("$base/Users/$userId/Views?IncludeExternalContent=false")
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { el ->
            val obj = el.jsonObject
            val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            MediaServerLibrary(
                id = id,
                title = obj["Name"]?.jsonPrimitive?.contentOrNull ?: id,
                collectionType = obj["CollectionType"]?.jsonPrimitive?.contentOrNull.orEmpty()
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
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listContinueWatching(userId: String = config.userId): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/Resume?Limit=24&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun getItemDetails(userId: String = config.userId, itemId: String): MediaServerItem? {
        val url = "$base/Users/$userId/Items/$itemId?Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        return parseItem(root)
    }

    fun resolvePlaybackVersions(userId: String = config.userId, itemId: String): List<MediaServerVersion> {
        val payload = """{"UserId":${jsonQuote(userId)},"EnableDirectPlay":true,"EnableDirectStream":false,"EnableTranscoding":false,"IsPlayback":true}"""
        val req = applyAuthHeaders(
            Request.Builder()
                .url("$base/Items/$itemId/PlaybackInfo")
                .header("Accept", "application/json")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        ).build()
        val body = client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val mediaSources = root["MediaSources"]?.jsonArray ?: return emptyList()
        return parseMediaSources(itemId, mediaSources)
    }

    fun listSeasons(userId: String = config.userId, seriesId: String): List<MediaServerItem> {
        val url = "$base/Shows/$seriesId/Seasons?UserId=${encode(userId)}&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listEpisodes(
        userId: String = config.userId,
        seriesId: String,
        seasonId: String? = null
    ): List<MediaServerItem> {
        val seasonPart = seasonId?.takeIf { it.isNotBlank() }?.let { "&SeasonId=${encode(it)}" }.orEmpty()
        val url = "$base/Shows/$seriesId/Episodes?UserId=${encode(userId)}$seasonPart&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listLatest(userId: String = config.userId, parentId: String, limit: Int = 20): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/Latest?ParentId=${encode(parentId)}&Limit=$limit&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val req = applyAuthHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
        ).build()
        val body = client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val el = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return emptyList()
        val arr = if (el is JsonArray) el else el.jsonObject["Items"]?.jsonArray ?: JsonArray(emptyList())
        return arr.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listHomeNextUp(userId: String = config.userId, limit: Int = 20): List<MediaServerItem> {
        val url = "$base/Shows/NextUp?UserId=${encode(userId)}&Limit=$limit&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listNextUp(userId: String = config.userId, seriesId: String): MediaServerItem? {
        val url = "$base/Shows/NextUp?UserId=${encode(userId)}&SeriesId=${encode(seriesId)}&Limit=1&Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.firstOrNull()?.let { parseItem(it.jsonObject) }
    }

    fun listSpecialFeatures(userId: String = config.userId, itemId: String): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/$itemId/SpecialFeatures?Fields=$ITEM_FIELDS&EnableImages=true&EnableUserData=true"
        val req = applyAuthHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
        ).build()
        val body = client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string().orEmpty()
        }
        val el = json.parseToJsonElement(body)
        val arr = if (el is JsonArray) el else el.jsonObject["Items"]?.jsonArray ?: JsonArray(emptyList())
        return arr.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listSimilar(userId: String = config.userId, itemId: String): List<MediaServerItem> {
        val url = "$base/Items/$itemId/Similar?UserId=${encode(userId)}&Limit=12&Fields=Overview,UserData,ProductionYear"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun reportPlaybackProgress(
        itemId: String,
        mediaSourceId: String,
        positionUs: Long,
        isPaused: Boolean,
        stopped: Boolean = false
    ) {
        val ticks = positionUs.coerceAtLeast(0L) * 10L
        val endpoint = if (stopped) "$base/Sessions/Playing/Stopped" else "$base/Sessions/Playing/Progress"
        val payload = """{"ItemId":${jsonQuote(itemId)},"MediaSourceId":${jsonQuote(mediaSourceId)},"PositionTicks":$ticks,"IsPaused":$isPaused}"""
        val req = applyAuthHeaders(
            Request.Builder()
                .url(endpoint)
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        ).build()
        runCatching { client().newCall(req).execute().close() }
    }

    fun openStreamByteSource(version: MediaServerVersion): MediaByteSource {
        val auth = authorizationHeader()
        val headers = buildMap {
            put("Authorization", auth)
            if (config.kind == MediaServerKind.EMBY) {
                put("X-Emby-Authorization", auth)
                if (!accessToken.isNullOrBlank()) {
                    put("X-Emby-Token", accessToken)
                }
            }
        }
        val raw = HttpRangeByteSource(
            identifier = "${config.kind.name.lowercase()}:${config.id}:${version.id}",
            url = version.streamUrl,
            client = client(),
            headers = headers,
            knownLength = version.sizeBytes.takeIf { it > 0L }
        )
        return ResilientMediaByteSource(raw)
    }

    fun buildDirectPlayStreamUrl(itemId: String, mediaSourceId: String): String {
        val tokenPart = accessToken?.takeIf { it.isNotBlank() }?.let { "&api_key=${encode(it)}" }.orEmpty()
        return "$base/Videos/$itemId/stream?static=true&MediaSourceId=${encode(mediaSourceId)}$tokenPart"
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

    private fun parseMediaSources(id: String, mediaSources: JsonArray): List<MediaServerVersion> {
        return mediaSources.mapNotNull { msEl ->
            val ms = msEl.jsonObject
            val supportsDirectPlay = ms["SupportsDirectPlay"]?.jsonPrimitive?.booleanOrNull ?: true
            if (!supportsDirectPlay) return@mapNotNull null
            val msId = ms["Id"]?.jsonPrimitive?.contentOrNull ?: id
            val streams = ms["MediaStreams"]?.jsonArray ?: JsonArray(emptyList())
            val externalSubs = parseExternalSubtitles(itemId = id, mediaSourceId = msId, streams = streams)
            val videoStream = streams.firstOrNull {
                it.jsonObject["Type"]?.jsonPrimitive?.contentOrNull.equals("Video", ignoreCase = true)
            }?.jsonObject
            val videoHeight = videoStream?.get("Height")?.jsonPrimitive?.intOrNull
            val videoResolution = when {
                videoHeight == null -> ""
                videoHeight >= 2100 -> "4K"
                videoHeight >= 1000 -> "1080p"
                else -> "${videoHeight}p"
            }
            val videoCodec = videoStream?.get("Codec")?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty()
            val videoRange = videoStream?.get("VideoRange")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() && !it.equals("SDR", ignoreCase = true) }
                ?.uppercase().orEmpty()
            val audioTracks = streams.mapNotNull { el ->
                val s = el.jsonObject
                if (!s["Type"]?.jsonPrimitive?.contentOrNull.equals("Audio", ignoreCase = true)) return@mapNotNull null
                val lang = s["Language"]?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty()
                val codec = s["Codec"]?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty()
                val ch = s["Channels"]?.jsonPrimitive?.intOrNull?.let { "${it}ch" }.orEmpty()
                listOf(lang, codec, ch).filter { it.isNotBlank() }.joinToString(" ")
            }.distinct()
            val subtitleTracks = streams.mapNotNull { el ->
                val s = el.jsonObject
                if (!s["Type"]?.jsonPrimitive?.contentOrNull.equals("Subtitle", ignoreCase = true)) return@mapNotNull null
                s["DisplayTitle"]?.jsonPrimitive?.contentOrNull
                    ?: s["Language"]?.jsonPrimitive?.contentOrNull?.uppercase()
            }.distinct()
            MediaServerVersion(
                id = msId,
                name = ms["Name"]?.jsonPrimitive?.contentOrNull ?: ms["Container"]?.jsonPrimitive?.contentOrNull ?: "Direct",
                container = ms["Container"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                sizeBytes = ms["Size"]?.jsonPrimitive?.longOrNull ?: 0L,
                bitrate = ms["Bitrate"]?.jsonPrimitive?.longOrNull ?: 0L,
                supportsDirectPlay = supportsDirectPlay,
                streamUrl = buildDirectPlayStreamUrl(id, msId),
                externalSubtitles = externalSubs,
                videoResolution = videoResolution,
                videoCodec = videoCodec,
                videoRange = videoRange,
                audioSummary = audioTracks.take(4).joinToString(", "),
                subtitleSummary = subtitleTracks.take(6).joinToString(", ")
            )
        }
    }

    private fun parseItem(obj: JsonObject): MediaServerItem? {
        val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: return null
        val typeRaw = obj["Type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val kind = when (typeRaw.lowercase()) {
            "movie", "video" -> MediaServerItemKind.MOVIE
            "series" -> MediaServerItemKind.SERIES
            "season" -> MediaServerItemKind.SEASON
            "episode" -> MediaServerItemKind.EPISODE
            "boxset" -> MediaServerItemKind.FOLDER
            "folder", "collectionfolder" -> return null
            else -> MediaServerItemKind.OTHER
        }
        val userData = obj["UserData"]?.jsonObject
        val resumeTicks = userData?.get("PlaybackPositionTicks")?.jsonPrimitive?.longOrNull ?: 0L
        val played = userData?.get("Played")?.jsonPrimitive?.booleanOrNull ?: false
        val unplayedCount = userData?.get("UnplayedItemCount")?.jsonPrimitive?.intOrNull
        val runtimeTicks = obj["RunTimeTicks"]?.jsonPrimitive?.longOrNull ?: 0L
        val mediaSources = obj["MediaSources"]?.jsonArray ?: JsonArray(emptyList())
        val parsedVersions = parseMediaSources(id, mediaSources)
        val versions = if (mediaSources.isEmpty() && (kind == MediaServerItemKind.MOVIE || kind == MediaServerItemKind.EPISODE)) {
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
        val imageTags = obj["ImageTags"]?.jsonObject
        val primaryTag = imageTags?.get("Primary")?.jsonPrimitive?.contentOrNull
        val thumbTag = imageTags?.get("Thumb")?.jsonPrimitive?.contentOrNull
        val logoTag = imageTags?.get("Logo")?.jsonPrimitive?.contentOrNull
        val backdropTags = obj["BackdropImageTags"]?.jsonArray
        val parentBackdropTags = obj["ParentBackdropImageTags"]?.jsonArray
        val firstBackdropTag = backdropTags?.firstOrNull()?.jsonPrimitive?.contentOrNull
            ?: parentBackdropTags?.firstOrNull()?.jsonPrimitive?.contentOrNull
        val hasBackdrop = (backdropTags?.isNotEmpty() == true) || (parentBackdropTags?.isNotEmpty() == true)
        val backdropItemId = if (backdropTags?.isNotEmpty() == true) {
            id
        } else {
            obj["ParentBackdropItemId"]?.jsonPrimitive?.contentOrNull ?: id
        }
        val genres = obj["Genres"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
        val people = obj["People"]?.jsonArray?.mapNotNull { el ->
            val pObj = el.jsonObject
            val pName = pObj["Name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val pId = pObj["Id"]?.jsonPrimitive?.contentOrNull
            val pTag = pObj["PrimaryImageTag"]?.jsonPrimitive?.contentOrNull
            MediaServerPerson(
                id = pId,
                name = pName,
                role = pObj["Role"]?.jsonPrimitive?.contentOrNull,
                type = pObj["Type"]?.jsonPrimitive?.contentOrNull,
                avatarUrl = if (!pId.isNullOrBlank() && !pTag.isNullOrBlank()) {
                    buildImageUrl(pId, "Primary", pTag, 320)
                } else null
            )
        } ?: emptyList()
        return MediaServerItem(
            id = id,
            serverId = config.id,
            serverKind = config.kind,
            title = obj["Name"]?.jsonPrimitive?.contentOrNull ?: id,
            kind = kind,
            overview = obj["Overview"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            year = obj["ProductionYear"]?.jsonPrimitive?.intOrNull,
            runtimeUs = runtimeTicks / 10L,
            resumePositionUs = resumeTicks / 10L,
            watched = played,
            seriesId = obj["SeriesId"]?.jsonPrimitive?.contentOrNull,
            seriesName = obj["SeriesName"]?.jsonPrimitive?.contentOrNull,
            seasonNumber = obj["ParentIndexNumber"]?.jsonPrimitive?.intOrNull,
            episodeNumber = obj["IndexNumber"]?.jsonPrimitive?.intOrNull,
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
            officialRating = obj["OfficialRating"]?.jsonPrimitive?.contentOrNull,
            communityRating = obj["CommunityRating"]?.jsonPrimitive?.doubleOrNull,
            people = people,
            unplayedCount = unplayedCount
        )
    }

    private fun parseExternalSubtitles(
        itemId: String,
        mediaSourceId: String,
        streams: JsonArray
    ): List<MediaServerExternalSubtitle> {
        val out = mutableListOf<MediaServerExternalSubtitle>()
        var remappedExternalOrdinal = 0
        for (el in streams) {
            val st = el.jsonObject
            if (!st["Type"]?.jsonPrimitive?.contentOrNull.equals("Subtitle", ignoreCase = true)) continue
            val isExternal = st["IsExternal"]?.jsonPrimitive?.booleanOrNull == true
            if (!isExternal) continue
            val index = st["Index"]?.jsonPrimitive?.intOrNull ?: remappedExternalOrdinal
            val deliveryIndex = if (config.kind == MediaServerKind.JELLYFIN) {
                st["Index"]?.jsonPrimitive?.intOrNull ?: remappedExternalOrdinal
            } else {
                index
            }
            val codec = st["Codec"]?.jsonPrimitive?.contentOrNull?.lowercase()?.ifBlank { "srt" } ?: "srt"
            val explicitUrl = st["DeliveryUrl"]?.jsonPrimitive?.contentOrNull
            val resolvedUrl = when {
                !explicitUrl.isNullOrBlank() && explicitUrl.startsWith("http") -> explicitUrl
                !explicitUrl.isNullOrBlank() -> "$base/${explicitUrl.trimStart('/')}"
                else -> "$base/Videos/$itemId/$mediaSourceId/Subtitles/$deliveryIndex/0/Stream.$codec"
            }
            out.add(
                MediaServerExternalSubtitle(
                    streamIndex = index,
                    deliveryIndex = deliveryIndex,
                    language = st["Language"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    title = st["DisplayTitle"]?.jsonPrimitive?.contentOrNull
                        ?: st["Title"]?.jsonPrimitive?.contentOrNull
                        ?: "Subtitle #$deliveryIndex",
                    codec = codec,
                    deliveryUrl = resolvedUrl
                )
            )
            remappedExternalOrdinal++
        }
        return out
    }

    private fun getJson(url: String): JsonObject {
        val req = applyAuthHeaders(
            Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
        ).build()
        val body = client().newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("MediaBrowser HTTP ${resp.code} for $url")
            resp.body?.string().orEmpty()
        }
        return json.parseToJsonElement(body).jsonObject
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")

    private fun jsonQuote(v: String): String {
        val escaped = v.replace("\\", "\\\\").replace("\"", "\\\"")
        return "\"$escaped\""
    }

    companion object {
        private const val ITEM_FIELDS: String =
            "Overview,MediaStreams,MediaSources,UserData,ProductionYear,OfficialRating,CommunityRating,Genres,People"
    }
}
