package com.xiongzhipeng.enchron.medialibrary

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import com.xiongzhipeng.enchron.mediasource.MediaByteSource
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class ContentDocumentByteSource(
    descriptor: ParcelFileDescriptor,
    override val identifier: String,
    measuredLength: Long?
) : MediaByteSource {
    private val stream = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
    private val channel = stream.channel
    private val cancelled = AtomicBoolean(false)

    override val declaredLength: Long? = measuredLength?.takeIf { it > 0L }
        ?: descriptor.statSize.takeIf { it > 0L }

    override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
        if (cancelled.get() || offset < 0L || length <= 0) return -1
        val total = declaredLength
        if (total != null && offset >= total) return 0
        return runCatching { channel.read(ByteBuffer.wrap(buffer, bufferOffset, length), offset) }
            .map { if (it < 0) 0 else it }
            .getOrDefault(-1)
    }

    override fun cancel() {
        cancelled.set(true)
    }

    override fun close() {
        cancelled.set(true)
        runCatching { stream.close() }
    }
}

object SafDocuments {
    val PICKER_MIME_TYPES: Array<String> = arrayOf("video/*", "application/octet-stream")

    const val DOCUMENT_UNAVAILABLE_MESSAGE: String = "The document is no longer accessible. Import it again."
    const val TREE_UNREADABLE_MESSAGE: String = "This folder cannot be read."

    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE,
        DocumentsContract.Document.COLUMN_SIZE,
        DocumentsContract.Document.COLUMN_LAST_MODIFIED
    )

    private const val COLUMN_DOCUMENT_ID = 0
    private const val COLUMN_DISPLAY_NAME = 1
    private const val COLUMN_MIME_TYPE = 2
    private const val COLUMN_SIZE = 3
    private const val COLUMN_LAST_MODIFIED = 4

    fun keepReadable(resolver: ContentResolver, uri: Uri): Boolean {
        return runCatching {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            true
        }.getOrDefault(false)
    }

    fun importDocument(resolver: ContentResolver, uri: Uri): MediaReference? {
        keepReadable(resolver, uri)
        val descriptor = readRow(resolver, uri) ?: return null
        val name = descriptor.displayName.ifBlank { uri.lastPathSegment.orEmpty() }
        return newDocumentReference(
            name = name,
            contentUri = uri.toString(),
            sizeBytes = descriptor.sizeBytes,
            modifiedEpochSec = descriptor.modifiedEpochSec
        )
    }

    fun importTree(resolver: ContentResolver, treeUri: Uri): DirectoryScan? {
        keepReadable(resolver, treeUri)
        val rootDocumentId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val documents = mutableListOf<SafDocument>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending.addLast(rootDocumentId to "")
        while (pending.isNotEmpty()) {
            val (documentId, parentRelativePath) = pending.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, documentId)
            val cursor = runCatching { resolver.query(childrenUri, PROJECTION, null, null, null) }
                .getOrNull() ?: return null
            cursor.use { rows ->
                while (rows.moveToNext()) {
                    val childId = rows.getStringOrEmpty(COLUMN_DOCUMENT_ID)
                    val name = rows.getStringOrEmpty(COLUMN_DISPLAY_NAME)
                    if (childId.isBlank() || name.isBlank() || name.startsWith(".")) continue
                    val mimeType = rows.getStringOrEmpty(COLUMN_MIME_TYPE)
                    val isDirectory = mimeType == SafTreeScan.DIRECTORY_MIME_TYPE
                    val relativePath = if (parentRelativePath.isEmpty()) name else "$parentRelativePath/$name"
                    documents += SafDocument(
                        documentId = childId,
                        contentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId).toString(),
                        relativePath = relativePath,
                        displayName = name,
                        mimeType = mimeType,
                        sizeBytes = rows.getLongOrZero(COLUMN_SIZE),
                        modifiedEpochSec = rows.getLongOrZero(COLUMN_LAST_MODIFIED) / 1000L,
                        isDirectory = isDirectory
                    )
                    if (isDirectory) pending.addLast(childId to relativePath)
                }
            }
        }
        val rootName = readDisplayName(resolver, DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId))
        return SafTreeScan.scan(
            sourceIdentity = treeUri.toString(),
            rootName = SafTreeScan.rootName(rootName, rootDocumentId),
            documents = documents
        )
    }

    fun openByteSource(
        resolver: ContentResolver,
        contentUri: String,
        sourceId: String,
        declaredLength: Long?
    ): MediaByteSource {
        val uri = Uri.parse(contentUri)
        val descriptor = runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()
            ?: throw IOException(DOCUMENT_UNAVAILABLE_MESSAGE)
        val identifier = if (sourceId.isBlank()) contentUri else "$sourceId:$contentUri"
        return ContentDocumentByteSource(descriptor, identifier, declaredLength)
    }

    private data class DocumentRow(
        val displayName: String,
        val sizeBytes: Long,
        val modifiedEpochSec: Long
    )

    private fun readRow(resolver: ContentResolver, uri: Uri): DocumentRow? {
        val cursor = runCatching { resolver.query(uri, PROJECTION, null, null, null) }.getOrNull() ?: return null
        cursor.use { rows ->
            if (!rows.moveToFirst()) return null
            return DocumentRow(
                displayName = rows.getStringOrEmpty(COLUMN_DISPLAY_NAME),
                sizeBytes = rows.getLongOrZero(COLUMN_SIZE),
                modifiedEpochSec = rows.getLongOrZero(COLUMN_LAST_MODIFIED) / 1000L
            )
        }
    }

    private fun readDisplayName(resolver: ContentResolver, documentUri: Uri): String? {
        val cursor = runCatching { resolver.query(documentUri, PROJECTION, null, null, null) }.getOrNull()
            ?: return null
        cursor.use { rows ->
            if (!rows.moveToFirst()) return null
            return rows.getStringOrEmpty(COLUMN_DISPLAY_NAME)
        }
    }

    private fun android.database.Cursor.getStringOrEmpty(index: Int): String {
        return if (isNull(index)) "" else getString(index).orEmpty()
    }

    private fun android.database.Cursor.getLongOrZero(index: Int): Long {
        return if (isNull(index)) 0L else getLong(index)
    }
}
