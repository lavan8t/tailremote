@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.tailremote.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailremote.data.AndroidRemoteAction
import com.tailremote.data.ViewerConnectionState
import com.tailremote.data.ViewerPhase
import com.tailremote.protocol.TailRemoteWireProtocol
import com.tailremote.ui.icons.TailRemoteIcons

@Composable
fun ViewerScreen(
    viewerState: ViewerConnectionState,
    frameBitmap: ImageBitmap?,
    onMouseButton: (isDown: Boolean, button: Int, x: Float, y: Float) -> Unit,
    onMouseMove: (x: Float, y: Float, isDragging: Boolean) -> Unit,
    onSendText: (String) -> Unit,
    onSendKey: (isDown: Boolean, code: String) -> Unit = { _, _ -> },
    onSendAction: (AndroidRemoteAction) -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var viewSize by remember { mutableStateOf(IntSize(1, 1)) }
    var showTextDialog by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }

    LaunchedEffect(showTextDialog) {
        if (!showTextDialog) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { evt ->
                if (showTextDialog) {
                    if (evt.type == KeyEventType.KeyDown && evt.key == Key.Escape) {
                        showTextDialog = false
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (evt.type == KeyEventType.KeyDown && evt.isCtrlPressed && evt.key == Key.K) {
                    showTextDialog = true
                    return@onPreviewKeyEvent true
                }
                if (evt.type == KeyEventType.KeyDown && evt.key == Key.Escape) {
                    onClose()
                    return@onPreviewKeyEvent true
                }
                val code = when (evt.key) {
                    Key.Enter -> "Enter"
                    Key.Backspace -> "Backspace"
                    Key.Tab -> "Tab"
                    Key.Spacebar -> "Space"
                    Key.DirectionUp -> "ArrowUp"
                    Key.DirectionDown -> "ArrowDown"
                    Key.DirectionLeft -> "ArrowLeft"
                    Key.DirectionRight -> "ArrowRight"
                    else -> null
                }
                if (code != null && (evt.type == KeyEventType.KeyDown || evt.type == KeyEventType.KeyUp)) {
                    onSendKey(evt.type == KeyEventType.KeyDown, code)
                    return@onPreviewKeyEvent true
                }
                false
            },
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .onSizeChanged { viewSize = it }
                .pointerInput(frameBitmap?.width, frameBitmap?.height) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val rect = computeFitRect(
                            viewSize.width.toFloat(),
                            viewSize.height.toFloat(),
                            (frameBitmap?.width ?: viewSize.width).toFloat(),
                            (frameBitmap?.height ?: viewSize.height).toFloat(),
                        )
                        fun mapX(px: Float) = ((px - rect.x) / rect.w).coerceIn(0f, 1f)
                        fun mapY(py: Float) = ((py - rect.y) / rect.h).coerceIn(0f, 1f)

                        var nx = mapX(down.position.x)
                        var ny = mapY(down.position.y)
                        onMouseButton(true, TailRemoteWireProtocol.BUTTON_LEFT, nx, ny)
                        while (true) {
                            val event = awaitPointerEvent()
                            val active = event.changes.filter { it.pressed }
                            if (active.isEmpty()) break
                            val c = active.first()
                            nx = mapX(c.position.x)
                            ny = mapY(c.position.y)
                            onMouseMove(nx, ny, true)
                            c.consume()
                        }
                        onMouseButton(false, TailRemoteWireProtocol.BUTTON_LEFT, nx, ny)
                    }
                },
        ) {
            val bmp = frameBitmap
            if (bmp != null) {
                val rect = computeFitRect(size.width, size.height, bmp.width.toFloat(), bmp.height.toFloat())
                drawImage(
                    image = bmp,
                    dstOffset = IntOffset(rect.x.toInt(), rect.y.toInt()),
                    dstSize = IntSize(rect.w.toInt(), rect.h.toInt()),
                )
            }
        }

        AnimatedVisibility(
            visible = viewerState.phase == ViewerPhase.CONNECTED,
            modifier = Modifier.align(Alignment.TopEnd).padding(16.dp),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.6f)) {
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
            Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularWavyProgressIndicator()
                    Text(
                        text = if (viewerState.attempt > 1) "Retrying (${viewerState.attempt})…" else "Connecting…",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(onClick = onClose) { Text("Cancel") }
                }
            }
        }

        AnimatedVisibility(
            visible = viewerState.phase == ViewerPhase.ERROR || viewerState.phase == ViewerPhase.DISCONNECTED,
            modifier = Modifier.align(Alignment.Center).padding(24.dp),
            enter = fadeIn(MaterialTheme.motionScheme.defaultEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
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
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = onClose) { Text("Close") }
                        Button(onClick = onRetry) {
                            Icon(TailRemoteIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Retry")
                        }
                    }
                }
            }
        }

        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                toolbarContentColor = MaterialTheme.colorScheme.onSurface,
            ),
            floatingActionButton = {
                FloatingToolbarDefaults.VibrantFloatingActionButton(onClick = onClose) {
                    Icon(TailRemoteIcons.Close, contentDescription = "Close", modifier = Modifier.size(20.dp))
                }
            },
        ) {
            IconButton(onClick = { showTextDialog = true }) {
                Icon(TailRemoteIcons.Keyboard, contentDescription = "Type", modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = { onSendAction(AndroidRemoteAction.BACK) }) {
                Icon(TailRemoteIcons.ArrowBack, contentDescription = "Back", modifier = Modifier.size(20.dp))
            }
            IconButton(onClick = { onSendAction(AndroidRemoteAction.HOME) }) {
                Icon(TailRemoteIcons.Home, contentDescription = "Home", modifier = Modifier.size(20.dp))
            }
        }
    }

    if (showTextDialog) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text("Send text") },
            text = {
                TextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = TextFieldDefaults.colors(
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
            },
            dismissButton = { TextButton(onClick = { showTextDialog = false }) { Text("Cancel") } },
            confirmButton = {
                Button(onClick = {
                    if (text.isNotEmpty()) onSendText(text)
                    showTextDialog = false
                }) { Text("Send") }
            },
        )
    }
}

private data class FitRect(val x: Float, val y: Float, val w: Float, val h: Float)

private fun computeFitRect(cw: Float, ch: Float, iw: Float, ih: Float): FitRect {
    if (cw <= 0f || ch <= 0f || iw <= 0f || ih <= 0f) return FitRect(0f, 0f, cw, ch)
    val scale = minOf(cw / iw, ch / ih)
    val w = iw * scale
    val h = ih * scale
    return FitRect((cw - w) / 2f, (ch - h) / 2f, w, h)
}
