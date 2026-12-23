package com.dzynova.netfusion.download

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

enum class FolderFailure { ACCESS, CLEANUP, PERMISSION }

/** Run on an IO worker while the picker grant is still active. */
fun checkDownloadFolder(resolver: ContentResolver, tree: Uri): FolderFailure? = checkFolder(
    create = {
        val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        requireNotNull(DocumentsContract.createDocument(
            resolver, parent, "application/octet-stream", "NetFusion-check-${UUID.randomUUID()}.tmp",
        ))
    },
    write = { uri ->
        val descriptor = requireNotNull(resolver.openFileDescriptor(uri, "rw"))
        ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { writeProbe(it.channel) }
    },
    read = { requireNotNull(resolver.openInputStream(it)) },
    delete = { DocumentsContract.deleteDocument(resolver, it) },
    persist = {
        resolver.takePersistableUriPermission(tree,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    },
)

internal fun writeProbe(channel: FileChannel) {
    // Writing backwards distinguishes positioned writes from append-only providers.
    check(channel.write(ByteBuffer.wrap(byteArrayOf(2)), 1L) == 1)
    check(channel.write(ByteBuffer.wrap(byteArrayOf(1)), 0L) == 1)
}

internal fun <T> checkFolder(
    create: () -> T, write: (T) -> Unit, read: (T) -> InputStream,
    delete: (T) -> Boolean, persist: () -> Unit,
): FolderFailure? {
    val document = try { create() } catch (_: Exception) { return FolderFailure.ACCESS }
    val verified = try {
        write(document)
        read(document).use { it.read() == 1 && it.read() == 2 && it.read() == -1 }
    } catch (_: Exception) { false }
    val removed = try { delete(document) } catch (_: Exception) { false }
    if (!removed) return FolderFailure.CLEANUP
    if (!verified) return FolderFailure.ACCESS
    try { persist() } catch (_: Exception) { return FolderFailure.PERMISSION }
    return null
}
