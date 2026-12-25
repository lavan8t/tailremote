@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package com.tailremote

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import com.compose.sdl.nativeComposeWindow
import com.tailremote.data.SavedHost
import com.tailremote.network.RelayCode
import com.tailremote.platform.LinuxClipboard
import com.tailremote.platform.LinuxHostService
import com.tailremote.platform.LinuxStore
import com.tailremote.platform.LinuxViewerClient
import com.tailremote.ui.icons.TailRemoteIcons
import com.tailremote.ui.screens.ConnectScreen
import com.tailremote.ui.screens.HostScreen
import com.tailremote.ui.screens.OnboardingScreen
import com.tailremote.ui.screens.SettingsScreen
import com.tailremote.ui.screens.ViewerScreen
import com.tailremote.ui.theme.TailRemoteTheme
import kotlinx.coroutines.launch

fun main() = nativeComposeWindow(title = "TailRemote") {
    TailRemoteTheme {
        TailRemoteDesktopApp()
    }
}

@Composable
private fun TailRemoteDesktopApp() {
    var settings by remember { mutableStateOf(LinuxStore.loadSettings()) }
    var savedHosts by remember { mutableStateOf(LinuxStore.loadSavedHosts()) }
    var selectedTab by remember { mutableIntStateOf(0) } // Default = Share
    var isViewerOpen by remember { mutableStateOf(false) }
    val hostService = remember { LinuxHostService() }
    val hostState by hostService.state.collectAsState()
    val viewerClient = remember { LinuxViewerClient() }
    val viewerState by viewerClient.state.collectAsState()
    val frameBitmap by viewerClient.frameBitmap.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val rootFocus = remember { FocusRequester() }

    LaunchedEffect(isViewerOpen, settings.onboardingDone) {
        if (!isViewerOpen && settings.onboardingDone) {
            runCatching { rootFocus.requestFocus() }
        }
    }

    if (!settings.onboardingDone) {
        OnboardingScreen(
            initialName = settings.deviceName,
            onFinish = { name ->
                val updated = settings.copy(deviceName = name, onboardingDone = true)
                settings = updated
                LinuxStore.saveSettings(updated)
            },
        )
        return
    }

    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fastEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()

    Box(
        modifier = Modifier
            .fillMaxSize()
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { evt ->
                if (evt.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val pending = hostState.pendingAuthRequest
                if (pending != null) {
                    return@onPreviewKeyEvent when (evt.key) {
                        Key.Enter -> { hostService.respondToAuth(pending.requestId, true); true }
                        Key.Escape -> { hostService.respondToAuth(pending.requestId, false); true }
                        else -> false
                    }
                }
                if (isViewerOpen) return@onPreviewKeyEvent false

                if (evt.isCtrlPressed) {
                    when (evt.key) {
                        Key.One -> { selectedTab = 0; return@onPreviewKeyEvent true }
                        Key.Two -> { selectedTab = 1; return@onPreviewKeyEvent true }
                        Key.Three -> { selectedTab = 2; return@onPreviewKeyEvent true }
                        Key.Tab -> {
                            selectedTab = if (evt.isShiftPressed) (selectedTab + 2) % 3 else (selectedTab + 1) % 3
                            return@onPreviewKeyEvent true
                        }
                        Key.C -> {
                            if (selectedTab == 0 && hostState.running && hostState.shareCode.isNotBlank()) {
                                LinuxClipboard.copy(hostState.shareCode)
                                scope.launch { snackbar.showSnackbar("Copied code") }
                                return@onPreviewKeyEvent true
                            }
                        }
                        else -> Unit
                    }
                }
                false
            },
    ) {
        AnimatedContent(
            targetState = isViewerOpen,
            transitionSpec = { fadeIn(effectsSpec) togetherWith fadeOut(fastEffectsSpec) },
            label = "viewerTransition",
        ) { viewerOpen ->
            if (viewerOpen) {
                ViewerScreen(
                    viewerState = viewerState,
                    frameBitmap = frameBitmap,
                    onMouseButton = viewerClient::sendMouseButton,
                    onMouseMove = viewerClient::sendMouseMove,
                    onSendText = viewerClient::sendText,
                    onSendKey = viewerClient::sendKey,
                    onSendAction = viewerClient::sendAction,
                    onRetry = viewerClient::retry,
                    onClose = {
                        viewerClient.disconnect()
                        isViewerOpen = false
                    },
                )
            } else {
                val tabs = listOf(
                    Triple("Share", TailRemoteIcons.ArrowUp, 0),
                    Triple("Control", TailRemoteIcons.ArrowDown, 1),
                    Triple("Settings", TailRemoteIcons.Settings, 2),
                )
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val useRail = maxWidth >= 600.dp
                    Row(modifier = Modifier.fillMaxSize()) {
                        if (useRail) {
                            NavigationRail(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                            ) {
                                Spacer(Modifier.size(16.dp))
                                tabs.take(2).forEach { (label, icon, index) ->
                                    NavigationRailItem(
                                        selected = selectedTab == index,
                                        onClick = { if (selectedTab != index) selectedTab = index },
                                        icon = { Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp)) },
                                        label = { Text(label) },
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                val settingsTab = tabs[2]
                                NavigationRailItem(
                                    selected = selectedTab == settingsTab.third,
                                    onClick = { if (selectedTab != settingsTab.third) selectedTab = settingsTab.third },
                                    icon = { Icon(settingsTab.second, contentDescription = settingsTab.first, modifier = Modifier.size(20.dp)) },
                                    label = { Text(settingsTab.first) },
                                )
                                Spacer(Modifier.size(12.dp))
                            }
                        }

                        Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                            Scaffold(
                                containerColor = MaterialTheme.colorScheme.background,
                                topBar = {
                                    TopAppBar(
                                        colors = TopAppBarDefaults.topAppBarColors(
                                            containerColor = MaterialTheme.colorScheme.background,
                                            titleContentColor = MaterialTheme.colorScheme.onBackground,
                                        ),
                                        title = {
                                            Text(
                                                text = when (selectedTab) {
                                                    0 -> "Share"
                                                    1 -> "Control"
                                                    else -> "Settings"
                                                },
                                                style = MaterialTheme.typography.titleLarge,
                                            )
                                        },
                                        actions = {
                                            if (selectedTab == 0 && hostState.running) {
                                                Badge(
                                                    containerColor = MaterialTheme.colorScheme.primary,
                                                    contentColor = MaterialTheme.colorScheme.onPrimary,
                                                    modifier = Modifier.padding(end = 16.dp),
                                                ) { Text("LIVE") }
                                            }
                                        },
                                    )
                                },
                                snackbarHost = {
                                    SnackbarHost(
                                        snackbar,
                                        modifier = Modifier.padding(bottom = if (useRail) 16.dp else 88.dp),
                                    )
                                },
                            ) { innerPadding ->
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.TopCenter,
                                ) {
                                    AnimatedContent(
                                        targetState = selectedTab,
                                        transitionSpec = { fadeIn(effectsSpec) togetherWith fadeOut(fastEffectsSpec) },
                                        label = "tabTransition",
                                    ) { tab ->
                                        when (tab) {
                                            0 -> HostScreen(
                                                hostState = hostState,
                                                onStartHost = { hostService.start(settings) },
                                                onStopHost = { hostService.stop() },
                                                onCopyCode = { code ->
                                                    LinuxClipboard.copy(code)
                                                    scope.launch { snackbar.showSnackbar("Copied code") }
                                                },
                                                contentPadding = innerPadding,
                                                useRail = useRail,
                                            )
                                            1 -> ConnectScreen(
                                                savedHosts = savedHosts,
                                                onConnectCode = { raw ->
                                                    val digits = RelayCode.normalizeDigits(raw)
                                                    if (digits != null) {
                                                        val formatted = RelayCode.format(digits)
                                                        val entry = SavedHost(id = digits, name = "Last session", code = formatted)
                                                        savedHosts = (listOf(entry) + savedHosts.filterNot { it.id == digits }).take(10)
                                                        LinuxStore.saveSavedHosts(savedHosts)
                                                        isViewerOpen = true
                                                        viewerClient.connect(formatted, settings)
                                                    } else {
                                                        scope.launch { snackbar.showSnackbar("Enter a 12-digit code") }
                                                    }
                                                },
                                                onRemoveSaved = { code ->
                                                    savedHosts = savedHosts.filterNot { it.code == code }
                                                    LinuxStore.saveSavedHosts(savedHosts)
                                                },
                                                contentPadding = innerPadding,
                                                useRail = useRail,
                                            )
                                            else -> SettingsScreen(
                                                settings = settings,
                                                hostRunning = hostState.running,
                                                onUpdateSettings = { next ->
                                                    settings = next
                                                    LinuxStore.saveSettings(next)
                                                },
                                                contentPadding = innerPadding,
                                            )
                                        }
                                    }
                                }
                            }

                            androidx.compose.animation.AnimatedVisibility(
                                visible = !useRail,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
                                enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } + fadeIn(effectsSpec),
                                exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 2 } + fadeOut(fastEffectsSpec),
                            ) {
                                HorizontalFloatingToolbar(
                                    expanded = true,
                                    colors = FloatingToolbarDefaults.standardFloatingToolbarColors(
                                        toolbarContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                                        toolbarContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                    ),
                                ) {
                                    tabs.forEach { (label, icon, index) ->
                                        val selected = selectedTab == index
                                        ToggleButton(
                                            checked = selected,
                                            onCheckedChange = { if (selectedTab != index) selectedTab = index },
                                            shapes = ToggleButtonShapes(CircleShape, CircleShape, CircleShape),
                                            colors = ToggleButtonDefaults.toggleButtonColors(
                                                containerColor = Color.Transparent,
                                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                                checkedContainerColor = MaterialTheme.colorScheme.secondary,
                                                checkedContentColor = MaterialTheme.colorScheme.onSecondary,
                                            ),
                                        ) {
                                            Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    hostState.pendingAuthRequest?.let { req ->
        AlertDialog(
            onDismissRequest = { hostService.respondToAuth(req.requestId, false) },
            title = { Text("Allow connection?") },
            text = {
                Text(
                    text = "${req.source} wants to view and control this screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(onClick = { hostService.respondToAuth(req.requestId, false) }) {
                    Text("Deny")
                }
            },
            confirmButton = {
                Button(onClick = { hostService.respondToAuth(req.requestId, true) }) {
                    Text("Allow")
                }
            },
        )
    }
}
