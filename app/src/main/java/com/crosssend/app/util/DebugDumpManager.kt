package com.crosssend.app.util

import android.content.Context
import androidx.core.content.edit
import com.crosssend.app.converter.ExtractedArticle
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object DebugDumpManager {
    private const val TAG = "CrossSendDebug"
    private const val PREFS_NAME = "crosssend_prefs"
    private const val PREF_DEBUG_ENABLED = "debug_dump_enabled"
    private const val PREF_DEBUG_ENABLED_AT = "debug_dump_enabled_at"
    private const val AUTO_DISABLE_MS = 24L * 60L * 60L * 1000L
    private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val HIDDEN_INPUT_REGEX = Regex("<input[^>]*type=[\"']?hidden[\"']?[^>]*>", RegexOption.IGNORE_CASE)
    private val SCRIPT_BLOCK_REGEX = Regex("<script\\b[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE)

    fun getDumpsRootDir(context: Context): File {
        return File(context.cacheDir, "debug_dumps").apply { mkdirs() }
    }

    fun getDebugDir(context: Context): File = getDumpsRootDir(context)

    fun isEnabled(context: Context): Boolean = isDebugDumpEnabled(context)

    fun isDebugDumpEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_DEBUG_ENABLED, false)) return false
        val enabledAt = prefs.getLong(PREF_DEBUG_ENABLED_AT, 0L)
        if (enabledAt > 0L && System.currentTimeMillis() - enabledAt > AUTO_DISABLE_MS) {
            prefs.edit { putBoolean(PREF_DEBUG_ENABLED, false) }
            return false
        }
        return true
    }

    fun setDebugDumpEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit {
                putBoolean(PREF_DEBUG_ENABLED, enabled)
                if (enabled) {
                    putLong(PREF_DEBUG_ENABLED_AT, System.currentTimeMillis())
                } else {
                    remove(PREF_DEBUG_ENABLED_AT)
                }
            }
    }

    private val SECRET_QUERY_PARAM_REGEX =
        Regex("(?i)([?&](?:token|access_token|auth|sig|signature|key|api_key|apikey|secret|password|pwd)=)[^&\\s\"'<>]+")

    private fun redactDumpText(raw: String): String {
        return raw
            .replace(SCRIPT_BLOCK_REGEX, "<!-- redacted-script -->")
            .replace(HIDDEN_INPUT_REGEX, "<!-- redacted-hidden-input -->")
            .replace(EMAIL_REGEX, "<redacted-email>")
            .replace(SECRET_QUERY_PARAM_REGEX, "$1<redacted>")
    }

    fun pruneOldDumps(context: Context) {
        try {
            val legacyInternal = File(context.filesDir, "debug_dumps")
            if (legacyInternal.exists()) legacyInternal.deleteRecursively()
            val cutoff = System.currentTimeMillis() - 7 * 24 * 3600 * 1000L
            val rootDir = getDumpsRootDir(context)
            rootDir.listFiles()?.forEach { file ->
                if (file.isDirectory && file.lastModified() < cutoff) {
                    file.deleteRecursively()
                }
            }
        } catch (e: Exception) {
            SafeLogger.w(TAG, "Failed to cleanup old debug dumps", e)
        }
    }

    fun clearAllDumps(context: Context): Int {
        try {
            val legacyInternal = File(context.filesDir, "debug_dumps")
            if (legacyInternal.exists()) legacyInternal.deleteRecursively()
            context.getExternalFilesDir(null)?.let {
                val legacy = File(it, "debug_dumps")
                if (legacy.exists()) legacy.deleteRecursively()
            }
        } catch (e: Exception) {
            SafeLogger.w(TAG, "Failed to clear legacy debug dumps", e)
        }
        val dir = getDumpsRootDir(context)
        val files = dir.listFiles() ?: return 0
        var count = 0
        for (f in files) {
            if (f.deleteRecursively()) count++
        }
        return count
    }

    fun getDumpCount(context: Context): Int {
        val dir = getDumpsRootDir(context)
        return dir.listFiles()?.filter { it.isDirectory }?.size ?: 0
    }

    fun dumpItem(
        context: Context,
        sourceType: String, // "WEB_URL", "HTML_SHARE", "TEXT_SHARE", "RSS_FEED", "FILE"
        sourceUrl: String?,
        inputSubject: String?,
        rawInput: String,
        article: ExtractedArticle?,
        epubFile: File?
    ) {
        if (!isDebugDumpEnabled(context)) return

        try {
            // Delete legacy external debug dumps if present
            try {
                context.getExternalFilesDir(null)?.let { externalBase ->
                    val legacyExternalDir = File(externalBase, "debug_dumps")
                    if (legacyExternalDir.exists()) {
                        legacyExternalDir.deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                SafeLogger.w(TAG, "Failed to clean legacy external debug dumps", e)
            }

            // Cleanup dumps older than 7 days
            pruneOldDumps(context)

            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val opaqueSuffix = java.util.UUID.randomUUID().toString().take(8)
            val dumpDir = File(getDumpsRootDir(context), "${timestamp}_${opaqueSuffix}").apply { mkdirs() }

            // 1. Raw Input (redacted)
            val isHtml = rawInput.trim().startsWith("<") || sourceType.contains("HTML") || sourceType.contains("WEB") || sourceType.contains("RSS")
            val inputFileName = if (isHtml) "input_raw.html" else "input_raw.txt"
            File(dumpDir, inputFileName).writeText(redactDumpText(rawInput))

            // 2. Metadata (redacted)
            val metaBuilder = StringBuilder()
            metaBuilder.appendLine("=== CROSSSEND DEBUG DUMP ===")
            metaBuilder.appendLine("Timestamp: $timestamp")
            metaBuilder.appendLine("Source Type: $sourceType")
            metaBuilder.appendLine("Source URL: ${sourceUrl?.let { SafeLogger.sanitizeMessage(SafeLogger.redactUrl(it)) } ?: "n/a"}")
            metaBuilder.appendLine("Word Count: ${article?.wordCount ?: 0}")
            metaBuilder.appendLine("Reading Time: ${article?.readingTimeMinutes ?: 0} min")
            metaBuilder.appendLine("Lead Image URL: ${article?.leadImageUrl?.let { SafeLogger.sanitizeMessage(SafeLogger.redactUrl(it)) } ?: "n/a"}")
            metaBuilder.appendLine("Inline Images Count: ${article?.imageUrls?.size ?: 0}")
            metaBuilder.appendLine("")
            val epubSize = if (epubFile != null && epubFile.exists()) "${epubFile.length()} bytes" else "n/a"
            metaBuilder.appendLine("Output EPUB: ${epubFile?.absolutePath?.let { SafeLogger.redactPath(it) } ?: "n/a"} ($epubSize)")

            File(dumpDir, "metadata.txt").writeText(metaBuilder.toString())

            // 3. Extracted Clean HTML (redacted)
            if (article != null && article.contentHtml.isNotBlank()) {
                File(dumpDir, "extracted_clean.html").writeText(redactDumpText(article.contentHtml))
            }

            // Enforce max 10 retained dump directories
            try {
                val dirs = getDumpsRootDir(context).listFiles()
                    ?.filter { it.isDirectory }
                    ?.sortedBy { it.lastModified() }
                    ?.toMutableList()
                if (dirs != null) {
                    while (dirs.size > 10) {
                        dirs.removeAt(0).deleteRecursively()
                    }
                }
            } catch (e: Exception) {
                SafeLogger.w(TAG, "Failed to prune excess debug dumps", e)
            }

            SafeLogger.d(TAG, "Debug dump recorded: ${SafeLogger.redactPath(dumpDir.absolutePath)}")
        } catch (e: Exception) {
            SafeLogger.e(TAG, "Failed to record debug dump", e)
        }
    }
}
