package com.crosssend.app.util

import java.util.Locale

fun formatFileSize(bytes: Long, locale: Locale = Locale.getDefault()): String {
    if (bytes <= 0L) return "0 B"
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    return if (mb >= 1.0) {
        String.format(locale, "%.1f MB", mb)
    } else {
        String.format(locale, "%.0f KB", kb)
    }
}
