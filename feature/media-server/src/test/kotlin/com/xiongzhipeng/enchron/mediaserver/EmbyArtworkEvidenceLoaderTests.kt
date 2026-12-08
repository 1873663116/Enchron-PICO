package com.xiongzhipeng.enchron.mediaserver

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class EmbyArtworkEvidenceLoaderTests {
    private fun stubClient(handler: (okhttp3.Request) -> ByteArray): OkHttpClient {
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val bytes = handler(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(bytes.toResponseBody("image/jpeg".toMediaType()))
                    .build()
            }
            .build()
    }

    @Test
    fun plexArtwork() = runBlocking {
        val root = Files.createTempDirectory("artwork-plex").toFile()
        try {
            val payload = EmbyFixture.minimalJpegBytes(width = 4, height = 4)
            val loader = MediaServerArtworkEvidenceLoader(
                cache = MediaServerArtworkCache(root),
                httpClient = stubClient { payload }
            )
            val url = "http://example.test/library/metadata/21/thumb/100?X-Plex-Token=secret"
            val evidence = loader.load(
                MediaServerArtworkLoadRequest(
                    itemId = "21",
                    imageType = MediaServerImageType.PRIMARY,
                    imageTag = "/library/metadata/21/thumb/100",
                    url = url
                )
            )
            assertEquals(200, evidence.network.value?.statusCode)
            assertEquals("http://example.test/library/metadata/21/thumb/100", evidence.sanitizedRequestURL)
            assertEquals(4, evidence.persistedCache.value?.width)
            assertNotEquals(evidence.cacheKey, evidence.alternateTagCacheKey)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun prefetchAndDisplayShareOneCachePath() = runBlocking {
        for (prefix in listOf("", "/emby")) {
            val root = Files.createTempDirectory("artwork-share").toFile()
            try {
                val store = MediaServerArtworkCache(root)
                val payload = EmbyFixture.minimalJpegBytes(width = 4, height = 4)
                val requestCount = AtomicInteger(0)
                val loader = MediaServerArtworkEvidenceLoader(
                    cache = store,
                    httpClient = stubClient {
                        requestCount.incrementAndGet()
                        payload
                    }
                )
                val url = "http://example.test$prefix/Items/episode/Images/Primary?api_key=secret&Tag=tag-a&MaxWidth=420"
                val request = MediaServerArtworkLoadRequest(
                    itemId = "episode",
                    imageType = MediaServerImageType.PRIMARY,
                    imageTag = "tag-a",
                    url = url
                )
                val first = loader.load(request)
                val cacheKey = MediaServerArtworkKey.forRemoteImageUrl(url)
                val alternateKey = MediaServerArtworkKey.forRemoteImageUrl(
                    "http://example.test$prefix/Items/episode/Images/Primary?api_key=secret&Tag=tag-a-alternate&MaxWidth=420"
                )
                val displayed = store.image(cacheKey)
                val second = loader.load(request)

                assertEquals(false, first.cacheHit.value)
                assertEquals(200, first.network.value?.statusCode)
                assertTrue(first.network.value?.responseDigest?.startsWith("sha256:") == true)
                assertEquals(cacheKey.storageKey, first.persistedCache.value?.artworkKey)
                assertEquals(0, first.loopbackHitCount.value)
                assertEquals("http://example.test$prefix/Items/episode/Images/Primary?Tag=tag-a&MaxWidth=420", first.sanitizedRequestURL)
                assertEquals(cacheKey.storageKey, first.cacheKey)
                assertEquals(alternateKey.storageKey, first.alternateTagCacheKey)
                assertNotEquals(first.cacheKey, first.alternateTagCacheKey)
                assertNotNull(displayed)
                assertEquals(true, second.cacheHit.value)
                assertEquals(MediaServerObservation.Status.NOT_APPLICABLE, second.network.status)
                assertEquals(cacheKey.storageKey, second.persistedCache.value?.artworkKey)
                assertEquals(first.alternateTagCacheKey, second.alternateTagCacheKey)
                assertEquals(MediaServerObservation.Status.NOT_APPLICABLE, second.loopbackHitCount.status)
                assertEquals(1, requestCount.get())
                assertFalse(first.sanitizedRequestURL?.contains("secret") == true)
            } finally {
                root.deleteRecursively()
            }
        }
    }

    @Test
    fun artworkStoreBoundedCacheAndEagerDecode() = runBlocking {
        val root = Files.createTempDirectory("artwork-store").toFile()
        try {
            val store = MediaServerArtworkCache(root)
            assertEquals(64 * 1024 * 1024, store.memoryTotalCostLimit)

            val rawJpeg = EmbyFixture.minimalJpegBytes(width = 16, height = 16)
            val decoded = ArtworkImageCodec.decode(rawJpeg)
            assertNotNull(decoded)
            val jpegKey = MediaServerArtworkKey.forNamespace("test", "raw-jpeg")
            store.store(decoded!!, rawJpeg, jpegKey)
            val storedJpeg = store.storedIdentity(jpegKey)
            assertEquals(rawJpeg.size, storedJpeg?.bytes)

            val freshStore = MediaServerArtworkCache(root)
            val eagerFull = freshStore.loadImage(jpegKey)
            assertNotNull(eagerFull)
            assertEquals(16, eagerFull?.width)
            assertEquals(16, eagerFull?.height)
            assertTrue(eagerFull!!.rawBytes.isNotEmpty())

            val thumb = freshStore.image(jpegKey, maxPixelSize = 8)
            assertNotNull(thumb)
            assertTrue(maxOf(thumb!!.width, thumb.height) <= 8)

            val rawPng = EmbyFixture.minimalPngBytes(width = 8, height = 8, withAlpha = true)
            val decodedPng = ArtworkImageCodec.decode(rawPng)
            assertNotNull(decodedPng)
            val pngKey = MediaServerArtworkKey.forNamespace("test", "raw-png-alpha")
            store.store(decodedPng!!, rawPng, pngKey)
            val storedPng = store.storedIdentity(pngKey)
            assertEquals(rawPng.size, storedPng?.bytes)
            val restoredPng = freshStore.image(pngKey)
            assertNotNull(restoredPng)
            assertTrue(MediaServerArtworkCache.carriesAlpha(restoredPng!!))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun artworkImageLoaderDeduplicatesAndCachesDiskHits() = runBlocking {
        val root = Files.createTempDirectory("artwork-loader").toFile()
        try {
            val store = MediaServerArtworkCache(root)
            val payload = EmbyFixture.minimalJpegBytes(width = 8, height = 8)
            val requestCount = AtomicInteger(0)
            val providerCount = AtomicInteger(0)
            val httpClient = stubClient {
                requestCount.incrementAndGet()
                Thread.sleep(40L)
                payload
            }
            val loader = MediaServerArtworkImageLoader(
                httpClient = httpClient,
                imageProvider = { url ->
                    providerCount.incrementAndGet()
                    store.image(MediaServerArtworkKey.forRemoteImageUrl(url))
                },
                imageStorer = { url, img ->
                    store.store(img, img.rawBytes, MediaServerArtworkKey.forRemoteImageUrl(url))
                }
            )

            val url = "http://example.test/Items/coalesce/Images/Primary?Tag=v1"
            val images = (0 until 6).map { async { loader.image(url) } }.awaitAll()
            assertEquals(6, images.size)
            assertEquals(1, requestCount.get())
            assertEquals(payload.size, store.storedIdentity(MediaServerArtworkKey.forRemoteImageUrl(url))?.bytes)

            loader.clearCache()
            val beforeDiskHit = providerCount.get()
            val fromDisk = loader.image(url)
            val fromDecodedCache = loader.image(url)
            assertEquals(8, fromDisk.width)
            assertEquals(8, fromDecodedCache.width)
            assertEquals(beforeDiskHit + 1, providerCount.get())
            assertEquals(1, requestCount.get())
        } finally {
            root.deleteRecursively()
        }
    }
}
