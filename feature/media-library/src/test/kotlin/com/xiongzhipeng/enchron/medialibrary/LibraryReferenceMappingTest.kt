package com.xiongzhipeng.enchron.medialibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class LibraryReferenceMappingTest {
    @Test
    fun documentReferenceMapsToContentUriAndLeavesPathEmpty() {
        val reference = newDocumentReference(
            name = "Episode 1.mkv",
            contentUri = DOCUMENT_URI,
            sizeBytes = 128L,
            modifiedEpochSec = 1_700_000_000L
        )

        val entry = reference.asFileEntry(emptyList())

        assertEquals(DOCUMENT_URI, entry.contentUri)
        assertEquals("", entry.path)
        assertEquals(reference.name, entry.name)
        assertEquals(128L, entry.sizeBytes)
        assertEquals(FileSourceKind.LOCAL_FOLDER, entry.sourceKind)
        assertFalse(entry.isDirectory)
    }

    @Test
    fun pathReferenceMapsToPathAndLeavesContentUriEmpty() {
        val reference = MediaReference(
            id = "ref-film",
            name = "Film.mkv",
            sourceId = "smb_home",
            path = "Movies/Film.mkv"
        )

        val entry = reference.asFileEntry(
            listOf(FileSourceConfig(id = "smb_home", kind = FileSourceKind.SMB, displayName = "Home"))
        )

        assertEquals("Movies/Film.mkv", entry.path)
        assertNull(entry.contentUri)
        assertEquals(FileSourceKind.SMB, entry.sourceKind)
    }

    companion object {
        private const val DOCUMENT_URI =
            "content://com.android.externalstorage.documents/tree/primary%3AShows/document/primary%3AShows%2FEpisode%201.mkv"
    }
}
