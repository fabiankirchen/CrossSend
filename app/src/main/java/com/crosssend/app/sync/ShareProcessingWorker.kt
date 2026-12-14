package com.crosssend.app.sync

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.ShareProcessOutcome
import com.crosssend.app.converter.StagedShareFile
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ShareProcessingWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        try {
            setForeground(getForegroundInfo())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SafeLogger.w(TAG, "setForeground skipped in background", e)
        }

        val shareId = inputData.getString(KEY_SHARE_ID)
        if (shareId != null && isShareCompleted(shareId)) {
            return Result.success()
        }

        val app = (applicationContext as? CrossSendApp) ?: CrossSendApp.instance
        val incomingRoot = File(app.cacheDir, "incoming_shares").canonicalFile

        fun resolveSafeStagedFile(rawPath: String?): File? {
            if (rawPath.isNullOrBlank()) return null
            return try {
                val candidate = File(rawPath).canonicalFile
                if (candidate.path.startsWith(incomingRoot.path + File.separator)) candidate else null
            } catch (_: Exception) {
                null
            }
        }

        val textFilePath = inputData.getString(KEY_SHARED_TEXT_FILE_PATH)
        val textFile = withContext(Dispatchers.IO) { resolveSafeStagedFile(textFilePath) }

        val paths = inputData.getStringArray(KEY_FILE_PATHS).orEmpty()
        val names = inputData.getStringArray(KEY_FILE_NAMES).orEmpty()
        val mimes = inputData.getStringArray(KEY_FILE_MIMES).orEmpty()
        val stagedFiles = withContext(Dispatchers.IO) {
            paths.mapIndexedNotNull { idx, path ->
                val f = resolveSafeStagedFile(path) ?: return@mapIndexedNotNull null
                val name = names.getOrNull(idx).orEmpty().ifBlank { f.name }
                val mime = mimes.getOrNull(idx)?.takeIf { it.isNotBlank() }
                if (f.exists()) StagedShareFile(f, name, mime) else null
            }
        }

        val canRetry = runAttemptCount < MAX_RETRY_ATTEMPTS

        val activeShare = shareId?.let { activeShares[it] }
        if (activeShare != null) {
            activeShare.workerJoined.set(true)
            return try {
                val outcome = activeShare.deferred.await()
                mapOutcomeToWorkResult(
                    app = app,
                    shareId = shareId,
                    outcome = outcome,
                    stagedFiles = stagedFiles,
                    textFile = textFile,
                    allowRetry = canRetry
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SafeLogger.w(TAG, "Joined in-process share threw exception", e)
                if (canRetry) Result.retry() else Result.failure()
            }
        }

        return try {
            val subject = inputData.getString(KEY_SUBJECT)
            val sharedText = if (textFile != null && textFile.exists()) {
                textFile.readText(Charsets.UTF_8)
            } else {
                inputData.getString(KEY_SHARED_TEXT)
            }
            val mimeType = inputData.getString(KEY_MIME_TYPE).orEmpty()
            val renderMode = inputData.getString(KEY_RENDER_MODE)?.let { raw ->
                runCatching { RenderMode.valueOf(raw) }.getOrNull()
            }
            val remoteFolder = inputData.getString(KEY_REMOTE_FOLDER)
            val triggerSync = inputData.getBoolean(KEY_TRIGGER_SYNC, true)

            val outcome = app.documentProcessor.handleStagedShare(
                stagedFiles = stagedFiles,
                subject = subject,
                sharedText = sharedText,
                mimeType = mimeType,
                renderModeOverride = renderMode,
                remoteFolderOverride = remoteFolder,
                triggerSync = triggerSync,
                cleanupStagedFiles = false,
                suppressRetryableErrorNotification = canRetry
            )
            mapOutcomeToWorkResult(
                app = app,
                shareId = shareId,
                outcome = outcome,
                stagedFiles = stagedFiles,
                textFile = textFile,
                allowRetry = canRetry
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (DocumentProcessor.isRetryableShareException(e) && canRetry) {
                SafeLogger.w(TAG, "ShareProcessingWorker transient failure; scheduling retry", e)
                return Result.retry()
            }
            SafeLogger.e(TAG, "ShareProcessingWorker failed", e)
            val errMsg = applicationContext.getString(
                R.string.proc_error_prefix,
                SafeLogger.sanitizeMessage(e.localizedMessage)
            )
            app.documentProcessor.showErrorNotification(app.documentProcessor.nextNotificationId(), errMsg)
            if (shareId != null) markShareCompleted(shareId)
            cleanupShareArtifacts(app, stagedFiles, textFile)
            Result.failure()
        }
    }

    private fun mapOutcomeToWorkResult(
        app: CrossSendApp,
        shareId: String?,
        outcome: ShareProcessOutcome,
        stagedFiles: List<StagedShareFile>,
        textFile: File?,
        allowRetry: Boolean
    ): Result {
        return when (outcome) {
            ShareProcessOutcome.Success,
            ShareProcessOutcome.PaywallOrLoginRequired -> {
                if (shareId != null) markShareCompleted(shareId)
                if (shouldCleanupAfterOutcome(outcome, willRetry = false)) {
                    cleanupShareArtifacts(app, stagedFiles, textFile)
                }
                Result.success()
            }
            is ShareProcessOutcome.PermanentError -> {
                if (shareId != null) markShareCompleted(shareId)
                if (shouldCleanupAfterOutcome(outcome, willRetry = false)) {
                    cleanupShareArtifacts(app, stagedFiles, textFile)
                }
                Result.failure()
            }
            is ShareProcessOutcome.RetryableError -> {
                if (allowRetry) {
                    Result.retry()
                } else {
                    app.documentProcessor.showErrorNotification(
                        app.documentProcessor.nextNotificationId(),
                        outcome.message
                    )
                    if (shareId != null) markShareCompleted(shareId)
                    if (shouldCleanupAfterOutcome(outcome, willRetry = false)) {
                        cleanupShareArtifacts(app, stagedFiles, textFile)
                    }
                    Result.failure()
                }
            }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val openIntent = Intent(applicationContext, com.crosssend.app.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(applicationContext, DocumentProcessor.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(applicationContext.getString(R.string.worker_share_processing_title))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "ShareProcessingWorker"
        private const val NOTIFICATION_ID = 9001
        private const val MAX_RETRY_ATTEMPTS = 3
        private const val FALLBACK_INITIAL_DELAY_SECONDS = 20L
        private const val COMPLETED_TTL_MS = 10L * 60L * 1000L
        private val URL_EXTRACT_REGEX = "(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)".toRegex()

        private data class ActiveShare(
            val deferred: Deferred<ShareProcessOutcome>,
            val workerJoined: AtomicBoolean = AtomicBoolean(false)
        )

        private const val KEY_SHARE_ID = "share_id"
        private const val KEY_FILE_PATHS = "file_paths"
        private const val KEY_FILE_NAMES = "file_names"
        private const val KEY_FILE_MIMES = "file_mimes"
        private const val KEY_SUBJECT = "subject"
        private const val KEY_SHARED_TEXT = "shared_text"
        private const val KEY_SHARED_TEXT_FILE_PATH = "shared_text_file_path"
        private const val KEY_MIME_TYPE = "mime_type"
        private const val KEY_RENDER_MODE = "render_mode"
        private const val KEY_REMOTE_FOLDER = "remote_folder"
        private const val KEY_TRIGGER_SYNC = "trigger_sync"

        private val completedShares = ConcurrentHashMap<String, Long>()
        private val activeShares = ConcurrentHashMap<String, ActiveShare>()

        private fun uniqueWorkName(shareId: String): String = "share_work_$shareId"

        internal fun shouldCleanupAfterOutcome(outcome: ShareProcessOutcome, willRetry: Boolean): Boolean {
            return !willRetry
        }

        internal fun isUrlOnlyShare(stagedFiles: List<StagedShareFile>, sharedText: String?): Boolean {
            if (stagedFiles.isNotEmpty()) return false
            val trimmed = sharedText?.trim() ?: return false
            return URL_EXTRACT_REGEX.containsMatchIn(trimmed)
        }

        internal fun markShareCompleted(shareId: String, nowMs: Long = System.currentTimeMillis()) {
            completedShares.entries.removeIf { nowMs - it.value > COMPLETED_TTL_MS }
            completedShares[shareId] = nowMs
        }

        internal fun isShareCompleted(shareId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
            val timestamp = completedShares[shareId] ?: return false
            if (nowMs - timestamp > COMPLETED_TTL_MS) {
                completedShares.remove(shareId, timestamp)
                return false
            }
            return true
        }

        internal fun clearShareTrackingForTests() {
            completedShares.clear()
            activeShares.clear()
        }

        private fun cleanupShareArtifacts(
            app: CrossSendApp,
            stagedFiles: List<StagedShareFile>,
            textFile: File?
        ) {
            try {
                textFile?.delete()
            } catch (_: Exception) {}
            app.documentProcessor.cleanupStagedFiles(stagedFiles)
        }

        private fun buildWorkPayload(
            context: Context,
            shareId: String,
            stagedFiles: List<StagedShareFile>,
            subject: String?,
            sharedText: String?,
            mimeType: String,
            renderModeOverride: RenderMode?,
            remoteFolderOverride: String?,
            triggerSync: Boolean
        ): Pair<Data, File?> {
            val dataBuilder = Data.Builder()
                .putString(KEY_SHARE_ID, shareId)
                .putStringArray(KEY_FILE_PATHS, stagedFiles.map { it.file.absolutePath }.toTypedArray())
                .putStringArray(KEY_FILE_NAMES, stagedFiles.map { it.displayName }.toTypedArray())
                .putStringArray(KEY_FILE_MIMES, stagedFiles.map { it.mimeType.orEmpty() }.toTypedArray())
                .putString(KEY_SUBJECT, subject?.take(500))
                .putString(KEY_MIME_TYPE, mimeType)
                .putString(KEY_RENDER_MODE, renderModeOverride?.name)
                .putString(KEY_REMOTE_FOLDER, remoteFolderOverride)
                .putBoolean(KEY_TRIGGER_SYNC, triggerSync)

            // WorkManager Data rejects payloads > 10 KB; spill large HTML/text shares safely to cacheDir.
            var textFile: File? = null
            if (sharedText != null && sharedText.toByteArray(Charsets.UTF_8).size > 5120) {
                val shareTextDir = File(context.cacheDir, "incoming_shares").apply { mkdirs() }
                val spilledFile = File(shareTextDir, "text_${UUID.randomUUID()}.txt")
                spilledFile.writeText(sharedText, Charsets.UTF_8)
                dataBuilder.putString(KEY_SHARED_TEXT_FILE_PATH, spilledFile.absolutePath)
                textFile = spilledFile
            } else {
                dataBuilder.putString(KEY_SHARED_TEXT, sharedText)
            }
            return dataBuilder.build() to textFile
        }

        internal fun buildWorkRequest(
            inputData: Data,
            requireNetwork: Boolean,
            initialDelaySeconds: Long = 0L,
            expedited: Boolean = false
        ): OneTimeWorkRequest {
            val builder = OneTimeWorkRequestBuilder<ShareProcessingWorker>()
                .setInputData(inputData)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15L, TimeUnit.SECONDS)
            if (requireNetwork) {
                builder.setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
            }
            if (initialDelaySeconds > 0L) {
                builder.setInitialDelay(initialDelaySeconds, TimeUnit.SECONDS)
            }
            if (expedited) {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
            return builder.build()
        }

        fun dispatch(
            app: CrossSendApp,
            stagedFiles: List<StagedShareFile>,
            subject: String?,
            sharedText: String?,
            mimeType: String,
            renderModeOverride: RenderMode? = null,
            remoteFolderOverride: String? = null,
            triggerSync: Boolean = true
        ) {
            val shareId = UUID.randomUUID().toString()
            val workerJoined = AtomicBoolean(false)
            val deferred = app.applicationScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                var textFile: File? = null
                try {
                    val (inputData, spilledTextFile) = buildWorkPayload(
                        context = app,
                        shareId = shareId,
                        stagedFiles = stagedFiles,
                        subject = subject,
                        sharedText = sharedText,
                        mimeType = mimeType,
                        renderModeOverride = renderModeOverride,
                        remoteFolderOverride = remoteFolderOverride,
                        triggerSync = triggerSync
                    )
                    textFile = spilledTextFile

                    // Process-death fallback: non-expedited so Android 14-17 JobScheduler never drops it on bind.
                    val fallbackRequest = buildWorkRequest(
                        inputData = inputData,
                        requireNetwork = false,
                        initialDelaySeconds = FALLBACK_INITIAL_DELAY_SECONDS,
                        expedited = false
                    )
                    WorkManager.getInstance(app).enqueueUniqueWork(
                        uniqueWorkName(shareId),
                        ExistingWorkPolicy.KEEP,
                        fallbackRequest
                    )

                    val outcome = try {
                        app.documentProcessor.handleStagedShare(
                            stagedFiles = stagedFiles,
                            subject = subject,
                            sharedText = sharedText,
                            mimeType = mimeType,
                            renderModeOverride = renderModeOverride,
                            remoteFolderOverride = remoteFolderOverride,
                            triggerSync = triggerSync,
                            cleanupStagedFiles = false,
                            suppressRetryableErrorNotification = true
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (DocumentProcessor.isRetryableShareException(e)) {
                            SafeLogger.w(TAG, "In-process share hit transient error; deferring to WorkManager retry", e)
                            ShareProcessOutcome.RetryableError(
                                app.getString(R.string.proc_error_prefix, SafeLogger.sanitizeMessage(e.localizedMessage))
                            )
                        } else {
                            SafeLogger.e(TAG, "In-process share failed permanently", e)
                            val errMsg = app.getString(
                                R.string.proc_error_prefix,
                                SafeLogger.sanitizeMessage(e.localizedMessage)
                            )
                            app.documentProcessor.showErrorNotification(app.documentProcessor.nextNotificationId(), errMsg)
                            ShareProcessOutcome.PermanentError(errMsg)
                        }
                    }

                    when (outcome) {
                        ShareProcessOutcome.Success,
                        ShareProcessOutcome.PaywallOrLoginRequired,
                        is ShareProcessOutcome.PermanentError -> {
                            markShareCompleted(shareId)
                            cleanupShareArtifacts(app, stagedFiles, textFile)
                            if (!workerJoined.get()) {
                                WorkManager.getInstance(app).cancelUniqueWork(uniqueWorkName(shareId))
                            }
                        }
                        is ShareProcessOutcome.RetryableError -> {
                            if (!workerJoined.get()) {
                                val retryRequest = buildWorkRequest(
                                    inputData = inputData,
                                    requireNetwork = isUrlOnlyShare(stagedFiles, sharedText),
                                    initialDelaySeconds = 0L,
                                    expedited = false
                                )
                                WorkManager.getInstance(app).enqueueUniqueWork(
                                    uniqueWorkName(shareId),
                                    ExistingWorkPolicy.REPLACE,
                                    retryRequest
                                )
                            }
                        }
                    }
                    outcome
                } finally {
                    activeShares.remove(shareId)
                }
            }
            activeShares[shareId] = ActiveShare(deferred, workerJoined)
            deferred.start()
        }

        fun enqueue(
            context: Context,
            stagedFiles: List<StagedShareFile>,
            subject: String?,
            sharedText: String?,
            mimeType: String,
            renderModeOverride: RenderMode? = null,
            remoteFolderOverride: String? = null,
            triggerSync: Boolean = true
        ) {
            enqueueInternal(
                context = context,
                stagedFiles = stagedFiles,
                subject = subject,
                sharedText = sharedText,
                mimeType = mimeType,
                renderModeOverride = renderModeOverride,
                remoteFolderOverride = remoteFolderOverride,
                triggerSync = triggerSync
            )
        }

        private fun enqueueInternal(
            context: Context,
            stagedFiles: List<StagedShareFile>,
            subject: String?,
            sharedText: String?,
            mimeType: String,
            renderModeOverride: RenderMode?,
            remoteFolderOverride: String?,
            triggerSync: Boolean
        ) {
            val shareId = UUID.randomUUID().toString()
            val (inputData, _) = buildWorkPayload(
                context = context,
                shareId = shareId,
                stagedFiles = stagedFiles,
                subject = subject,
                sharedText = sharedText,
                mimeType = mimeType,
                renderModeOverride = renderModeOverride,
                remoteFolderOverride = remoteFolderOverride,
                triggerSync = triggerSync
            )
            val request = buildWorkRequest(
                inputData = inputData,
                requireNetwork = isUrlOnlyShare(stagedFiles, sharedText),
                initialDelaySeconds = 0L,
                expedited = false
            )
            WorkManager.getInstance(context).enqueueUniqueWork(
                uniqueWorkName(shareId),
                ExistingWorkPolicy.KEEP,
                request
            )
        }
    }
}
