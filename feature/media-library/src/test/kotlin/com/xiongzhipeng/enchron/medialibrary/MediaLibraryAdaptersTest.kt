package com.xiongzhipeng.enchron.medialibrary

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MediaLibraryAdaptersTest {
    @Test
    fun detectsBluRayDirectoriesAndIsoImages() {
        val dir = Files.createTempDirectory("enchron_bd").toFile()
        val bdmv = File(dir, "BDMV").apply { mkdirs() }
        File(bdmv, "index.bdmv").writeBytes(byteArrayOf(0x49, 0x4E, 0x44, 0x58))
        assertTrue(BluRayLibraryDetector.isBluRayDirectory(dir))
        assertTrue(BluRayLibraryDetector.isBluRayIsoName("Sintel-Bluray.ISO"))
        assertFalse(BluRayLibraryDetector.isBluRayIsoName("movie.mkv"))
        dir.deleteRecursively()
    }

    @Test
    fun localAdapterDiscoversSidecarSubtitlesAndSortsNaturally() {
        val dir = Files.createTempDirectory("enchron_local").toFile()
        File(dir, "Episode 10.mkv").writeBytes(ByteArray(32))
        File(dir, "Episode 2.mkv").writeBytes(ByteArray(64))
        File(dir, "Episode 2.ass").writeText("[Script Info]\n")
        File(dir, "Extras").mkdirs()

        val adapter = LocalFileDataSourceAdapter("local-1")
        val raw = adapter.listDirectory(dir.absolutePath)
        val sorted = MediaFileEntrySorter.sort(raw, FileSortKey.NAME)
        assertEquals("Extras", sorted[0].name)
        assertTrue(sorted[0].isDirectory)
        assertEquals("Episode 2.ass", sorted[1].name)
        assertEquals("Episode 2.mkv", sorted[2].name)
        assertEquals(1, sorted[2].sidecarSubtitles.size)
        assertEquals("Episode 10.mkv", sorted[3].name)

        val folderOnly = listOf(sorted[0])
        assertFalse(FileSortKey.SIZE in MediaFileEntrySorter.availableSortKeys(folderOnly))
        assertTrue(FileSortKey.SIZE in MediaFileEntrySorter.availableSortKeys(sorted))
        dir.deleteRecursively()
    }

    @Test
    fun webDavAdapterPreservesTrailingSlashAndParsesPropfindXml() {
        val requestedPaths = mutableListOf<String>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestedPaths.add(request.path.orEmpty())
                val xml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                      <D:response>
                        <D:href>/dav/Movies/</D:href>
                        <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/Movies/SubFolder/</D:href>
                        <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/dav/Movies/Clip%201.mkv</D:href>
                        <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>4096</D:getcontentlength></D:prop></D:propstat>
                      </D:response>
                    </D:multistatus>
                """.trimIndent()
                return MockResponse().setResponseCode(207).setBody(xml)
            }
        }
        server.start()
        try {
            val adapter = WebDavDataSourceAdapter(
                sourceId = "dav-1",
                baseUrl = server.url("/dav").toString(),
                customClient = OkHttpClient()
            )
            val entries = adapter.listDirectory("Movies")
            assertEquals("/dav/Movies/", requestedPaths.first())
            assertEquals(2, entries.size)
            assertTrue(entries.any { it.name == "SubFolder" && it.isDirectory })
            assertTrue(entries.any { it.name == "Clip 1.mkv" && !it.isDirectory && it.sizeBytes == 4096L })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun webDav404ThrowsAndReportsSourceErrorAndHealthySyncPopulatesEntries() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path?.startsWith("/missing") == true) {
                    return MockResponse().setResponseCode(404).setBody("Not Found")
                }
                val xml = """
                    <?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                      <D:response>
                        <D:href>/ok/</D:href>
                        <D:propstat><D:prop><D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat>
                      </D:response>
                      <D:response>
                        <D:href>/ok/sample.mp4</D:href>
                        <D:propstat><D:prop><D:resourcetype/><D:getcontentlength>1024</D:getcontentlength></D:prop></D:propstat>
                      </D:response>
                    </D:multistatus>
                """.trimIndent()
                return MockResponse().setResponseCode(207).setBody(xml)
            }
        }
        server.start()
        try {
            val reportedErrors = mutableListOf<String>()
            val controller = FilesBrowsingController(
                onSourceError = { title, err -> reportedErrors.add("$title:${err.message}") }
            )
            val missingCfg = FileSourceConfig(
                id = "dav-404",
                kind = FileSourceKind.WEBDAV,
                displayName = "Missing DAV",
                scheme = "http",
                host = server.hostName,
                port = server.port,
                rootPath = "/missing/"
            )
            var threw = false
            try {
                controller.addAndLoadSourceSync(missingCfg)
            } catch (_: Exception) {
                threw = true
            }
            assertTrue(threw)
            assertEquals(1, reportedErrors.size)
            assertTrue(reportedErrors.first().contains("404"))
            assertEquals(0, controller.state.value.entries.size)

            val okCfg = FileSourceConfig(
                id = "dav-ok",
                kind = FileSourceKind.WEBDAV,
                displayName = "Healthy DAV",
                scheme = "http",
                host = server.hostName,
                port = server.port,
                rootPath = "/ok/"
            )
            val entries = controller.addAndLoadSourceSync(okCfg)
            assertEquals(1, entries.size)
            assertEquals(1, controller.state.value.entries.size)
            assertEquals("sample.mp4", controller.state.value.entries.first().name)
        } finally {
            server.shutdown()
        }
    }
}
