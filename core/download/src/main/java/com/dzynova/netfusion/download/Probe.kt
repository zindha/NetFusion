package com.dzynova.netfusion.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class ProbeResult(
    val finalUrl: String,
    val fileName: String,
    val totalBytes: Long,
    val supportsRanges: Boolean,
    val etag: String?,
    val lastModified: String?,
    val contentType: String?,
)

/** Parsed `Content-Range: bytes 0-0/1234` header. */
object ContentRange {
    data class Parsed(val start: Long, val endInclusive: Long, val total: Long?)

    private val regex = Regex("""bytes\s+(\d+)-(\d+)\s*/\s*(\d+|\*)""", RegexOption.IGNORE_CASE)

    fun parse(value: String?): Parsed? {
        val match = regex.find(value ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalText = match.groupValues[3]
        val total = if (totalText == "*") null else totalText.toLongOrNull()
        return Parsed(start, end, total)
    }
}

/**
 * Asks a host whether it can serve byte ranges.
 *
 * We request `bytes=0-0` rather than trusting `Accept-Ranges`, because plenty of servers
 * advertise ranges and then answer 200 with the whole file.
 */
class RemoteProber {

    suspend fun probe(url: String, client: OkHttpClient): ProbeResult = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=0-0")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", USER_AGENT)
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code == 416) {
                throw IOException("The server rejected a byte-range request for this file.")
            }
            if (!response.isSuccessful) {
                throw IOException("The server answered HTTP ${response.code}.")
            }

            val encoding = response.header("Content-Encoding")
            if (encoding != null && !encoding.equals("identity", ignoreCase = true)) {
                throw IOException(
                    "This server compresses the file on the fly ($encoding), so it cannot be split across links.",
                )
            }

            val finalUrl = response.request.url.toString()
            val contentType = response.header("Content-Type")
            val etag = response.header("ETag")
            val lastModified = response.header("Last-Modified")
            val fileName = fileNameFrom(response.header("Content-Disposition"), finalUrl, contentType)

            if (response.code == 206) {
                val range = ContentRange.parse(response.header("Content-Range"))
                    ?: throw IOException("The server sent a range response without a size.")
                val total = range.total
                    ?: throw IOException("The server did not report the full file size.")
                if (total <= 0L) throw IOException("The file is empty.")
                ProbeResult(
                    finalUrl = finalUrl,
                    fileName = fileName,
                    totalBytes = total,
                    supportsRanges = true,
                    etag = etag,
                    lastModified = lastModified,
                    contentType = contentType,
                )
            } else {
                val length = response.header("Content-Length")?.toLongOrNull() ?: 0L
                // No Content-Length here is fine — many hosts only send it once the full
                // GET streams. Start anyway as a single stream; the engine back-fills the
                // size from the streaming response's Content-Length when it arrives.
                if (length < 0L) throw IOException("The server reported a negative file size.")
                ProbeResult(
                    finalUrl = finalUrl,
                    fileName = fileName,
                    totalBytes = length,
                    supportsRanges = false,
                    etag = etag,
                    lastModified = lastModified,
                    contentType = contentType,
                )
            }
        }
    }

    private fun fileNameFrom(disposition: String?, finalUrl: String, contentType: String?): String {
        if (disposition != null) {
            val encoded = Regex("""filename\*\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
                .find(disposition)?.groupValues?.get(1)?.trim()?.trim('"')
            if (!encoded.isNullOrBlank()) {
                val value = encoded.substringAfter("''", encoded)
                sanitize(decode(value))
                    .takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
            val plain = Regex("filename\\s*=\\s*\"([^\"]+)\"", RegexOption.IGNORE_CASE)
                .find(disposition)?.groupValues?.get(1)
                ?: Regex("""filename\s*=\s*([^;]+)""", RegexOption.IGNORE_CASE)
                    .find(disposition)?.groupValues?.get(1)?.trim()?.trim('"')
            if (!plain.isNullOrBlank()) {
                sanitize(decode(plain))
                    .takeIf { it.isNotBlank() }
                    ?.let { return it }
            }
        }

        val segment = runCatching { finalUrl.substringAfterLast('/').substringBefore('?') }.getOrNull()
        if (!segment.isNullOrBlank()) {
            sanitize(decode(segment)).takeIf { it.isNotBlank() }?.let { return it }
        }

        val extension = when {
            contentType?.contains("zip", true) == true -> ".zip"
            contentType?.contains("pdf", true) == true -> ".pdf"
            contentType?.contains("apk", true) == true -> ".apk"
            else -> ".bin"
        }
        return "download-${System.currentTimeMillis()}$extension"
    }

    @Suppress("DEPRECATION")
    private fun decode(value: String): String = runCatching {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    }.getOrDefault(value)

    private fun sanitize(name: String): String =
        name.replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .trim()
            .trim('.')
            .take(120)

    companion object {
        const val USER_AGENT = "NetFusion/1.0 (Android)"
    }
}
