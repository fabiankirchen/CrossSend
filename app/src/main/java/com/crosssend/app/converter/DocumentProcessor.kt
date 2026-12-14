package com.crosssend.app.converter

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.crosssend.app.CrossSendApp
import com.crosssend.app.MainActivity
import com.crosssend.app.R
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.local.DomainHostUtils
import com.crosssend.app.data.local.DomainPreferenceEntity
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.model.SyncResult
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.data.settings.AppSettings
import com.crosssend.app.network.RssItem
import com.crosssend.app.network.WebDavClient
import com.crosssend.app.util.DateUtils
import com.crosssend.app.util.SafeLogger
import com.crosssend.app.util.UrlSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

data class StagedShareFile(
    val file: File,
    val displayName: String,
    val mimeType: String?
)

sealed interface ShareProcessOutcome {
    data object Success : ShareProcessOutcome
    data object PaywallOrLoginRequired : ShareProcessOutcome
    data class RetryableError(val message: String) : ShareProcessOutcome
    data class PermanentError(val message: String) : ShareProcessOutcome
}

class DocumentProcessor(private val context: Context) {
    private val tag = "DocumentProcessor"
    private val notificationCounter = AtomicInteger(1000)
    private val imageOptimizer: EInkImageOptimizer by lazy {
        (context.applicationContext as? CrossSendApp)?.imageOptimizer ?: EInkImageOptimizer(context)
    }

    companion object {
        const val CHANNEL_ID = "crosssend_progress_silent_v1"
        const val CHANNEL_ALERTS_ID = "crosssend_alerts_silent_v1"
        const val CHANNEL_ACTION_REQUIRED_ID = "crosssend_action_required_v1"
        internal const val MAX_ACSM_BYTES = 2 * 1024 * 1024
        internal const val MAX_HTML_BYTES = 15 * 1024 * 1024
        internal const val MAX_SLEEP_IMAGE_BYTES = 25 * 1024 * 1024
        internal const val MAX_FILE_COPY_BYTES = 150L * 1024 * 1024

        internal fun hasZipMagicBytes(file: File): Boolean {
            if (!file.exists() || file.length() < 4L) return false
            val header = ByteArray(4)
            val read = try {
                file.inputStream().use { it.read(header) }
            } catch (_: Exception) {
                return false
            }
            return read >= 4 &&
                header[0] == 0x50.toByte() &&
                header[1] == 0x4B.toByte() &&
                header[2] == 0x03.toByte() &&
                header[3] == 0x04.toByte()
        }

        internal fun readBoundedBytes(input: InputStream, maxBytes: Int): ByteArray? {
            if (maxBytes < 0) return null
            val buffer = ByteArray(8192)
            val out = ByteArrayOutputStream()
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (total > maxBytes - read) {
                    return null
                }
                total += read
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        internal fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long): Long {
            if (maxBytes < 0L) return -1L
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                if (total > maxBytes - read) {
                    return -1L
                }
                output.write(buffer, 0, read)
                total += read
            }
            output.flush()
            return total
        }

        fun isSafeSharedUri(context: Context, uri: Uri): Boolean {
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme == "content") {
                return isSafeSharedContentAuthority(uri.authority, context.packageName)
            }
            // Reject file:// and all other schemes to prevent symlink TOCTOU and private-storage exposure
            return false
        }

        internal fun isSafeSharedContentAuthority(authority: String?, packageName: String): Boolean {
            val cleanAuthority = authority?.substringAfterLast('@')?.trim()?.lowercase(Locale.ROOT) ?: ""
            if (cleanAuthority.isBlank()) return false
            return !cleanAuthority.startsWith(packageName.lowercase(Locale.ROOT))
        }

        internal fun isSafeSharedFilePath(
            canonicalPath: String,
            packageName: String,
            privateDirs: List<String>,
            externalStorageRoots: List<String>
        ): Boolean {
            val blockedSystemRoots = listOf("/proc", "/sys", "/dev", "/data")
            if (blockedSystemRoots.any { root -> canonicalPath == root || canonicalPath.startsWith("$root/") }) {
                return false
            }
            if (privateDirs.any { dir -> canonicalPath == dir || canonicalPath.startsWith("$dir/") }) {
                return false
            }
            if (canonicalPath.contains("/data/data/$packageName") ||
                (canonicalPath.contains("/data/user/") && canonicalPath.contains(packageName))
            ) {
                return false
            }
            return externalStorageRoots.any { root ->
                canonicalPath.startsWith("$root/")
            }
        }

        fun normalizeExternalHttpsUrl(rawUrl: String, stripTracking: Boolean = true): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return trimmed
            val normalized = when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
                !trimmed.contains("://") -> "https://$trimmed"
                else -> trimmed
            }
            return if (stripTracking) UrlSanitizer.stripTrackingParams(normalized) else normalized
        }

        internal fun isDeduplicatableSourceUrl(sourceUrl: String?): Boolean {
            val trimmed = sourceUrl?.trim() ?: return false
            if (trimmed.isBlank()) return false
            return !trimmed.equals("https://crosssend.local", ignoreCase = true)
        }

        internal fun isRetryableShareException(e: Throwable): Boolean {
            if (e is CancellationException ||
                e is PaywallOrLoginRequiredException ||
                e is IllegalArgumentException ||
                e is SecurityException
            ) {
                return false
            }
            if (e is java.io.IOException) {
                val msg = e.message.orEmpty()
                if (msg.startsWith("HTTP 4") ||
                    msg.startsWith("Blocked ") ||
                    msg.contains("exceeds limit", ignoreCase = true) ||
                    msg.contains("exceeds maximum allowed size", ignoreCase = true)
                ) {
                    return false
                }
                return true
            }
            return false
        }
    }

    fun isSafeSharedUri(uri: Uri): Boolean = Companion.isSafeSharedUri(context, uri)

    init {
        createNotificationChannel()
    }

    fun nextNotificationId(): Int = notificationCounter.incrementAndGet()

    suspend fun cleanupOrphanedCacheFiles(maxAgeMs: Long = 30L * 60L * 1000L) {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val stalePrefixes = listOf(
            "xtch_build_",
            "xtch_stream_",
            "pdf_cover_",
            "pdf_staged_",
            "pdf_xtch_pages_",
            "sd_upload_",
            "sd_transfer_",
            "font_",
            "pdf_extract_",
            "crosspoint_text_",
            "crosspoint_bin_",
            "img_dl_",
            "xtch_with_cover_",
            "xtch_cover_src_"
        )
        try {
            context.cacheDir.listFiles()?.forEach { f ->
                if (f.isFile && stalePrefixes.any { f.name.startsWith(it) } && f.lastModified() < cutoff) {
                    f.delete()
                }
            }
            val incomingSharesDir = File(context.cacheDir, "incoming_shares")
            if (incomingSharesDir.exists() && incomingSharesDir.isDirectory) {
                incomingSharesDir.listFiles()?.forEach { child ->
                    if (child.lastModified() < cutoff) {
                        child.deleteRecursively()
                    }
                }
            }
            val epubImagesDir = File(context.cacheDir, "epub_images")
            if (epubImagesDir.exists() && epubImagesDir.isDirectory) {
                epubImagesDir.listFiles()?.forEach { child ->
                    if (child.isFile && child.lastModified() < cutoff) {
                        child.delete()
                    }
                }
            }
            listOf("rss_thumbs", "covers").forEach { cacheSub ->
                val subDir = File(context.cacheDir, cacheSub)
                if (subDir.exists() && subDir.isDirectory) {
                    subDir.listFiles()?.forEach { child ->
                        if (child.isFile && child.name.endsWith(".tmp") && child.lastModified() < cutoff) {
                            child.delete()
                        }
                    }
                }
            }
            val libraryDir = CrossSendApp.instance.libraryDir
            if (libraryDir.exists() && libraryDir.isDirectory) {
                libraryDir.listFiles()?.forEach { subDir ->
                    if (subDir.isDirectory) {
                        subDir.listFiles()?.forEach { file ->
                            if (file.isFile && file.name.endsWith(".tmp") && file.lastModified() < cutoff) {
                                file.delete()
                            }
                        }
                    }
                }
                val coversDir = File(libraryDir, "covers")
                if (coversDir.exists() && coversDir.isDirectory) {
                    val activeCoverNames = try {
                        CrossSendApp.instance.database.documentDao().getAllDocuments()
                            .mapTo(HashSet()) { com.crosssend.app.util.EpubCoverLoader.safeCoverFileName(it.fileName) + ".jpg" }
                    } catch (_: Exception) {
                        null
                    }
                    if (activeCoverNames != null) {
                        coversDir.listFiles()?.forEach { file ->
                            if (file.isFile && file.name.endsWith(".jpg") &&
                                file.name !in activeCoverNames &&
                                file.lastModified() < cutoff
                            ) {
                                file.delete()
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            SafeLogger.w(tag, "Failed to sweep orphaned cache files", e)
        }
    }

    private fun moveTempFileAtomically(tempFile: File, targetFile: File) {
        targetFile.parentFile?.mkdirs()
        if (!tempFile.renameTo(targetFile)) {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
        }
    }

    private fun currentSettings(): AppSettings {
        return try {
            CrossSendApp.instance.settingsRepository.settings.value
        } catch (_: Exception) {
            AppSettings()
        }
    }

    private fun shouldStripTracking(): Boolean = currentSettings().stripTrackingParams

    private fun resolveRemoteTargetFolder(docType: DocumentType, remoteFolderOverride: String?): String {
        val override = remoteFolderOverride?.trim()?.takeIf { it.isNotBlank() }
        if (override != null) {
            return WebDavClient.sanitizeRemotePath(override).trimEnd('/').ifBlank { "/" }
        }
        return currentSettings().defaultFolderFor(docType)
    }

    private fun buildRemoteFilePath(docType: DocumentType, fileName: String, remoteFolderOverride: String?): String {
        val folder = resolveRemoteTargetFolder(docType, remoteFolderOverride)
        return if (folder == "/") "/$fileName" else "$folder/$fileName"
    }

    private fun handleSyncOutcome(
        notificationId: Int,
        title: String,
        successSubtitle: String,
        result: SyncResult
    ) {
        when (result) {
            is SyncResult.Success -> showSuccessNotification(notificationId, title, successSubtitle)
            is SyncResult.Queued -> showSuccessNotification(notificationId, title, context.getString(R.string.proc_success_saved_for_sync))
            is SyncResult.Error -> showErrorNotification(notificationId, result.message)
        }
    }

    suspend fun handleShare(
        subject: String?,
        sharedText: String?,
        streamUri: Uri?,
        mimeType: String,
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true,
        suppressRetryableErrorNotification: Boolean = false
    ): ShareProcessOutcome = withContext(Dispatchers.IO) {
        val notificationId = nextNotificationId()
        try {
            if (streamUri != null && !isSafeSharedUri(streamUri)) {
                val msg = context.getString(R.string.proc_error_internal_access_denied)
                showErrorNotification(notificationId, msg)
                return@withContext ShareProcessOutcome.PermanentError(msg)
            }

            val trimmedText = sharedText?.trim()
            val urlRegex = "(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)".toRegex()
            val urlMatch = trimmedText?.let { urlRegex.find(it) }

            // Check if streamUri points to an explicit standalone document file (.pdf, .epub, .acsm).
            // Web browsers (Brave, Chrome, etc.) attach screenshot/thumbnail preview images (.png / .jpg)
            // to EXTRA_STREAM or clipData when sharing a web link via the Android system share sheet.
            // These screenshot thumbnails must NEVER override the web article URL!
            val streamFileName = streamUri?.let { getFileNameFromUri(it)?.lowercase() } ?: ""
            val isExplicitDocFile = streamUri != null && (
                streamFileName.endsWith(".pdf") ||
                streamFileName.endsWith(".epub") ||
                streamFileName.endsWith(".acsm") ||
                mimeType.contains("pdf", ignoreCase = true) ||
                mimeType.contains("epub", ignoreCase = true) ||
                mimeType.contains("adobe.adept", ignoreCase = true)
            )

            if (urlMatch != null && !isExplicitDocFile) {
                processWebUrlDetailed(
                    normalizeExternalHttpsUrl(urlMatch.value, stripTracking = shouldStripTracking()),
                    fallbackTitle = subject,
                    notificationId = notificationId,
                    triggerSync = triggerSync,
                    renderModeOverride = renderModeOverride,
                    remoteFolderOverride = remoteFolderOverride,
                    suppressRetryableErrorNotification = suppressRetryableErrorNotification
                )
            } else if (streamUri != null) {
                val isImage = streamFileName.endsWith(".png") || streamFileName.endsWith(".jpg") ||
                              streamFileName.endsWith(".jpeg") || streamFileName.endsWith(".webp") ||
                              mimeType.startsWith("image/", ignoreCase = true) ||
                              streamUri.toString().contains("screenshot", ignoreCase = true)

                if (isImage && urlMatch != null) {
                    processWebUrlDetailed(
                        normalizeExternalHttpsUrl(urlMatch.value, stripTracking = shouldStripTracking()),
                        fallbackTitle = subject,
                        notificationId = notificationId,
                        triggerSync = triggerSync,
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        suppressRetryableErrorNotification = suppressRetryableErrorNotification
                    )
                } else {
                    processFileUri(streamUri, mimeType, notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
                    ShareProcessOutcome.Success
                }
            } else if (!trimmedText.isNullOrBlank()) {
                if (urlMatch != null && (trimmedText == urlMatch.value || trimmedText.length < urlMatch.value.length + 300 || trimmedText.lines().size <= 3)) {
                    processWebUrlDetailed(
                        normalizeExternalHttpsUrl(urlMatch.value, stripTracking = shouldStripTracking()),
                        fallbackTitle = subject,
                        notificationId = notificationId,
                        triggerSync = triggerSync,
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        suppressRetryableErrorNotification = suppressRetryableErrorNotification
                    )
                } else if (isHtmlContent(trimmedText) || mimeType.contains("html", ignoreCase = true)) {
                    processHtmlContent(trimmedText, baseUrl = null, subject = subject, notificationId = notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
                    ShareProcessOutcome.Success
                } else {
                    processEmailOrText(subject, sharedText, notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
                    ShareProcessOutcome.Success
                }
            } else {
                val msg = context.getString(R.string.proc_error_no_shareable_content)
                showErrorNotification(notificationId, msg)
                ShareProcessOutcome.PermanentError(msg)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "handleShare failed", e)
            val errMsg = context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage))
            if (suppressRetryableErrorNotification && isRetryableShareException(e)) {
                dismissNotification(notificationId)
                ShareProcessOutcome.RetryableError(errMsg)
            } else {
                showErrorNotification(notificationId, errMsg)
                ShareProcessOutcome.PermanentError(errMsg)
            }
        }
    }

    suspend fun handleStagedShare(
        stagedFiles: List<StagedShareFile>,
        subject: String?,
        sharedText: String?,
        mimeType: String,
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true,
        cleanupStagedFiles: Boolean = true,
        suppressRetryableErrorNotification: Boolean = false
    ): ShareProcessOutcome = withContext(Dispatchers.IO) {
        val outcome = try {
            if (stagedFiles.isEmpty()) {
                handleShare(
                    subject = subject,
                    sharedText = sharedText,
                    streamUri = null,
                    mimeType = mimeType,
                    renderModeOverride = renderModeOverride,
                    remoteFolderOverride = remoteFolderOverride,
                    triggerSync = triggerSync,
                    suppressRetryableErrorNotification = suppressRetryableErrorNotification
                )
            } else if (stagedFiles.size == 1) {
                handleSingleStagedShare(
                    staged = stagedFiles.first(),
                    subject = subject,
                    sharedText = sharedText,
                    fallbackMimeType = mimeType,
                    notificationId = nextNotificationId(),
                    renderModeOverride = renderModeOverride,
                    remoteFolderOverride = remoteFolderOverride,
                    triggerSync = triggerSync,
                    suppressRetryableErrorNotification = suppressRetryableErrorNotification
                )
            } else {
                var firstRetryable: ShareProcessOutcome.RetryableError? = null
                var firstPermanent: ShareProcessOutcome.PermanentError? = null
                var hasPaywall = false
                for (staged in stagedFiles) {
                    val itemOutcome = handleSingleStagedShare(
                        staged = staged,
                        subject = subject,
                        sharedText = sharedText,
                        fallbackMimeType = mimeType,
                        notificationId = nextNotificationId(),
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        triggerSync = triggerSync,
                        suppressRetryableErrorNotification = suppressRetryableErrorNotification
                    )
                    when (itemOutcome) {
                        is ShareProcessOutcome.RetryableError -> if (firstRetryable == null) firstRetryable = itemOutcome
                        is ShareProcessOutcome.PermanentError -> if (firstPermanent == null) firstPermanent = itemOutcome
                        ShareProcessOutcome.PaywallOrLoginRequired -> hasPaywall = true
                        ShareProcessOutcome.Success -> Unit
                    }
                }
                firstRetryable
                    ?: firstPermanent
                    ?: if (hasPaywall) ShareProcessOutcome.PaywallOrLoginRequired else ShareProcessOutcome.Success
            }
        } catch (e: CancellationException) {
            throw e
        }
        if (cleanupStagedFiles && outcome !is ShareProcessOutcome.RetryableError) {
            cleanupStagedFiles(stagedFiles)
        }
        outcome
    }

    private suspend fun handleSingleStagedShare(
        staged: StagedShareFile,
        subject: String?,
        sharedText: String?,
        fallbackMimeType: String,
        notificationId: Int,
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true,
        suppressRetryableErrorNotification: Boolean = false
    ): ShareProcessOutcome {
        return try {
            val trimmedText = sharedText?.trim()
            val urlRegex = "(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)".toRegex()
            val urlMatch = trimmedText?.let { urlRegex.find(it) }

            val effectiveMime = staged.mimeType?.takeIf { it.isNotBlank() } ?: fallbackMimeType
            val lowerName = staged.displayName.lowercase(Locale.ROOT)
            val isExplicitDocFile = lowerName.endsWith(".pdf") ||
                lowerName.endsWith(".epub") ||
                lowerName.endsWith(".acsm") ||
                effectiveMime.contains("pdf", ignoreCase = true) ||
                effectiveMime.contains("epub", ignoreCase = true) ||
                effectiveMime.contains("adobe.adept", ignoreCase = true)

            if (urlMatch != null && !isExplicitDocFile) {
                processWebUrlDetailed(
                    normalizeExternalHttpsUrl(urlMatch.value, stripTracking = shouldStripTracking()),
                    fallbackTitle = subject,
                    notificationId = notificationId,
                    triggerSync = triggerSync,
                    renderModeOverride = renderModeOverride,
                    remoteFolderOverride = remoteFolderOverride,
                    suppressRetryableErrorNotification = suppressRetryableErrorNotification
                )
            } else {
                val isImage = lowerName.endsWith(".png") || lowerName.endsWith(".jpg") ||
                    lowerName.endsWith(".jpeg") || lowerName.endsWith(".webp") ||
                    effectiveMime.startsWith("image/", ignoreCase = true) ||
                    lowerName.contains("screenshot")

                if (isImage && urlMatch != null) {
                    processWebUrlDetailed(
                        normalizeExternalHttpsUrl(urlMatch.value, stripTracking = shouldStripTracking()),
                        fallbackTitle = subject,
                        notificationId = notificationId,
                        triggerSync = triggerSync,
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        suppressRetryableErrorNotification = suppressRetryableErrorNotification
                    )
                } else {
                    processStagedFile(
                        staged,
                        effectiveMime,
                        notificationId,
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        triggerSync = triggerSync
                    )
                    ShareProcessOutcome.Success
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "handleStagedShare failed", e)
            val errMsg = context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage))
            if (suppressRetryableErrorNotification && isRetryableShareException(e)) {
                dismissNotification(notificationId)
                ShareProcessOutcome.RetryableError(errMsg)
            } else {
                showErrorNotification(notificationId, errMsg)
                ShareProcessOutcome.PermanentError(errMsg)
            }
        }
    }

    internal fun cleanupStagedFiles(stagedFiles: List<StagedShareFile>) {
        val sharesRootCanonical = try {
            File(context.cacheDir, "incoming_shares").canonicalPath
        } catch (_: Exception) {
            null
        }
        val dirsToDelete = LinkedHashSet<File>()
        for (staged in stagedFiles) {
            try {
                if (staged.file.exists()) {
                    staged.file.delete()
                }
                val parent = staged.file.parentFile
                if (parent != null && sharesRootCanonical != null &&
                    parent.canonicalPath.startsWith(sharesRootCanonical + File.separator)
                ) {
                    dirsToDelete.add(parent)
                }
            } catch (_: Exception) {}
        }
        for (dir in dirsToDelete) {
            try {
                dir.deleteRecursively()
            } catch (_: Exception) {}
        }
    }

    suspend fun resolveRenderModeForUrl(url: String?): RenderMode {
        val fallback = currentSettings().defaultRenderMode
        val host = DomainHostUtils.normalizeHost(url) ?: return fallback
        return CrossSendApp.instance.database.domainPreferenceDao().getRenderModeForHost(host) ?: fallback
    }

    private suspend fun ensureProcessingPlaceholder(
        title: String,
        author: String?,
        sourceUrl: String,
        renderMode: RenderMode,
        existingDoc: DocumentEntity?
    ): DocumentEntity {
        val app = CrossSendApp.instance
        val dao = app.database.documentDao()
        return app.reconcileMutex.withLock {
            val existing = existingDoc?.let { dao.getById(it.id) ?: it }
                ?: sourceUrl.takeIf { isDeduplicatableSourceUrl(it) }?.let { dao.findBySourceUrl(it) }
            if (existing != null) {
                val updated = existing.copy(
                    title = existing.title.ifBlank { title },
                    author = existing.author ?: author,
                    archivedAt = null,
                    syncStatus = SyncStatus.PROCESSING,
                    syncError = null,
                    renderMode = renderMode,
                    addedAt = System.currentTimeMillis()
                )
                dao.update(updated)
                updated
            } else {
                val placeholder = DocumentEntity(
                    title = title,
                    author = author ?: DomainHostUtils.normalizeHost(sourceUrl),
                    sourceUrl = sourceUrl,
                    type = DocumentType.ARTICLE,
                    localPath = "",
                    fileName = "",
                    remotePath = "",
                    fileSizeBytes = 0L,
                    createdAt = System.currentTimeMillis(),
                    syncStatus = SyncStatus.PROCESSING,
                    renderMode = renderMode
                )
                val newId = dao.insert(placeholder)
                placeholder.copy(id = newId)
            }
        }
    }

    private suspend fun markPlaceholderFailed(placeholderId: Long?, errorMessage: String) {
        if (placeholderId == null) return
        try {
            val dao = CrossSendApp.instance.database.documentDao()
            val current = dao.getById(placeholderId) ?: return
            if (current.syncStatus == SyncStatus.PROCESSING) {
                dao.updateSyncStatus(
                    current.id,
                    SyncStatus.FAILED,
                    SafeLogger.sanitizeMessage(errorMessage)
                )
            }
        } catch (e: Exception) {
            SafeLogger.w(tag, "Failed to update placeholder status", e)
        }
    }

    private suspend fun upsertArticleDocument(
        title: String,
        author: String?,
        sourceUrl: String?,
        targetFile: File,
        fileName: String,
        excerpt: String?,
        renderMode: RenderMode,
        publishedTimestamp: Long = System.currentTimeMillis(),
        existingById: DocumentEntity? = null,
        remoteFolderOverride: String? = null
    ) {
        val app = CrossSendApp.instance
        val remotePath = buildRemoteFilePath(DocumentType.ARTICLE, fileName, remoteFolderOverride)
        val existing = existingById ?: sourceUrl
            ?.takeIf { isDeduplicatableSourceUrl(it) }
            ?.let { app.database.documentDao().findBySourceUrl(it) }
        if (existing != null) {
            if (existing.localPath != targetFile.absolutePath) {
                try {
                    File(existing.localPath).delete()
                    com.crosssend.app.util.EpubCoverLoader.deleteSidecarCoverForDocument(context, existing.fileName)
                } catch (e: Exception) {
                    SafeLogger.w(tag, "Could not delete previous local file", e)
                }
            }
            val obsoleteRemote = if (existing.syncStatus == SyncStatus.SYNCED && existing.remotePath != remotePath) {
                existing.remotePath
            } else {
                existing.pendingDeleteRemotePath
            }
            val effectiveCreatedAt = if (existing.syncStatus == SyncStatus.ARCHIVED || existing.archivedAt != null) {
                maxOf(publishedTimestamp, (existing.archivedAt ?: 0L) + 1000L, System.currentTimeMillis())
            } else {
                publishedTimestamp
            }
            app.database.documentDao().update(
                existing.copy(
                    title = title,
                    author = author,
                    localPath = targetFile.absolutePath,
                    fileName = fileName,
                    remotePath = remotePath,
                    fileSizeBytes = targetFile.length(),
                    createdAt = effectiveCreatedAt,
                    archivedAt = null,
                    syncStatus = SyncStatus.PENDING_UPLOAD,
                    syncError = null,
                    excerpt = excerpt ?: existing.excerpt,
                    renderMode = renderMode,
                    pendingDeleteRemotePath = obsoleteRemote,
                    addedAt = System.currentTimeMillis()
                )
            )
        } else {
            val doc = DocumentEntity(
                title = title,
                author = author,
                sourceUrl = sourceUrl,
                type = DocumentType.ARTICLE,
                localPath = targetFile.absolutePath,
                fileName = fileName,
                remotePath = remotePath,
                fileSizeBytes = targetFile.length(),
                createdAt = publishedTimestamp,
                syncStatus = SyncStatus.PENDING_UPLOAD,
                excerpt = excerpt,
                renderMode = renderMode
            )
            app.database.documentDao().insert(doc)
        }
    }

    suspend fun processWebUrlOriginalLayout(
        url: String,
        fallbackTitle: String? = null,
        author: String? = null,
        publishedDate: Date? = null,
        existingDoc: DocumentEntity? = null,
        notificationId: Int = nextNotificationId(),
        triggerSync: Boolean = true,
        remoteFolderOverride: String? = null
    ): Boolean = processWebUrlOriginalLayoutDetailed(
        url = url,
        fallbackTitle = fallbackTitle,
        author = author,
        publishedDate = publishedDate,
        existingDoc = existingDoc,
        notificationId = notificationId,
        triggerSync = triggerSync,
        remoteFolderOverride = remoteFolderOverride,
        suppressRetryableErrorNotification = false
    ) == ShareProcessOutcome.Success

    internal suspend fun processWebUrlOriginalLayoutDetailed(
        url: String,
        fallbackTitle: String? = null,
        author: String? = null,
        publishedDate: Date? = null,
        existingDoc: DocumentEntity? = null,
        notificationId: Int = nextNotificationId(),
        triggerSync: Boolean = true,
        remoteFolderOverride: String? = null,
        suppressRetryableErrorNotification: Boolean = false
    ): ShareProcessOutcome = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val progressTitle = fallbackTitle ?: existingDoc?.title ?: "CrossSend"
        var placeholderDoc: DocumentEntity? = null

        try {
            val normalizedUrl = normalizeExternalHttpsUrl(url, stripTracking = currentSettings().stripTrackingParams)
            require(EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedUrl)) {
                "Invalid or internal URL blocked: ${SafeLogger.redactUrl(normalizedUrl)}"
            }
            val slugTitle = app.articleExtractor.extractTitleFromUrlSlug(normalizedUrl)
            val initialTitle = fallbackTitle?.takeIf { it.isNotBlank() }
                ?: existingDoc?.title?.takeIf { it.isNotBlank() }
                ?: slugTitle
                ?: context.getString(R.string.proc_default_web_article_title)

            placeholderDoc = ensureProcessingPlaceholder(
                title = initialTitle,
                author = author ?: existingDoc?.author,
                sourceUrl = normalizedUrl,
                renderMode = RenderMode.ORIGINAL_LAYOUT,
                existingDoc = existingDoc
            )
            showProgressNotification(
                notificationId = notificationId,
                title = progressTitle,
                message = context.getString(R.string.proc_progress_rendering_layout),
                indeterminate = true,
                sourceUrl = normalizedUrl,
                docId = placeholderDoc.id,
                isOriginalLayout = true
            )

            val articlesDir = File(app.libraryDir, "articles").apply { mkdirs() }
            val tempXtchFile = File.createTempFile("xtch_build_", ".xtch", context.cacheDir)
            var stagedFinalTmp: File? = null
            var renderRes: XtchRenderResult? = null
            var optCover: OptimizedImage? = null
            val existingCoverFile = com.crosssend.app.util.EpubCoverLoader.getExistingCoverFileForDocument(context, existingDoc)
            val isTempExtractedCover = existingCoverFile != null &&
                existingCoverFile.parentFile?.canonicalPath == context.cacheDir.canonicalPath

            try {
                val renderStartMs = System.currentTimeMillis()
                renderRes = WebPageXtchRenderer.renderUrlToXtch(
                    context = context,
                    url = normalizedUrl,
                    outputFile = tempXtchFile,
                    title = initialTitle,
                    author = author ?: existingDoc?.author,
                    existingCoverFile = existingCoverFile
                )
                val validRes = renderRes
                if (validRes == null || !tempXtchFile.exists()) {
                    val timedOut = System.currentTimeMillis() - renderStartMs >= 72_000L
                    val msg = context.getString(
                        if (timedOut) R.string.proc_error_xtch_timeout else R.string.proc_error_xtch_failed
                    )
                    markPlaceholderFailed(placeholderDoc.id, msg)
                    showErrorNotification(
                        notificationId = notificationId,
                        error = msg,
                        sourceUrl = normalizedUrl,
                        articleTitle = initialTitle,
                        docId = placeholderDoc.id,
                        isOriginalLayout = true
                    )
                    return@withContext ShareProcessOutcome.PermanentError(msg)
                }

                val effectiveDate = publishedDate
                    ?: validRes.publishedDate
                    ?: extractTimestampFromUrl(normalizedUrl)
                    ?: Date()
                val timestamp = DateUtils.formatForFilename(effectiveDate)

                val effectiveTitle = app.articleExtractor.sanitizeDocumentTitle(
                    fallbackTitle?.takeIf { it.isNotBlank() }
                        ?: existingDoc?.title?.takeIf { it.isNotBlank() }
                        ?: validRes.title?.takeIf { it.isNotBlank() }
                        ?: initialTitle
                )
                val effectiveAuthor = author ?: existingDoc?.author ?: validRes.author ?: DomainHostUtils.normalizeHost(normalizedUrl)
                val finalFileName = "${timestamp}_${sanitizeFilename(effectiveTitle)}.xtch"
                val finalFile = ensureInsideDirectory(File(articlesDir, finalFileName), articlesDir)
                val tmpDest = ensureInsideDirectory(File(articlesDir, "${finalFileName}.tmp"), articlesDir)
                stagedFinalTmp = tmpDest
                if (!tempXtchFile.renameTo(tmpDest)) {
                    tempXtchFile.copyTo(tmpDest, overwrite = true)
                }

                val preservedCover = com.crosssend.app.util.EpubCoverLoader.preserveOrExtractCoverForNewFileName(
                    context = context,
                    previousDoc = existingDoc,
                    newDocFileName = finalFileName
                )
                if (!preservedCover) {
                    val directColorCover = validRes.colorCoverFile?.takeIf { it.exists() }
                    if (directColorCover != null) {
                        com.crosssend.app.util.EpubCoverLoader.saveColorCoverForDocument(context, finalFileName, directColorCover)
                    } else {
                        val leadUrl = validRes.leadImageUrl
                        val imgSettings = currentSettings()
                        optCover = if (!leadUrl.isNullOrBlank()) {
                            try {
                                imageOptimizer.optimizeImage(
                                    leadUrl,
                                    index = 0,
                                    isCover = true,
                                    maxDimOverride = imgSettings.imageMaxDim,
                                    jpegQualityOverride = imgSettings.imageJpegQuality
                                )
                            } catch (_: Exception) {
                                null
                            }
                        } else null
                        val downloadedCover = optCover?.colorCoverFile ?: optCover?.localFile
                        if (downloadedCover != null && downloadedCover.exists()) {
                            com.crosssend.app.util.EpubCoverLoader.saveColorCoverForDocument(context, finalFileName, downloadedCover)
                        }
                    }
                }

                app.reconcileMutex.withLock {
                    moveTempFileAtomically(tmpDest, finalFile)
                    upsertArticleDocument(
                        title = effectiveTitle,
                        author = effectiveAuthor,
                        sourceUrl = normalizedUrl,
                        targetFile = finalFile,
                        fileName = finalFileName,
                        excerpt = validRes.excerpt,
                        renderMode = RenderMode.ORIGINAL_LAYOUT,
                        publishedTimestamp = effectiveDate.time,
                        existingById = placeholderDoc ?: existingDoc,
                        remoteFolderOverride = remoteFolderOverride
                    )
                }

                if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                    showProgressNotification(notificationId, effectiveTitle, context.getString(R.string.proc_progress_transferring), indeterminate = true)
                    val syncRes = app.syncManager.performSync()
                    handleSyncOutcome(notificationId, effectiveTitle, context.getString(R.string.proc_success_transferred), syncRes)
                } else if (triggerSync) {
                    showSuccessNotification(notificationId, effectiveTitle, context.getString(R.string.proc_success_saved_for_sync))
                } else {
                    dismissNotification(notificationId)
                }
                ShareProcessOutcome.Success
            } finally {
                tempXtchFile.delete()
                if (stagedFinalTmp?.exists() == true) stagedFinalTmp.delete()
                if (isTempExtractedCover) existingCoverFile?.delete()
                optCover?.localFile?.delete()
                optCover?.colorCoverFile?.delete()
                renderRes?.colorCoverFile?.delete()
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                withContext(NonCancellable) {
                    markPlaceholderFailed(placeholderDoc?.id, context.getString(R.string.proc_error_interrupted))
                }
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processWebUrlOriginalLayout failed", e)
            val errMsg = context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage))
            markPlaceholderFailed(placeholderDoc?.id, errMsg)
            if (suppressRetryableErrorNotification && isRetryableShareException(e)) {
                dismissNotification(notificationId)
                ShareProcessOutcome.RetryableError(errMsg)
            } else {
                showErrorNotification(
                    notificationId = notificationId,
                    error = errMsg,
                    sourceUrl = url,
                    articleTitle = fallbackTitle ?: existingDoc?.title,
                    docId = placeholderDoc?.id,
                    isOriginalLayout = true
                )
                ShareProcessOutcome.PermanentError(errMsg)
            }
        }
    }

    suspend fun switchDocumentRenderMode(documentId: Long, newMode: RenderMode): Boolean = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val doc = app.database.documentDao().getById(documentId) ?: return@withContext false
        val url = doc.sourceUrl?.let { normalizeExternalHttpsUrl(it, stripTracking = shouldStripTracking()) }
            ?.takeIf { EInkImageOptimizer.isSafeHttpsExternalUrl(it) }
            ?: return@withContext false

        // Persist domain preference for all future articles from this host
        DomainHostUtils.normalizeHost(url)?.let { host ->
            app.database.domainPreferenceDao().upsert(
                DomainPreferenceEntity(host = host, renderMode = newMode)
            )
        }

        if (doc.renderMode == newMode && File(doc.localPath).exists()) {
            return@withContext true
        }

        val notifId = nextNotificationId()
        return@withContext if (newMode == RenderMode.ORIGINAL_LAYOUT) {
            processWebUrlOriginalLayout(
                url = url,
                fallbackTitle = doc.title,
                author = doc.author,
                existingDoc = doc,
                notificationId = notifId,
                triggerSync = true
            )
        } else {
            showProgressNotification(notifId, doc.title, context.getString(R.string.proc_progress_reading_article), indeterminate = true)
            try {
                val (article, rawHtml) = app.articleExtractor.extractFromUrlWithRaw(
                url,
                stripTracking = shouldStripTracking(),
                allowCookies = true
            )
                val finalTitle = doc.title.ifBlank { article.title }
                processExtractedArticle(
                    article = article.copy(title = finalTitle),
                    notificationId = notifId,
                    rawInput = rawHtml,
                    sourceType = "MODE_SWITCH"
                )
                true
            } catch (_: PaywallOrLoginRequiredException) {
                dismissNotification(notifId)
                app.webArticleLoginRequest.value = com.crosssend.app.WebArticleLoginRequest(url, doc.title)
                false
            } catch (e: Exception) {
                if (e is CancellationException) {
                    dismissNotification(notifId)
                    throw e
                }
                SafeLogger.e(tag, "switchDocumentRenderMode to READER failed", e)
                showErrorNotification(notifId, context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage)))
                false
            }
        }
    }

    suspend fun rerenderOriginalLayoutDocumentsForDeviceChange(): Int = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val docs = app.database.documentDao().getOriginalLayoutDocuments()
        if (docs.isEmpty()) return@withContext 0

        var updatedCount = 0
        for (doc in docs) {
            val rawUrl = doc.sourceUrl ?: continue
            val url = normalizeExternalHttpsUrl(rawUrl, stripTracking = shouldStripTracking())
            if (!EInkImageOptimizer.isSafeHttpsExternalUrl(url)) continue
            val ok = processWebUrlOriginalLayout(
                url = url,
                fallbackTitle = doc.title,
                author = doc.author,
                existingDoc = doc,
                notificationId = nextNotificationId(),
                triggerSync = false
            )
            if (ok) updatedCount++
        }

        if (updatedCount > 0 && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
            app.syncManager.performSync()
        }
        updatedCount
    }

    suspend fun processWebUrl(
        url: String,
        fallbackTitle: String? = null,
        notificationId: Int = nextNotificationId(),
        triggerSync: Boolean = true,
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        existingDoc: DocumentEntity? = null,
        allowCookies: Boolean = true
    ): Boolean = processWebUrlDetailed(
        url = url,
        fallbackTitle = fallbackTitle,
        notificationId = notificationId,
        triggerSync = triggerSync,
        renderModeOverride = renderModeOverride,
        remoteFolderOverride = remoteFolderOverride,
        suppressRetryableErrorNotification = false,
        existingDoc = existingDoc,
        allowCookies = allowCookies
    ) == ShareProcessOutcome.Success

    internal suspend fun processWebUrlDetailed(
        url: String,
        fallbackTitle: String? = null,
        notificationId: Int = nextNotificationId(),
        triggerSync: Boolean = true,
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        suppressRetryableErrorNotification: Boolean = false,
        existingDoc: DocumentEntity? = null,
        allowCookies: Boolean = true
    ): ShareProcessOutcome = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        var placeholderDoc: DocumentEntity? = null
        try {
            require(EInkImageOptimizer.isSafeHttpsExternalUrl(url)) {
                "Invalid or internal URL blocked: ${SafeLogger.redactUrl(url)}"
            }
            val effectiveMode = renderModeOverride ?: resolveRenderModeForUrl(url)
            if (effectiveMode == RenderMode.ORIGINAL_LAYOUT) {
                return@withContext processWebUrlOriginalLayoutDetailed(
                    url = url,
                    fallbackTitle = fallbackTitle,
                    author = existingDoc?.author,
                    publishedDate = null,
                    existingDoc = existingDoc,
                    notificationId = notificationId,
                    triggerSync = triggerSync,
                    remoteFolderOverride = remoteFolderOverride,
                    suppressRetryableErrorNotification = suppressRetryableErrorNotification
                )
            }
            val initialTitle = fallbackTitle?.takeIf { it.isNotBlank() }
                ?: existingDoc?.title?.takeIf { it.isNotBlank() }
                ?: app.articleExtractor.extractTitleFromUrlSlug(url)
                ?: context.getString(R.string.proc_default_web_article_title)
            placeholderDoc = ensureProcessingPlaceholder(
                title = initialTitle,
                author = existingDoc?.author,
                sourceUrl = url,
                renderMode = RenderMode.READER,
                existingDoc = existingDoc
            )
            showProgressNotification(
                notificationId = notificationId,
                title = initialTitle,
                message = context.getString(R.string.proc_progress_reading_article),
                indeterminate = true,
                sourceUrl = url,
                docId = placeholderDoc.id,
                isOriginalLayout = false
            )

            val (article, rawHtml) = app.articleExtractor.extractFromUrlWithRaw(
                url,
                stripTracking = shouldStripTracking(),
                allowCookies = allowCookies
            )
            val cleanedArticleTitle = app.articleExtractor.cleanTitle(article.title)
            val cleanedFallbackTitle = fallbackTitle?.let { app.articleExtractor.cleanTitle(it) }

            val rawEffectiveTitle = when {
                !cleanedFallbackTitle.isNullOrBlank() && !app.articleExtractor.isGenericTitle(cleanedFallbackTitle) -> cleanedFallbackTitle
                cleanedArticleTitle.isNotBlank() && cleanedArticleTitle != "Unbenannter Artikel" && cleanedArticleTitle != "Untitled Article" && !app.articleExtractor.isGenericTitle(cleanedArticleTitle) -> cleanedArticleTitle
                else -> app.articleExtractor.extractTitleFromUrlSlug(url) ?: cleanedFallbackTitle ?: context.getString(R.string.proc_default_web_article_title)
            }
            val effectiveTitle = app.articleExtractor.sanitizeDocumentTitle(rawEffectiveTitle)
            val finalArticle = article.copy(title = effectiveTitle)
            val processed = processExtractedArticle(
                article = finalArticle,
                notificationId = notificationId,
                rawInput = rawHtml,
                sourceType = "WEB_URL",
                inputSubject = fallbackTitle,
                triggerSync = triggerSync,
                remoteFolderOverride = remoteFolderOverride,
                existingDoc = placeholderDoc
            )
            if (processed) {
                ShareProcessOutcome.Success
            } else {
                val errMsg = context.getString(R.string.proc_error_epub_failed)
                markPlaceholderFailed(placeholderDoc.id, errMsg)
                ShareProcessOutcome.PermanentError(errMsg)
            }
        } catch (paywallEx: PaywallOrLoginRequiredException) {
            SafeLogger.d(tag, "Paywall / Login detected for ${SafeLogger.redactUrl(url)}")
            withContext(NonCancellable) {
                markPlaceholderFailed(placeholderDoc?.id, context.getString(R.string.proc_login_required_text))
            }
            showPaywallLoginNotification(notificationId, url, paywallEx.articleTitle ?: fallbackTitle, docId = placeholderDoc?.id)
            app.webArticleLoginRequest.value = com.crosssend.app.WebArticleLoginRequest(
                url = url,
                title = paywallEx.articleTitle ?: fallbackTitle,
                existingDocId = placeholderDoc?.id
            )
            ShareProcessOutcome.PaywallOrLoginRequired
        } catch (e: Exception) {
            if (e is CancellationException) {
                withContext(NonCancellable) {
                    markPlaceholderFailed(placeholderDoc?.id, context.getString(R.string.proc_error_interrupted))
                }
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processWebUrl failed", e)
            val errMsg = context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage))
            markPlaceholderFailed(placeholderDoc?.id, errMsg)
            if (suppressRetryableErrorNotification && isRetryableShareException(e)) {
                dismissNotification(notificationId)
                ShareProcessOutcome.RetryableError(errMsg)
            } else {
                showErrorNotification(
                    notificationId = notificationId,
                    error = errMsg,
                    sourceUrl = url,
                    articleTitle = fallbackTitle ?: existingDoc?.title,
                    docId = placeholderDoc?.id,
                    isOriginalLayout = false
                )
                ShareProcessOutcome.PermanentError(errMsg)
            }
        }
    }

    suspend fun processHtmlContent(
        html: String,
        baseUrl: String? = null,
        subject: String? = null,
        notificationId: Int = nextNotificationId(),
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true,
        existingDoc: DocumentEntity? = null
    ) = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        showProgressNotification(notificationId, "CrossSend", context.getString(R.string.proc_progress_reading_article), indeterminate = true)

        try {
            val effectiveBaseUrl = baseUrl ?: inferBaseUrlFromHtml(html)
            val article = app.articleExtractor.extractFromHtml(html, effectiveBaseUrl, allowIframeFollow = false)

            val parsedDoc = org.jsoup.Jsoup.parse(html)
            val webVersionSlug = app.articleExtractor.extractTitleFromNewsletterWebLink(parsedDoc)
            val kickerCandidate = app.articleExtractor.extractKickerFromDocument(parsedDoc)

            // Look for Subject: / Betreff: in the top of the HTML
            var htmlHeaderSubject: String? = null
            for (el in parsedDoc.select("p, div, td, b, strong, span").take(15)) {
                val t = el.ownText().trim().ifBlank { el.text().trim() }
                val lower = t.lowercase()
                if (lower.startsWith("subject:") || lower.startsWith("betreff:")) {
                    val candidate = app.articleExtractor.cleanTitle(t.substringAfter(':').trim())
                    if (candidate.isNotBlank() && !app.articleExtractor.isGenericTitle(candidate)) {
                        htmlHeaderSubject = candidate
                        break
                    }
                }
            }

            // Subject passed from the email share menu / intent
            val cleanedSubject = subject?.let { app.articleExtractor.cleanTitle(it) }?.takeIf { it.isNotBlank() }
            val nonGenericSubject = cleanedSubject?.takeIf { !app.articleExtractor.isGenericTitle(it) }

            val cleanedArticleTitle = app.articleExtractor.cleanTitle(article.title).takeIf {
                it.isNotBlank() && it != "Unbenannter Artikel" && it != "Untitled Article" && !app.articleExtractor.isGenericTitle(it) && it.length <= 100
            }
            val urlSlug = effectiveBaseUrl?.let { app.articleExtractor.extractTitleFromUrlSlug(it) }

            // Priority:
            // 1. Email subject from share menu / intent (e.g. "Auf die Almancis kommt es an")
            // 2. HTML header subject (e.g. "Subject: ...")
            // 3. Web version link slug (e.g. "Die Almancis Kommt Es An")
            // 4. Kicker from document (e.g. "Thema des Tages: Auf die Almancis kommt es an")
            // 5. Any subject provided by the user/app even if generic (e.g. "Thema des Tages")
            // 6. Cleaned article title from DOM
            // 7. URL slug
            // 8. Fallback "Web-Artikel"
            val rawEffectiveTitle = when {
                nonGenericSubject != null -> nonGenericSubject
                htmlHeaderSubject != null -> htmlHeaderSubject
                webVersionSlug != null -> webVersionSlug
                kickerCandidate != null -> kickerCandidate
                cleanedSubject != null -> cleanedSubject
                cleanedArticleTitle != null -> cleanedArticleTitle
                urlSlug != null -> urlSlug
                else -> context.getString(R.string.proc_default_web_article_title)
            }
            val effectiveTitle = app.articleExtractor.sanitizeDocumentTitle(rawEffectiveTitle)
            val finalArticle = article.copy(title = effectiveTitle)
            processExtractedArticle(
                article = finalArticle,
                notificationId = notificationId,
                rawInput = html,
                sourceType = "HTML_SHARE",
                inputSubject = subject,
                triggerSync = triggerSync,
                remoteFolderOverride = remoteFolderOverride,
                existingDoc = existingDoc
            )
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processHtmlContent failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    suspend fun processExtractedArticle(
        article: ExtractedArticle,
        notificationId: Int = nextNotificationId(),
        rawInput: String? = null,
        sourceType: String = "WEB_ARTICLE",
        inputSubject: String? = null,
        triggerSync: Boolean = true,
        remoteFolderOverride: String? = null,
        styling: EpubStylingOptions? = null,
        existingDoc: DocumentEntity? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        try {
            val finalContentHtml = article.contentHtml

            showProgressNotification(notificationId, article.title, context.getString(R.string.proc_progress_optimizing_images), indeterminate = true)

            // Optimize cover + up to 12 inline images with bounded concurrency while preserving original order
            val (coverImage, inlineImages) = optimizeArticleImagesConcurrently(
                imageOptimizer = app.imageOptimizer,
                coverUrl = article.leadImageUrl,
                inlineUrls = article.imageUrls.take(12)
            )

            val effectiveDate = article.publishedDate
                ?: extractTimestampFromUrl(article.sourceUrl)
                ?: Date()
            val timestamp = DateUtils.formatForFilename(effectiveDate)
            val cleanTitle = sanitizeFilename(article.title)
            val fileName = "${timestamp}_${cleanTitle}.epub"

            val articlesDir = File(app.libraryDir, "articles").apply { mkdirs() }
            val targetEpubFile = ensureInsideDirectory(File(articlesDir, fileName), articlesDir)
            val tmpEpubFile = ensureInsideDirectory(File(articlesDir, "${fileName}.tmp"), articlesDir)

            val built = try {
                showProgressNotification(notificationId, article.title, context.getString(R.string.proc_progress_creating_epub), indeterminate = true)
                val success = app.epubBuilder.buildEpub(
                    title = article.title,
                    subtitle = article.subtitle,
                    author = article.author ?: article.siteName,
                    sourceUrl = article.sourceUrl,
                    contentHtml = finalContentHtml,
                    coverImage = coverImage,
                    inlineImages = inlineImages,
                    outputFile = tmpEpubFile,
                    wordCount = article.wordCount,
                    readingTimeMinutes = article.readingTimeMinutes,
                    publishedDate = effectiveDate,
                    language = article.language,
                    styling = styling ?: currentSettings().toEpubStylingOptions()
                )
                if (success) {
                    com.crosssend.app.util.EpubCoverLoader.saveColorCoverForDocument(context, fileName, coverImage?.colorCoverFile)
                }
                success
            } finally {
                coverImage?.localFile?.delete()
                coverImage?.colorCoverFile?.delete()
                inlineImages.forEach { it.localFile.delete() }
            }

            if (built) {
                val excerpt = article.subtitle?.takeIf { it.isNotBlank() }?.take(300)
                    ?: org.jsoup.Jsoup.parse(finalContentHtml).text().take(300).takeIf { it.isNotBlank() }

                app.reconcileMutex.withLock {
                    moveTempFileAtomically(tmpEpubFile, targetEpubFile)
                    upsertArticleDocument(
                        title = article.title,
                        author = article.author ?: article.siteName,
                        sourceUrl = article.sourceUrl,
                        targetFile = targetEpubFile,
                        fileName = fileName,
                        excerpt = excerpt,
                        renderMode = RenderMode.READER,
                        publishedTimestamp = effectiveDate.time,
                        existingById = existingDoc,
                        remoteFolderOverride = remoteFolderOverride
                    )
                }

                // Record debug dump if raw input is available
                if (!rawInput.isNullOrBlank()) {
                    com.crosssend.app.util.DebugDumpManager.dumpItem(
                        context = context,
                        sourceType = sourceType,
                        sourceUrl = article.sourceUrl,
                        inputSubject = inputSubject ?: article.title,
                        rawInput = rawInput,
                        article = article,
                        epubFile = targetEpubFile
                    )
                }

                if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                    showProgressNotification(notificationId, article.title, context.getString(R.string.proc_progress_transferring), indeterminate = true)
                    val syncRes = app.syncManager.performSync()
                    handleSyncOutcome(notificationId, article.title, context.getString(R.string.proc_success_transferred), syncRes)
                } else if (triggerSync) {
                    showSuccessNotification(notificationId, article.title, context.getString(R.string.proc_success_saved_for_sync))
                } else {
                    dismissNotification(notificationId)
                }
                true
            } else {
                tmpEpubFile.delete()
                showErrorNotification(notificationId, context.getString(R.string.proc_error_epub_failed))
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processExtractedArticle failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage)))
            false
        }
    }

    suspend fun processEmailOrText(
        subject: String?,
        text: String,
        notificationId: Int = nextNotificationId(),
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val trimmedText = text.trim()
        if (isHtmlContent(trimmedText)) {
            processHtmlContent(
                trimmedText,
                baseUrl = null,
                subject = subject,
                notificationId = notificationId,
                remoteFolderOverride = remoteFolderOverride,
                triggerSync = triggerSync
            )
            return@withContext
        }
        val app = CrossSendApp.instance
        val lines = text.lines()
        var extractedSubject: String? = subject?.let { app.articleExtractor.cleanTitle(it) }?.takeIf {
            it.isNotBlank() && !app.articleExtractor.isGenericTitle(it)
        }
        var extractedAuthor: String? = null
        var extractedDate: Date? = null

        val headerKeys = listOf(
            "subject:", "betreff:", "from:", "von:", "date:", "datum:",
            "to:", "an:", "cc:", "bcc:", "reply-to:", "sent:", "gesendet:"
        )

        val editorialRoles = listOf(
            "chefredakteur", "chefredakteurin", "chefredaktion", "redakteur", "redakteurin",
            "redaktion", "autor", "autorin", "editor", "editor-in-chief", "reporter",
            "journalist", "journalistin", "korrespondent", "korrespondentin", "herausgeber",
            "herausgeberin", "publisher", "kolumnist", "kolumnistin", "columnist", "gastautor"
        )

        val nonBlankLines = lines.map { it.trim() }.filter { it.isNotBlank() }

        // Heuristic: Check if the first line is an Author Name and second line is an Editorial Role
        // e.g. "Anette Dowideit\nChefredakteurin"
        var skipFirstTwoLinesForAuthor = false
        if (extractedAuthor == null && nonBlankLines.size >= 2) {
            val candidateAuthor = nonBlankLines[0]
            val candidateRole = nonBlankLines[1].lowercase()
            val isAuthorWords = candidateAuthor.split("\\s+".toRegex()).size in 2..4 &&
                    !candidateAuthor.contains(":") && !candidateAuthor.contains("http") && !candidateAuthor.startsWith("[")
            val isEditorialRole = editorialRoles.any { candidateRole == it || candidateRole.startsWith("$it ") || candidateRole.startsWith("$it,") }
            if (isAuthorWords && isEditorialRole) {
                extractedAuthor = candidateAuthor
                skipFirstTwoLinesForAuthor = true
            }
        }

        val bodyLines = mutableListOf<String>()
        var inHeaderSection = true
        var nonBlankCount = 0

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isBlank()) {
                if (inHeaderSection && (extractedSubject != null || extractedAuthor != null || extractedDate != null)) {
                    inHeaderSection = false
                    continue
                }
                bodyLines.add("")
                continue
            }

            nonBlankCount++
            if (skipFirstTwoLinesForAuthor && nonBlankCount <= 2) {
                continue
            }

            val lower = trimmed.lowercase()

            // Standard email header fields
            if (inHeaderSection && headerKeys.any { lower.startsWith(it) }) {
                when {
                    lower.startsWith("subject:") || lower.startsWith("betreff:") -> {
                        val value = trimmed.substringAfter(':').trim()
                        val cleaned = app.articleExtractor.cleanTitle(value)
                        if (extractedSubject == null || app.articleExtractor.isGenericTitle(extractedSubject)) {
                            if (cleaned.isNotBlank() && !app.articleExtractor.isGenericTitle(cleaned)) {
                                extractedSubject = cleaned
                            }
                        }
                    }
                    lower.startsWith("from:") || lower.startsWith("von:") -> {
                        val value = trimmed.substringAfter(':').trim()
                        val cleanAuthor = value.substringBefore('<').trim().takeIf { it.isNotBlank() } ?: value
                        if (extractedAuthor.isNullOrBlank()) {
                            extractedAuthor = cleanAuthor.removeSurrounding("\"")
                        }
                    }
                    lower.startsWith("date:") || lower.startsWith("datum:") || lower.startsWith("sent:") || lower.startsWith("gesendet:") -> {
                        val value = trimmed.substringAfter(':').trim()
                        if (extractedDate == null) {
                            extractedDate = DateUtils.parseDate(value)
                        }
                    }
                }
                continue
            }

            // Check if this line is an in-browser / audio / webversion link
            val isWebVersionLink = lower.contains("browser lesen") ||
                    lower.contains("online lesen") ||
                    lower.contains("webversion") ||
                    lower.contains("im web lesen") ||
                    lower.contains("audioversion") ||
                    lower.contains("view in browser") ||
                    lower.contains("read online")

            if (isWebVersionLink) {
                val urlMatch = "(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)".toRegex().find(trimmed)
                if (urlMatch != null) {
                    val linkUrl = urlMatch.value.trimEnd(')', ']', '>', '.', ',', ';')
                    if (extractedSubject == null || app.articleExtractor.isGenericTitle(extractedSubject)) {
                        val slugTitle = app.articleExtractor.extractTitleFromUrlSlug(linkUrl)
                        if (slugTitle != null && !app.articleExtractor.isGenericTitle(slugTitle)) {
                            extractedSubject = slugTitle
                        }
                    }
                    if (extractedDate == null) {
                        extractedDate = extractTimestampFromUrl(linkUrl)
                    }
                }
                continue
            }

            inHeaderSection = false

            // Drop line if it's an exact duplicate of the subject/title at the top of the body
            val isDuplicateTitle = extractedSubject != null && (
                trimmed.equals(extractedSubject, ignoreCase = true) ||
                trimmed.equals("Re: $extractedSubject", ignoreCase = true) ||
                trimmed.equals("Fwd: $extractedSubject", ignoreCase = true) ||
                trimmed.equals("WG: $extractedSubject", ignoreCase = true) ||
                trimmed.equals("AW: $extractedSubject", ignoreCase = true)
            )

            if (isDuplicateTitle && bodyLines.none { it.isNotBlank() }) {
                continue
            }

            bodyLines.add(trimmed)
        }

        // Determine title: Avoid salutations or rubrics like "Thema des Tages" becoming book titles
        val salutationPrefixes = listOf(
            "liebe ", "lieber ", "sevgili ", "sehr geehrte", "hallo",
            "guten tag", "guten morgen", "guten abend", "dear ", "hi ", "hello "
        )

        var titleCandidate = extractedSubject?.takeIf { it.isNotBlank() && !app.articleExtractor.isGenericTitle(it) }

        // If no subject candidate yet, check if there's a kicker line in bodyLines like "Thema des Tages: Auf die Almancis kommt es an"
        if (titleCandidate == null) {
            val kickerLine = bodyLines.firstOrNull { line ->
                val l = line.trim()
                app.articleExtractor.hasKickerPrefix(l)
            }
            if (kickerLine != null) {
                val cleaned = app.articleExtractor.cleanTitle(kickerLine)
                if (cleaned.isNotBlank() && !app.articleExtractor.isGenericTitle(cleaned)) {
                    titleCandidate = cleaned
                }
            }
        }

        if (titleCandidate == null) {
            val firstSignificant = bodyLines.firstOrNull { line ->
                val l = line.lowercase().trim()
                line.isNotBlank() &&
                line.length <= 120 &&
                !app.articleExtractor.isGenericTitle(line) &&
                salutationPrefixes.none { l.startsWith(it) } &&
                !l.contains("cookie")
            }
            titleCandidate = firstSignificant?.let { app.articleExtractor.cleanTitle(it) } ?: bodyLines.firstOrNull { it.isNotBlank() && it.length <= 120 }
        }

        val rawTitle = app.articleExtractor.sanitizeDocumentTitle(titleCandidate)
        val isEmail = !subject.isNullOrBlank() || extractedAuthor != null || extractedDate != null
        val effectiveDate = extractedDate ?: Date()
        val timestamp = DateUtils.formatForFilename(effectiveDate)
        val cleanTitle = sanitizeFilename(rawTitle).take(50)
        val fileName = "${timestamp}_${cleanTitle}.epub"

        showProgressNotification(
            notificationId = notificationId,
            title = rawTitle,
            message = if (isEmail) context.getString(R.string.proc_progress_processing_email) else context.getString(R.string.proc_progress_creating_article),
            indeterminate = true
        )

        val finalContentHtml = buildFallbackParagraphHtml(bodyLines, rawTitle)

        val wordCount = text.split("\\s+".toRegex()).filter { it.isNotBlank() }.size
        val readingTime = maxOf(1, (wordCount / 210.0).toInt())

        val targetDir = File(app.libraryDir, "articles").apply { mkdirs() }
        val targetFile = ensureInsideDirectory(File(targetDir, fileName), targetDir)
        val tmpFile = ensureInsideDirectory(File(targetDir, "${fileName}.tmp"), targetDir)
        val finalAuthor = extractedAuthor

        val built = try {
            app.epubBuilder.buildEpub(
                title = rawTitle,
                author = finalAuthor,
                sourceUrl = null,
                contentHtml = finalContentHtml,
                coverImage = null,
                inlineImages = emptyList(),
                outputFile = tmpFile,
                wordCount = wordCount,
                readingTimeMinutes = readingTime,
                publishedDate = extractedDate,
                styling = currentSettings().toEpubStylingOptions()
            )
        } finally {
            // Cleaned below if failed
        }

        if (built) {
            val remotePath = buildRemoteFilePath(DocumentType.ARTICLE, fileName, remoteFolderOverride)
            val excerpt = bodyLines.filter { it.isNotBlank() }.joinToString(" ").take(300).takeIf { it.isNotBlank() }
            app.reconcileMutex.withLock {
                moveTempFileAtomically(tmpFile, targetFile)
                val doc = DocumentEntity(
                    title = rawTitle,
                    author = finalAuthor,
                    sourceUrl = null,
                    type = DocumentType.ARTICLE,
                    localPath = targetFile.absolutePath,
                    fileName = fileName,
                    remotePath = remotePath,
                    fileSizeBytes = targetFile.length(),
                    createdAt = effectiveDate.time,
                    syncStatus = SyncStatus.PENDING_UPLOAD,
                    excerpt = excerpt
                )
                app.database.documentDao().insert(doc)
            }

            // Record debug dump for email/text
            val mockArticle = ExtractedArticle(
                title = rawTitle,
                author = finalAuthor,
                contentHtml = finalContentHtml,
                sourceUrl = "",
                wordCount = wordCount,
                readingTimeMinutes = readingTime,
                publishedDate = effectiveDate
            )
            com.crosssend.app.util.DebugDumpManager.dumpItem(
                context = context,
                sourceType = if (isEmail) "EMAIL_SHARE" else "TEXT_SHARE",
                sourceUrl = null,
                inputSubject = subject,
                rawInput = text,
                article = mockArticle,
                epubFile = targetFile
            )

            if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                val syncRes = app.syncManager.performSync()
                handleSyncOutcome(notificationId, rawTitle, context.getString(R.string.proc_success_transferred), syncRes)
            } else if (triggerSync) {
                showSuccessNotification(notificationId, rawTitle, context.getString(R.string.proc_success_saved_articles))
            } else {
                dismissNotification(notificationId)
            }
        } else {
            tmpFile.delete()
            showErrorNotification(notificationId, context.getString(R.string.proc_error_epub_failed))
        }
    }

    suspend fun processPdfUri(
        uri: Uri,
        rawFileName: String? = null,
        notificationId: Int = nextNotificationId(),
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val rawName = rawFileName ?: getFileNameFromUri(uri) ?: context.getString(R.string.proc_default_pdf_filename)
        val resolvedFileName = sanitizeFileNameWithExtension(rawName, "pdf")
        val fallbackTitle = resolvedFileName.substringBeforeLast('.')

        showProgressNotification(notificationId, fallbackTitle, context.getString(R.string.proc_progress_converting_pdf), indeterminate = true)

        var stagedPdfFile: File? = null
        try {
            val tempFile = File.createTempFile("pdf_staged_", ".pdf", context.cacheDir)
            stagedPdfFile = tempFile
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    copyBounded(input, output, MAX_FILE_COPY_BYTES)
                }
            } ?: throw IllegalArgumentException(context.getString(R.string.proc_error_pdf_open))
            if (copied < 0L) {
                throw IllegalArgumentException(context.getString(R.string.proc_error_file_too_large))
            }

            if (renderModeOverride == RenderMode.ORIGINAL_LAYOUT) {
                processPdfFileAsXtch(tempFile, fallbackTitle, notificationId, remoteFolderOverride, triggerSync)
            } else {
                val extracted = app.pdfExtractor.extractFromFile(tempFile, fallbackTitle)
                val coverBitmap = app.pdfExtractor.renderFirstPageAsBitmap(tempFile)
                processExtractedPdf(extracted, coverBitmap, resolvedFileName, notificationId, remoteFolderOverride, triggerSync)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "PDF processing failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_pdf, SafeLogger.sanitizeMessage(e.localizedMessage)))
        } finally {
            try { stagedPdfFile?.delete() } catch (_: Exception) {}
        }
    }

    private suspend fun processPdfFile(
        file: File,
        rawFileName: String? = null,
        notificationId: Int = nextNotificationId(),
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val rawName = rawFileName ?: file.name.ifBlank { context.getString(R.string.proc_default_pdf_filename) }
        val resolvedFileName = sanitizeFileNameWithExtension(rawName, "pdf")
        val fallbackTitle = resolvedFileName.substringBeforeLast('.')

        showProgressNotification(notificationId, fallbackTitle, context.getString(R.string.proc_progress_converting_pdf), indeterminate = true)

        try {
            if (renderModeOverride == RenderMode.ORIGINAL_LAYOUT) {
                processPdfFileAsXtch(file, fallbackTitle, notificationId, remoteFolderOverride, triggerSync)
            } else {
                val extracted = app.pdfExtractor.extractFromFile(file, fallbackTitle)
                val coverBitmap = app.pdfExtractor.renderFirstPageAsBitmap(file)
                processExtractedPdf(extracted, coverBitmap, resolvedFileName, notificationId, remoteFolderOverride, triggerSync)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "PDF processing failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_pdf, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    private suspend fun processPdfFileAsXtch(
        file: File,
        fallbackTitle: String,
        notificationId: Int,
        remoteFolderOverride: String?,
        triggerSync: Boolean
    ) {
        val app = CrossSendApp.instance
        val (targetW, targetH) = EInkImageOptimizer.getTargetScreenDimensions(context)
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        val cleanTitle = sanitizeFilename(fallbackTitle)
        val fileName = "${timestamp}_${cleanTitle}.xtch"
        val pageCount = app.pdfExtractor.getPageCount(file)
        val docType = if (pageCount > 20) DocumentType.BOOK else DocumentType.ARTICLE
        val targetDir = File(app.libraryDir, docType.subfolder).apply { mkdirs() }
        val targetFile = ensureInsideDirectory(File(targetDir, fileName), targetDir)
        val tmpFile = ensureInsideDirectory(File(targetDir, "${fileName}.tmp"), targetDir)

        val renderedPages = app.pdfExtractor.renderPdfFileToXtch(
            file = file,
            outputFile = tmpFile,
            title = fallbackTitle,
            author = null,
            targetWidth = targetW,
            targetHeight = targetH
        )
        if (renderedPages <= 0) {
            tmpFile.delete()
            showErrorNotification(notificationId, context.getString(R.string.proc_error_xtch_failed))
            return
        }
        val remotePath = buildRemoteFilePath(docType, fileName, remoteFolderOverride)
        app.reconcileMutex.withLock {
            moveTempFileAtomically(tmpFile, targetFile)
            val doc = DocumentEntity(
                title = fallbackTitle,
                author = null,
                sourceUrl = null,
                type = docType,
                localPath = targetFile.absolutePath,
                fileName = fileName,
                remotePath = remotePath,
                fileSizeBytes = targetFile.length(),
                syncStatus = SyncStatus.PENDING_UPLOAD,
                renderMode = RenderMode.ORIGINAL_LAYOUT,
                excerpt = context.resources.getQuantityString(R.plurals.proc_preview_xtch_summary, renderedPages, renderedPages, targetW, targetH)
            )
            app.database.documentDao().insert(doc)
        }
        if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
            showProgressNotification(notificationId, fallbackTitle, context.getString(R.string.proc_progress_transferring), indeterminate = true)
            val syncRes = app.syncManager.performSync()
            handleSyncOutcome(notificationId, fallbackTitle, context.getString(R.string.proc_success_pdf_xtch_transferred), syncRes)
        } else if (triggerSync) {
            showSuccessNotification(notificationId, fallbackTitle, context.getString(R.string.proc_success_pdf_xtch_saved))
        } else {
            dismissNotification(notificationId)
        }
    }

    private suspend fun processExtractedPdf(
        extracted: ExtractedPdf,
        coverBitmap: android.graphics.Bitmap?,
        resolvedFileName: String,
        notificationId: Int,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) {
        val app = CrossSendApp.instance
        val coverImage = if (coverBitmap != null) {
            val opt = try {
                app.imageOptimizer.optimizeBitmap(coverBitmap, isCover = true)
            } finally {
                coverBitmap.recycle()
            }
            opt
        } else null

        val finalContentHtml = extracted.contentHtml

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.getDefault()).format(Date())
        val cleanTitle = sanitizeFilename(extracted.title)
        val fileName = "${timestamp}_${cleanTitle}.epub"

        val docType = if (extracted.pageCount > 20) DocumentType.BOOK else DocumentType.ARTICLE
        val targetDir = File(app.libraryDir, docType.subfolder).apply { mkdirs() }
        val targetFile = ensureInsideDirectory(File(targetDir, fileName), targetDir)
        val tmpFile = ensureInsideDirectory(File(targetDir, "${fileName}.tmp"), targetDir)

        val built = try {
            val success = app.epubBuilder.buildEpub(
                title = extracted.title,
                author = extracted.author,
                sourceUrl = resolvedFileName,
                contentHtml = finalContentHtml,
                coverImage = coverImage,
                inlineImages = emptyList(),
                outputFile = tmpFile,
                wordCount = extracted.wordCount,
                readingTimeMinutes = extracted.readingTimeMinutes,
                styling = currentSettings().toEpubStylingOptions()
            )
            if (success) {
                com.crosssend.app.util.EpubCoverLoader.saveColorCoverForDocument(context, fileName, coverImage?.colorCoverFile)
            }
            success
        } finally {
            coverImage?.localFile?.delete()
            coverImage?.colorCoverFile?.delete()
        }

        val excerpt = org.jsoup.Jsoup.parse(finalContentHtml.take(8192)).text().take(300).takeIf { it.isNotBlank() }

        if (built) {
            val remotePath = buildRemoteFilePath(docType, fileName, remoteFolderOverride)
            app.reconcileMutex.withLock {
                moveTempFileAtomically(tmpFile, targetFile)
                val doc = DocumentEntity(
                    title = extracted.title,
                    author = extracted.author,
                    sourceUrl = null,
                    type = docType,
                    localPath = targetFile.absolutePath,
                    fileName = fileName,
                    remotePath = remotePath,
                    fileSizeBytes = targetFile.length(),
                    syncStatus = SyncStatus.PENDING_UPLOAD,
                    excerpt = excerpt
                )
                app.database.documentDao().insert(doc)
            }

            if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                showProgressNotification(notificationId, extracted.title, context.getString(R.string.proc_progress_transferring), indeterminate = true)
                val syncRes = app.syncManager.performSync()
                handleSyncOutcome(notificationId, extracted.title, context.getString(R.string.proc_success_pdf_transferred), syncRes)
            } else if (triggerSync) {
                showSuccessNotification(notificationId, extracted.title, context.getString(R.string.proc_success_pdf_saved))
            } else {
                dismissNotification(notificationId)
            }
        } else {
            tmpFile.delete()
            showErrorNotification(notificationId, context.getString(R.string.proc_error_eink_failed))
        }
    }

    suspend fun processAcsmUri(
        uri: Uri,
        rawFileName: String,
        notificationId: Int = nextNotificationId()
    ) = withContext(Dispatchers.IO) {
        val safeRawName = sanitizeFileNameWithExtension(rawFileName, "acsm")
        showProgressNotification(notificationId, safeRawName, context.getString(R.string.proc_progress_reading_acsm), indeterminate = true)

        try {
            val acsmStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException(context.getString(R.string.proc_error_acsm_read))
            val acsmBytes = acsmStream.use { readBoundedBytes(it, MAX_ACSM_BYTES) }
                ?: throw IllegalArgumentException(context.getString(R.string.proc_error_acsm_too_large))
            processAcsmBytes(acsmBytes, safeRawName, notificationId)
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processAcsmUri failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_acsm, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    private suspend fun processAcsmFile(
        file: File,
        rawFileName: String,
        notificationId: Int = nextNotificationId()
    ) = withContext(Dispatchers.IO) {
        val safeRawName = sanitizeFileNameWithExtension(rawFileName, "acsm")
        showProgressNotification(notificationId, safeRawName, context.getString(R.string.proc_progress_reading_acsm), indeterminate = true)

        try {
            val acsmBytes = file.inputStream().use { readBoundedBytes(it, MAX_ACSM_BYTES) }
                ?: throw IllegalArgumentException(context.getString(R.string.proc_error_acsm_too_large))
            processAcsmBytes(acsmBytes, safeRawName, notificationId)
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processAcsmFile failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_acsm, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    private suspend fun processAcsmBytes(
        acsmBytes: ByteArray,
        safeRawName: String,
        notificationId: Int
    ) {
        val app = CrossSendApp.instance
        val acsmContent = String(acsmBytes, Charsets.UTF_8)

        // Extract metadata from ACSM XML
        val titleRegex = "<(?:[a-zA-Z0-9]+:)?title[^>]*>([^<]+)</(?:[a-zA-Z0-9]+:)?title>".toRegex(RegexOption.IGNORE_CASE)
        val creatorRegex = "<(?:[a-zA-Z0-9]+:)?creator[^>]*>([^<]+)</(?:[a-zA-Z0-9]+:)?creator>".toRegex(RegexOption.IGNORE_CASE)
        val srcRegex = "<(?:[a-zA-Z0-9]+:)?src[^>]*>([^<]+)</(?:[a-zA-Z0-9]+:)?src>".toRegex(RegexOption.IGNORE_CASE)

        val extractedTitle = titleRegex.find(acsmContent)?.groupValues?.get(1)?.trim()
        val extractedCreator = creatorRegex.find(acsmContent)?.groupValues?.get(1)?.trim()
        val srcUrl = srcRegex.find(acsmContent)?.groupValues?.get(1)?.trim()?.let {
            org.jsoup.parser.Parser.unescapeEntities(it, true)
        }

        val cleanTitle = if (!extractedTitle.isNullOrBlank()) {
            sanitizeFilename(extractedTitle)
        } else {
            sanitizeFilename(safeRawName.removeSuffix(".acsm"))
        }

        val author = extractedCreator?.takeIf { it.isNotBlank() }
        val booksDir = File(app.libraryDir, "books").apply { mkdirs() }

        // Attempt direct download if <src> URL is available and accessible
        var downloadedFile: File? = null
        if (!srcUrl.isNullOrBlank() && srcUrl.startsWith("https://", ignoreCase = true)) {
            try {
                require(EInkImageOptimizer.isSafeHttpsExternalUrl(srcUrl)) {
                    "Invalid or internal ACSM download URL blocked"
                }
                showProgressNotification(notificationId, cleanTitle, context.getString(R.string.proc_progress_downloading_book), indeterminate = true)
                val client = EInkImageOptimizer.getSafeInternetClient(
                    connectTimeoutSeconds = 8,
                    readTimeoutSeconds = 20
                )

                val req = okhttp3.Request.Builder()
                    .url(srcUrl)
                    .header("User-Agent", EInkImageOptimizer.DEFAULT_BROWSER_USER_AGENT)
                    .header("Accept-Language", EInkImageOptimizer.DEFAULT_ACCEPT_LANGUAGE)
                    .get()
                    .build()
                val tmpFile = ensureInsideDirectory(File(booksDir, "${sanitizeFileNameWithExtension("${cleanTitle}.acsm_dl", "tmp")}"), booksDir)
                try {
                    client.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val body = resp.body
                            val copiedBytes = if (body != null) {
                                tmpFile.outputStream().use { out ->
                                    body.byteStream().use { input ->
                                        copyBounded(input, out, 50L * 1024 * 1024)
                                    }
                                }
                            } else {
                                -1L
                            }
                            if (copiedBytes > 100L) {
                                val header = ByteArray(4)
                                val headerRead = tmpFile.inputStream().use { it.read(header) }
                                val isZip = headerRead >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
                                val isPdf = headerRead >= 4 &&
                                    header[0] == 0x25.toByte() &&
                                    header[1] == 0x50.toByte() &&
                                    header[2] == 0x44.toByte() &&
                                    header[3] == 0x46.toByte()

                                if (isZip || isPdf) {
                                    val ext = if (isPdf) "pdf" else "epub"
                                    val safeDownloadFileName = sanitizeFileNameWithExtension("${cleanTitle}.$ext", ext)
                                    val targetFile = ensureInsideDirectory(File(booksDir, safeDownloadFileName), booksDir)
                                    app.reconcileMutex.withLock {
                                        moveTempFileAtomically(tmpFile, targetFile)
                                    }
                                    downloadedFile = targetFile
                                }
                            }
                        }
                    }
                } finally {
                    if (tmpFile.exists() && tmpFile != downloadedFile) {
                        try { tmpFile.delete() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                SafeLogger.d(tag, "Direct download from ACSM <src> skipped (likely DRM-protected)")
            }
        }

        val finalFile: File
        val finalFileName: String
        val downloaded = downloadedFile
        val isEpub = downloaded != null
        val remotePath: String

        val booksFolder = currentSettings().defaultFolderFor(DocumentType.BOOK)
        app.reconcileMutex.withLock {
            if (downloaded != null) {
                finalFile = downloaded
                finalFileName = downloaded.name
                remotePath = buildRemoteFilePath(DocumentType.BOOK, finalFileName, null)
            } else {
                // Save the .acsm file. It must land in "/" on the reader for Protected Content
                finalFileName = sanitizeFileNameWithExtension("${cleanTitle}.acsm", "acsm")
                finalFile = ensureInsideDirectory(File(booksDir, finalFileName), booksDir)
                val tmpAcsm = ensureInsideDirectory(File(booksDir, "${finalFileName}.tmp"), booksDir)
                tmpAcsm.writeBytes(acsmBytes)
                moveTempFileAtomically(tmpAcsm, finalFile)
                remotePath = "/$finalFileName"
            }

            val doc = DocumentEntity(
                title = extractedTitle ?: cleanTitle,
                author = author,
                sourceUrl = srcUrl,
                type = DocumentType.BOOK,
                localPath = finalFile.absolutePath,
                fileName = finalFileName,
                remotePath = remotePath,
                fileSizeBytes = finalFile.length(),
                syncStatus = SyncStatus.PENDING_UPLOAD
            )
            app.database.documentDao().insert(doc)
        }

        if (app.wifiManager.isConnected() || app.webDavClient.isReachable()) {
            val syncRes = app.syncManager.performSync()
            val targetInfo = if (isEpub) "$booksFolder/" else context.getString(R.string.proc_acsm_root_dir)
            handleSyncOutcome(notificationId, extractedTitle ?: cleanTitle, context.getString(R.string.proc_success_acsm_transferred, targetInfo), syncRes)
        } else {
            val targetInfo = if (isEpub) "in $booksFolder/" else "in /"
            showSuccessNotification(notificationId, extractedTitle ?: cleanTitle, context.getString(R.string.proc_success_acsm_provided, targetInfo))
        }
    }

    private suspend fun processStagedFile(
        staged: StagedShareFile,
        mimeType: String,
        notificationId: Int = nextNotificationId(),
        renderModeOverride: RenderMode? = null,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val rawFileName = staged.displayName.ifBlank { "${context.getString(R.string.proc_default_file_prefix)}_${System.currentTimeMillis()}" }
        val fileName = sanitizeFileNameWithExtension(rawFileName)

        val isPdf = fileName.endsWith(".pdf", true) || mimeType.contains("pdf", ignoreCase = true)
        if (isPdf) {
            processPdfFile(
                staged.file,
                fileName,
                notificationId,
                renderModeOverride = renderModeOverride,
                remoteFolderOverride = remoteFolderOverride,
                triggerSync = triggerSync
            )
            return@withContext
        }

        val isAcsm = fileName.endsWith(".acsm", true) ||
            mimeType.contains("acsm", ignoreCase = true) ||
            mimeType.contains("adobe.adept", ignoreCase = true)
        if (isAcsm) {
            processAcsmFile(staged.file, fileName, notificationId)
            return@withContext
        }

        val isHtml = fileName.endsWith(".html", true) || fileName.endsWith(".htm", true) || mimeType.contains("html", ignoreCase = true)
        if (isHtml) {
            val htmlBytes = staged.file.inputStream().use { readBoundedBytes(it, MAX_HTML_BYTES) }
            if (htmlBytes == null) {
                showErrorNotification(notificationId, context.getString(R.string.proc_error_html_too_large))
                return@withContext
            }
            val htmlContent = String(htmlBytes, Charsets.UTF_8)
            if (htmlContent.isNotBlank()) {
                val titleFromFileName = fileName.substringBeforeLast('.')
                processHtmlContent(htmlContent, baseUrl = null, subject = titleFromFileName, notificationId = notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
                return@withContext
            }
        }

        val isEpub = fileName.endsWith(".epub", true) || mimeType.contains("epub", ignoreCase = true)
        val isText = fileName.endsWith(".txt", true) || fileName.endsWith(".md", true) || mimeType.startsWith("text/", ignoreCase = true)
        val isImage = fileName.endsWith(".png", true) || fileName.endsWith(".jpg", true) ||
            fileName.endsWith(".jpeg", true) || fileName.endsWith(".webp", true) ||
            fileName.endsWith(".bmp", true) || mimeType.startsWith("image/", ignoreCase = true)

        if (isImage) {
            if (fileName.matches(Regex("""^\d{15,}\.(png|jpg|webp)$""")) || rawFileName.contains("screenshot", ignoreCase = true)) {
                SafeLogger.w(tag, "Ignoring browser screenshot thumbnail")
                return@withContext
            }
            processSleepScreenFile(staged.file, rawFileName, notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
            return@withContext
        }

        val docType = when {
            isEpub -> {
                if (!hasZipMagicBytes(staged.file)) {
                    showErrorNotification(notificationId, context.getString(R.string.proc_error_unsupported_format, fileName))
                    return@withContext
                }
                DocumentType.BOOK
            }
            isText -> DocumentType.TEXT
            else -> {
                showErrorNotification(notificationId, context.getString(R.string.proc_error_unsupported_format, fileName))
                return@withContext
            }
        }
        val normalizedFileName = when {
            isEpub -> sanitizeFileNameWithExtension(fileName, "epub")
            fileName.endsWith(".md", ignoreCase = true) -> sanitizeFileNameWithExtension(fileName, "md")
            else -> sanitizeFileNameWithExtension(fileName, "txt")
        }

        showProgressNotification(notificationId, normalizedFileName, context.getString(R.string.proc_progress_copying_file), indeterminate = true)

        try {
            val targetDir = File(app.libraryDir, docType.subfolder).apply { mkdirs() }
            val targetFile = ensureInsideDirectory(File(targetDir, normalizedFileName), targetDir)
            val tmpFile = ensureInsideDirectory(File(targetDir, "${normalizedFileName}.tmp"), targetDir)

            val copiedBytes = try {
                staged.file.inputStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        copyBounded(input, output, MAX_FILE_COPY_BYTES)
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
            if (copiedBytes < 0L) {
                tmpFile.delete()
                throw IllegalArgumentException(context.getString(R.string.proc_error_file_too_large))
            }
            if (isEpub && !hasZipMagicBytes(tmpFile)) {
                tmpFile.delete()
                showErrorNotification(notificationId, context.getString(R.string.proc_error_unsupported_format, fileName))
                return@withContext
            }

            val remotePath = buildRemoteFilePath(docType, normalizedFileName, remoteFolderOverride)

            app.reconcileMutex.withLock {
                moveTempFileAtomically(tmpFile, targetFile)
                val doc = DocumentEntity(
                    title = normalizedFileName.substringBeforeLast('.'),
                    author = null,
                    sourceUrl = null,
                    type = docType,
                    localPath = targetFile.absolutePath,
                    fileName = normalizedFileName,
                    remotePath = remotePath,
                    fileSizeBytes = targetFile.length(),
                    syncStatus = SyncStatus.PENDING_UPLOAD
                )
                app.database.documentDao().insert(doc)
            }

            if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                val syncRes = app.syncManager.performSync()
                handleSyncOutcome(notificationId, normalizedFileName, context.getString(R.string.proc_success_transferred), syncRes)
            } else if (triggerSync) {
                showSuccessNotification(notificationId, normalizedFileName, context.getString(R.string.proc_success_saved_in, remotePath))
            } else {
                dismissNotification(notificationId)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processStagedFile failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_copying_file, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    private suspend fun processSleepScreenFile(
        file: File,
        rawFileName: String,
        notificationId: Int,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ): DocumentEntity? = withContext(Dispatchers.IO) {
        try {
            showProgressNotification(notificationId, "Sleepscreen", context.getString(R.string.proc_progress_optimizing_sleepscreen), indeterminate = true)
            if (file.length() > MAX_SLEEP_IMAGE_BYTES) {
                throw IllegalArgumentException(context.getString(R.string.proc_error_image_too_large))
            }
            val bmpBytes = imageOptimizer.optimizeSleepImage(file)
                ?: throw IllegalStateException(context.getString(R.string.proc_error_bmp_convert))
            saveAndSyncSleepScreenBmp(bmpBytes, rawFileName, notificationId, remoteFolderOverride, triggerSync)
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processSleepScreenFile failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_sleepscreen, SafeLogger.sanitizeMessage(e.localizedMessage)))
            null
        }
    }

    private suspend fun saveAndSyncSleepScreenBmp(
        bmpBytes: ByteArray,
        rawFileName: String,
        notificationId: Int,
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ): DocumentEntity {
        val app = CrossSendApp.instance

        val baseName = sanitizeFilename(rawFileName.substringBeforeLast('.'))
        val finalFileName = "${baseName}.bmp"

        val sleepDir = File(app.libraryDir, DocumentType.SLEEP.subfolder).apply { mkdirs() }
        val targetFile = ensureInsideDirectory(File(sleepDir, finalFileName), sleepDir)
        val tmpFile = ensureInsideDirectory(File(sleepDir, "${finalFileName}.tmp"), sleepDir)
        tmpFile.writeBytes(bmpBytes)

        val remotePath = buildRemoteFilePath(DocumentType.SLEEP, finalFileName, remoteFolderOverride)
        val doc = app.reconcileMutex.withLock {
            moveTempFileAtomically(tmpFile, targetFile)
            val entity = DocumentEntity(
                title = baseName,
                author = null,
                sourceUrl = null,
                type = DocumentType.SLEEP,
                localPath = targetFile.absolutePath,
                fileName = finalFileName,
                remotePath = remotePath,
                fileSizeBytes = targetFile.length(),
                createdAt = System.currentTimeMillis(),
                syncStatus = SyncStatus.PENDING_UPLOAD
            )
            val insertedId = app.database.documentDao().insert(entity)
            entity.copy(id = insertedId)
        }

        if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
            showProgressNotification(notificationId, baseName, context.getString(R.string.proc_progress_transferring), indeterminate = true)
            val syncRes = app.syncManager.performSync()
            handleSyncOutcome(notificationId, baseName, context.getString(R.string.proc_success_sleepscreen_transferred), syncRes)
            return app.database.documentDao().getById(doc.id) ?: doc
        } else if (triggerSync) {
            showSuccessNotification(notificationId, baseName, context.getString(R.string.proc_success_sleepscreen_saved))
        } else {
            dismissNotification(notificationId)
        }
        return doc
    }

    suspend fun processFileUri(
        uri: Uri,
        mimeType: String,
        notificationId: Int = nextNotificationId(),
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ) = withContext(Dispatchers.IO) {
        if (!isSafeSharedUri(uri)) {
            throw SecurityException(context.getString(R.string.proc_error_internal_access_denied))
        }
        val app = CrossSendApp.instance
        val rawFileName = getFileNameFromUri(uri) ?: "${context.getString(R.string.proc_default_file_prefix)}_${System.currentTimeMillis()}"
        val fileName = sanitizeFileNameWithExtension(rawFileName)

        val isPdf = fileName.endsWith(".pdf", true) || mimeType.contains("pdf")
        if (isPdf) {
            processPdfUri(uri, fileName, notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
            return@withContext
        }

        val isAcsm = fileName.endsWith(".acsm", true) ||
                mimeType.contains("acsm", ignoreCase = true) ||
                mimeType.contains("adobe.adept", ignoreCase = true)
        if (isAcsm) {
            processAcsmUri(uri, fileName, notificationId)
            return@withContext
        }

        val isHtml = fileName.endsWith(".html", true) || fileName.endsWith(".htm", true) || mimeType.contains("html", ignoreCase = true)
        if (isHtml) {
            val htmlStream = context.contentResolver.openInputStream(uri)
            if (htmlStream != null) {
                val htmlBytes = htmlStream.use { readBoundedBytes(it, MAX_HTML_BYTES) }
                if (htmlBytes == null) {
                    showErrorNotification(notificationId, context.getString(R.string.proc_error_html_too_large))
                    return@withContext
                }
                val htmlContent = String(htmlBytes, Charsets.UTF_8)
                if (htmlContent.isNotBlank()) {
                    val titleFromFileName = fileName.substringBeforeLast('.')
                    processHtmlContent(htmlContent, baseUrl = null, subject = titleFromFileName, notificationId = notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
                    return@withContext
                }
            }
        }

        val isEpub = fileName.endsWith(".epub", true) || mimeType.contains("epub", ignoreCase = true)
        val isText = fileName.endsWith(".txt", true) || fileName.endsWith(".md", true) || mimeType.startsWith("text/", ignoreCase = true)
        val isImage = fileName.endsWith(".png", true) || fileName.endsWith(".jpg", true) ||
                      fileName.endsWith(".jpeg", true) || fileName.endsWith(".webp", true) ||
                      fileName.endsWith(".bmp", true) || mimeType.startsWith("image/", ignoreCase = true)

        if (isImage) {
            // Drop browser screenshot thumbnail hashes completely
            if (fileName.matches(Regex("""^\d{15,}\.(png|jpg|webp)$""")) || uri.toString().contains("screenshot", ignoreCase = true)) {
                SafeLogger.w(tag, "Ignoring browser screenshot thumbnail")
                return@withContext
            }
            processSleepScreenUri(uri, notificationId, remoteFolderOverride = remoteFolderOverride, triggerSync = triggerSync)
            return@withContext
        }

        val docType = when {
            isEpub -> DocumentType.BOOK
            isText -> DocumentType.TEXT
            else -> {
                showErrorNotification(notificationId, context.getString(R.string.proc_error_unsupported_format, fileName))
                return@withContext
            }
        }
        val normalizedFileName = when {
            isEpub -> sanitizeFileNameWithExtension(fileName, "epub")
            fileName.endsWith(".md", ignoreCase = true) -> sanitizeFileNameWithExtension(fileName, "md")
            else -> sanitizeFileNameWithExtension(fileName, "txt")
        }

        showProgressNotification(notificationId, normalizedFileName, context.getString(R.string.proc_progress_copying_file), indeterminate = true)

        try {
            val targetDir = File(app.libraryDir, docType.subfolder).apply { mkdirs() }
            val targetFile = ensureInsideDirectory(File(targetDir, normalizedFileName), targetDir)
            val tmpFile = ensureInsideDirectory(File(targetDir, "${normalizedFileName}.tmp"), targetDir)

            val inputStream = context.contentResolver.openInputStream(uri)
                ?: throw IllegalArgumentException(context.getString(R.string.proc_error_file_read))
            val copiedBytes = try {
                inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        copyBounded(input, output, MAX_FILE_COPY_BYTES)
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
            if (copiedBytes < 0L) {
                tmpFile.delete()
                throw IllegalArgumentException(context.getString(R.string.proc_error_file_too_large))
            }
            if (isEpub && !hasZipMagicBytes(tmpFile)) {
                tmpFile.delete()
                showErrorNotification(notificationId, context.getString(R.string.proc_error_unsupported_format, fileName))
                return@withContext
            }

            val remotePath = buildRemoteFilePath(docType, normalizedFileName, remoteFolderOverride)

            app.reconcileMutex.withLock {
                moveTempFileAtomically(tmpFile, targetFile)
                val doc = DocumentEntity(
                    title = normalizedFileName.substringBeforeLast('.'),
                    author = null,
                    sourceUrl = null,
                    type = docType,
                    localPath = targetFile.absolutePath,
                    fileName = normalizedFileName,
                    remotePath = remotePath,
                    fileSizeBytes = targetFile.length(),
                    syncStatus = SyncStatus.PENDING_UPLOAD
                )
                app.database.documentDao().insert(doc)
            }

            if (triggerSync && (app.wifiManager.isConnected() || app.webDavClient.isReachable())) {
                val syncRes = app.syncManager.performSync()
                handleSyncOutcome(notificationId, normalizedFileName, context.getString(R.string.proc_success_transferred), syncRes)
            } else if (triggerSync) {
                showSuccessNotification(notificationId, normalizedFileName, context.getString(R.string.proc_success_saved_in, remotePath))
            } else {
                dismissNotification(notificationId)
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processFileUri failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_copying_file, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    /**
     * Converts any picked image URI into a 1-bit E-Ink BMP at the target device's
     * hardware resolution (e.g. 480x800 for X4, 528x792 for X3), saves as DocumentType.SLEEP,
     * and triggers device sync.
     */
    suspend fun processSleepScreenUri(
        uri: Uri,
        notificationId: Int = nextNotificationId(),
        remoteFolderOverride: String? = null,
        triggerSync: Boolean = true
    ): DocumentEntity? = withContext(Dispatchers.IO) {
        if (!isSafeSharedUri(uri)) {
            SafeLogger.w(tag, "processSleepScreenUri: Unsafe URI rejected: ${SafeLogger.redactUrl(uri.toString())}")
            showErrorNotification(notificationId, context.getString(R.string.proc_error_internal_access_denied))
            return@withContext null
        }
        val app = CrossSendApp.instance
        try {
            showProgressNotification(notificationId, "Sleepscreen", context.getString(R.string.proc_progress_optimizing_sleepscreen), indeterminate = true)
            val declaredLength = try {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) {
                -1L
            }
            if (declaredLength > MAX_SLEEP_IMAGE_BYTES) {
                throw IllegalArgumentException(context.getString(R.string.proc_error_image_too_large))
            }
            var streamOpened = false
            val bmpBytes = imageOptimizer.optimizeSleepImage(
                openStream = {
                    val stream = context.contentResolver.openInputStream(uri)
                    if (stream != null) streamOpened = true
                    stream
                }
            )
            if (!streamOpened) {
                throw IllegalArgumentException(context.getString(R.string.proc_error_image_read))
            }
            if (bmpBytes == null) {
                throw IllegalStateException(context.getString(R.string.proc_error_bmp_convert))
            }

            val rawFileName = getFileNameFromUri(uri) ?: "sleep_${System.currentTimeMillis()}"
            saveAndSyncSleepScreenBmp(bmpBytes, rawFileName, notificationId, remoteFolderOverride, triggerSync)
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processSleepScreenUri failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_sleepscreen, SafeLogger.sanitizeMessage(e.localizedMessage)))
            null
        }
    }

    suspend fun processRssItem(item: RssItem, feedTitle: String, notificationId: Int = nextNotificationId()) = withContext(Dispatchers.IO) {
        val app = CrossSendApp.instance
        val targetUrl = if (item.link.isNotBlank() && EInkImageOptimizer.isSafeExternalImageUrl(item.link)) {
            normalizeExternalHttpsUrl(item.link, stripTracking = shouldStripTracking())
        } else {
            ""
        }
        if (EInkImageOptimizer.isSafeHttpsExternalUrl(targetUrl) &&
            resolveRenderModeForUrl(targetUrl) == RenderMode.ORIGINAL_LAYOUT
        ) {
            processWebUrlOriginalLayout(
                url = targetUrl,
                fallbackTitle = item.title,
                author = item.author ?: feedTitle,
                publishedDate = item.publishedDate,
                notificationId = notificationId
            )
            return@withContext
        }
        showProgressNotification(notificationId, item.title, context.getString(R.string.proc_progress_optimizing_rss), indeterminate = true)

        try {
            val finalContentHtml = item.contentHtml

            val effectiveDate = item.publishedDate ?: Date()
            val datePrefix = DateUtils.formatForFilename(effectiveDate)
            val cleanTitle = sanitizeFilename(item.title)
            val fileName = "${datePrefix}_${cleanTitle}.epub"

            val articlesDir = File(app.libraryDir, "articles").apply { mkdirs() }
            val targetEpubFile = ensureInsideDirectory(File(articlesDir, fileName), articlesDir)
            val tmpEpubFile = ensureInsideDirectory(File(articlesDir, "${fileName}.tmp"), articlesDir)

            showProgressNotification(notificationId, item.title, context.getString(R.string.proc_progress_optimizing_images), indeterminate = true)
            val (coverImage, inlineImages) = optimizeArticleImagesConcurrently(
                imageOptimizer = app.imageOptimizer,
                coverUrl = item.imageUrls.firstOrNull(),
                inlineUrls = item.imageUrls.drop(1).take(10)
            )
            val remainingImages = if (coverImage != null) item.imageUrls.drop(1) else item.imageUrls

            val built = try {
                showProgressNotification(notificationId, item.title, context.getString(R.string.proc_progress_creating_epub), indeterminate = true)
                val success = app.epubBuilder.buildEpub(
                    title = item.title,
                    subtitle = item.description,
                    author = item.author ?: feedTitle,
                    sourceUrl = item.link,
                    contentHtml = finalContentHtml,
                    coverImage = coverImage,
                    inlineImages = inlineImages,
                    outputFile = tmpEpubFile,
                    wordCount = item.wordCount,
                    readingTimeMinutes = item.readingTimeMinutes,
                    publishedDate = item.publishedDate,
                    styling = currentSettings().toEpubStylingOptions()
                )
                if (success) {
                    com.crosssend.app.util.EpubCoverLoader.saveColorCoverForDocument(context, fileName, coverImage?.colorCoverFile)
                }
                success
            } finally {
                coverImage?.localFile?.delete()
                coverImage?.colorCoverFile?.delete()
                inlineImages.forEach { it.localFile.delete() }
            }

            val excerpt = item.description?.takeIf { it.isNotBlank() }?.let { org.jsoup.Jsoup.parse(it).text() }?.take(300)
                ?: org.jsoup.Jsoup.parse(finalContentHtml).text().take(300).takeIf { it.isNotBlank() }

            if (built) {
                app.reconcileMutex.withLock {
                    moveTempFileAtomically(tmpEpubFile, targetEpubFile)
                    upsertArticleDocument(
                        title = item.title,
                        author = item.author ?: feedTitle,
                        sourceUrl = item.link,
                        targetFile = targetEpubFile,
                        fileName = fileName,
                        excerpt = excerpt,
                        renderMode = RenderMode.READER,
                        publishedTimestamp = effectiveDate.time
                    )
                }

                // Record debug dump for RSS item
                val mockArticle = ExtractedArticle(
                    title = item.title,
                    subtitle = item.description,
                    author = item.author ?: feedTitle,
                    siteName = feedTitle,
                    leadImageUrl = coverImage?.let { item.imageUrls.firstOrNull() },
                    contentHtml = finalContentHtml,
                    imageUrls = remainingImages,
                    sourceUrl = item.link,
                    wordCount = item.wordCount,
                    readingTimeMinutes = item.readingTimeMinutes,
                    publishedDate = item.publishedDate
                )
                com.crosssend.app.util.DebugDumpManager.dumpItem(
                    context = context,
                    sourceType = "RSS_FEED",
                    sourceUrl = item.link,
                    inputSubject = feedTitle,
                    rawInput = item.contentHtml.ifBlank { item.description ?: "" },
                    article = mockArticle,
                    epubFile = targetEpubFile
                )

                if (app.wifiManager.isConnected() || app.webDavClient.isReachable()) {
                    val syncRes = app.syncManager.performSync()
                    handleSyncOutcome(notificationId, item.title, context.getString(R.string.proc_success_transferred), syncRes)
                } else {
                    showSuccessNotification(notificationId, item.title, context.getString(R.string.proc_success_saved_for_sync))
                }
            } else {
                tmpEpubFile.delete()
                showErrorNotification(notificationId, context.getString(R.string.proc_error_epub_failed))
            }
        } catch (e: Exception) {
            if (e is CancellationException) {
                dismissNotification(notificationId)
                throw e
            }
            SafeLogger.e(tag, "processRssItem failed", e)
            showErrorNotification(notificationId, context.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage)))
        }
    }

    private fun buildOpenAppPendingIntent(requestCode: Int): PendingIntent {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun buildOpenInBrowserPendingIntent(
        requestCode: Int,
        url: String,
        title: String?,
        docId: Long?,
        isOriginalLayout: Boolean
    ): PendingIntent {
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_WEBVIEW_URL, url)
            putExtra(MainActivity.EXTRA_WEBVIEW_TITLE, title ?: context.getString(R.string.proc_default_web_article_title))
            putExtra(MainActivity.EXTRA_INTERNAL_TOKEN, CrossSendApp.INTERNAL_NOTIFICATION_TOKEN)
            if (docId != null && docId > 0L) {
                putExtra(MainActivity.EXTRA_DOC_ID, docId)
            }
            putExtra(MainActivity.EXTRA_IS_ORIGINAL_LAYOUT, isOriginalLayout)
        }
        return PendingIntent.getActivity(
            context,
            requestCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun showProgressNotification(
        notificationId: Int,
        title: String,
        message: String,
        max: Int = 0,
        progress: Int = 0,
        indeterminate: Boolean = true,
        sourceUrl: String? = null,
        docId: Long? = null,
        isOriginalLayout: Boolean = false
    ) {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(message)
            .setProgress(max, progress, indeterminate)
            .setContentIntent(buildOpenAppPendingIntent(notificationId))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setVibrate(null)
            .setSound(null)

        if (!sourceUrl.isNullOrBlank() && EInkImageOptimizer.isSafeHttpsExternalUrl(sourceUrl)) {
            val browserPi = buildOpenInBrowserPendingIntent(
                requestCode = notificationId + 100_000,
                url = sourceUrl,
                title = title,
                docId = docId,
                isOriginalLayout = isOriginalLayout
            )
            builder.addAction(0, context.getString(R.string.proc_action_open_browser), browserPi)
        }

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Notification permission missing", e)
        }
    }

    fun dismissNotification(notificationId: Int) {
        try {
            NotificationManagerCompat.from(context).cancel(notificationId)
        } catch (e: Exception) {
            SafeLogger.w(tag, "Failed to dismiss notification", e)
        }
    }

    fun showSuccessNotification(notificationId: Int, title: String, subtitle: String) {
        val pendingIntent = buildOpenAppPendingIntent(notificationId)
        val builder = NotificationCompat.Builder(context, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setProgress(0, 0, false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setVibrate(null)
            .setSound(null)

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Notification permission missing", e)
        }
    }

    fun showErrorNotification(
        notificationId: Int,
        error: String,
        sourceUrl: String? = null,
        articleTitle: String? = null,
        docId: Long? = null,
        isOriginalLayout: Boolean = false
    ) {
        val safeError = SafeLogger.sanitizeMessage(error)
        try {
            CrossSendApp.instance.reportShareError(safeError)
        } catch (_: Exception) {}
        val builder = NotificationCompat.Builder(context, CHANNEL_ALERTS_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.proc_notification_alert_title))
            .setContentText(safeError)
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeError))
            .setContentIntent(buildOpenAppPendingIntent(notificationId))
            .setAutoCancel(true)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_ERROR)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setVibrate(null)
            .setSound(null)

        if (!sourceUrl.isNullOrBlank() && EInkImageOptimizer.isSafeHttpsExternalUrl(sourceUrl)) {
            val browserPi = buildOpenInBrowserPendingIntent(
                requestCode = notificationId + 100_000,
                url = sourceUrl,
                title = articleTitle,
                docId = docId,
                isOriginalLayout = isOriginalLayout
            )
            builder.addAction(0, context.getString(R.string.proc_action_open_browser), browserPi)
        }

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Notification permission missing", e)
        }
    }

    fun showPaywallLoginNotification(
        notificationId: Int,
        url: String,
        articleTitle: String?,
        docId: Long? = null
    ) {
        val titleText = articleTitle ?: context.getString(R.string.proc_default_web_article_title)
        val pendingIntent = buildOpenInBrowserPendingIntent(
            requestCode = notificationId,
            url = url,
            title = titleText,
            docId = docId,
            isOriginalLayout = false
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ACTION_REQUIRED_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.proc_login_required_title, titleText))
            .setContentText(context.getString(R.string.proc_login_required_text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(R.string.proc_login_required_big_text)))
            .setContentIntent(pendingIntent)
            .addAction(0, context.getString(R.string.proc_action_open_browser), pendingIntent)
            .setAutoCancel(true)
            .setOngoing(false)
            .setProgress(0, 0, false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setDefaults(NotificationCompat.DEFAULT_ALL)

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: SecurityException) {
            SafeLogger.w(tag, "Notification permission missing", e)
        }
    }

    private fun createNotificationChannel() {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        try {
            manager.deleteNotificationChannel("crosssend_share_channel")
            manager.deleteNotificationChannel("crosssend_alerts_channel")
        } catch (_: Exception) {}

        val progressChannel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.proc_channel_progress_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.proc_channel_progress_desc)
            enableVibration(false)
            vibrationPattern = null
            setSound(null, null)
        }
        manager.createNotificationChannel(progressChannel)

        val alertChannel = NotificationChannel(
            CHANNEL_ALERTS_ID,
            context.getString(R.string.proc_channel_alerts_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.proc_channel_alerts_desc)
            enableVibration(false)
            vibrationPattern = null
            setSound(null, null)
        }
        manager.createNotificationChannel(alertChannel)

        val actionRequiredChannel = NotificationChannel(
            CHANNEL_ACTION_REQUIRED_ID,
            context.getString(R.string.proc_channel_action_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.proc_channel_action_desc)
        }
        manager.createNotificationChannel(actionRequiredChannel)
    }

    fun extractTimestampFromUrl(url: String?): Date? {
        if (url.isNullOrBlank()) return null
        val match = "/([1-2][0-9]{9})(/|$)".toRegex().find(url) ?: return null
        val epochSeconds = match.groupValues[1].toLongOrNull() ?: return null
        if (epochSeconds in 1500000000L..2000000000L) { // 2017 to 2033
            return Date(epochSeconds * 1000L)
        }
        return null
    }

    private fun buildFallbackParagraphHtml(bodyLines: List<String>, title: String): String {
        val paragraphs = bodyLines
            .filter { it.isNotBlank() }
            .joinToString("\n") { line ->
                val escaped = line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                if (line.startsWith("&gt;") || line.startsWith(">")) {
                    "<blockquote>$escaped</blockquote>"
                } else {
                    "<p>$escaped</p>"
                }
            }
        return paragraphs.ifBlank { "<p>${title.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")}</p>" }
    }

    private fun getFileNameFromUri(uri: Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            try {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex != -1) {
                            result = cursor.getString(nameIndex)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        if (result == null) {
            result = uri.path?.substringAfterLast('/')
        }
        return result
    }

    fun isHtmlContent(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.startsWith("<!DOCTYPE", ignoreCase = true) ||
            trimmed.startsWith("<html", ignoreCase = true) ||
            trimmed.startsWith("<body", ignoreCase = true) ||
            trimmed.startsWith("<?xml", ignoreCase = true)) {
            return true
        }
        val htmlTagPattern = "<(html|head|body|article|main|div|section|p|h1|h2|script|style)[^>]*>".toRegex(RegexOption.IGNORE_CASE)
        val matches = htmlTagPattern.findAll(trimmed).take(5).toList()
        return matches.size >= 3
    }

    internal fun inferBaseUrlFromHtml(html: String): String {
        val canonicalMatch = "<link[^>]+rel=[\"']canonical[\"'][^>]+href=[\"']([^\"']+)[\"']".toRegex(RegexOption.IGNORE_CASE).find(html)
            ?: "<link[^>]+href=[\"']([^\"']+)[\"'][^>]+rel=[\"']canonical[\"']".toRegex(RegexOption.IGNORE_CASE).find(html)
        if (canonicalMatch != null) {
            val candidate = canonicalMatch.groupValues[1].trim()
            if (EInkImageOptimizer.isSafeHttpsExternalUrl(candidate)) return candidate
        }

        val ogUrlMatch = "<meta[^>]+property=[\"']og:url[\"'][^>]+content=[\"']([^\"']+)[\"']".toRegex(RegexOption.IGNORE_CASE).find(html)
            ?: "<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+property=[\"']og:url[\"']".toRegex(RegexOption.IGNORE_CASE).find(html)
        if (ogUrlMatch != null) {
            val candidate = ogUrlMatch.groupValues[1].trim()
            if (EInkImageOptimizer.isSafeHttpsExternalUrl(candidate)) return candidate
        }

        // Find common absolute links
        val urlRegex = "https://([a-zA-Z0-9.-]+\\.[a-zA-Z]{2,6})".toRegex()
        val hosts = urlRegex.findAll(html.take(20000)).map { it.groupValues[1] }
            .filter { !it.contains("google") && !it.contains("schema.org") && !it.contains("w3.org") }
            .toList()
        val topHost = hosts.groupBy { it }.maxByOrNull { it.value.size }?.key
        if (topHost != null) {
            val candidate = "https://$topHost"
            if (EInkImageOptimizer.isSafeHttpsExternalUrl(candidate)) return candidate
        }

        return "https://crosssend.local"
    }

    private fun cleanFallbackTitle(rawTitle: String): String {
        return CrossSendApp.instance.articleExtractor.cleanTitle(rawTitle).ifBlank { rawTitle }
    }

    fun sanitizeFilename(name: String): String {
        val fallback = if (Locale.getDefault().language == "de") "Dokument" else "Document"
        return name.replace(Regex("[^a-zA-Z0-9äöüÄÖÜß_-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
            .ifBlank { fallback }
            .take(50)
    }

    fun sanitizeFileNameWithExtension(rawName: String, fallbackExt: String = ""): String {
        val cleanName = rawName.substringAfterLast('/').substringAfterLast('\\')
        val dotIndex = cleanName.lastIndexOf('.')
        val (baseName, ext) = if (dotIndex >= 0) {
            cleanName.substring(0, dotIndex) to cleanName.substring(dotIndex + 1)
        } else {
            cleanName to fallbackExt
        }
        val safeBase = sanitizeFilename(baseName)
        val safeExt = ext.replace(Regex("[^a-zA-Z0-9]"), "").take(10)
        return if (safeExt.isNotBlank()) "$safeBase.$safeExt" else safeBase
    }

    private suspend fun optimizeArticleImagesConcurrently(
        imageOptimizer: EInkImageOptimizer,
        coverUrl: String?,
        inlineUrls: List<String>
    ): Pair<OptimizedImage?, List<OptimizedImage>> = coroutineScope {
        val settings = currentSettings()
        val prefs = context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE)
        val profile = EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString(
            prefs.getString("device_model", "X4")
        )
        val maxInlineDim = minOf(settings.imageMaxDim, profile.screenWidth)
        val maxCoverDim = minOf(settings.imageMaxDim, 360)
        val semaphore = Semaphore(3)
        val coverDeferred = coverUrl?.let { url ->
            async {
                semaphore.withPermit {
                    imageOptimizer.optimizeImage(
                        url,
                        0,
                        isCover = true,
                        maxDimOverride = maxCoverDim,
                        jpegQualityOverride = settings.imageJpegQuality
                    )
                }
            }
        }
        val inlineDeferreds = inlineUrls.mapIndexed { index, imgUrl ->
            async {
                semaphore.withPermit {
                    imageOptimizer.optimizeImage(
                        imgUrl,
                        index + 1,
                        isCover = false,
                        maxDimOverride = maxInlineDim,
                        jpegQualityOverride = settings.imageJpegQuality
                    )
                }
            }
        }
        val coverImage = coverDeferred?.await()
        val inlineImages = inlineDeferreds.awaitAll().filterNotNull()
        coverImage to inlineImages
    }

    fun ensureInsideDirectory(file: File, dir: File): File {
        val dirCanonical = dir.canonicalPath
        val fileCanonical = file.canonicalPath
        if (!fileCanonical.startsWith(dirCanonical + File.separator)) {
            throw SecurityException("Invalid file path")
        }
        return file
    }
}
