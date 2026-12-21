package com.dzynova.netfusion.ui

import java.util.Locale
import kotlin.math.max

fun formatBytes(bytes: Long): String = when {
    bytes < 1_024L -> "$bytes B"
    bytes < 1_024L * 1_024L -> String.format(Locale.US, "%.0f KB", bytes / 1_024.0)
    bytes < 1_024L * 1_024L * 1_024L -> String.format(Locale.US, "%.1f MB", bytes / (1_024.0 * 1_024.0))
    else -> String.format(Locale.US, "%.2f GB", bytes / (1_024.0 * 1_024.0 * 1_024.0))
}

fun formatSpeed(bytesPerSecond: Long): String = "${formatBytes(max(bytesPerSecond, 0L))}/s"

fun formatEta(remainingBytes: Long, bytesPerSecond: Long): String {
    if (bytesPerSecond <= 0L || remainingBytes <= 0L) return "—"
    val seconds = remainingBytes / bytesPerSecond
    return when {
        seconds < 60 -> "${seconds}s"
        seconds < 3_600 -> "${seconds / 60}m ${seconds % 60}s"
        else -> "${seconds / 3_600}h ${(seconds % 3_600) / 60}m"
    }
}

fun formatPercent(fraction: Float): String = "${(fraction * 100f).toInt().coerceIn(0, 100)}%"

fun formatMbpsFromKbps(kbps: Int): String =
    if (kbps <= 0) "—" else String.format(Locale.US, "%.0f Mbps", kbps / 1_000.0)

/** One-decimal megabytes per second, the instrument's working unit. */
fun formatMbPerSecond(bytesPerSecond: Long): String =
    String.format(Locale.US, "%.1f", max(bytesPerSecond, 0L) / (1024.0 * 1024.0))
