package com.dzynova.netfusion.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.net.toUri
import java.io.FileNotFoundException

/**
 * Read-only bridge that lets another app view a completed download stored under a SAF
 * document URI. SAF document URIs belong to the system provider, so an app cannot hand
 * them to a third-party viewer with FLAG_GRANT_READ_URI_PERMISSION; this provider owns a
 * grantable URI and streams the source descriptor to the viewer instead.
 */
class DocumentProxyProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? {
        val source = sourceUri(uri) ?: return null
        return runCatching { context?.contentResolver?.getType(source) }.getOrNull()
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (!mode.startsWith("r")) throw FileNotFoundException("Read-only provider.")
        val source = sourceUri(uri) ?: throw FileNotFoundException("Missing source document.")
        return context?.contentResolver?.openFileDescriptor(source, "r")
            ?: throw FileNotFoundException("Could not open the downloaded file.")
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val source = sourceUri(uri) ?: return null
        val resolver = context?.contentResolver ?: return null
        val columns = projection?.takeIf { it.isNotEmpty() }
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)

        var displayName: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(
                source,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        displayName = cursor.getString(nameIndex)
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        }

        val cursor = MatrixCursor(columns)
        cursor.addRow(
            Array<Any?>(columns.size) { index ->
                when (columns[index]) {
                    OpenableColumns.DISPLAY_NAME ->
                        displayName ?: source.lastPathSegment ?: "download"
                    OpenableColumns.SIZE -> size
                    else -> null
                }
            },
        )
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private fun sourceUri(proxyUri: Uri): Uri? {
        val raw = proxyUri.getQueryParameter(SOURCE)?.takeIf { it.isNotBlank() } ?: return null
        val source = runCatching { raw.toUri() }.getOrNull() ?: return null
        return source.takeIf { it.scheme == "content" }
    }

    private companion object {
        const val SOURCE = "uri"
    }
}
