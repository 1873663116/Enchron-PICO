package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class MediaSourceDomainContractTests {
    @Test
    fun artworkStoreIdentityAndModificationStamps() {
        val root = Files.createTempDirectory("enchron_artwork_contract").toFile()
        try {
            val store = MediaArtworkStore(root)
            val key = ArtworkKey.media(MediaIdentity.localPathFallback("/regression/artwork.mkv").storageKey)
            assertNull(store.fileUrl(key))

            val image = makeTestImage(fillWidth = 4, r = 51, g = 102, b = 204, a = 255)
            val current = store.debugEncodedIdentity(image, key)
            store.store(image, key)
            val stored = store.debugStoredIdentity(key)
            assertNotNull(stored)
            assertEquals(current, stored)
            assertEquals(key.debugStorageKey, current.artworkKey)
            assertEquals(4, current.width)
            assertEquals(4, current.height)
            assertTrue(current.bytes > 0)

            val populated = store.debugSnapshot()
            assertEquals(ArtworkStoreDebugSnapshot.SCHEMA_VALUE, populated.schema)
            assertEquals(1, populated.entryCount)
            assertEquals(0, populated.invalidFileCount)
            assertEquals(stored!!.bytes.toLong(), populated.totalBytes)
            assertEquals(
                listOf(
                    ArtworkStoreDebugEntry(
                        artworkKey = key.debugStorageKey,
                        digest = stored.digest,
                        bytes = stored.bytes.toLong(),
                        hasValidStorageName = true
                    )
                ),
                populated.entries
            )

            val firstUrl = store.fileUrl(key)
            assertNotNull(firstUrl)
            assertEquals("file", firstUrl!!.scheme)
            val file = File(firstUrl.path)
            assertTrue(file.exists())
            val firstStamp = firstUrl.fragment?.toLongOrNull()
            assertNotNull(firstStamp)
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val secondUrl = store.fileUrl(key)
            assertNotNull(secondUrl)
            assertEquals(firstUrl.path, secondUrl!!.path)
            assertEquals("1700000000000", secondUrl.fragment)
            assertNotEquals(firstStamp, secondUrl.fragment?.toLongOrNull())

            store.clear()
            val empty = store.debugSnapshot()
            assertEquals(populated.storeIdentity, empty.storeIdentity)
            assertEquals(0, empty.entryCount)
            assertTrue(empty.entries.isEmpty())
            assertEquals(0L, empty.totalBytes)
            assertNotEquals(populated.digest, empty.digest)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun containerIndexDebugSnapshotBindsExactRevisionFiles() {
        val root = Files.createTempDirectory("enchron_cidx_contract").toFile()
        try {
            val cache = ContainerIndexCache(root)
            val revisionKey = "a".repeat(64)
            val revisionRoot = File(root, revisionKey)
            revisionRoot.mkdirs()
            File(revisionRoot, "0-3.bin").writeBytes("abc".toByteArray(Charsets.UTF_8))
            File(revisionRoot, "length.txt").writeBytes("3".toByteArray(Charsets.UTF_8))

            val populated = cache.debugSnapshot()
            assertEquals(ContainerIndexDebugSnapshot.SCHEMA_VALUE, populated.schema)
            assertEquals(1, populated.entryCount)
            assertEquals(1, populated.entries.size)
            val entry = populated.entries[0]
            assertEquals("sha256:$revisionKey", entry.contentRevision)
            assertEquals(4L, entry.bytes)
            assertEquals(3L, entry.contentLength)
            assertEquals(listOf(ContainerIndexDebugRange(0L, 3L, 3L)), entry.ranges)
            assertEquals(0, entry.invalidFileCount)
            assertTrue(entry.digest.startsWith("sha256:"))
            assertTrue(populated.digest.startsWith("sha256:"))

            cache.clear()
            val empty = cache.debugSnapshot()
            assertEquals(populated.cacheIdentity, empty.cacheIdentity)
            assertEquals(0, empty.entryCount)
            assertTrue(empty.entries.isEmpty())
            assertEquals(0L, empty.totalBytes)
            assertNotEquals(populated.digest, empty.digest)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun orderingLeaseAndAlphaArtwork() {
        val collection = listOf("Episode 10", "Episode 2", "Episode 01").mapIndexed { idx, name ->
            Pair(name, UUID.fromString("00000000-0000-0000-0000-00000000000$idx"))
        }
        val ordered = collection.sortedWith { a, b ->
            when {
                NaturalMediaNameOrder.lessThan(a.first, a.second, b.first, b.second) -> -1
                NaturalMediaNameOrder.lessThan(b.first, b.second, a.first, a.second) -> 1
                else -> 0
            }
        }
        assertEquals(listOf("Episode 01", "Episode 2", "Episode 10"), ordered.map { it.first })

        val releases = AtomicInteger(0)
        val lease = MediaAccessLease { releases.incrementAndGet() }
        lease.release()
        lease.release()
        assertEquals(1, releases.get())

        val root = Files.createTempDirectory("enchron_alpha_artwork").toFile()
        try {
            val store = MediaArtworkStore(root)
            val key = ArtworkKey.remoteImage(URI("https://emby.test/Items/1/Images/Logo"))
            val image = makeTestImage(fillWidth = 2, r = 255, g = 255, b = 255, a = 255)
            assertTrue(MediaArtworkStore.carriesAlpha(image))
            store.store(image, key)
            val freshStore = MediaArtworkStore(root)
            val restored = freshStore.image(key)
            assertNotNull(restored)
            assertTrue(MediaArtworkStore.carriesAlpha(restored!!))
            assertEquals(255, restored.rgba[3].toInt() and 0xFF)
            assertEquals(0, restored.rgba[3 * 4 + 3].toInt() and 0xFF)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun makeTestImage(fillWidth: Int, r: Int, g: Int, b: Int, a: Int): RawArtworkImage {
        val width = 4
        val height = 4
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until fillWidth) {
                val idx = (y * width + x) * 4
                rgba[idx] = r.toByte()
                rgba[idx + 1] = g.toByte()
                rgba[idx + 2] = b.toByte()
                rgba[idx + 3] = a.toByte()
            }
        }
        return RawArtworkImage(width = width, height = height, rgba = rgba, hasAlpha = true)
    }
}
