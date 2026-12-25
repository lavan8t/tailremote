package com.tailremote.android.ui.screens

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.ui.platform.LocalView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.data.PointerMode
import com.tailremote.android.data.StreamPreset
import com.tailremote.android.protocol.TailRemoteWireProtocol
import com.tailremote.android.ui.theme.rememberTailRemoteHaptics
import com.tailremote.android.viewer.TailRemoteViewerClient
import com.tailremote.android.viewer.ViewerConnectionState
import com.tailremote.android.viewer.ViewerPhase
import kotlin.math.abs

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class,
)
@Composable
fun ViewerScreen(
    viewerClient: TailRemoteViewerClient,
    viewerState: ViewerConnectionState,
    pointerMode: PointerMode,
    currentPreset: StreamPreset,
    onSetPreset: (StreamPreset) -> Unit,
    onSetPointerMode: (PointerMode) -> Unit,
    onSyncClipboard: () -> Unit,
    onSendAndroidAction: (AndroidRemoteAction) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberTailRemoteHaptics()
    var viewSize by remember { mutableStateOf(IntSize(1, 1)) }
    var cursorX by remember { mutableFloatStateOf(0.5f) }
    var cursorY by remember { mutableFloatStateOf(0.5f) }
    var modifiers by remember { mutableIntStateOf(0) }
    var showControlsSheet by remember { mutableStateOf(false) }
    var showTextSheet by remember { mutableStateOf(false) }
    var textToSend by remember { mutableStateOf("") }

    DisposableEffect(viewerClient) {
        onDispose {
            viewerClient.attachSurface(null)
        }
    }

    val hostView = LocalView.current
    DisposableEffect(hostView) {
        val prev = hostView.keepScreenOn
        hostView.keepScreenOn = true
        onDispose { hostView.keepScreenOn = prev }
    }

    val videoAspect = remember(viewerState.videoWidth, viewerState.videoHeight) {
        if (viewerState.videoWidth > 0 && viewerState.videoHeight > 0) {
            viewerState.videoWidth.toFloat() / viewerState.videoHeight.toFloat()
        } else {
            16f / 9f
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .aspectRatio(videoAspect, matchHeightConstraintsFirst = false)
                .onSizeChanged { viewSize = it }
                .pointerInput(pointerMode, modifiers) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startTime = System.currentTimeMillis()
                        val w = viewSize.width.coerceAtLeast(1).toFloat()
                        val h = viewSize.height.coerceAtLeast(1).toFloat()
                        var lastX = down.position.x
                        var lastY = down.position.y
                        var moved = false

                        cursorX = if (pointerMode == PointerMode.DIRECT) (down.position.x / w).coerceIn(0f, 1f) else cursorX
                        cursorY = if (pointerMode == PointerMode.DIRECT) (down.position.y / h).coerceIn(0f, 1f) else cursorY

                        viewerClient.sendMouseButton(
                            isDown = true,
                            button = TailRemoteWireProtocol.BUTTON_LEFT,
                            x = cursorX,
                            y = cursorY,
                            modifiers = modifiers,
                        )

                        while (true) {
                            val event = awaitPointerEvent()
                            val activeChanges = event.changes.filter { it.pressed }
                            if (activeChanges.isEmpty()) break

                            if (activeChanges.size >= 2) {
                                val c0 = activeChanges[0]
                                val dy = (c0.position.y - c0.previousPosition.y)
                                val dx = (c0.position.x - c0.previousPosition.x)
                                viewerClient.sendWheel(-dx, -dy, cursorX, cursorY, modifiers)
                                activeChanges.forEach { it.consume() }
                                moved = true
                                continue
                            }

                            val change = activeChanges.first()
                            val dx = change.position.x - lastX
                            val dy = change.position.y - lastY
                            lastX = change.position.x
                            lastY = change.position.y
                            if (abs(dx) > 2f || abs(dy) > 2f) moved = true

                            if (pointerMode == PointerMode.DIRECT) {
                                cursorX = (change.position.x / w).coerceIn(0f, 1f)
                                cursorY = (change.position.y / h).coerceIn(0f, 1f)
                            } else {
                                cursorX = (cursorX + dx / w * 1.4f).coerceIn(0f, 1f)
                                cursorY = (cursorY + dy / h * 1.4f).coerceIn(0f, 1f)
                            }
                            viewerClient.sendMouseMove(cursorX, cursorY, modifiers, isDragging = true)
                            change.consume()
                        }

                        val heldMs = System.currentTimeMillis() - startTime
                        val button = if (!moved && heldMs >= 500L) {
                            haptics.heavy()
                            TailRemoteWireProtocol.BUTTON_RIGHT
                        } else {
                            TailRemoteWireProtocol.BUTTON_LEFT
                        }
                        viewerClient.sendMouseButton(
                            isDown = false,
                            button = button,
                            x = cursorX,
                            y = cursorY,
                            modifiers = modifiers,
                        )
                    }
                },
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            viewerClient.attachSurface(holder.surface)
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            viewerClient.attachSurface(holder.surface)
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            viewerClient.attachSurface(null)
                        }
                    })
                }
            },
        )

        AnimatedVisibility(
            visible = viewerState.phase == ViewerPhase.CONNECTED,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .safeDrawingPadding()
                .padding(12.dp),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.Black.copy(alpha = 0.55f),
            ) {
                Text(
                    text = if (viewerState.isLocalPath) "LOCAL" else "REMOTE",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = if (viewerState.isLocalPath) Color(0xFFB4F8C8) else Color(0xFFE0E0E0),
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }

        AnimatedVisibility(
            visible = viewerState.phase == ViewerPhase.CONNECTING,
            modifier = Modifier.align(Alignment.Center),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularWavyProgressIndicator()
                    Text(
                        text = if (viewerState.attempt > 1) {
                            "Retrying (${viewerState.attempt})…"
                        } else {
                            "Connecting…"
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(onClick = onClose) { Text("Cancel") }
                }
            }
        }

        AnimatedVisibility(
            visible = viewerState.phase == ViewerPhase.ERROR || viewerState.phase == ViewerPhase.DISCONNECTED,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(24.dp),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = if (viewerState.phase == ViewerPhase.ERROR) "Connection failed" else "Session ended",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    viewerState.error?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onClose) { Text("Close") }
                        Button(onClick = {
                            haptics.click()
                            onRetry()
                        }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Retry")
                        }
                    }
                }
            }
        }

        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .safeDrawingPadding()
                .padding(bottom = 16.dp),
            colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
            floatingActionButton = {
                FloatingToolbarDefaults.VibrantFloatingActionButton(onClick = onClose) {
                    Icon(Icons.Rounded.Close, contentDescription = "Disconnect")
                }
            },
        ) {
            IconButton(onClick = {
                haptics.click()
                showTextSheet = true
            }) {
                Icon(Icons.Rounded.Keyboard, contentDescription = "Keyboard & text input")
            }
            IconButton(onClick = {
                haptics.click()
                onSendAndroidAction(AndroidRemoteAction.BACK)
            }) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
            }
            IconButton(onClick = {
                haptics.click()
                onSendAndroidAction(AndroidRemoteAction.HOME)
            }) {
                Icon(Icons.Rounded.Home, contentDescription = "Home")
            }
            IconButton(onClick = {
                haptics.confirm()
                onSyncClipboard()
            }) {
                Icon(Icons.Rounded.ContentPaste, contentDescription = "Sync clipboard")
            }
            IconButton(onClick = {
                haptics.click()
                showControlsSheet = true
            }) {
                Icon(Icons.Rounded.Tune, contentDescription = "Controls")
            }
        }
    }

    if (showTextSheet) {
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        ModalBottomSheet(
            onDismissRequest = { showTextSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Keyboard & modifiers", style = MaterialTheme.typography.titleLarge)

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "Shift" to TailRemoteWireProtocol.MOD_SHIFT,
                        "Ctrl" to TailRemoteWireProtocol.MOD_CTRL,
                        "Alt" to TailRemoteWireProtocol.MOD_ALT,
                        "Meta" to TailRemoteWireProtocol.MOD_META,
                    ).forEach { (label, bit) ->
                        FilterChip(
                            selected = (modifiers and bit) != 0,
                            onClick = {
                                haptics.tick()
                                modifiers = modifiers xor bit
                            },
                            label = { Text(label) },
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextField(
                        value = textToSend,
                        onValueChange = { textToSend = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Type text to send") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                        ),
                    )
                    FilledTonalIconButton(
                        onClick = {
                            if (textToSend.isNotEmpty()) {
                                haptics.confirm()
                                viewerClient.sendText(textToSend)
                                textToSend = ""
                            }
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send text")
                    }
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Enter" to "Enter", "Backspace" to "Bksp", "Tab" to "Tab", "Escape" to "Esc")
                        .forEach { (code, label) ->
                            FilledTonalButton(onClick = { viewerClient.sendKeyTap(code, modifiers) }) {
                                Text(label)
                            }
                        }
                }

                Spacer(Modifier.padding(bottom = 16.dp))
            }
        }
    }

    if (showControlsSheet) {
        val sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)
        ModalBottomSheet(
            onDismissRequest = { showControlsSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("Remote controls", style = MaterialTheme.typography.titleLarge)
                if (viewerState.videoWidth > 0 && viewerState.videoHeight > 0) {
                    Text(
                        text = "${viewerState.hostName} • ${viewerState.videoWidth}×${viewerState.videoHeight}" +
                            (viewerState.sessionId?.let { " • #${it.take(6)}" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text("Stream quality", style = MaterialTheme.typography.labelLarge)
                val presets = StreamPreset.entries
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    presets.forEachIndexed { index, preset ->
                        SegmentedButton(
                            selected = currentPreset == preset,
                            onClick = { onSetPreset(preset) },
                            shape = SegmentedButtonDefaults.itemShape(index, presets.size),
                        ) {
                            Text(preset.label)
                        }
                    }
                }

                Text("Pointer mode", style = MaterialTheme.typography.labelLarge)
                val modes = PointerMode.entries
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = pointerMode == mode,
                            onClick = { onSetPointerMode(mode) },
                            shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                        ) {
                            Text(mode.label)
                        }
                    }
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceContainerHigh)

                Text("Android system actions", style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(onClick = { onSendAndroidAction(AndroidRemoteAction.BACK) }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Back")
                    }
                    FilledTonalButton(onClick = { onSendAndroidAction(AndroidRemoteAction.HOME) }) {
                        Icon(Icons.Rounded.Home, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Home")
                    }
                    FilledTonalButton(onClick = { onSendAndroidAction(AndroidRemoteAction.RECENTS) }) {
                        Icon(Icons.Rounded.Apps, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Recents")
                    }
                    FilledTonalButton(onClick = { onSendAndroidAction(AndroidRemoteAction.NOTIFICATIONS) }) {
                        Icon(Icons.Rounded.Notifications, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Shades")
                    }
                    FilledTonalButton(onClick = { onSendAndroidAction(AndroidRemoteAction.QUICK_SETTINGS) }) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Quick")
                    }
                    FilledTonalButton(onClick = {
                        haptics.heavy()
                        onSendAndroidAction(AndroidRemoteAction.LOCK)
                    }) {
                        Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Lock")
                    }
                    FilledTonalButton(onClick = {
                        haptics.heavy()
                        onSendAndroidAction(AndroidRemoteAction.POWER_DIALOG)
                    }) {
                        Icon(Icons.Rounded.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Power")
                    }
                }

                FilledTonalButton(
                    onClick = {
                        viewerClient.requestKeyframe()
                        showControlsSheet = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Request keyframe")
                }

                Spacer(Modifier.padding(bottom = 16.dp))
            }
        }
    }
}
