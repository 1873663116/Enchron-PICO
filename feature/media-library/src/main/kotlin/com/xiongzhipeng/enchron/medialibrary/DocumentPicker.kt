package com.xiongzhipeng.enchron.medialibrary

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri

object DocumentPicker {
    const val REQUEST_DOCUMENTS: Int = 0x454E01
    const val REQUEST_TREE: Int = 0x454E02
    const val UNAVAILABLE_MESSAGE: String = "The system document picker is unavailable."

    private var pendingDocuments: ((List<Uri>) -> Unit)? = null
    private var pendingTree: ((Uri?) -> Unit)? = null

    fun findActivity(context: Context): Activity? {
        var candidate: Context? = context
        while (candidate is ContextWrapper) {
            if (candidate is Activity) return candidate
            candidate = candidate.baseContext
        }
        return candidate as? Activity
    }

    fun openDocuments(activity: Activity, onPicked: (List<Uri>) -> Unit): Boolean {
        pendingDocuments = onPicked
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            setType("*/*")
            putExtra(Intent.EXTRA_MIME_TYPES, SafDocuments.PICKER_MIME_TYPES)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        return launch(activity, intent, REQUEST_DOCUMENTS)
    }

    fun openTree(activity: Activity, onPicked: (Uri?) -> Unit): Boolean {
        pendingTree = onPicked
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        return launch(activity, intent, REQUEST_TREE)
    }

    fun deliver(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        val succeeded = resultCode == Activity.RESULT_OK
        return when (requestCode) {
            REQUEST_DOCUMENTS -> {
                val callback = pendingDocuments ?: return false
                pendingDocuments = null
                callback(if (succeeded) selectedUris(data) else emptyList())
                true
            }
            REQUEST_TREE -> {
                val callback = pendingTree ?: return false
                pendingTree = null
                callback(if (succeeded) data?.data else null)
                true
            }
            else -> false
        }
    }

    private fun selectedUris(data: Intent?): List<Uri> {
        val delivered = data ?: return emptyList()
        val clip = delivered.clipData
        if (clip != null) {
            return (0 until clip.itemCount).mapNotNull { index -> clip.getItemAt(index).uri }
        }
        return listOfNotNull(delivered.data)
    }

    private fun launch(activity: Activity, intent: Intent, requestCode: Int): Boolean {
        return runCatching { activity.startActivityForResult(intent, requestCode) }.isSuccess
    }
}
