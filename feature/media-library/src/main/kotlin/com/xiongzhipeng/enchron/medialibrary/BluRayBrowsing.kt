package com.xiongzhipeng.enchron.medialibrary

import java.io.File
import java.util.Locale
import java.util.UUID

class BluRayDiscBrowsingException(override val message: String) : Exception(message) {
    companion object {
        fun remoteDirectoryCatalogUnavailable(): BluRayDiscBrowsingException {
            return BluRayDiscBrowsingException("This Blu-ray folder cannot be read from the selected source.")
        }
    }
}

object BluRayDiscErrorPresentation {
    fun message(error: Throwable): String {
        return when (error) {
            is BluRayDiscError.Encrypted -> "This encrypted Blu-ray disc is unsupported."
            is BluRayDiscError.Corrupt -> "The Blu-ray disc is damaged or incomplete."
            is BluRayDiscError.Unsupported -> "This item is not a supported Blu-ray disc."
            is BluRayDiscError.Io -> error.message
            else -> error.message ?: error.javaClass.simpleName
        }
    }
}

interface BluRayDiscRandomAccessFile {
    suspend fun size(): Long
    suspend fun read(offset: Long, count: Int): ByteArray
}

interface BluRayDiscFileSystem {
    suspend fun contents(relativePath: String): List<String>
    suspend fun openFile(relativePath: String): BluRayDiscRandomAccessFile

    suspend fun isBluRayRoot(rootLastComponent: String): Boolean {
        val rootNames = contents("")
        if (rootLastComponent.equals("BDMV", ignoreCase = true)) {
            return rootNames.any { it.equals("index.bdmv", ignoreCase = true) }
        }
        if (rootNames.none { it.equals("BDMV", ignoreCase = true) }) return false
        return contents("BDMV").any { it.equals("index.bdmv", ignoreCase = true) }
    }
}

sealed interface BluRayDiscSource {
    val rootPathOrUrl: String

    data class LocalUrl(override val rootPathOrUrl: String) : BluRayDiscSource
    data class RemoteFileSystem(
        override val rootPathOrUrl: String,
        val fileSystem: BluRayDiscFileSystem
    ) : BluRayDiscSource
}

data class BluRayTitleItem(
    val playlistId: BluRayPlaylistId,
    val ordinal: Int,
    val displayName: String,
    val durationSeconds: Double,
    val isMain: Boolean,
    val versionedIdentity: LibraryVersionedMediaIdentity? = null,
    val mediaItemId: String = UUID.randomUUID().toString(),
    val catalogManifest: ByteArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BluRayTitleItem) return false
        return playlistId == other.playlistId &&
            ordinal == other.ordinal &&
            displayName == other.displayName &&
            durationSeconds == other.durationSeconds &&
            isMain == other.isMain &&
            versionedIdentity == other.versionedIdentity &&
            mediaItemId == other.mediaItemId &&
            catalogManifest.contentEquals(other.catalogManifest)
    }

    override fun hashCode(): Int {
        var result = playlistId.hashCode()
        result = 31 * result + ordinal
        result = 31 * result + displayName.hashCode()
        result = 31 * result + durationSeconds.hashCode()
        result = 31 * result + isMain.hashCode()
        result = 31 * result + (versionedIdentity?.hashCode() ?: 0)
        result = 31 * result + mediaItemId.hashCode()
        result = 31 * result + (catalogManifest?.contentHashCode() ?: 0)
        return result
    }
}

object BluRayTitleAccessibility {
    fun label(title: BluRayTitleItem, durationText: String): String {
        return "${title.displayName}, Duration $durationText"
    }
}

data class LoadedBluRayCatalog(
    val catalog: BluRayDiscCatalog,
    val manifest: ByteArray
) {
    fun present(
        sourceName: String,
        identity: LibraryVersionedMediaIdentity?
    ): Pair<BluRayDiscContent, List<BluRayTitleItem>> {
        val content = BluRayDiscContent.project(catalog, sourceName)
        val cloneIds = BluRayDiscContent.exactDuplicateIDs(catalog.titles)
        val byId = linkedMapOf<BluRayPlaylistId, BluRayDiscTitle>()
        for (title in catalog.titles) {
            if (title.playlistId !in byId) {
                byId[title.playlistId] = title
            }
        }
        val programs = (content.primaryTitles + content.groups.flatMap { it.titles })
            .filter { presented ->
                presented.playlistId !in cloneIds &&
                    (byId[presented.playlistId]?.let { isPlayable(it, catalog.titles) } == true)
            }
            .sortedWith(
                Comparator { lhs, rhs ->
                    val leftMain = byId[lhs.playlistId]?.isMain ?: lhs.isMain
                    val rightMain = byId[rhs.playlistId]?.isMain ?: rhs.isMain
                    if (leftMain != rightMain) return@Comparator if (leftMain) -1 else 1
                    if (lhs.durationSeconds != rhs.durationSeconds) {
                        return@Comparator if (lhs.durationSeconds > rhs.durationSeconds) -1 else 1
                    }
                    lhs.playlistId.rawValue.compareTo(rhs.playlistId.rawValue)
                }
            )
        val titles = programs.mapIndexed { ordinal, program ->
            BluRayTitleItem(
                playlistId = program.playlistId,
                ordinal = ordinal,
                displayName = program.displayName,
                durationSeconds = program.durationSeconds,
                isMain = byId[program.playlistId]?.isMain ?: program.isMain,
                versionedIdentity = identity?.let { LibraryVersionedMediaIdentity.bluRayPlaylist(it, program.playlistId.rawValue) },
                catalogManifest = manifest
            )
        }
        return content to titles
    }

    private fun isPlayable(title: BluRayDiscTitle, titles: List<BluRayDiscTitle>): Boolean {
        if (title.durationSeconds < 20.0) return false
        if (title.clips.none { clip -> clip.streams.any { it.kind == BluRayStreamKind.VIDEO } }) return false
        if (title.clips.all { it.stillMode != 0 }) return false
        val clipIds = title.clips.map { it.clipId }.toSet()
        if (clipIds.size <= 4 && title.clips.size >= 8) return false
        if (title.clips.size <= 1) return true
        val subsetCount = titles.count { other ->
            other.playlistId != title.playlistId &&
                other.clips.isNotEmpty() &&
                clipIds.containsAll(other.clips.map { it.clipId })
        }
        return subsetCount < 2
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LoadedBluRayCatalog) return false
        return catalog == other.catalog && manifest.contentEquals(other.manifest)
    }

    override fun hashCode(): Int = 31 * catalog.hashCode() + manifest.contentHashCode()
}

object BluRayCatalogProjectionLoader {
    private const val MAXIMUM_CONTROL_FILE_BYTES: Long = 16L * 1_024L * 1_024L

    suspend fun canonicalManifest(titles: List<BluRayDiscTitle>, source: BluRayDiscSource): ByteArray {
        val lines = mutableListOf<String>()
        for (title in titles.sortedBy { it.playlistId.rawValue }) {
            val durBits = java.lang.Double.doubleToRawLongBits(title.durationSeconds).toULong()
            lines.add("p|${title.playlistId.rawValue}|$durBits|${title.isMain}")
            for (clip in title.clips) {
                val startBits = java.lang.Double.doubleToRawLongBits(clip.startTimeSeconds).toULong()
                val inBits = java.lang.Double.doubleToRawLongBits(clip.inTimeSeconds).toULong()
                val outBits = java.lang.Double.doubleToRawLongBits(clip.outTimeSeconds).toULong()
                lines.add("c|${clip.clipId}|$startBits|$inBits|$outBits|${clip.byteStart}|${clip.byteEnd}|${clip.packetCount}")
                for (stream in clip.streams) {
                    val kind = when (stream.kind) {
                        BluRayStreamKind.VIDEO -> "v"
                        BluRayStreamKind.AUDIO -> "a"
                        BluRayStreamKind.SUBTITLE -> "s"
                    }
                    lines.add("s|${stream.pid}|${stream.codingType}|$kind|${stream.language.orEmpty()}")
                }
            }
        }
        val mediaPaths = titles.flatMap { it.clips }.map { "BDMV/STREAM/${it.clipId}.m2ts" }.toSortedSet().toList()
        val controlPaths = (
            titles.map { String.format(Locale.US, "BDMV/PLAYLIST/%05d.mpls", it.playlistId.rawValue) } +
                titles.flatMap { it.clips }.map { "BDMV/CLIPINF/${it.clipId}.clpi" }
            ).toSortedSet().toList()
        lines.addAll(fileManifestLines(mediaPaths, source, includeDigest = false))
        lines.addAll(fileManifestLines(controlPaths, source, includeDigest = true))
        return lines.joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    fun fallbackManifest(titles: List<BluRayDiscTitle>): ByteArray {
        return titles.sortedBy { it.playlistId.rawValue }
            .joinToString("\n") { title ->
                val durBits = java.lang.Double.doubleToRawLongBits(title.durationSeconds).toULong()
                "p|${title.playlistId.rawValue}|$durBits|${title.isMain}"
            }
            .toByteArray(Charsets.UTF_8)
    }

    private suspend fun fileManifestLines(
        paths: List<String>,
        source: BluRayDiscSource,
        includeDigest: Boolean
    ): List<String> {
        return when (source) {
            is BluRayDiscSource.LocalUrl -> {
                val file = File(source.rootPathOrUrl)
                if (!file.isDirectory) return emptyList()
                val root = if (file.name.equals("BDMV", ignoreCase = true)) file.parentFile ?: file else file
                paths.mapNotNull { relative ->
                    val target = File(root, relative)
                    if (!target.isFile) return@mapNotNull null
                    val size = target.length()
                    val modifiedBits = java.lang.Double.doubleToRawLongBits(target.lastModified().toDouble() / 1000.0).toULong()
                    if (!includeDigest) {
                        "m|$relative|$size|$modifiedBits"
                    } else if (size <= MAXIMUM_CONTROL_FILE_BYTES) {
                        val data = runCatching { target.readBytes() }.getOrNull()
                        val digest = data?.let(::sha256HexBytes).orEmpty()
                        "f|$relative|$size|$modifiedBits|$digest"
                    } else {
                        "f|$relative|$size|$modifiedBits|"
                    }
                }
            }
            is BluRayDiscSource.RemoteFileSystem -> {
                val lines = mutableListOf<String>()
                for (relative in paths) {
                    val file = runCatching { source.fileSystem.openFile(relative) }.getOrNull() ?: continue
                    val size = runCatching { file.size() }.getOrNull() ?: continue
                    if (size < 0L) continue
                    if (!includeDigest) {
                        lines.add("m|$relative|$size|")
                    } else if (size <= MAXIMUM_CONTROL_FILE_BYTES && size <= Int.MAX_VALUE) {
                        val data = runCatching { file.read(0L, size.toInt()) }.getOrNull()
                        val digest = data?.let(::sha256HexBytes).orEmpty()
                        lines.add("f|$relative|$size||$digest")
                    } else {
                        lines.add("f|$relative|$size||")
                    }
                }
                lines
            }
        }
    }
}
