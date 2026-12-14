package com.crosssend.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.CheckBox
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crosssend.app.R
import com.crosssend.app.data.local.DocumentEntity
import com.crosssend.app.data.local.DomainHostUtils
import com.crosssend.app.data.model.DocumentType
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.util.EpubCoverLoader
import com.crosssend.app.util.formatFileSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DocumentCoverCard(
    document: DocumentEntity,
    onDelete: (DocumentEntity) -> Unit,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
    onLongClick: (() -> Unit)? = null,
    onSelect: (() -> Unit)? = null,
    onResend: ((DocumentEntity) -> Unit)? = null,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    showDeleteButton: Boolean = false,
    uploadProgressFlow: StateFlow<Map<Long, Float>>? = null,
    onRetry: ((DocumentEntity) -> Unit)? = null,
    onOpenInBrowser: ((DocumentEntity) -> Unit)? = null,
    coverModifier: Modifier = Modifier
) {
    val uploadProgress by remember(document.id, uploadProgressFlow) {
        uploadProgressFlow?.map { it[document.id] }?.distinctUntilChanged() ?: flowOf(null)
    }.collectAsStateWithLifecycle(initialValue = null)
    val context = LocalContext.current
    val locale = LocalLocale.current.platformLocale
    val haptics = LocalHapticFeedback.current
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val cornerRadius by animateDpAsState(
        targetValue = when {
            isPressed -> 12.dp
            isSelected -> 28.dp
            else -> 20.dp
        },
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "coverCardCorner"
    )
    val cardShape = RoundedCornerShape(cornerRadius)

    var coverBitmap by remember(document.id, document.localPath, document.fileSizeBytes, document.renderMode) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(document.id, document.localPath, document.fileSizeBytes, document.renderMode) {
        coverBitmap = EpubCoverLoader.loadCover(context, document)
    }

    val selectLabel = stringResource(R.string.card_action_select)
    ElevatedCard(
        modifier = modifier
            .fillMaxWidth()
            .padding(6.dp)
            .then(
                if (isSelected) {
                    Modifier.border(2.dp, MaterialTheme.colorScheme.primary, cardShape)
                } else {
                    Modifier
                }
            ),
        shape = cardShape,
        elevation = CardDefaults.elevatedCardElevation(
            defaultElevation = 2.dp,
            pressedElevation = 6.dp
        ),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerLow
            }
        )
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .clip(cardShape)
                .then(
                    if (isSelectionMode) {
                        Modifier.semantics { selected = isSelected }
                    } else {
                        Modifier
                    }
                )
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = LocalIndication.current,
                    onClick = onClick,
                    onLongClickLabel = if (isSelectionMode) null else selectLabel,
                    onLongClick = onLongClick?.let { callback ->
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            callback()
                        }
                    }
                )
        ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Top Media Container
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.15f)
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(coverModifier)
                            .clip(RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius))
                    )
                } else {
                    val isBook = document.type == DocumentType.BOOK
                    val typeIcon = when (document.type) {
                        DocumentType.ARTICLE -> Icons.AutoMirrored.Filled.Article
                        DocumentType.BOOK -> Icons.AutoMirrored.Filled.MenuBook
                        DocumentType.TEXT -> Icons.AutoMirrored.Filled.Notes
                        DocumentType.SLEEP -> Icons.Default.Bedtime
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                if (isBook) {
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            MaterialTheme.colorScheme.tertiaryContainer,
                                            MaterialTheme.colorScheme.surfaceContainerHighest
                                        )
                                    )
                                } else {
                                    Brush.verticalGradient(
                                        colors = listOf(
                                            MaterialTheme.colorScheme.primaryContainer,
                                            MaterialTheme.colorScheme.surfaceContainerHigh
                                        )
                                    )
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = typeIcon,
                            contentDescription = null,
                            modifier = Modifier
                                .size(44.dp)
                                .alpha(0.32f),
                            tint = if (isBook) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                }

                // Top Overlay Row
                Row(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .padding(start = 8.dp, top = 8.dp, end = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    DocumentStatusBadge(
                        syncStatus = document.syncStatus,
                        uploadProgress = uploadProgress,
                        compact = true,
                        onRetry = if (document.syncStatus == SyncStatus.FAILED && onRetry != null && !isSelectionMode) {
                            { onRetry(document) }
                        } else {
                            null
                        }
                    )

                    if (isSelectionMode) {
                        Checkbox(
                            checked = isSelected,
                            onCheckedChange = null
                        )
                    } else {
                        var showOverflowMenu by remember { mutableStateOf(false) }
                        Box {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f)
                            ) {
                                IconButton(
                                    onClick = { showOverflowMenu = true },
                                    shapes = IconButtonDefaults.shapes(),
                                    modifier = Modifier.minimumInteractiveComponentSize()
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MoreVert,
                                        contentDescription = stringResource(R.string.card_action_more),
                                        modifier = Modifier.size(18.dp),
                                        tint = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }

                            DropdownMenu(
                                expanded = showOverflowMenu,
                                onDismissRequest = { showOverflowMenu = false }
                            ) {
                                if (onSelect != null) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.card_action_select)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Outlined.CheckBox,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onSelect()
                                        }
                                    )
                                }
                                if (document.syncStatus == SyncStatus.FAILED && onRetry != null) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.main_action_retry)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.Refresh,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onRetry(document)
                                        }
                                    )
                                }
                                if ((document.syncStatus == SyncStatus.PROCESSING || document.syncStatus == SyncStatus.FAILED) &&
                                    !document.sourceUrl.isNullOrBlank() &&
                                    onOpenInBrowser != null
                                ) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.proc_action_open_browser)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.Public,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onOpenInBrowser(document)
                                        }
                                    )
                                }
                                if (document.syncStatus == SyncStatus.ARCHIVED && !document.sourceUrl.isNullOrBlank() && onResend != null) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.preview_action_resend)) },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = Icons.Default.CloudUpload,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            showOverflowMenu = false
                                            onResend(document)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            text = stringResource(R.string.card_action_delete),
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Delete,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.error
                                        )
                                    },
                                    onClick = {
                                        showOverflowMenu = false
                                        onDelete(document)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Dedicated Content Column below media
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 12.dp)
            ) {
                Text(
                    text = document.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(6.dp))

                val formattedAuthor = remember(document.author, document.sourceUrl) {
                    DomainHostUtils.formatAuthorWithHost(document.author, document.sourceUrl)
                }
                val supportingText = if (!formattedAuthor.isNullOrBlank()) {
                    formattedAuthor
                } else {
                    val sizeFormatted = remember(document.fileSizeBytes, locale) {
                        formatFileSize(document.fileSizeBytes, locale)
                    }
                    sizeFormatted
                }
                Text(
                    text = supportingText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                if (document.syncStatus == SyncStatus.FAILED && !document.syncError.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = document.syncError,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (showDeleteButton && !isSelectionMode) {
                    Spacer(modifier = Modifier.height(10.dp))
                    FilledTonalButton(
                        onClick = { onDelete(document) },
                        shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f),
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.minimumInteractiveComponentSize()
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.card_action_delete),
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            // Bottom-edge M3 sync progress bar
            CardUploadProgressBar(uploadProgress = uploadProgress)
        }
        }
    }
}
