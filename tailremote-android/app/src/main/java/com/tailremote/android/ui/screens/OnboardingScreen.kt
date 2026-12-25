package com.tailremote.android.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.ui.theme.rememberTailRemoteHaptics

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun OnboardingScreen(
    initialName: String,
    accessibilityEnabled: Boolean,
    onFinish: (name: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val haptics = rememberTailRemoteHaptics()
    var step by rememberSaveable { mutableIntStateOf(0) }
    var name by rememberSaveable {
        mutableStateOf(initialName.ifBlank { NetworkUtils.deviceDisplayName() })
    }
    var notificationsGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val notifLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = granted
    }

    val spatialOffset = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val effectsIn = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val effectsOut = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val rowColors = ListItemDefaults.segmentedColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
    )

    Column(
        modifier = modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .widthIn(max = 520.dp)
            .padding(horizontal = 24.dp, vertical = 32.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Spacer(Modifier.height(12.dp))

        AnimatedContent(
            targetState = step,
            transitionSpec = {
                val dir = if (targetState > initialState) 1 else -1
                (slideInHorizontally(spatialOffset) { it / 3 * dir } + fadeIn(effectsIn)) togetherWith
                    (slideOutHorizontally(spatialOffset) { -it / 3 * dir } + fadeOut(effectsOut))
            },
            label = "onboardingStep",
            modifier = Modifier.weight(1f),
        ) { s ->
            when (s) {
                0 -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "TailRemote",
                        style = MaterialTheme.typography.displayLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Choose a name so others know it is you when you connect.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(28.dp))
                    TextField(
                        value = name,
                        onValueChange = { name = it.take(40) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Your name") },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                        ),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Words,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(
                            onDone = {
                                if (name.isNotBlank()) {
                                    haptics.confirm()
                                    step = 1
                                }
                            }
                        ),
                    )
                }

                else -> Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "Permissions",
                        style = MaterialTheme.typography.displayMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Allow these so others can tap and control this screen when you share it.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(24.dp))
                    val showNotif = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    val totalRows = if (showNotif) 2 else 1
                    var idx = 0
                    Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                        if (showNotif) {
                            SegmentedListItem(
                                onClick = {
                                    if (!notificationsGranted) {
                                        haptics.click()
                                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                },
                                shapes = ListItemDefaults.segmentedShapes(idx++, totalRows),
                                colors = rowColors,
                                leadingContent = {
                                    Icon(
                                        if (notificationsGranted) Icons.Rounded.CheckCircle else Icons.Rounded.Notifications,
                                        contentDescription = null,
                                        tint = if (notificationsGranted) MaterialTheme.colorScheme.secondary
                                        else MaterialTheme.colorScheme.primary,
                                    )
                                },
                                trailingContent = {
                                    if (!notificationsGranted) {
                                        FilledTonalButton(onClick = {
                                            haptics.click()
                                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        }) {
                                            Text("Allow")
                                        }
                                    }
                                },
                                content = { Text("Notifications") },
                            )
                        }
                        SegmentedListItem(
                            onClick = {
                                if (!accessibilityEnabled) {
                                    haptics.heavy()
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                }
                            },
                            shapes = ListItemDefaults.segmentedShapes(idx, totalRows),
                            colors = rowColors,
                            leadingContent = {
                                Icon(
                                    if (accessibilityEnabled) Icons.Rounded.CheckCircle else Icons.Rounded.AccessibilityNew,
                                    contentDescription = null,
                                    tint = if (accessibilityEnabled) MaterialTheme.colorScheme.secondary
                                    else MaterialTheme.colorScheme.primary,
                                )
                            },
                            supportingContent = { Text("For remote taps and gestures") },
                            trailingContent = {
                                if (!accessibilityEnabled) {
                                    FilledTonalButton(onClick = {
                                        haptics.heavy()
                                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                    }) {
                                        Text("Allow")
                                    }
                                }
                            },
                            content = { Text("Remote touch") },
                        )
                    }
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (step == 0) {
                Button(
                    onClick = {
                        haptics.confirm()
                        step = 1
                    },
                    enabled = name.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("Continue")
                }
            } else {
                Button(
                    onClick = {
                        haptics.confirm()
                        onFinish(name.trim().ifBlank { NetworkUtils.deviceDisplayName() })
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Text("Get started")
                }
                TextButton(
                    onClick = {
                        haptics.click()
                        step = 0
                    }
                ) {
                    Text("Back")
                }
            }
        }
    }
}
