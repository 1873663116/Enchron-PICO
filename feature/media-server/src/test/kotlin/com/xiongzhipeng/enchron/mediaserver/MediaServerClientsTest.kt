package com.xiongzhipeng.enchron.mediaserver

import com.xiongzhipeng.enchron.playback.PlaybackProgressEventName
import com.xiongzhipeng.enchron.playback.ViewingStateAuthority
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MediaServerClientsTest {
    @Test
    fun embyAndJellyfinClientEnforcesMediaBrowserAuthDirectPlayFilterAndExtensionlessStream() {
        val observedAuthHeaders = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                observedAuthHeaders.add(request.getHeader("Authorization").orEmpty())
                return when {
                    request.path?.contains("/Users/AuthenticateByName") == true -> MockResponse().setBody(
                        """{"AccessToken":"tok-jf-1","User":{"Id":"u1"},"ServerId":"srv-jf"}"""
                    )
                    request.path?.contains("/Users/u1/Items?") == true -> MockResponse().setBody(
                        """
                        {
                          "Items": [
                            {
                              "Id": "item-42",
                              "Name": "Eighty Six",
                              "Type": "Episode",
                              "RunTimeTicks": 14400000000,
                              "MediaSources": [
                                {
                                  "Id": "ms-direct",
                                  "Name": "4K HEVC",
                                  "Container": "mkv",
                                  "Size": 500000000,
                                  "SupportsDirectPlay": true,
                                  "MediaStreams": [
                                    {"Type":"Subtitle","Index":5,"IsExternal":true,"Codec":"ass","Language":"chi","DisplayTitle":"Chinese ASS"}
                                  ]
                                },
                                {
                                  "Id": "ms-transcode-only",
                                  "Name": "Transcode",
                                  "Container": "mkv",
                                  "SupportsDirectPlay": false
                                }
                              ]
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val cfg = MediaServerConfig("jf-1", MediaServerKind.JELLYFIN, "Jellyfin", server.url("").toString(), "u1")
            val authClient = MediaBrowserClient(cfg, null, customClient = OkHttpClient())
            val session = authClient.authenticateByName("demo", "pass")
            assertEquals("tok-jf-1", session.accessToken)
            assertTrue(observedAuthHeaders.first().startsWith("MediaBrowser Client=\"Enchron\""))

            val authed = MediaBrowserClient(cfg, session.accessToken, customClient = OkHttpClient())
            val items = authed.listItems(parentId = "lib1")
            assertEquals(1, items.size)
            val versions = items.first().versions
            assertEquals(1, versions.size)
            assertEquals("ms-direct", versions.first().id)
            assertTrue(versions.first().streamUrl.contains("/Videos/item-42/stream?Static=true"))
            assertFalse(versions.first().streamUrl.contains(".mkv"))
            assertEquals(1, versions.first().externalSubtitles.size)
            assertEquals(5, versions.first().externalSubtitles.first().deliveryIndex)
            assertTrue(observedAuthHeaders.last().contains("Token=\"tok-jf-1\""))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun plexClientToleratesPin404SeparatesOnDeckAndSendsMandatoryDurationMsOnTimeline() {
        var pinPolls = 0
        var timelineRequestPath = ""
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/api/v2/pins?strong=true") -> MockResponse().setBody(
                        """{"id":9001,"code":"ABCD","expiresIn":900}"""
                    )
                    path.startsWith("/api/v2/pins/9001") -> {
                        pinPolls++
                        if (pinPolls == 1) MockResponse().setResponseCode(404)
                        else MockResponse().setBody("""{"id":9001,"code":"ABCD","authToken":"plex-tok-9"}""")
                    }
                    path.startsWith("/hubs/home/continueWatching") -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"101","title":"Continue Movie","type":"movie","duration":600000,"viewOffset":120000,"primaryExtraKey":"/library/metadata/999"}]}}"""
                    )
                    path.startsWith("/library/onDeck") -> MockResponse().setBody(
                        """{"MediaContainer":{"Metadata":[{"ratingKey":"202","title":"OnDeck Episode","type":"episode","duration":1200000}]}}"""
                    )
                    path.startsWith("/:/timeline") -> {
                        timelineRequestPath = path
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val base = server.url("").toString()
            val cfg = MediaServerConfig("plex-1", MediaServerKind.PLEX, "Plex", base)
            val client = PlexClient(cfg, token = "plex-tok-9", plexTvBaseUrl = base, customClient = OkHttpClient())

            val pin = client.requestPin(nowMs = 1_000L)
            assertEquals(9001L, pin.id)
            assertNull(client.pollPin(pin, nowMs = 2_000L))
            val resolved = client.pollPin(pin, nowMs = 3_000L)
            assertNotNull(resolved)
            assertEquals("plex-tok-9", resolved?.authToken)

            val cw = client.listContinueWatching()
            val od = client.listOnDeck()
            assertEquals("101", cw.first().id)
            assertEquals("/library/metadata/999", cw.first().primaryExtraKey)
            assertEquals("202", od.first().id)

            assertTrue(client.reportTimeline("101", "playing", positionMs = 45_000L, durationMs = 600_000L))
            assertTrue(timelineRequestPath.contains("duration=600000"))
            assertTrue(timelineRequestPath.contains("time=45000"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun goldenVectorsMatchUpstreamContracts() {
        val candidates = listOf(
            File("config/upstream/vectors/emby.json"),
            File("../../config/upstream/vectors/emby.json")
        )
        val vectorFile = candidates.firstOrNull { it.isFile }
        assertNotNull("Expected config/upstream/vectors/emby.json", vectorFile)
        val root = Json.parseToJsonElement(vectorFile!!.readText(Charsets.UTF_8)).jsonObject
        assertEquals("enchron-pico.golden-vectors@1", root["schema"]?.jsonPrimitive?.contentOrNull)

        for (entry in root["urlConstruction"]!!.jsonArray) {
            val obj = entry.jsonObject
            val dialect = obj["dialect"]!!.jsonPrimitive.content
            val base = obj["baseAddress"]!!.jsonPrimitive.content
            val token = obj["accessToken"]!!.jsonPrimitive.content
            val expectedPath = obj["expectedPath"]!!.jsonPrimitive.content
            val expectedQuery = obj["expectedQuery"]!!.jsonObject
            val actualUrl = when (dialect) {
                "PLEX" -> {
                    val plex = PlexClient(clientIdentity = EmbyFixture.testIdentity)
                    val srv = MediaServerAuthenticatedServer(MediaServerKind.PLEX, "s", "Plex", base, token, "u")
                    plex.buildPlexUrl(obj["partKey"]!!.jsonPrimitive.content, srv)
                }
                else -> {
                    val mbDialect = MediaBrowserDialect.valueOf(dialect)
                    val mb = MediaBrowserClient(dialect = mbDialect, clientIdentity = EmbyFixture.testIdentity)
                    val srv = MediaServerAuthenticatedServer(mb.kind, "s", "Srv", base, token, "u")
                    val itemId = obj["itemId"]!!.jsonPrimitive.content
                    when {
                        obj["mediaSourceId"] != null -> mb.buildUrl(
                            base,
                            "/Videos/$itemId/stream",
                            listOf("Static" to "true", "MediaSourceId" to obj["mediaSourceId"]!!.jsonPrimitive.content, "api_key" to token)
                        )
                        obj["backdropIndex"] != null -> mb.backdropImageUrl(
                            itemId = itemId,
                            index = obj["backdropIndex"]!!.jsonPrimitive.int,
                            tag = obj["tag"]?.jsonPrimitive?.contentOrNull,
                            size = obj["maxWidth"]?.jsonPrimitive?.intOrNull?.let { MediaServerImageSize.width(it) },
                            server = srv
                        )
                        else -> mb.imageUrl(
                            itemId = itemId,
                            type = MediaServerImageType.valueOf(obj["imageType"]!!.jsonPrimitive.content),
                            tag = obj["tag"]?.jsonPrimitive?.contentOrNull,
                            size = MediaServerImageSize.fitting(
                                obj["maxWidth"]!!.jsonPrimitive.int,
                                obj["maxHeight"]!!.jsonPrimitive.int
                            ),
                            server = srv
                        )
                    }
                }
            }
            val parsed = actualUrl.toHttpUrl()
            assertEquals(expectedPath, parsed.encodedPath)
            for ((k, v) in expectedQuery) {
                assertEquals(v.jsonPrimitive.content, parsed.queryParameter(k))
            }
            obj["forbiddenSuffix"]?.jsonPrimitive?.contentOrNull?.let { forbidden ->
                assertFalse(parsed.encodedPath.endsWith(forbidden))
            }
        }

        for (entry in root["subtitleIndexOffsets"]!!.jsonArray) {
            val obj = entry.jsonObject
            val dialect = MediaBrowserDialect.valueOf(obj["dialect"]!!.jsonPrimitive.content)
            val client = MediaBrowserClient(dialect = dialect, clientIdentity = EmbyFixture.testIdentity)
            val itemId = obj["itemId"]!!.jsonPrimitive.content
            val msId = obj["mediaSourceId"]!!.jsonPrimitive.content
            val rawStreams = JsonArray(
                obj["streams"]!!.jsonArray.map { el ->
                    val s = el.jsonObject
                    buildJsonObject {
                        put("Index", s["index"]!!.jsonPrimitive.int)
                        put("Type", s["type"]!!.jsonPrimitive.content)
                        put("Codec", s["codec"]!!.jsonPrimitive.content)
                        put("IsExternal", s["isExternal"]!!.jsonPrimitive.boolean)
                    }
                }
            )
            val mapped = client.mapStreams(rawStreams, subtitlePath = "/Videos/$itemId/$msId")
            val expectedIndexes = obj["expectedIndexes"]!!.jsonArray.map { it.jsonPrimitive.int }
            val expectedPlayback = obj["expectedPlaybackIndexes"]!!.jsonArray.map { it.jsonPrimitive.intOrNull }
            assertEquals(expectedIndexes, mapped.map { it.index })
            assertEquals(expectedPlayback, mapped.map { it.resolvedPlaybackIndex })
            val firstExt = mapped.first { it.isExternal }
            val srv = MediaServerAuthenticatedServer(client.kind, "s", "Srv", "http://example.test", "tok", "u")
            val subUrl = client.externalSubtitleUrl(firstExt, srv).toHttpUrl()
            assertEquals(obj["expectedFirstExternalSubtitlePath"]!!.jsonPrimitive.content, subUrl.encodedPath)
        }

        for (entry in root["naturalSorting"]!!.jsonArray) {
            val obj = entry.jsonObject
            val items = obj["items"]!!.jsonArray.map { el ->
                val it = el.jsonObject
                Triple(
                    it["id"]!!.jsonPrimitive.content,
                    it["name"]!!.jsonPrimitive.content,
                    it["number"]?.jsonPrimitive?.intOrNull
                )
            }
            val ordered = MediaServerCatalogOrder.order(items, { it.third }, { it.second })
            val expectedIds = obj["expectedIds"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(expectedIds, ordered.map { it.first })
        }

        val failureMapping = root["failureMapping"]!!.jsonObject
        for (entry in failureMapping["httpReadFailures"]!!.jsonArray) {
            val obj = entry.jsonObject
            val status = obj["status"]!!.jsonPrimitive.int
            val expected = MediaSourceReadFailure.valueOf(obj["expected"]!!.jsonPrimitive.content)
            assertEquals(expected, MediaSourceReadFailure.fromHttpStatus(status))
        }
        for (entry in failureMapping["remoteConnectionFailures"]!!.jsonArray) {
            val obj = entry.jsonObject
            val code = RemoteConnectionFailure.valueOf(obj["code"]!!.jsonPrimitive.content)
            assertEquals(obj["expectedMessage"]!!.jsonPrimitive.content, code.userMessage)
        }
    }

    @Test
    fun mediaServerControllerReportsSerializedStartProgressStopWithPlaySessionId() = runBlocking {
        val server = MockWebServer()
        val recordedPaths = mutableListOf<String>()
        val recordedBodies = mutableListOf<String>()
        val stopLatch = java.util.concurrent.CountDownLatch(1)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val body = request.body.readUtf8()
                synchronized(recordedPaths) {
                    recordedPaths.add(path)
                    recordedBodies.add(body)
                }
                return when {
                    path.contains("/Users/u1/Items/item-1") -> MockResponse().setBody(
                        """{"Id":"item-1","Name":"Episode 1","Type":"Episode","SeriesId":"series-9","SeriesName":"Show","RunTimeTicks":18000000000,"UserData":{"PlaybackPositionTicks":600000000,"Played":false}}"""
                    )
                    path.contains("/Items/item-1/PlaybackInfo") -> MockResponse().setBody(
                        """{"PlaySessionId":"sess-real-42","MediaSources":[{"Id":"ms-7","Name":"1080p","Container":"mkv","Size":1048576,"Bitrate":5000000,"SupportsDirectPlay":true,"DefaultAudioStreamIndex":1,"DefaultSubtitleStreamIndex":2,"MediaStreams":[]}]}"""
                    )
                    path.contains("/Sessions/Playing/Stopped") -> {
                        stopLatch.countDown()
                        MockResponse().setResponseCode(204)
                    }
                    path.contains("/Sessions/Playing") -> MockResponse().setResponseCode(204)
                    else -> MockResponse().setBody("""{"Items":[]}""")
                }
            }
        }
        server.start()
        try {
            val credStore = com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore()
            val controller = MediaServerController(credentialStore = credStore)
            val baseUrl = server.url("/").toString().trimEnd('/')
            val cfg = MediaServerConfig(
                id = "emby-test",
                kind = MediaServerKind.EMBY,
                displayName = "Test Emby",
                baseUrl = baseUrl,
                userId = "u1"
            )
            credStore.put(
                com.xiongzhipeng.enchron.mediasource.StoredCredential(
                    sourceId = cfg.id,
                    username = "tester",
                    accessToken = "tok-1",
                    userId = "u1"
                )
            )
            val stateField = MediaServerController::class.java.getDeclaredField("_state")
            stateField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val stateFlow = stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<MediaServerUiState>
            stateFlow.value = MediaServerUiState(servers = listOf(cfg), selectedServerId = cfg.id)

            val item = MediaServerItem(
                id = "item-1",
                serverId = cfg.id,
                serverKind = MediaServerKind.EMBY,
                title = "Episode 1",
                kind = MediaServerItemKind.EPISODE,
                seriesId = "series-9"
            )
            val queueItem = controller.preparePlaybackQueueItem(item)
            assertNotNull(queueItem)
            assertEquals(ViewingStateAuthority.MEDIA_SERVER, queueItem?.viewingStateAuthority)
            assertEquals(60_000_000L, queueItem?.resumePositionUs)
            assertEquals(1, queueItem?.serverDefaultAudioIndex)
            assertEquals(2, queueItem?.serverDefaultSubtitleIndex)
            val reporter = queueItem?.progressReporter
            assertNotNull(reporter)

            reporter!!.onStarted(60_000_000L, 1_800_000_000L, false, 1, 2)
            reporter.onProgress(70_000_000L, 1_800_000_000L, false, 1, 2, PlaybackProgressEventName.TIME_UPDATE)
            reporter.onProgress(70_000_000L, 1_800_000_000L, true, 1, 2, PlaybackProgressEventName.PAUSE)
            reporter.onStopped(70_000_000L, 1_800_000_000L)

            assertTrue(stopLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val sessionPaths = synchronized(recordedPaths) {
                recordedPaths.zip(recordedBodies).filter { it.first.contains("/Sessions/Playing") }
            }
            assertEquals(4, sessionPaths.size)
            assertTrue(sessionPaths[0].first.endsWith("/Sessions/Playing"))
            assertTrue(sessionPaths[0].second.contains("\"PlaySessionId\":\"sess-real-42\""))
            assertTrue(sessionPaths[1].first.endsWith("/Sessions/Playing/Progress"))
            assertTrue(sessionPaths[1].second.contains("\"EventName\":\"TimeUpdate\""))
            assertTrue(sessionPaths[2].first.endsWith("/Sessions/Playing/Progress"))
            assertTrue(sessionPaths[2].second.contains("\"EventName\":\"Pause\""))
            assertTrue(sessionPaths[3].first.endsWith("/Sessions/Playing/Stopped"))
            assertTrue(sessionPaths[3].second.contains("\"PositionTicks\":700000000"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun preparePlaybackQueueBuildsOrderedEpisodeQueueWithoutExtraSiblingHttpRequests() = runBlocking {
        val server = MockWebServer()
        val requestedPaths = mutableListOf<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                synchronized(requestedPaths) { requestedPaths.add(path) }
                return when {
                    path.contains("/Users/u1/Items/ep-2") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "Id":"ep-2",
                          "Name":"Episode 2",
                          "Type":"Episode",
                          "SeriesId":"series-9",
                          "SeriesName":"Show",
                          "RunTimeTicks":18000000000,
                          "UserData":{"PlaybackPositionTicks":120000000},
                          "MediaSources":[
                            {
                              "Id":"src-ep-2",
                              "Name":"1080p",
                              "Container":"mkv",
                              "Size":2000000,
                              "Bitrate":8000000,
                              "SupportsDirectPlay":true
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    path.contains("/Items/ep-2/PlaybackInfo") -> MockResponse().setResponseCode(200).setBody(
                        """
                        {
                          "PlaySessionId":"sess-ep-2",
                          "MediaSources":[
                            {
                              "Id":"src-ep-2",
                              "Name":"1080p",
                              "Container":"mkv",
                              "Size":2000000,
                              "Bitrate":8000000,
                              "SupportsDirectPlay":true
                            }
                          ]
                        }
                        """.trimIndent()
                    )
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val baseUrl = server.url("").toString().trimEnd('/')
            val credStore = com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore()
            val controller = MediaServerController(credentialStore = credStore)
            val cfg = MediaServerConfig(
                id = "emby-queue",
                kind = MediaServerKind.EMBY,
                displayName = "Test Emby",
                baseUrl = baseUrl,
                userId = "u1"
            )
            credStore.put(
                com.xiongzhipeng.enchron.mediasource.StoredCredential(
                    sourceId = cfg.id,
                    username = "tester",
                    accessToken = "tok-q",
                    userId = "u1"
                )
            )
            val stateField = MediaServerController::class.java.getDeclaredField("_state")
            stateField.isAccessible = true
            @Suppress("UNCHECKED_CAST")
            val stateFlow = stateField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<MediaServerUiState>
            stateFlow.value = MediaServerUiState(servers = listOf(cfg), selectedServerId = cfg.id)

            val ep1 = MediaServerItem(
                id = "ep-1",
                serverId = cfg.id,
                serverKind = MediaServerKind.EMBY,
                title = "Episode 1",
                kind = MediaServerItemKind.EPISODE,
                seriesId = "series-9"
            )
            val ep2 = MediaServerItem(
                id = "ep-2",
                serverId = cfg.id,
                serverKind = MediaServerKind.EMBY,
                title = "Episode 2",
                kind = MediaServerItemKind.EPISODE,
                seriesId = "series-9"
            )
            val ep3 = MediaServerItem(
                id = "ep-3",
                serverId = cfg.id,
                serverKind = MediaServerKind.EMBY,
                title = "Episode 3",
                kind = MediaServerItemKind.EPISODE,
                seriesId = "series-9"
            )

            val launchQueue = controller.preparePlaybackQueue(
                targetItem = ep2,
                siblingItems = listOf(ep1, ep2, ep3)
            )
            assertNotNull(launchQueue)
            assertEquals(3, launchQueue!!.items.size)
            assertEquals(1, launchQueue.startIndex)
            assertEquals(listOf("Episode 1", "Episode 2", "Episode 3"), launchQueue.items.map { it.title })
            assertEquals("emby-queue:ep-2:src-ep-2", launchQueue.targetItem?.id)
            assertEquals(12_000_000L, launchQueue.targetItem?.resumePositionUs)
            assertTrue(launchQueue.items.all { it.byteSourceFactory != null })

            val pathsSnapshot = synchronized(requestedPaths) { requestedPaths.toList() }
            assertTrue(pathsSnapshot.none { it.contains("ep-1") || it.contains("ep-3") })

            val singleQueue = controller.preparePlaybackQueue(targetItem = ep2, siblingItems = emptyList())
            assertNotNull(singleQueue)
            assertEquals(1, singleQueue!!.items.size)
            assertEquals(0, singleQueue.startIndex)
        } finally {
            server.shutdown()
        }
    }
}
