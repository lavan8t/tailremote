@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package com.tailremote.ui.screens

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.SolidColor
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
import com.tailremote.data.SavedHost
import com.tailremote.ui.icons.TailRemoteIcons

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

@Composable
fun ConnectScreen(
    savedHosts: List<SavedHost>,
    onConnectCode: (String) -> Unit,
    onRemoveSaved: (String) -> Unit,
    contentPadding: PaddingValues,
    useRail: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var codeDigits by remember { mutableStateOf("") }
    val focusRequester = remember { FocusRequester() }
    val spacing = remember { CodeSpacingTransformation() }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .widthIn(max = 680.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                runCatching { focusRequester.requestFocus() }
            }
            .padding(
                start = 24.dp,
                end = 24.dp,
                top = contentPadding.calculateTopPadding() + 8.dp,
                bottom = contentPadding.calculateBottomPadding() + if (useRail) 32.dp else 104.dp,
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
                textStyle = MaterialTheme.typography.displaySmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 30.sp,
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
                    onGo = { if (codeDigits.length == 12 || codeDigits.length == 9) onConnectCode(codeDigits) }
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
                                fontSize = 30.sp,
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

        if (savedHosts.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                val visible = savedHosts.take(4)
                visible.forEachIndexed { index, host ->
                    SegmentedListItem(
                        onClick = { onConnectCode(host.code) },
                        shapes = ListItemDefaults.segmentedShapes(index, visible.size),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        supportingContent = {
                            Text(host.code, fontFamily = FontFamily.Monospace)
                        },
                        trailingContent = {
                            IconButton(onClick = { onRemoveSaved(host.code) }) {
                                Icon(TailRemoteIcons.Trash, contentDescription = "Remove", modifier = Modifier.size(18.dp))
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

        Button(
            onClick = { onConnectCode(codeDigits) },
            enabled = codeDigits.length == 12 || codeDigits.length == 9,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            Text("Connect")
        }
    }
}
