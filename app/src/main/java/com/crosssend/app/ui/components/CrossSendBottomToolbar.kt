package com.crosssend.app.ui.components

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.NoteAdd
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.RssFeed
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.crosssend.app.R
import com.crosssend.app.network.WifiConnectionState
import com.crosssend.app.ui.theme.LocalStatusColors
import com.crosssend.app.util.extractClipboardWebUrl

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun CrossSendBottomToolbar(
    connectionState: WifiConnectionState,
    isSyncing: Boolean,
    pendingUploadCount: Int,
    onConnect: () -> Unit,
    onSync: () -> Unit,
    onOpenSettings: () -> Unit,
    onSelectFeeds: () -> Unit,
    onAddUrl: () -> Unit,
    onPickFile: () -> Unit,
    onAddNote: () -> Unit,
    modifier: Modifier = Modifier,
    onAddClipboardUrl: ((String) -> Unit)? = null,
    onPickSleepScreenClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val isConnected = connectionState is WifiConnectionState.ConnectedToCrossPointAp ||
            connectionState is WifiConnectionState.ConnectedOnLocalNetwork
    val isSearchingOrConnecting = connectionState is WifiConnectionState.ConnectingToAp ||
            connectionState is WifiConnectionState.SearchingOnLan
    val isBusy = isSyncing || isSearchingOrConnecting

    var showActionSheet by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var clipboardHasClassifiedUrl by remember { mutableStateOf(false) }
    LaunchedEffect(showActionSheet) {
        if (!showActionSheet) {
            clipboardHasClassifiedUrl = false
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            // Inspect clip description metadata only (no primaryClip read, no system paste toast)
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val desc = clipboard?.primaryClipDescription
            val urlScore = if (desc != null &&
                desc.classificationStatus == android.content.ClipDescription.CLASSIFICATION_COMPLETE
            ) {
                desc.getConfidenceScore(android.view.textclassifier.TextClassifier.TYPE_URL)
            } else {
                0f
            }
            clipboardHasClassifiedUrl = urlScore >= 0.5f
        } else {
            clipboardHasClassifiedUrl = false
        }
    }
    val statusColors = LocalStatusColors.current

    val fabBgColor by animateColorAsState(
        targetValue = when {
            isBusy -> MaterialTheme.colorScheme.secondaryContainer
            isConnected && pendingUploadCount > 0 -> statusColors.pendingContainer
            isConnected -> statusColors.syncedContainer
            else -> MaterialTheme.colorScheme.primaryContainer
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "fabBg"
    )

    val fabContentColor by animateColorAsState(
        targetValue = when {
            isBusy -> MaterialTheme.colorScheme.onSecondaryContainer
            isConnected && pendingUploadCount > 0 -> statusColors.onPendingContainer
            isConnected -> statusColors.onSyncedContainer
            else -> MaterialTheme.colorScheme.onPrimaryContainer
        },
        animationSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
        label = "fabContent"
    )

    val fabInteractionSource = remember { MutableInteractionSource() }
    val isFabPressed by fabInteractionSource.collectIsPressedAsState()
    val fabCorner by animateDpAsState(
        targetValue = if (isFabPressed) 12.dp else 18.dp,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "fabCorner"
    )

    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Left Element: M3 Expressive Horizontal Floating Toolbar
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.height(FloatingToolbarDefaults.ContainerSize),
            expandedShadowElevation = 6.dp,
            collapsedShadowElevation = 3.dp,
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh
            )
        ) {
            // 1. Add content (+)
            IconButton(
                onClick = { showActionSheet = true },
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Add,
                    contentDescription = stringResource(R.string.toolbar_add_content),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }

            // 2. RSS-Feeds
            IconButton(
                onClick = onSelectFeeds,
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.RssFeed,
                    contentDescription = stringResource(R.string.toolbar_rss_feeds),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }

            // 3. App Settings (Gear with connected dot indicator)
            val connectedStateDesc = stringResource(R.string.main_a11y_connected_dot)
            IconButton(
                onClick = onOpenSettings,
                shapes = IconButtonDefaults.shapes(),
                modifier = Modifier
                    .size(48.dp)
                    .then(
                        if (isConnected) {
                            Modifier.semantics {
                                stateDescription = connectedStateDesc
                            }
                        } else {
                            Modifier
                        }
                    )
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.Outlined.Settings,
                        contentDescription = stringResource(R.string.toolbar_app_settings),
                        tint = if (isConnected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    )
                    if (isConnected) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .align(Alignment.TopEnd)
                                .clip(CircleShape)
                                .background(statusColors.synced)
                        )
                    }
                }
            }
        }

        // Right Element: Material 3 Expressive FAB
        val busyFabDescription = when {
            isSyncing -> stringResource(R.string.worker_sync_title)
            isSearchingOrConnecting -> stringResource(R.string.sync_status_checking_connection)
            else -> null
        }
        FloatingActionButton(
            onClick = {
                when {
                    isSyncing -> Unit
                    isSearchingOrConnecting -> onConnect()
                    isConnected -> onSync()
                    else -> onConnect()
                }
            },
            modifier = Modifier
                .size(60.dp)
                .then(
                    if (busyFabDescription != null) {
                        Modifier.clearAndSetSemantics {
                            contentDescription = busyFabDescription
                            role = androidx.compose.ui.semantics.Role.Button
                        }
                    } else if (isConnected && pendingUploadCount > 0) {
                        val pendingCd = stringResource(R.string.toolbar_sync_pending, pendingUploadCount)
                        Modifier.clearAndSetSemantics {
                            contentDescription = pendingCd
                            role = androidx.compose.ui.semantics.Role.Button
                        }
                    } else {
                        Modifier
                    }
                ),
            shape = RoundedCornerShape(fabCorner),
            interactionSource = fabInteractionSource,
            containerColor = fabBgColor,
            contentColor = fabContentColor,
            elevation = FloatingActionButtonDefaults.elevation(
                defaultElevation = 6.dp,
                pressedElevation = 8.dp
            )
        ) {
            if (isSyncing) {
                CircularWavyProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    color = fabContentColor,
                    trackColor = fabContentColor.copy(alpha = 0.24f)
                )
            } else if (isSearchingOrConnecting) {
                LoadingIndicator(
                    modifier = Modifier.size(28.dp),
                    color = fabContentColor
                )
            } else if (isConnected && pendingUploadCount > 0) {
                BadgedBox(
                    badge = {
                        Badge {
                            Text(
                                text = "$pendingUploadCount",
                                style = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
                            )
                        }
                    }
                ) {
                    Icon(
                        imageVector = Icons.Default.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                }
            } else if (isConnected) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = stringResource(R.string.toolbar_synced_tap),
                    modifier = Modifier.size(24.dp)
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Wifi,
                    contentDescription = stringResource(R.string.toolbar_connect_crosspoint),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
    }

    // Material 3 Modal Bottom Sheet for Actions
    if (showActionSheet) {
        ModalBottomSheet(
            onDismissRequest = { showActionSheet = false },
            sheetState = rememberBottomSheetState(
                initialValue = SheetValue.Hidden,
                enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)
            ),
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            dragHandle = { BottomSheetDefaults.DragHandle() }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp)
                    .navigationBarsPadding()
            ) {
                Text(
                    text = stringResource(R.string.toolbar_sheet_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(bottom = 12.dp, start = 4.dp)
                )

                if (onAddClipboardUrl != null) {
                    val pasteSubtitle = if (clipboardHasClassifiedUrl) {
                        stringResource(R.string.toolbar_action_paste_url_detected)
                    } else {
                        stringResource(R.string.toolbar_action_paste_url_desc)
                    }
                    ActionSheetItem(
                        title = stringResource(R.string.toolbar_action_paste_url),
                        subtitle = pasteSubtitle,
                        icon = Icons.Default.ContentPaste,
                        iconContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = clipboard?.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                            val extracted = extractClipboardWebUrl(clipText)
                            showActionSheet = false
                            if (extracted != null) {
                                onAddClipboardUrl(extracted.first)
                            } else {
                                onAddUrl()
                            }
                        }
                    )
                }

                ActionSheetItem(
                    title = stringResource(R.string.toolbar_action_import_file),
                    subtitle = stringResource(R.string.toolbar_action_import_file_desc),
                    icon = Icons.Default.UploadFile,
                    iconContainerColor = MaterialTheme.colorScheme.primaryContainer,
                    iconTint = MaterialTheme.colorScheme.onPrimaryContainer,
                    onClick = {
                        showActionSheet = false
                        onPickFile()
                    }
                )

                ActionSheetItem(
                    title = stringResource(R.string.toolbar_action_add_url),
                    subtitle = stringResource(R.string.toolbar_action_add_url_desc),
                    icon = Icons.Default.Language,
                    iconContainerColor = MaterialTheme.colorScheme.secondaryContainer,
                    iconTint = MaterialTheme.colorScheme.onSecondaryContainer,
                    onClick = {
                        showActionSheet = false
                        onAddUrl()
                    }
                )

                ActionSheetItem(
                    title = stringResource(R.string.toolbar_action_add_note),
                    subtitle = stringResource(R.string.toolbar_action_add_note_desc),
                    icon = Icons.AutoMirrored.Filled.NoteAdd,
                    iconContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    iconTint = MaterialTheme.colorScheme.onTertiaryContainer,
                    onClick = {
                        showActionSheet = false
                        onAddNote()
                    }
                )

                if (onPickSleepScreenClick != null) {
                    ActionSheetItem(
                        title = stringResource(R.string.toolbar_action_send_sleepscreen),
                        subtitle = stringResource(R.string.toolbar_action_send_sleepscreen_desc),
                        icon = Icons.Default.Image,
                        iconContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        iconTint = MaterialTheme.colorScheme.onSurfaceVariant,
                        onClick = {
                            showActionSheet = false
                            onPickSleepScreenClick()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun ActionSheetItem(
    title: String,
    subtitle: String,
    icon: ImageVector,
    iconContainerColor: Color,
    iconTint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(iconContainerColor),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(24.dp)
            )
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
