package com.crosssend.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Inventory2
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.crosssend.app.R
import com.crosssend.app.data.model.SyncStatus
import com.crosssend.app.ui.theme.LocalStatusColors

private data class StatusBadgeStyle(
    val containerColor: Color,
    val contentColor: Color,
    val icon: ImageVector?,
    val iconContentDescription: String?,
    val label: String
)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DocumentStatusBadge(
    syncStatus: SyncStatus,
    modifier: Modifier = Modifier,
    uploadProgress: Float? = null,
    compact: Boolean = false,
    onRetry: (() -> Unit)? = null
) {
    val statusColors = LocalStatusColors.current

    val style = when (syncStatus) {
        SyncStatus.PROCESSING -> StatusBadgeStyle(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            icon = null,
            iconContentDescription = null,
            label = stringResource(
                if (compact) R.string.card_cover_status_processing else R.string.card_status_processing
            )
        )
        SyncStatus.SYNCED -> StatusBadgeStyle(
            containerColor = statusColors.syncedContainer,
            contentColor = statusColors.onSyncedContainer,
            icon = Icons.Default.Check,
            iconContentDescription = null,
            label = stringResource(
                if (compact) R.string.card_cover_status_synced else R.string.card_status_synced
            )
        )
        SyncStatus.PENDING_UPLOAD -> {
            if (uploadProgress != null) {
                val pct = (uploadProgress * 100).toInt().coerceIn(0, 100)
                StatusBadgeStyle(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    icon = Icons.Default.CloudUpload,
                    iconContentDescription = null,
                    label = if (compact) {
                        "$pct%"
                    } else {
                        stringResource(R.string.card_status_uploading, pct)
                    }
                )
            } else {
                StatusBadgeStyle(
                    containerColor = statusColors.pendingContainer,
                    contentColor = statusColors.onPendingContainer,
                    icon = Icons.Default.CloudUpload,
                    iconContentDescription = null,
                    label = stringResource(
                        if (compact) R.string.card_cover_status_pending else R.string.card_status_pending
                    )
                )
            }
        }
        SyncStatus.FAILED -> StatusBadgeStyle(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            icon = if (onRetry != null) Icons.Default.Refresh else Icons.Default.Error,
            iconContentDescription = if (onRetry != null) stringResource(R.string.main_action_retry) else null,
            label = stringResource(R.string.card_status_failed)
        )
        SyncStatus.PENDING_DELETE -> StatusBadgeStyle(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            icon = null,
            iconContentDescription = null,
            label = stringResource(
                if (compact) R.string.card_cover_status_deleting else R.string.card_status_deleting
            )
        )
        SyncStatus.ARCHIVED -> StatusBadgeStyle(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            icon = Icons.Outlined.Inventory2,
            iconContentDescription = null,
            label = stringResource(R.string.card_status_archived)
        )
    }

    val canRetry = syncStatus == SyncStatus.FAILED && onRetry != null
    val pillSurface = @Composable {
        Surface(
            modifier = if (canRetry) Modifier else modifier,
            shape = CircleShape,
            tonalElevation = 1.dp,
            color = style.containerColor,
            contentColor = style.contentColor
        ) {
            Row(
                modifier = Modifier.padding(
                    horizontal = if (compact) 8.dp else 10.dp,
                    vertical = 4.dp
                ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (syncStatus == SyncStatus.PROCESSING) {
                    CircularWavyProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        color = style.contentColor
                    )
                } else if (style.icon != null) {
                    Icon(
                        imageVector = style.icon,
                        contentDescription = style.iconContentDescription,
                        modifier = Modifier.size(14.dp)
                    )
                }
                Text(
                    text = style.label,
                    style = (if (compact) MaterialTheme.typography.labelSmall else MaterialTheme.typography.labelMedium)
                        .copy(fontFeatureSettings = "tnum"),
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }

    if (canRetry) {
        Box(
            modifier = modifier
                .minimumInteractiveComponentSize()
                .clip(CircleShape)
                .clickable(onClick = onRetry),
            contentAlignment = Alignment.Center
        ) {
            pillSurface()
        }
        return
    }

    pillSurface()
}
