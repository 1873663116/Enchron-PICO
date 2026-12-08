package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaServerLiveIntegrationTests {
    @Test
    fun sameMovieAcrossServices() = runBlocking {
        val sharedBytes = ByteArray(32) { (it * 3 + 7).toByte() }
        val posterBytes = EmbyFixture.minimalJpegBytes(width = 4, height = 4)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when {
                    path == "/emby/System/Info/Public" || path == "/System/Info/Public" -> MockResponse().setBody(
                        """{"Id":"srv-mb","ServerName":"MediaServer","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
                    )
                    path == "/emby/Users/AuthenticateByName" || path == "/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"u1"},"AccessToken":"tok-mb","ServerId":"srv-mb"}"""
                    )
                    path == "/emby/Users/u1/Views" || path == "/Users/u1/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"movies-view","Name":"Movies","CollectionType":"movies"}],"TotalRecordCount":1}"""
                    )
                    path == "/emby/Users/u1/Items/br-1982" || path == "/Users/u1/Items/br-1982" -> MockResponse().setBody(
                        """{"Id":"br-1982","Name":"Blade Runner","Type":"Movie","ProductionYear":1982,"ImageTags":{"Primary":"tag-br"}}"""
                    )
                    path == "/emby/Items/br-1982/PlaybackInfo" || path == "/Items/br-1982/PlaybackInfo" -> MockResponse().setBody(
                        """{"PlaySessionId":"ps-br","MediaSources":[{"Id":"ms-br","Container":"mkv","Size":32,"SupportsDirectPlay":true,"MediaStreams":[{"Index":0,"Type":"Video","Codec":"hevc","IsDefault":true}]}]}"""
                    )
                    path == "/emby/Videos/br-1982/stream" || path == "/Videos/br-1982/stream" -> MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes 0-31/32")
                        .setBody(Buffer().write(sharedBytes))
                    path == "/emby/Items/br-1982/Images/Primary" || path == "/Items/br-1982/Images/Primary" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(posterBytes))
                    path == "/emby/Users/u1/Items" || path == "/Users/u1/Items" -> MockResponse().setBody(
                        """{"Items":[{"Id":"br-1982","Name":"Blade Runner","Type":"Movie","ProductionYear":1982}],"TotalRecordCount":1}"""
                    )
                    path == "/" -> MockResponse().setBody(
                        """{"MediaContainer":{"machineIdentifier":"plex-srv","friendlyName":"Plex"}}"""
                    )
                    path == "/library/sections" -> MockResponse().setBody(
                        """{"MediaContainer":{"Directory":[{"key":"1","title":"Movies","type":"movie"}]}}"""
                    )
                    path == "/library/metadata/br-1982" -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"br-1982","type":"movie","title":"Blade Runner","year":1982,"thumb":"/library/metadata/br-1982/thumb","Media":[{"id":1,"container":"mkv","Part":[{"key":"/library/parts/br/file.mkv","size":32,"Stream":[{"id":10,"index":0,"streamType":1,"codec":"hevc"}]}]}]}]}}"""
                    )
                    path == "/library/parts/br/file.mkv" -> MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes 0-31/32")
                        .setBody(Buffer().write(sharedBytes))
                    path == "/library/metadata/br-1982/thumb" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(posterBytes))
                    path == "/search" -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"br-1982","type":"movie","title":"Blade Runner","year":1982}]}}"""
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            val http = OkHttpClient()
            val identity = MediaServerClientIdentity(
                name = "Enchron Integration",
                version = "1",
                deviceName = "Simulator",
                deviceId = "enchron-service-tests"
            )
            val adapters: List<Triple<MediaServerKind, MediaServerClientProtocol, MediaServerLogin>> = listOf(
                Triple(
                    MediaServerKind.EMBY,
                    MediaBrowserClient(dialect = MediaBrowserDialect.EMBY, clientIdentity = identity, httpClient = http),
                    MediaServerLogin.Password(base, "demo", "pass")
                ),
                Triple(
                    MediaServerKind.JELLYFIN,
                    MediaBrowserClient(dialect = MediaBrowserDialect.JELLYFIN, clientIdentity = identity, httpClient = http),
                    MediaServerLogin.Password(base, "demo", "pass")
                ),
                Triple(
                    MediaServerKind.PLEX,
                    PlexClient(clientIdentity = identity, httpClient = http),
                    MediaServerLogin.PlexToken(base, "plex-tok", "u-plex")
                )
            )
            val prefixes = mutableListOf<ByteArray>()
            for ((kind, client, login) in adapters) {
                val authed = client.authenticate(login)
                assertEquals(kind, authed.kind)
                val libraries = client.views(authed)
                assertTrue(libraries.any { it.collectionType == "movies" })
                val item = client.item("br-1982", authed)
                assertTrue(item.isPlayable)
                assertEquals(1982, item.metadata.productionYear)
                val source = client.playbackInfo(item, authed).mediaSources.first()
                assertTrue(source.mediaStreams.any { it.kind == MediaServerMediaStreamKind.VIDEO && it.codec == "hevc" })
                val rangeReq = Request.Builder().url(source.directPlayUrl).header("Range", "bytes=0-31").get().build()
                http.newCall(rangeReq).execute().use { resp ->
                    assertEquals(206, resp.code)
                    val bytes = resp.body!!.bytes()
                    assertEquals(32, bytes.size)
                    prefixes.add(bytes)
                }
                val tag = item.metadata.imageTags.primary
                assertNotNull(tag)
                val imgUrl = client.imageUrl(item.metadata.id, MediaServerImageType.PRIMARY, tag, null, authed)
                http.newCall(Request.Builder().url(imgUrl).get().build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                }
                val results = client.search("Blade Runner", authed, MediaServerItemQuery(includeItemTypes = listOf(MediaServerItemKind.MOVIE)))
                assertTrue(results.items.any { it.metadata.id == item.metadata.id })
            }
            assertEquals(3, prefixes.size)
            assertArrayEquals(prefixes[0], prefixes[1])
            assertArrayEquals(prefixes[1], prefixes[2])
        } finally {
            server.shutdown()
        }
    }
}
