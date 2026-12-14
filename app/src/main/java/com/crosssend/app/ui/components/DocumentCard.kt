package com.crosssend.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
fun DocumentCard(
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
    index: Int = 0,
    totalCount: Int = 1,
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

    val targetTopCorner = when {
        isPressed -> 12.dp
        isSelected -> 24.dp
        index == 0 -> 20.dp
        else -> 4.dp
    }
    val targetBottomCorner = when {
        isPressed -> 12.dp
        isSelected -> 24.dp
        index == totalCount - 1 -> 20.dp
        else -> 4.dp
    }
    val animatedTopCorner by animateDpAsState(
        targetValue = targetTopCorner,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "cardTopCorner"
    )
    val animatedBottomCorner by animateDpAsState(
        targetValue = targetBottomCorner,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "cardBottomCorner"
    )
    val cardShape = RoundedCornerShape(
        topStart = animatedTopCorner,
        topEnd = animatedTopCorner,
        bottomStart = animatedBottomCorner,
        bottomEnd = animatedBottomCorner
    )
    val animatedElevation by animateDpAsState(
        targetValue = if (isPressed) 4.dp else 1.dp,
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "cardElevation"
    )

    var coverBitmap by remember(document.id, document.localPath, document.fileSizeBytes, document.renderMode) {
        mutableStateOf<Bitmap?>(null)
    }
    LaunchedEffect(document.id, document.localPath, document.fileSizeBytes, document.renderMode) {
        coverBitmap = EpubCoverLoader.loadCover(context, document)
    }

    val selectLabel = stringResource(R.string.card_action_select)
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = cardShape,
        color = if (isSelected) {
            MaterialTheme.colorScheme.secondaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        shadowElevation = animatedElevation,
        border = if (isSelected) BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary) else null
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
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
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val bmp = coverBitmap
                if (bmp != null) {
                    val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(56.dp)
                            .then(coverModifier)
                            .clip(RoundedCornerShape(12.dp))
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
                            .size(56.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isBook) {
                                    MaterialTheme.colorScheme.tertiaryContainer
                                } else {
                                    MaterialTheme.colorScheme.primaryContainer
                                }
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = typeIcon,
                            contentDescription = null,
                            modifier = Modifier.size(26.dp),
                            tint = if (isBook) {
                                MaterialTheme.colorScheme.onTertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = document.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    val formattedAuthor = remember(document.author, document.sourceUrl) {
                        DomainHostUtils.formatAuthorWithHost(document.author, document.sourceUrl)
                    }
                    val sizeFormatted = remember(document.fileSizeBytes, locale) {
                        formatFileSize(document.fileSizeBytes, locale)
                    }
                    val supportingLine = if (!formattedAuthor.isNullOrBlank()) {
                        "$formattedAuthor · $sizeFormatted"
                    } else {
                        sizeFormatted
                    }
                    Text(
                        text = supportingLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )

                    Spacer(modifier = Modifier.height(6.dp))

                    DocumentStatusBadge(
                        syncStatus = document.syncStatus,
                        uploadProgress = uploadProgress,
                        compact = false,
                        onRetry = if (document.syncStatus == SyncStatus.FAILED && onRetry != null && !isSelectionMode) {
                            { onRetry(document) }
                        } else {
                            null
                        }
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
                        Spacer(modifier = Modifier.height(8.dp))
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

                if (isSelectionMode) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = null
                    )
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (document.syncStatus == SyncStatus.FAILED && onRetry != null) {
                            IconButton(
                                onClick = { onRetry(document) },
                                shapes = IconButtonDefaults.shapes()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = stringResource(R.string.main_action_retry),
                                    tint = MaterialTheme.colorScheme.error
                                )
                            }
                        }

                        var showOverflowMenu by remember { mutableStateOf(false) }
                        Box {
                            IconButton(
                                onClick = { showOverflowMenu = true },
                                shapes = IconButtonDefaults.shapes()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = stringResource(R.string.card_action_more),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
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
            CardUploadProgressBar(uploadProgress = uploadProgress)
        }
    }
}

/**
 * Slim Material Design 3 Expressive wavy progress indicator docked cleanly to the bottom edge of a card while uploading.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CardUploadProgressBar(
    uploadProgress: Float?,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = uploadProgress != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        val raw = (uploadProgress ?: 0f).coerceIn(0f, 1f)
        if (raw > 0.01f) {
            val animated by animateFloatAsState(
                targetValue = raw,
                animationSpec = WavyProgressIndicatorDefaults.ProgressAnimationSpec,
                label = "card_upload_progress"
            )
            LinearWavyProgressIndicator(
                progress = { animated },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                stopSize = 0.dp
            )
        } else {
            LinearWavyProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
            )
        }
    }
}
