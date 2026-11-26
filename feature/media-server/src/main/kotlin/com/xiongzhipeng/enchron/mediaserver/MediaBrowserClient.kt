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
    private val base = config.baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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
        val req = Request.Builder()
            .url("$base/Users/AuthenticateByName")
            .header("Authorization", authorizationHeader(null))
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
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
        val root = getJson("$base/Users/$userId/Views")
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

    fun listItems(userId: String = config.userId, parentId: String): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items?ParentId=${encode(parentId)}&Fields=Overview,MediaSources,UserData,ProductionYear"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun listContinueWatching(userId: String = config.userId): List<MediaServerItem> {
        val url = "$base/Users/$userId/Items/Resume?Limit=24&Fields=Overview,MediaSources,UserData,ProductionYear"
        val root = getJson(url)
        val items = root["Items"]?.jsonArray ?: JsonArray(emptyList())
        return items.mapNotNull { parseItem(it.jsonObject) }
    }

    fun getItemDetails(userId: String = config.userId, itemId: String): MediaServerItem? {
        val root = getJson("$base/Users/$userId/Items/$itemId")
        return parseItem(root)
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
        val req = Request.Builder()
            .url(endpoint)
            .header("Authorization", authorizationHeader())
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        runCatching { client().newCall(req).execute().close() }
    }

    fun openStreamByteSource(version: MediaServerVersion): MediaByteSource {
        val raw = HttpRangeByteSource(
            identifier = "${config.kind.name.lowercase()}:${config.id}:${version.id}",
            url = version.streamUrl,
            client = client(),
            headers = mapOf("Authorization" to authorizationHeader()),
            knownLength = version.sizeBytes.takeIf { it > 0L }
        )
        return ResilientMediaByteSource(raw)
    }

    fun buildDirectPlayStreamUrl(itemId: String, mediaSourceId: String): String {
        val tokenPart = accessToken?.takeIf { it.isNotBlank() }?.let { "&api_key=${encode(it)}" }.orEmpty()
        return "$base/Videos/$itemId/stream?static=true&MediaSourceId=${encode(mediaSourceId)}$tokenPart"
    }

    private fun parseItem(obj: JsonObject): MediaServerItem? {
        val id = obj["Id"]?.jsonPrimitive?.contentOrNull ?: return null
        val typeRaw = obj["Type"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val kind = when (typeRaw.lowercase()) {
            "movie" -> MediaServerItemKind.MOVIE
            "series" -> MediaServerItemKind.SERIES
            "season" -> MediaServerItemKind.SEASON
            "episode" -> MediaServerItemKind.EPISODE
            "folder", "boxset", "collectionfolder" -> MediaServerItemKind.FOLDER
            else -> MediaServerItemKind.OTHER
        }
        val userData = obj["UserData"]?.jsonObject
        val resumeTicks = userData?.get("PlaybackPositionTicks")?.jsonPrimitive?.longOrNull ?: 0L
        val played = userData?.get("Played")?.jsonPrimitive?.booleanOrNull ?: false
        val runtimeTicks = obj["RunTimeTicks"]?.jsonPrimitive?.longOrNull ?: 0L
        val mediaSources = obj["MediaSources"]?.jsonArray ?: JsonArray(emptyList())
        val versions = mediaSources.mapNotNull { msEl ->
            val ms = msEl.jsonObject
            val supportsDirectPlay = ms["SupportsDirectPlay"]?.jsonPrimitive?.booleanOrNull ?: true
            if (!supportsDirectPlay) return@mapNotNull null
            val msId = ms["Id"]?.jsonPrimitive?.contentOrNull ?: id
            val streams = ms["MediaStreams"]?.jsonArray ?: JsonArray(emptyList())
            val externalSubs = parseExternalSubtitles(itemId = id, mediaSourceId = msId, streams = streams)
            MediaServerVersion(
                id = msId,
                name = ms["Name"]?.jsonPrimitive?.contentOrNull ?: ms["Container"]?.jsonPrimitive?.contentOrNull ?: "Direct",
                container = ms["Container"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                sizeBytes = ms["Size"]?.jsonPrimitive?.longOrNull ?: 0L,
                bitrate = ms["Bitrate"]?.jsonPrimitive?.longOrNull ?: 0L,
                supportsDirectPlay = supportsDirectPlay,
                streamUrl = buildDirectPlayStreamUrl(id, msId),
                externalSubtitles = externalSubs
            )
        }
        val tokenParam = accessToken?.takeIf { it.isNotBlank() }?.let { "?api_key=${encode(it)}" }.orEmpty()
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
            primaryArtworkUrl = "$base/Items/$id/Images/Primary$tokenParam",
            backdropUrl = "$base/Items/$id/Images/Backdrop$tokenParam",
            logoUrl = "$base/Items/$id/Images/Logo$tokenParam"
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
        val req = Request.Builder()
            .url(url)
            .header("Authorization", authorizationHeader())
            .header("Accept", "application/json")
            .get()
            .build()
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
}
