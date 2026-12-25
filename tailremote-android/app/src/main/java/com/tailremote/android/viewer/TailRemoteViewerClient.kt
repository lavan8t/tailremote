package com.tailremote.android.viewer

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import android.util.Log
import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.data.CodecPreference
import com.tailremote.android.data.HostDisplay
import com.tailremote.android.data.OfferRequest
import com.tailremote.android.data.StreamPreset
import com.tailremote.android.data.StreamUpdateRequest
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.network.RelayLink
import com.tailremote.android.network.TailRemoteApiClient
import com.tailremote.android.network.TailRemoteRelayClient
import com.tailremote.android.protocol.TailRemoteWireProtocol
import com.tailremote.android.rtc.TailRtcClientCallback
import com.tailremote.android.rtc.TailRtcClientNative
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ViewerConnectionState(
    val phase: ViewerPhase = ViewerPhase.IDLE,
    val hostName: String = "",
    val hostUrl: String = "",
    val hostPlatform: String = "",
    val display: HostDisplay? = null,
    val sessionId: String? = null,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val isLocalPath: Boolean = false,
    val attempt: Int = 0,
    val error: String? = null,
    val lastClipboardText: String? = null,
)

enum class ViewerPhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    ERROR,
}

/**
 * Pure C11 TailRTC viewer + Android hardware MediaCodec Surface decoder.
 * Zero libwebrtc dependency — tiny native footprint (~600 KB per ABI).
 */
class TailRemoteViewerClient(
    private val context: Context,
    private val apiClient: TailRemoteApiClient,
) {
    @Volatile private var nativeHandle: Long = 0L
    @Volatile private var surface: Surface? = null
    private var decoder: MediaCodec? = null
    private var decoderMime: String? = null
    private var decoderHasKeyframe: Boolean = false
    private val decoderLock = Any()
    private var activeBaseUrl: String = ""
    private var activeSessionId: String? = null
    private val pointerSeq = AtomicInteger(1)
    private val lastFrameMs = AtomicLong(0L)
    private val healthScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var healthJob: Job? = null

    private val _state = MutableStateFlow(ViewerConnectionState())
    val state: StateFlow<ViewerConnectionState> = _state.asStateFlow()

    fun attachSurface(newSurface: Surface?) {
        synchronized(decoderLock) {
            surface = newSurface
            if (newSurface == null) {
                releaseDecoderLocked()
            }
        }
    }

    suspend fun connect(
        baseUrl: String,
        hostName: String,
        hostPlatform: String,
        display: HostDisplay,
        clientId: String,
        callerName: String = "",
        preset: StreamPreset,
        codec: CodecPreference,
        enableAudio: Boolean,
    ): Result<Unit> {
        disconnectSync()
        activeBaseUrl = baseUrl.trimEnd('/')
        _state.value = ViewerConnectionState(
            phase = ViewerPhase.CONNECTING,
            hostName = hostName,
            hostUrl = activeBaseUrl,
            hostPlatform = hostPlatform,
            display = display,
        )

        return runCatching {
            val (handle, offerSdp) = withContext(Dispatchers.IO) {
                val cb = buildClientCallback()
                val preferH265 = codec == CodecPreference.H265
                val h = TailRtcClientNative.nativeCreate(cb, preferH265)
                check(h != 0L) { "Unable to initialize TailRTC native engine" }
                nativeHandle = h

                val localIps = NetworkUtils.allLocalIpv4Csv()
                val globalIpv6 = NetworkUtils.preferredGlobalIpv6()
                val sdp = TailRtcClientNative.nativeCreateOffer(h, localIps, globalIpv6)
                    ?: error("Failed to build SDP offer")
                h to sdp
            }

            val response = apiClient.postOffer(
                baseUrl = activeBaseUrl,
                req = OfferRequest(
                    sdp = offerSdp,
                    displayID = display.id,
                    fps = preset.fps,
                    audio = enableAudio,
                    showCursor = false,
                    clientId = clientId,
                    callerName = callerName,
                    maxBitrateMbps = preset.maxBitrateMbps,
                    codec = codec.wireValue,
                ),
            ).getOrThrow()

            activeSessionId = response.sessionID
            _state.update { it.copy(sessionId = response.sessionID) }

            val rc = withContext(Dispatchers.IO) {
                TailRtcClientNative.nativeSetAnswer(handle, response.sdp)
            }
            check(rc == 0) { "Failed to apply SDP answer ($rc)" }
        }.onFailure { err ->
            Log.w(TAG, "LAN connect failed: ${err.message}")
            disconnectSync()
            _state.update {
                it.copy(phase = ViewerPhase.ERROR, error = err.message ?: "Connection failed")
            }
        }
    }

    suspend fun connectViaRelay(
        link: RelayLink,
        clientId: String,
        callerName: String = "",
        preset: StreamPreset,
        codec: CodecPreference,
        enableAudio: Boolean,
        maxAttempts: Int = 2,
    ): Result<Unit> {
        var lastError: Throwable? = null
        for (attempt in 1..maxAttempts) {
            disconnectSync()
            activeBaseUrl = ""
            _state.value = ViewerConnectionState(
                phase = ViewerPhase.CONNECTING,
                hostName = "Remote host",
                hostUrl = link.toUriString(),
                attempt = attempt,
            )
            val res = runCatching {
                val localIpsList = NetworkUtils.getLocalAddresses().map { it.first }
                val (handle, offerSdp) = withContext(Dispatchers.IO) {
                    val cb = buildClientCallback()
                    val preferH265 = codec == CodecPreference.H265
                    val h = TailRtcClientNative.nativeCreate(cb, preferH265)
                    check(h != 0L) { "Unable to initialize TailRTC native engine" }
                    nativeHandle = h

                    val localIps = NetworkUtils.allLocalIpv4Csv()
                    val globalIpv6 = NetworkUtils.preferredGlobalIpv6()
                    val sdp = TailRtcClientNative.nativeCreateOffer(h, localIps, globalIpv6)
                        ?: error("Failed to build SDP offer")
                    h to sdp
                }

                val reply = TailRemoteRelayClient.exchangeOffer(
                    link = link,
                    offer = OfferRequest(
                        sdp = offerSdp,
                        displayID = "0",
                        fps = preset.fps,
                        audio = enableAudio,
                        showCursor = false,
                        clientId = clientId,
                        callerName = callerName,
                        maxBitrateMbps = preset.maxBitrateMbps,
                        codec = codec.wireValue,
                    ),
                    localIps = localIpsList,
                ).getOrThrow()

                _state.update {
                    it.copy(
                        hostName = reply.hostName.ifBlank { "Remote host" },
                        videoWidth = reply.width,
                        videoHeight = reply.height,
                    )
                }
                val rc = withContext(Dispatchers.IO) {
                    TailRtcClientNative.nativeSetAnswer(handle, reply.sdp)
                }
                check(rc == 0) { "Failed to apply SDP answer ($rc)" }
            }
            if (res.isSuccess) return res
            lastError = res.exceptionOrNull()
            val denied = lastError?.message?.contains("denied", ignoreCase = true) == true
            Log.w(TAG, "Relay connect try $attempt/$maxAttempts failed: ${lastError?.message}")
            if (denied || attempt >= maxAttempts) break
            delay(600L * attempt)
        }
        disconnectSync()
        _state.update {
            it.copy(phase = ViewerPhase.ERROR, error = lastError?.message ?: "Connection failed")
        }
        return Result.failure(lastError ?: IllegalStateException("Connection failed"))
    }

    private fun startHealthMonitor() {
        healthJob?.cancel()
        healthJob = healthScope.launch {
            while (isActive && _state.value.phase == ViewerPhase.CONNECTED) {
                delay(1_000L)
                val h = nativeHandle
                if (h == 0L) break
                val isLocal = TailRtcClientNative.nativeIsLocalPath(h)
                if (isLocal != _state.value.isLocalPath) {
                    _state.update { it.copy(isLocalPath = isLocal) }
                }
                val last = lastFrameMs.get()
                if (last > 0L && System.currentTimeMillis() - last >= 2_500L) {
                    TailRtcClientNative.nativeRequestKeyframe(h)
                }
            }
        }
    }

    private fun buildClientCallback(): TailRtcClientCallback = object : TailRtcClientCallback {
        override fun onConnected() {
            Log.i(TAG, "Viewer connected")
            lastFrameMs.set(System.currentTimeMillis())
            val isLocal = nativeHandle.let { if (it != 0L) TailRtcClientNative.nativeIsLocalPath(it) else false }
            _state.update { it.copy(phase = ViewerPhase.CONNECTED, isLocalPath = isLocal, error = null) }
            startHealthMonitor()
        }

        override fun onDisconnected() {
            healthJob?.cancel()
            val current = _state.value.phase
            Log.w(TAG, "Viewer disconnected while phase=$current")
            if (current == ViewerPhase.CONNECTING) {
                _state.update {
                    it.copy(
                        phase = ViewerPhase.ERROR,
                        error = "Could not connect. Check the code and signal.",
                    )
                }
            } else if (current != ViewerPhase.IDLE) {
                _state.update { it.copy(phase = ViewerPhase.DISCONNECTED) }
            }
        }

        override fun onDataChannelOpen(label: String) {
            val h = nativeHandle
            if (h != 0L && label == "input") {
                TailRtcClientNative.nativeSendText(h, "video-ready")
                TailRtcClientNative.nativeSendText(h, "request-keyframe")
            }
        }

        override fun onDataChannelMessage(data: ByteArray, isBinary: Boolean) {
            if (isBinary) {
                when (val evt = TailRemoteWireProtocol.decodeHostEvent(data)) {
                    is TailRemoteWireProtocol.HostEvent.ClipboardText -> {
                        if (!evt.fetchRequested) {
                            _state.update { it.copy(lastClipboardText = evt.text) }
                        }
                    }
                    else -> Unit
                }
            } else {
                val text = String(data, Charsets.UTF_8)
                if (text == "direction-switched" || text == "session-replaced") {
                    _state.update {
                        it.copy(phase = ViewerPhase.DISCONNECTED, error = "Session ended by host")
                    }
                }
            }
        }

        override fun onVideoFrame(
            isH265: Boolean,
            annexB: ByteBuffer,
            rtpTs90khz: Long,
            isKeyframe: Boolean,
        ) {
            decodeFrame(isH265, annexB, rtpTs90khz, isKeyframe)
        }
    }

    private fun decodeFrame(isH265: Boolean, annexB: ByteBuffer, rtpTs90khz: Long, isKeyframe: Boolean) {
        lastFrameMs.set(System.currentTimeMillis())
        synchronized(decoderLock) {
            val outSurface = surface ?: return
            if (!outSurface.isValid) return
            val mime = if (isH265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            if (decoder == null || decoderMime != mime) {
                releaseDecoderLocked()
                val disp = _state.value.display
                val w = (disp?.pixelWidth ?: 1280).coerceAtLeast(320)
                val h = (disp?.pixelHeight ?: 720).coerceAtLeast(240)
                runCatching {
                    val format = MediaFormat.createVideoFormat(mime, w, h).apply {
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                        setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                    }
                    val hwDecoderName = runCatching {
                        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                            !info.isEncoder &&
                                info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isHardwareAccelerated)
                        }?.name
                    }.getOrNull()
                    decoder = (if (hwDecoderName != null) {
                        MediaCodec.createByCodecName(hwDecoderName)
                    } else {
                        MediaCodec.createDecoderByType(mime)
                    }).apply {
                        configure(format, outSurface, null, 0)
                        start()
                    }
                    decoderMime = mime
                }.onFailure {
                    releaseDecoderLocked()
                    return
                }
            }
            val codec = decoder ?: return
            val frameLen = annexB.remaining()
            if (frameLen <= 0) return
            if (!decoderHasKeyframe) {
                if (!isKeyframe) return
                decoderHasKeyframe = true
                Log.i(TAG, "First keyframe received ($frameLen bytes, mime=$mime)")
            }
            runCatching {
                val inIdx = codec.dequeueInputBuffer(0L)
                if (inIdx >= 0) {
                    val inBuf = codec.getInputBuffer(inIdx)
                    if (inBuf != null && inBuf.capacity() >= frameLen) {
                        inBuf.clear()
                        inBuf.put(annexB)
                        val ptsUs = (rtpTs90khz * 1000L) / 90L
                        val flags = if (isKeyframe) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        codec.queueInputBuffer(inIdx, 0, frameLen, ptsUs, flags)
                    }
                } else {
                    requestKeyframe()
                }
                val info = MediaCodec.BufferInfo()
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(info, 0L)
                    when {
                        outIdx >= 0 -> codec.releaseOutputBuffer(outIdx, true)
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val fmt = codec.outputFormat
                            val fw = fmt.getInteger(MediaFormat.KEY_WIDTH)
                            val fh = fmt.getInteger(MediaFormat.KEY_HEIGHT)
                            _state.update { it.copy(videoWidth = fw, videoHeight = fh) }
                        }
                        else -> break
                    }
                }
            }
        }
    }

    private fun releaseDecoderLocked() {
        decoder?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        decoder = null
        decoderMime = null
        decoderHasKeyframe = false
    }

    suspend fun updateStreamPreset(preset: StreamPreset): Result<Unit> {
        val sid = activeSessionId ?: return Result.success(Unit)
        return apiClient.updateStream(
            activeBaseUrl,
            sid,
            StreamUpdateRequest(fps = preset.fps, updateBitrate = true, maxBitrateMbps = preset.maxBitrateMbps),
        )
    }

    fun sendMouseMove(x: Float, y: Float, modifiers: Int = 0, isDragging: Boolean = false) {
        val h = nativeHandle
        if (h == 0L) return
        val bytes = TailRemoteWireProtocol.encodeMouseMove(x, y, modifiers, nextSeq())
        TailRtcClientNative.nativeSendBinary(h, bytes, !isDragging)
    }

    fun sendMouseButton(isDown: Boolean, button: Int, x: Float, y: Float, modifiers: Int = 0) {
        val h = nativeHandle
        if (h == 0L) return
        val bytes = TailRemoteWireProtocol.encodeMouseButton(isDown, button, x, y, modifiers, nextSeq())
        TailRtcClientNative.nativeSendBinary(h, bytes, false)
    }

    fun sendWheel(dx: Float, dy: Float, x: Float? = null, y: Float? = null, modifiers: Int = 0) {
        val h = nativeHandle
        if (h == 0L) return
        val bytes = TailRemoteWireProtocol.encodeWheel(dx, dy, x, y, isPixel = true, modifiers = modifiers)
        TailRtcClientNative.nativeSendBinary(h, bytes, false)
    }

    fun sendKeyTap(code: String, modifiers: Int = 0) {
        val h = nativeHandle
        if (h == 0L) return
        TailRtcClientNative.nativeSendBinary(h, TailRemoteWireProtocol.encodeKey(true, code, modifiers), false)
        TailRtcClientNative.nativeSendBinary(h, TailRemoteWireProtocol.encodeKey(false, code, modifiers), false)
    }

    fun sendText(text: String) {
        val h = nativeHandle
        if (h == 0L || text.isEmpty()) return
        TailRtcClientNative.nativeSendBinary(h, TailRemoteWireProtocol.encodeText(text), false)
    }

    fun sendAndroidAction(action: AndroidRemoteAction) {
        val h = nativeHandle
        if (h == 0L) return
        TailRtcClientNative.nativeSendText(h, "${AndroidRemoteAction.PREFIX}${action.wireName}")
    }

    fun requestKeyframe() {
        val h = nativeHandle
        if (h != 0L) TailRtcClientNative.nativeRequestKeyframe(h)
    }

    suspend fun disconnect() {
        val base = activeBaseUrl
        val sid = activeSessionId
        disconnectSync()
        if (base.isNotEmpty() && !sid.isNullOrEmpty()) {
            runCatching { apiClient.deleteSession(base, sid) }
        }
    }

    private fun disconnectSync() {
        healthJob?.cancel()
        healthJob = null
        lastFrameMs.set(0L)
        val h = nativeHandle
        nativeHandle = 0L
        if (h != 0L) TailRtcClientNative.nativeDestroy(h)
        synchronized(decoderLock) { releaseDecoderLocked() }
        activeSessionId = null
        _state.value = ViewerConnectionState()
    }

    fun release() {
        disconnectSync()
    }

    private fun nextSeq(): UInt = pointerSeq.getAndIncrement().toUInt()

    companion object {
        private const val TAG = "TailRemoteViewer"
    }
}
