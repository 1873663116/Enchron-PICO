package com.xiongzhipeng.enchron.mediasource

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

internal fun sha256HexBytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
    return digest.joinToString("") { "%02x".format(it) }
}

internal fun sha256Key(components: List<String>): String =
    sha256HexBytes(components.joinToString("\u001F").toByteArray(Charsets.UTF_8))

sealed interface MediaSeriesName {
    data class Series(val name: String) : MediaSeriesName
    data object EpisodeOnly : MediaSeriesName

    companion object {
        private val markerPatterns = listOf(
            Regex("""[sS]\d{1,2}[\s._-]?[eE]\d{1,3}"""),
            Regex("""(?<![0-9])\d{1,2}[xX]\d{2,3}(?![0-9])"""),
            Regex("""第\s*\d{1,4}\s*[集话話季]"""),
            Regex("""(?:^|[\s._\-\[\(（【])[eE][pP]?[\s.]?\d{1,4}(?=[\s._\-\]\)）】]|$)"""),
            Regex("""[\[\(（【]\s*\d{1,3}\s*[\]\)）】]"""),
            Regex("""[\s._-]\d{1,3}(?=[\s._-]|$)"""),
            Regex("""^\d{1,3}(?=[\s._-]|$)""")
        )

        private const val DECORATIONS = " \t._-\u2013\u2014~+"
        private const val OPEN_BRACKETS = "[([（【"
        private const val CLOSE_BRACKETS = "])）】"

        fun parse(fileName: String): MediaSeriesName? {
            val value = deletePathExtension(fileName).trim()
            if (value.isEmpty()) return null
            val marker = markerStart(value) ?: return null
            val stem = normalizedStem(value.substring(0, marker))
            return if (stem.isEmpty()) EpisodeOnly else Series(stem)
        }

        private fun deletePathExtension(name: String): String {
            val lastSlash = name.lastIndexOf('/')
            val dot = name.lastIndexOf('.')
            return if (dot > lastSlash + 1) name.substring(0, dot) else name
        }

        private fun markerStart(value: String): Int? {
            var best: Int? = null
            for (regex in markerPatterns) {
                val match = regex.find(value) ?: continue
                val idx = match.range.first
                if (best == null || idx < best) {
                    best = idx
                }
            }
            return best
        }

        private fun normalizedStem(raw: String): String {
            var value = trimDecorations(raw)
            while (value.isNotEmpty() && OPEN_BRACKETS.contains(value[0])) {
                val close = value.indexOfFirst { CLOSE_BRACKETS.contains(it) }
                if (close < 0) break
                val rest = trimDecorations(value.substring(close + 1))
                if (rest.isEmpty()) break
                value = rest
            }
            return value
                .lowercase()
                .splitToSequence { it.isWhitespace() || it == '.' || it == '_' || it == '-' }
                .filter { it.isNotEmpty() }
                .joinToString(" ")
        }

        private fun trimDecorations(text: String): String {
            var start = 0
            var end = text.length
            while (start < end && DECORATIONS.contains(text[start])) start++
            while (end > start && DECORATIONS.contains(text[end - 1])) end--
            return text.substring(start, end)
        }

        private fun String.splitToSequence(predicate: (Char) -> Boolean): Sequence<String> = sequence {
            var start = 0
            for (i in indices) {
                if (predicate(this@splitToSequence[i])) {
                    if (i > start) yield(substring(start, i))
                    start = i + 1
                }
            }
            if (start < length) yield(substring(start))
        }
    }
}

data class MediaIdentity(val storageKey: String) {
    companion object {
        fun local(resourceIdentifier: ByteArray): MediaIdentity =
            make("local-resource", listOf(Base64.getEncoder().encodeToString(resourceIdentifier)))

        fun localPathFallback(canonicalPath: String): MediaIdentity =
            make("local-path-fallback", listOf(canonicalPath))

        fun remote(sourceKey: String, canonicalPath: String): MediaIdentity =
            make("remote", listOf(sourceKey, canonicalPath))

        fun remote(sourceId: UUID, canonicalPath: String): MediaIdentity =
            remote("legacy:${sourceId.toString().lowercase()}", canonicalPath)

        fun emby(serverId: String, itemId: String, mediaSourceId: String): MediaIdentity =
            make("emby", listOf(serverId, itemId, mediaSourceId))

        fun bluRayPlaylist(disc: MediaIdentity, playlistId: Long): MediaIdentity =
            make("bluray-playlist", listOf(disc.storageKey, playlistId.toString()))

        internal fun make(scope: String, components: List<String>): MediaIdentity =
            MediaIdentity(sha256Key(listOf(scope) + components))
    }
}

data class ContentRevision(val storageKey: String) {
    companion object {
        fun bluRayPlaylist(disc: ContentRevision, playlistId: Long): ContentRevision =
            make(listOf("bluray-playlist", disc.storageKey, playlistId.toString()))

        fun directoryManifest(manifest: ByteArray): ContentRevision =
            make(listOf("directory-manifest", sha256HexBytes(manifest)))

        fun file(resourceIdentifier: ByteArray, sizeInBytes: Long, modifiedAtEpochSeconds: Double): ContentRevision =
            make(
                listOf(
                    "file",
                    Base64.getEncoder().encodeToString(resourceIdentifier),
                    sizeInBytes.toString(),
                    modifiedAtEpochSeconds.toRawBits().toULong().toString()
                )
            )

        fun remote(entityTag: String, sizeInBytes: Long): ContentRevision =
            make(listOf("remote", entityTag, sizeInBytes.toString()))

        fun remote(modifiedAtEpochSeconds: Double, sizeInBytes: Long): ContentRevision =
            make(
                listOf(
                    "remote-metadata",
                    modifiedAtEpochSeconds.toRawBits().toULong().toString(),
                    sizeInBytes.toString()
                )
            )

        fun emby(itemEntityTag: String, sizeInBytes: Long): ContentRevision =
            make(listOf("emby", itemEntityTag, sizeInBytes.toString()))

        fun embyRunTime(itemEntityTag: String, runTimeTicks: Long): ContentRevision =
            make(listOf("emby-item", itemEntityTag, runTimeTicks.toString()))

        internal fun make(components: List<String>): ContentRevision =
            ContentRevision(sha256Key(components))
    }
}

data class TrackPreferenceScope(val storageKey: String) {
    companion object {
        fun mediaServer(provider: String, serverId: String, seriesId: String): TrackPreferenceScope =
            TrackPreferenceScope(sha256Key(listOf("series", provider, serverId, seriesId)))

        fun file(
            sourceKey: String,
            directoryPath: String,
            fileName: String,
            itemIdentity: MediaIdentity?
        ): TrackPreferenceScope? {
            var dir = directoryPath.trim()
            while (dir.length > 1 && dir.endsWith("/")) {
                dir = dir.dropLast(1)
            }
            val directory = if (dir == "/") "" else dir
            return when (val parsed = MediaSeriesName.parse(fileName)) {
                is MediaSeriesName.Series -> if (directory.isNotEmpty()) {
                    TrackPreferenceScope(sha256Key(listOf("directory-series", sourceKey, directory, parsed.name)))
                } else {
                    itemIdentity?.let { item(it) }
                }
                MediaSeriesName.EpisodeOnly -> if (directory.isNotEmpty()) {
                    TrackPreferenceScope(sha256Key(listOf("directory", sourceKey, directory)))
                } else {
                    itemIdentity?.let { item(it) }
                }
                null -> itemIdentity?.let { item(it) }
            }
        }

        fun item(identity: MediaIdentity): TrackPreferenceScope =
            TrackPreferenceScope(sha256Key(listOf("item", identity.storageKey)))

        fun scopeKeyForTitle(parentScope: String, filenameOrTitle: String): String {
            val stem = filenameOrTitle.substringBeforeLast('.')
            val series = when (val parsed = MediaSeriesName.parse(filenameOrTitle)) {
                is MediaSeriesName.Series -> parsed.name
                MediaSeriesName.EpisodeOnly -> stem.trim().lowercase()
                null -> stem
                    .replace(Regex("""^\[[^\]]+]\s*"""), "")
                    .replace(Regex("""[\s._-]+"""), " ")
                    .trim()
                    .lowercase()
                    .ifBlank { stem.lowercase() }
            }
            return "${parentScope.trim().lowercase()}::series::$series"
        }
    }
}

data class VersionedMediaIdentity(
    val sourceId: String,
    val itemId: String,
    val versionId: String = "default",
    val mediaIdentity: MediaIdentity? = null,
    val contentRevision: ContentRevision? = null
) {
    constructor(mediaIdentity: MediaIdentity, contentRevision: ContentRevision) : this(
        sourceId = mediaIdentity.storageKey,
        itemId = contentRevision.storageKey,
        versionId = "v1",
        mediaIdentity = mediaIdentity,
        contentRevision = contentRevision
    )

    val canonicalKey: String
        get() = if (mediaIdentity != null && contentRevision != null) {
            "${mediaIdentity.storageKey}::${contentRevision.storageKey}"
        } else {
            "$sourceId::$itemId::$versionId"
        }

    companion object {
        fun remote(
            sourceKey: String,
            canonicalPath: String,
            entityTag: String?,
            sizeInBytes: Long,
            modifiedAtEpochSeconds: Double?
        ): VersionedMediaIdentity? {
            val trimmedTag = entityTag?.trim().orEmpty()
            val revision = if (trimmedTag.isNotEmpty()) {
                ContentRevision.remote(trimmedTag, sizeInBytes)
            } else {
                if (modifiedAtEpochSeconds == null || !modifiedAtEpochSeconds.isFinite()) return null
                ContentRevision.remote(modifiedAtEpochSeconds, sizeInBytes)
            }
            return VersionedMediaIdentity(MediaIdentity.remote(sourceKey, canonicalPath), revision)
        }

        fun emby(
            serverId: String,
            itemId: String,
            mediaSourceId: String,
            itemEntityTag: String?,
            sizeInBytes: Long?,
            runTimeTicks: Long?
        ): VersionedMediaIdentity? {
            val tag = itemEntityTag?.trim().orEmpty()
            if (tag.isEmpty()) return null
            val revision = when {
                sizeInBytes != null -> ContentRevision.emby(tag, sizeInBytes)
                runTimeTicks != null -> ContentRevision.embyRunTime(tag, runTimeTicks)
                else -> return null
            }
            return VersionedMediaIdentity(MediaIdentity.emby(serverId, itemId, mediaSourceId), revision)
        }

        fun mediaServer(
            provider: String,
            serverId: String,
            itemId: String,
            mediaSourceId: String,
            itemEntityTag: String?,
            sizeInBytes: Long?,
            runTimeTicks: Long?
        ): VersionedMediaIdentity? {
            if (provider == "emby") {
                return emby(serverId, itemId, mediaSourceId, itemEntityTag, sizeInBytes, runTimeTicks)
            }
            val tag = itemEntityTag ?: return null
            if (tag.isEmpty()) return null
            val revision = when {
                sizeInBytes != null -> ContentRevision.make(listOf(provider, tag, "size", sizeInBytes.toString()))
                runTimeTicks != null -> ContentRevision.make(listOf(provider, tag, "duration", runTimeTicks.toString()))
                else -> return null
            }
            return VersionedMediaIdentity(
                MediaIdentity.make(provider, listOf(serverId, itemId, mediaSourceId)),
                revision
            )
        }

        fun bluRayPlaylist(disc: VersionedMediaIdentity, playlistId: Long): VersionedMediaIdentity {
            val id = disc.mediaIdentity ?: MediaIdentity.localPathFallback(disc.canonicalKey)
            val rev = disc.contentRevision ?: ContentRevision.remote(disc.versionId, 0L)
            return VersionedMediaIdentity(
                MediaIdentity.bluRayPlaylist(id, playlistId),
                ContentRevision.bluRayPlaylist(rev, playlistId)
            )
        }

        fun local(file: File): VersionedMediaIdentity? {
            if (!file.exists() || !file.isFile) return null
            val attrs = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }.getOrNull()
                ?: return null
            val keyBytes = (attrs.fileKey()?.toString() ?: file.canonicalPath).toByteArray(Charsets.UTF_8)
            val modSeconds = attrs.lastModifiedTime().toMillis() / 1000.0
            return VersionedMediaIdentity(
                MediaIdentity.local(keyBytes),
                ContentRevision.file(keyBytes, attrs.size(), modSeconds)
            )
        }

        fun localIdentity(file: File): MediaIdentity {
            val attrs = runCatching { Files.readAttributes(file.toPath(), BasicFileAttributes::class.java) }.getOrNull()
            val fileKey = attrs?.fileKey()
            return if (fileKey != null) {
                MediaIdentity.local(fileKey.toString().toByteArray(Charsets.UTF_8))
            } else {
                MediaIdentity.localPathFallback(file.canonicalPath)
            }
        }
    }
}

object NaturalMediaNameOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        while (ia < a.length && ib < b.length) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                val startA = ia
                while (ia < a.length && a[ia].isDigit()) ia++
                val startB = ib
                while (ib < b.length && b[ib].isDigit()) ib++
                val numA = a.substring(startA, ia).trimStart('0')
                val numB = b.substring(startB, ib).trimStart('0')
                if (numA.length != numB.length) return numA.length.compareTo(numB.length)
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                ia++
                ib++
            }
        }
        return a.length.compareTo(b.length)
    }

    fun lessThan(leftName: String, leftId: UUID, rightName: String, rightId: UUID): Boolean {
        val cmp = compare(leftName, rightName)
        if (cmp == 0) {
            return leftId.toString().uppercase() < rightId.toString().uppercase()
        }
        return cmp < 0
    }
}
