package com.crosssend.app.ui.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.util.LruCache
import android.widget.Toast
import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.WebArticleLoginRequest
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.converter.XtcBuilder
import com.crosssend.app.converter.XtchInfo
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.local.DomainHostUtils
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.util.DateUtils
import com.crosssend.app.util.DocumentPreviewReader
import com.crosssend.app.util.EpubCoverLoader
import com.crosssend.app.util.EpubEInkPreviewRenderer
import com.crosssend.app.util.formatFileSize
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Date

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalSharedTransitionApi::class
)
@Composable
fun DocumentDetailScreen(
    document: DocumentEntity,
    onNavigateBack: () -> Unit,
    onDelete: (DocumentEntity) -> Unit,
    modifier: Modifier = Modifier,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    onResendFromArchive: ((DocumentEntity) -> Unit)? = null,
    onRetry: ((DocumentEntity) -> Unit)? = null
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalLocale.current.platformLocale
    val app = CrossSendApp.instance
    val observedDocument by remember(document.id) {
        app.database.documentDao().observeById(document.id)
    }.collectAsStateWithLifecycle(initialValue = document)
    val liveDocument = observedDocument ?: document
    val rerenderingDocId by app.rerenderingDocId.collectAsStateWithLifecycle()
    var coverBitmap by remember(liveDocument.id) { mutableStateOf<Bitmap?>(null) }
    var previewText by remember(liveDocument.id) { mutableStateOf<String?>(null) }
    var isLoadingText by remember(liveDocument.id) { mutableStateOf(true) }
    var isSwitchingMode by remember(liveDocument.id) { mutableStateOf(false) }
    val isDocProcessing = liveDocument.syncStatus == SyncStatus.PROCESSING
    val isBusyRendering = isSwitchingMode || isDocProcessing || rerenderingDocId == liveDocument.id
    var xtchInfo by remember(liveDocument.id) { mutableStateOf<XtchInfo?>(null) }
    var epubPreviewDoc by remember(liveDocument.id) { mutableStateOf<EpubEInkPreviewRenderer.EpubPreviewDocument?>(null) }
    var isLoadingEpubPreview by remember(liveDocument.id) { mutableStateOf(false) }
    var xtchFileModified by remember(liveDocument.id) { mutableLongStateOf(0L) }
    var localFileExists by remember(liveDocument.localPath, liveDocument.syncStatus) { mutableStateOf(false) }
    var fullscreenInitialPage by androidx.compose.runtime.saveable.rememberSaveable(liveDocument.id) { mutableStateOf<Int?>(null) }

    val activeXtch = xtchInfo
    val activeEpub = epubPreviewDoc
    val hasXtchPreview = activeXtch != null && activeXtch.pageCount > 0 && localFileExists
    val hasEpubPreview = !hasXtchPreview && activeEpub != null && activeEpub.pageCount > 0
    val previewCacheKey = when {
        hasXtchPreview -> "${liveDocument.localPath}_$xtchFileModified"
        hasEpubPreview -> "${liveDocument.localPath}_${xtchFileModified}_${activeEpub.settings.hashCode()}"
        else -> liveDocument.id
    }
    val sharedBitmapCache = remember(previewCacheKey) { LruCache<Int, Bitmap>(6) }
    DisposableEffect(previewCacheKey) {
        onDispose { sharedBitmapCache.evictAll() }
    }

    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler { progress: Flow<BackEventCompat> ->
        try {
            progress.collect { event ->
                backProgress = event.progress
            }
            onNavigateBack()
        } catch (_: CancellationException) {
            backProgress = 0f
        } finally {
            backProgress = 0f
        }
    }

    LaunchedEffect(
        liveDocument.id,
        liveDocument.localPath,
        liveDocument.fileSizeBytes,
        liveDocument.renderMode,
        liveDocument.syncStatus
    ) {
        isLoadingText = true
        coverBitmap = EpubCoverLoader.loadCover(context, liveDocument)
        val file = File(liveDocument.localPath)
        val fileExists = withContext(Dispatchers.IO) { file.exists() }
        localFileExists = fileExists
        xtchFileModified = withContext(Dispatchers.IO) {
            if (fileExists) file.lastModified() else 0L
        }
        val isXtch = fileExists && (
            liveDocument.renderMode == RenderMode.ORIGINAL_LAYOUT ||
                file.name.endsWith(".xtch", ignoreCase = true) ||
                file.name.endsWith(".xtc", ignoreCase = true)
            )
        val isEpub = fileExists && !isXtch && file.name.endsWith(".epub", ignoreCase = true)

        xtchInfo = if (isXtch) {
            withContext(Dispatchers.IO) { XtcBuilder.readXtchInfo(file) }
        } else {
            null
        }
        if (isEpub) {
            isLoadingEpubPreview = true
            epubPreviewDoc = EpubEInkPreviewRenderer.buildPreviewPlan(context, file, liveDocument.title)
            isLoadingEpubPreview = false
        } else {
            epubPreviewDoc = null
            isLoadingEpubPreview = false
        }
        val readText = if (xtchInfo != null || epubPreviewDoc != null) {
            null
        } else {
            DocumentPreviewReader.readPreviewText(liveDocument)
        }
        previewText = if (!readText.isNullOrBlank()) {
            readText
        } else {
            liveDocument.excerpt ?: if (liveDocument.syncStatus == SyncStatus.ARCHIVED || !fileExists) {
                resources.getString(R.string.preview_no_text_archive)
            } else {
                null
            }
        }
        isLoadingText = false
    }

    val spatialSpec = MaterialTheme.motionScheme.slowSpatialSpec<Rect>()
    val sharedBoundsModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            Modifier.sharedBounds(
                sharedContentState = rememberSharedContentState(key = "doc-card-${liveDocument.id}"),
                animatedVisibilityScope = animatedVisibilityScope,
                boundsTransform = { _, _ -> spatialSpec },
                clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(20.dp))
            )
        }
    } else {
        Modifier
    }

    val coverSharedModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
        with(sharedTransitionScope) {
            Modifier.sharedElement(
                sharedContentState = rememberSharedContentState(key = "doc-cover-${liveDocument.id}"),
                animatedVisibilityScope = animatedVisibilityScope,
                clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(12.dp))
            )
        }
    } else {
        Modifier
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .then(sharedBoundsModifier)
            .graphicsLayer {
                val scale = 1f - backProgress * 0.04f
                scaleX = scale
                scaleY = scale
            },
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                windowInsets = TopAppBarDefaults.windowInsets.union(
                    androidx.compose.foundation.layout.WindowInsets.displayCutout.only(
                        androidx.compose.foundation.layout.WindowInsetsSides.Horizontal
                    )
                ),
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.preview_cd_back)
                        )
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val icon = when {
                            liveDocument.syncStatus == SyncStatus.ARCHIVED -> Icons.Outlined.Inventory2
                            liveDocument.type == DocumentType.ARTICLE -> Icons.AutoMirrored.Filled.Article
                            liveDocument.type == DocumentType.BOOK -> Icons.AutoMirrored.Filled.MenuBook
                            liveDocument.type == DocumentType.TEXT -> Icons.AutoMirrored.Filled.Notes
                            else -> Icons.Default.Bedtime
                        }
                        Icon(
                            imageVector = icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                        Text(
                            text = if (liveDocument.syncStatus == SyncStatus.ARCHIVED) {
                                stringResource(R.string.preview_title_archive)
                            } else {
                                stringResource(
                                    R.string.preview_title_format,
                                    stringResource(liveDocument.type.labelResId())
                                )
                            },
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                },
                actions = {
                    if (liveDocument.syncStatus == SyncStatus.ARCHIVED &&
                        !liveDocument.sourceUrl.isNullOrBlank() &&
                        onResendFromArchive != null
                    ) {
                        IconButton(
                            onClick = {
                                onNavigateBack()
                                onResendFromArchive(liveDocument)
                            },
                            shapes = IconButtonDefaults.shapes()
                        ) {
                            Icon(
                                imageVector = Icons.Default.CloudUpload,
                                contentDescription = stringResource(R.string.preview_action_resend),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = {
                            if (!liveDocument.sourceUrl.isNullOrBlank() &&
                                (liveDocument.sourceUrl.startsWith("http://") || liveDocument.sourceUrl.startsWith("https://"))
                            ) {
                                try {
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, liveDocument.title)
                                        putExtra(Intent.EXTRA_TEXT, "${liveDocument.title}\n${liveDocument.sourceUrl}")
                                    }
                                    context.startActivity(
                                        Intent.createChooser(sendIntent, resources.getString(R.string.preview_share_article))
                                    )
                                } catch (_: Exception) {}
                            } else if (localFileExists) {
                                try {
                                    val libraryDir = File(context.filesDir, "library").canonicalPath + File.separator
                                    val targetFile = File(liveDocument.localPath)
                                    if (!targetFile.canonicalPath.startsWith(libraryDir)) {
                                        return@IconButton
                                    }
                                    val uri = androidx.core.content.FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        targetFile
                                    )
                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = if (liveDocument.fileName.endsWith(".xtch", true) ||
                                            liveDocument.fileName.endsWith(".xtc", true)
                                        ) {
                                            "application/octet-stream"
                                        } else {
                                            "application/epub+zip"
                                        }
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        clipData = android.content.ClipData.newRawUri("", uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(
                                        Intent.createChooser(sendIntent, resources.getString(R.string.preview_share_document))
                                    )
                                } catch (_: Exception) {}
                            }
                        },
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Share,
                            contentDescription = stringResource(R.string.preview_action_share),
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    IconButton(
                        onClick = { onDelete(liveDocument) },
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = stringResource(R.string.card_action_delete),
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        val scrollState = rememberScrollState()
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(horizontal = 20.dp, vertical = 12.dp)
        ) {
            // Header: Cover + Title / Author / Metadata
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val coverImageBitmap = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = coverImageBitmap,
                        contentDescription = liveDocument.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(width = 76.dp, height = 108.dp)
                            .then(coverSharedModifier)
                            .clip(RoundedCornerShape(12.dp))
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = liveDocument.title,
                        style = MaterialTheme.typography.headlineSmallEmphasized,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    val formattedAuthor = remember(liveDocument.author, liveDocument.sourceUrl) {
                        DomainHostUtils.formatAuthorWithHost(liveDocument.author, liveDocument.sourceUrl)
                    }
                    if (!formattedAuthor.isNullOrBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.preview_by_author, formattedAuthor),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    val dateFormatted = remember(liveDocument.fileName, liveDocument.createdAt, locale) {
                        val displayDate = DateUtils.parseFilenameTimestamp(liveDocument.fileName)
                            ?: Date(liveDocument.createdAt)
                        java.text.DateFormat.getDateTimeInstance(
                            java.text.DateFormat.MEDIUM,
                            java.text.DateFormat.SHORT,
                            locale
                        ).format(displayDate)
                    }
                    val sizeText = when {
                        liveDocument.syncStatus == SyncStatus.ARCHIVED -> stringResource(R.string.card_status_archived)
                        liveDocument.syncStatus == SyncStatus.PROCESSING -> stringResource(R.string.card_status_processing)
                        liveDocument.fileSizeBytes <= 0L -> stringResource(R.string.card_status_failed)
                        else -> formatFileSize(liveDocument.fileSizeBytes, locale)
                    }
                    Text(
                        text = "$dateFormatted • $sizeText",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    DocumentStatusBadge(
                        syncStatus = liveDocument.syncStatus,
                        compact = false,
                        onRetry = if (liveDocument.syncStatus == SyncStatus.FAILED && onRetry != null) {
                            { onRetry(liveDocument) }
                        } else {
                            null
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            val appSettings by app.settingsRepository.settings.collectAsStateWithLifecycle()
            val stripTracking = appSettings.stripTrackingParams
            val safeSourceUrl = remember(liveDocument.sourceUrl, stripTracking) {
                liveDocument.sourceUrl?.trim()?.let { raw ->
                    if (raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
                        DocumentProcessor.normalizeExternalHttpsUrl(raw, stripTracking = stripTracking)
                    } else {
                        raw
                    }
                }?.takeIf { EInkImageOptimizer.isSafeHttpsExternalUrl(it) }
            }

            if (liveDocument.syncStatus == SyncStatus.PROCESSING) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            LoadingIndicator(
                                modifier = Modifier.size(18.dp),
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Text(
                                text = stringResource(R.string.preview_processing_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                        }
                        Text(
                            text = stringResource(R.string.preview_processing_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            if (liveDocument.syncStatus == SyncStatus.FAILED) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Error,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.preview_sync_error_title),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                            val errorDetail = liveDocument.syncError?.takeIf { it.isNotBlank() }
                            if (errorDetail != null) {
                                Text(
                                    text = errorDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (onRetry != null) {
                            FilledTonalButton(
                                onClick = { onRetry(liveDocument) },
                                shapes = ButtonDefaults.shapes(),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = stringResource(R.string.main_action_retry),
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            // Render Mode Selector (Reading View EPUB vs Original Layout XTCH)
            if (liveDocument.type == DocumentType.ARTICLE &&
                liveDocument.syncStatus != SyncStatus.ARCHIVED &&
                safeSourceUrl != null
            ) {
                val crosspointPrefs = remember { context.getSharedPreferences("crosspoint_prefs", Context.MODE_PRIVATE) }
                val profile = remember {
                    EInkImageOptimizer.Companion.CrossPointHardwareProfile.fromModelString(
                        crosspointPrefs.getString("device_model", "X4")
                    )
                }
                Text(
                    text = stringResource(R.string.preview_render_mode_label),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(6.dp))
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    SegmentedButton(
                        enabled = !isBusyRendering,
                        selected = liveDocument.renderMode == RenderMode.READER,
                        onClick = {
                            if (liveDocument.renderMode != RenderMode.READER) {
                                isSwitchingMode = true
                                app.applicationScope.launch {
                                    try {
                                        val ok = app.documentProcessor.switchDocumentRenderMode(liveDocument.id, RenderMode.READER)
                                        if (!ok) {
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(context, resources.getString(R.string.preview_mode_switch_failed), Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) {
                                            isSwitchingMode = false
                                        }
                                    }
                                }
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                    ) {
                        Text(
                            text = stringResource(R.string.preview_mode_reader),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    SegmentedButton(
                        enabled = !isBusyRendering,
                        selected = liveDocument.renderMode == RenderMode.ORIGINAL_LAYOUT,
                        onClick = {
                            if (liveDocument.renderMode != RenderMode.ORIGINAL_LAYOUT) {
                                isSwitchingMode = true
                                app.applicationScope.launch {
                                    try {
                                        val ok = app.documentProcessor.switchDocumentRenderMode(liveDocument.id, RenderMode.ORIGINAL_LAYOUT)
                                        if (!ok) {
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(context, resources.getString(R.string.preview_mode_switch_failed), Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) {
                                            isSwitchingMode = false
                                        }
                                    }
                                }
                            }
                        },
                        shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                    ) {
                        Text(
                            text = stringResource(R.string.preview_mode_original),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (isBusyRendering) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularWavyProgressIndicator(modifier = Modifier.size(16.dp))
                        Text(
                            text = stringResource(R.string.preview_mode_switching),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                } else {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(
                            R.string.preview_mode_target_device,
                            profile.displayName.substringBefore(" /")
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        enabled = true,
                        onClick = {
                            app.pendingWebViewRequest.value = WebArticleLoginRequest(
                                url = safeSourceUrl,
                                title = liveDocument.title,
                                rerenderOriginalLayoutDocId = if (liveDocument.renderMode == RenderMode.ORIGINAL_LAYOUT) liveDocument.id else null,
                                existingDocId = liveDocument.id
                            )
                        },
                        shapes = ButtonDefaults.shapes(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Public,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.preview_open_in_app_browser),
                            style = MaterialTheme.typography.labelMedium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (liveDocument.renderMode == RenderMode.ORIGINAL_LAYOUT) {
                        OutlinedIconButton(
                            enabled = !isBusyRendering,
                            onClick = {
                                isSwitchingMode = true
                                app.applicationScope.launch {
                                    try {
                                        val ok = app.documentProcessor.processWebUrlOriginalLayout(
                                            url = safeSourceUrl,
                                            fallbackTitle = liveDocument.title,
                                            author = liveDocument.author,
                                            existingDoc = liveDocument
                                        )
                                        if (!ok) {
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(context, resources.getString(R.string.preview_mode_switch_failed), Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    } finally {
                                        withContext(Dispatchers.Main) {
                                            isSwitchingMode = false
                                        }
                                    }
                                }
                            },
                            shapes = IconButtonDefaults.shapes()
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = stringResource(R.string.preview_rerender_xtch),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(10.dp))

            // Interactive E-Ink page preview for ORIGINAL_LAYOUT (.xtch/.xtc) and READER (.epub)
            if (hasXtchPreview) {
                val xtch = activeXtch
                EInkPagePreviewSection(
                    pageCount = xtch.pageCount,
                    aspectRatio = xtch.aspectRatio(),
                    cacheKey = previewCacheKey,
                    bitmapCache = sharedBitmapCache,
                    decodePage = { pageIndex ->
                        withContext(Dispatchers.IO) {
                            XtcBuilder.decodePageBitmap(File(liveDocument.localPath), pageIndex)
                        }
                    },
                    onOpenFullscreen = { pageIndex ->
                        fullscreenInitialPage = pageIndex
                    }
                )
            } else if (hasEpubPreview) {
                val epub = activeEpub
                val epubAspectRatio = remember(epub.width, epub.height) {
                    if (epub.width > 0 && epub.height > 0) {
                        epub.width.toFloat() / epub.height.toFloat()
                    } else {
                        480f / 800f
                    }
                }
                EInkPagePreviewSection(
                    pageCount = epub.pageCount,
                    aspectRatio = epubAspectRatio,
                    cacheKey = previewCacheKey,
                    bitmapCache = sharedBitmapCache,
                    decodePage = { pageIndex ->
                        EpubEInkPreviewRenderer.renderPageBitmap(epub, pageIndex)
                    },
                    onOpenFullscreen = { pageIndex ->
                        fullscreenInitialPage = pageIndex
                    },
                    subtitle = stringResource(
                        if (epub.isSyncedSettings) {
                            R.string.preview_epub_settings_synced
                        } else {
                            R.string.preview_epub_settings_default
                        }
                    )
                )
            } else if (isLoadingEpubPreview) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    LoadingIndicator(modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(stringResource(R.string.preview_loading_content), style = MaterialTheme.typography.bodySmall)
                }
            } else {
                Text(
                    text = stringResource(R.string.preview_label_excerpt),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { heading() }
                )

                Spacer(modifier = Modifier.height(6.dp))

                Card(
                    shape = RoundedCornerShape(10.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.5f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 90.dp, max = 280.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    ) {
                        if (isLoadingText) {
                            Row(
                                modifier = Modifier.align(Alignment.Center),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                LoadingIndicator(modifier = Modifier.size(28.dp))
                                Text(
                                    stringResource(R.string.preview_loading_content),
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                        } else {
                            Text(
                                text = previewText ?: stringResource(R.string.preview_no_text_available),
                                style = MaterialTheme.typography.bodyMedium,
                                lineHeight = 22.sp,
                                color = MaterialTheme.colorScheme.onSurface,
                                fontFamily = FontFamily.Serif
                            )
                        }
                    }
                }
            }
        }
    }

    val fsPage = fullscreenInitialPage
    if (fsPage != null && hasXtchPreview) {
        val xtch = activeXtch
        EInkFullscreenViewerDialog(
            pageCount = xtch.pageCount,
            aspectRatio = xtch.aspectRatio(),
            cacheKey = previewCacheKey,
            bitmapCache = sharedBitmapCache,
            initialPage = fsPage,
            decodePage = { pageIndex ->
                withContext(Dispatchers.IO) {
                    XtcBuilder.decodePageBitmap(File(liveDocument.localPath), pageIndex)
                }
            },
            onDismiss = { fullscreenInitialPage = null }
        )
    } else if (fsPage != null && hasEpubPreview) {
        val epub = activeEpub
        val epubAspectRatio = if (epub.width > 0 && epub.height > 0) {
            epub.width.toFloat() / epub.height.toFloat()
        } else {
            480f / 800f
        }
        EInkFullscreenViewerDialog(
            pageCount = epub.pageCount,
            aspectRatio = epubAspectRatio,
            cacheKey = previewCacheKey,
            bitmapCache = sharedBitmapCache,
            initialPage = fsPage,
            decodePage = { pageIndex ->
                EpubEInkPreviewRenderer.renderPageBitmap(epub, pageIndex)
            },
            onDismiss = { fullscreenInitialPage = null }
        )
    }
}

@Composable
private fun EInkPagePreviewSection(
    pageCount: Int,
    aspectRatio: Float,
    cacheKey: Any,
    bitmapCache: LruCache<Int, Bitmap>,
    decodePage: suspend (Int) -> Bitmap?,
    onOpenFullscreen: (Int) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null
) {
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = 0,
        pageCount = { pageCount }
    )
    LaunchedEffect(pageCount, cacheKey) {
        if (pageCount > 0 && pagerState.currentPage >= pageCount) {
            pagerState.scrollToPage(0)
        }
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(
                        R.string.preview_xtch_pages_title,
                        pagerState.currentPage + 1,
                        pageCount
                    ),
                    style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
                )
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    enabled = pagerState.currentPage > 0,
                    shapes = IconButtonDefaults.shapes(),
                    onClick = {
                        val target = (pagerState.currentPage - 1).coerceAtLeast(0)
                        scope.launch { pagerState.animateScrollToPage(target) }
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.preview_xtch_prev_page),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    enabled = pagerState.currentPage < pageCount - 1,
                    shapes = IconButtonDefaults.shapes(),
                    onClick = {
                        val target = (pagerState.currentPage + 1).coerceAtMost(pageCount - 1)
                        scope.launch { pagerState.animateScrollToPage(target) }
                    }
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.preview_xtch_next_page),
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    shapes = IconButtonDefaults.shapes(),
                    onClick = { onOpenFullscreen(pagerState.currentPage) }
                ) {
                    Icon(
                        imageVector = Icons.Default.Fullscreen,
                        contentDescription = stringResource(R.string.preview_xtch_fullscreen),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.45f)
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
            ) { pageIndex ->
                Box(
                    modifier = Modifier.fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        shadowElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth(0.74f)
                            .widthIn(min = 180.dp, max = 264.dp)
                            .aspectRatio(aspectRatio.coerceIn(0.4f, 2.0f))
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClickLabel = stringResource(R.string.preview_xtch_fullscreen)) { onOpenFullscreen(pageIndex) }
                    ) {
                        EInkPreviewPageImage(
                            cacheKey = cacheKey,
                            pageIndex = pageIndex,
                            pageCount = pageCount,
                            decodePage = decodePage,
                            modifier = Modifier.fillMaxSize(),
                            bitmapCache = bitmapCache
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EInkFullscreenViewerDialog(
    pageCount: Int,
    aspectRatio: Float,
    cacheKey: Any,
    bitmapCache: LruCache<Int, Bitmap>,
    initialPage: Int,
    decodePage: suspend (Int) -> Bitmap?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = initialPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0)),
        pageCount = { pageCount }
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        val dialogView = LocalView.current
        DisposableEffect(dialogView) {
            val window = (dialogView.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
            val controller = window?.let { WindowInsetsControllerCompat(it, dialogView) }
            val prevLightStatus = controller?.isAppearanceLightStatusBars
            val prevLightNav = controller?.isAppearanceLightNavigationBars
            controller?.isAppearanceLightStatusBars = false
            controller?.isAppearanceLightNavigationBars = false
            onDispose {
                if (prevLightStatus != null) controller.isAppearanceLightStatusBars = prevLightStatus
                if (prevLightNav != null) controller.isAppearanceLightNavigationBars = prevLightNav
            }
        }
        var fullscreenBackProgress by remember { mutableFloatStateOf(0f) }
        PredictiveBackHandler { progress: Flow<BackEventCompat> ->
            try {
                progress.collect { event -> fullscreenBackProgress = event.progress }
                onDismiss()
            } catch (_: CancellationException) {
                fullscreenBackProgress = 0f
            } finally {
                fullscreenBackProgress = 0f
            }
        }
        Surface(
            modifier = modifier
                .fillMaxSize()
                .graphicsLayer {
                    val scale = 1f - (fullscreenBackProgress * 0.04f)
                    scaleX = scale
                    scaleY = scale
                },
            color = MaterialTheme.colorScheme.scrim.copy(alpha = 0.94f)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                    .padding(16.dp)
            ) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = 72.dp)
                ) { pageIndex ->
                    BoxWithConstraints(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        val safeAspect = aspectRatio.coerceIn(0.35f, 2.5f)
                        val fitWidth = minOf(maxWidth, maxHeight * safeAspect)
                        val fitHeight = fitWidth / safeAspect
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.size(width = fitWidth, height = fitHeight)
                        ) {
                            EInkPreviewPageImage(
                                cacheKey = cacheKey,
                                pageIndex = pageIndex,
                                pageCount = pageCount,
                                decodePage = decodePage,
                                modifier = Modifier.fillMaxSize(),
                                bitmapCache = bitmapCache
                            )
                        }
                    }
                }

                // Top-right close button
                FilledTonalIconButton(
                    onClick = onDismiss,
                    shapes = IconButtonDefaults.shapes(),
                    modifier = Modifier.align(Alignment.TopEnd)
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = stringResource(R.string.webview_close)
                    )
                }

                // Bottom M3 floating page switcher
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    modifier = Modifier.align(Alignment.BottomCenter)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        IconButton(
                            enabled = pagerState.currentPage > 0,
                            shapes = IconButtonDefaults.shapes(),
                            onClick = {
                                val target = (pagerState.currentPage - 1).coerceAtLeast(0)
                                scope.launch { pagerState.animateScrollToPage(target) }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                                contentDescription = stringResource(R.string.preview_xtch_prev_page)
                            )
                        }
                        val pageCounterCd = stringResource(R.string.preview_xtch_page_label, pagerState.currentPage + 1, pageCount)
                        Text(
                            text = "${pagerState.currentPage + 1} / $pageCount",
                            style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .padding(horizontal = 8.dp)
                                .semantics {
                                    contentDescription = pageCounterCd
                                    liveRegion = LiveRegionMode.Polite
                                }
                        )
                        IconButton(
                            enabled = pagerState.currentPage < pageCount - 1,
                            shapes = IconButtonDefaults.shapes(),
                            onClick = {
                                val target = (pagerState.currentPage + 1).coerceAtMost(pageCount - 1)
                                scope.launch { pagerState.animateScrollToPage(target) }
                            }
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                contentDescription = stringResource(R.string.preview_xtch_next_page)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EInkPreviewPageImage(
    cacheKey: Any,
    pageIndex: Int,
    pageCount: Int,
    decodePage: suspend (Int) -> Bitmap?,
    modifier: Modifier = Modifier,
    bitmapCache: LruCache<Int, Bitmap> = remember(cacheKey) { LruCache(6) }
) {
    val pageBitmap by produceState<Bitmap?>(
        initialValue = bitmapCache.get(pageIndex),
        key1 = cacheKey,
        key2 = pageIndex
    ) {
        val cached = bitmapCache.get(pageIndex)
        if (cached != null && !cached.isRecycled) {
            value = cached
        } else {
            val decoded = decodePage(pageIndex)
            if (decoded != null) {
                bitmapCache.put(pageIndex, decoded)
            }
            value = decoded
        }
    }

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        val bmp = pageBitmap
        if (bmp != null) {
            val pageImageBitmap = remember(bmp) { bmp.asImageBitmap() }
            Image(
                bitmap = pageImageBitmap,
                contentDescription = stringResource(R.string.preview_xtch_pages_title, pageIndex + 1, pageCount),
                contentScale = ContentScale.Fit,
                filterQuality = FilterQuality.Medium,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            LoadingIndicator(modifier = Modifier.size(36.dp))
        }
    }
}

private fun XtchInfo.aspectRatio(): Float {
    return if (width > 0 && height > 0) width.toFloat() / height.toFloat() else 480f / 800f
}
