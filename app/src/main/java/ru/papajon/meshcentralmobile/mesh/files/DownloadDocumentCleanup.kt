package ru.papajon.meshcentralmobile.mesh.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns

/** Only for a newly created destination owned by a download, never for upload sources. */
internal class DownloadDocumentCleanup(context: Context) {
    private val context = context.applicationContext
    private val resolver = this.context.contentResolver

    sealed interface Result {
        data object Deleted : Result
        data object Marked : Result
        data class Retained(val displayName: String?) : Result
    }

    fun discard(uri: Uri): Result? {
        // ACTION_CREATE_DOCUMENT returns content URIs. Non-SAF callers retain their own ownership.
        if (uri.scheme != "content") return null
        val document = runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)
        val deleted = runCatching {
            if (document) DocumentsContract.deleteDocument(resolver, uri)
            else resolver.delete(uri, null, null) > 0
        }.getOrDefault(false)
        if (deleted) return Result.Deleted
        val name = runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && it.moveToFirst()) it.getString(index) else null
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: return Result.Retained(null)
        val marked = name.endsWith(".partial") || (document && runCatching {
            DocumentsContract.renameDocument(resolver, uri, "$name.partial") != null
        }.getOrDefault(false))
        return if (marked) Result.Marked else Result.Retained(name)
    }
}
