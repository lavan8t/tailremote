package com.tailremote.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailremote.android.host.HostRuntimeState
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun HostScreen(
    hostState: HostRuntimeState,
    accessibilityEnabled: Boolean,
    onStartHost: () -> Unit,
    onStopHost: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onCopy: (label: String, value: String) -> Unit,
    onShare: (code: String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 720.dp)
            .padding(
                start = 24.dp,
                end = 24.dp,
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 104.dp,
            ),
        verticalArrangement = Arrangement.Bottom,
    ) {
        // Only show permission prompt when action is actually needed
        if (!accessibilityEnabled) {
            SegmentedListItem(
                onClick = onOpenAccessibilitySettings,
                shapes = ListItemDefaults.segmentedShapes(0, 1),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainer,
                ),
                leadingContent = {
                    Icon(
                        imageVector = Icons.Rounded.AccessibilityNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                },
                supportingContent = { Text("Needed for taps and gestures.") },
                trailingContent = {
                    FilledTonalButton(onClick = onOpenAccessibilitySettings) {
                        Text("Allow")
                    }
                },
                content = { Text("Allow remote touch") },
            )
            Spacer(Modifier.height(24.dp))
        }

        AnimatedVisibility(
            visible = hostState.running && hostState.internetLink.isNotBlank(),
            enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) +
                fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            val shareCode = hostState.internetLink
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onCopy("code", shareCode) }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = shareCode,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 24.sp,
                    letterSpacing = 1.sp,
                    maxLines = 1,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                    IconButton(onClick = { onShare(shareCode) }) {
                        Icon(Icons.Rounded.Share, contentDescription = "Share code")
                    }
                    FilledTonalIconButton(onClick = { onCopy("code", shareCode) }) {
                        Icon(Icons.Rounded.ContentCopy, contentDescription = "Copy code")
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        Text(
            text = if (hostState.running) "Sharing" else "Share this screen",
            style = MaterialTheme.typography.displayMedium,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = if (hostState.running) {
                if (hostState.activeSessions > 0) {
                    val bps = String.format(Locale.US, "%.1f", hostState.activeBitrateMbps)
                    val res = if (hostState.captureWidth > 0) "${hostState.captureWidth}×${hostState.captureHeight} · " else ""
                    "${hostState.activeCodec} · $res$bps Mbps"
                } else {
                    "Give this code to the person helping you."
                }
            } else {
                "Tap below to get a code."
            },
            style = if (hostState.running && hostState.activeSessions > 0) {
                MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
            } else {
                MaterialTheme.typography.bodyLarge
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        hostState.error?.let { err ->
            Spacer(Modifier.height(8.dp))
            Text(
                text = err,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        Spacer(Modifier.height(20.dp))

        if (hostState.running) {
            Button(
                onClick = onStopHost,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
            ) {
                Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Stop sharing")
            }
        } else {
            Button(
                onClick = onStartHost,
                modifier = Modifier.fillMaxWidth().height(54.dp),
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Start sharing")
            }
        }
    }
}
