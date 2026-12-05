package com.xiongzhipeng.enchron.medialibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafTreeScanTest {
    @Test
    fun scanMirrorsDirectoriesAndKeepsPlayableDocumentsOnly() {
        val documents = listOf(
            SafDocument(
                documentId = "primary:Shows/Season 1",
                contentUri = documentUri("primary:Shows/Season 1"),
                relativePath = "Season 1",
                displayName = "Season 1",
                mimeType = SafTreeScan.DIRECTORY_MIME_TYPE,
                sizeBytes = 0L,
                modifiedEpochSec = 0L,
                isDirectory = true
            ),
            SafDocument(
                documentId = "primary:Shows/Season 1/Episode 1.mkv",
                contentUri = documentUri("primary:Shows/Season 1/Episode 1.mkv"),
                relativePath = "Season 1/Episode 1.mkv",
                displayName = "Episode 1.mkv",
                mimeType = "video/x-matroska",
                sizeBytes = 4_096L,
                modifiedEpochSec = 1_700_000_000L,
                isDirectory = false
            ),
            SafDocument(
                documentId = "primary:Shows/Season 1/notes.txt",
                contentUri = documentUri("primary:Shows/Season 1/notes.txt"),
                relativePath = "Season 1/notes.txt",
                displayName = "notes.txt",
                mimeType = "text/plain",
                sizeBytes = 12L,
                modifiedEpochSec = 1_700_000_000L,
                isDirectory = false
            )
        )

        val scan = SafTreeScan.scan("content://tree/primary%3AShows", "Shows", documents)

        assertEquals("Shows", scan.name)
        assertEquals("content://tree/primary%3AShows", scan.sourceIdentity)
        assertEquals(listOf(ScannedDirectory(relativePath = "Season 1", name = "Season 1")), scan.directories)
        assertEquals(listOf("Season 1/Episode 1.mkv"), scan.files.map { it.relativePath })
        val episode = scan.files.single()
        assertEquals("Episode 1.mkv", episode.name)
        assertEquals(4_096L, episode.sizeBytes)
        assertEquals("mkv", episode.extension)
        assertEquals(documentUri("primary:Shows/Season 1/Episode 1.mkv"), episode.contentUri)
        assertEquals("", episode.path)
    }

    @Test
    fun scanAcceptsIsoDocumentsAsPlayable() {
        val documents = listOf(
            SafDocument(
                documentId = "primary:Movies/Disc.iso",
                contentUri = documentUri("primary:Movies/Disc.iso"),
                relativePath = "Disc.iso",
                displayName = "Disc.iso",
                mimeType = "application/octet-stream",
                sizeBytes = 1_024L,
                modifiedEpochSec = 0L,
                isDirectory = false
            )
        )

        val scan = SafTreeScan.scan("content://tree/primary%3AMovies", "Movies", documents)

        assertEquals(listOf("Disc.iso"), scan.files.map { it.name })
    }

    @Test
    fun rootNameFallsBackToTreeDocumentId() {
        assertEquals("Shows", SafTreeScan.rootName("Shows", "primary:Shows"))
        assertEquals("Shows", SafTreeScan.rootName("  ", "primary:Shows"))
        assertEquals(SafTreeScan.FALLBACK_ROOT_NAME, SafTreeScan.rootName(null, ""))
    }

    @Test
    fun localPathMapsPrimaryAndRemovableVolumes() {
        val authority = SafTreePaths.EXTERNAL_STORAGE_AUTHORITY

        assertEquals("/storage/emulated/0/Download", SafTreePaths.localPath(authority, "primary:Download", "/storage/emulated/0"))
        assertEquals("/storage/emulated/0", SafTreePaths.localPath(authority, "primary:", "/storage/emulated/0/"))
        assertEquals("/storage/1A2B-3C4D/Movies", SafTreePaths.localPath(authority, "1A2B-3C4D:Movies", "/storage/emulated/0"))
        assertEquals("/storage/emulated/0/Shows/Season 1", SafTreePaths.localPath(authority, "primary:Shows/Season 1", "/storage/emulated/0"))
    }

    @Test
    fun localPathRejectsForeignAuthoritiesAndDocuments() {
        assertNull(SafTreePaths.localPath("com.google.android.apps.docs.storage", "primary:Download", "/storage/emulated/0"))
        assertNull(SafTreePaths.localPath(SafTreePaths.EXTERNAL_STORAGE_AUTHORITY, "no-volume-separator", "/storage/emulated/0"))
        assertNull(SafTreePaths.localPath(SafTreePaths.EXTERNAL_STORAGE_AUTHORITY, ":Download", "/storage/emulated/0"))
    }

    @Test
    fun playableExtensionCheckMatchesLibraryExtensions() {
        assertTrue(SafTreeScan.isPlayable("Episode.MKV"))
        assertTrue(SafTreeScan.isPlayable("Disc.iso"))
        assertEquals(false, SafTreeScan.isPlayable("show.nfo"))
        assertEquals(false, SafTreeScan.isPlayable("no-extension"))
    }

    private fun documentUri(documentId: String): String {
        return "content://com.android.externalstorage.documents/tree/primary%3AShows/document/${documentId.replace(" ", "%20").replace("/", "%2F")}"
    }
}
