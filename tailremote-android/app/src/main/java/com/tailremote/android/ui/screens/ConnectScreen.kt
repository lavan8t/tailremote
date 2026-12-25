package com.tailremote.android.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.TabletAndroid
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tailremote.android.data.DiscoveredHost
import com.tailremote.android.data.SavedHost

private class CodeSpacingTransformation : VisualTransformation {
    override fun filter(text: AnnotatedString): TransformedText {
        val raw = text.text
        val formatted = buildString {
            raw.forEachIndexed { i, c ->
                if (i > 0 && i % 4 == 0) append(' ')
                append(c)
            }
        }
        val mapping = object : OffsetMapping {
            override fun originalToTransformed(offset: Int): Int {
                val clamped = offset.coerceIn(0, raw.length)
                val spaces = if (clamped == 0) 0 else (clamped - 1) / 4
                return (clamped + spaces).coerceIn(0, formatted.length)
            }

            override fun transformedToOriginal(offset: Int): Int {
                val clamped = offset.coerceIn(0, formatted.length)
                var orig = 0
                for (i in 0 until clamped) {
                    if (formatted[i] != ' ') orig++
                }
                return orig.coerceIn(0, raw.length)
            }
        }
        return TransformedText(AnnotatedString(formatted), mapping)
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ConnectScreen(
    discoveredHosts: List<DiscoveredHost>,
    savedHosts: List<SavedHost>,
    isProbing: Boolean,
    onConnectInput: (code: String) -> Unit,
    onConnectDiscovered: (DiscoveredHost) -> Unit,
    onConnectSaved: (SavedHost) -> Unit,
    onRemoveSaved: (String) -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    var codeDigits by rememberSaveable { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val spacing = remember { CodeSpacingTransformation() }

    LaunchedEffect(Unit) {
        runCatching {
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 720.dp)
            .imePadding()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                runCatching {
                    focusRequester.requestFocus()
                    keyboard?.show()
                }
            }
            .padding(
                start = 24.dp,
                end = 24.dp,
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + 104.dp,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            BasicTextField(
                value = codeDigits,
                onValueChange = { next ->
                    codeDigits = next.filter { it.isDigit() }.take(12)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester),
                singleLine = true,
                enabled = !isProbing,
                textStyle = MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 28.sp,
                    letterSpacing = 1.5.sp,
                    textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onBackground,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                visualTransformation = spacing,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Number,
                    imeAction = ImeAction.Go,
                ),
                keyboardActions = KeyboardActions(
                    onGo = { if (codeDigits.length == 12 || codeDigits.length == 9) onConnectInput(codeDigits) }
                ),
                decorationBox = { inner ->
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (codeDigits.isEmpty()) {
                            Text(
                                text = "0000 0000 0000",
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Medium,
                                fontSize = 28.sp,
                                letterSpacing = 1.5.sp,
                                textAlign = TextAlign.Center,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f),
                            )
                        }
                        inner()
                    }
                },
            )
        }

        if (discoveredHosts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                val visible = discoveredHosts.take(4)
                visible.forEachIndexed { index, host ->
                    SegmentedListItem(
                        onClick = { onConnectDiscovered(host) },
                        enabled = !isProbing,
                        shapes = ListItemDefaults.segmentedShapes(index, visible.size),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        leadingContent = {
                            Icon(deviceIcon(host.deviceType, host.platform), contentDescription = null)
                        },
                        trailingContent = {
                            Icon(Icons.Rounded.ChevronRight, contentDescription = "Connect")
                        },
                        content = {
                            Text(host.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        if (savedHosts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                val visible = savedHosts.take(4)
                visible.forEachIndexed { index, host ->
                    SegmentedListItem(
                        onClick = { onConnectSaved(host) },
                        enabled = !isProbing,
                        shapes = ListItemDefaults.segmentedShapes(index, visible.size),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        leadingContent = {
                            Icon(deviceIcon(host.deviceType, host.platform), contentDescription = null)
                        },
                        supportingContent = {
                            Text(host.url, fontFamily = FontFamily.Monospace, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        trailingContent = {
                            IconButton(onClick = { onRemoveSaved(host.url) }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove")
                            }
                        },
                        content = {
                            Text(host.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
        }

        AnimatedVisibility(
            visible = isProbing,
            enter = fadeIn(MaterialTheme.motionScheme.fastEffectsSpec()),
            exit = fadeOut(MaterialTheme.motionScheme.fastEffectsSpec()),
        ) {
            LinearWavyProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
            )
        }
        Button(
            onClick = { onConnectInput(codeDigits) },
            enabled = (codeDigits.length == 12 || codeDigits.length == 9) && !isProbing,
            modifier = Modifier.fillMaxWidth().height(54.dp),
        ) {
            Text("Connect")
        }
    }
}

private fun deviceIcon(deviceType: String, platform: String) = when {
    deviceType.equals("phone", ignoreCase = true) || platform.equals("android", ignoreCase = true) ->
        Icons.Rounded.PhoneAndroid
    deviceType.equals("tablet", ignoreCase = true) -> Icons.Rounded.TabletAndroid
    deviceType.equals("tv", ignoreCase = true) -> Icons.Rounded.Tv
    deviceType.equals("desktop", ignoreCase = true) || deviceType.equals("laptop", ignoreCase = true) ->
        Icons.Rounded.Computer
    else -> Icons.Rounded.Devices
}
