package com.crosssend.app.ui.components

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarState
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crosssend.app.R
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.ui.viewmodel.DocumentSortOrder
import com.crosssend.app.ui.viewmodel.MainDocFilter
import kotlinx.coroutines.flow.StateFlow

/**
 * Shared selection-mode top app bar used by both the active library stream and the archive screen.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DocumentSelectionTopAppBar(
    selectedCount: Int,
    allSelected: Boolean,
    onCloseSelection: () -> Unit,
    onToggleSelectAll: () -> Unit,
    onRequestBatchDelete: () -> Unit,
    modifier: Modifier = Modifier
) {
    TopAppBar(
        modifier = modifier,
        windowInsets = TopAppBarDefaults.windowInsets.union(
            WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)
        ),
        navigationIcon = {
            IconButton(
                onClick = onCloseSelection,
                shapes = IconButtonDefaults.shapes()
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = stringResource(R.string.main_action_close_selection)
                )
            }
        },
        title = {
            Text(
                text = stringResource(R.string.main_selection_count, selectedCount),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        actions = {
            TextButton(onClick = onToggleSelectAll) {
                Text(
                    if (allSelected) stringResource(R.string.main_selection_none)
                    else stringResource(R.string.main_selection_all)
                )
            }
            IconButton(
                enabled = selectedCount > 0,
                onClick = onRequestBatchDelete,
                shapes = IconButtonDefaults.shapes()
            ) {
                Icon(
                    imageVector = Icons.Outlined.Delete,
                    contentDescription = stringResource(R.string.main_action_delete_selected),
                    tint = if (selectedCount > 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                    }
                )
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    )
}

/**
 * Shared Material 3 search input field backed by [SearchBarDefaults.InputField] with automatic
 * focus clearing when the soft keyboard is dismissed.
 */
@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalLayoutApi::class,
    ExperimentalMaterial3ExpressiveApi::class
)
@Composable
fun CrossSendSearchInputField(
    textFieldState: TextFieldState,
    searchBarState: SearchBarState,
    placeholderText: String,
    modifier: Modifier = Modifier,
    onClearSearch: (() -> Unit)? = null
) {
    val focusManager = LocalFocusManager.current
    val imeBottomPx = WindowInsets.ime.getBottom(LocalDensity.current)
    var wasImeVisible by remember { mutableStateOf(false) }
    LaunchedEffect(imeBottomPx) {
        val isVisible = imeBottomPx > 0
        if (wasImeVisible && !isVisible) {
            focusManager.clearFocus(force = true)
        }
        wasImeVisible = isVisible
    }

    Surface(
        shape = SearchBarDefaults.inputFieldShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        SearchBarDefaults.InputField(
            textFieldState = textFieldState,
            searchBarState = searchBarState,
            onSearch = { focusManager.clearFocus(force = true) },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(
                    text = placeholderText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Search,
                    contentDescription = null
                )
            },
            trailingIcon = if (textFieldState.text.isNotEmpty()) {
                {
                    IconButton(
                        onClick = {
                            textFieldState.clearText()
                            onClearSearch?.invoke()
                            focusManager.clearFocus(force = true)
                        },
                        shapes = IconButtonDefaults.shapes()
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.main_clear_search)
                        )
                    }
                }
            } else {
                null
            }
        )
    }
}

/**
 * Shared adaptive cover grid or compact segmented list renderer for document streams.
 */
@OptIn(
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalSharedTransitionApi::class
)
@Composable
fun DocumentGridOrList(
    documents: List<DocumentEntity>,
    isGridView: Boolean,
    isSelectionMode: Boolean,
    selectedDocumentIds: Set<Long>,
    onDocumentClick: (DocumentEntity) -> Unit,
    onDocumentLongClick: (DocumentEntity) -> Unit,
    onDeleteDocument: (DocumentEntity) -> Unit,
    modifier: Modifier = Modifier,
    sharedTransitionScope: SharedTransitionScope? = null,
    animatedVisibilityScope: AnimatedVisibilityScope? = null,
    gridState: LazyGridState = rememberLazyGridState(),
    listState: LazyListState = rememberLazyListState(),
    showCardDeleteButton: Boolean = false,
    onResendDocument: ((DocumentEntity) -> Unit)? = null,
    uploadProgressFlow: StateFlow<Map<Long, Float>>? = null,
    gridContentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
    listContentPadding: PaddingValues = PaddingValues(vertical = 4.dp),
    onRetryDocument: ((DocumentEntity) -> Unit)? = null,
    onOpenInBrowser: ((DocumentEntity) -> Unit)? = null
) {
    val spatialBoundsSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Rect>()
    val haptics = LocalHapticFeedback.current

    if (isGridView) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 155.dp),
            state = gridState,
            modifier = modifier.fillMaxSize(),
            contentPadding = gridContentPadding
        ) {
            items(
                items = documents,
                key = { it.id },
                contentType = { it.type }
            ) { doc ->
                val isSelected = selectedDocumentIds.contains(doc.id)
                val cardModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                    with(sharedTransitionScope) {
                        Modifier.sharedBounds(
                            sharedContentState = rememberSharedContentState("doc-card-${doc.id}"),
                            animatedVisibilityScope = animatedVisibilityScope,
                            boundsTransform = { _, _ -> spatialBoundsSpec },
                            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(20.dp))
                        )
                    }
                } else {
                    Modifier
                }
                val coverModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                    with(sharedTransitionScope) {
                        Modifier.sharedElement(
                            sharedContentState = rememberSharedContentState("doc-cover-${doc.id}"),
                            animatedVisibilityScope = animatedVisibilityScope,
                            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(12.dp))
                        )
                    }
                } else {
                    Modifier
                }
                DocumentCoverCard(
                    document = doc,
                    onDelete = onDeleteDocument,
                    modifier = cardModifier,
                    onClick = { onDocumentClick(doc) },
                    onLongClick = { onDocumentLongClick(doc) },
                    onSelect = { onDocumentLongClick(doc) },
                    onResend = onResendDocument,
                    isSelectionMode = isSelectionMode,
                    isSelected = isSelected,
                    showDeleteButton = showCardDeleteButton,
                    uploadProgressFlow = uploadProgressFlow,
                    onRetry = onRetryDocument,
                    onOpenInBrowser = onOpenInBrowser,
                    coverModifier = coverModifier
                )
            }
        }
    } else {
        LazyColumn(
            state = listState,
            modifier = modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
            contentPadding = listContentPadding
        ) {
            itemsIndexed(
                items = documents,
                key = { _, it -> it.id },
                contentType = { _, it -> it.type }
            ) { index, doc ->
                val isSelected = selectedDocumentIds.contains(doc.id)
                val cardModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                    with(sharedTransitionScope) {
                        Modifier.sharedBounds(
                            sharedContentState = rememberSharedContentState("doc-card-${doc.id}"),
                            animatedVisibilityScope = animatedVisibilityScope,
                            boundsTransform = { _, _ -> spatialBoundsSpec },
                            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(20.dp))
                        )
                    }
                } else {
                    Modifier
                }
                val coverModifier = if (sharedTransitionScope != null && animatedVisibilityScope != null) {
                    with(sharedTransitionScope) {
                        Modifier.sharedElement(
                            sharedContentState = rememberSharedContentState("doc-cover-${doc.id}"),
                            animatedVisibilityScope = animatedVisibilityScope,
                            clipInOverlayDuringTransition = OverlayClip(RoundedCornerShape(12.dp))
                        )
                    }
                } else {
                    Modifier
                }

                val cardContent: @Composable () -> Unit = {
                    DocumentCard(
                        document = doc,
                        onDelete = onDeleteDocument,
                        modifier = cardModifier,
                        onClick = { onDocumentClick(doc) },
                        onLongClick = { onDocumentLongClick(doc) },
                        onSelect = { onDocumentLongClick(doc) },
                        onResend = onResendDocument,
                        isSelectionMode = isSelectionMode,
                        isSelected = isSelected,
                        showDeleteButton = showCardDeleteButton,
                        index = index,
                        totalCount = documents.size,
                        uploadProgressFlow = uploadProgressFlow,
                        onRetry = onRetryDocument,
                        onOpenInBrowser = onOpenInBrowser,
                        coverModifier = coverModifier
                    )
                }

                val dismissState = rememberSwipeToDismissBoxState()
                LaunchedEffect(dismissState.currentValue, isSelectionMode) {
                    if (!isSelectionMode && dismissState.currentValue == SwipeToDismissBoxValue.EndToStart) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onDeleteDocument(doc)
                        dismissState.reset()
                    } else if (isSelectionMode && dismissState.currentValue != SwipeToDismissBoxValue.Settled) {
                        dismissState.reset()
                    }
                }
                SwipeToDismissBox(
                    state = dismissState,
                    enableDismissFromStartToEnd = false,
                    enableDismissFromEndToStart = !isSelectionMode,
                    gesturesEnabled = !isSelectionMode,
                    backgroundContent = {
                        val isSwiping = !isSelectionMode && dismissState.targetValue == SwipeToDismissBoxValue.EndToStart
                        val bgColor by animateColorAsState(
                            targetValue = if (isSwiping) {
                                MaterialTheme.colorScheme.errorContainer
                            } else {
                                Color.Transparent
                            },
                            label = "swipeDeleteBg"
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(bgColor)
                                .padding(horizontal = 24.dp),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Delete,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                ) {
                    cardContent()
                }
            }
        }
    }
}

/**
 * Material 3 Expressive unified menu combining document filter, sort order, and view mode.
 */
@Composable
fun CrossSendFilterSortViewMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    selectedFilter: MainDocFilter,
    onFilterChange: (MainDocFilter) -> Unit,
    unsentCount: Int,
    sortOrder: DocumentSortOrder,
    onSortOrderChange: (DocumentSortOrder) -> Unit,
    isGridView: Boolean,
    onSetGridView: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
    ) {
        Text(
            text = stringResource(R.string.main_menu_section_filter),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(horizontal = 16.dp, vertical = 6.dp)
                .semantics { heading() }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_filter_all)) },
            modifier = Modifier.semantics { selected = selectedFilter == MainDocFilter.ALL },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.DoneAll,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (selectedFilter == MainDocFilter.ALL) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onFilterChange(MainDocFilter.ALL)
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_filter_articles)) },
            modifier = Modifier.semantics { selected = selectedFilter == MainDocFilter.ARTICLES },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.Article,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (selectedFilter == MainDocFilter.ARTICLES) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onFilterChange(
                    if (selectedFilter == MainDocFilter.ARTICLES) MainDocFilter.ALL else MainDocFilter.ARTICLES
                )
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_filter_books)) },
            modifier = Modifier.semantics { selected = selectedFilter == MainDocFilter.BOOKS },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.MenuBook,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (selectedFilter == MainDocFilter.BOOKS) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onFilterChange(
                    if (selectedFilter == MainDocFilter.BOOKS) MainDocFilter.ALL else MainDocFilter.BOOKS
                )
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = {
                Text(
                    if (unsentCount > 0) {
                        stringResource(R.string.main_filter_unsynced_count, unsentCount)
                    } else {
                        stringResource(R.string.main_filter_unsynced)
                    }
                )
            },
            modifier = Modifier.semantics { selected = selectedFilter == MainDocFilter.UNSENT },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Sync,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (selectedFilter == MainDocFilter.UNSENT) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onFilterChange(
                    if (selectedFilter == MainDocFilter.UNSENT) MainDocFilter.ALL else MainDocFilter.UNSENT
                )
                onDismissRequest()
            }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        Text(
            text = stringResource(R.string.main_sort_order),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp)
                .semantics { heading() }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_sort_recently_added)) },
            modifier = Modifier.semantics { selected = sortOrder == DocumentSortOrder.RECENTLY_ADDED },
            trailingIcon = if (sortOrder == DocumentSortOrder.RECENTLY_ADDED) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSortOrderChange(DocumentSortOrder.RECENTLY_ADDED)
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_sort_newest)) },
            modifier = Modifier.semantics { selected = sortOrder == DocumentSortOrder.NEWEST },
            trailingIcon = if (sortOrder == DocumentSortOrder.NEWEST) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSortOrderChange(DocumentSortOrder.NEWEST)
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_sort_oldest)) },
            modifier = Modifier.semantics { selected = sortOrder == DocumentSortOrder.OLDEST },
            trailingIcon = if (sortOrder == DocumentSortOrder.OLDEST) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSortOrderChange(DocumentSortOrder.OLDEST)
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_sort_title)) },
            modifier = Modifier.semantics { selected = sortOrder == DocumentSortOrder.TITLE },
            trailingIcon = if (sortOrder == DocumentSortOrder.TITLE) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSortOrderChange(DocumentSortOrder.TITLE)
                onDismissRequest()
            }
        )

        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        Text(
            text = stringResource(R.string.main_menu_section_view),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp)
                .semantics { heading() }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_view_grid)) },
            modifier = Modifier.semantics { selected = isGridView },
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.GridView,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (isGridView) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSetGridView(true)
                onDismissRequest()
            }
        )
        DropdownMenuItem(
            text = { Text(stringResource(R.string.main_view_list)) },
            modifier = Modifier.semantics { selected = !isGridView },
            leadingIcon = {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ViewList,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
            },
            trailingIcon = if (!isGridView) {
                {
                    Icon(
                        imageVector = Icons.Default.Check,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            } else {
                null
            },
            onClick = {
                onSetGridView(false)
                onDismissRequest()
            }
        )
    }
}
