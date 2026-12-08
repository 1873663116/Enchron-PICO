package com.xiongzhipeng.enchron.medialibrary

import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.StoredCredential
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SmbDataSourceAdapterOracleTest {
    private class DomainByteRangeSource(
        private val data: ByteArray,
        announcedLength: Long? = -1L,
        supportsSeeking: Boolean = true,
        isLive: Boolean = false,
        private val readReportsLength: Boolean = true,
        private val customRead: (suspend (LongRange) -> MediaByteRangeRead)? = null
    ) : MediaByteRangeSource {
        val requestedRanges = CopyOnWriteArrayList<LongRange>()
        override val byteStreamAttributes: MediaByteStreamAttributes = MediaByteStreamAttributes(
            contentLength = if (announcedLength == -1L) data.size.toLong() else announcedLength,
            supportsSeeking = supportsSeeking,
            isLive = isLive
        )

        override suspend fun read(startInclusive: Long, endExclusive: Long): MediaByteRangeRead {
            val range = startInclusive until endExclusive
            requestedRanges.add(range)
            customRead?.let { return it(range) }
            val lower = minOf(startInclusive.toInt(), data.size)
            val upper = minOf(endExclusive.toInt(), data.size)
            return MediaByteRangeRead(
                data = data.copyOfRange(lower, upper),
                contentLength = if (readReportsLength) data.size.toLong() else null,
                supportsSeeking = byteStreamAttributes.supportsSeeking
            )
        }
    }

    private class StubSmbConnection(
        private val shares: List<SmbShareInfo>,
        private val itemsByPath: Map<String, List<SmbDirectoryItem>>
    ) : SmbConnectionProviding {
        val listSharesCallCount = AtomicInteger(0)
        val directoryItemsCallCount = AtomicInteger(0)

        override suspend fun listShares(): List<SmbShareInfo> {
            listSharesCallCount.incrementAndGet()
            return shares
        }

        override suspend fun connectShare(name: String) = Unit

        override suspend fun directoryItems(atPath: String): List<SmbDirectoryItem> {
            directoryItemsCallCount.incrementAndGet()
            return itemsByPath[atPath].orEmpty()
        }

        override suspend fun directoryItems(shareName: String, atPath: String): List<SmbDirectoryItem> {
            return directoryItems(atPath)
        }

        override suspend fun contentLength(shareName: String, path: String): Long = 0L

        override suspend fun contents(shareName: String, atPath: String, startInclusive: Long, endExclusive: Long): ByteArray = ByteArray(0)
    }

    @Test
    fun shareRelativePaths() {
        assertEquals("/Movies/Feature.mkv", SmbDataSourceAdapter.shareRelativePath("/Media/Movies/Feature.mkv", "/Media/Movies"))
        assertEquals("/", SmbDataSourceAdapter.shareRelativePath("/Media", "/Media"))
        assertEquals("/Other/Feature.mkv", SmbDataSourceAdapter.shareRelativePath("Other/Feature.mkv/", "/Media"))
        assertEquals("/Media/Season 1", SmbDataSourceAdapter.childPath("Season 1", "/Media/"))
    }

    @Test
    fun sessionIdentities() {
        val alice = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.20", username = "alice")
        val bob = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.20", username = "bob")
        val store = InMemoryCredentialStore().apply {
            put(StoredCredential(sourceId = alice.credentialSourceId, username = "alice", password = "alice-secret"))
            put(StoredCredential(sourceId = bob.credentialSourceId, username = "bob", password = "bob-secret"))
        }
        val adapter = SmbDataSourceAdapter(credentialStore = store)
        val first = adapter.resolveSession(alice).identity
        val second = adapter.resolveSession(bob).identity
        assertNotEquals(first, second)
        assertEquals(first.host, second.host)
        assertEquals(first.port, second.port)
        assertNotEquals("alice-secret", first.secretFingerprint)
        assertEquals(SmbSessionIdentity.fingerprint("alice-secret"), first.secretFingerprint)
        assertEquals(64, first.secretFingerprint.length)

        val rotatedStore = InMemoryCredentialStore().apply {
            put(StoredCredential(sourceId = alice.credentialSourceId, username = "alice", password = "new"))
        }
        val rotated = SmbDataSourceAdapter(credentialStore = rotatedStore)
        assertNotEquals(first, rotated.resolveSession(alice).identity)

        val byAddress = RemoteConnectionInfo.remote(FileSourceKind.SMB, "smb://192.0.2.20", username = "alice")
        assertEquals(alice.credentialSourceId, byAddress.credentialSourceId)
        val sharedStore = InMemoryCredentialStore().apply {
            put(StoredCredential(sourceId = byAddress.credentialSourceId, username = "alice", password = "shared"))
        }
        val sharedAdapter = SmbDataSourceAdapter(credentialStore = sharedStore)
        assertEquals(sharedAdapter.resolveSession(byAddress).identity, sharedAdapter.resolveSession(alice).identity)
    }

    @Test
    fun sessionIdentityIsAStableDictionaryKey() {
        val fp = SmbSessionIdentity.fingerprint("alice-secret")
        val alice = SmbSessionIdentity(host = "192.0.2.20", port = 445, username = "alice", secretFingerprint = fp)
        val pool = linkedMapOf(
            alice to "first",
            SmbSessionIdentity("192.0.2.20", 445, "bob", SmbSessionIdentity.fingerprint("bob-secret")) to "bob",
            SmbSessionIdentity("192.0.2.20", 4450, "alice", fp) to "port",
            SmbSessionIdentity("192.0.2.21", 445, "alice", fp) to "host"
        )
        pool[SmbSessionIdentity("192.0.2.20", 445, "alice", fp)] = "second"
        assertEquals("second", pool[alice])
        assertEquals(4, pool.size)
    }

    @Test
    fun credentialAndShareContracts() {
        val host = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.20", username = "viewer")
        val other = RemoteConnectionInfo.remote(FileSourceKind.SMB, "192.0.2.20", username = "other-viewer")
        assertEquals("smb:192.0.2.20:0:viewer", host.credentialSourceId)
        assertEquals("/", host.normalizedRootPath)
        assertNotEquals(host.credentialSourceId, other.credentialSourceId)

        val dataSource = PersistedDataSource(name = "Living Room NAS", sourceType = FileSourceKind.SMB, connectionInfo = host)
        val persisted = Json.encodeToString(PersistedDataSource.serializer(), dataSource)
        assertFalse(persisted.contains("password", ignoreCase = true))

        val server = RemoteConnectionInfo.remote(FileSourceKind.SMB, "smb://nas.local:445", username = "viewer")
        assertEquals("nas.local", server.host)
        assertEquals(445, server.port)
        assertEquals("/", server.normalizedRootPath)
        val parsed = SmbDataSourceAdapter.shareAndRelativePath("/Media/Movies/Feature.mkv")!!
        assertEquals("Media", parsed.first)
        assertEquals("/Movies/Feature.mkv", parsed.second)
    }

    @Test
    fun requestedByteRanges() = runBlocking {
        val server = MediaByteStreamServer()
        val client = OkHttpClient()
        try {
            val cases = listOf(
                Triple("bytes=3-6", "bytes 3-6/10", "3456"),
                Triple("bytes=-2", "bytes 8-9/10", "89"),
                Triple("bytes=7-", "bytes 7-9/10", "789")
            )
            for ((range, expectedContentRange, expectedBody) in cases) {
                val source = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
                val handle = server.register(source, "feature.mp4")
                try {
                    val req = Request.Builder().url(handle.url).header("Range", range).build()
                    client.newCall(req).execute().use { resp ->
                        assertEquals(206, resp.code)
                        assertEquals(expectedContentRange, resp.header("Content-Range"))
                        assertEquals(expectedBody, resp.body?.string())
                    }
                } finally {
                    handle.release()
                }
            }
        } finally {
            server.stopAndWait()
        }
    }

    @Test
    fun boundedReadsAndHead() = runBlocking {
        val server = MediaByteStreamServer()
        val client = OkHttpClient()
        try {
            val payload = "0123456789a".toByteArray(Charsets.UTF_8)
            val source = DomainByteRangeSource(payload)
            val handle = server.register(source, "feature.mkv")
            try {
                val headReq = Request.Builder().url(handle.url).head().build()
                client.newCall(headReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("bytes", resp.header("Accept-Ranges"))
                    assertNull(resp.header("Content-Length"))
                    assertTrue(source.requestedRanges.isEmpty())
                }
                val getReq = Request.Builder().url(handle.url).get().build()
                client.newCall(getReq).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("11", resp.header("Content-Length"))
                    assertArrayEquals(payload, resp.body?.bytes())
                    assertTrue(source.requestedRanges.isNotEmpty())
                    assertTrue(source.requestedRanges.all { !it.isEmpty() && it.first >= 0L && it.last < payload.size.toLong() })
                }
            } finally {
                handle.release()
            }
        } finally {
            server.stopAndWait()
        }
    }

    @Test
    fun successiveRequestsReuseConnection() = runBlocking {
        val server = MediaByteStreamServer()
        val client = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(1, 5, TimeUnit.MINUTES))
            .build()
        val handle = server.register(DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8)), "feature.mp4")
        try {
            for (bounds in listOf("bytes=0-1", "bytes=2-3")) {
                val req = Request.Builder().url(handle.url).header("Range", bounds).build()
                client.newCall(req).execute().use { resp ->
                    assertEquals(206, resp.code)
                    resp.body?.bytes()
                }
            }
            val stats = server.snapshot()
            assertEquals(2, stats.requestCount)
            assertEquals(1, stats.acceptedConnectionCount)
        } finally {
            handle.release()
            client.connectionPool.evictAll()
            server.stopAndWait()
        }
    }

    @Test
    fun unknownLengthBehavior() = runBlocking {
        val server = MediaByteStreamServer(readChunkSize = 4)
        val client = OkHttpClient()
        try {
            val liveSource = DomainByteRangeSource(
                data = "0123456789".toByteArray(Charsets.UTF_8),
                announcedLength = null,
                supportsSeeking = false,
                isLive = true,
                readReportsLength = false
            )
            val liveHandle = server.register(liveSource, "live.mkv")
            try {
                client.newCall(Request.Builder().url(liveHandle.url).get().build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("none", resp.header("Accept-Ranges"))
                    assertNull(resp.header("Content-Length"))
                    assertEquals("0123456789", resp.body?.string())
                }
                val rangesBeforeSeek = liveSource.requestedRanges.toList()
                client.newCall(Request.Builder().url(liveHandle.url).header("Range", "bytes=7-").build()).execute().use { resp ->
                    assertEquals(416, resp.code)
                }
                assertEquals(rangesBeforeSeek, liveSource.requestedRanges.toList())

                client.newCall(Request.Builder().url(liveHandle.url).header("Range", "bytes=0-").build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    assertEquals("none", resp.header("Accept-Ranges"))
                    assertEquals("0123456789", resp.body?.string())
                }
            } finally {
                liveHandle.release()
            }

            val seekableSource = DomainByteRangeSource(
                data = "0123456789".toByteArray(Charsets.UTF_8),
                announcedLength = null,
                supportsSeeking = true,
                isLive = false,
                readReportsLength = true
            )
            val seekableHandle = server.register(seekableSource, "feature.mkv")
            try {
                client.newCall(Request.Builder().url(seekableHandle.url).header("Range", "bytes=3-6").build()).execute().use { resp ->
                    assertEquals(206, resp.code)
                    assertEquals("bytes 3-6/10", resp.header("Content-Range"))
                    assertEquals("3456", resp.body?.string())
                }
                assertEquals(listOf(3L..6L), seekableSource.requestedRanges.toList())
            } finally {
                seekableHandle.release()
            }
        } finally {
            server.stopAndWait()
        }
    }

    @Test
    fun containerIndexCacheReusesRevisionBytes() = runBlocking {
        val server = MediaByteStreamServer()
        val client = OkHttpClient()
        try {
            val revision = LibraryContentRevision.remote(UUID.randomUUID().toString(), 10L)
            val firstSource = DomainByteRangeSource("0123456789".toByteArray(Charsets.UTF_8))
            val firstHandle = server.register(firstSource, "feature.mkv")
            firstHandle.useContainerIndex(revision)
            val firstData = client.newCall(Request.Builder().url(firstHandle.url).header("Range", "bytes=0-3").build()).execute().use {
                it.body?.string()
            }
            firstHandle.finishContainerIndex()
            firstHandle.release()

            val secondSource = DomainByteRangeSource("abcdefghij".toByteArray(Charsets.UTF_8))
            val secondHandle = server.register(secondSource, "feature.mkv")
            try {
                secondHandle.useContainerIndex(revision)
                val secondData = client.newCall(Request.Builder().url(secondHandle.url).header("Range", "bytes=0-3").build()).execute().use {
                    it.body?.string()
                }
                assertEquals("0123", firstData)
                assertEquals(firstData, secondData)
                assertTrue(firstSource.requestedRanges.isNotEmpty())
                assertTrue(secondSource.requestedRanges.isEmpty())
            } finally {
                secondHandle.release()
            }
        } finally {
            server.stopAndWait()
        }
    }

    @Test
    fun stopCancelsInFlightRead() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val cancelled = AtomicBoolean(false)
        val source = DomainByteRangeSource(ByteArray(1_024)) { range ->
            started.complete(Unit)
            try {
                delay(30_000L)
                MediaByteRangeRead(ByteArray((range.last - range.first + 1L).toInt()), 1_024L, true)
            } catch (err: Throwable) {
                cancelled.set(true)
                throw err
            }
        }
        val server = MediaByteStreamServer()
        val handle = server.register(source, "feature.mkv")
        val client = OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()
        val reqJob = async(Dispatchers.IO) {
            runCatching { client.newCall(Request.Builder().url(handle.url).get().build()).execute().use { it.body?.bytes() } }
        }
        started.await()
        server.stopAndWait()
        reqJob.await()
        assertTrue(cancelled.get())
    }

    @Test
    fun singlePassDirectoryListing() = runBlocking {
        val modified = 1_794_693_600L
        val connection = StubSmbConnection(
            shares = listOf(SmbShareInfo("Media"), SmbShareInfo("IPC$"), SmbShareInfo("Archive")),
            itemsByPath = mapOf(
                "/Movies" to listOf(
                    SmbDirectoryItem(".", true, 0L, modified),
                    SmbDirectoryItem("..", true, 0L, modified),
                    SmbDirectoryItem("Season 1", true, 0L, modified),
                    SmbDirectoryItem("Feature.mkv", false, 4_096L, modified),
                    SmbDirectoryItem("notes.txt", false, 128L, modified)
                )
            )
        )
        val ownerId = UUID.randomUUID().toString()
        val adapter = SmbDataSourceAdapter(sourceId = ownerId, connectionFactory = { connection })
        adapter.connect(RemoteConnectionInfo.remote(FileSourceKind.SMB, "smb://nas.local:445", username = "viewer"))
        assertEquals(1, connection.listSharesCallCount.get())

        val rootListing = adapter.listDirectorySinglePass("/")
        assertEquals(1, connection.listSharesCallCount.get())
        assertTrue(rootListing.files.isEmpty())
        assertEquals(listOf("Archive", "Media"), rootListing.folders.map { it.name })

        val movieListing = adapter.listDirectorySinglePass("/Media/Movies")
        assertEquals(1, connection.directoryItemsCallCount.get())
        assertEquals(listOf("Feature.mkv"), movieListing.files.map { it.name })
        assertEquals(4_096L, movieListing.files.first().sizeBytes)
        assertEquals(listOf("Season 1"), movieListing.folders.map { it.name })
        assertEquals(modified, movieListing.folders.first().modifiedEpochSecNullable)
        assertEquals(ownerId, movieListing.folders.first().sourceId)

        val separateFiles = adapter.listContents("/Media/Movies")
        val separateFolders = adapter.listFolders("/Media/Movies")
        assertEquals(3, connection.directoryItemsCallCount.get())
        assertEquals(movieListing.files.map { it.name }, separateFiles.map { it.name })
        assertEquals(movieListing.files.map { it.sizeBytes }, separateFiles.map { it.sizeBytes })
        assertEquals(movieListing.folders, separateFolders)
    }
}
