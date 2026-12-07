package com.droidllm.core.model

import java.util.Locale

private val BYTE_UNITS = arrayOf("KB", "MB", "GB", "TB")

/**
 * Formats a byte count as a compact 1024-based label, e.g. `820 B`, `1.4 MB` or `3.0 GB`.
 *
 * The single implementation shared by the library, chat and download surfaces so their figures read
 * the same (`docs/10-code-review-plan.md` §7). Values under a kibibyte keep whole bytes.
 */
fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    var value = bytes.toDouble()
    var unit = -1
    do {
        value /= 1024.0
        unit++
    } while (value >= 1024.0 && unit < BYTE_UNITS.lastIndex)
    return String.format(Locale.US, "%.1f %s", value, BYTE_UNITS[unit])
}
