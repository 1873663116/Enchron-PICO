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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URI
import java.net.URLEncoder

class PlexClient(
    private val config: MediaServerConfig,
    private val token: String? = null,
    private val plexTvBaseUrl: String = "https://plex.tv",
    private val trustPolicy: ServerTrustPolicy = ServerTrustPolicy(),
    private val cleartextPolicy: CleartextExposurePolicy = CleartextExposurePolicy(),
    private val customClient: OkHttpClient? = null
) {
    private val base = config.baseUrl.trimEnd('/')
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun client(targetBase: String = base): OkHttpClient {
        if (customClient != null) return customClient
        val uri = URI(targetBase)
        val decision = cleartextPolicy.decision(uri.scheme.orEmpty(), uri.host.orEmpty())
        if (decision is CleartextDecision.AskBeforeSending) {
            throw IOException("Cleartext exposure requires user confirmation for ${decision.host}")
        }
        return trustPolicy.buildOkHttpClient(uri.host.orEmpty())
    }

    private fun plexHeaders(includeToken: Boolean = true): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Accept"] = "application/json"
        map["X-Plex-Client-Identifier"] = config.clientDeviceId
        map["X-Plex-Product"] = "Enchron"
        map["X-Plex-Version"] = "1.0.0"
        map["X-Plex-Device"] = "PICO Space Pro"
        if (includeToken && !token.isNullOrBlank()) {
            map["X-Plex-Token"] = token
        }
        return map
    }

    fun requestPin(nowMs: Long = System.currentTimeMillis()): PlexPinResponse {
        val reqBuilder = Request.Builder()
            .url("${plexTvBaseUrl.trimEnd('/')}/api/v2/pins?strong=true")
            .post("".toRequestBody())
        plexHeaders(includeToken = false).forEach { (k, v) -> reqBuilder.header(k, v) }
        val body = client(plexTvBaseUrl).newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Plex PIN creation failed: HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
        val obj = json.parseToJsonElement(body).jsonObject
        val id = obj["id"]?.jsonPrimitive?.longOrNull ?: throw IOException("Missing Plex PIN id")
        val code = obj["code"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val expiresIn = obj["expiresIn"]?.jsonPrimitive?.longOrNull ?: 900L
        return PlexPinResponse(
            id = id,
            code = code,
            expiresAtEpochMs = nowMs + expiresIn * 1000L,
            authToken = obj["authToken"]?.jsonPrimitive?.contentOrNull
        )
    }

    fun pollPin(pin: PlexPinResponse, nowMs: Long = System.currentTimeMillis()): PlexPinResponse? {
        if (nowMs >= pin.expiresAtEpochMs) {
            throw IOException("Plex PIN expired")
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
                throw IOException("Plex PIN poll failed: HTTP ${resp.code}")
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
            MediaServerLibrary(
                id = key,
                title = obj["title"]?.jsonPrimitive?.contentOrNull ?: key,
                collectionType = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            )
        }
    }

    fun listSectionItems(sectionKey: String): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/sections/$sectionKey/all")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
    }

    fun listContinueWatching(): List<MediaServerItem> {
        val container = getMediaContainer("$base/hubs/continueWatching/items")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
    }

    fun listOnDeck(): List<MediaServerItem> {
        val container = getMediaContainer("$base/library/onDeck")
        return parseMetadataArray(container["Metadata"]?.jsonArray)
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
        val container = getMediaContainer("$base/hubs/metadata/$ratingKey/related")
        val hubs = container["Hub"]?.jsonArray ?: JsonArray(emptyList())
        return hubs.flatMap { hub ->
            parseMetadataArray(hub.jsonObject["Metadata"]?.jsonArray)
        }
    }

    fun reportTimeline(
        ratingKey: String,
        state: String,
        positionMs: Long,
        durationMs: Long
    ): Boolean {
        val safeDuration = durationMs.coerceAtLeast(1L)
        val safeTime = positionMs.coerceIn(0L, safeDuration)
        val url = "$base/:/timeline?ratingKey=${encode(ratingKey)}&key=${encode("/library/metadata/$ratingKey")}&state=${encode(state)}&time=$safeTime&duration=$safeDuration"
        val reqBuilder = Request.Builder().url(url).get()
        plexHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        return client().newCall(reqBuilder.build()).execute().use { it.isSuccessful }
    }

    fun openStreamByteSource(version: MediaServerVersion): MediaByteSource {
        val raw = HttpRangeByteSource(
            identifier = "plex:${config.id}:${version.id}",
            url = version.streamUrl,
            client = client(),
            headers = plexHeaders(),
            knownLength = version.sizeBytes.takeIf { it > 0L }
        )
        return ResilientMediaByteSource(raw)
    }

    private fun parseMetadataArray(array: JsonArray?): List<MediaServerItem> {
        if (array == null) return emptyList()
        return array.mapNotNull { el ->
            val obj = el.jsonObject
            val ratingKey = obj["ratingKey"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val typeStr = obj["type"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val kind = when (typeStr.lowercase()) {
                "movie" -> MediaServerItemKind.MOVIE
                "show" -> MediaServerItemKind.SERIES
                "season" -> MediaServerItemKind.SEASON
                "episode" -> MediaServerItemKind.EPISODE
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
                    name = m["videoResolution"]?.jsonPrimitive?.contentOrNull ?: m["container"]?.jsonPrimitive?.contentOrNull ?: "Direct",
                    container = m["container"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    sizeBytes = part["size"]?.jsonPrimitive?.longOrNull ?: 0L,
                    bitrate = m["bitrate"]?.jsonPrimitive?.longOrNull ?: 0L,
                    supportsDirectPlay = true,
                    streamUrl = "$base$partKey$tokenQuery",
                    videoResolution = m["videoResolution"]?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty(),
                    videoCodec = m["videoCodec"]?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty(),
                    audioSummary = m["audioCodec"]?.jsonPrimitive?.contentOrNull?.uppercase().orEmpty()
                )
            }
            val thumb = obj["thumb"]?.jsonPrimitive?.contentOrNull
            val art = obj["art"]?.jsonPrimitive?.contentOrNull
            val tokenSuffix = token?.takeIf { it.isNotBlank() }?.let { "?X-Plex-Token=${encode(it)}" }.orEmpty()
            val genres = obj["Genre"]?.jsonArray?.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.contentOrNull } ?: emptyList()
            val people = buildList {
                obj["Role"]?.jsonArray?.forEach { el ->
                    val r = el.jsonObject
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
                obj["Director"]?.jsonArray?.forEach { el ->
                    val d = el.jsonObject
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
            MediaServerItem(
                id = ratingKey,
                serverId = config.id,
                serverKind = MediaServerKind.PLEX,
                title = obj["title"]?.jsonPrimitive?.contentOrNull ?: ratingKey,
                kind = kind,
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
                genres = genres,
                officialRating = obj["contentRating"]?.jsonPrimitive?.contentOrNull,
                communityRating = obj["audienceRating"]?.jsonPrimitive?.doubleOrNull
                    ?: obj["rating"]?.jsonPrimitive?.doubleOrNull,
                people = people
            )
        }
    }

    private fun getMediaContainer(url: String): JsonObject {
        val reqBuilder = Request.Builder().url(url).get()
        plexHeaders().forEach { (k, v) -> reqBuilder.header(k, v) }
        val body = client().newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Plex HTTP ${resp.code} for $url")
            resp.body?.string().orEmpty()
        }
        val root = json.parseToJsonElement(body).jsonObject
        return root["MediaContainer"]?.jsonObject ?: root
    }

    private fun encode(v: String): String = URLEncoder.encode(v, "UTF-8")
}
