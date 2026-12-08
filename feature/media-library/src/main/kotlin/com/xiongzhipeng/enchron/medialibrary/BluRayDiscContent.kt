package com.xiongzhipeng.enchron.medialibrary

import kotlinx.serialization.Serializable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

@Serializable
data class BluRayPlaylistId(val rawValue: Int) : Comparable<BluRayPlaylistId> {
    override fun compareTo(other: BluRayPlaylistId): Int = rawValue.compareTo(other.rawValue)
}

@Serializable
enum class BluRayStreamKind {
    VIDEO,
    AUDIO,
    SUBTITLE
}

@Serializable
data class BluRayStream(
    val pid: Int,
    val codingType: Int,
    val kind: BluRayStreamKind,
    val language: String? = null,
    val format: Int = 0
)

@Serializable
data class BluRayClip(
    val clipId: String,
    val startTimeSeconds: Double,
    val inTimeSeconds: Double,
    val outTimeSeconds: Double,
    val byteStart: Long,
    val byteEnd: Long,
    val packetCount: Int,
    val streams: List<BluRayStream> = emptyList(),
    val stillMode: Int = 0,
    val hasInteractiveGraphics: Boolean = false
)

@Serializable
data class BluRayDiscTitle(
    val playlistId: BluRayPlaylistId,
    val ordinal: Int,
    val optionalName: String? = null,
    val durationSeconds: Double,
    val isMain: Boolean = false,
    val clips: List<BluRayClip> = emptyList()
)

@Serializable
data class BluRayDiscCatalog(
    val titles: List<BluRayDiscTitle>,
    val optionalName: String? = null
) {
    val streamLanguagesByPlaylist: Map<BluRayPlaylistId, Map<Int, String>>
        get() {
            val result = linkedMapOf<BluRayPlaylistId, Map<Int, String>>()
            for (title in titles) {
                val languages = linkedMapOf<Int, String>()
                for (clip in title.clips) {
                    for (stream in clip.streams) {
                        if (stream.kind != BluRayStreamKind.VIDEO) {
                            val lang = stream.language
                            if (!lang.isNullOrEmpty()) {
                                languages[stream.pid] = lang
                            }
                        }
                    }
                }
                if (languages.isNotEmpty()) {
                    result[title.playlistId] = languages
                }
            }
            return result
        }
}

sealed class BluRayDiscError(override val message: String) : Exception(message) {
    class Encrypted(message: String = "This encrypted Blu-ray disc is unsupported.") : BluRayDiscError(message)
    class Corrupt(message: String) : BluRayDiscError(message)
    class Unsupported(message: String) : BluRayDiscError(message)
    class Io(message: String) : BluRayDiscError(message)
}

data class BluRayPresentedTitle(
    val playlistId: BluRayPlaylistId,
    val displayName: String,
    val durationSeconds: Double,
    val isMain: Boolean
)

enum class BluRayContentGroupKind(val rawValue: String, val displayName: String) {
    VIDEOS("videos", "Videos"),
    SEQUENCES("sequences", "Sequences"),
    STILL_IMAGES("stillImages", "Still images"),
    ADDITIONAL("additional", "Additional content")
}

data class BluRayContentGroup(
    val kind: BluRayContentGroupKind,
    val titles: List<BluRayPresentedTitle>
)

sealed interface BluRayDiscContent {
    val name: String
    val primaryTitles: List<BluRayPresentedTitle>
    val groups: List<BluRayContentGroup>

    data class Feature(
        override val name: String,
        val main: BluRayPresentedTitle,
        val editions: List<BluRayPresentedTitle>,
        val additional: List<BluRayContentGroup>
    ) : BluRayDiscContent {
        override val primaryTitles: List<BluRayPresentedTitle>
            get() = listOf(main) + editions
        override val groups: List<BluRayContentGroup>
            get() = additional
    }

    data class Collection(
        override val name: String,
        override val groups: List<BluRayContentGroup>
    ) : BluRayDiscContent {
        override val primaryTitles: List<BluRayPresentedTitle>
            get() = emptyList()
    }

    companion object {
        fun project(catalog: BluRayDiscCatalog, sourceName: String): BluRayDiscContent {
            if (catalog.titles.isEmpty()) {
                throw BluRayDiscError.Corrupt("The Blu-ray disc has no playable titles.")
            }
            val ids = mutableSetOf<BluRayPlaylistId>()
            val maximumTickSeconds = (Long.MAX_VALUE / 90_000L).toDouble() / 2.0
            for (title in catalog.titles) {
                val validClips = title.clips.all { clip ->
                    clip.startTimeSeconds.isFinite() &&
                        clip.inTimeSeconds.isFinite() &&
                        clip.outTimeSeconds.isFinite() &&
                        abs(clip.startTimeSeconds) < maximumTickSeconds &&
                        abs(clip.inTimeSeconds) < maximumTickSeconds &&
                        abs(clip.outTimeSeconds) < maximumTickSeconds &&
                        clip.outTimeSeconds >= clip.inTimeSeconds
                }
                if (!ids.add(title.playlistId) ||
                    !title.durationSeconds.isFinite() ||
                    title.durationSeconds < 0.0 ||
                    title.durationSeconds >= maximumTickSeconds ||
                    !validClips
                ) {
                    throw BluRayDiscError.Corrupt("The Blu-ray title catalog is invalid.")
                }
            }
            val name = discName(authored = catalog.optionalName, source = sourceName)
            val ordered = catalog.titles.sortedWith(Comparator(::compareTitles))
            val duplicateIds = exactDuplicateIDs(ordered)
            val candidates = ordered.filter { title ->
                title.playlistId !in duplicateIds &&
                    (kind(title) == BluRayContentGroupKind.VIDEOS || kind(title) == BluRayContentGroupKind.SEQUENCES)
            }
            val anchor = candidates.firstOrNull()
                ?: return Collection(name = name, groups = group(ordered, duplicateIds))
            val cluster = candidates.filter { it.playlistId == anchor.playlistId || isEdition(it, anchor) }
            val clusterIds = cluster.map { it.playlistId }.toSet()
            val remaining = candidates.filter { it.playlistId !in clusterIds }
            if (!remaining.all { it.durationSeconds * 2.0 < anchor.durationSeconds }) {
                return Collection(name = name, groups = group(ordered, duplicateIds))
            }
            val main = cluster.firstOrNull { it.isMain } ?: anchor
            val editions = cluster.filter { it.playlistId != main.playlistId }
            val versionNames = distinctVersionNames(listOf(main) + editions, name)
            val editionIds = editions.map { it.playlistId }.toSet()
            val additional = ordered.filter { it.playlistId != main.playlistId && it.playlistId !in editionIds }
            return Feature(
                name = name,
                main = presented(versionNames[0].first, versionNames[0].second, isMain = true),
                editions = versionNames.drop(1).map { presented(it.first, it.second) },
                additional = additionalGroup(additional)
            )
        }

        internal fun cleaned(value: String?): String? {
            val trimmed = value?.trim()
            return if (trimmed.isNullOrEmpty()) null else trimmed
        }

        internal fun discName(authored: String?, source: String): String {
            cleaned(authored)?.let { return it }
            var candidate = source.trim()
            if (candidate.lowercase(Locale.US).endsWith(".iso")) {
                candidate = candidate.dropLast(4)
            }
            return candidate.ifEmpty { "Blu-ray disc" }
        }

        internal fun compareTitles(lhs: BluRayDiscTitle, rhs: BluRayDiscTitle): Int {
            if (lhs.durationSeconds != rhs.durationSeconds) {
                return if (lhs.durationSeconds > rhs.durationSeconds) -1 else 1
            }
            if (lhs.clips.size != rhs.clips.size) {
                return lhs.clips.size.compareTo(rhs.clips.size)
            }
            val leftRoute = routeKey(lhs)
            val rightRoute = routeKey(rhs)
            return if (leftRoute != rightRoute) {
                leftRoute.compareTo(rightRoute)
            } else {
                lhs.playlistId.rawValue.compareTo(rhs.playlistId.rawValue)
            }
        }

        internal fun routeKey(title: BluRayDiscTitle): String {
            return title.clips.joinToString("|") { clip ->
                val video = clip.streams.firstOrNull { it.kind == BluRayStreamKind.VIDEO }
                val startBits = java.lang.Double.doubleToRawLongBits(clip.startTimeSeconds).toULong()
                val inBits = java.lang.Double.doubleToRawLongBits(clip.inTimeSeconds).toULong()
                val outBits = java.lang.Double.doubleToRawLongBits(clip.outTimeSeconds).toULong()
                "${clip.clipId}:$startBits:$inBits:$outBits:${video?.pid ?: 0}:${video?.codingType ?: 0}"
            }
        }

        fun exactDuplicateIDs(titles: List<BluRayDiscTitle>): Set<BluRayPlaylistId> {
            val representatives = mutableListOf<BluRayDiscTitle>()
            val duplicates = linkedSetOf<BluRayPlaylistId>()
            for (title in titles) {
                val index = representatives.indexOfFirst { exactClone(title, it) }
                if (index < 0) {
                    representatives.add(title)
                    continue
                }
                if (title.isMain && !representatives[index].isMain) {
                    duplicates.add(representatives[index].playlistId)
                    representatives[index] = title
                } else {
                    duplicates.add(title.playlistId)
                }
            }
            return duplicates
        }

        internal fun isEdition(title: BluRayDiscTitle, anchor: BluRayDiscTitle): Boolean {
            if (title.clips.isEmpty() || anchor.clips.isEmpty() || title.durationSeconds <= 0.0 || anchor.durationSeconds <= 0.0) {
                return false
            }
            if (sameVideoRoute(title, anchor)) return true
            val (left, right) = atomized(title.clips, anchor.clips)
            if (left == right) return false
            val shared = orderedSharedTicks(left, right)
            return shared > ticks(title.durationSeconds) / 2L && shared > ticks(anchor.durationSeconds) / 2L
        }

        internal fun sameVideoRoute(lhs: BluRayDiscTitle, rhs: BluRayDiscTitle): Boolean {
            if (lhs.clips.isEmpty() || rhs.clips.isEmpty()) return false
            val leftIds = lhs.clips.map { it.clipId }.toSet()
            val rightIds = rhs.clips.map { it.clipId }.toSet()
            if (leftIds.intersect(rightIds).isEmpty()) return false
            val (left, right) = atomized(lhs.clips, rhs.clips)
            return left.isNotEmpty() && left == right
        }

        internal fun exactClone(lhs: BluRayDiscTitle, rhs: BluRayDiscTitle): Boolean {
            return lhs.durationSeconds == rhs.durationSeconds &&
                sameVideoRoute(lhs, rhs) &&
                streamSignature(lhs) == streamSignature(rhs)
        }

        internal fun streamSignature(title: BluRayDiscTitle): List<String> {
            return title.clips.map { clip ->
                clip.streams.map { s ->
                    val kind = when (s.kind) {
                        BluRayStreamKind.VIDEO -> "v"
                        BluRayStreamKind.AUDIO -> "a"
                        BluRayStreamKind.SUBTITLE -> "s"
                    }
                    "$kind|${s.pid}|${s.codingType}|${s.language.orEmpty()}"
                }.sorted().joinToString(",")
            }
        }

        private data class ClipKey(
            val id: String,
            val videoPid: Int?,
            val videoCodingType: Int?
        )

        private data class Atom(
            val key: ClipKey,
            val lower: Long,
            val upper: Long
        ) {
            val duration: Long
                get() = upper - lower
        }

        private fun ticks(seconds: Double): Long = (seconds * 90_000.0).roundToLong()

        private fun clipKey(clip: BluRayClip): ClipKey {
            val video = clip.streams.firstOrNull { it.kind == BluRayStreamKind.VIDEO }
            return ClipKey(id = clip.clipId, videoPid = video?.pid, videoCodingType = video?.codingType)
        }

        private fun atomized(lhs: List<BluRayClip>, rhs: List<BluRayClip>): Pair<List<Atom>, List<Atom>> {
            val boundaries = linkedMapOf<ClipKey, MutableSet<Long>>()
            for (clip in lhs + rhs) {
                val key = clipKey(clip)
                val set = boundaries.getOrPut(key) { linkedSetOf() }
                set.add(ticks(clip.inTimeSeconds))
                set.add(ticks(clip.outTimeSeconds))
            }
            val sorted = boundaries.mapValues { (_, set) -> set.sorted() }
            fun split(clips: List<BluRayClip>): List<Atom> {
                val out = mutableListOf<Atom>()
                for (clip in clips) {
                    val key = clipKey(clip)
                    val lower = ticks(clip.inTimeSeconds)
                    val upper = ticks(clip.outTimeSeconds)
                    val points = sorted[key] ?: continue
                    if (lower >= upper) continue
                    for (i in 0 until points.size - 1) {
                        val a = points[i]
                        val b = points[i + 1]
                        if (lower <= a && b <= upper) {
                            out.add(Atom(key = key, lower = a, upper = b))
                        }
                    }
                }
                return out
            }
            return split(lhs) to split(rhs)
        }

        private fun orderedSharedTicks(lhs: List<Atom>, rhs: List<Atom>): Long {
            var previous = LongArray(rhs.size + 1)
            for (left in lhs) {
                val current = LongArray(rhs.size + 1)
                for (index in rhs.indices) {
                    val right = rhs[index]
                    val add = if (left == right) left.duration else 0L
                    val prev = previous[index]
                    val sum = if (add > 0L && prev > Long.MAX_VALUE - add) Long.MAX_VALUE else prev + add
                    current[index + 1] = max(max(previous[index + 1], current[index]), sum)
                }
                previous = current
            }
            return previous[rhs.size]
        }

        internal fun kind(title: BluRayDiscTitle): BluRayContentGroupKind {
            if (title.clips.isNotEmpty() && title.clips.all { it.stillMode != 0 }) {
                return BluRayContentGroupKind.STILL_IMAGES
            }
            if (title.clips.all { clip -> clip.streams.none { it.kind == BluRayStreamKind.VIDEO } }) {
                return BluRayContentGroupKind.ADDITIONAL
            }
            return if (title.clips.size > 1) BluRayContentGroupKind.SEQUENCES else BluRayContentGroupKind.VIDEOS
        }

        private fun group(titles: List<BluRayDiscTitle>, duplicateIds: Set<BluRayPlaylistId>): List<BluRayContentGroup> {
            return BluRayContentGroupKind.entries.mapNotNull { kind ->
                val members = titles.filter { title ->
                    val effective = if (title.playlistId in duplicateIds) BluRayContentGroupKind.ADDITIONAL else kind(title)
                    effective == kind
                }
                makeGroup(kind, members) { kind }
            }
        }

        private fun additionalGroup(titles: List<BluRayDiscTitle>): List<BluRayContentGroup> {
            return makeGroup(BluRayContentGroupKind.ADDITIONAL, titles) { kind(it) }?.let { listOf(it) } ?: emptyList()
        }

        private fun makeGroup(
            kind: BluRayContentGroupKind,
            members: List<BluRayDiscTitle>,
            fallbackKind: (BluRayDiscTitle) -> BluRayContentGroupKind
        ): BluRayContentGroup? {
            if (members.isEmpty()) return null
            val names = distinctNames(
                members.map { it to (cleaned(it.optionalName) ?: genericName(it, fallbackKind(it))) },
                duplicateSuffix = "Item"
            )
            return BluRayContentGroup(
                kind = kind,
                titles = names.map { presented(it.first, it.second) }
            )
        }

        private fun presented(title: BluRayDiscTitle, name: String, isMain: Boolean = false): BluRayPresentedTitle {
            return BluRayPresentedTitle(
                playlistId = title.playlistId,
                displayName = name,
                durationSeconds = title.durationSeconds,
                isMain = isMain
            )
        }

        private fun distinctVersionNames(
            titles: List<BluRayDiscTitle>,
            discName: String
        ): List<Pair<BluRayDiscTitle, String>> {
            if (titles.size <= 1) {
                return titles.map { it to (cleaned(it.optionalName) ?: discName) }
            }
            val bases = titles.map { Triple(it, durationLabel(it.durationSeconds), cleaned(it.optionalName) ?: discName) }
            val counts = mutableMapOf<String, Int>()
            for ((_, duration, name) in bases) {
                val key = "$duration|$name"
                counts[key] = (counts[key] ?: 0) + 1
            }
            val indices = mutableMapOf<String, Int>()
            return bases.map { (title, duration, name) ->
                val key = "$duration|$name"
                val idx = (indices[key] ?: 0) + 1
                indices[key] = idx
                val label = if (counts[key] == 1) {
                    "$duration · $name"
                } else {
                    "$duration · Version $idx · $name"
                }
                title to label
            }
        }

        private fun genericName(title: BluRayDiscTitle, kind: BluRayContentGroupKind): String {
            val video = title.clips.asSequence().flatMap { it.streams.asSequence() }.firstOrNull { it.kind == BluRayStreamKind.VIDEO }
            val videoDesc = video?.let(::videoDescription) ?: "Format unknown"
            return "${kind.displayName} · ${durationLabel(title.durationSeconds)} · $videoDesc"
        }

        private fun videoDescription(stream: BluRayStream): String {
            val codec = when (stream.codingType) {
                2 -> "MPEG-2"
                27 -> "H.264"
                36 -> "HEVC"
                234 -> "VC-1"
                else -> "Video format ${stream.codingType}"
            }
            val picture = when (stream.format) {
                1 -> "480i"
                2 -> "576i"
                3 -> "480p"
                4 -> "1080i"
                5 -> "720p"
                6 -> "1080p"
                7 -> "576p"
                8 -> "2160p"
                else -> ""
            }
            return if (picture.isEmpty()) codec else "$codec $picture"
        }

        internal fun durationLabel(seconds: Double): String {
            if (seconds > 0.0 && seconds < 1.0) {
                return String.format(Locale.US, "%.3fs", seconds)
            }
            val whole = seconds.roundToLong()
            val hours = whole / 3_600L
            val minutes = (whole % 3_600L) / 60L
            val remaining = whole % 60L
            if (hours > 0L) return String.format(Locale.US, "%dh %02dm %02ds", hours, minutes, remaining)
            if (minutes > 0L) return String.format(Locale.US, "%dm %02ds", minutes, remaining)
            return String.format(Locale.US, "%ds", remaining)
        }

        private fun distinctNames(
            pairs: List<Pair<BluRayDiscTitle, String>>,
            duplicateSuffix: String
        ): List<Pair<BluRayDiscTitle, String>> {
            val counts = mutableMapOf<String, Int>()
            for ((_, base) in pairs) {
                counts[base] = (counts[base] ?: 0) + 1
            }
            val indices = mutableMapOf<String, Int>()
            return pairs.map { (title, base) ->
                val idx = (indices[base] ?: 0) + 1
                indices[base] = idx
                val label = if (counts[base] == 1) base else "$duplicateSuffix $idx · $base"
                title to label
            }
        }
    }
}

object BluRayBdmvCatalogParser {
    fun parseDirectory(rootDirectory: File): BluRayDiscCatalog {
        val bdmvDir = if (rootDirectory.name.equals("BDMV", ignoreCase = true)) {
            rootDirectory
        } else {
            File(rootDirectory, "BDMV")
        }
        val playlistDir = File(bdmvDir, "PLAYLIST")
        val mplsFiles = playlistDir.listFiles()
            ?.filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".mpls") }
            ?.sortedBy { it.name }
            .orEmpty()
        if (mplsFiles.isEmpty()) {
            throw BluRayDiscError.Corrupt("The Blu-ray disc has no playable titles.")
        }
        val parsed = mplsFiles.mapIndexedNotNull { ordinal, file ->
            val id = file.name.substringBefore('.').toIntOrNull() ?: return@mapIndexedNotNull null
            parseMplsBytes(id, ordinal, file.readBytes())
        }
        if (parsed.isEmpty()) {
            throw BluRayDiscError.Corrupt("The Blu-ray disc has no playable titles.")
        }
        val mainId = parsed.maxWithOrNull(
            compareBy<BluRayDiscTitle> { it.durationSeconds }.thenBy { it.playlistId.rawValue }
        )?.playlistId
        val titles = parsed.map { it.copy(isMain = it.playlistId == mainId) }
        val optionalName = readDiscMetadataName(bdmvDir)
        return BluRayDiscCatalog(titles = titles, optionalName = optionalName)
    }

    fun parseMplsBytes(playlistId: Int, ordinal: Int, data: ByteArray): BluRayDiscTitle? {
        if (data.size < 20) return null
        val magic = String(data, 0, 4, Charsets.US_ASCII)
        if (magic != "MPLS") return null
        val header = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
        val playListStart = header.getInt(8)
        if (playListStart <= 0 || playListStart + 10 > data.size) return null
        val numItems = header.getShort(playListStart + 6).toInt() and 0xFFFF
        var p = playListStart + 10
        val clips = mutableListOf<BluRayClip>()
        var totalTicks45k = 0L
        for (i in 0 until numItems) {
            if (p + 2 > data.size) break
            val itemLen = ((data[p].toInt() and 0xFF) shl 8) or (data[p + 1].toInt() and 0xFF)
            val itemStart = p + 2
            val itemEnd = itemStart + itemLen
            p = itemEnd
            if (itemEnd > data.size || itemLen < 32) break
            val clipId = String(data, itemStart, 5, Charsets.US_ASCII)
            val isMultiAngle = (data[itemStart + 10].toInt() and 0x10) != 0
            val inTime = header.getInt(itemStart + 12).toLong() and 0xFFFFFFFFL
            val outTime = header.getInt(itemStart + 16).toLong() and 0xFFFFFFFFL
            val stillMode = data[itemStart + 29].toInt() and 0xFF
            val dur = max(0L, outTime - inTime)
            val startTicks = totalTicks45k
            totalTicks45k += dur
            var off = itemStart + 32
            if (isMultiAngle && off < itemEnd) {
                val numAngles = data[off].toInt() and 0xFF
                off += 2 + max(0, numAngles - 1) * 10
            }
            val streams = mutableListOf<BluRayStream>()
            var hasInteractiveGraphics = false
            if (off + 2 <= itemEnd) {
                val stnLen = ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)
                val stnStart = off + 2
                val stnEnd = minOf(itemEnd, stnStart + stnLen)
                if (stnStart + 14 <= stnEnd) {
                    val numVideo = data[stnStart + 2].toInt() and 0xFF
                    val numAudio = data[stnStart + 3].toInt() and 0xFF
                    val numPg = data[stnStart + 4].toInt() and 0xFF
                    val numIg = data[stnStart + 5].toInt() and 0xFF
                    hasInteractiveGraphics = numIg > 0
                    var so = stnStart + 14
                    fun readList(count: Int, kind: BluRayStreamKind) {
                        for (sIdx in 0 until count) {
                            if (so >= stnEnd) break
                            val elen = data[so].toInt() and 0xFF
                            val eStart = so + 1
                            so = eStart + elen
                            if (so >= stnEnd) break
                            val alen = data[so].toInt() and 0xFF
                            val aStart = so + 1
                            so = aStart + alen
                            val pid = if (elen >= 3 && eStart + 2 < stnEnd) {
                                ((data[eStart + 1].toInt() and 0xFF) shl 8) or (data[eStart + 2].toInt() and 0xFF)
                            } else {
                                0
                            }
                            val coding = if (alen >= 1 && aStart < stnEnd) data[aStart].toInt() and 0xFF else 0
                            val fmt = if (kind == BluRayStreamKind.VIDEO && alen >= 2 && aStart + 1 < stnEnd) {
                                (data[aStart + 1].toInt() and 0xFF) ushr 4
                            } else {
                                0
                            }
                            val lang = if (kind != BluRayStreamKind.VIDEO && alen >= 5 && aStart + 4 < stnEnd) {
                                String(data, aStart + 2, 3, Charsets.US_ASCII).trim('\u0000').ifEmpty { null }
                            } else {
                                null
                            }
                            streams.add(BluRayStream(pid = pid, codingType = coding, kind = kind, language = lang, format = fmt))
                        }
                    }
                    readList(numVideo, BluRayStreamKind.VIDEO)
                    readList(numAudio, BluRayStreamKind.AUDIO)
                    readList(numPg, BluRayStreamKind.SUBTITLE)
                }
            }
            clips.add(
                BluRayClip(
                    clipId = clipId,
                    startTimeSeconds = startTicks.toDouble() / 45_000.0,
                    inTimeSeconds = inTime.toDouble() / 45_000.0,
                    outTimeSeconds = outTime.toDouble() / 45_000.0,
                    byteStart = 0L,
                    byteEnd = 0L,
                    packetCount = 0,
                    streams = streams,
                    stillMode = stillMode,
                    hasInteractiveGraphics = hasInteractiveGraphics
                )
            )
        }
        return BluRayDiscTitle(
            playlistId = BluRayPlaylistId(playlistId),
            ordinal = ordinal,
            optionalName = null,
            durationSeconds = totalTicks45k.toDouble() / 45_000.0,
            isMain = false,
            clips = clips
        )
    }

    private fun readDiscMetadataName(bdmvDir: File): String? {
        val metaDir = File(File(bdmvDir, "META"), "DL")
        val xmlFile = metaDir.listFiles()
            ?.filter { it.isFile && it.name.lowercase(Locale.US).endsWith(".xml") }
            ?.sortedBy { if (it.name.equals("bdmt_eng.xml", ignoreCase = true)) 0 else 1 }
            ?.firstOrNull()
            ?: return null
        val text = runCatching { xmlFile.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val match = Regex("""<(?:[a-zA-Z0-9_-]+:)?name\b[^>]*>(.*?)</(?:[a-zA-Z0-9_-]+:)?name>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
            .find(text)
            ?: return null
        return match.groupValues[1].trim().ifEmpty { null }
    }
}
