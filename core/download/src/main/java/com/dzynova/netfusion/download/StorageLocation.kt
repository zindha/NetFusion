package com.dzynova.netfusion.download

import android.net.Uri
import android.provider.DocumentsContract

/** Human-readable label for a persisted SAF tree URI, used by Settings. */
fun storageFolderLabel(treeUri: String?): String? {
    if (treeUri.isNullOrBlank()) return null
    return runCatching {
        treeLabelFromDocumentId(DocumentsContract.getTreeDocumentId(Uri.parse(treeUri)))
    }.getOrNull()?.takeIf { it.isNotBlank() }
}

internal fun treeLabelFromDocumentId(documentId: String): String {
    val volume = documentId.substringBefore(':', "")
    val path = documentId.substringAfter(':', documentId).trim('/')
    val root = when (volume) {
        "primary" -> "Internal storage"
        "" -> null
        else -> "Storage $volume"
    }
    return listOfNotNull(root, path.takeIf { it.isNotEmpty() })
        .joinToString("/")
        .ifBlank { documentId }
}
