package com.dzynova.netfusion.download

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.security.MessageDigest

private val sha256Pattern = Regex("[0-9a-fA-F]{64}")

fun validOptionalSha256(value: String): Boolean = value.isBlank() || sha256Pattern.matches(value.trim())

internal class ChecksumMismatch : IOException("SHA-256 mismatch. Check the source and checksum before retrying.")

/** Read in file order after all writers close, including chunks saved before a restart. */
internal suspend fun DownloadStore.OutputTarget.verifyAndPublish(expected: String?): String {
    if (expected != null) {
        val digest = MessageDigest.getInstance("SHA-256")
        val context = currentCoroutineContext()
        openForVerification().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        if (!actual.equals(expected, ignoreCase = true)) throw ChecksumMismatch()
    }
    currentCoroutineContext().ensureActive()
    return publish()
}
