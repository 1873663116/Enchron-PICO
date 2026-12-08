package com.xiongzhipeng.enchron.debug

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest

@Serializable
enum class ViewingStateDiagnosticStatus {
    RESUMABLE,
    COMPLETED
}

@Serializable
data class ViewingStateDiagnosticEntry(
    val mediaIdentity: String,
    val contentRevision: String,
    val status: ViewingStateDiagnosticStatus,
    val positionSeconds: Double,
    val durationSeconds: Double,
    val completed: Boolean
)

@Serializable
data class ViewingStateProtectedEntry(
    val mediaIdentity: String,
    val contentRevision: String,
    val formatPreference: String,
    val playbackModePreference: String,
    val trackSelectionPreference: String? = null
)

@Serializable
data class ViewingStateDiagnosticSnapshot(
    val schema: String = SCHEMA_VALUE,
    val storeIdentity: String,
    val persistedRecordCount: Int,
    val persistedBytes: Int,
    val invalidRecordCount: Int,
    val viewingRecordCount: Int,
    val resumableCount: Int,
    val completedCount: Int,
    val entries: List<ViewingStateDiagnosticEntry>,
    val protectedEntries: List<ViewingStateProtectedEntry>
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.viewing-state@1"

        fun create(
            storeIdentity: String,
            persistedRecordCount: Int,
            persistedBytes: Int,
            invalidRecordCount: Int,
            entries: List<ViewingStateDiagnosticEntry>,
            protectedEntries: List<ViewingStateProtectedEntry>
        ): ViewingStateDiagnosticSnapshot {
            val sortedEntries = entries.sortedBy { it.mediaIdentity }
            return ViewingStateDiagnosticSnapshot(
                schema = SCHEMA_VALUE,
                storeIdentity = storeIdentity,
                persistedRecordCount = persistedRecordCount,
                persistedBytes = persistedBytes,
                invalidRecordCount = invalidRecordCount,
                viewingRecordCount = sortedEntries.size,
                resumableCount = sortedEntries.count { it.status == ViewingStateDiagnosticStatus.RESUMABLE },
                completedCount = sortedEntries.count { it.status == ViewingStateDiagnosticStatus.COMPLETED },
                entries = sortedEntries,
                protectedEntries = protectedEntries.sortedBy { it.mediaIdentity }
            )
        }
    }
}

@Serializable
data class ContainerIndexRangeDebug(
    val lowerBound: Long,
    val upperBoundExclusive: Long,
    val bytes: Long
)

@Serializable
data class ContainerIndexEntryDebug(
    val contentRevision: String,
    val digest: String,
    val bytes: Long,
    val contentLength: Long,
    val ranges: List<ContainerIndexRangeDebug>,
    val invalidFileCount: Int
)

@Serializable
data class ContainerIndexDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val cacheIdentity: String,
    val digest: String,
    val entryCount: Int,
    val totalBytes: Long,
    val entries: List<ContainerIndexEntryDebug>
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.container-index@1"

        fun create(
            cacheIdentity: String,
            digest: String,
            entries: List<ContainerIndexEntryDebug>
        ): ContainerIndexDebugSnapshot {
            val sorted = entries.sortedBy { it.contentRevision }
            return ContainerIndexDebugSnapshot(
                schema = SCHEMA_VALUE,
                cacheIdentity = cacheIdentity,
                digest = digest,
                entryCount = sorted.size,
                totalBytes = sorted.sumOf { it.bytes },
                entries = sorted
            )
        }
    }
}

@Serializable
data class MediaByteStreamContainerIndexDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val scope: String,
    val contentRevision: String,
    val containerIndexFinished: Boolean,
    val cacheHitRanges: List<ContainerIndexRangeDebug>,
    val sourceReadRanges: List<ContainerIndexRangeDebug>,
    val recordedRanges: List<ContainerIndexRangeDebug>
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.media-byte-stream-container-index@1"
    }
}

@Serializable
data class ArtworkStoreDebugEntry(
    val key: String,
    val bytes: Long
)

@Serializable
data class ArtworkStoreDebugSnapshot(
    val schema: String = SCHEMA_VALUE,
    val storeIdentity: String,
    val digest: String,
    val entryCount: Int,
    val entries: List<ArtworkStoreDebugEntry>,
    val invalidFileCount: Int
) {
    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.artwork-store@1"

        fun create(
            storeIdentity: String,
            digest: String,
            entries: List<ArtworkStoreDebugEntry>,
            invalidFileCount: Int
        ): ArtworkStoreDebugSnapshot {
            return ArtworkStoreDebugSnapshot(
                schema = SCHEMA_VALUE,
                storeIdentity = storeIdentity,
                digest = digest,
                entryCount = entries.size,
                entries = entries.sortedBy { it.key },
                invalidFileCount = invalidFileCount
            )
        }
    }
}

@Serializable
data class ViewingStorageDiagnosticSnapshot(
    val schema: String = SCHEMA_VALUE,
    val viewingState: ViewingStateDiagnosticSnapshot,
    val containerIndex: ContainerIndexDebugSnapshot,
    val containerIndexOpen: MediaByteStreamContainerIndexDebugSnapshot?,
    val artwork: ArtworkStoreDebugSnapshot,
    val protectedState: ProtectedState,
    val activePlayback: ActivePlayback?
) {
    @Serializable
    data class ProtectedState(
        val schema: String = SCHEMA_VALUE,
        val digest: String,
        val folders: List<Folder>,
        val references: List<Reference>,
        val playbackPreferences: PlaybackPreferences
    ) {
        @Serializable
        data class Folder(
            val id: String,
            val parentId: String? = null,
            val name: String
        )

        @Serializable
        data class Reference(
            val id: String,
            val folderId: String? = null,
            val name: String,
            val sizeInBytes: Long
        )

        @Serializable
        data class PlaybackPreferences(
            val resumePolicy: String,
            val endBehavior: String,
            val defaultSpeed: Double,
            val controlsAutoHideSeconds: Int
        )

        @Serializable
        private data class DigestPayload(
            val folders: List<Folder>,
            val playbackPreferences: PlaybackPreferences,
            val references: List<Reference>
        )

        companion object {
            const val SCHEMA_VALUE: String = "enchron.regression.viewing-storage-protected-state@1"
            private val canonicalJson = Json { encodeDefaults = true }

            fun create(
                folders: List<Folder>,
                references: List<Reference>,
                playbackPreferences: PlaybackPreferences
            ): ProtectedState {
                val sortedFolders = folders.sortedBy { it.id }
                val sortedRefs = references.sortedBy { it.id }
                val payload = DigestPayload(
                    folders = sortedFolders,
                    playbackPreferences = playbackPreferences,
                    references = sortedRefs
                )
                val encoded = canonicalJson.encodeToString(payload)
                val hash = MessageDigest.getInstance("SHA-256")
                    .digest(encoded.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it) }
                return ProtectedState(
                    schema = SCHEMA_VALUE,
                    digest = "sha256:$hash",
                    folders = sortedFolders,
                    references = sortedRefs,
                    playbackPreferences = playbackPreferences
                )
            }
        }
    }

    @Serializable
    data class ActivePlayback(
        val sessionId: String?,
        val mediaIdentity: String?,
        val contentRevision: String?,
        val viewingStateAuthority: String,
        val lifecycle: String,
        val positionSeconds: Double,
        val durationSeconds: Double,
        val actualPlaybackSeconds: Double,
        val endedNaturally: Boolean
    )

    fun encodeJson(): String = json.encodeToString(this)

    companion object {
        const val SCHEMA_VALUE: String = "enchron.regression.viewing-storage-state@1"
        private val json = Json { encodeDefaults = true }
    }
}
