package com.xiongzhipeng.enchron

import com.xiongzhipeng.enchron.medialibrary.FileSourceKind
import com.xiongzhipeng.enchron.medialibrary.MediaFileEntry
import com.xiongzhipeng.enchron.playback.PlaybackLaunchQueue
import com.xiongzhipeng.enchron.playback.PlaybackQueueItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackLaunchQueueBuilderTest {
    private fun fileEntry(
        id: String,
        name: String,
        isDirectory: Boolean = false
    ): MediaFileEntry = MediaFileEntry(
        id = id,
        sourceId = "local",
        sourceKind = FileSourceKind.LOCAL_FOLDER,
        path = "/videos/$name",
        name = name,
        isDirectory = isDirectory
    )

    private fun okBuilder(entry: MediaFileEntry): FileQueueBuildResult =
        FileQueueBuildResult(item = PlaybackQueueItem(id = entry.id, title = entry.name, localPath = entry.path))

    @Test
    fun siblingQueuePreservesOrderAndStartIndexWhileSkippingDirectories() {
        val dir = fileEntry("dir-1", "Extras", isDirectory = true)
        val ep1 = fileEntry("ep-1", "S01E01.mkv")
        val ep2 = fileEntry("ep-2", "S01E02.mkv")
        val ep3 = fileEntry("ep-3", "S01E03.mkv")

        val built = buildFileLaunchQueue(
            target = ep2,
            siblings = listOf(dir, ep1, ep2, ep3),
            buildItem = ::okBuilder
        )

        assertNull(built.errorMessage)
        val queue = built.queue
        assertNotNull(queue)
        assertEquals(listOf("ep-1", "ep-2", "ep-3"), queue!!.items.map { it.id })
        assertEquals(1, queue.startIndex)
        assertEquals("ep-2", queue.targetItem?.id)
    }

    @Test
    fun siblingQueueSkipsUnbuildableSiblingsWithoutBlockingTarget() {
        val badSibling = fileEntry("bad", "disc.iso")
        val ep1 = fileEntry("ep-1", "S01E01.mkv")
        val ep2 = fileEntry("ep-2", "S01E02.mkv")

        val built = buildFileLaunchQueue(
            target = ep1,
            siblings = listOf(badSibling, ep1, ep2),
            buildItem = { entry ->
                if (entry.id == "bad") {
                    FileQueueBuildResult(errorMessage = "Unsupported document.")
                } else {
                    okBuilder(entry)
                }
            }
        )

        assertNull(built.errorMessage)
        val queue = built.queue
        assertNotNull(queue)
        assertEquals(listOf("ep-1", "ep-2"), queue!!.items.map { it.id })
        assertEquals(0, queue.startIndex)
    }

    @Test
    fun targetBuildFailureReturnsErrorAndNoQueue() {
        val target = fileEntry("bad-target", "disc.iso")
        val sibling = fileEntry("ep-1", "S01E01.mkv")

        val built = buildFileLaunchQueue(
            target = target,
            siblings = listOf(target, sibling),
            buildItem = { entry ->
                if (entry.id == "bad-target") {
                    FileQueueBuildResult(errorMessage = "Blu-ray ISO documents cannot be opened from document storage.")
                } else {
                    okBuilder(entry)
                }
            }
        )

        assertNull(built.queue)
        assertEquals(
            "Blu-ray ISO documents cannot be opened from document storage.",
            built.errorMessage
        )
    }

    @Test
    fun targetMissingFromSiblingsFallsBackToSingleItemQueue() {
        val target = fileEntry("ep-9", "S01E09.mkv")
        val other = fileEntry("ep-1", "S01E01.mkv")

        val built = buildFileLaunchQueue(
            target = target,
            siblings = listOf(other),
            buildItem = ::okBuilder
        )

        assertNull(built.errorMessage)
        val queue = built.queue
        assertNotNull(queue)
        assertEquals(listOf("ep-9"), queue!!.items.map { it.id })
        assertEquals(0, queue.startIndex)
    }

    @Test
    fun launchQueueAppliesStartPositionOnlyToTargetItem() {
        val ep1 = PlaybackQueueItem(id = "ep-1", title = "Ep 1", resumePositionUs = 12_000_000L)
        val ep2 = PlaybackQueueItem(id = "ep-2", title = "Ep 2", resumePositionUs = 34_000_000L)
        val queue = PlaybackLaunchQueue(items = listOf(ep1, ep2), startIndex = 1)

        val resumed = queue.withTargetStartPosition(45_000_000L)
        assertEquals(1, resumed.startIndex)
        assertEquals(null, resumed.items[0].startPositionUs)
        assertEquals(12_000_000L, resumed.items[0].resumePositionUs)
        assertEquals(45_000_000L, resumed.items[1].startPositionUs)
        assertEquals(45_000_000L, resumed.items[1].resumePositionUs)

        val restarted = queue.withTargetStartPosition(0L)
        assertEquals(0L, restarted.items[1].startPositionUs)
        assertEquals(0L, restarted.items[1].resumePositionUs)
        assertEquals(12_000_000L, restarted.items[0].resumePositionUs)
    }
}
