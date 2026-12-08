package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.URI
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class WebDavDataSourceAdapterOracleTest {
    private data class DavItem(
        val href: String,
        val isCollection: Boolean,
        val length: Int? = null,
        val modified: String? = null,
        val etag: String? = null
    )

    private fun davMultistatus(items: List<DavItem>): String {
        val body = items.joinToString("") { item ->
            val len = item.length?.let { "<d:getcontentlength>$it</d:getcontentlength>" }.orEmpty()
            val mod = item.modified?.let { "<d:getlastmodified>$it</d:getlastmodified>" }.orEmpty()
            val tag = item.etag?.let { "<d:getetag>$it</d:getetag>" }.orEmpty()
            val rt = if (item.isCollection) "<d:resourcetype><d:collection/></d:resourcetype>" else "<d:resourcetype/>"
            "<d:response><d:href>${item.href}</d:href><d:propstat><d:prop>$len$mod$tag$rt</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        }
        return """<?xml version="1.0" encoding="utf-8"?><d:multistatus xmlns:d="DAV:">$body</d:multistatus>"""
    }

    private val datedCollectionListing = davMultistatus(
        listOf(
            DavItem("/dav/library/", true),
            DavItem("/dav/library/Season%201/", true, modified = "Sat, 14 Nov 2026 22:00:00 GMT"),
            DavItem("/dav/library/Season%202/", true)
        )
    )

    private val emptyCollectionListing = davMultistatus(
        listOf(DavItem("/dav/library/Season%201/", true))
    )

    private val directoryListing = davMultistatus(
        listOf(
            DavItem("/dav/library/", true),
            DavItem("/dav/library/Movie%20One.zh-CN.srt", false, 456, "Wed, 15 Jul 2026 10:05:00 GMT", "\"movie-one-subtitle-v1\""),
            DavItem("/dav/library/Movie%20One.mkv", false, 12345, "Wed, 15 Jul 2026 10:00:00 GMT", "\"movie-one-v3\""),
            DavItem("/dav/library/Season%201/", true)
        )
    )

    private val bluRayRootListing = davMultistatus(
        listOf(
            DavItem("/dav/library/Feature/", true),
            DavItem("/dav/library/Feature/BDMV/", true)
        )
    )

    private val bdmvIndexListing = davMultistatus(
        listOf(
            DavItem("/dav/library/Feature/BDMV/", true),
            DavItem("/dav/library/Feature/BDMV/index.bdmv", false, 8)
        )
    )

    private fun connectionInfoFor(server: MockWebServer, path: String = "/dav/library", username: String? = "viewer"): RemoteConnectionInfo {
        return RemoteConnectionInfo.remote(
            sourceType = FileSourceKind.WEBDAV,
            address = "http://${server.hostName}:${server.port}$path",
            username = username
        )
    }

    @Test
    fun bluRayDirectoryFileSystem() = runBlocking {
        val bytes = "INDX0200".toByteArray(Charsets.UTF_8)
        val propfindPaths = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (request.method == "PROPFIND") {
                    propfindPaths.add(path)
                    val xml = when {
                        path.endsWith("/Feature/BDMV/") -> bdmvIndexListing
                        path.endsWith("/Feature/") -> bluRayRootListing
                        else -> directoryListing
                    }
                    return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(xml)
                }
                val header = request.getHeader("Range") ?: "bytes=0-0"
                val bounds = header.removePrefix("bytes=").split("-")
                val lower = bounds[0].toInt()
                val upper = bounds[1].toInt()
                val slice = bytes.copyOfRange(lower, upper + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .addHeader("Content-Range", "bytes $lower-$upper/${bytes.size}")
                    .setBody(okio.Buffer().write(slice))
            }
        }
        server.start()
        try {
            val adapter = WebDavDataSourceAdapter(customClient = OkHttpClient())
            val info = connectionInfoFor(server, "/dav/library", username = null)
            adapter.connect(info)
            val sourceId = UUID.randomUUID().toString()
            val folder = MediaFileEntry(
                id = "f-1",
                sourceId = sourceId,
                sourceKind = FileSourceKind.WEBDAV,
                name = "Feature",
                path = "http://${server.hostName}:${server.port}/dav/library/Feature/",
                isDirectory = true
            )
            val source = adapter.bluRayDiscSource(folder)
            assertTrue(source is BluRayDiscSource.RemoteFileSystem)
            val fs = (source as BluRayDiscSource.RemoteFileSystem).fileSystem
            assertEquals(listOf("index.bdmv"), fs.contents("BDMV"))
            val index = fs.openFile("BDMV/index.bdmv")
            assertEquals(8L, index.size())
            assertArrayEquals("INDX".toByteArray(Charsets.UTF_8), index.read(0L, 4))

            val bdmvFolder = MediaFileEntry(
                id = "f-2",
                sourceId = sourceId,
                sourceKind = FileSourceKind.WEBDAV,
                name = "BDMV",
                path = "http://${server.hostName}:${server.port}/dav/library/Feature/BDMV/",
                isDirectory = true
            )
            assertEquals("/dav/library/Feature", URI(adapter.bluRayDiscSource(bdmvFolder)!!.rootPathOrUrl).path)

            val persistedFolder = MediaFileEntry(
                id = "f-3",
                sourceId = sourceId,
                sourceKind = FileSourceKind.WEBDAV,
                name = "Feature",
                path = "/dav/library/Feature",
                isDirectory = true
            )
            assertEquals(
                "http://${server.hostName}:${server.port}/dav/library/Feature",
                adapter.bluRayDiscSource(persistedFolder)!!.rootPathOrUrl
            )
            assertTrue("/dav/library/Feature/" in propfindPaths)
            assertTrue("/dav/library/Feature/BDMV/" in propfindPaths)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun authenticatedPROPFIND() = runBlocking {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded.add(request)
                return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(directoryListing)
            }
        }
        server.start()
        val streamServer = MediaByteStreamServer()
        try {
            val info = connectionInfoFor(server, "/dav/library", username = "fallback")
            val store = InMemoryCredentialStore().apply {
                put(StoredCredential(sourceId = info.credentialSourceId, username = "viewer", password = "secret"))
            }
            val ownerId = UUID.randomUUID().toString()
            val adapter = WebDavDataSourceAdapter(
                sourceId = ownerId,
                customClient = OkHttpClient(),
                credentialStore = store,
                streamServer = streamServer
            )
            adapter.connect(info)
            val files = adapter.listContents("/")
            val subtitleFiles = adapter.listSubtitleFiles("/")
            val folders = adapter.listFolders("/")
            val movie = files.single()
            assertEquals(listOf("Movie One.mkv"), files.map { it.name })
            assertEquals(12_345L, movie.sizeBytes)
            assertEquals("\"movie-one-v3\"", movie.remoteEntityTag)
            assertEquals(listOf("Movie One.zh-CN.srt"), subtitleFiles.map { it.name })
            assertEquals("\"movie-one-subtitle-v1\"", subtitleFiles.first().remoteEntityTag)
            assertEquals(listOf("Season 1"), folders.map { it.name })
            assertEquals(ownerId, folders.first().sourceId)

            val token = Base64.getEncoder().encodeToString("viewer:secret".toByteArray(Charsets.UTF_8))
            assertEquals(4, recorded.size)
            assertTrue(recorded.all { it.method == "PROPFIND" && it.getHeader("Depth") == "1" })
            assertTrue(recorded.all { it.getHeader("Authorization") == "Basic $token" })
            assertTrue(recorded.all { it.getHeader("Content-Type")?.startsWith("application/xml; charset=utf-8") == true })

            val handle = adapter.resolvePlayableStreamHandle(movie)
            try {
                val uri = URI(handle.url)
                assertEquals("http", uri.scheme)
                assertEquals("127.0.0.1", uri.host)
                assertNull(uri.userInfo)
                assertFalse(handle.url.contains("viewer"))
                assertFalse(handle.url.contains("secret"))
            } finally {
                handle.release()
            }
        } finally {
            streamServer.stopAndWait()
            server.shutdown()
        }
    }

    @Test
    fun rootListingKeepsTheCollectionSlash() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                paths.add(request.path.orEmpty())
                return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(directoryListing)
            }
        }
        server.start()
        try {
            val info = connectionInfoFor(server, "/dav/library", username = "viewer")
            val store = InMemoryCredentialStore().apply {
                put(StoredCredential(sourceId = info.credentialSourceId, username = "viewer", password = "secret"))
            }
            val adapter = WebDavDataSourceAdapter(customClient = OkHttpClient(), credentialStore = store)
            adapter.connect(info)
            adapter.listContents("/")
            adapter.listFolders("/")
            assertEquals(3, paths.size)
            assertTrue(paths.all { it == "/dav/library/" })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun rangeRequestAndLeaseSurvival() = runBlocking {
        val cases = listOf(
            Triple(false, "bytes=3-6", Pair("bytes 3-6/10", "3456")),
            Triple(true, "bytes=2-5", Pair("bytes 2-5/10", "2345"))
        )
        for ((disconnectBeforeRead, rangeHeader, expected) in cases) {
            val recorded = CopyOnWriteArrayList<RecordedRequest>()
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    recorded.add(request)
                    if (request.method == "PROPFIND") {
                        return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(directoryListing)
                    }
                    val hdr = request.getHeader("Range") ?: "bytes=0-9"
                    val parts = hdr.removePrefix("bytes=").split("-")
                    val start = parts[0].toInt()
                    val end = minOf(parts[1].toInt(), 9)
                    val body = "0123456789".substring(start, end + 1)
                    return MockResponse()
                        .setResponseCode(206)
                        .addHeader("Accept-Ranges", "bytes")
                        .addHeader("Content-Range", "bytes $start-$end/10")
                        .setBody(body)
                }
            }
            server.start()
            val streamServer = MediaByteStreamServer()
            try {
                val info = connectionInfoFor(server, "/library", username = "fallback")
                val store = InMemoryCredentialStore().apply {
                    put(StoredCredential(sourceId = info.credentialSourceId, username = "viewer", password = "secret"))
                }
                val adapter = WebDavDataSourceAdapter(
                    customClient = OkHttpClient(),
                    credentialStore = store,
                    streamServer = streamServer
                )
                adapter.connect(info)
                val file = MediaFileEntry(
                    id = "f1",
                    sourceId = "s",
                    sourceKind = FileSourceKind.WEBDAV,
                    name = "Feature.mp4",
                    path = "http://${server.hostName}:${server.port}/library/Feature.mp4",
                    isDirectory = false,
                    sizeBytes = 10L
                )
                val handle = adapter.resolvePlayableStreamHandle(file)
                try {
                    if (disconnectBeforeRead) adapter.disconnect()
                    val client = OkHttpClient()
                    val req = Request.Builder().url(handle.url).header("Range", rangeHeader).build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals(206, resp.code)
                        assertEquals(expected.first, resp.header("Content-Range"))
                        assertEquals(expected.second, resp.body?.string())
                    }
                    val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("viewer:secret".toByteArray(Charsets.UTF_8))
                    assertEquals(expectedAuth, recorded.last().getHeader("Authorization"))
                    assertNull(URI(handle.url).userInfo)
                } finally {
                    handle.release()
                }
            } finally {
                streamServer.stopAndWait()
                server.shutdown()
            }
        }
    }

    @Test
    fun rangeFailureIdentity() = runBlocking {
        val cases = listOf(
            404 to MediaSourceReadFailure.RESOURCE_MISSING,
            403 to MediaSourceReadFailure.ACCESS_DENIED,
            416 to MediaSourceReadFailure.INVALID_DATA,
            503 to MediaSourceReadFailure.TRANSPORT_INTERRUPTED
        )
        for ((status, expectedFailure) in cases) {
            val server = MockWebServer()
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.method == "PROPFIND") {
                        MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(directoryListing)
                    } else {
                        MockResponse().setResponseCode(status)
                    }
                }
            }
            server.start()
            val streamServer = MediaByteStreamServer()
            try {
                val adapter = WebDavDataSourceAdapter(customClient = OkHttpClient(), streamServer = streamServer)
                adapter.connect(connectionInfoFor(server, "/dav/library", username = ""))
                val movie = adapter.listContents("/").first()
                val handle = adapter.resolvePlayableStreamHandle(movie)
                try {
                    val client = OkHttpClient()
                    runCatching {
                        client.newCall(Request.Builder().url(handle.url).header("Range", "bytes=0-3").build()).execute().close()
                    }
                    repeat(20) {
                        if (handle.latestReadFailure() == null) delay(10L)
                    }
                    assertEquals(MediaSourceReadFailureObservation(1L, expectedFailure), handle.latestReadFailure())
                } finally {
                    handle.release()
                }
            } finally {
                streamServer.stopAndWait()
                server.shutdown()
            }
        }
    }

    @Test
    fun connectionFailures() = runBlocking {
        for (requiresHttps in listOf(false, true)) {
            val server = MockWebServer()
            if (!requiresHttps) {
                server.dispatcher = object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setResponseCode(401)
                }
                server.start()
            }
            try {
                val diagnoser = RemoteConnectionFailureDiagnoser { requiresHttps }
                val adapter = WebDavDataSourceAdapter(
                    customClient = OkHttpClient(),
                    failureDiagnoser = diagnoser
                )
                val info = if (requiresHttps) {
                    RemoteConnectionInfo.remote(FileSourceKind.WEBDAV, "http://127.0.0.1:1/library", username = "viewer")
                } else {
                    connectionInfoFor(server, "/library", username = "viewer")
                }
                val expected = if (requiresHttps) RemoteConnectionFailure.REQUIRES_HTTPS else RemoteConnectionFailure.CREDENTIALS_REJECTED
                try {
                    adapter.connect(info)
                    fail("Expected RemoteConnectionFailureException")
                } catch (ex: RemoteConnectionFailureException) {
                    assertEquals(expected, ex.failure)
                }
                assertEquals(ConnectionStatus.FAILED, adapter.connectionStatus.status)
                assertEquals(expected, adapter.connectionStatus.failure)
            } finally {
                if (!requiresHttps) server.shutdown()
            }
        }
    }

    @Test
    fun emptyCollectionListsAsEmpty() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val p = request.path.orEmpty()
                val xml = if (p.startsWith("/dav/library/Season 1") || p.startsWith("/dav/library/Season%201")) {
                    emptyCollectionListing
                } else {
                    directoryListing
                }
                return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(xml)
            }
        }
        server.start()
        try {
            val adapter = WebDavDataSourceAdapter(customClient = OkHttpClient())
            adapter.connect(connectionInfoFor(server, "/dav/library", username = "viewer"))
            assertTrue(adapter.listContents("/Season 1/").isEmpty())
            assertTrue(adapter.listFolders("/Season 1/").isEmpty())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun folderModificationTime() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(datedCollectionListing)
            }
        }
        server.start()
        try {
            val adapter = WebDavDataSourceAdapter(customClient = OkHttpClient())
            adapter.connect(connectionInfoFor(server, "/dav/library", username = "viewer"))
            val folders = adapter.listFolders("/")
            assertEquals(1_794_693_600L, folders.first { it.name == "Season 1" }.modifiedEpochSecNullable)
            assertNull(folders.first { it.name == "Season 2" }.modifiedEpochSecNullable)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun singlePassDirectoryListing() = runBlocking {
        val recorded = CopyOnWriteArrayList<RecordedRequest>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recorded.add(request)
                return MockResponse().setResponseCode(207).addHeader("Content-Type", "application/xml").setBody(directoryListing)
            }
        }
        server.start()
        try {
            val ownerId = UUID.randomUUID().toString()
            val adapter = WebDavDataSourceAdapter(sourceId = ownerId, customClient = OkHttpClient())
            adapter.connect(connectionInfoFor(server, "/dav/library", username = "viewer"))
            assertEquals(1, recorded.size)

            val initial = adapter.listDirectorySinglePass("/")
            assertEquals(1, recorded.size)
            assertEquals(listOf("Movie One.mkv"), initial.files.map { it.name })
            assertEquals(listOf("Season 1"), initial.folders.map { it.name })
            assertEquals(ownerId, initial.folders.first().sourceId)

            val refreshed = adapter.listDirectorySinglePass("/")
            assertEquals(2, recorded.size)
            val separateFiles = adapter.listContents("/")
            val separateFolders = adapter.listFolders("/")
            assertEquals(4, recorded.size)
            assertEquals(refreshed.files.map { it.name }, separateFiles.map { it.name })
            assertEquals(refreshed.files.map { it.sizeBytes }, separateFiles.map { it.sizeBytes })
            assertEquals(refreshed.files.map { it.remoteEntityTag }, separateFiles.map { it.remoteEntityTag })
            assertEquals(refreshed.folders, separateFolders)
        } finally {
            server.shutdown()
        }
    }
}
