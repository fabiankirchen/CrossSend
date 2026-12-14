package com.crosssend.app.share

import android.content.Intent
import android.content.res.Resources
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.crosssend.app.CrossSendApp
import com.crosssend.app.MainActivity
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.StagedShareFile
import com.crosssend.app.data.local.DomainHostUtils
import com.crosssend.app.data.local.DomainPreferenceEntity
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.settings.AppThemeMode
import com.crosssend.app.data.settings.ShareFlowMode
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.sync.ShareProcessingWorker
import com.crosssend.app.ui.share.ShareBottomSheet
import com.crosssend.app.ui.share.ShareSheetPayload
import com.crosssend.app.ui.theme.CrossSendTheme
import com.crosssend.app.util.SafeLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class ShareHandlerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val action = intent.action
        val type = intent.type ?: ""

        if (Intent.ACTION_SEND != action && Intent.ACTION_SEND_MULTIPLE != action && Intent.ACTION_VIEW != action) {
            finish()
            return
        }

        val subject = (intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)
            ?: intent.getCharSequenceExtra(Intent.EXTRA_TITLE)
            ?: intent.getStringExtra("subject")
            ?: intent.clipData?.description?.label)?.toString()?.trim()

        val clipText = intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        val sharedText = extractSharedText(
            extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT),
            extraHtmlText = intent.getCharSequenceExtra(Intent.EXTRA_HTML_TEXT),
            clipText = clipText
        )

        val multiUris = if (Intent.ACTION_SEND_MULTIPLE == action) {
            val streamList = IntentCompat.getParcelableArrayListExtra(
                intent,
                Intent.EXTRA_STREAM,
                Uri::class.java
            ).orEmpty()
            val collected = streamList.ifEmpty {
                val clip = intent.clipData
                if (clip != null) {
                    (0 until clip.itemCount).mapNotNull { index -> clip.getItemAt(index).uri }
                } else {
                    emptyList()
                }
            }
            collected.distinct()
        } else {
            emptyList()
        }

        val urisToStage: List<Uri> = if (multiUris.isNotEmpty()) {
            val safeUris = multiUris.filter { DocumentProcessor.isSafeSharedUri(this, it) }
                .take(MAX_MULTI_SHARE_URIS)
            if (safeUris.isEmpty()) {
                SafeLogger.w("ShareHandler", "Blocked all unsafe shared URIs in ACTION_SEND_MULTIPLE")
                Toast.makeText(this, getString(R.string.share_blocked_unsafe_uri), Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            SafeLogger.d("ShareHandler", "Received batch share ($action): count=${safeUris.size}")
            safeUris
        } else {
            val explicitUri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                ?: intent.data
            val streamUri = explicitUri
                ?: if (shouldIgnoreClipUriFallback(type, sharedText)) {
                    null
                } else {
                    intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
                }

            if (streamUri != null && !DocumentProcessor.isSafeSharedUri(this, streamUri)) {
                SafeLogger.w("ShareHandler", "Blocked unsafe shared URI (scheme=${streamUri.scheme})")
                Toast.makeText(this, getString(R.string.share_blocked_unsafe_uri), Toast.LENGTH_SHORT).show()
                finish()
                return
            }
            SafeLogger.d("ShareHandler", "Received share/view ($action): hasUri=${streamUri != null}")
            listOfNotNull(streamUri)
        }

        val app = application as CrossSendApp
        val immediateInstant = app.settingsRepository.settings.value.shareFlowMode == ShareFlowMode.INSTANT_BACKGROUND

        if (urisToStage.isEmpty()) {
            if (immediateInstant) {
                Toast.makeText(this, getString(R.string.share_receiving_content), Toast.LENGTH_SHORT).show()
                ShareProcessingWorker.dispatch(
                    app = app,
                    stagedFiles = emptyList(),
                    subject = subject,
                    sharedText = sharedText,
                    mimeType = type
                )
                finish()
                return
            }
            presentShareSheet(
                app = app,
                urisToStage = emptyList(),
                subject = subject,
                sharedText = sharedText,
                mimeType = type
            )
            return
        }

        if (!immediateInstant) {
            presentShareSheet(
                app = app,
                urisToStage = urisToStage,
                subject = subject,
                sharedText = sharedText,
                mimeType = type
            )
            return
        }

        Toast.makeText(this, getString(R.string.share_receiving_content), Toast.LENGTH_SHORT).show()

        // Copy content:// streams into cacheDir before calling finish() so temporary URI grants never expire mid-read.
        lifecycleScope.launch(Dispatchers.IO) {
            val result = stageSharedUris(urisToStage, type)
            if (result.stagedFiles.isEmpty()) {
                result.stageDir?.deleteRecursively()
                if (!sharedText.isNullOrBlank()) {
                    ShareProcessingWorker.dispatch(
                        app = app,
                        stagedFiles = emptyList(),
                        subject = subject,
                        sharedText = sharedText,
                        mimeType = type
                    )
                    withContext(Dispatchers.Main) {
                        if (!isFinishing && !isDestroyed) finish()
                    }
                } else {
                    val errorRes = if (result.exceededLimit) R.string.proc_error_file_too_large else R.string.proc_error_file_read
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@ShareHandlerActivity, getString(errorRes), Toast.LENGTH_SHORT).show()
                        if (!isFinishing && !isDestroyed) finish()
                    }
                }
            } else {
                ShareProcessingWorker.dispatch(
                    app = app,
                    stagedFiles = result.stagedFiles,
                    subject = subject,
                    sharedText = sharedText,
                    mimeType = type
                )
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) finish()
                }
            }
        }
    }

    private fun stageSharedUris(
        urisToStage: List<Uri>,
        mimeType: String
    ): ShareStagingResult {
        val stageDir = File(cacheDir, "incoming_shares/${UUID.randomUUID()}").apply { mkdirs() }
        val stageDirCanonical = stageDir.canonicalPath
        val stagedFiles = mutableListOf<StagedShareFile>()
        var exceededLimit = false
        var totalStagedBytes = 0L

        try {
            for ((index, uri) in urisToStage.take(MAX_MULTI_SHARE_URIS).withIndex()) {
                val remainingBudget = MAX_MULTI_SHARE_TOTAL_BYTES - totalStagedBytes
                if (remainingBudget <= 0L) {
                    exceededLimit = true
                    break
                }
                val displayName = resolveDisplayName(uri) ?: "shared_$index"
                val resolvedMime = contentResolver.getType(uri) ?: mimeType.takeIf { it.isNotBlank() }
                val safeName = "${index}_${sanitizeTempFileName(displayName)}"
                val destFile = File(stageDir, safeName)
                if (!destFile.canonicalPath.startsWith(stageDirCanonical + File.separator)) {
                    continue
                }

                val perFileLimit = minOf(DocumentProcessor.MAX_FILE_COPY_BYTES, remainingBudget)
                val copiedBytes = try {
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(destFile).use { output ->
                            DocumentProcessor.copyBounded(input, output, perFileLimit)
                        }
                    } ?: -2L
                } catch (e: Exception) {
                    SafeLogger.w("ShareHandler", "Failed to stage shared URI", e)
                    -2L
                }

                if (copiedBytes >= 0L) {
                    totalStagedBytes += copiedBytes
                    stagedFiles.add(StagedShareFile(destFile, displayName, resolvedMime))
                } else {
                    destFile.delete()
                    if (copiedBytes == -1L) {
                        exceededLimit = true
                    }
                }
            }
        } catch (e: CancellationException) {
            stageDir.deleteRecursively()
            throw e
        }

        return if (stagedFiles.isEmpty()) {
            stageDir.deleteRecursively()
            ShareStagingResult(emptyList(), null, exceededLimit)
        } else {
            ShareStagingResult(stagedFiles, stageDir, exceededLimit)
        }
    }

    private fun presentShareSheet(
        app: CrossSendApp,
        urisToStage: List<Uri>,
        subject: String?,
        sharedText: String?,
        mimeType: String
    ) {
        setContent {
            val resources = LocalResources.current
            val settings by app.settingsRepository.settings.collectAsStateWithLifecycle()
            val connectionState by app.wifiManager.connectionState.collectAsStateWithLifecycle()
            val darkTheme = when (settings.themeMode) {
                AppThemeMode.SYSTEM -> isSystemInDarkTheme()
                AppThemeMode.LIGHT -> false
                AppThemeMode.DARK -> true
            }

            androidx.compose.runtime.DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.TRANSPARENT,
                        android.graphics.Color.TRANSPARENT
                    ) { darkTheme },
                    navigationBarStyle = SystemBarStyle.auto(
                        android.graphics.Color.argb(0xe6, 0xFF, 0xFF, 0xFF),
                        android.graphics.Color.argb(0x80, 0x1b, 0x1b, 0x1b)
                    ) { darkTheme }
                )
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                    window.isNavigationBarContrastEnforced = false
                }
                onDispose {}
            }

            val shareViewModel: ShareViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
            val handled = shareViewModel.handled
            val stagedFiles = shareViewModel.stagedFiles
            val stageDir = shareViewModel.stageDir
            val isStagingFiles = shareViewModel.isStagingFiles

            LaunchedEffect(urisToStage) {
                shareViewModel.beginStagingIfNeeded(
                    urisToStage = urisToStage,
                    hasSharedText = !sharedText.isNullOrBlank()
                ) {
                    stageSharedUris(urisToStage, mimeType)
                }
            }

            LaunchedEffect(shareViewModel.stagingFailedNoText) {
                if (shareViewModel.stagingFailedNoText) {
                    val errorRes = if (shareViewModel.stagingExceededLimit) {
                        R.string.proc_error_file_too_large
                    } else {
                        R.string.proc_error_file_read
                    }
                    Toast.makeText(this@ShareHandlerActivity, resources.getString(errorRes), Toast.LENGTH_SHORT).show()
                    if (!isFinishing && !isDestroyed) finish()
                }
            }

            val rawUrl = remember(stagedFiles, sharedText, mimeType, isStagingFiles) {
                if (isStagingFiles) null else extractShareUrl(sharedText, stagedFiles, mimeType)
            }
            val normalizedUrl = remember(rawUrl, settings.stripTrackingParams) {
                rawUrl?.let { raw ->
                    DocumentProcessor.normalizeExternalHttpsUrl(raw, stripTracking = settings.stripTrackingParams)
                }?.takeIf { EInkImageOptimizer.isSafeHttpsExternalUrl(it) }
            }
            val domainHost = remember(normalizedUrl) {
                normalizedUrl?.let { DomainHostUtils.normalizeHost(it) }
            }
            val payload = remember(stagedFiles, subject, sharedText, normalizedUrl, domainHost, isStagingFiles, resources) {
                buildSharePayload(
                    resources = resources,
                    stagedFiles = stagedFiles,
                    subject = subject,
                    sharedText = sharedText,
                    normalizedUrl = normalizedUrl,
                    domainHost = domainHost,
                    isStagingFiles = isStagingFiles
                )
            }

            LaunchedEffect(stagedFiles, payload.suggestedDocType, payload.isPdfShare) {
                val first = stagedFiles.firstOrNull()
                shareViewModel.pdfPageCount = if (payload.isPdfShare && first != null) {
                    withContext(Dispatchers.IO) {
                        app.pdfExtractor.getPageCount(first.file)
                    }
                } else {
                    0
                }
                shareViewModel.sleepPreviewBitmap = if (payload.suggestedDocType == DocumentType.SLEEP && first != null) {
                    withContext(Dispatchers.IO) {
                        runCatching {
                            val bmpBytes = app.imageOptimizer.optimizeSleepImage(first.file)
                            if (bmpBytes != null) {
                                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                                BitmapFactory.decodeByteArray(bmpBytes, 0, bmpBytes.size, opts)?.asImageBitmap()
                            } else {
                                null
                            }
                        }.getOrNull()
                    }
                } else {
                    null
                }
            }

            var resolvedMode by remember { mutableStateOf(settings.defaultRenderMode) }
            var hasDomainRule by remember { mutableStateOf(false) }
            var isDomainRuleLoaded by remember { mutableStateOf(false) }

            LaunchedEffect(isStagingFiles, domainHost, settings.defaultRenderMode) {
                if (isStagingFiles) {
                    isDomainRuleLoaded = false
                    return@LaunchedEffect
                }
                if (domainHost != null) {
                    isDomainRuleLoaded = false
                    val savedMode = withContext(Dispatchers.IO) {
                        app.database.domainPreferenceDao().getRenderModeForHost(domainHost)
                    }
                    if (savedMode != null) {
                        resolvedMode = savedMode
                        hasDomainRule = true
                    } else {
                        resolvedMode = settings.defaultRenderMode
                        hasDomainRule = false
                    }
                    isDomainRuleLoaded = true
                } else {
                    resolvedMode = settings.defaultRenderMode
                    hasDomainRule = false
                    isDomainRuleLoaded = true
                }
            }

            LaunchedEffect(Unit) {
                app.wifiManager.verifyConnectionOnResume()
            }

            CrossSendTheme(darkTheme = darkTheme) {
                ShareBottomSheet(
                    payload = payload,
                    settings = settings,
                    connectionState = connectionState,
                    initialRenderMode = resolvedMode,
                    hasExistingDomainRule = hasDomainRule,
                    isDomainRuleLoaded = isDomainRuleLoaded,
                    isStagingFiles = isStagingFiles,
                    pdfPageCount = shareViewModel.pdfPageCount,
                    sleepPreviewBitmap = shareViewModel.sleepPreviewBitmap,
                    onOpenInAppBrowser = if (normalizedUrl != null) {
                        {
                            if (handled.compareAndSet(false, true)) {
                                val dirToDelete = stageDir
                                app.applicationScope.launch(Dispatchers.IO) {
                                    dirToDelete?.deleteRecursively()
                                }
                                val browserIntent = Intent(this@ShareHandlerActivity, MainActivity::class.java).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    putExtra(MainActivity.EXTRA_INTERNAL_TOKEN, CrossSendApp.INTERNAL_NOTIFICATION_TOKEN)
                                    putExtra(MainActivity.EXTRA_WEBVIEW_URL, normalizedUrl)
                                    putExtra(MainActivity.EXTRA_WEBVIEW_TITLE, subject ?: payload.displayTitle)
                                }
                                startActivity(browserIntent)
                                finish()
                            }
                        }
                    } else null,
                    onConfirm = { selectedMode, targetFolder, rememberForDomain ->
                        if (handled.compareAndSet(false, true)) {
                            if (rememberForDomain && domainHost != null && selectedMode != null) {
                                app.applicationScope.launch(Dispatchers.IO) {
                                    app.database.domainPreferenceDao().upsert(
                                        DomainPreferenceEntity(host = domainHost, renderMode = selectedMode)
                                    )
                                }
                            } else if (!rememberForDomain && hasDomainRule && domainHost != null) {
                                app.applicationScope.launch(Dispatchers.IO) {
                                    app.database.domainPreferenceDao().deleteByHost(domainHost)
                                }
                            }

                            ShareProcessingWorker.dispatch(
                                app = app,
                                stagedFiles = stagedFiles,
                                subject = subject,
                                sharedText = sharedText,
                                mimeType = mimeType,
                                renderModeOverride = selectedMode,
                                remoteFolderOverride = targetFolder
                            )

                            val isConnected = connectionState is WifiConnectionState.ConnectedToCrossPointAp ||
                                connectionState is WifiConnectionState.ConnectedOnLocalNetwork
                            val feedbackRes = if (isConnected) {
                                R.string.share_receiving_content
                            } else {
                                R.string.share_queued_for_later
                            }
                            Toast.makeText(this@ShareHandlerActivity, resources.getString(feedbackRes), Toast.LENGTH_SHORT).show()
                            finish()
                        }
                    },
                    onDismiss = {
                        if (handled.compareAndSet(false, true)) {
                            val dirToDelete = stageDir
                            app.applicationScope.launch(Dispatchers.IO) {
                                dirToDelete?.deleteRecursively()
                            }
                            finish()
                        }
                    }
                )
            }
        }
    }

    private fun extractShareUrl(
        sharedText: String?,
        stagedFiles: List<StagedShareFile>,
        mimeType: String
    ): String? {
        val trimmed = sharedText?.trim() ?: return null
        val urlMatch = URL_EXTRACT_REGEX.find(trimmed) ?: return null
        if (stagedFiles.isEmpty()) {
            val isExplicitDoc = mimeType.contains("pdf", ignoreCase = true) ||
                mimeType.contains("epub", ignoreCase = true) ||
                mimeType.contains("adobe.adept", ignoreCase = true)
            if (!isExplicitDoc) return urlMatch.value
        }
        val firstName = stagedFiles.firstOrNull()?.displayName?.lowercase().orEmpty()
        val firstMime = stagedFiles.firstOrNull()?.mimeType.orEmpty().lowercase()
        val isImage = firstName.endsWith(".png") || firstName.endsWith(".jpg") ||
            firstName.endsWith(".jpeg") || firstName.endsWith(".webp") ||
            firstMime.startsWith("image/")
        return if (isImage) urlMatch.value else null
    }

    private fun buildSharePayload(
        resources: Resources,
        stagedFiles: List<StagedShareFile>,
        subject: String?,
        sharedText: String?,
        normalizedUrl: String?,
        domainHost: String?,
        isStagingFiles: Boolean = false
    ): ShareSheetPayload {
        if (normalizedUrl != null) {
            val title = subject?.takeIf { it.isNotBlank() }
                ?: domainHost
                ?: resources.getString(R.string.share_default_url_title)
            return ShareSheetPayload(
                displayTitle = title,
                subtitle = domainHost ?: normalizedUrl,
                shareUrl = normalizedUrl,
                domainHost = domainHost,
                suggestedDocType = DocumentType.ARTICLE
            )
        }
        if (stagedFiles.isNotEmpty()) {
            val first = stagedFiles.first()
            val lower = first.displayName.lowercase()
            val mime = first.mimeType.orEmpty().lowercase()
            val isSleepImage = (lower.endsWith(".png") || lower.endsWith(".jpg") ||
                lower.endsWith(".jpeg") || lower.endsWith(".bmp") ||
                lower.endsWith(".webp") || mime.startsWith("image/")) && stagedFiles.size == 1
            val isPdfShare = stagedFiles.size == 1 &&
                (first.displayName.endsWith(".pdf", ignoreCase = true) ||
                    mime.contains("pdf", ignoreCase = true))
            val isBook = lower.endsWith(".epub") || lower.endsWith(".acsm") ||
                lower.endsWith(".pdf") || mime.contains("epub") || mime.contains("pdf")
            val docType = when {
                isSleepImage -> DocumentType.SLEEP
                isBook -> DocumentType.BOOK
                else -> DocumentType.TEXT
            }
            val title = if (stagedFiles.size == 1) {
                first.displayName
            } else {
                resources.getQuantityString(R.plurals.share_files_count, stagedFiles.size, stagedFiles.size)
            }
            val subtitle = if (stagedFiles.size == 1) {
                first.mimeType?.takeIf { it.isNotBlank() }
            } else {
                first.displayName
            }
            return ShareSheetPayload(
                displayTitle = title,
                subtitle = subtitle,
                shareUrl = null,
                domainHost = null,
                suggestedDocType = docType,
                fileCount = stagedFiles.size,
                isPdfShare = isPdfShare
            )
        }
        val cleanSubject = subject?.takeIf { it.isNotBlank() }
        val snippet = sharedText?.trim()?.replace(Regex("\\s+"), " ")?.take(90)
        val defaultTitle = if (isStagingFiles) {
            resources.getString(R.string.share_staging_files)
        } else {
            resources.getString(R.string.share_default_note_title)
        }
        return ShareSheetPayload(
            displayTitle = cleanSubject ?: defaultTitle,
            subtitle = snippet,
            shareUrl = null,
            domainHost = null,
            suggestedDocType = DocumentType.TEXT
        )
    }

    companion object {
        private const val MAX_MULTI_SHARE_URIS = 20
        private const val MAX_MULTI_SHARE_TOTAL_BYTES = 300L * 1024L * 1024L
        private val URL_EXTRACT_REGEX = "(https?://[\\w\\d:#@%/;$()~_?\\+-=\\\\\\.&]+)".toRegex()

        internal fun shouldIgnoreClipUriFallback(mimeType: String, sharedText: String?): Boolean {
            if (!mimeType.equals("text/plain", ignoreCase = true)) return false
            val trimmed = sharedText?.trim() ?: return false
            return URL_EXTRACT_REGEX.containsMatchIn(trimmed)
        }

        internal fun extractSharedText(
            extraText: CharSequence?,
            extraHtmlText: CharSequence?,
            clipText: CharSequence?
        ): String? {
            return (extraText?.takeIf { it.isNotBlank() }
                ?: extraHtmlText?.takeIf { it.isNotBlank() }
                ?: clipText?.takeIf { it.isNotBlank() })?.toString()
        }
    }

    private fun resolveDisplayName(uri: Uri): String? {
        var result: String? = null
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIndex != -1) {
                            result = cursor.getString(nameIndex)
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return result?.takeIf { it.isNotBlank() } ?: uri.path?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeTempFileName(rawName: String): String {
        val base = rawName.substringAfterLast('/').substringAfterLast('\\')
        val sanitized = base.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
        return sanitized.ifBlank { "file" }.take(80)
    }
}
