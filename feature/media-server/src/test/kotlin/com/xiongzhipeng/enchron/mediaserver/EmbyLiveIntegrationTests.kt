package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class EmbyLiveIntegrationTests {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun expectedResumableItemIsVisible() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.requestUrl?.encodedPath) {
                    "/emby/System/Info/Public" -> MockResponse().setBody(
                        """{"Id":"srv-live","ServerName":"Mac-mini","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
                    )
                    "/emby/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"u-live"},"AccessToken":"tok-live","ServerId":"srv-live"}"""
                    )
                    "/emby/Users/u-live/Items" -> {
                        if (request.requestUrl?.queryParameter("Filters") == "IsResumable") {
                            MockResponse().setBody(
                                """{"Items":[{"Id":"resume-item-42","Name":"Resumable Item","Type":"Episode","SeriesId":"s1","UserData":{"PlaybackPositionTicks":450000000,"Played":false}}],"TotalRecordCount":1}"""
                            )
                        } else {
                            MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = MediaBrowserClient(
                dialect = MediaBrowserDialect.EMBY,
                clientIdentity = EmbyFixture.testIdentity,
                httpClient = OkHttpClient()
            )
            val authed = client.authenticate(
                MediaServerLogin.Password(server.url("").toString().trimEnd('/'), "TestUser", "secret")
            )
            val item = client.resumeItems(authed).items.firstOrNull { it.metadata.id == "resume-item-42" }
            assertNotNull(item)
            assertTrue((item!!.metadata.userData?.playbackPositionTicks ?: 0L) > 0L)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun trackSelectionsRoundTripThroughServer() = runBlocking {
        val selectedAudio = AtomicInteger(1)
        val selectedSubtitle = AtomicInteger(2)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/emby/System/Info/Public" -> MockResponse().setBody(
                        """{"Id":"srv-live","ServerName":"Mac-mini","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
                    )
                    "/emby/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"u-live"},"AccessToken":"tok-live","ServerId":"srv-live"}"""
                    )
                    "/emby/Users/u-live/Items/ep-track" -> MockResponse().setBody(
                        """{"Id":"ep-track","Name":"Enchron Regression Episode","Type":"Episode","SeriesId":"s1","UserData":{"PlaybackPositionTicks":0,"Played":false}}"""
                    )
                    "/emby/Items/ep-track/PlaybackInfo" -> MockResponse().setBody(
                        """
                        {"PlaySessionId":"ps-1","MediaSources":[{"Id":"ms-1","Container":"mkv","SupportsDirectPlay":true,
                          "DefaultAudioStreamIndex":${selectedAudio.get()},"DefaultSubtitleStreamIndex":${selectedSubtitle.get()},
                          "MediaStreams":[
                            {"Index":0,"Type":"Video","Codec":"hevc","IsDefault":true},
                            {"Index":1,"Type":"Audio","Codec":"aac","Language":"eng","IsDefault":true},
                            {"Index":2,"Type":"Audio","Codec":"dts","Language":"jpn","IsDefault":false},
                            {"Index":3,"Type":"Subtitle","Codec":"srt","Language":"eng","IsExternal":false}
                          ]}]}
                        """.trimIndent()
                    )
                    "/emby/Sessions/Playing",
                    "/emby/Sessions/Playing/Progress",
                    "/emby/Sessions/Playing/Stopped" -> {
                        val body = request.body.readUtf8()
                        val obj = json.parseToJsonElement(body).jsonObject
                        obj["AudioStreamIndex"]?.jsonPrimitive?.intOrNull?.let { selectedAudio.set(it) }
                        obj["SubtitleStreamIndex"]?.jsonPrimitive?.intOrNull?.let { selectedSubtitle.set(it) }
                        MockResponse().setResponseCode(204)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val client = MediaBrowserClient(
                dialect = MediaBrowserDialect.EMBY,
                clientIdentity = EmbyFixture.testIdentity,
                httpClient = OkHttpClient()
            )
            val authed = client.authenticate(
                MediaServerLogin.Password(server.url("").toString().trimEnd('/'), "TestUser", "secret")
            )
            val item = client.item("ep-track", authed)
            assertEquals("Enchron Regression Episode", item.metadata.name)
            val source = client.playbackInfo(item, authed).mediaSources.first()
            val audio = source.mediaStreams.first { it.kind == MediaServerMediaStreamKind.AUDIO && it.index != source.defaultStreamIndexes.audio }
            val subtitle = source.mediaStreams.first { it.kind == MediaServerMediaStreamKind.SUBTITLE && !it.isExternal }
            val bridge = MediaServerPlaybackBridge(client = client, server = authed)
            val selection = MediaServerPlaybackSelection(item, source.id, MediaServerPlaybackStartAction.FROM_BEGINNING)

            suspend fun select(audioId: Int?, subtitleId: Int?): MediaServerPlaybackLaunchRequest {
                val reporter = bridge.request(selection).sessionReporter
                val report = MediaServerSessionReportInput(
                    positionSeconds = 0.0,
                    isPaused = true,
                    selectedAudioTrackId = audioId?.toString(),
                    selectedSubtitleTrackId = subtitleId?.takeIf { it >= 0 }?.let { "ffmpeg.subtitle.$it" }
                )
                reporter.playbackStarted(report)
                reporter.playbackProgressed(report, MediaServerPlaybackProgressReason.AUDIO_TRACK_CHANGE)
                reporter.playbackProgressed(report, MediaServerPlaybackProgressReason.SUBTITLE_TRACK_CHANGE)
                reporter.playbackStopped(report)
                reporter.waitForPendingReports()
                return bridge.request(selection)
            }

            val reopened = select(audio.index, subtitle.index)
            assertEquals(
                MediaServerTrackSelectionPreference(
                    audioTrackId = audio.index.toString(),
                    subtitleTrack = MediaServerSubtitleTrackPreference.EmbeddedTrack("ffmpeg.subtitle.${subtitle.index}")
                ),
                reopened.initialTrackSelection
            )
            val disabled = select(audio.index, null)
            assertEquals(audio.index.toString(), disabled.initialTrackSelection.audioTrackId)
            assertEquals(MediaServerSubtitleTrackPreference.Off, disabled.initialTrackSelection.subtitleTrack)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun publicSystemInfo() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setBody(
                """{"Id":"0123456789abcdef","ServerName":"Mac-mini","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
            )
        )
        server.start()
        try {
            val client = MediaBrowserClient(
                dialect = MediaBrowserDialect.EMBY,
                clientIdentity = EmbyFixture.testIdentity,
                httpClient = OkHttpClient()
            )
            val info = client.publicSystemInfo(server.url("").toString().trimEnd('/'))
            assertEquals("4.9.5.0", info.version)
            assertFalse(info.id.isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun authenticatedEndpoints() = runBlocking {
        val mediaPayload = ByteArray(64) { (it + 1).toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl?.encodedPath.orEmpty()
                return when (path) {
                    "/emby/System/Info/Public" -> MockResponse().setBody(
                        """{"Id":"srv-live","ServerName":"Mac-mini","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
                    )
                    "/emby/Users/AuthenticateByName" -> MockResponse().setBody(
                        """{"User":{"Id":"u-live"},"AccessToken":"tok-live","ServerId":"srv-live"}"""
                    )
                    "/emby/Users/u-live/Views" -> MockResponse().setBody(
                        """{"Items":[{"Id":"view-movies","Name":"Movies","CollectionType":"movies"}],"TotalRecordCount":1}"""
                    )
                    "/emby/Users/u-live/Items" -> MockResponse().setBody(
                        """{"Items":[{"Id":"mov-1","Name":"Demo Movie","Type":"Movie"}],"TotalRecordCount":1}"""
                    )
                    "/emby/Shows/NextUp" -> MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
                    "/emby/Items/mov-1/PlaybackInfo" -> MockResponse().setBody(
                        """{"PlaySessionId":"ps-1","MediaSources":[{"Id":"ms-1","Container":"mkv","Size":64,"SupportsDirectPlay":true,"MediaStreams":[]}]}"""
                    )
                    "/emby/Videos/mov-1/stream" -> MockResponse()
                        .setResponseCode(206)
                        .addHeader("Content-Range", "bytes 0-0/64")
                        .setBody(okio.Buffer().write(mediaPayload, 0, 1))
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val http = OkHttpClient()
            val client = MediaBrowserClient(
                dialect = MediaBrowserDialect.EMBY,
                clientIdentity = EmbyFixture.testIdentity,
                httpClient = http
            )
            val authed = client.authenticate(
                MediaServerLogin.Password(server.url("").toString().trimEnd('/'), "TestUser", "secret")
            )
            val views = client.views(authed)
            val libraryItems = views.flatMap { client.items(it.id, authed, MediaServerItemQuery(limit = 50)).items }
            client.resumeItems(authed, MediaServerItemQuery(limit = 20))
            client.nextUp(authed, limit = 20)
            client.search(libraryItems.first().metadata.name, authed, MediaServerItemQuery(limit = 20))
            val playable = client.playbackInfo(libraryItems.first(), authed)
            val source = playable.mediaSources.first()
            val rangeReq = Request.Builder().url(source.directPlayUrl).header("Range", "bytes=0-0").get().build()
            http.newCall(rangeReq).execute().use { resp ->
                assertEquals(206, resp.code)
                assertEquals(1, resp.body?.bytes()?.size)
            }
        } finally {
            server.shutdown()
        }
    }
}
