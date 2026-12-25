@file:OptIn(ExperimentalForeignApi::class)

package com.tailremote.platform

import com.tailremote.data.AppSettings
import com.tailremote.data.HostRuntimeState
import com.tailremote.data.IncomingConnectionRequest
import com.tailremote.data.RelayEnvelope
import com.tailremote.nativebridge.tr_host_create
import com.tailremote.nativebridge.tr_host_destroy
import com.tailremote.nativebridge.tr_host_handle_offer
import com.tailremote.nativebridge.tr_host_handle_t
import com.tailremote.nativebridge.tr_host_send_data_binary
import com.tailremote.nativebridge.tr_host_send_video
import com.tailremote.nativebridge.tr_http_sse_listen
import com.tailremote.nativebridge.tr_input_key
import com.tailremote.nativebridge.tr_input_mouse_button
import com.tailremote.nativebridge.tr_input_mouse_move
import com.tailremote.nativebridge.tr_input_text
import com.tailremote.nativebridge.tr_input_wheel
import com.tailremote.nativebridge.tr_screen_size
import com.tailremote.nativebridge.tr_venc_create
import com.tailremote.nativebridge.tr_venc_destroy
import com.tailremote.nativebridge.tr_venc_t
import com.tailremote.protocol.TailRemoteWireProtocol
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.posix.free
import platform.posix.malloc

private class HostSseBox(
    val keyBytes: ByteArray,
    val cancelPtr: CPointer<IntVar>,
    val offerChannel: Channel<RelayEnvelope>,
)

private val hostSseCallback = staticCFunction<CPointer<ByteVar>?, kotlinx.cinterop.COpaquePointer?, Unit> { dataPtr, ud ->
    if (dataPtr == null || ud == null) return@staticCFunction
    val box = ud.asStableRef<HostSseBox>().get()
    val env = LinuxRelayClient.decodeSseMessage(box.keyBytes, dataPtr.toKString()) ?: return@staticCFunction
    if (env.type == "offer" && env.sdp.isNotBlank()) {
        box.offerChannel.trySend(env)
    }
}

private class NativeHostCallbacks(val owner: LinuxHostService)

private val hostOnConn = staticCFunction<kotlinx.cinterop.COpaquePointer?, Unit> { ud ->
    ud?.asStableRef<NativeHostCallbacks>()?.get()?.owner?.onViewerConnected()
}
private val hostOnDisc = staticCFunction<kotlinx.cinterop.COpaquePointer?, Unit> { ud ->
    ud?.asStableRef<NativeHostCallbacks>()?.get()?.owner?.onViewerDisconnected()
}
private val hostOnKf = staticCFunction<kotlinx.cinterop.COpaquePointer?, Unit> { _ -> }
private val hostOnBr = staticCFunction<kotlinx.cinterop.COpaquePointer?, UInt, Unit> { ud, bps ->
    ud?.asStableRef<NativeHostCallbacks>()?.get()?.owner?.onTargetBitrate(bps)
}
private val hostOnDcOpen = staticCFunction<kotlinx.cinterop.COpaquePointer?, CPointer<ByteVar>?, Unit> { ud, label ->
    if (label?.toKString() == "input") {
        ud?.asStableRef<NativeHostCallbacks>()?.get()?.owner?.onInputChannelOpen()
    }
}
private val hostOnDcMsg = staticCFunction<kotlinx.cinterop.COpaquePointer?, CPointer<UByteVar>?, ULong, Unit> { ud, data, len ->
    if (ud != null && data != null && len > 0u) {
        val bytes = ByteArray(len.toInt())
        bytes.usePinned { bp ->
            platform.posix.memcpy(bp.addressOf(0), data, len)
        }
        ud.asStableRef<NativeHostCallbacks>().get().owner.onInputMessage(bytes)
    }
}
private val hostOnEncodedFrame = staticCFunction<kotlinx.cinterop.COpaquePointer?, CPointer<UByteVar>?, ULong, UInt, Int, Unit> { ud, data, len, pts90, isKey ->
    if (ud != null && data != null && len > 0u) {
        ud.asStableRef<NativeHostCallbacks>().get().owner.onEncodedVideoFrame(data, len, pts90, isKey)
    }
}

class LinuxHostService {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var sseJob: Job? = null
    private var offerWorkerJob: Job? = null
    private var cancelPtr: CPointer<IntVar>? = null
    private var hostHandle: CPointer<tr_host_handle_t>? = null
    private var vencHandle: CPointer<tr_venc_t>? = null
    private var hostCbRef: StableRef<NativeHostCallbacks>? = null
    private var activeSettings: AppSettings = AppSettings()
    private var screenW: Int = 1920
    private var screenH: Int = 1080
    private var authCounter: Long = 1L
    private var pendingAuthDeferred: CompletableDeferred<Boolean>? = null
    private var pendingAuthId: String? = null
    private val pressedButtons = mutableSetOf<Int>()
    private val pressedKeys = mutableSetOf<String>()

    private val _state = MutableStateFlow(HostRuntimeState())
    val state: StateFlow<HostRuntimeState> = _state.asStateFlow()

    fun start(settings: AppSettings) {
        stop()
        activeSettings = settings
        memScoped {
            val w = alloc<IntVar>()
            val h = alloc<IntVar>()
            tr_screen_size(w.ptr, h.ptr)
            screenW = w.value
            screenH = h.value
        }

        val link = LinuxRelayLink.generate()
        val offerChannel = Channel<RelayEnvelope>(Channel.BUFFERED)
        val cPtr = malloc(4.toULong())!!.reinterpret<IntVar>()
        cPtr.pointed.value = 0
        cancelPtr = cPtr

        _state.value = HostRuntimeState(
            running = true,
            shareCode = link.code,
            activeCodec = "H.264",
            captureWidth = screenW,
            captureHeight = screenH,
        )

        val offerUrl = "${link.relayBase}/${link.roomId}-offer/sse"
        val box = HostSseBox(link.keyBytes, cPtr, offerChannel)
        val boxRef = StableRef.create(box)

        sseJob = scope.launch {
            var backoffMs = 1_000L
            try {
                while (isActive && cPtr.pointed.value == 0) {
                    val rc = tr_http_sse_listen(offerUrl, 30_000L, cPtr, hostSseCallback, boxRef.asCPointer())
                    if (!isActive || cPtr.pointed.value != 0) break
                    if (rc < 0) {
                        _state.update { it.copy(error = "Relay unreachable (retrying)") }
                        delay(backoffMs)
                        backoffMs = (backoffMs * 2).coerceAtMost(6_000L)
                    } else {
                        _state.update { it.copy(error = null) }
                        backoffMs = 1_000L
                        delay(300L)
                    }
                }
            } finally {
                boxRef.dispose()
                offerChannel.close()
            }
        }

        offerWorkerJob = scope.launch {
            for (env in offerChannel) {
                handleIncomingOffer(link, env)
            }
        }
    }

    private suspend fun handleIncomingOffer(link: LinuxRelayLink, env: RelayEnvelope) {
        val requester = env.callerName.ifBlank { "Remote viewer" }
        val allowed = awaitAuthorization(requester)
        if (!allowed) {
            LinuxRelayClient.publish(link, "answer", RelayEnvelope(type = "denied", sdp = ""))
            return
        }

        // Clean up any previous session before accepting a new one.
        teardownSession()

        val maxBps = ((env.bitrateMbps ?: activeSettings.hostBitrateMbps.toDouble()) * 1_000_000.0)
            .toInt()
            .coerceIn(500_000, 30_000_000)
        val minBps = (maxBps / 6).coerceAtLeast(300_000).coerceAtMost(maxBps)

        val cbRef = StableRef.create(NativeHostCallbacks(this))
        hostCbRef = cbRef
        val h = tr_host_create(
            minBps.toUInt(),
            maxBps.toUInt(),
            hostOnConn,
            hostOnDisc,
            hostOnKf,
            hostOnBr,
            hostOnDcOpen,
            hostOnDcMsg,
            cbRef.asCPointer(),
        ) ?: run {
            cbRef.dispose()
            hostCbRef = null
            _state.update { it.copy(error = "TailRTC host init failed") }
            return
        }
        hostHandle = h

        val hostIps = buildString {
            append(LinuxNetworkInfo.localIpv4Csv())
            LinuxNetworkInfo.globalIpv6()?.let { append(",").append(it) }
        }
        val answerSdp = memScoped {
            val out = allocArray<ByteVar>(16384)
            val rc = tr_host_handle_offer(h, env.sdp, hostIps, "H264", out, 16384u)
            if (rc != 0) null else out.toKString()
        }
        if (answerSdp.isNullOrBlank()) {
            teardownSession()
            _state.update { it.copy(error = "SDP negotiation failed") }
            return
        }

        val myName = activeSettings.deviceName.ifBlank { LinuxStore.systemHostname() }
        LinuxRelayClient.publish(
            link,
            "answer",
            RelayEnvelope(
                type = "answer",
                sdp = answerSdp,
                hostName = myName,
                localIps = LinuxNetworkInfo.localIpv4Csv().split(","),
                width = screenW,
                height = screenH,
            ),
        )
    }

    private suspend fun awaitAuthorization(source: String): Boolean {
        val reqId = "req-${authCounter++}"
        val def = CompletableDeferred<Boolean>()
        pendingAuthId = reqId
        pendingAuthDeferred = def
        _state.update { it.copy(pendingAuthRequest = IncomingConnectionRequest(reqId, source)) }
        return try {
            withTimeoutOrNull(30_000L) { def.await() } ?: false
        } finally {
            if (pendingAuthId == reqId) {
                pendingAuthId = null
                pendingAuthDeferred = null
                _state.update { it.copy(pendingAuthRequest = null) }
            }
        }
    }

    fun respondToAuth(requestId: String, accept: Boolean) {
        if (pendingAuthId == requestId) {
            pendingAuthDeferred?.complete(accept)
            pendingAuthId = null
            pendingAuthDeferred = null
            _state.update { it.copy(pendingAuthRequest = null) }
        }
    }

    internal fun onViewerConnected() {
        _state.update { it.copy(activeSessions = 1, error = null) }
        val cbRef = hostCbRef ?: return
        if (vencHandle == null) {
            val maxDim = activeSettings.hostResolution.maxDim
            val fps = activeSettings.hostFps.coerceIn(15, 60)
            val kbps = (activeSettings.hostBitrateMbps.coerceIn(1, 30) * 1000)
            vencHandle = tr_venc_create(maxDim, fps, kbps, hostOnEncodedFrame, cbRef.asCPointer())
        }
    }

    internal fun onViewerDisconnected() {
        _state.update { it.copy(activeSessions = 0) }
        // Destroy native handles off the C callback thread.
        scope.launch { teardownSession() }
    }

    internal fun onTargetBitrate(bps: UInt) {
        _state.update { it.copy(activeBitrateMbps = bps.toFloat() / 1_000_000f) }
    }

    internal fun onInputChannelOpen() {
        val h = hostHandle ?: return
        val bytes = TailRemoteWireProtocol.encodeCursorEmbedded(true)
        bytes.usePinned { bp ->
            @Suppress("UNCHECKED_CAST")
            tr_host_send_data_binary(h, bp.addressOf(0) as CPointer<UByteVar>, bytes.size.toULong())
        }
    }

    internal fun onEncodedVideoFrame(data: CPointer<UByteVar>, len: ULong, pts90: UInt, isKey: Int) {
        val h = hostHandle ?: return
        tr_host_send_video(h, 0, data, len, pts90, isKey)
    }

    internal fun onInputMessage(bytes: ByteArray) {
        when (val evt = TailRemoteWireProtocol.decodeClientEvent(bytes)) {
            is TailRemoteWireProtocol.ClientEvent.MouseMove -> {
                val x = (evt.x.coerceIn(0f, 1f) * screenW).toInt()
                val y = (evt.y.coerceIn(0f, 1f) * screenH).toInt()
                tr_input_mouse_move(x, y)
            }
            is TailRemoteWireProtocol.ClientEvent.MouseButton -> {
                val x = (evt.x.coerceIn(0f, 1f) * screenW).toInt()
                val y = (evt.y.coerceIn(0f, 1f) * screenH).toInt()
                tr_input_mouse_move(x, y)
                if (evt.isDown) pressedButtons.add(evt.button) else pressedButtons.remove(evt.button)
                tr_input_mouse_button(if (evt.isDown) 1 else 0, evt.button)
            }
            is TailRemoteWireProtocol.ClientEvent.Wheel -> {
                val dx = (evt.dx / 15f).toInt()
                val dy = (-evt.dy / 15f).toInt()
                if (dx != 0 || dy != 0) tr_input_wheel(dx, dy)
            }
            is TailRemoteWireProtocol.ClientEvent.Text -> tr_input_text(evt.text)
            is TailRemoteWireProtocol.ClientEvent.Key -> {
                if (evt.isDown) pressedKeys.add(evt.code) else pressedKeys.remove(evt.code)
                tr_input_key(if (evt.isDown) 1 else 0, evt.code)
            }
            null -> Unit
        }
    }

    private fun releaseAllHeldInputs() {
        for (btn in listOf(0, 1, 2) + pressedButtons) {
            tr_input_mouse_button(0, btn)
        }
        pressedButtons.clear()
        for (key in pressedKeys.toList()) {
            tr_input_key(0, key)
        }
        pressedKeys.clear()
    }

    private fun teardownSession() {
        releaseAllHeldInputs()
        vencHandle?.let { tr_venc_destroy(it) }
        vencHandle = null
        hostHandle?.let { tr_host_destroy(it) }
        hostHandle = null
        hostCbRef?.dispose()
        hostCbRef = null
        _state.update { it.copy(activeSessions = 0) }
    }

    fun stop() {
        pendingAuthDeferred?.complete(false)
        pendingAuthDeferred = null
        pendingAuthId = null
        cancelPtr?.let { it.pointed.value = 1 }
        sseJob?.cancel(); sseJob = null
        offerWorkerJob?.cancel(); offerWorkerJob = null
        teardownSession()
        cancelPtr?.let { free(it) }
        cancelPtr = null
        _state.value = HostRuntimeState()
    }
}
