@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package com.tailremote.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tailremote.data.AppSettings
import com.tailremote.data.CodecPreference
import com.tailremote.data.HostResolution
import com.tailremote.data.PointerMode
import com.tailremote.data.StreamPreset
import com.tailremote.generated.resources.Res
import com.tailremote.generated.resources.tailremote_icon
import com.tailremote.ui.icons.TailRemoteIcons
import com.tailremote.ui.theme.NothingSwitch
import org.jetbrains.compose.resources.painterResource

@Composable
fun SettingsScreen(
    settings: AppSettings,
    hostRunning: Boolean,
    onUpdateSettings: (AppSettings) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val rowColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    )
    var showAdvanced by remember { mutableStateOf(false) }
    var showNameDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 680.dp),
        contentPadding = PaddingValues(
            start = 24.dp,
            end = 24.dp,
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 128.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Single merged settings group (no section titles)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                SegmentedListItem(
                    onClick = { showNameDialog = true },
                    shapes = ListItemDefaults.segmentedShapes(0, 2),
                    colors = rowColors,
                    leadingContent = { Icon(TailRemoteIcons.Person, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    supportingContent = { Text(settings.deviceName.ifBlank { "Linux" }) },
                    trailingContent = { Icon(TailRemoteIcons.Edit, contentDescription = "Edit name", modifier = Modifier.size(18.dp)) },
                    content = { Text("Your name") },
                )
                SegmentedListItem(
                    onClick = {},
                    shapes = ListItemDefaults.segmentedShapes(1, 2),
                    colors = rowColors,
                    content = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Quality", style = MaterialTheme.typography.labelLarge)
                            val presets = StreamPreset.entries
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                presets.forEachIndexed { index, preset ->
                                    SegmentedButton(
                                        selected = settings.viewerPreset == preset,
                                        onClick = { onUpdateSettings(settings.copy(viewerPreset = preset)) },
                                        shape = SegmentedButtonDefaults.itemShape(index, presets.size),
                                    ) { Text(preset.label) }
                                }
                            }

                            Text("Pointer", style = MaterialTheme.typography.labelLarge)
                            val modes = PointerMode.entries
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                modes.forEachIndexed { index, mode ->
                                    SegmentedButton(
                                        selected = settings.pointerMode == mode,
                                        onClick = { onUpdateSettings(settings.copy(pointerMode = mode)) },
                                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                                    ) { Text(mode.label) }
                                }
                            }
                        }
                    },
                )
            }
        }

        // Advanced (collapsed, no subtext)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                SegmentedListItem(
                    onClick = { showAdvanced = !showAdvanced },
                    shapes = ListItemDefaults.segmentedShapes(0, if (showAdvanced) 3 else 1),
                    colors = rowColors,
                    leadingContent = { Icon(TailRemoteIcons.Tune, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    trailingContent = {
                        Icon(
                            if (showAdvanced) TailRemoteIcons.ChevronUp else TailRemoteIcons.ChevronDown,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    content = { Text("Advanced") },
                )
                AnimatedVisibility(
                    visible = showAdvanced,
                    enter = expandVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) +
                        fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
                    exit = shrinkVertically(MaterialTheme.motionScheme.fastSpatialSpec()) +
                        fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        SegmentedListItem(
                            onClick = {},
                            shapes = ListItemDefaults.segmentedShapes(1, 3),
                            colors = rowColors,
                            content = {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("Host codec", style = MaterialTheme.typography.labelLarge)
                                    val codecs = CodecPreference.entries
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        codecs.forEachIndexed { i, c ->
                                            SegmentedButton(
                                                selected = settings.hostCodec == c,
                                                onClick = { onUpdateSettings(settings.copy(hostCodec = c)) },
                                                shape = SegmentedButtonDefaults.itemShape(i, codecs.size),
                                                enabled = !hostRunning,
                                            ) { Text(c.label) }
                                        }
                                    }

                                    Text("Resolution", style = MaterialTheme.typography.labelLarge)
                                    val resList = HostResolution.entries
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        resList.forEachIndexed { i, r ->
                                            SegmentedButton(
                                                selected = settings.hostResolution == r,
                                                onClick = { onUpdateSettings(settings.copy(hostResolution = r)) },
                                                shape = SegmentedButtonDefaults.itemShape(i, resList.size),
                                                enabled = !hostRunning,
                                            ) { Text(r.label) }
                                        }
                                    }

                                    Text("Viewer codec", style = MaterialTheme.typography.labelLarge)
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        codecs.forEachIndexed { i, c ->
                                            SegmentedButton(
                                                selected = settings.viewerCodec == c,
                                                onClick = { onUpdateSettings(settings.copy(viewerCodec = c)) },
                                                shape = SegmentedButtonDefaults.itemShape(i, codecs.size),
                                            ) { Text(c.label) }
                                        }
                                    }
                                }
                            },
                        )
                        SegmentedListItem(
                            onClick = {
                                if (!hostRunning) onUpdateSettings(settings.copy(adaptiveQuality = !settings.adaptiveQuality))
                            },
                            enabled = !hostRunning,
                            shapes = ListItemDefaults.segmentedShapes(2, 3),
                            colors = rowColors,
                            supportingContent = { Text("Lowers bitrate on weak networks") },
                            trailingContent = {
                                NothingSwitch(
                                    checked = settings.adaptiveQuality,
                                    onCheckedChange = { onUpdateSettings(settings.copy(adaptiveQuality = it)) },
                                    enabled = !hostRunning,
                                )
                            },
                            content = { Text("Adaptive quality") },
                        )
                    }
                }
            }
        }

        // Centered About footer (no section title)
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Image(
                    painter = painterResource(Res.drawable.tailremote_icon),
                    contentDescription = "TailRemote",
                    modifier = Modifier.size(44.dp).clip(CircleShape),
                )
                Text("TailRemote", style = MaterialTheme.typography.titleMedium)
                Text(
                    "v1.0.0",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (showNameDialog) {
        var nameInput by remember(settings.deviceName) { mutableStateOf(settings.deviceName) }
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text("Your name") },
            text = {
                TextField(
                    value = nameInput,
                    onValueChange = { nameInput = it.take(40) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
            },
            dismissButton = { TextButton(onClick = { showNameDialog = false }) { Text("Cancel") } },
            confirmButton = {
                Button(onClick = {
                    onUpdateSettings(settings.copy(deviceName = nameInput.trim().ifBlank { "Linux" }))
                    showNameDialog = false
                }) { Text("Save") }
            },
        )
    }
}
