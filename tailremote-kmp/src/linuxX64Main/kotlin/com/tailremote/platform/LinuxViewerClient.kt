@file:OptIn(ExperimentalForeignApi::class)

package com.tailremote.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.tailremote.data.AndroidRemoteAction
import com.tailremote.data.AppSettings
import com.tailremote.data.CodecPreference
import com.tailremote.data.RelayEnvelope
import com.tailremote.data.ViewerConnectionState
import com.tailremote.data.ViewerPhase
import com.tailremote.nativebridge.tr_cli_create
import com.tailremote.nativebridge.tr_cli_create_offer
import com.tailremote.nativebridge.tr_cli_destroy
import com.tailremote.nativebridge.tr_cli_handle_t
import com.tailremote.nativebridge.tr_cli_is_local_path
import com.tailremote.nativebridge.tr_cli_request_keyframe
import com.tailremote.nativebridge.tr_cli_send_binary
import com.tailremote.nativebridge.tr_cli_send_text
import com.tailremote.nativebridge.tr_cli_set_answer
import com.tailremote.nativebridge.tr_vdec_create
import com.tailremote.nativebridge.tr_vdec_destroy
import com.tailremote.nativebridge.tr_vdec_feed
import com.tailremote.nativebridge.tr_vdec_t
import com.tailremote.nativebridge.tr_vdec_take_bgra
import com.tailremote.protocol.TailRemoteWireProtocol
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.ULongVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import platform.posix.free
import platform.posix.malloc

private class NativeViewerCallbacks(val owner: LinuxViewerClient)

private val cliOnConnected = staticCFunction<kotlinx.cinterop.COpaquePointer?, Unit> { ud ->
    ud?.asStableRef<NativeViewerCallbacks>()?.get()?.owner?.handleConnected()
}
private val cliOnDisconnected = staticCFunction<kotlinx.cinterop.COpaquePointer?, Unit> { ud ->
    ud?.asStableRef<NativeViewerCallbacks>()?.get()?.owner?.handleDisconnected()
}
private val cliOnDcOpen = staticCFunction<kotlinx.cinterop.COpaquePointer?, CPointer<ByteVar>?, Unit> { ud, label ->
    if (label?.toKString() == "input") {
        ud?.asStableRef<NativeViewerCallbacks>()?.get()?.owner?.handleInputOpen()
    }
}
private val cliOnDcMsg = staticCFunction<kotlinx.cinterop.COpaquePointer?, CPointer<UByteVar>?, ULong, Int, Unit> { _, _, _, _ ->
    // Handled as needed
}
private val cliOnVideo = staticCFunction<kotlinx.cinterop.COpaquePointer?, Int, CPointer<UByteVar>?, ULong, UInt, Int, Unit> { ud, isH265, data, len, _, isKey ->
    if (ud != null && data != null && len > 0u) {
        ud.asStableRef<NativeViewerCallbacks>()?.get()?.owner?.handleVideoFrame(isH265 != 0, data, len, isKey != 0)
    }
}

class LinuxViewerClient {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var cliHandle: CPointer<tr_cli_handle_t>? = null
    private var vdecHandle: CPointer<tr_vdec_t>? = null
    private var vdecIsH265: Boolean = false
    private var vdecHasKeyframe: Boolean = false
    private var callbackRef: StableRef<NativeViewerCallbacks>? = null
    private var pollJob: Job? = null
    private var healthJob: Job? = null
    private var pointerSeq: UInt = 1u
    private var targetW: Int = 540
    private var targetH: Int = 960
    private var lastFrameSeq: ULong = 0u

    private val _state = MutableStateFlow(ViewerConnectionState())
    val state: StateFlow<ViewerConnectionState> = _state.asStateFlow()

    private val _frameBitmap = MutableStateFlow<ImageBitmap?>(null)
    val frameBitmap: StateFlow<ImageBitmap?> = _frameBitmap.asStateFlow()

    private var lastCode: String = ""
    private var lastSettings: AppSettings = AppSettings()

    fun connect(code: String, settings: AppSettings) {
        lastCode = code
        lastSettings = settings
        val link = LinuxRelayLink.parse(code) ?: run {
            _state.value = ViewerConnectionState(phase = ViewerPhase.ERROR, error = "Enter a 12-digit code")
            return
        }
        scope.launch {
            var lastErr: Throwable? = null
            for (attempt in 1..2) {
                disconnectSync()
                _state.value = ViewerConnectionState(
                    phase = ViewerPhase.CONNECTING,
                    code = link.code,
                    attempt = attempt,
                )
                val res = runCatching {
                    val preferH265 = settings.viewerCodec == CodecPreference.H265
                    val ref = StableRef.create(NativeViewerCallbacks(this@LinuxViewerClient))
                    callbackRef = ref
                    val h = tr_cli_create(
                        if (preferH265) 1 else 0,
                        cliOnConnected,
                        cliOnDisconnected,
                        cliOnDcOpen,
                        cliOnDcMsg,
                        cliOnVideo,
                        ref.asCPointer(),
                    ) ?: error("TailRTC init failed")
                    cliHandle = h

                    val offerSdp = memScoped {
                        val buf = allocArray<ByteVar>(8192)
                        val localIps = LinuxNetworkInfo.localIpv4Csv()
                        val ipv6 = LinuxNetworkInfo.globalIpv6()
                        val rc = tr_cli_create_offer(h, localIps, ipv6, buf, 8192u)
                        check(rc == 0) { "Failed to create offer ($rc)" }
                        buf.toKString()
                    }
                    val offerEnv = RelayEnvelope(
                        type = "offer",
                        sdp = offerSdp,
                        fps = settings.viewerPreset.fps,
                        bitrateMbps = settings.viewerPreset.maxBitrateMbps,
                        codec = settings.viewerCodec.wireValue,
                        callerName = settings.deviceName.ifBlank { LinuxStore.systemHostname() },
                        localIps = LinuxNetworkInfo.localIpv4Csv().split(","),
                    )
                    val reply = LinuxRelayClient.exchangeOffer(link, offerEnv).getOrThrow()
                    val rw = reply.width.takeIf { it > 0 } ?: 720
                    val rh = reply.height.takeIf { it > 0 } ?: 1280
                    val scale = minOf(1f, 960f / maxOf(rw, rh).toFloat())
                    targetW = ((rw * scale).toInt() and 1.inv()).coerceAtLeast(320)
                    targetH = ((rh * scale).toInt() and 1.inv()).coerceAtLeast(320)

                    _state.update {
                        it.copy(
                            hostName = reply.hostName.ifBlank { "Remote host" },
                            videoWidth = rw,
                            videoHeight = rh,
                        )
                    }
                    val rc = tr_cli_set_answer(h, reply.sdp)
                    check(rc == 0) { "Failed to apply answer ($rc)" }
                }
                if (res.isSuccess) return@launch
                lastErr = res.exceptionOrNull()
                val denied = lastErr?.message?.contains("denied", ignoreCase = true) == true
                if (denied || attempt >= 2) break
                delay(600L * attempt)
            }
            disconnectSync()
            _state.update {
                it.copy(phase = ViewerPhase.ERROR, error = lastErr?.message ?: "Connection failed")
            }
        }
    }

    fun retry() {
        if (lastCode.isNotBlank()) connect(lastCode, lastSettings)
    }

    internal fun handleConnected() {
        val h = cliHandle
        val isLocal = h != null && tr_cli_is_local_path(h) != 0
        _state.update { it.copy(phase = ViewerPhase.CONNECTED, isLocalPath = isLocal, error = null) }
        startFramePump()
        startHealthMonitor()
    }

    internal fun handleDisconnected() {
        val cur = _state.value.phase
        if (cur == ViewerPhase.CONNECTING) {
            _state.update { it.copy(phase = ViewerPhase.ERROR, error = "Timed out connecting") }
        } else if (cur != ViewerPhase.IDLE) {
            _state.update { it.copy(phase = ViewerPhase.DISCONNECTED) }
        }
        stopPumps()
    }

    internal fun handleInputOpen() {
        val h = cliHandle ?: return
        tr_cli_send_text(h, "video-ready")
        tr_cli_send_text(h, "request-keyframe")
    }

    internal fun handleVideoFrame(isH265: Boolean, data: CPointer<UByteVar>, len: ULong, isKeyframe: Boolean) {
        var vd = vdecHandle
        if (vd == null || vdecIsH265 != isH265) {
            if (vd != null) tr_vdec_destroy(vd)
            vd = tr_vdec_create(if (isH265) 1 else 0, targetW, targetH)
            vdecHandle = vd
            vdecIsH265 = isH265
            vdecHasKeyframe = false
            lastFrameSeq = 0u
        }
        if (!vdecHasKeyframe) {
            if (!isKeyframe) return
            vdecHasKeyframe = true
        }
        if (vd != null) {
            tr_vdec_feed(vd, data, len)
        }
    }

    private fun startFramePump() {
        pollJob?.cancel()
        pollJob = scope.launch {
            var bgra = ByteArray(0)
            while (isActive) {
                val vd = vdecHandle
                if (vd != null) {
                    val need = targetW * targetH * 4
                    if (bgra.size < need) bgra = ByteArray(need)
                    var gotW = targetW
                    var gotH = targetH
                    var seq = lastFrameSeq
                    val got = memScoped {
                        val ow = alloc<IntVar>()
                        val oh = alloc<IntVar>()
                        val os = alloc<ULongVar>()
                        os.value = seq
                        val rc = bgra.usePinned { bp ->
                            @Suppress("UNCHECKED_CAST")
                            tr_vdec_take_bgra(
                                vd,
                                bp.addressOf(0) as CPointer<UByteVar>,
                                bgra.size.toULong(),
                                ow.ptr,
                                oh.ptr,
                                os.ptr,
                            )
                        }
                        if (rc == 1) {
                            gotW = ow.value
                            gotH = oh.value
                            seq = os.value
                        }
                        rc
                    }
                    if (got == 1 && gotW > 0 && gotH > 0) {
                        lastFrameSeq = seq
                        val info = ImageInfo(gotW, gotH, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
                        val img = Image.makeRaster(info, bgra, gotW * 4)
                        _frameBitmap.value = img.toComposeImageBitmap()
                    }
                }
                delay(16L)
            }
        }
    }

    private fun startHealthMonitor() {
        healthJob?.cancel()
        healthJob = scope.launch {
            while (isActive && _state.value.phase == ViewerPhase.CONNECTED) {
                delay(1_000L)
                val h = cliHandle ?: break
                val isLocal = tr_cli_is_local_path(h) != 0
                if (isLocal != _state.value.isLocalPath) {
                    _state.update { it.copy(isLocalPath = isLocal) }
                }
            }
        }
    }

    private fun stopPumps() {
        pollJob?.cancel(); pollJob = null
        healthJob?.cancel(); healthJob = null
    }

    fun sendMouseMove(x: Float, y: Float, isDragging: Boolean) {
        val h = cliHandle ?: return
        val bytes = TailRemoteWireProtocol.encodeMouseMove(x, y, 0, pointerSeq++)
        bytes.usePinned { bp ->
            @Suppress("UNCHECKED_CAST")
            tr_cli_send_binary(h, bp.addressOf(0) as CPointer<UByteVar>, bytes.size.toULong(), if (isDragging) 0 else 1)
        }
    }

    fun sendMouseButton(isDown: Boolean, button: Int, x: Float, y: Float) {
        val h = cliHandle ?: return
        val bytes = TailRemoteWireProtocol.encodeMouseButton(isDown, button, x, y, 0, pointerSeq++)
        bytes.usePinned { bp ->
            @Suppress("UNCHECKED_CAST")
            tr_cli_send_binary(h, bp.addressOf(0) as CPointer<UByteVar>, bytes.size.toULong(), 0)
        }
    }

    fun sendText(text: String) {
        val h = cliHandle ?: return
        val bytes = TailRemoteWireProtocol.encodeText(text)
        bytes.usePinned { bp ->
            @Suppress("UNCHECKED_CAST")
            tr_cli_send_binary(h, bp.addressOf(0) as CPointer<UByteVar>, bytes.size.toULong(), 0)
        }
    }

    fun sendKey(isDown: Boolean, code: String) {
        val h = cliHandle ?: return
        val bytes = TailRemoteWireProtocol.encodeKey(isDown, code)
        bytes.usePinned { bp ->
            @Suppress("UNCHECKED_CAST")
            tr_cli_send_binary(h, bp.addressOf(0) as CPointer<UByteVar>, bytes.size.toULong(), 0)
        }
    }

    fun sendAction(action: AndroidRemoteAction) {
        val h = cliHandle ?: return
        tr_cli_send_text(h, "${AndroidRemoteAction.PREFIX}${action.wireName}")
    }

    fun disconnect() {
        disconnectSync()
        _state.value = ViewerConnectionState()
        _frameBitmap.value = null
    }

    private fun disconnectSync() {
        stopPumps()
        cliHandle?.let { tr_cli_destroy(it) }
        cliHandle = null
        vdecHandle?.let { tr_vdec_destroy(it) }
        vdecHandle = null
        vdecHasKeyframe = false
        callbackRef?.dispose()
        callbackRef = null
    }
}
