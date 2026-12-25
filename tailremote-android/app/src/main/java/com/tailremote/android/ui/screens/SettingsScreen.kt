package com.tailremote.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Vibration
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
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.tailremote.android.BuildConfig
import com.tailremote.android.R
import com.tailremote.android.data.AppSettings
import com.tailremote.android.data.CodecPreference
import com.tailremote.android.data.HostResolution
import com.tailremote.android.data.PointerMode
import com.tailremote.android.data.StreamPreset
import com.tailremote.android.ui.theme.HapticStrength
import com.tailremote.android.ui.theme.NothingSwitch
import com.tailremote.android.ui.theme.rememberTailRemoteHaptics

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    hostRunning: Boolean,
    onUpdateHostConfig: (
        port: Int,
        fps: Int,
        bitrateMbps: Int,
        advertiseMdns: Boolean,
        hostCodec: CodecPreference,
        hostResolution: HostResolution,
        adaptiveQuality: Boolean,
    ) -> Unit,
    onSetPreset: (StreamPreset) -> Unit,
    onSetCodec: (CodecPreference) -> Unit,
    onSetAudio: (Boolean) -> Unit,
    onSetPointerMode: (PointerMode) -> Unit,
    onSetHaptics: (enabled: Boolean, strength: String) -> Unit,
    onUpdateDeviceName: (String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberTailRemoteHaptics()
    val fpsOptions = listOf(15, 30, 60)
    val rowColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    )
    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var showNameDialog by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 720.dp),
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 128.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Single merged settings group (no section titles)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                SegmentedListItem(
                    onClick = {
                        haptics.click()
                        showNameDialog = true
                    },
                    shapes = ListItemDefaults.segmentedShapes(0, 4),
                    colors = rowColors,
                    leadingContent = { Icon(Icons.Rounded.Person, contentDescription = null) },
                    supportingContent = { Text(settings.deviceName.ifBlank { "Not set" }) },
                    trailingContent = { Icon(Icons.Rounded.Edit, contentDescription = "Edit name") },
                    content = { Text("Your name") },
                )
                SegmentedListItem(
                    shapes = ListItemDefaults.segmentedShapes(1, 4),
                    colors = rowColors,
                    content = {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Quality", style = MaterialTheme.typography.labelLarge)
                            val presets = StreamPreset.entries
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                presets.forEachIndexed { index, preset ->
                                    SegmentedButton(
                                        selected = settings.viewerPreset == preset,
                                        onClick = { onSetPreset(preset) },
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
                                        onClick = { onSetPointerMode(mode) },
                                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                                    ) { Text(mode.label) }
                                }
                            }
                        }
                    },
                )
                SegmentedListItem(
                    onClick = { onSetAudio(!settings.viewerAudio) },
                    shapes = ListItemDefaults.segmentedShapes(2, 4),
                    colors = rowColors,
                    leadingContent = { Icon(Icons.AutoMirrored.Rounded.VolumeUp, contentDescription = null) },
                    trailingContent = {
                        NothingSwitch(
                            checked = settings.viewerAudio,
                            onCheckedChange = onSetAudio,
                        )
                    },
                    content = { Text("Remote audio") },
                )
                SegmentedListItem(
                    onClick = { onSetHaptics(!settings.hapticsEnabled, HapticStrength.STRONG.name) },
                    shapes = ListItemDefaults.segmentedShapes(3, 4),
                    colors = rowColors,
                    leadingContent = { Icon(Icons.Rounded.Vibration, contentDescription = null) },
                    trailingContent = {
                        NothingSwitch(
                            checked = settings.hapticsEnabled,
                            onCheckedChange = { onSetHaptics(it, HapticStrength.STRONG.name) },
                        )
                    },
                    content = { Text("Haptics") },
                )
            }
        }

        // Advanced settings collapsed (no subtext)
        item {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                SegmentedListItem(
                    onClick = {
                        haptics.tick()
                        showAdvanced = !showAdvanced
                    },
                    shapes = ListItemDefaults.segmentedShapes(0, if (showAdvanced) 4 else 1),
                    colors = rowColors,
                    leadingContent = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                    trailingContent = {
                        Icon(
                            if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            contentDescription = if (showAdvanced) "Hide advanced" else "Show advanced",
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
                            shapes = ListItemDefaults.segmentedShapes(1, 4),
                            colors = rowColors,
                            content = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Host codec", style = MaterialTheme.typography.labelLarge)
                                    val codecs = CodecPreference.entries
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        codecs.forEachIndexed { index, codec ->
                                            SegmentedButton(
                                                selected = settings.hostCodec == codec,
                                                onClick = {
                                                    haptics.tick()
                                                    onUpdateHostConfig(
                                                        settings.hostPort,
                                                        settings.hostFps,
                                                        settings.hostBitrateMbps,
                                                        settings.advertiseMdns,
                                                        codec,
                                                        settings.hostResolution,
                                                        settings.adaptiveQuality,
                                                    )
                                                },
                                                shape = SegmentedButtonDefaults.itemShape(index, codecs.size),
                                                enabled = !hostRunning,
                                            ) { Text(codec.label) }
                                        }
                                    }

                                    Text("Host resolution", style = MaterialTheme.typography.labelLarge)
                                    val resolutions = HostResolution.entries
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        resolutions.forEachIndexed { index, res ->
                                            SegmentedButton(
                                                selected = settings.hostResolution == res,
                                                onClick = {
                                                    haptics.tick()
                                                    onUpdateHostConfig(
                                                        settings.hostPort,
                                                        settings.hostFps,
                                                        settings.hostBitrateMbps,
                                                        settings.advertiseMdns,
                                                        settings.hostCodec,
                                                        res,
                                                        settings.adaptiveQuality,
                                                    )
                                                },
                                                shape = SegmentedButtonDefaults.itemShape(index, resolutions.size),
                                                enabled = !hostRunning,
                                            ) { Text(res.label) }
                                        }
                                    }

                                    Text("Frame rate", style = MaterialTheme.typography.labelLarge)
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        fpsOptions.forEachIndexed { index, fps ->
                                            SegmentedButton(
                                                selected = settings.hostFps == fps,
                                                onClick = {
                                                    haptics.tick()
                                                    onUpdateHostConfig(
                                                        settings.hostPort,
                                                        fps,
                                                        settings.hostBitrateMbps,
                                                        settings.advertiseMdns,
                                                        settings.hostCodec,
                                                        settings.hostResolution,
                                                        settings.adaptiveQuality,
                                                    )
                                                },
                                                shape = SegmentedButtonDefaults.itemShape(index, fpsOptions.size),
                                                enabled = !hostRunning,
                                            ) { Text("$fps fps") }
                                        }
                                    }

                                    Text(
                                        "Max bitrate: ${settings.hostBitrateMbps} Mbps",
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                    Slider(
                                        value = settings.hostBitrateMbps.toFloat(),
                                        onValueChange = {
                                            val next = it.toInt()
                                            if (next != settings.hostBitrateMbps) haptics.tick()
                                            onUpdateHostConfig(
                                                settings.hostPort,
                                                settings.hostFps,
                                                next,
                                                settings.advertiseMdns,
                                                settings.hostCodec,
                                                settings.hostResolution,
                                                settings.adaptiveQuality,
                                            )
                                        },
                                        valueRange = 2f..30f,
                                        steps = 27,
                                        enabled = !hostRunning,
                                    )

                                    Text("Viewer codec", style = MaterialTheme.typography.labelLarge)
                                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                        codecs.forEachIndexed { index, codec ->
                                            SegmentedButton(
                                                selected = settings.viewerCodec == codec,
                                                onClick = { onSetCodec(codec) },
                                                shape = SegmentedButtonDefaults.itemShape(index, codecs.size),
                                            ) { Text(codec.label) }
                                        }
                                    }
                                }
                            },
                        )
                        SegmentedListItem(
                            onClick = {
                                if (!hostRunning) {
                                    haptics.tick()
                                    onUpdateHostConfig(
                                        settings.hostPort,
                                        settings.hostFps,
                                        settings.hostBitrateMbps,
                                        settings.advertiseMdns,
                                        settings.hostCodec,
                                        settings.hostResolution,
                                        !settings.adaptiveQuality,
                                    )
                                }
                            },
                            enabled = !hostRunning,
                            shapes = ListItemDefaults.segmentedShapes(2, 4),
                            colors = rowColors,
                            supportingContent = { Text("Lowers bitrate when packets drop") },
                            trailingContent = {
                                NothingSwitch(
                                    checked = settings.adaptiveQuality,
                                    onCheckedChange = {
                                        haptics.tick()
                                        onUpdateHostConfig(
                                            settings.hostPort,
                                            settings.hostFps,
                                            settings.hostBitrateMbps,
                                            settings.advertiseMdns,
                                            settings.hostCodec,
                                            settings.hostResolution,
                                            it,
                                        )
                                    },
                                    enabled = !hostRunning,
                                )
                            },
                            content = { Text("Adaptive quality") },
                        )
                        SegmentedListItem(
                            onClick = {
                                if (!hostRunning) {
                                    haptics.tick()
                                    onUpdateHostConfig(
                                        settings.hostPort,
                                        settings.hostFps,
                                        settings.hostBitrateMbps,
                                        !settings.advertiseMdns,
                                        settings.hostCodec,
                                        settings.hostResolution,
                                        settings.adaptiveQuality,
                                    )
                                }
                            },
                            enabled = !hostRunning,
                            shapes = ListItemDefaults.segmentedShapes(3, 4),
                            colors = rowColors,
                            supportingContent = { Text("Show on local Wi-Fi") },
                            trailingContent = {
                                NothingSwitch(
                                    checked = settings.advertiseMdns,
                                    onCheckedChange = {
                                        haptics.tick()
                                        onUpdateHostConfig(
                                            settings.hostPort,
                                            settings.hostFps,
                                            settings.hostBitrateMbps,
                                            it,
                                            settings.hostCodec,
                                            settings.hostResolution,
                                            settings.adaptiveQuality,
                                        )
                                    },
                                    enabled = !hostRunning,
                                )
                            },
                            content = { Text("Advertise via mDNS") },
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
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFECECE9)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_launcher_foreground),
                        contentDescription = "TailRemote icon",
                        modifier = Modifier.size(56.dp),
                    )
                }
                Text("TailRemote", style = MaterialTheme.typography.titleMedium)
                Text(
                    "v${BuildConfig.VERSION_NAME}",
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
            dismissButton = {
                TextButton(onClick = { showNameDialog = false }) { Text("Cancel") }
            },
            confirmButton = {
                Button(onClick = {
                    haptics.confirm()
                    onUpdateDeviceName(nameInput)
                    showNameDialog = false
                }) { Text("Save") }
            },
        )
    }
}
