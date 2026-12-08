package com.xiongzhipeng.enchron.medialibrary

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MediaLibraryGoldenVectorsTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun loadVectors(): JsonObject {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(6) {
            val candidate = File(dir, "config/upstream/vectors/media-library.json")
            if (candidate.isFile) {
                return json.parseToJsonElement(candidate.readText(Charsets.UTF_8)).jsonObject
            }
            dir = dir.parentFile ?: return@repeat
        }
        error("Missing config/upstream/vectors/media-library.json")
    }

    @Test
    fun goldenVectorsValidateSchemaFolderNamingSortingPathsWebDavSmbAndBluRay() {
        val doc = loadVectors()
        assertEquals("enchron-pico.golden-vectors@1", doc["schema"]!!.jsonPrimitive.content)
        assertEquals("media-library", doc["suite"]!!.jsonPrimitive.content)

        for (item in doc["folderNaming"]!!.jsonArray) {
            val obj = item.jsonObject
            var snapshot = LibrarySnapshot()
            for (sibling in obj["existingSiblings"]!!.jsonArray) {
                snapshot = (snapshot.createFolder(sibling.jsonPrimitive.content) as FolderCreation.Created).snapshot
            }
            val result = snapshot.createFolder(obj["input"]!!.jsonPrimitive.content)
            val expectedError = obj["expectedError"]?.jsonPrimitive?.content
            if (expectedError != null) {
                assertEquals(FolderCreation.Rejected(LibraryFolderError.valueOf(expectedError)), result)
            } else {
                assertTrue(result is FolderCreation.Created)
                assertEquals(obj["expectedNormalized"]!!.jsonPrimitive.content, (result as FolderCreation.Created).folder.name)
            }
        }

        val sorting = doc["sorting"]!!.jsonObject
        val files = sorting["files"]!!.jsonArray.mapIndexed { idx, el ->
            val o = el.jsonObject
            MediaFileEntry(
                id = "f-$idx",
                sourceId = "s",
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = o["name"]!!.jsonPrimitive.content,
                path = "/${o["name"]!!.jsonPrimitive.content}",
                isDirectory = false,
                sizeBytes = o["sizeBytes"]!!.jsonPrimitive.long,
                modifiedEpochSec = o["modifiedEpochSec"]!!.jsonPrimitive.long
            )
        }
        val expectedFiles = sorting["expectedFileOrders"]!!.jsonObject
        assertEquals(
            expectedFiles["nameAsc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.NAME, true).sortedFiles(files).map { it.name }
        )
        assertEquals(
            expectedFiles["dateDesc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.DATE_MODIFIED, false).sortedFiles(files).map { it.name }
        )
        assertEquals(
            expectedFiles["sizeAsc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.SIZE, true).sortedFiles(files).map { it.name }
        )

        val folders = sorting["folders"]!!.jsonArray.mapIndexed { idx, el ->
            val o = el.jsonObject
            val modElem = o["modifiedEpochSec"]
            val mod = if (modElem == null || modElem is JsonNull) null else modElem.jsonPrimitive.long
            MediaFileEntry(
                id = "d-$idx",
                sourceId = "s",
                sourceKind = FileSourceKind.LOCAL_FOLDER,
                name = o["name"]!!.jsonPrimitive.content,
                path = "/${o["name"]!!.jsonPrimitive.content}",
                isDirectory = true,
                modifiedEpochSec = mod ?: 0L,
                modifiedEpochSecNullable = mod
            )
        }
        val expectedFolders = sorting["expectedFolderOrders"]!!.jsonObject
        assertEquals(
            expectedFolders["sizeAsc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.SIZE, true).sortedFolders(folders).map { it.name }
        )
        assertEquals(
            expectedFolders["sizeDesc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.SIZE, false).sortedFolders(folders).map { it.name }
        )
        assertEquals(
            expectedFolders["dateAsc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.DATE_MODIFIED, true).sortedFolders(folders).map { it.name }
        )
        assertEquals(
            expectedFolders["dateDesc"]!!.jsonArray.map { it.jsonPrimitive.content },
            MediaSortCriteria(FileSortKey.DATE_MODIFIED, false).sortedFolders(folders).map { it.name }
        )

        val paths = doc["pathNormalization"]!!.jsonObject
        for (el in paths["smbShareRelative"]!!.jsonArray) {
            val o = el.jsonObject
            assertEquals(
                o["expected"]!!.jsonPrimitive.content,
                SmbDataSourceAdapter.shareRelativePath(o["path"]!!.jsonPrimitive.content, o["rootPath"]!!.jsonPrimitive.content)
            )
        }
        for (el in paths["smbChildPath"]!!.jsonArray) {
            val o = el.jsonObject
            assertEquals(
                o["expected"]!!.jsonPrimitive.content,
                SmbDataSourceAdapter.childPath(o["name"]!!.jsonPrimitive.content, o["parentPath"]!!.jsonPrimitive.content)
            )
        }
        for (el in paths["smbShareAndRelative"]!!.jsonArray) {
            val o = el.jsonObject
            val pair = SmbDataSourceAdapter.shareAndRelativePath(o["path"]!!.jsonPrimitive.content)!!
            assertEquals(o["expectedShare"]!!.jsonPrimitive.content, pair.first)
            assertEquals(o["expectedRelative"]!!.jsonPrimitive.content, pair.second)
        }
        val remoteIds = paths["remoteIdentities"]!!.jsonObject
        val smbInfo = RemoteConnectionInfo.remote(
            FileSourceKind.SMB,
            remoteIds["smbAddress"]!!.jsonPrimitive.content,
            remoteIds["smbUsername"]!!.jsonPrimitive.content
        )
        assertEquals(remoteIds["expectedSmbCredentialSourceId"]!!.jsonPrimitive.content, smbInfo.credentialSourceId)
        assertEquals(remoteIds["expectedSmbMediaIdentitySourceKey"]!!.jsonPrimitive.content, smbInfo.mediaIdentitySourceKey)
        val davInfo = RemoteConnectionInfo.remote(
            FileSourceKind.WEBDAV,
            remoteIds["webDavAddress"]!!.jsonPrimitive.content,
            remoteIds["webDavUsername"]!!.jsonPrimitive.content
        )
        assertEquals(remoteIds["expectedWebDavMediaIdentitySourceKey"]!!.jsonPrimitive.content, davInfo.mediaIdentitySourceKey)

        for (el in doc["webDavTrailingSlash"]!!.jsonArray) {
            val o = el.jsonObject
            assertEquals(
                o["expected"]!!.jsonPrimitive.content,
                WebDavDataSourceAdapter.appendTrailingSlash(o["input"]!!.jsonPrimitive.content)
            )
        }

        for (el in doc["smbShareFiltering"]!!.jsonArray) {
            val o = el.jsonObject
            val input = o["input"]!!.jsonArray.map { it.jsonPrimitive.content }
            val expected = o["expected"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(expected, SmbDataSourceAdapter.filterShares(input))
        }

        val bd = doc["bluRayDetection"]!!.jsonObject
        for (el in bd["isoNames"]!!.jsonArray) {
            val o = el.jsonObject
            assertEquals(
                o["expected"]!!.jsonPrimitive.boolean,
                BluRayLibraryDetector.isBluRayIsoName(o["name"]!!.jsonPrimitive.content)
            )
        }
        for (el in bd["childListings"]!!.jsonArray) {
            val o = el.jsonObject
            assertEquals(
                o["expected"]!!.jsonPrimitive.boolean,
                BluRayLibraryDetector.isBluRayChildListing(o["children"]!!.jsonArray.map { it.jsonPrimitive.content })
            )
        }

        val subVec = doc["externalSubtitleAssociation"]!!.jsonObject
        assertEquals(
            subVec["expected"]!!.jsonArray.map { it.jsonPrimitive.content },
            ExternalSubtitleAssociation.matchingNames(
                subVec["mediaName"]!!.jsonPrimitive.content,
                subVec["candidates"]!!.jsonArray.map { it.jsonPrimitive.content }
            )
        )

        for (el in doc["searchVisibility"]!!.jsonArray) {
            val o = el.jsonObject
            val kind = o["kind"]!!.jsonPrimitive.content
            val name = o["name"]!!.jsonPrimitive.content
            val query = o["query"]!!.jsonPrimitive.content
            val expected = o["expected"]!!.jsonPrimitive.boolean
            val matched = if (kind == "reference") {
                MediaLibrarySearch.matches(MediaReference(id = "r", name = name), query)
            } else {
                MediaLibrarySearch.matches(LibraryFolder(id = "f", name = name), query)
            }
            assertEquals(expected, matched)
        }
    }
}
