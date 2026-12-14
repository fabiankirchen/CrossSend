package com.crosssend.app.ui.screens

import android.net.Uri
import androidx.activity.compose.PredictiveBackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.crosssend.app.CrossSendApp
import com.crosssend.app.R
import com.crosssend.app.converter.DocumentProcessor
import com.crosssend.app.converter.EInkImageOptimizer
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.model.RenderMode
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.ui.components.CrossSendBottomToolbar
import com.crosssend.app.ui.components.CrossSendFilterSortViewMenu
import com.crosssend.app.ui.components.CrossSendSearchInputField
import com.crosssend.app.ui.components.DocumentDetailScreen
import com.crosssend.app.ui.components.DocumentGridOrList
import com.crosssend.app.ui.components.DocumentSelectionTopAppBar
import com.crosssend.app.ui.theme.LocalStatusColors
import com.crosssend.app.ui.viewmodel.MainDocFilter
import com.crosssend.app.ui.viewmodel.MainViewModel
import com.crosssend.app.ui.viewmodel.resolve
import kotlinx.coroutines.CancellationException

private sealed interface MainViewportState {
    data object Grid : MainViewportState
    data object List : MainViewportState
    data class Detail(val document: DocumentEntity) : MainViewportState
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalSharedTransitionApi::class
)
@Composable
fun MainScreen(
    onNavigateToFeeds: () -> Unit,
    onNavigateToDevice: () -> Unit,
    onNavigateToSettings: () -> Unit,
    onNavigateToArchive: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: MainViewModel = viewModel()
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current

    val appSettings by CrossSendApp.instance.settingsRepository.settings.collectAsStateWithLifecycle()
    val documents by viewModel.documents.collectAsStateWithLifecycle()
    val unsentCount by viewModel.unsentCount.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val selectedFilter by viewModel.selectedFilter.collectAsStateWithLifecycle()
    val sortOrder by viewModel.sortOrder.collectAsStateWithLifecycle()
    val isGridView by viewModel.isGridView.collectAsStateWithLifecycle()
    val isSelectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val selectedIds by viewModel.selectedIds.collectAsStateWithLifecycle()
    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val isSyncing by viewModel.isSyncing.collectAsStateWithLifecycle()
    val syncStatusText by viewModel.syncStatusText.collectAsStateWithLifecycle()
    val pendingShareError by CrossSendApp.instance.pendingShareError.collectAsStateWithLifecycle()

    val searchTextFieldState = rememberTextFieldState(initialText = searchQuery)
    val searchBarState = rememberSearchBarState()
    val snackbarHostState = remember { SnackbarHostState() }

    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()

    LaunchedEffect(searchTextFieldState) {
        snapshotFlow { searchTextFieldState.text.toString() }
            .collect { query -> viewModel.onSearchQueryChange(query) }
    }

    LaunchedEffect(viewModel) {
        viewModel.uiEvents.collect { uiMessage ->
            snackbarHostState.showSnackbar(uiMessage.resolve(resources))
        }
    }

    LaunchedEffect(pendingShareError) {
        val err = pendingShareError ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(err)
        CrossSendApp.instance.consumeShareError(err)
    }

    LaunchedEffect(connectionState) {
        val err = connectionState as? WifiConnectionState.Error ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(err.message)
    }

    // Dialog & menu states
    var showFilterSortViewMenu by remember { mutableStateOf(false) }
    var documentToDeleteId by rememberSaveable { mutableStateOf<Long?>(null) }
    val documentToDelete = remember(documentToDeleteId, documents) {
        documentToDeleteId?.let { id -> documents.firstOrNull { it.id == id } }
    }
    var showAddUrlDialog by rememberSaveable { mutableStateOf(false) }
    var inputUrl by rememberSaveable { mutableStateOf("") }
    var showBatchDeleteDialog by rememberSaveable { mutableStateOf(false) }
    var previewDocumentId by rememberSaveable { mutableStateOf<Long?>(null) }
    val documentForPreview = remember(previewDocumentId, documents) {
        previewDocumentId?.let { id -> documents.firstOrNull { it.id == id } }
    }
    LaunchedEffect(previewDocumentId, documents) {
        if (previewDocumentId != null && documents.isNotEmpty() && documentForPreview == null) {
            previewDocumentId = null
        }
    }

    // Back press exits selection mode, search, or active filters (Predictive Back)
    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(
        enabled = documentForPreview == null &&
            (isSelectionMode || searchQuery.isNotEmpty() || selectedFilter != MainDocFilter.ALL)
    ) { progress ->
        try {
            progress.collect { event ->
                backProgress = event.progress
            }
            when {
                isSelectionMode -> viewModel.clearSelection()
                searchQuery.isNotEmpty() -> {
                    searchTextFieldState.clearText()
                    viewModel.onSearchQueryChange("")
                }
                selectedFilter != MainDocFilter.ALL -> viewModel.onFilterChange(MainDocFilter.ALL)
            }
        } catch (_: CancellationException) {
            backProgress = 0f
        } finally {
            backProgress = 0f
        }
    }

    // Note / Text state
    var showAddNoteDialog by rememberSaveable { mutableStateOf(false) }
    var noteTitle by rememberSaveable { mutableStateOf("") }
    var noteContent by rememberSaveable { mutableStateOf("") }

    // Native File Picker launcher
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            val mimeType = context.contentResolver.getType(uri)
            viewModel.importFile(uri, mimeType)
        }
    }

    val sleepScreenPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.setSleepScreen(uri)
        }
    }

    val navBarBottomPadding = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val bottomListClearance = navBarBottomPadding + 96.dp

    val viewportState = when (val doc = documentForPreview) {
        null -> if (isGridView) MainViewportState.Grid else MainViewportState.List
        else -> MainViewportState.Detail(doc)
    }
    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()

    SharedTransitionLayout(modifier = modifier.fillMaxSize()) {
        var topOverlayHeightPx by remember { mutableIntStateOf(0) }
        val topOverlayHeightDp = with(density) { topOverlayHeightPx.toDp() }

        Box(modifier = Modifier.fillMaxSize()) {
            AnimatedContent(
                targetState = viewportState,
                contentKey = { state ->
                    when (state) {
                        MainViewportState.Grid -> "grid"
                        MainViewportState.List -> "list"
                        is MainViewportState.Detail -> "detail-${state.document.id}"
                    }
                },
                transitionSpec = {
                    fadeIn(animationSpec = effectsSpec) togetherWith fadeOut(animationSpec = effectsSpec)
                },
                label = "mainViewport"
            ) { state ->
                when (state) {
                    is MainViewportState.Detail -> {
                        DocumentDetailScreen(
                            document = state.document,
                            onNavigateBack = { previewDocumentId = null },
                            onDelete = { toDelete ->
                                previewDocumentId = null
                                documentToDeleteId = toDelete.id
                            },
                            sharedTransitionScope = this@SharedTransitionLayout,
                            animatedVisibilityScope = this@AnimatedContent,
                            onResendFromArchive = { archivedDoc ->
                                viewModel.resendDocument(archivedDoc)
                            },
                            onRetry = { failedDoc ->
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                viewModel.retryDocument(failedDoc)
                            }
                        )
                    }

                    MainViewportState.Grid,
                    MainViewportState.List -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .imePadding()
                                .graphicsLayer {
                                    val scale = 1f - (backProgress * 0.03f)
                                    scaleX = scale
                                    scaleY = scale
                                }
                        ) {
                            if (documents.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(
                                            start = 32.dp,
                                            end = 32.dp,
                                            top = topOverlayHeightDp + 16.dp,
                                            bottom = bottomListClearance
                                        ),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            imageVector = when {
                                                searchQuery.isNotBlank() -> Icons.Default.Search
                                                selectedFilter == MainDocFilter.UNSENT -> Icons.Default.Sync
                                                selectedFilter == MainDocFilter.BOOKS -> Icons.AutoMirrored.Filled.MenuBook
                                                else -> Icons.AutoMirrored.Filled.Article
                                            },
                                            contentDescription = null,
                                            modifier = Modifier.size(64.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                                        )
                                        Spacer(modifier = Modifier.height(16.dp))
                                        Text(
                                            text = when {
                                                searchQuery.isNotBlank() -> stringResource(R.string.main_empty_search_title, searchQuery)
                                                selectedFilter == MainDocFilter.UNSENT -> stringResource(R.string.main_empty_unsynced_title)
                                                selectedFilter == MainDocFilter.ARTICLES -> stringResource(
                                                    R.string.main_empty_category_title,
                                                    stringResource(R.string.main_filter_articles)
                                                )
                                                selectedFilter == MainDocFilter.BOOKS -> stringResource(
                                                    R.string.main_empty_category_title,
                                                    stringResource(R.string.main_filter_books)
                                                )
                                                else -> stringResource(R.string.main_empty_library_title)
                                            },
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            textAlign = TextAlign.Center
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            text = when {
                                                searchQuery.isNotBlank() -> stringResource(R.string.main_empty_search_desc)
                                                selectedFilter == MainDocFilter.UNSENT -> stringResource(R.string.main_empty_unsynced_desc)
                                                selectedFilter == MainDocFilter.ARTICLES -> stringResource(R.string.main_empty_articles_desc)
                                                selectedFilter == MainDocFilter.BOOKS -> stringResource(R.string.main_empty_books_desc)
                                                else -> stringResource(R.string.main_empty_library_desc)
                                            },
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            textAlign = TextAlign.Center
                                        )
                                        if (searchQuery.isBlank() && selectedFilter != MainDocFilter.UNSENT) {
                                            Spacer(modifier = Modifier.height(16.dp))
                                            FlowRow(
                                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                                                verticalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                FilledTonalButton(
                                                    onClick = { showAddUrlDialog = true },
                                                    shapes = ButtonDefaults.shapes()
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.Language,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Text(stringResource(R.string.main_empty_action_url))
                                                }
                                                OutlinedButton(
                                                    onClick = {
                                                        filePickerLauncher.launch(
                                                            arrayOf(
                                                                "application/epub+zip",
                                                                "application/pdf",
                                                                "text/markdown",
                                                                "text/plain",
                                                                "application/vnd.adobe.adept+xml",
                                                                "application/x-adobe-adept+xml",
                                                                "application/xml",
                                                                "text/xml",
                                                                "*/*"
                                                            )
                                                        )
                                                    },
                                                    shapes = ButtonDefaults.shapes()
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.UploadFile,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Text(stringResource(R.string.main_empty_action_file))
                                                }
                                                OutlinedButton(
                                                    onClick = onNavigateToFeeds,
                                                    shapes = ButtonDefaults.shapes()
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.RssFeed,
                                                        contentDescription = null,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                    Spacer(modifier = Modifier.width(6.dp))
                                                    Text(stringResource(R.string.main_empty_action_feeds))
                                                }
                                            }
                                        }
                                    }
                                }
                            } else {
                                DocumentGridOrList(
                                    documents = documents,
                                    isGridView = isGridView,
                                    isSelectionMode = isSelectionMode,
                                    selectedDocumentIds = selectedIds,
                                    onDocumentClick = { doc ->
                                        if (isSelectionMode) {
                                            viewModel.toggleSelection(doc.id)
                                        } else {
                                            previewDocumentId = doc.id
                                        }
                                    },
                                    onDocumentLongClick = { doc ->
                                        if (!isSelectionMode) {
                                            viewModel.enterSelectionMode(doc.id)
                                        }
                                    },
                                    onDeleteDocument = { documentToDeleteId = it.id },
                                    sharedTransitionScope = this@SharedTransitionLayout,
                                    animatedVisibilityScope = this@AnimatedContent,
                                    gridState = gridState,
                                    listState = listState,
                                    showCardDeleteButton = appSettings.showCardDeleteButton,
                                    onResendDocument = { viewModel.resendDocument(it) },
                                    uploadProgressFlow = viewModel.uploadProgressByDocId,
                                    gridContentPadding = PaddingValues(
                                        start = 10.dp,
                                        end = 10.dp,
                                        top = topOverlayHeightDp + 8.dp,
                                        bottom = bottomListClearance
                                    ),
                                    listContentPadding = PaddingValues(
                                        top = topOverlayHeightDp + 4.dp,
                                        bottom = bottomListClearance
                                    ),
                                    onRetryDocument = { doc ->
                                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                        viewModel.retryDocument(doc)
                                    },
                                    onOpenInBrowser = { doc ->
                                        val rawUrl = doc.sourceUrl?.trim()?.takeIf { it.isNotBlank() } ?: return@DocumentGridOrList
                                        val normalized = DocumentProcessor.normalizeExternalHttpsUrl(
                                            rawUrl,
                                            stripTracking = appSettings.stripTrackingParams
                                        )
                                        if (EInkImageOptimizer.isSafeHttpsExternalUrl(normalized)) {
                                            com.crosssend.app.CrossSendApp.instance.pendingWebViewRequest.value = com.crosssend.app.WebArticleLoginRequest(
                                                url = normalized,
                                                title = doc.title,
                                                rerenderOriginalLayoutDocId = if (doc.renderMode == RenderMode.ORIGINAL_LAYOUT) doc.id else null,
                                                existingDocId = doc.id
                                            )
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Top overlay: Search/Selection TopAppBar + Sync banner + Optional active filter chip
            AnimatedVisibility(
                visible = documentForPreview == null,
                enter = fadeIn(animationSpec = effectsSpec),
                exit = fadeOut(animationSpec = effectsSpec),
                modifier = Modifier.align(Alignment.TopCenter)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { topOverlayHeightPx = it.height }
                ) {
                    if (isSelectionMode) {
                        val allIds = remember(documents) { documents.map { it.id }.toSet() }
                        val allSelected = allIds.isNotEmpty() && selectedIds.containsAll(allIds)

                        DocumentSelectionTopAppBar(
                            selectedCount = selectedIds.size,
                            allSelected = allSelected,
                            onCloseSelection = { viewModel.clearSelection() },
                            onToggleSelectAll = { viewModel.toggleSelectAll() },
                            onRequestBatchDelete = { showBatchDeleteDialog = true }
                        )
                    } else {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal))
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                CrossSendSearchInputField(
                                    textFieldState = searchTextFieldState,
                                    searchBarState = searchBarState,
                                    placeholderText = stringResource(R.string.main_search_placeholder),
                                    modifier = Modifier.weight(1f),
                                    onClearSearch = { viewModel.onSearchQueryChange("") }
                                )

                                val isConnected = connectionState is WifiConnectionState.ConnectedToCrossPointAp ||
                                    connectionState is WifiConnectionState.ConnectedOnLocalNetwork
                                val statusColors = LocalStatusColors.current

                                if (isConnected) {
                                    IconButton(
                                        onClick = onNavigateToDevice,
                                        shapes = IconButtonDefaults.shapes()
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.Devices,
                                            contentDescription = stringResource(R.string.main_nav_device),
                                            tint = statusColors.synced,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }

                                Box {
                                    val filterActiveDesc = stringResource(R.string.main_a11y_filter_active)
                                    BadgedBox(
                                        badge = {
                                            if (selectedFilter != MainDocFilter.ALL) {
                                                Badge()
                                            }
                                        }
                                    ) {
                                        IconButton(
                                            onClick = { showFilterSortViewMenu = true },
                                            shapes = IconButtonDefaults.shapes(),
                                            modifier = if (selectedFilter != MainDocFilter.ALL) {
                                                Modifier.semantics { stateDescription = filterActiveDesc }
                                            } else {
                                                Modifier
                                            }
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.FilterList,
                                                contentDescription = stringResource(R.string.main_menu_filter_sort_view),
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                    }
                                    CrossSendFilterSortViewMenu(
                                        expanded = showFilterSortViewMenu,
                                        onDismissRequest = { showFilterSortViewMenu = false },
                                        selectedFilter = selectedFilter,
                                        onFilterChange = { viewModel.onFilterChange(it) },
                                        unsentCount = unsentCount,
                                        sortOrder = sortOrder,
                                        onSortOrderChange = { viewModel.onSortOrderChange(it) },
                                        isGridView = isGridView,
                                        onSetGridView = { targetGrid ->
                                            if (isGridView != targetGrid) {
                                                viewModel.toggleGridView()
                                            }
                                        }
                                    )
                                }

                                IconButton(
                                    onClick = onNavigateToArchive,
                                    shapes = IconButtonDefaults.shapes()
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Inventory2,
                                        contentDescription = stringResource(R.string.main_nav_archive),
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                        }
                    }

                    AnimatedVisibility(visible = isSyncing && syncStatusText.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 2.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            shape = MaterialTheme.shapes.small
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularWavyProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = syncStatusText,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }

                    if (selectedFilter != MainDocFilter.ALL && !isSelectionMode) {
                        val filterLabel = when (selectedFilter) {
                            MainDocFilter.ARTICLES -> stringResource(R.string.main_filter_articles)
                            MainDocFilter.BOOKS -> stringResource(R.string.main_filter_books)
                            MainDocFilter.UNSENT -> if (unsentCount > 0) {
                                stringResource(R.string.main_filter_unsynced_count, unsentCount)
                            } else {
                                stringResource(R.string.main_filter_unsynced)
                            }
                            MainDocFilter.ALL -> ""
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        ) {
                            InputChip(
                                selected = true,
                                onClick = { viewModel.onFilterChange(MainDocFilter.ALL) },
                                label = { Text(filterLabel) },
                                trailingIcon = {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = stringResource(R.string.main_clear_filter),
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            )
                        }
                    }
                }
            }

            // Bottom floating toolbar overlay
            AnimatedVisibility(
                visible = documentForPreview == null && !isSelectionMode,
                enter = fadeIn(animationSpec = effectsSpec),
                exit = fadeOut(animationSpec = effectsSpec),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(bottom = 16.dp)
            ) {
                CrossSendBottomToolbar(
                    connectionState = connectionState,
                    isSyncing = isSyncing,
                    pendingUploadCount = unsentCount,
                    onConnect = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.connectOrDiscover()
                    },
                    onSync = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.triggerSync()
                    },
                    onOpenSettings = onNavigateToSettings,
                    onSelectFeeds = onNavigateToFeeds,
                    onAddUrl = { showAddUrlDialog = true },
                    onPickFile = {
                        filePickerLauncher.launch(
                            arrayOf(
                                "application/epub+zip",
                                "application/pdf",
                                "text/markdown",
                                "text/plain",
                                "application/vnd.adobe.adept+xml",
                                "application/x-adobe-adept+xml",
                                "application/xml",
                                "text/xml",
                                "*/*"
                            )
                        )
                    },
                    onAddNote = { showAddNoteDialog = true },
                    onAddClipboardUrl = { url -> viewModel.addUrl(url) },
                    onPickSleepScreenClick = {
                        sleepScreenPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                        )
                    }
                )
            }

            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .imePadding()
                    .padding(
                        bottom = if (documentForPreview == null && !isSelectionMode) 96.dp else 16.dp
                    )
            )
        }
    }

    // Batch Delete Confirmation Dialog
    if (showBatchDeleteDialog && selectedIds.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { showBatchDeleteDialog = false },
            title = {
                Text(pluralStringResource(R.plurals.main_dialog_batch_delete_title_files, selectedIds.size, selectedIds.size))
            },
            text = {
                Text(pluralStringResource(R.plurals.main_dialog_batch_delete_msg_files, selectedIds.size, selectedIds.size))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showBatchDeleteDialog = false
                        viewModel.deleteSelected()
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.main_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showBatchDeleteDialog = false },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.main_action_cancel))
                }
            }
        )
    }

    // Delete Confirmation Dialog (2-way sync)
    documentToDelete?.let { doc ->
        val isArchived = doc.syncStatus == SyncStatus.ARCHIVED
        AlertDialog(
            onDismissRequest = { documentToDeleteId = null },
            title = {
                Text(
                    if (isArchived) {
                        stringResource(R.string.main_dialog_delete_title_archive)
                    } else {
                        stringResource(R.string.main_dialog_delete_title_file)
                    }
                )
            },
            text = {
                Text(
                    if (isArchived) {
                        stringResource(R.string.main_dialog_delete_msg_archive, doc.title)
                    } else {
                        stringResource(R.string.main_dialog_delete_msg_file, doc.title)
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val toDelete = doc
                        documentToDeleteId = null
                        viewModel.deleteDocument(toDelete)
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.main_action_delete), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { documentToDeleteId = null },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.main_action_cancel))
                }
            }
        )
    }

    // Web URL Dialog (Saves as Article)
    if (showAddUrlDialog) {
        val trimmedUrl = inputUrl.trim()
        val normalizedUrl = remember(trimmedUrl) {
            DocumentProcessor.normalizeExternalHttpsUrl(trimmedUrl)
        }
        val isUrlValid = remember(trimmedUrl, normalizedUrl) {
            trimmedUrl.isNotEmpty() && EInkImageOptimizer.isSafeHttpsExternalUrl(normalizedUrl)
        }
        var selectedUrlRenderMode by rememberSaveable(showAddUrlDialog, appSettings.defaultRenderMode) {
            mutableStateOf(appSettings.defaultRenderMode)
        }
        AlertDialog(
            onDismissRequest = { showAddUrlDialog = false },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.main_dialog_add_url_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.main_dialog_add_url_desc))
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = inputUrl,
                        onValueChange = { inputUrl = it },
                        label = { Text(stringResource(R.string.main_label_url_hint)) },
                        isError = trimmedUrl.isNotEmpty() && !isUrlValid,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = selectedUrlRenderMode == RenderMode.READER,
                            onClick = { selectedUrlRenderMode = RenderMode.READER },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                            label = {
                                Text(
                                    text = stringResource(R.string.preview_mode_reader),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                        SegmentedButton(
                            selected = selectedUrlRenderMode == RenderMode.ORIGINAL_LAYOUT,
                            onClick = { selectedUrlRenderMode = RenderMode.ORIGINAL_LAYOUT },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                            label = {
                                Text(
                                    text = stringResource(R.string.preview_mode_original),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (trimmedUrl.isNotEmpty()) {
                        TextButton(
                            enabled = isUrlValid,
                            onClick = {
                                if (isUrlValid) {
                                    inputUrl = ""
                                    showAddUrlDialog = false
                                    viewModel.openUrlInBrowser(normalizedUrl)
                                }
                            }
                        ) {
                            Text(stringResource(R.string.main_button_in_browser))
                        }
                    }
                    TextButton(
                        enabled = isUrlValid,
                        onClick = {
                            if (isUrlValid) {
                                inputUrl = ""
                                showAddUrlDialog = false
                                viewModel.addUrl(normalizedUrl, selectedUrlRenderMode)
                            }
                        }
                    ) {
                        Text(stringResource(R.string.main_button_add))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddUrlDialog = false }) {
                    Text(stringResource(R.string.main_action_cancel))
                }
            }
        )
    }

    // Quick Note / Text Dialog (Saves as Article)
    if (showAddNoteDialog) {
        AlertDialog(
            onDismissRequest = { showAddNoteDialog = false },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.main_dialog_add_note_title)) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    OutlinedTextField(
                        value = noteTitle,
                        onValueChange = { noteTitle = it },
                        label = { Text(stringResource(R.string.main_label_note_title_optional)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = noteContent,
                        onValueChange = { noteContent = it },
                        label = { Text(stringResource(R.string.main_label_note_content)) },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = noteContent.isNotBlank(),
                    onClick = {
                        val title = noteTitle.trim().ifBlank { null }
                        val content = noteContent.trim()
                        if (content.isNotEmpty()) {
                            noteTitle = ""
                            noteContent = ""
                            showAddNoteDialog = false
                            viewModel.addTextNote(title, content)
                        }
                    }
                ) {
                    Text(stringResource(R.string.main_button_save))
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddNoteDialog = false }) {
                    Text(stringResource(R.string.main_action_cancel))
                }
            }
        )
    }
}
