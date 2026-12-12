package com.xiongzhipeng.enchron.mediasource

import org.junit.Assert.assertArrayEquals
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
import java.util.concurrent.CopyOnWriteArrayList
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

    @Test
    fun containerIndexMediaByteSourceCoalescesAndServesMultiChunkAndTailReadsWithoutNetwork() {
        val root = Files.createTempDirectory("enchron_cidx_byte_source").toFile()
        try {
            val cache = ContainerIndexCache(root)
            val totalSize = 4 * 1_024 * 1_024
            val payload = ByteArray(totalSize) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
            val tailOffset = (totalSize - 65_536).toLong()

            fun makeCountingSource(readsOut: MutableList<LongRange>): MediaByteSource {
                return object : MediaByteSource {
                    override val identifier: String = "webdav:test/movie.mp4"
                    override val declaredLength: Long = totalSize.toLong()
                    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                        if (offset < 0L || length <= 0) return -1
                        if (offset >= totalSize.toLong()) return 0
                        val count = minOf(length.toLong(), totalSize.toLong() - offset).toInt()
                        readsOut.add(offset until (offset + count.toLong()))
                        System.arraycopy(payload, offset.toInt(), buffer, bufferOffset, count)
                        return count
                    }
                    override fun cancel() = Unit
                    override fun close() = Unit
                }
            }

            val revision = ContentRevision.remote("etag-v1", totalSize.toLong())
            val coldReads = CopyOnWriteArrayList<LongRange>()
            ContainerIndexMediaByteSource(makeCountingSource(coldReads), cache, revision).use { cold ->
                val chunkA = ByteArray(16_384)
                assertEquals(16_384, cold.readAt(0L, chunkA, 0, chunkA.size))
                assertArrayEquals(payload.copyOfRange(0, 16_384), chunkA)

                val chunkB = ByteArray(16_384)
                assertEquals(16_384, cold.readAt(16_384L, chunkB, 0, chunkB.size))
                assertArrayEquals(payload.copyOfRange(16_384, 32_768), chunkB)

                val chunkOverlap = ByteArray(32_768)
                assertEquals(32_768, cold.readAt(8_192L, chunkOverlap, 0, chunkOverlap.size))
                assertArrayEquals(payload.copyOfRange(8_192, 40_960), chunkOverlap)

                val tailBuf = ByteArray(262_144)
                val tailRead = cold.readAt(tailOffset, tailBuf, 0, tailBuf.size)
                assertEquals(65_536, tailRead)
                assertArrayEquals(payload.copyOfRange(tailOffset.toInt(), totalSize), tailBuf.copyOfRange(0, tailRead))

                cold.finishContainerIndexOpen()

                val midBuf = ByteArray(32_768)
                assertEquals(32_768, cold.readAt(1_048_576L, midBuf, 0, midBuf.size))
                assertArrayEquals(payload.copyOfRange(1_048_576, 1_048_576 + 32_768), midBuf)
            }

            val snap = cache.debugSnapshot()
            assertEquals(ContainerIndexDebugSnapshot.SCHEMA_VALUE, snap.schema)
            assertEquals(1, snap.entryCount)
            val entry = snap.entries[0]
            assertEquals(0, entry.invalidFileCount)
            assertEquals(totalSize.toLong(), entry.contentLength)
            assertEquals(
                listOf(
                    ContainerIndexDebugRange(0L, 40_960L, 40_960L),
                    ContainerIndexDebugRange(tailOffset, totalSize.toLong(), 65_536L)
                ),
                entry.ranges
            )

            val warmReads = CopyOnWriteArrayList<LongRange>()
            ContainerIndexMediaByteSource(makeCountingSource(warmReads), cache, revision).use { warm ->
                val stitchedHeader = ByteArray(40_960)
                assertEquals(40_960, warm.readAt(0L, stitchedHeader, 0, stitchedHeader.size))
                assertArrayEquals(payload.copyOfRange(0, 40_960), stitchedHeader)

                val warmTail = ByteArray(262_144)
                val warmTailRead = warm.readAt(tailOffset, warmTail, 0, warmTail.size)
                assertEquals(65_536, warmTailRead)
                assertArrayEquals(payload.copyOfRange(tailOffset.toInt(), totalSize), warmTail.copyOfRange(0, warmTailRead))

                warm.finishContainerIndexOpen()
                assertTrue(warmReads.isEmpty())

                val midBuf = ByteArray(16_384)
                assertEquals(16_384, warm.readAt(1_048_576L, midBuf, 0, midBuf.size))
                assertEquals(listOf(1_048_576L until (1_048_576L + 16_384L)), warmReads.toList())
            }

            val discardedRev = ContentRevision.remote("etag-discard", totalSize.toLong())
            val discardedReads = CopyOnWriteArrayList<LongRange>()
            ContainerIndexMediaByteSource(makeCountingSource(discardedReads), cache, discardedRev).use { failedOpen ->
                val hdr = ByteArray(8_192)
                assertEquals(8_192, failedOpen.readAt(0L, hdr, 0, hdr.size))
                failedOpen.discardContainerIndexOpen()
            }
            assertEquals(1, cache.debugSnapshot().entryCount)

            val standaloneRev = ContentRevision.remote("etag-standalone-probe", totalSize.toLong())
            val standaloneReads = CopyOnWriteArrayList<LongRange>()
            ContainerIndexMediaByteSource(makeCountingSource(standaloneReads), cache, standaloneRev).use { probeOnly ->
                val hdr = ByteArray(8_192)
                assertEquals(8_192, probeOnly.readAt(0L, hdr, 0, hdr.size))
            }
            assertEquals(2, cache.debugSnapshot().entryCount)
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
