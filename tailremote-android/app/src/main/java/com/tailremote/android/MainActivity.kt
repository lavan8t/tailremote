package com.tailremote.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Monitor
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.WindowWidthSizeClass
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tailremote.android.host.TailRemoteHostService
import com.tailremote.android.ui.screens.ConnectScreen
import com.tailremote.android.ui.screens.HostScreen
import com.tailremote.android.ui.screens.OnboardingScreen
import com.tailremote.android.ui.screens.SettingsScreen
import com.tailremote.android.ui.screens.ViewerScreen
import com.tailremote.android.ui.theme.HapticStrength
import com.tailremote.android.ui.theme.TailRemoteTheme
import com.tailremote.android.ui.theme.rememberTailRemoteHaptics

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        handleIncomingIntent(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()
            val windowSizeClass = calculateWindowSizeClass(this)
            val hStrength = HapticStrength.STRONG

            TailRemoteTheme(
                hapticsEnabled = settings.hapticsEnabled,
                hapticsStrength = hStrength,
            ) {
                TailRemoteRoot(
                    viewModel = viewModel,
                    useRail = windowSizeClass.widthSizeClass != WindowWidthSizeClass.Compact,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val data = intent?.dataString ?: return
        if (data.contains("/T/", ignoreCase = true) || data.startsWith("tr://", ignoreCase = true)) {
            viewModel.connectToInput(data)
        }
    }
}

@OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@Composable
private fun TailRemoteRoot(
    viewModel: MainViewModel,
    useRail: Boolean,
) {
    val context = LocalContext.current
    val haptics = rememberTailRemoteHaptics()
    val initialized by viewModel.initialized.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val savedHosts by viewModel.savedHosts.collectAsState()
    val discoveredHosts by viewModel.discoveredHosts.collectAsState()
    val hostState by viewModel.hostState.collectAsState()
    val accessibilityEnabled by viewModel.accessibilityEnabled.collectAsState()
    val viewerState by viewModel.viewerState.collectAsState()
    val uiState by viewModel.uiState.collectAsState()

    // Default tab = Share (Host)
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val snackbarHostState = remember { SnackbarHostState() }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            haptics.confirm()
            TailRemoteHostService.start(context, result.data!!)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        mediaProjectionLauncher.launch(createEntireScreenCaptureIntent(context))
    }

    val requestStartHost: () -> Unit = {
        haptics.click()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            mediaProjectionLauncher.launch(createEntireScreenCaptureIntent(context))
        }
    }

    val requestStopHost: () -> Unit = {
        haptics.reject()
        TailRemoteHostService.stop(context)
    }

    LaunchedEffect(Unit) {
        viewModel.messages.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    val effectsSpec = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val fastEffectsSpec = MaterialTheme.motionScheme.fastEffectsSpec<Float>()

    if (!initialized) {
        Box(modifier = Modifier.fillMaxSize())
        return
    }

    if (!settings.onboardingDone) {
        OnboardingScreen(
            initialName = settings.deviceName,
            accessibilityEnabled = accessibilityEnabled,
            onFinish = { name -> viewModel.completeOnboarding(name) },
        )
        return
    }

    AnimatedContent(
        targetState = uiState.isViewerOpen,
        transitionSpec = {
            fadeIn(effectsSpec) togetherWith fadeOut(fastEffectsSpec)
        },
        label = "viewerTransition",
    ) { viewerOpen ->
        if (viewerOpen) {
            ViewerScreen(
                viewerClient = viewModel.viewerClient,
                viewerState = viewerState,
                pointerMode = settings.pointerMode,
                currentPreset = settings.viewerPreset,
                onSetPreset = viewModel::setStreamPreset,
                onSetPointerMode = viewModel::setPointerMode,
                onSyncClipboard = viewModel::syncClipboardToHost,
                onSendAndroidAction = viewModel::sendAndroidAction,
                onRetry = viewModel::retryLastConnect,
                onClose = {
                    haptics.click()
                    viewModel.closeViewer()
                },
            )
        } else {
            // Up arrow = Share (Host, default), Down arrow = Control (Connect), Settings
            val tabs = listOf(
                Triple("Share", Icons.Rounded.ArrowUpward, 0),
                Triple("Control", Icons.Rounded.ArrowDownward, 1),
                Triple("Settings", Icons.Rounded.Settings, 2),
            )

            Row(modifier = Modifier.fillMaxSize()) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                    ) {
                        tabs.forEach { (label, icon, index) ->
                            NavigationRailItem(
                                selected = selectedTab == index,
                                onClick = {
                                    if (selectedTab != index) {
                                        haptics.tick()
                                        selectedTab = index
                                    }
                                },
                                icon = { Icon(icon, contentDescription = label) },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                Box(modifier = Modifier.weight(1f).fillMaxSize()) {
                    val scrollBehavior = TopAppBarDefaults.enterAlwaysScrollBehavior()
                    LaunchedEffect(selectedTab) {
                        scrollBehavior.state.heightOffset = 0f
                    }
                    Scaffold(
                        modifier = Modifier
                            .fillMaxSize()
                            .nestedScroll(scrollBehavior.nestedScrollConnection),
                        containerColor = MaterialTheme.colorScheme.background,
                        topBar = {
                            TopAppBar(
                                scrollBehavior = scrollBehavior,
                                colors = TopAppBarDefaults.topAppBarColors(
                                    containerColor = MaterialTheme.colorScheme.background,
                                    scrolledContainerColor = MaterialTheme.colorScheme.background,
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
                                        ) {
                                            Text("LIVE")
                                        }
                                    }
                                },
                            )
                        },
                        snackbarHost = {
                            SnackbarHost(
                                hostState = snackbarHostState,
                                modifier = Modifier.padding(bottom = if (!useRail) 88.dp else 16.dp),
                            )
                        },
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            AnimatedContent(
                                targetState = selectedTab,
                                transitionSpec = {
                                    fadeIn(effectsSpec) togetherWith fadeOut(fastEffectsSpec)
                                },
                                label = "topLevelTransition",
                            ) { tab ->
                                when (tab) {
                                    0 -> HostScreen(
                                        hostState = hostState,
                                        accessibilityEnabled = accessibilityEnabled,
                                        onStartHost = requestStartHost,
                                        onStopHost = requestStopHost,
                                        onOpenAccessibilitySettings = {
                                            haptics.heavy()
                                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                        },
                                        onCopy = { label, value ->
                                            haptics.confirm()
                                            viewModel.copyToClipboard(label, value)
                                        },
                                        onShare = { code ->
                                            haptics.click()
                                            val send = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_TEXT, code)
                                            }
                                            context.startActivity(Intent.createChooser(send, "Share code"))
                                        },
                                        contentPadding = innerPadding,
                                    )
                                    1 -> ConnectScreen(
                                        discoveredHosts = discoveredHosts,
                                        savedHosts = savedHosts,
                                        isProbing = uiState.isProbing,
                                        onConnectInput = { code ->
                                            haptics.click()
                                            viewModel.connectToInput(code)
                                        },
                                        onConnectDiscovered = { host ->
                                            haptics.click()
                                            viewModel.connectToDiscovered(host)
                                        },
                                        onConnectSaved = { host ->
                                            haptics.click()
                                            viewModel.connectToSaved(host)
                                        },
                                        onRemoveSaved = { url ->
                                            haptics.reject()
                                            viewModel.removeSavedHost(url)
                                        },
                                        contentPadding = innerPadding,
                                    )
                                    else -> SettingsScreen(
                                        settings = settings,
                                        hostRunning = hostState.running,
                                        onUpdateHostConfig = viewModel::updateHostConfig,
                                        onSetPreset = {
                                            haptics.tick()
                                            viewModel.setStreamPreset(it)
                                        },
                                        onSetCodec = {
                                            haptics.tick()
                                            viewModel.setCodecPreference(it)
                                        },
                                        onSetAudio = {
                                            haptics.tick()
                                            viewModel.setViewerAudio(it)
                                        },
                                        onSetPointerMode = {
                                            haptics.tick()
                                            viewModel.setPointerMode(it)
                                        },
                                        onSetHaptics = { enabled, strength ->
                                            viewModel.setHaptics(enabled, strength)
                                            if (enabled) haptics.tick()
                                        },
                                        onUpdateDeviceName = viewModel::updateDeviceName,
                                        contentPadding = innerPadding,
                                    )
                                }
                            }
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = !useRail,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .safeDrawingPadding()
                            .padding(bottom = 16.dp),
                        enter = slideInVertically(MaterialTheme.motionScheme.defaultSpatialSpec()) { it / 2 } +
                            fadeIn(effectsSpec),
                        exit = slideOutVertically(MaterialTheme.motionScheme.fastSpatialSpec()) { it / 2 } +
                            fadeOut(fastEffectsSpec),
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
                                    onCheckedChange = {
                                        if (selectedTab != index) {
                                            haptics.tick()
                                            selectedTab = index
                                        }
                                    },
                                    shapes = ToggleButtonShapes(
                                        shape = CircleShape,
                                        pressedShape = CircleShape,
                                        checkedShape = CircleShape,
                                    ),
                                    colors = ToggleButtonDefaults.colors(
                                        containerColor = Color.Transparent,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        checkedContainerColor = MaterialTheme.colorScheme.secondary,
                                        checkedContentColor = MaterialTheme.colorScheme.onSecondary,
                                    ),
                                ) {
                                    Icon(
                                        icon,
                                        contentDescription = label,
                                        modifier = Modifier.size(22.dp),
                                    )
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
            onDismissRequest = {
                haptics.reject()
                viewModel.respondToIncomingAuth(req.requestId, false)
            },
            title = { Text("Allow connection?") },
            text = {
                Text(
                    text = "${req.source} wants to view and control this screen.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            dismissButton = {
                TextButton(onClick = {
                    haptics.reject()
                    viewModel.respondToIncomingAuth(req.requestId, false)
                }) { Text("Deny") }
            },
            confirmButton = {
                Button(onClick = {
                    haptics.confirm()
                    viewModel.respondToIncomingAuth(req.requestId, true)
                }) { Text("Allow") }
            },
        )
    }

    uiState.pendingAuth?.let { pending ->
        var tokenInput by remember(pending.baseUrl) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = viewModel::dismissAuthDialog,
            title = { Text("Enter token") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Token for ${pending.baseUrl}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Token") },
                        isError = pending.error != null,
                        supportingText = pending.error?.let { err -> { Text(err) } },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        colors = TextFieldDefaults.colors(
                            focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent,
                        ),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    haptics.click()
                    viewModel.dismissAuthDialog()
                }) { Text("Cancel") }
            },
            confirmButton = {
                Button(onClick = {
                    haptics.confirm()
                    viewModel.submitAuthToken(tokenInput)
                }) {
                    Text("Connect")
                }
            },
        )
    }

    uiState.pendingDisplaySelection?.let { sel ->
        AlertDialog(
            onDismissRequest = viewModel::dismissDisplaySelection,
            title = { Text("Select display") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap)) {
                    sel.status.displays.forEachIndexed { idx, display ->
                        SegmentedListItem(
                            onClick = {
                                haptics.click()
                                viewModel.selectDisplay(display)
                            },
                            shapes = ListItemDefaults.segmentedShapes(idx, sel.status.displays.size),
                            colors = ListItemDefaults.segmentedColors(),
                            leadingContent = { Icon(Icons.Rounded.Monitor, contentDescription = null) },
                            supportingContent = {
                                Text("${display.pixelWidth}×${display.pixelHeight} @ ${display.refreshRate} Hz")
                            },
                            content = { Text(display.name) },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    haptics.click()
                    viewModel.dismissDisplaySelection()
                }) { Text("Cancel") }
            },
        )
    }
}

private fun createEntireScreenCaptureIntent(context: Context): Intent {
    val mpm = context.getSystemService(MediaProjectionManager::class.java)
    // Android 14+ (API 34+): lock system prompt to "Entire screen" only (hides "Single app").
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
    } else {
        mpm.createScreenCaptureIntent()
    }
}
