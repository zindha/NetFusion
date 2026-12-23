package com.dzynova.netfusion.download

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.dzynova.netfusion.model.FileCategory
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Where finished files live: the shared Downloads collection, under
 * `Download/NetFusion/<category>`, so any file manager can reach them. On Android 10+ the
 * engine writes straight into a pending MediaStore item and publishes it when the transfer
 * finishes, which needs no storage permission. Below Android 10 the shared Downloads folder
 * is not writable without legacy permissions, so files stay in the app-specific directory.
 *
 * Journals and `.part` scratch files always live in private storage; only the output moves.
 *
 * When the user picks a folder through the system document picker, new files are created
 * directly in that tree (SAF) on every supported Android version instead of MediaStore.
 */
class DownloadStore(
    private val context: Context,
    private val treeUriProvider: () -> String? = { null },
) {

    /** Private home for journals and legacy part files. */
    val dir: File = run {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        File(base, "downloads").apply { mkdirs() }
    }

    fun partFile(id: String): File = File(dir, "$id.part")

    /**
     * Opens the write target for a transfer. When [existingUri] points at a pending item
     * of the expected size, it is reattached so a killed process can resume; otherwise a
     * fresh target is created ([OutputTarget.resumed] is false in that case).
     */
    fun openOutput(
        id: String,
        fileName: String,
        contentType: String?,
        totalBytes: Long,
        existingUri: String? = null,
    ): OutputTarget {
        val resolver = context.contentResolver
        if (existingUri != null && existingUri.startsWith("content:")) {
            val uri = Uri.parse(existingUri)
            val size = outputSize(resolver, uri)
            if (size != null && size == totalBytes) {
                return contentOutput(resolver, uri, fileName, contentType, resumed = true)
            }
            // The item is gone or the wrong size; it can never be resumed.
            runCatching { resolver.delete(uri, null) }
        }

        // Preserve the private part until we know whether this task can resume it.
        treeUriProvider()?.takeIf { it.isNotBlank() }?.let { treeUri ->
            partFile(id).delete()
            return TreeDocumentOutput.create(
                resolver = resolver,
                treeUri = Uri.parse(treeUri),
                fileName = fileName,
                contentType = contentType,
                totalBytes = totalBytes,
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            partFile(id).delete()
            return MediaStoreOutput.create(resolver, fileName, contentType, totalBytes)
        }
        val part = partFile(id)
        val resumed = part.exists() && part.length() == totalBytes
        if (!resumed) part.delete()
        return FileOutput(dir, part, resumed, fileName, contentType)
    }

    private fun contentOutput(
        resolver: ContentResolver,
        uri: Uri,
        fileName: String,
        contentType: String?,
        resumed: Boolean,
    ): OutputTarget =
        if (uri.authority == MEDIA_STORE_AUTHORITY) {
            MediaStoreOutput(resolver, uri, fileName, contentType, resumed)
        } else {
            TreeDocumentOutput(resolver, uri, fileName, contentType, resumed)
        }

    private fun outputSize(resolver: ContentResolver, uri: Uri): Long? =
        if (uri.authority == MEDIA_STORE_AUTHORITY) {
            querySize(resolver, uri)
        } else {
            documentSize(resolver, uri)
        }

    fun deleteTaskFiles(id: String, localPath: String?) {
        val resolver = context.contentResolver
        val uris = buildList {
            localPath?.takeIf { it.startsWith("content:") }?.let { add(it) }
            JournalStore(dir).load(id)?.outputUri?.takeIf { it.startsWith("content:") }?.let { add(it) }
        }.distinct()
        uris.forEach { uri -> runCatching { resolver.delete(Uri.parse(uri), null) } }
        partFile(id).delete()
        JournalStore(dir).delete(id)
        if (localPath != null && !localPath.startsWith("content:")) {
            val file = File(localPath)
            if (file.parentFile?.parentFile == dir || file.parentFile == dir) file.delete()
        }
    }

    /** Write target for a transfer. Positioned writes let chunks land out of order. */
    interface OutputTarget {
        /** True when the target already holds bytes a previous attempt wrote. */
        val resumed: Boolean

        fun length(): Long
        fun positionedChannel(totalBytes: Long): FileChannel
        fun outputStream(): OutputStream
        fun openForVerification(): InputStream

        /** Makes the file visible in Downloads; returns the value for [com.dzynova.netfusion.model.DownloadTask.localPath]. */
        fun publish(): String
        fun delete()
        fun uriString(): String?

        /** Releases any descriptor the target holds open. Called after the channel closes. */
        fun close()
    }

    /** App-private file target used below Android 10. */
    private class FileOutput(
        home: File,
        private val part: File,
        override val resumed: Boolean,
        private val fileName: String,
        private val contentType: String?,
    ) : OutputTarget {
        private val dir = home

        override fun length(): Long = part.length()

        override fun positionedChannel(totalBytes: Long): FileChannel =
            RandomAccessFile(part, "rw").apply { setLength(totalBytes) }.channel

        override fun outputStream(): OutputStream = FileOutputStream(part)
        override fun openForVerification(): InputStream = part.inputStream()

        override fun publish(): String {
            val category = FileCategory.categorize(fileName, contentType)
            val categoryDir = File(dir, category.folder).apply { mkdirs() }
            val finalFile = unique(File(categoryDir, safeName(fileName)))
            if (!part.renameTo(finalFile)) {
                part.copyTo(finalFile, overwrite = true)
                part.delete()
            }
            return finalFile.absolutePath
        }

        override fun delete() {
            part.delete()
        }

        override fun close() {
            // The RandomAccessFile behind the channel closes its own descriptor.
        }

        override fun uriString(): String? = null

        private fun unique(file: File): File {
            if (!file.exists()) return file
            val name = file.nameWithoutExtension
            val extension = file.extension.takeIf { it.isNotEmpty() }?.let { ".$it" } ?: ""
            var index = 1
            while (true) {
                val candidate = File(file.parentFile, "$name ($index)$extension")
                if (!candidate.exists()) return candidate
                index++
            }
        }
    }

    /**
     * Document created inside the user-chosen SAF tree. The provider owns naming collisions
     * and visibility; there is no pending flag to publish, so completion just keeps the URI.
     */
    private class TreeDocumentOutput(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val fileName: String,
        private val contentType: String?,
        override val resumed: Boolean,
    ) : OutputTarget {

        private var openPfd: ParcelFileDescriptor? = null

        override fun length(): Long = documentSize(resolver, uri) ?: 0L
        override fun openForVerification(): InputStream = resolver.openInputStream(uri)
            ?: throw IOException("Could not read the file for SHA-256 verification.")

        override fun positionedChannel(totalBytes: Long): FileChannel {
            val pfd = resolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Could not open the file in the chosen folder.")
            openPfd = pfd
            return FileOutputStream(pfd.fileDescriptor).channel
        }

        override fun close() {
            openPfd?.let { pfd -> runCatching { pfd.close() } }
            openPfd = null
        }

        override fun outputStream(): OutputStream =
            resolver.openOutputStream(uri, "wt")
                ?: resolver.openOutputStream(uri, "w")
                ?: throw IOException("Could not open the file in the chosen folder.")

        override fun publish(): String = uri.toString()

        override fun delete() {
            runCatching { resolver.delete(uri, null) }
        }

        override fun uriString(): String = uri.toString()

        companion object {
            fun create(
                resolver: ContentResolver,
                treeUri: Uri,
                fileName: String,
                contentType: String?,
                totalBytes: Long,
            ): TreeDocumentOutput {
                val created = try {
                    val parent = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        DocumentsContract.getTreeDocumentId(treeUri),
                    )
                    DocumentsContract.createDocument(
                        resolver,
                        parent,
                        mimeFor(fileName, contentType),
                        safeName(fileName),
                    )
                } catch (failure: Exception) {
                    throw IOException("Could not create the file in the chosen folder.", failure)
                } ?: throw IOException("Could not create the file in the chosen folder.")

                try {
                    extendToSize(resolver, created, totalBytes, "Could not create the file in the chosen folder.")
                    return TreeDocumentOutput(resolver, created, fileName, contentType, resumed = false)
                } catch (failure: Throwable) {
                    runCatching { resolver.delete(created, null) }
                    throw failure
                }
            }
        }
    }

    /** Pending item in the shared Downloads collection, published when the transfer ends. */
    private class MediaStoreOutput(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val fileName: String,
        private val contentType: String?,
        /** Only a reattached pending item holds bytes from an earlier attempt. */
        override val resumed: Boolean,
    ) : OutputTarget {

        /** The descriptor behind the open channel, released by [close] after it closes. */
        private var openPfd: ParcelFileDescriptor? = null

        override fun length(): Long = querySize(resolver, uri) ?: 0L
        override fun openForVerification(): InputStream = resolver.openInputStream(uri)
            ?: throw IOException("Could not read the file for SHA-256 verification.")

        override fun positionedChannel(totalBytes: Long): FileChannel {
            // Size was already validated when the target was opened; re-querying here races
            // the MediaStore row update behind the write that created the file.
            val pfd = resolver.openFileDescriptor(uri, "rw")
                ?: throw IOException("Could not open the file in Downloads.")
            openPfd = pfd
            return FileOutputStream(pfd.fileDescriptor).channel
        }

        override fun close() {
            // The channel closed the raw descriptor; release the wrapper too so it is not
            // left to finalization (which would close the same fd a second time).
            openPfd?.let { pfd -> runCatching { pfd.close() } }
            openPfd = null
        }

        override fun outputStream(): OutputStream =
            resolver.openOutputStream(uri, "wt")
                ?: throw IOException("Could not open the file in Downloads.")

        override fun publish(): String {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, values, null, null)
            return uri.toString()
        }

        override fun delete() {
            runCatching { resolver.delete(uri, null) }
        }

        override fun uriString(): String = uri.toString()

        companion object {
            fun create(
                resolver: ContentResolver,
                fileName: String,
                contentType: String?,
                totalBytes: Long,
            ): MediaStoreOutput {
                val category = FileCategory.categorize(fileName, contentType)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, safeName(fileName))
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeFor(fileName, contentType))
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/NetFusion/${category.folder}",
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Could not create the file in Downloads.")

                // Extend to the final size up front so chunks can be written at any offset.
                try {
                    if (totalBytes > 0L) {
                        val pfd = resolver.openFileDescriptor(uri, "rw")
                            ?: throw IOException("Could not create the file in Downloads.")
                        try {
                            FileOutputStream(pfd.fileDescriptor).use { output ->
                                output.channel.write(ByteBuffer.wrap(byteArrayOf(0)), totalBytes - 1)
                            }
                        } finally {
                            runCatching { pfd.close() }
                        }
                    }
                    return MediaStoreOutput(resolver, uri, fileName, contentType, resumed = false)
                } catch (failure: Throwable) {
                    runCatching { resolver.delete(uri, null) }
                    throw failure
                }
            }
        }
    }
}

private const val MEDIA_STORE_AUTHORITY = "media"

private fun documentSize(resolver: ContentResolver, uri: Uri): Long? =
    runCatching {
        resolver.openFileDescriptor(uri, "r")?.use { pfd -> pfd.statSize }
    }.getOrNull()?.takeIf { it >= 0L }

private fun extendToSize(
    resolver: ContentResolver,
    uri: Uri,
    totalBytes: Long,
    errorMessage: String,
) {
    if (totalBytes <= 0L) return
    val pfd = resolver.openFileDescriptor(uri, "rw") ?: throw IOException(errorMessage)
    ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { output ->
        output.channel.write(ByteBuffer.wrap(byteArrayOf(0)), totalBytes - 1)
    }
}

private fun querySize(resolver: ContentResolver, uri: Uri): Long? =
    runCatching {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }.getOrNull()

private fun mimeFor(fileName: String, contentType: String?): String {
    val explicit = contentType?.substringBefore(';')?.trim().takeUnless { it.isNullOrEmpty() }
    if (explicit != null) return explicit
    val ext = fileName.substringAfterLast('.', "").lowercase()
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

private fun safeName(name: String): String {
    val cleaned = name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_").trim().trim('.')
    return cleaned.ifBlank { "download-${System.currentTimeMillis()}.bin" }.take(160)
}
