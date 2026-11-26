package com.xiongzhipeng.enchron.designsystem

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ArtworkStoreTest {
    @Test
    fun selectsPngForAlphaAndJpegForOpaqueArtwork() {
        assertEquals(ArtworkDiskFormat.PNG, ArtworkEncodingSelector.chooseFormat(hasAlpha = true))
        assertEquals(ArtworkDiskFormat.JPEG, ArtworkEncodingSelector.chooseFormat(hasAlpha = false))
    }

    @Test
    fun persistsAndEvictsArtworkByAlphaAwareFormat() {
        val dir = Files.createTempDirectory("enchron_art").toFile()
        val store = ArtworkStore(dir, maxMemoryEntries = 2, maxDiskBytes = 1024L * 1024L)
        val alphaBytes = byteArrayOf(1, 2, 3, 4)
        val opaqueBytes = byteArrayOf(5, 6, 7, 8)

        store.putRaw("emby:logo:1", alphaBytes, hasAlpha = true)
        store.putRaw("emby:poster:1", opaqueBytes, hasAlpha = false)

        assertEquals(ArtworkDiskFormat.PNG, store.diskFormatForKey("emby:logo:1"))
        assertEquals(ArtworkDiskFormat.JPEG, store.diskFormatForKey("emby:poster:1"))
        assertArrayEquals(alphaBytes, store.getBytes("emby:logo:1"))
        assertArrayEquals(opaqueBytes, store.getBytes("emby:poster:1"))
        assertTrue(store.totalDiskBytes() >= 8L)
        assertNotEquals(ArtworkEncodingSelector.cacheKeyFor("a"), ArtworkEncodingSelector.cacheKeyFor("b"))

        store.clear()
        assertNull(store.getBytes("emby:logo:1"))
        assertEquals(0L, store.totalDiskBytes())
        dir.deleteRecursively()
    }
}
