package ru.papajon.meshcentralmobile.mesh.files

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process

/** Reference-counted queue leases. Never releases a permission that predated this process lease. */
internal class SafGrantLease private constructor(private val release: () -> Unit) : AutoCloseable {
    private var closed = false
    @Synchronized override fun close() { if (!closed) { closed = true; release() } }

    companion object {
        private data class Record(var users: Int, var acquired: Int)
        private val records = mutableMapOf<Uri, Record>()
        fun acquire(context: Context, uri: Uri, write: Boolean): SafGrantLease {
            require(uri.scheme == "content")
            val provider = context.packageManager.resolveContentProvider(uri.authority.orEmpty(), 0)
            // App-owned providers do not rely on an Activity's temporary URI grant.
            if (provider?.applicationInfo?.uid == Process.myUid()) return SafGrantLease {}
            val resolver = context.contentResolver
            return acquire(uri, write, current = {
                val granted = resolver.persistedUriPermissions.firstOrNull { it.uri == uri }
                (if (granted?.isReadPermission == true) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
                    (if (granted?.isWritePermission == true) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
            }, take = { resolver.takePersistableUriPermission(uri, it) },
                release = { resolver.releasePersistableUriPermission(uri, it) })
        }

        @Synchronized internal fun acquire(
            uri: Uri, write: Boolean, current: () -> Int, take: (Int) -> Unit, release: (Int) -> Unit,
        ): SafGrantLease {
            val required = Intent.FLAG_GRANT_READ_URI_PERMISSION or if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
            val added = required and current().inv()
            if (added != 0) take(added)
            val record = records.getOrPut(uri) { Record(0, 0) }
            record.users++
            record.acquired = record.acquired or added
            return SafGrantLease { releaseUser(uri, release) }
        }

        @Synchronized private fun releaseUser(uri: Uri, release: (Int) -> Unit) {
            val record = records[uri] ?: return
            if (--record.users > 0) return
            records.remove(uri)
            if (record.acquired != 0) runCatching { release(record.acquired) }
        }
    }
}
