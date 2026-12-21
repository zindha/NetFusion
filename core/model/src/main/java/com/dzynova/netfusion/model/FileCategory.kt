package com.dzynova.netfusion.model

/** On-device file categories derived from name + reported type (no content sniffing). */
enum class FileCategory(
    val label: String,
    val folder: String,
    val glyph: String,
) {
    VIDEO("Videos", "Videos", "V"),
    AUDIO("Music", "Music", "M"),
    IMAGE("Images", "Images", "I"),
    ARCHIVE("Archives", "Archives", "A"),
    DOCUMENT("Documents", "Documents", "D"),
    APP("Apps", "Apps", "P"),
    OTHER("Other", "Other", "•");

    companion object {
        fun categorize(fileName: String, contentType: String? = null): FileCategory {
            val ext = fileName.substringAfterLast('.', "")
                .substringBefore('?')
                .lowercase()
                .takeIf { it.isNotEmpty() && it.length <= 5 }
            val mime = contentType?.lowercase().orEmpty()

            return when {
                mime.startsWith("video/") || ext in VIDEO_EXTS -> VIDEO
                mime.startsWith("audio/") || ext in AUDIO_EXTS -> AUDIO
                mime.startsWith("image/") || ext in IMAGE_EXTS -> IMAGE
                ext in ARCHIVE_EXTS || mime.contains("zip") || mime.contains("tar") ||
                    mime.contains("gzip") -> ARCHIVE
                ext in DOCUMENT_EXTS || mime.startsWith("text/") ||
                    mime.contains("pdf") || mime.contains("document") -> DOCUMENT
                ext in APP_EXTS || mime.contains("android.package-archive") ||
                    mime.contains("application/vnd") && ext in setOf("apk", "aab", "deb", "dmg") -> APP
                else -> OTHER
            }
        }

        private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "mov", "avi", "ts", "m4v", "flv", "3gp")
        private val AUDIO_EXTS = setOf("mp3", "flac", "wav", "ogg", "opus", "m4a", "aac", "wma")
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "avif", "svg", "bmp", "tif", "tiff")
        private val ARCHIVE_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "z")
        private val DOCUMENT_EXTS = setOf("pdf", "txt", "doc", "docx", "md", "epub", "rtf", "odt", "xls", "xlsx", "csv", "ppt", "pptx")
        private val APP_EXTS = setOf("apk", "aab", "apks", "deb", "dmg", "pkg", "exe", "msi")
    }
}
