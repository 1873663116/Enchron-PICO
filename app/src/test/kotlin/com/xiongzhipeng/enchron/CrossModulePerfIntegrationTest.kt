package com.xiongzhipeng.enchron

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import com.xiongzhipeng.enchron.medialibrary.FileSourceConfig
import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.FilesBrowsingController
import com.xiongzhipeng.enchron.medialibrary.MediaFileEntry
import com.xiongzhipeng.enchron.mediasource.CertificatePinStore
import com.xiongzhipeng.enchron.mediasource.InMemoryCredentialStore
import com.xiongzhipeng.enchron.mediasource.ServerTrustPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

private class IntegrationTestContext(
    rootDir: File
) : ContextWrapper(null) {
    private val filesDirectory = File(rootDir, "files").apply { mkdirs() }
    private val cacheDirectory = File(rootDir, "cache").apply { mkdirs() }

    override fun getApplicationContext(): Context = this
    override fun getFilesDir(): File = filesDirectory
    override fun getCacheDir(): File = cacheDirectory
    override fun getContentResolver(): ContentResolver? = null
}

class CrossModulePerfIntegrationTest {

    @Test
    fun remoteWebDavPopulatesAndReusesContainerIndexWhileLocalFolderAndClearStayZero() {
        val tempRoot = Files.createTempDirectory("enchron_c03_integration").toFile()
        val totalSize = 4 * 1_024 * 1_024
        val mediaPayload = ByteArray(totalSize) { idx -> ((idx * 19 + 5) and 0xFF).toByte() }
        val tailThreshold = totalSize - 524_288
        val tailProbeOffset = (totalSize - 65_536).toLong()
        val recordedGetStarts = CopyOnWriteArrayList<Long>()

        val propfindXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\">" +
            "<D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "<D:response><D:href>/dav/movie.mp4</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>$totalSize</D:getcontentlength><D:getetag>\"rev-c03\"</D:getetag></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "</D:multistatus>"

        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.method) {
                    "PROPFIND" -> MockResponse()
                        .setResponseCode(207)
                        .setBody(propfindXml)
                    "HEAD" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Length", totalSize.toString())
                    "GET" -> {
                        val rangeHeader = request.getHeader("Range").orEmpty()
                        val bounds = rangeHeader.removePrefix("bytes=").split("-")
                        val start = bounds.getOrNull(0)?.toLongOrNull() ?: 0L
                        val reqEnd = bounds.getOrNull(1)?.toLongOrNull() ?: (totalSize - 1).toLong()
                        recordedGetStarts.add(start)
                        if (start >= totalSize.toLong()) {
                            MockResponse()
                                .setResponseCode(416)
                                .setHeader("Content-Range", "bytes */$totalSize")
                        } else {
                            val end = minOf(reqEnd, (totalSize - 1).toLong()).toInt()
                            val slice = mediaPayload.copyOfRange(start.toInt(), end + 1)
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Range", "bytes $start-$end/$totalSize")
                                .setBody(Buffer().write(slice))
                        }
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }
        server.start()
        try {
            val localDir = File(tempRoot, "local_media").apply { mkdirs() }
            val localClip = File(localDir, "local.mp4").apply { writeBytes(ByteArray(131_072) { (it and 0xFF).toByte() }) }

            val graph = EnchronAppGraph(
                appContext = IntegrationTestContext(tempRoot),
                deferStartupIo = true,
                autoPrewarmInBackground = false,
                mainDispatcher = Dispatchers.Unconfined
            )
            assertFalse(graph.containerIndexDir.exists())

            val localCfg = FileSourceConfig(
                id = "local-1",
                kind = FileSourceKind.LOCAL_FOLDER,
                displayName = "Local",
                rootPath = localDir.absolutePath
            )
            val localEntries = graph.filesController.addAndLoadSourceSync(localCfg, pathOverride = localDir.absolutePath)
            assertEquals(1, localEntries.size)
            val localSource = graph.filesController.openByteSourceFor(localEntries.first())
            assertNotNull(localSource)
            localSource!!.use { bs ->
                val buf = ByteArray(16_384)
                assertEquals(16_384, bs.readAt(0L, buf, 0, buf.size))
                assertEquals(16_384, bs.readAt(localClip.length() - 16_384L, buf, 0, buf.size))
                bs.finishContainerIndexOpen()
            }
            assertFalse(graph.containerIndexDir.exists())
            assertEquals(0L, graph.storageManager.report().containerIndexBytes)

            val davUri = server.url("/dav/").toUri()
            val davCfg = FileSourceConfig(
                id = "dav-c03",
                kind = FileSourceKind.WEBDAV,
                displayName = "WebDAV C03",
                scheme = davUri.scheme,
                host = davUri.host,
                port = davUri.port,
                rootPath = "/dav/",
                username = "enchron"
            )
            val listed = graph.filesController.addAndLoadSourceSync(davCfg, password = "secret")
            assertEquals(1, listed.size)

            val syntheticProbeEntry = MediaFileEntry(
                id = "dav-c03:/movie.mp4",
                sourceId = "dav-c03",
                sourceKind = FileSourceKind.WEBDAV,
                name = "movie.mp4",
                path = "/movie.mp4",
                isDirectory = false
            )

            recordedGetStarts.clear()
            val coldSource = graph.filesController.openByteSourceFor(syntheticProbeEntry)
            assertNotNull(coldSource)
            coldSource!!.use { bs ->
                val headBuf = ByteArray(65_536)
                assertEquals(65_536, bs.readAt(0L, headBuf, 0, headBuf.size))
                assertArrayEquals(mediaPayload.copyOfRange(0, 65_536), headBuf)

                val tailBuf = ByteArray(262_144)
                val tailRead = bs.readAt(tailProbeOffset, tailBuf, 0, tailBuf.size)
                assertEquals(65_536, tailRead)
                assertArrayEquals(mediaPayload.copyOfRange(tailProbeOffset.toInt(), totalSize), tailBuf.copyOfRange(0, tailRead))

                bs.finishContainerIndexOpen()

                val midBuf = ByteArray(32_768)
                assertEquals(32_768, bs.readAt(1_048_576L, midBuf, 0, midBuf.size))
            }

            assertTrue(recordedGetStarts.any { it >= tailThreshold.toLong() })
            val populatedReport = graph.storageManager.report()
            assertTrue(populatedReport.containerIndexBytes > 0L)
            assertEquals(1, graph.containerIndexCache.debugSnapshot().entryCount)

            recordedGetStarts.clear()
            val warmSource = graph.filesController.openByteSourceFor(syntheticProbeEntry)
            assertNotNull(warmSource)
            warmSource!!.use { bs ->
                val headBuf = ByteArray(65_536)
                assertEquals(65_536, bs.readAt(0L, headBuf, 0, headBuf.size))
                assertArrayEquals(mediaPayload.copyOfRange(0, 65_536), headBuf)

                val tailBuf = ByteArray(262_144)
                val tailRead = bs.readAt(tailProbeOffset, tailBuf, 0, tailBuf.size)
                assertEquals(65_536, tailRead)
                assertArrayEquals(mediaPayload.copyOfRange(tailProbeOffset.toInt(), totalSize), tailBuf.copyOfRange(0, tailRead))

                bs.finishContainerIndexOpen()
            }
            assertEquals(emptyList<Long>(), recordedGetStarts.filter { it >= tailThreshold.toLong() })
            assertTrue(recordedGetStarts.isEmpty())

            val clearedReport = graph.storageManager.clearContainerIndexCache()
            assertEquals(0L, clearedReport.containerIndexBytes)
            assertEquals(0, graph.containerIndexCache.debugSnapshot().entryCount)
        } finally {
            server.shutdown()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun userInitiatedWebDavHttpsConnectPromptsAndPinsWhileBackgroundStartupRejectsOutsideApprovalWindow() = runBlocking {
        val tempRoot = Files.createTempDirectory("enchron_c02_integration").toFile()
        val keystoreFile = File(tempRoot, "server.p12")
        val ksPassword = "changeit"
        val keytoolExit = ProcessBuilder(
            "keytool", "-genkeypair", "-alias", "server",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=localhost,O=EnchronTest",
            "-ext", "SAN=DNS:localhost,IP:127.0.0.1",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", ksPassword, "-keypass", ksPassword
        ).redirectErrorStream(true).start().waitFor()
        assertEquals(0, keytoolExit)

        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystoreFile).use { ks.load(it, ksPassword.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, ksPassword.toCharArray())
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(kmf.keyManagers, null, SecureRandom())

        val rootXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\">" +
            "<D:response><D:href>/dav/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "<D:response><D:href>/dav/sub/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "<D:response><D:href>/dav/episode.mkv</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>4096</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "</D:multistatus>"
        val subXml = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:multistatus xmlns:D=\"DAV:\">" +
            "<D:response><D:href>/dav/sub/</D:href><D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "<D:response><D:href>/dav/sub/nested.mp4</D:href><D:propstat><D:prop><D:resourcetype/><D:getcontentlength>2048</D:getcontentlength></D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>" +
            "</D:multistatus>"

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    request.method == "PROPFIND" && path.startsWith("/dav/sub") ->
                        MockResponse().setResponseCode(207).setBody(subXml)
                    request.method == "PROPFIND" ->
                        MockResponse().setResponseCode(207).setBody(rootXml)
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        try {
            val davUri = server.url("/dav/").toUri()
            val httpsCfg = FileSourceConfig(
                id = "webdav-tls",
                kind = FileSourceKind.WEBDAV,
                displayName = "TLS WebDAV",
                scheme = "https",
                host = davUri.host,
                port = davUri.port,
                rootPath = "/dav/",
                username = "enchron"
            )
            val sourcesFile = File(tempRoot, "file_sources.json")
            sourcesFile.writeText(
                Json.encodeToString(ListSerializer(FileSourceConfig.serializer()), listOf(httpsCfg)),
                Charsets.UTF_8
            )

            val approvalPrompts = AtomicInteger(0)
            val pinStore = CertificatePinStore(File(tempRoot, "pins.json"))
            val trustPolicy = ServerTrustPolicy(
                pinStore = pinStore,
                systemTrustManager = null,
                onApprovalRequested = { _, _ ->
                    approvalPrompts.incrementAndGet()
                    true
                }
            )
            val controller = FilesBrowsingController(
                credentialStore = InMemoryCredentialStore(),
                trustPolicy = trustPolicy,
                sourcesFile = sourcesFile
            )

            suspend fun awaitSettled() {
                var waitedMs = 0L
                while (waitedMs < 5_000L) {
                    val st = controller.state.value
                    if (st.currentLevelHasSettled && !st.isLoading) return
                    delay(15L)
                    waitedMs += 15L
                }
            }

            awaitSettled()
            assertEquals(0, approvalPrompts.get())
            assertTrue(pinStore.allPins().isEmpty())
            assertTrue(controller.state.value.entries.isEmpty())
            assertNotNull(controller.state.value.errorMessage)

            controller.reloadPersistedSources()
            awaitSettled()
            assertEquals(0, approvalPrompts.get())
            assertTrue(pinStore.allPins().isEmpty())
            assertNotNull(controller.state.value.errorMessage)

            controller.addSource(
                config = httpsCfg,
                password = "secret",
                userInitiatedApproval = true,
                select = true
            )
            awaitSettled()
            assertEquals(1, approvalPrompts.get())
            assertEquals(1, pinStore.allPins().size)
            assertNull(controller.state.value.errorMessage)
            assertEquals(2, controller.state.value.entries.size)
            assertFalse(trustPolicy.isInsideApprovalWindow)

            val subFolder = controller.state.value.folders.first { it.name == "sub" }
            controller.openDirectory(subFolder)
            awaitSettled()
            assertEquals(1, approvalPrompts.get())
            assertNull(controller.state.value.errorMessage)
            assertEquals(listOf("nested.mp4"), controller.state.value.files.map { it.name })
        } finally {
            server.shutdown()
            tempRoot.deleteRecursively()
        }
    }
}
