@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.crosssend.app.ui.screens

import com.crosssend.app.util.formatFileSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForwardIos
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.imePadding
import com.crosssend.app.R
import com.crosssend.app.network.RemoteDavItem
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.network.isSafeSdCardPath
import com.crosssend.app.network.parentSdCardPath
import java.util.Locale

/**
 * Displays the CrossPoint reader SD card file explorer tab, including connection status,
 * folder navigation, file sizes, download, and delete actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileExplorerTab(
    currentPath: String,
    items: List<RemoteDavItem>,
    isLoading: Boolean,
    isDownloading: Boolean,
    isConnected: Boolean,
    connectionState: WifiConnectionState,
    onNavigateTo: (String) -> Unit,
    onDownloadRequested: (RemoteDavItem) -> Unit,
    onDeleteRequested: (RemoteDavItem) -> Unit,
    onConnect: () -> Unit,
    onDirectHotspotConnect: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    downloadingFilePath: String? = null,
    fileLoadError: String? = null,
    onRetry: () -> Unit = {},
    onChangeAddress: () -> Unit = {},
    onCreateDirectory: (String) -> Unit = {}
) {
    if (!isConnected) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            CrossPointConnectionCard(
                connectionState = connectionState,
                onConnect = onConnect,
                onDirectHotspotConnect = onDirectHotspotConnect,
                onChangeAddress = onChangeAddress,
                onCancel = onCancel
            )
        }
        return
    }

    val locale = LocalLocale.current.platformLocale
    val sortedItems = remember(items) {
        items
            .distinctBy { it.path }
            .sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase(Locale.ROOT) }))
    }
    val (dirCount, fileCount) = remember(sortedItems) {
        val dirs = sortedItems.count { it.isDirectory }
        dirs to (sortedItems.size - dirs)
    }
    var showCreateFolderDialog by rememberSaveable { mutableStateOf(false) }
    var newFolderName by rememberSaveable { mutableStateOf("") }
    var newFolderError by rememberSaveable { mutableStateOf(false) }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = buildString {
                    if (dirCount > 0) append(pluralStringResource(R.plurals.dev_files_summary_folders, dirCount, dirCount))
                    if (dirCount > 0 && fileCount > 0) append(" · ")
                    if (fileCount > 0) append(pluralStringResource(R.plurals.dev_files_summary_files, fileCount, fileCount))
                    if (dirCount == 0 && fileCount == 0 && !isLoading && fileLoadError == null) {
                        append(stringResource(R.string.dev_files_summary_empty))
                    }
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            IconButton(
                onClick = {
                    newFolderName = ""
                    newFolderError = false
                    showCreateFolderDialog = true
                },
                shapes = IconButtonDefaults.shapes()
            ) {
                Icon(
                    imageVector = Icons.Default.CreateNewFolder,
                    contentDescription = stringResource(R.string.dev_sd_new_folder),
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }

        if (isLoading && sortedItems.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LoadingIndicator(modifier = Modifier.size(36.dp))
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        stringResource(R.string.dev_files_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else if (fileLoadError != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Default.Wifi,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(36.dp)
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.dev_connection_failed),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.dev_connection_failed_desc, fileLoadError),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = onChangeAddress,
                                shapes = ButtonDefaults.shapes(),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.surface,
                                    contentColor = MaterialTheme.colorScheme.onSurface
                                )
                            ) {
                                Text(stringResource(R.string.dev_btn_adjust_address))
                            }
                            FilledTonalButton(
                                onClick = onRetry,
                                shapes = ButtonDefaults.shapes(),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = MaterialTheme.colorScheme.onErrorContainer,
                                    contentColor = MaterialTheme.colorScheme.errorContainer
                                )
                            ) {
                                Text(stringResource(R.string.dev_btn_retry))
                            }
                        }
                    }
                }
            }
        } else if (sortedItems.isEmpty()) {
            val isSubfolder = currentPath != "/" && currentPath.isNotBlank()
            PullToRefreshBox(
                isRefreshing = isLoading,
                onRefresh = onRetry,
                modifier = Modifier.fillMaxSize()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                if (isSubfolder) {
                    ParentFolderCard(
                        onClick = { onNavigateTo(parentSdCardPath(currentPath)) },
                        modifier = Modifier.padding(bottom = 16.dp)
                    )
                }

                Box(
                    modifier = Modifier
                        .size(64.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(32.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = if (isSubfolder) stringResource(R.string.dev_folder_empty_title) else stringResource(R.string.dev_no_files_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = stringResource(R.string.dev_folder_empty_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
                }
            }
        } else {
            val isSubfolder = currentPath != "/" && currentPath.isNotBlank()
            PullToRefreshBox(
                isRefreshing = isLoading,
                onRefresh = onRetry,
                modifier = Modifier.fillMaxSize()
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 6.dp,
                        bottom = 88.dp
                    )
                ) {
                    if (isSubfolder) {
                        item(key = "__parent__", contentType = "parent") {
                            ParentFolderCard(
                                onClick = { onNavigateTo(parentSdCardPath(currentPath)) },
                                modifier = Modifier.padding(vertical = 4.dp)
                            )
                        }
                    }
                    items(
                        items = sortedItems,
                        key = { it.path },
                        contentType = { if (it.isDirectory) "dir" else "file" }
                    ) { item ->
                        SdCardItemRow(
                            item = item,
                            currentPath = currentPath,
                            isDownloading = isDownloading,
                            isThisItemDownloading = downloadingFilePath == item.path,
                            locale = locale,
                            onNavigateTo = onNavigateTo,
                            onDownloadRequested = onDownloadRequested,
                            onDeleteRequested = onDeleteRequested
                        )
                    }
                }
            }
        }
    }

    if (showCreateFolderDialog) {
        AlertDialog(
            onDismissRequest = { showCreateFolderDialog = false },
            modifier = Modifier.imePadding(),
            title = { Text(stringResource(R.string.dev_sd_new_folder_title), fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = {
                        newFolderName = it
                        newFolderError = false
                    },
                    label = { Text(stringResource(R.string.dev_sd_new_folder_label)) },
                    singleLine = true,
                    isError = newFolderError,
                    supportingText = if (newFolderError) {
                        { Text(stringResource(R.string.dev_sd_new_folder_error)) }
                    } else {
                        null
                    },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newFolderName.trim()
                        val valid = trimmed.isNotEmpty() &&
                            trimmed != "." &&
                            trimmed != ".." &&
                            !trimmed.contains('/') &&
                            !trimmed.contains('\\')
                        if (!valid) {
                            newFolderError = true
                            return@TextButton
                        }
                        val base = currentPath.trimEnd('/')
                        val targetPath = if (base.isEmpty() || base == "/") "/$trimmed" else "$base/$trimmed"
                        if (!isSafeSdCardPath(targetPath)) {
                            newFolderError = true
                            return@TextButton
                        }
                        showCreateFolderDialog = false
                        onCreateDirectory(targetPath)
                    },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_sd_btn_create))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showCreateFolderDialog = false },
                    shapes = ButtonDefaults.shapes()
                ) {
                    Text(stringResource(R.string.dev_btn_cancel))
                }
            }
        )
    }
}

@Composable
private fun ParentFolderCard(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val parentFolderDesc = stringResource(R.string.dev_parent_folder)
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clearAndSetSemantics { contentDescription = parentFolderDesc },
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "..",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.dev_parent_folder),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SdCardItemRow(
    item: RemoteDavItem,
    currentPath: String,
    isDownloading: Boolean,
    isThisItemDownloading: Boolean,
    locale: Locale,
    onNavigateTo: (String) -> Unit,
    onDownloadRequested: (RemoteDavItem) -> Unit,
    onDeleteRequested: (RemoteDavItem) -> Unit,
    modifier: Modifier = Modifier
) {
    val isPluginEntry = item.isDirectory && (item.name.equals("plugins", true) || currentPath.contains("plugins", true))
    val isBookEntry = !item.isDirectory && (item.name.endsWith(".epub", true) || item.name.endsWith(".pdf", true))
    val isXtchEntry = !item.isDirectory && (item.name.endsWith(".xtch", true) || item.name.endsWith(".xtc", true))
    val isFontEntry = !item.isDirectory && (
        item.name.endsWith(".cpfont", true) ||
            item.name.endsWith(".ttf", true) ||
            item.name.endsWith(".otf", true) ||
            item.name.endsWith(".ttc", true)
        )
    val isImageEntry = !item.isDirectory && (item.name.endsWith(".bmp", true) || item.name.endsWith(".jpg", true) || item.name.endsWith(".png", true))
    val canNavigateDir = item.isDirectory && isSafeSdCardPath(item.path)

    Card(
        onClick = { if (canNavigateDir) onNavigateTo(item.path) },
        enabled = canNavigateDir,
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            disabledContentColor = MaterialTheme.colorScheme.onSurface
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        when {
                            isPluginEntry -> MaterialTheme.colorScheme.tertiaryContainer
                            item.isDirectory -> MaterialTheme.colorScheme.primaryContainer
                            isBookEntry -> MaterialTheme.colorScheme.tertiaryContainer
                            isXtchEntry -> MaterialTheme.colorScheme.secondaryContainer
                            isFontEntry -> MaterialTheme.colorScheme.tertiaryContainer
                            isImageEntry -> MaterialTheme.colorScheme.secondaryContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = when {
                        isPluginEntry -> Icons.Default.Extension
                        item.isDirectory -> Icons.Default.Folder
                        isBookEntry -> Icons.AutoMirrored.Filled.MenuBook
                        isXtchEntry -> Icons.AutoMirrored.Outlined.Article
                        isFontEntry -> Icons.Default.FontDownload
                        isImageEntry -> Icons.Default.Image
                        else -> Icons.Default.Description
                    },
                    contentDescription = null,
                    tint = when {
                        isPluginEntry -> MaterialTheme.colorScheme.onTertiaryContainer
                        item.isDirectory -> MaterialTheme.colorScheme.onPrimaryContainer
                        isBookEntry -> MaterialTheme.colorScheme.onTertiaryContainer
                        isXtchEntry -> MaterialTheme.colorScheme.onSecondaryContainer
                        isFontEntry -> MaterialTheme.colorScheme.onTertiaryContainer
                        isImageEntry -> MaterialTheme.colorScheme.onSecondaryContainer
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (item.isDirectory) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = if (item.isDirectory) {
                        stringResource(R.string.dev_item_folder)
                    } else {
                        formatFileSize(item.sizeBytes, locale)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!item.isDirectory) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { onDownloadRequested(item) },
                        enabled = !isDownloading,
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.size(48.dp)
                    ) {
                        if (isThisItemDownloading) {
                            CircularWavyProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = MaterialTheme.colorScheme.primary
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = stringResource(R.string.dev_action_download),
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    IconButton(
                        onClick = { onDeleteRequested(item) },
                        enabled = !isDownloading,
                        shapes = IconButtonDefaults.shapes(),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = stringResource(R.string.dev_action_delete),
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f),
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForwardIos,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}
