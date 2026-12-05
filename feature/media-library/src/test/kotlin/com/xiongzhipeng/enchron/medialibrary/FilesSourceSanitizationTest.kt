package com.xiongzhipeng.enchron.medialibrary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FilesSourceSanitizationTest {
    private fun sourcesFile(contents: String): File {
        val dir = Files.createTempDirectory("enchron_file_sources").toFile()
        return File(dir, "file_sources.json").also { it.writeText(contents) }
    }

    @Test
    fun loadDropsDirectoryDerivedSourcesAndPersistsTheCleanedList() {
        val file = sourcesFile(
            """
            [
              {"id":"local_2791","kind":"LOCAL_FOLDER","displayName":"Alarms","scheme":"file","host":"","port":0,"rootPath":"/storage/emulated/0/Alarms","shareName":"","username":""},
              {"id":"webdav_nas_443","kind":"WEBDAV","displayName":"NAS","scheme":"https","host":"127.0.0.1","port":1,"rootPath":"/dav/","shareName":"","username":""}
            ]
            """.trimIndent()
        )

        val controller = FilesBrowsingController(sourcesFile = file)

        assertEquals(listOf("webdav_nas_443"), controller.state.value.sources.map { it.id })
        val persisted = file.readText()
        assertTrue(persisted.contains("webdav_nas_443"))
        assertFalse(persisted.contains("Alarms"))
    }
}
