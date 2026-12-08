package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

class EmbyClientTests {
    private val json = Json { ignoreUnknownKeys = true }

    private fun withServer(
        handler: (RecordedRequest) -> MockResponse,
        block: suspend kotlinx.coroutines.CoroutineScope.(MockWebServer, MediaServerAuthenticatedServer) -> Unit
    ) = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            val authed = MediaServerAuthenticatedServer(
                id = "server-1",
                name = "Server",
                baseAddress = base,
                accessToken = "token",
                userId = "user-1"
            )
            block(server, authed)
        } finally {
            server.shutdown()
        }
    }

    private fun makeClient(
        dialect: MediaBrowserDialect = MediaBrowserDialect.EMBY,
        failureDiagnoser: RemoteConnectionFailureDiagnoser = RemoteConnectionFailureDiagnoser.DEFAULT
    ): MediaBrowserClient = MediaBrowserClient(
        dialect = dialect,
        clientIdentity = EmbyFixture.testIdentity,
        httpClient = OkHttpClient(),
        failureDiagnoser = failureDiagnoser
    )

    @Test
    fun resumableSpecialsRemainVisible() {
        withServer({ request ->
            val url = request.requestUrl!!
            val resumable = url.encodedPath == "/emby/Users/user-1/Items" && url.queryParameter("Filters") == "IsResumable"
            val body = if (resumable) {
                """{"Items":[{"Id":"special","Name":"Special","Type":"Episode","SeriesId":"series","SeasonId":"specials","ParentIndexNumber":0,"UserData":{"PlaybackPositionTicks":12685000725,"Played":false}}],"TotalRecordCount":1}"""
            } else {
                """{"Items":[],"TotalRecordCount":0}"""
            }
            MockResponse().setBody(body)
        }) { _, server ->
            val page = makeClient().resumeItems(server)
            assertEquals(listOf("special"), page.items.map { it.metadata.id })
            assertEquals(12_685_000_725L, page.items.first().metadata.userData?.playbackPositionTicks)
        }
    }

    @Test
    fun zeroByteCountsAreUnknown() {
        withServer({ request ->
            when (request.requestUrl?.encodedPath) {
                "/emby/Users/user-1/Items/movie-1" ->
                    MockResponse().setBody("""{"Id":"movie-1","Name":"Feature","Type":"Movie","Size":0}""")
                "/emby/Items/movie-1/PlaybackInfo" ->
                    MockResponse().setBody("""{"PlaySessionId":"session","MediaSources":[{"Id":"source","Container":"mkv","Size":0,"SupportsDirectPlay":true,"MediaStreams":[]}]}""")
                else -> MockResponse().setResponseCode(404)
            }
        }) { _, server ->
            val client = makeClient()
            val item = client.item("movie-1", server)
            val playback = client.playbackInfo(item, server)
            assertNull(item.metadata.sizeInBytes)
            assertNull(playback.mediaSources.first().sizeInBytes)
        }
    }

    @Test
    fun authentication() {
        val recorded = Collections.synchronizedList(mutableListOf<Pair<RecordedRequest, String>>())
        withServer({ request ->
            val bodyText = request.body.readUtf8()
            recorded.add(request to bodyText)
            when (request.requestUrl?.encodedPath) {
                "/emby/System/Info/Public" -> MockResponse().setBody(
                    """{"Id":"server-live","ServerName":"Live","Version":"4.9.5.0","LocalAddresses":[],"RemoteAddresses":[]}"""
                )
                "/emby/Users/AuthenticateByName" -> MockResponse().setBody(
                    """{"User":{"Id":"user-live"},"AccessToken":"access-token","ServerId":"server-live"}"""
                )
                else -> MockResponse().setResponseCode(404)
            }
        }) { _, server ->
            val authenticated = makeClient().authenticate(
                MediaServerLogin.Password(server.baseAddress, "TestUser", "secret")
            )
            assertEquals("server-live", authenticated.id)
            assertEquals("Live", authenticated.name)
            assertEquals("access-token", authenticated.accessToken)
            assertEquals("user-live", authenticated.userId)
            val (lastReq, lastBody) = recorded.last()
            assertEquals("POST", lastReq.method)
            val parsed = json.parseToJsonElement(lastBody).jsonObject
            assertEquals("TestUser", parsed["Username"]?.jsonPrimitive?.contentOrNull)
            assertEquals("secret", parsed["Pw"]?.jsonPrimitive?.contentOrNull)
        }
    }

    @Test
    fun authenticationServerRequiringHTTPS() = runBlocking {
        val server = MockWebServer()
        server.start()
        val closedUrl = server.url("").toString().trimEnd('/')
        server.shutdown()
        val client = makeClient(failureDiagnoser = RemoteConnectionFailureDiagnoser { true })
        var caught: RemoteConnectionFailureException? = null
        try {
            client.authenticate(MediaServerLogin.Password(closedUrl, "TestUser", "secret"))
        } catch (err: RemoteConnectionFailureException) {
            caught = err
        }
        assertNotNull(caught)
        assertEquals(RemoteConnectionFailure.REQUIRES_HTTPS, caught?.failure)
    }

    @Test
    fun itemQuery() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            MockResponse().setBody(
                """
                {"Items":[
                  {"Id":"movie-1","Name":"Feature","Type":"Movie","Overview":"Overview","RunTimeTicks":10000000,"Etag":"item-etag","Size":123,
                   "ImageTags":{"Primary":"primary-tag"},"BackdropImageTags":["backdrop-tag"],
                   "UserData":{"PlaybackPositionTicks":5000000,"Played":false,"UnplayedItemCount":2}},
                  {"Id":"series-1","Name":"Series","Type":"Series"},
                  {"Id":"season-1","Name":"Season 1","Type":"Season","SeriesId":"series-1","IndexNumber":1},
                  {"Id":"episode-1","Name":"Episode 1","Type":"Episode","SeriesId":"series-1","SeasonId":"season-1","ParentIndexNumber":1,"IndexNumber":1},
                  {"Id":"boxset-1","Name":"Collection","Type":"BoxSet"},
                  {"Id":"folder-1","Name":"Folder","Type":"Folder"}
                ],"TotalRecordCount":6}
                """.trimIndent()
            )
        }) { _, server ->
            val page = makeClient().items(
                viewId = "view-1",
                server = server,
                query = MediaServerItemQuery(
                    sortBy = listOf(MediaServerItemSort.PREMIERE_DATE, MediaServerItemSort.SORT_NAME),
                    sortOrder = MediaServerSortOrder.DESCENDING,
                    startIndex = 10,
                    limit = 20,
                    includeItemTypes = listOf(MediaServerItemKind.MOVIE, MediaServerItemKind.BOX_SET),
                    recursive = false
                )
            )
            assertEquals(5, page.items.size)
            assertEquals(6, page.totalRecordCount)
            assertEquals(5_000_000L, page.items.first().metadata.userData?.playbackPositionTicks)
            assertEquals("primary-tag", page.items.first().metadata.imageTags.primary)
            val url = requests.first().requestUrl!!
            assertEquals("/emby/Users/user-1/Items", url.encodedPath)
            assertEquals("view-1", url.queryParameter("ParentId"))
            assertEquals("PremiereDate,SortName", url.queryParameter("SortBy"))
            assertEquals("Descending", url.queryParameter("SortOrder"))
            assertEquals("10", url.queryParameter("StartIndex"))
            assertEquals("20", url.queryParameter("Limit"))
            assertEquals("Movie,Video,BoxSet", url.queryParameter("IncludeItemTypes"))
            assertEquals("false", url.queryParameter("Recursive"))
        }
    }

    @Test
    fun singleItem() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            MockResponse().setBody("""{"Id":"movie-1","Name":"Fresh","Type":"Movie","UserData":{"PlaybackPositionTicks":90000000}}""")
        }) { _, server ->
            val item = makeClient().item("movie-1", server)
            assertEquals("Fresh", item.metadata.name)
            assertEquals(90_000_000L, item.metadata.userData?.playbackPositionTicks)
            assertEquals("/emby/Users/user-1/Items/movie-1", requests.first().requestUrl?.encodedPath)
        }
    }

    @Test
    fun detailFields() {
        withServer({
            MockResponse().setBody(
                """
                {"Id":"movie-1","Name":"Feature","Type":"Movie","ProductionYear":2026,"OfficialRating":"PG-13","CommunityRating":8.4,
                 "Genres":["Drama","Science Fiction"],"Studios":[{"Name":"Studio One"}],
                 "People":[{"Id":"person-1","Name":"Actor One","Role":"Lead","Type":"Actor","PrimaryImageTag":"person-tag"}],
                 "ProductionLocations":["Japan"],
                 "MediaSources":[{"Id":"source-1","Name":"Director's Cut","Container":"mkv",
                   "MediaStreams":[{"Index":1,"Type":"Audio","Language":"eng"},{"Index":2,"Type":"Subtitle","Language":"jpn"}]}]}
                """.trimIndent()
            )
        }) { _, server ->
            val metadata = makeClient().item("movie-1", server).metadata
            assertEquals(2026, metadata.productionYear)
            assertEquals("PG-13", metadata.officialRating)
            assertEquals(8.4, metadata.communityRating)
            assertEquals(listOf("Drama", "Science Fiction"), metadata.genres)
            assertEquals(listOf("Studio One"), metadata.studios.map { it.name })
            assertEquals("Lead", metadata.people.first().role)
            assertEquals(listOf("Japan"), metadata.productionLocations)
            assertEquals("Director's Cut", metadata.mediaSources.first().displayName)
            assertEquals(listOf("eng", "jpn"), metadata.mediaSources.first().mediaStreams.map { it.language })
        }
    }

    @Test
    fun typedChildren() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
        }) { _, server ->
            makeClient().children(EmbyFixture.series("series-1"), server)
            val url = requests.first().requestUrl!!
            assertEquals("/emby/Shows/series-1/Seasons", url.encodedPath)
            assertEquals("user-1", url.queryParameter("UserId"))
            assertNull(url.queryParameter("SortBy"))
            assertEquals("Season", url.queryParameter("IncludeItemTypes"))
        }
    }

    @Test
    fun episodeServerOrder() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            if (request.requestUrl?.encodedPath != "/emby/Shows/series-1/Episodes") {
                MockResponse().setResponseCode(404)
            } else {
                MockResponse().setBody(
                    """{"Items":[{"Id":"ep-2","Name":"第2话","Type":"Episode","SeriesId":"series-1","SeasonId":"season-1"},{"Id":"ep-10","Name":"第10话","Type":"Episode","SeriesId":"series-1","SeasonId":"season-1"}],"TotalRecordCount":2}"""
                )
            }
        }) { _, server ->
            val season = MediaServerLibraryItem.Season(EmbyFixture.season(id = "season-1", seriesId = "series-1", indexNumber = null))
            val page = makeClient().children(season, server)
            assertEquals(listOf("ep-2", "ep-10"), page.items.map { it.metadata.id })
            assertTrue(page.items.mapNotNull { it.episodeOrNull }.all { it.episodeNumber == null })
            val url = requests.first().requestUrl!!
            assertEquals("season-1", url.queryParameter("SeasonId"))
            assertEquals("user-1", url.queryParameter("UserId"))
            assertNull(url.queryParameter("SortBy"))
        }
    }

    @Test
    fun discoveryRoutes() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
        }) { _, server ->
            val client = makeClient()
            client.views(server)
            client.resumeItems(server)
            client.nextUp(server, seriesId = "series-1")
            client.search("matrix", server)
            assertEquals(
                listOf("/emby/Users/user-1/Views", "/emby/Users/user-1/Items", "/emby/Shows/NextUp", "/emby/Users/user-1/Items"),
                requests.map { it.requestUrl!!.encodedPath }
            )
            assertEquals("IsResumable", requests[1].requestUrl!!.queryParameter("Filters"))
            assertEquals("DatePlayed", requests[1].requestUrl!!.queryParameter("SortBy"))
            assertEquals("user-1", requests[2].requestUrl!!.queryParameter("UserId"))
            assertEquals("series-1", requests[2].requestUrl!!.queryParameter("SeriesId"))
            assertEquals("matrix", requests[3].requestUrl!!.queryParameter("SearchTerm"))
        }
    }

    @Test
    fun productSurfaceRoutes() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            val path = request.requestUrl?.encodedPath.orEmpty()
            val isArray = path.endsWith("/Latest") || path.endsWith("/SpecialFeatures")
            MockResponse().setBody(if (isArray) "[]" else """{"Items":[],"TotalRecordCount":0}""")
        }) { _, server ->
            val client = makeClient()
            client.latestItems("view-1", server, limit = 12)
            client.specialFeatures("movie-1", server)
            client.similarItems("movie-1", server, limit = 20)
            val backdrop = client.backdropImageUrl(
                itemId = "movie-1",
                index = 0,
                tag = "backdrop-tag",
                size = MediaServerImageSize.width(1920),
                server = server
            ).toHttpUrl()
            assertEquals(
                listOf("/emby/Users/user-1/Items/Latest", "/emby/Users/user-1/Items/movie-1/SpecialFeatures", "/emby/Items/movie-1/Similar"),
                requests.map { it.requestUrl!!.encodedPath }
            )
            assertEquals("/emby/Items/movie-1/Images/Backdrop/0", backdrop.encodedPath)
            assertEquals("view-1", requests.first().requestUrl!!.queryParameter("ParentId"))
            assertEquals("12", requests.first().requestUrl!!.queryParameter("Limit"))
        }
    }

    @Test
    fun directPlay() {
        val recorded = Collections.synchronizedList(mutableListOf<Pair<RecordedRequest, String>>())
        withServer({ request ->
            recorded.add(request to request.body.readUtf8())
            MockResponse().setBody(
                """
                {"PlaySessionId":"play-session","MediaSources":[
                  {"Id":"source-1","Name":"Director's Cut","Container":"mkv","Size":1234,"SupportsDirectPlay":true,
                   "DefaultAudioStreamIndex":1,"DefaultSubtitleStreamIndex":2,"MediaStreams":[
                    {"Index":0,"Type":"Video","Codec":"hevc","IsDefault":true},
                    {"Index":1,"Type":"Audio","Codec":"aac","Language":"eng","DisplayTitle":"English","Channels":6,"IsDefault":true},
                    {"Index":2,"Type":"Subtitle","Codec":"srt","Language":"eng","DisplayTitle":"English SDH","IsForced":false,"IsExternal":true,"DeliveryUrl":"/subtitle"}]},
                  {"Id":"source-2","Container":"mp4","SupportsDirectPlay":false,"MediaStreams":[]}]}
                """.trimIndent()
            )
        }) { _, server ->
            val client = makeClient()
            val item = MediaServerLibraryItem.Movie(
                MediaServerMovie(EmbyFixture.metadata(id = "movie-1", entityTag = "etag-1", runTimeTicks = 90_000_000L, sizeInBytes = null))
            )
            val playback = client.playbackInfo(item, server)
            assertEquals("play-session", playback.id)
            assertEquals(1, playback.mediaSources.size)
            val source = playback.mediaSources.first()
            assertEquals("Director's Cut", source.displayName)
            assertEquals(0, source.defaultStreamIndexes.video)
            assertEquals(1, source.defaultStreamIndexes.audio)
            assertEquals(2, source.defaultStreamIndexes.subtitle)
            assertEquals("eng", source.mediaStreams[1].language)
            assertEquals("/subtitle", source.mediaStreams[2].deliveryUrl)
            val directUrl = source.directPlayUrl.toHttpUrl()
            assertEquals("/emby/Videos/movie-1/stream", directUrl.encodedPath)
            assertEquals("true", directUrl.queryParameter("Static"))
            assertEquals("source-1", directUrl.queryParameter("MediaSourceId"))
            assertEquals("token", directUrl.queryParameter("api_key"))
            assertNotNull(source.versionedIdentity)
            val subUrl = client.externalSubtitleUrl(source.mediaStreams[2], server).toHttpUrl()
            assertEquals("/emby/subtitle", subUrl.encodedPath)
            assertEquals("token", subUrl.queryParameter("api_key"))
            val (req, reqBody) = recorded.first()
            assertEquals("/emby/Items/movie-1/PlaybackInfo", req.requestUrl?.encodedPath)
            val reqJson = json.parseToJsonElement(reqBody).jsonObject
            assertEquals(true, reqJson["EnableDirectPlay"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, reqJson["EnableDirectStream"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(false, reqJson["EnableTranscoding"]?.jsonPrimitive?.booleanOrNull)
            assertEquals(true, reqJson["IsPlayback"]?.jsonPrimitive?.booleanOrNull)
        }
    }

    @Test
    fun transcodingIsRejected() {
        withServer({
            MockResponse().setBody("""{"PlaySessionId":"session","MediaSources":[{"Id":"source","Container":"mp4","SupportsDirectPlay":false,"MediaStreams":[]}]}""")
        }) { _, server ->
            var thrown: MediaServerError? = null
            try {
                makeClient().playbackInfo(EmbyFixture.movie("movie-1"), server)
            } catch (err: MediaServerError) {
                thrown = err
            }
            assertEquals(MediaServerError.DirectPlayUnavailable("movie-1"), thrown)
        }
    }

    @Test
    fun typedURLsAndIdentity() {
        val server = MediaServerAuthenticatedServer(
            id = "server-1",
            name = "Server",
            baseAddress = "http://example.test",
            accessToken = "token",
            userId = "user-1"
        )
        val url = makeClient().imageUrl(
            itemId = "movie-1",
            type = MediaServerImageType.PRIMARY,
            tag = "image-tag",
            size = MediaServerImageSize.fitting(maxWidth = 600, maxHeight = 900),
            server = server
        ).toHttpUrl()
        assertEquals("600", url.queryParameter("MaxWidth"))
        assertEquals("900", url.queryParameter("MaxHeight"))
        assertEquals("image-tag", url.queryParameter("Tag"))
        var invalidSizeError: MediaServerError? = null
        try {
            MediaServerImageSize.width(0)
        } catch (err: MediaServerError) {
            invalidSizeError = err
        }
        assertEquals(MediaServerError.InvalidImageSize, invalidSizeError)
        val identities = setOf(
            MediaServerMediaIdentity.emby("server", "item", "source"),
            MediaServerMediaIdentity.emby("other", "item", "source"),
            MediaServerMediaIdentity.emby("server", "other", "source"),
            MediaServerMediaIdentity.emby("server", "item", "other")
        )
        assertEquals(4, identities.size)
        val revisions = setOf(
            MediaServerContentRevision.emby("etag", 10L),
            MediaServerContentRevision.emby("etag", 11L),
            MediaServerContentRevision.emby("other", 10L)
        )
        assertEquals(3, revisions.size)
    }

    @Test
    fun reportingSendsEvents() {
        val recorded = Collections.synchronizedList(mutableListOf<Pair<RecordedRequest, String>>())
        withServer({ request ->
            recorded.add(request to request.body.readUtf8())
            MockResponse().setResponseCode(204)
        }) { _, server ->
            val client = makeClient()
            val report = MediaServerPlaybackReport(
                itemId = "movie-1",
                mediaSourceId = "source-1",
                playSessionId = "session-1",
                positionTicks = 42L,
                audioStreamIndex = 1,
                subtitleStreamIndex = -1,
                progressEvent = MediaServerPlaybackReport.ProgressEvent.SUBTITLE_TRACK_CHANGE
            )
            client.sendPlayingStarted(report, server)
            client.sendProgress(report, server)
            client.sendStopped(report, server)
            assertEquals(
                listOf("/emby/Sessions/Playing", "/emby/Sessions/Playing/Progress", "/emby/Sessions/Playing/Stopped"),
                recorded.map { it.first.requestUrl!!.encodedPath }
            )
            for ((req, body) in recorded) {
                val obj = json.parseToJsonElement(body).jsonObject
                assertEquals(42, obj["PositionTicks"]?.jsonPrimitive?.intOrNull)
                val path = req.requestUrl!!.encodedPath
                if (path == "/emby/Sessions/Playing/Progress") {
                    assertEquals("SubtitleTrackChange", obj["EventName"]?.jsonPrimitive?.contentOrNull)
                    assertEquals(-1, obj["SubtitleStreamIndex"]?.jsonPrimitive?.intOrNull)
                } else {
                    assertNull(obj["EventName"])
                }
                if (path == "/emby/Sessions/Playing/Stopped") {
                    assertNull(obj["PlayMethod"])
                } else {
                    assertEquals("DirectPlay", obj["PlayMethod"]?.jsonPrimitive?.contentOrNull)
                }
            }
        }
    }

    @Test
    fun plexSignInWaitsForPINAuthorization() {
        val pinAttempts = AtomicInteger(0)
        withServer({ request ->
            when (request.requestUrl?.encodedPath) {
                "/api/v2/pins" -> MockResponse().setResponseCode(201)
                    .setBody("""{"id":27,"code":"test-code","expiresIn":30}""")
                "/api/v2/pins/27" -> {
                    if (pinAttempts.incrementAndGet() == 1) {
                        MockResponse().setResponseCode(404)
                            .setBody("""{"errors":[{"code":1020,"message":"Code not found or expired","status":404}]}""")
                    } else {
                        MockResponse().setBody("""{"id":27,"code":"test-code","authToken":"account-token"}""")
                    }
                }
                "/api/v2/user" -> MockResponse().setBody("""{"id":43}""")
                "/api/v2/resources" -> MockResponse().setBody(
                    """[{"name":"Home","clientIdentifier":"server-1","provides":"server","accessToken":"server-token","connections":[]}]"""
                )
                else -> MockResponse().setResponseCode(400)
            }
        }) { mockServer, _ ->
            val base = mockServer.url("").toString().trimEnd('/')
            val http = OkHttpClient()
            val client = PlexClient(clientIdentity = EmbyFixture.testIdentity, httpClient = http, plexTvBaseUrl = base)
            val session = MediaServerSessionViewModel(
                client = client,
                store = InMemoryMediaServerStore(saveError = MediaServerError.InvalidResponse)
            )
            val account = PlexAccount(
                client = client,
                session = session,
                httpClient = http,
                plexTvBaseUrl = base,
                pollIntervalMs = 20L
            )
            val opened = mutableListOf<String>()
            val job = account.start(this) { opened.add(it) }
            try {
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline) {
                    if (account.error != null || account.state is PlexAccount.State.Servers) break
                    delay(15L)
                }
                job.join()
                assertEquals(1, opened.size)
                assertEquals("app.plex.tv", opened.first().toHttpUrl().host)
                assertNull(account.error)
                val serversState = account.state as? PlexAccount.State.Servers
                assertNotNull(serversState)
                assertEquals("43", serversState?.userId)
                assertEquals(listOf("Home"), serversState?.servers?.map { it.name })
                assertNull(session.server)
            } finally {
                account.cancel()
            }
        }
    }

    @Test
    fun plexCollections() {
        withServer({ request ->
            val url = request.requestUrl!!
            val typeParam = url.queryParameter("type")
            val body = when (typeParam) {
                "18" -> """{"MediaContainer":{"size":1,"totalSize":1,"Metadata":[{"ratingKey":"45","type":"collection","title":"Collection"}]}}"""
                "1,18" -> """{"MediaContainer":{"size":2,"totalSize":2,"Metadata":[{"ratingKey":"21","type":"movie","title":"Film"},{"ratingKey":"45","type":"collection","title":"Collection"}]}}"""
                else -> """{"MediaContainer":{"size":0,"totalSize":0,"Metadata":[]}}"""
            }
            MockResponse().setBody(body)
        }) { _, server ->
            val client = PlexClient(clientIdentity = EmbyFixture.testIdentity, httpClient = OkHttpClient())
            val page = client.items(
                viewId = "3",
                server = server,
                query = MediaServerItemQuery(includeItemTypes = listOf(MediaServerItemKind.MOVIE, MediaServerItemKind.BOX_SET))
            )
            assertEquals(2, page.totalRecordCount)
            assertEquals(listOf("Film", "Collection"), page.items.map { it.metadata.name })
            val search = client.search(
                searchTerm = "Collection",
                server = server,
                query = MediaServerItemQuery(includeItemTypes = listOf(MediaServerItemKind.BOX_SET))
            )
            assertEquals(listOf("45"), search.items.map { it.metadata.id })
            assertTrue(page.items.last() is MediaServerLibraryItem.BoxSet)
        }
    }

    @Test
    fun jellyfinTrackMapping() {
        val observedAuth = Collections.synchronizedList(mutableListOf<String>())
        withServer({ request ->
            observedAuth.add(request.getHeader("Authorization").orEmpty())
            when (request.requestUrl?.encodedPath) {
                "/Users/user-1/Items/movie" ->
                    MockResponse().setBody("""{"Id":"movie","Name":"Film","Type":"Movie","RunTimeTicks":9600000000}""")
                "/Items/movie/PlaybackInfo" ->
                    MockResponse().setBody(
                        """
                        {"PlaySessionId":"play","MediaSources":[{"Id":"file","SupportsDirectPlay":true,"DefaultAudioStreamIndex":3,"DefaultSubtitleStreamIndex":0,"MediaStreams":[
                          {"Index":0,"Type":"Subtitle","Codec":"srt","IsExternal":true},{"Index":1,"Type":"Subtitle","Codec":"ass","IsExternal":true},
                          {"Index":2,"Type":"Video","Codec":"h264"},{"Index":3,"Type":"Audio","Codec":"aac"},{"Index":4,"Type":"Subtitle","Codec":"srt"}]}]}
                        """.trimIndent()
                    )
                else -> MockResponse().setResponseCode(404)
            }
        }) { _, server ->
            val client = makeClient(dialect = MediaBrowserDialect.JELLYFIN)
            val item = client.item("movie", server)
            val source = client.playbackInfo(item, server).mediaSources.first()
            assertTrue(observedAuth.all { it.contains("""Token="token"""") })
            assertEquals(listOf(0, 1, 2, 3, 4), source.mediaStreams.map { it.index })
            assertEquals(listOf(null, null, 0, 1, 2), source.mediaStreams.map { it.resolvedPlaybackIndex })
            val subUrl = client.externalSubtitleUrl(source.mediaStreams.first(), server).toHttpUrl()
            assertEquals("/Videos/movie/file/Subtitles/0/Stream.srt", subUrl.encodedPath)
            assertEquals(3, source.defaultStreamIndexes.audio)
        }
    }

    @Test
    fun plexPlaybackContract() {
        val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
        withServer({ request ->
            requests.add(request)
            when (request.requestUrl?.encodedPath) {
                "/library/sections" -> MockResponse().setBody(
                    """{"MediaContainer":{"Directory":[{"key":"3","title":"Films","type":"movie"}]}}"""
                )
                "/library/metadata/42/related" -> MockResponse().setBody(
                    """{"MediaContainer":{"Hub":[{"hubIdentifier":"movie.similar","Metadata":[{"ratingKey":"44","type":"movie","title":"Related Film"}]}]}}"""
                )
                "/library/metadata/42" -> MockResponse().setBody(
                    """
                    {"MediaContainer":{"size":1,"Metadata":[{"ratingKey":"42","type":"movie","title":"Film","duration":960000,"viewOffset":120000,"updatedAt":100,
                      "Genre":[{"tag":"Drama"}],"Country":[{"tag":"Japan"}],"Role":[{"id":5,"tag":"Actor","role":"Lead"}],
                      "Image":[{"type":"clearLogo","url":"/library/metadata/42/logo"}],
                      "Extras":{"Metadata":[{"ratingKey":"43","type":"clip","title":"Trailer"}]},
                      "Media":[{"id":7,"container":"mkv","Part":[{"key":"/library/parts/8/file.mkv","size":4096,"Stream":[
                        {"id":9,"index":0,"streamType":1,"codec":"h264"},{"id":10,"index":1,"streamType":2,"codec":"aac","default":true},
                        {"id":11,"index":2,"streamType":2,"codec":"aac","selected":true}]}]}]}]}}
                    """.trimIndent()
                )
                else -> MockResponse().setBody("{}")
            }
        }) { _, server ->
            val client = PlexClient(clientIdentity = EmbyFixture.testIdentity, httpClient = OkHttpClient())
            assertEquals(listOf("Films"), client.views(server).map { it.name })
            val item = client.item("42", server)
            assertEquals("Film", item.metadata.name)
            assertEquals(listOf("Drama"), item.metadata.genres)
            assertEquals(listOf("Japan"), item.metadata.productionLocations)
            assertEquals(listOf("Actor"), item.metadata.people.map { it.name })
            assertEquals("/library/metadata/42/logo", item.metadata.imageTags.logo)
            assertEquals(9_600_000_000L, item.metadata.runTimeTicks)
            assertEquals(1_200_000_000L, item.metadata.userData?.playbackPositionTicks)
            assertEquals(listOf("Trailer"), client.specialFeatures(item.metadata.id, server).map { it.metadata.name })
            assertEquals(listOf("Related Film"), client.similarItems(item.metadata.id, server, limit = 5).items.map { it.metadata.name })
            val playback = client.playbackInfo(item, server)
            val source = playback.mediaSources.first()
            assertEquals("/library/parts/8/file.mkv", source.directPlayUrl.toHttpUrl().encodedPath)
            assertEquals(2, source.defaultStreamIndexes.audio)
            client.sendProgress(
                MediaServerPlaybackReport(
                    itemId = item.metadata.id,
                    mediaSourceId = source.id,
                    playSessionId = playback.id,
                    positionTicks = 1_300_000_000L,
                    durationTicks = item.metadata.runTimeTicks,
                    isPaused = true
                ),
                server
            )
            val lastUrl = requests.last().requestUrl!!
            assertEquals("960000", lastUrl.queryParameter("duration"))
            assertEquals("130000", lastUrl.queryParameter("time"))
            assertEquals("paused", lastUrl.queryParameter("state"))
            assertFalse(lastUrl.encodedPath.isEmpty())
        }
    }
}
