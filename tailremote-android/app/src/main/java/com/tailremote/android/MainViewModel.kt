package com.tailremote.android

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.data.AppSettings
import com.tailremote.android.data.CodecPreference
import com.tailremote.android.data.DiscoveredHost
import com.tailremote.android.data.HostDisplay
import com.tailremote.android.data.HostResolution
import com.tailremote.android.data.HostStatusResponse
import com.tailremote.android.data.PointerMode
import com.tailremote.android.data.SavedHost
import com.tailremote.android.data.StreamPreset
import com.tailremote.android.host.HostRuntimeState
import com.tailremote.android.host.TailRemoteAccessibilityService
import com.tailremote.android.host.TailRemoteHostService
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.network.RelayLink
import com.tailremote.android.network.TailRemoteApiClient
import com.tailremote.android.network.TailRemoteApiException
import com.tailremote.android.network.TailRemoteNsdManager
import com.tailremote.android.viewer.TailRemoteViewerClient
import com.tailremote.android.viewer.ViewerConnectionState
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PendingHostAuth(
    val baseUrl: String,
    val error: String? = null,
)

data class PendingDisplaySelection(
    val baseUrl: String,
    val token: String,
    val status: HostStatusResponse,
)

data class MainUiState(
    val isProbing: Boolean = false,
    val pendingAuth: PendingHostAuth? = null,
    val pendingDisplaySelection: PendingDisplaySelection? = null,
    val isViewerOpen: Boolean = false,
    val localAddresses: List<Pair<String, Boolean>> = emptyList(),
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as TailRemoteApp
    private val prefs = app.preferencesStore
    private val apiClient = TailRemoteApiClient()
    private val nsdManager = TailRemoteNsdManager(application)
    val viewerClient = TailRemoteViewerClient(application, apiClient)

    val settings: StateFlow<AppSettings> = prefs.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val savedHosts: StateFlow<List<SavedHost>> = prefs.savedHosts
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val discoveredHosts: StateFlow<List<DiscoveredHost>> = nsdManager.discovered
    val hostState: StateFlow<HostRuntimeState> = TailRemoteHostService.state
    val accessibilityEnabled: StateFlow<Boolean> = TailRemoteAccessibilityService.isEnabled
    val viewerState: StateFlow<ViewerConnectionState> = viewerClient.state

    private val _uiState = MutableStateFlow(MainUiState(localAddresses = NetworkUtils.getLocalAddresses()))
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()
    private var lastConnectInput: Pair<String, String>? = null

    private val _initialized = MutableStateFlow(false)
    val initialized: StateFlow<Boolean> = _initialized.asStateFlow()

    init {
        viewModelScope.launch {
            prefs.ensureInitialized()
            _initialized.value = true
        }
        nsdManager.startDiscovery()
    }

    fun refreshDiscovery() {
        nsdManager.stopDiscovery()
        nsdManager.startDiscovery()
        _uiState.update { it.copy(localAddresses = NetworkUtils.getLocalAddresses()) }
        _messages.tryEmit("Scanning...")
    }

    fun completeOnboarding(name: String) {
        viewModelScope.launch {
            prefs.completeOnboarding(name.ifBlank { NetworkUtils.deviceDisplayName() })
        }
    }

    fun updateDeviceName(name: String) {
        viewModelScope.launch {
            prefs.updateDeviceName(name.ifBlank { NetworkUtils.deviceDisplayName() })
            _messages.tryEmit("Name updated")
        }
    }

    fun retryLastConnect() {
        val last = lastConnectInput ?: return
        connectToInput(last.first, last.second)
    }

    fun connectToInput(rawUrl: String, manualToken: String = "") {
        lastConnectInput = rawUrl to manualToken
        val relayLink = RelayLink.parse(rawUrl)
        if (relayLink != null) {
            viewModelScope.launch {
                val currentSettings = prefs.ensureInitialized()
                prefs.upsertSavedHost(
                    SavedHost(
                        id = relayLink.roomId,
                        name = "Last session",
                        url = relayLink.code,
                        platform = "android",
                        deviceType = "phone",
                        lastConnectedMs = System.currentTimeMillis(),
                    )
                )
                val callerName = currentSettings.deviceName.ifBlank { NetworkUtils.deviceDisplayName() }
                _uiState.update { it.copy(isViewerOpen = true) }
                viewerClient.connectViaRelay(
                    link = relayLink,
                    clientId = currentSettings.clientId,
                    callerName = callerName,
                    preset = currentSettings.viewerPreset,
                    codec = currentSettings.viewerCodec,
                    enableAudio = currentSettings.viewerAudio,
                ).onFailure { err ->
                    _messages.tryEmit(err.message ?: "Connection failed")
                }
            }
            return
        }
        val parsed = NetworkUtils.parseHostInput(rawUrl, manualToken)
        if (parsed == null) {
            _messages.tryEmit("Enter a 12-digit code")
            return
        }
        probeAndConnect(parsed.baseUrl, parsed.token)
    }

    fun connectToSaved(host: SavedHost) {
        if (RelayLink.parse(host.url) != null) {
            connectToInput(host.url)
        } else {
            probeAndConnect(host.url, host.token)
        }
    }

    fun connectToDiscovered(host: DiscoveredHost) {
        val matchingSaved = savedHosts.value.firstOrNull { it.url.equals(host.url, ignoreCase = true) }
        probeAndConnect(host.url, matchingSaved?.token.orEmpty())
    }

    fun submitAuthToken(token: String) {
        val pending = _uiState.value.pendingAuth ?: return
        val cleaned = token.trim()
        if (cleaned.isEmpty()) {
            _uiState.update { it.copy(pendingAuth = pending.copy(error = "Enter the host access token")) }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isProbing = true) }
            apiClient.authenticate(pending.baseUrl, cleaned)
                .onSuccess {
                    _uiState.update { it.copy(pendingAuth = null, isProbing = false) }
                    probeAndConnect(pending.baseUrl, cleaned)
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isProbing = false,
                            pendingAuth = pending.copy(error = err.message ?: "Invalid token"),
                        )
                    }
                }
        }
    }

    fun dismissAuthDialog() {
        _uiState.update { it.copy(pendingAuth = null) }
    }

    fun dismissDisplaySelection() {
        _uiState.update { it.copy(pendingDisplaySelection = null) }
    }

    fun selectDisplay(display: HostDisplay) {
        val sel = _uiState.value.pendingDisplaySelection ?: return
        _uiState.update { it.copy(pendingDisplaySelection = null) }
        startViewerSession(sel.baseUrl, sel.token, sel.status, display)
    }

    private fun probeAndConnect(baseUrl: String, token: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProbing = true) }
            val result = apiClient.getStatus(baseUrl, token)
            _uiState.update { it.copy(isProbing = false) }
            result.onSuccess { status ->
                if (status.displays.isEmpty()) {
                    _messages.tryEmit("No display found on host")
                    return@onSuccess
                }
                if (status.displays.size == 1) {
                    startViewerSession(baseUrl, token, status, status.displays.first())
                } else {
                    _uiState.update {
                        it.copy(pendingDisplaySelection = PendingDisplaySelection(baseUrl, token, status))
                    }
                }
            }.onFailure { err ->
                if (err is TailRemoteApiException && err.authRequired) {
                    _uiState.update {
                        it.copy(pendingAuth = PendingHostAuth(baseUrl, error = if (token.isNotEmpty()) "Invalid token" else null))
                    }
                } else {
                    _messages.tryEmit(err.message ?: "Could not reach host")
                }
            }
        }
    }

    private fun startViewerSession(
        baseUrl: String,
        token: String,
        status: HostStatusResponse,
        display: HostDisplay,
    ) {
        viewModelScope.launch {
            val currentSettings = prefs.ensureInitialized()
            prefs.upsertSavedHost(
                SavedHost(
                    id = "$baseUrl#${display.id}",
                    name = status.name.ifBlank { baseUrl },
                    url = baseUrl,
                    token = token,
                    platform = status.platform.ifBlank { "unknown" },
                    deviceType = status.deviceType.ifBlank { "desktop" },
                    lastConnectedMs = System.currentTimeMillis(),
                )
            )
            _uiState.update { it.copy(isViewerOpen = true) }
            val callerName = currentSettings.deviceName.ifBlank { NetworkUtils.deviceDisplayName() }
            viewerClient.connect(
                baseUrl = baseUrl,
                hostName = status.name.ifBlank { baseUrl },
                hostPlatform = status.platform,
                display = display,
                clientId = currentSettings.clientId,
                callerName = callerName,
                preset = currentSettings.viewerPreset,
                codec = currentSettings.viewerCodec,
                enableAudio = currentSettings.viewerAudio,
            ).onFailure { err ->
                _messages.tryEmit(err.message ?: "Connection failed")
            }
        }
    }

    fun closeViewer() {
        viewModelScope.launch {
            viewerClient.disconnect()
            _uiState.update { it.copy(isViewerOpen = false) }
        }
    }

    fun setStreamPreset(preset: StreamPreset) {
        viewModelScope.launch {
            prefs.updateViewerPreset(preset)
            viewerClient.updateStreamPreset(preset)
        }
    }

    fun setCodecPreference(codec: CodecPreference) {
        viewModelScope.launch { prefs.updateViewerCodec(codec) }
    }

    fun setViewerAudio(enabled: Boolean) {
        viewModelScope.launch { prefs.updateViewerAudio(enabled) }
    }

    fun setPointerMode(mode: PointerMode) {
        viewModelScope.launch { prefs.updatePointerMode(mode) }
    }

    fun setHaptics(enabled: Boolean, strength: String) {
        viewModelScope.launch { prefs.updateHaptics(enabled, strength) }
    }

    fun removeSavedHost(url: String) {
        viewModelScope.launch { prefs.removeSavedHost(url) }
    }

    fun updateHostConfig(
        port: Int,
        fps: Int,
        bitrateMbps: Int,
        advertiseMdns: Boolean,
        hostCodec: CodecPreference = settings.value.hostCodec,
        hostResolution: HostResolution = settings.value.hostResolution,
        adaptiveQuality: Boolean = settings.value.adaptiveQuality,
    ) {
        viewModelScope.launch {
            prefs.updateHostConfig(port, fps, bitrateMbps, advertiseMdns, hostCodec, hostResolution, adaptiveQuality)
        }
    }

    fun rotateHostToken() {
        viewModelScope.launch {
            val newToken = prefs.rotateHostToken()
            TailRemoteHostService.notifyTokenChanged(app, newToken)
            _messages.tryEmit("Token updated")
        }
    }

    fun resetPermanentDeviceId() {
        viewModelScope.launch {
            val newId = prefs.resetPermanentDeviceId()
            TailRemoteHostService.notifyDeviceIdChanged(app, newId)
            _messages.tryEmit("Device ID updated")
        }
    }

    fun respondToIncomingAuth(requestId: String, accept: Boolean) {
        TailRemoteHostService.respondToAuthRequest(requestId, accept)
    }

    fun copyToClipboard(label: String, value: String) {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        _messages.tryEmit("Copied $label")
    }

    fun sendAndroidAction(action: AndroidRemoteAction) {
        viewerClient.sendAndroidAction(action)
    }

    fun syncClipboardToHost() {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(app)?.toString().orEmpty()
        if (text.isEmpty()) {
            _messages.tryEmit("Clipboard is empty")
            return
        }
        val url = viewerState.value.hostUrl
        if (url.isNotEmpty()) {
            viewModelScope.launch {
                apiClient.setClipboard(url, text)
                    .onSuccess { _messages.tryEmit("Clipboard sent") }
                    .onFailure { _messages.tryEmit("Could not send clipboard") }
            }
        }
    }

    override fun onCleared() {
        nsdManager.stopDiscovery()
        viewerClient.release()
        super.onCleared()
    }
}
