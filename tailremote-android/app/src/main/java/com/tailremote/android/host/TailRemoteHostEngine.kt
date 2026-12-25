package com.tailremote.android.host

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.data.CodecPreference
import com.tailremote.android.data.HostDeviceResponse
import com.tailremote.android.data.HostDisplay
import com.tailremote.android.data.HostResolution
import com.tailremote.android.data.HostSessionSummary
import com.tailremote.android.data.HostStatusResponse
import com.tailremote.android.data.OfferRequest
import com.tailremote.android.data.OfferResponse
import com.tailremote.android.data.SessionStatsResponse
import com.tailremote.android.data.StreamUpdateRequest
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.protocol.TailRemoteWireProtocol
import com.tailremote.android.rtc.TailRtcHostCallback
import com.tailremote.android.rtc.TailRtcHostNative
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Pure C11 TailRTC + hardware MediaCodec (H.265/HEVC + H.264) screen capture Host engine.
 * Includes adaptive bitrate/loss controller reacting to BWE and PLI bursts.
 */
class TailRemoteHostEngine(
    private val context: Context,
    private val projectionData: Intent,
    private val getTokenFn: () -> String,
    private val getHostNameFn: () -> String = { NetworkUtils.deviceDisplayName() },
    private val defaultFps: Int,
    private val defaultBitrateMbps: Int,
    private val preferredCodec: CodecPreference = CodecPreference.AUTO,
    private val hostResolution: HostResolution = HostResolution.AUTO,
    private val adaptiveQuality: Boolean = true,
    private val hostUrlProvider: () -> String,
    private val authorizeClient: (callerIp: String, clientId: String, callerName: String) -> Boolean = { _, _, _ -> true },
    private val onProjectionStopped: () -> Unit = {},
    private val onStateChanged: (
        activeSessions: Int,
        lastClientIp: String?,
        activeCodec: String,
        width: Int,
        height: Int,
        activeBitrateMbps: Float,
    ) -> Unit,
) : TailRemoteHostHandler {
    private val sessions = ConcurrentHashMap<String, ActiveSession>()
    private val closeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TailRemote-Close").apply { isDaemon = true }
    }
    private val pipelineLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var encoder: MediaCodec? = null
    private var encoderSurface: Surface? = null
    private var encodeThread: Thread? = null
    private val encoding = AtomicBoolean(false)
    private val releasing = AtomicBoolean(false)
    private var captureWidth = 1280
    private var captureHeight = 720
    private var captureDpi = 320
    private var captureFps = defaultFps.coerceIn(15, 60)
    private val hevcSupported = hasHardwareEncoder(MediaFormat.MIMETYPE_VIDEO_HEVC)
    private val h264HwName = findHardwareCodecName(MediaFormat.MIMETYPE_VIDEO_AVC, isEncoder = true)
    private val hevcHwName = findHardwareCodecName(MediaFormat.MIMETYPE_VIDEO_HEVC, isEncoder = true)
    private var useHevc = shouldUseHevc(preferredCodec, hevcSupported)
    private var csdBytes: ByteArray = ByteArray(0)
    private val framesEncoded = AtomicLong(0)
    @Volatile private var forceKeyframe = false
    @Volatile private var lastBitrateUpdateMs = 0L
    @Volatile private var lastAppliedBitrateBps = 0
    @Volatile private var lastPliMs = 0L
    @Volatile private var recentPliCount = 0
    @Volatile private var lastPliWindowStartMs = 0L
    @Volatile private var lastStableRampMs = 0L

    private class ActiveSession(
        val id: String,
        val clientId: String,
        val clientIp: String,
        val nativeHandle: Long,
        var fps: Int,
        var maxBitrateMbps: Double,
        @Volatile var connected: Boolean = false,
    )

    init {
        val (rawW, rawH, dpi) = currentScreenMetrics()
        val maxDim = if (hostResolution.maxDim > 0) hostResolution.maxDim.toFloat() else maxOf(rawW, rawH).toFloat()
        val scale = minOf(1f, maxDim / maxOf(rawW, rawH).toFloat())
        captureWidth = ((rawW * scale).toInt() / 16) * 16
        captureHeight = ((rawH * scale).toInt() / 16) * 16
        if (captureWidth < 160) captureWidth = 160
        if (captureHeight < 160) captureHeight = 160
        captureDpi = dpi

        val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mpm.getMediaProjection(Activity.RESULT_OK, projectionData)
            ?: error("MediaProjection permission denied or unavailable")
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "MediaProjection stopped by system (releasing=${releasing.get()})")
                encoding.set(false)
                if (!releasing.get()) {
                    onProjectionStopped()
                }
            }
        }, mainHandler)
        // Lazy capture: encoder & VirtualDisplay start only once a viewer connects.
        notifyState()
    }

    private fun ensureCapturePipelineStarted() = synchronized(pipelineLock) {
        if (encoding.get() && encoder != null) return@synchronized
        val projection = mediaProjection ?: return@synchronized
        val mime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val bitrateBps = defaultBitrateMbps.coerceIn(1, 30) * 1_000_000
        lastAppliedBitrateBps = bitrateBps
        val format = MediaFormat.createVideoFormat(mime, captureWidth, captureHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, captureFps)
            setInteger(MediaFormat.KEY_OPERATING_RATE, maxOf(captureFps, 120))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
            if (useHevc) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
            } else {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            }
            setInteger(MediaFormat.KEY_LATENCY, 0)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }

        val preferredHwName = if (useHevc) hevcHwName else h264HwName
        val codec = runCatching {
            val c = if (preferredHwName != null) {
                MediaCodec.createByCodecName(preferredHwName)
            } else {
                MediaCodec.createEncoderByType(mime)
            }
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c
        }.getOrElse {
            useHevc = false
            val fallback = if (h264HwName != null) {
                MediaCodec.createByCodecName(h264HwName)
            } else {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
            val fallbackFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, captureWidth, captureHeight
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_FRAME_RATE, captureFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
            fallback.configure(fallbackFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            fallback
        }
        val surface = codec.createInputSurface()
        codec.start()
        encoder = codec
        encoderSurface = surface
        csdBytes = ByteArray(0)

        val vd = virtualDisplay
        if (vd == null) {
            virtualDisplay = projection.createVirtualDisplay(
                "TailRemoteHost",
                captureWidth,
                captureHeight,
                captureDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface,
                null,
                mainHandler,
            )
        } else {
            vd.setSurface(surface)
        }

        encoding.set(true)
        forceKeyframe = true
        encodeThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            drainEncoder(codec)
        }, "TailRemote-Encode").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        Log.i(TAG, "Capture pipeline started (${if (useHevc) "HEVC" else "H.264"} ${captureWidth}x${captureHeight})")
        notifyState()
    }

    private fun stopCapturePipeline() = synchronized(pipelineLock) {
        if (!encoding.get() && encoder == null) return@synchronized
        encoding.set(false)
        encodeThread?.join(500)
        encodeThread = null
        runCatching { virtualDisplay?.setSurface(null) }
        runCatching { encoder?.stop() }
        runCatching { encoder?.release() }
        encoder = null
        encoderSurface?.release()
        encoderSurface = null
        Log.i(TAG, "Capture pipeline paused (no viewers)")
    }

    private fun drainEncoder(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var firstPtsUs = -1L
        var scratch = ByteArray(256 * 1024)
        while (encoding.get()) {
            if (forceKeyframe) {
                forceKeyframe = false
                runCatching {
                    val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                    codec.setParameters(b)
                }
            }
            val idx = runCatching { codec.dequeueOutputBuffer(info, 4_000L) }.getOrDefault(-1)
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val fmt = codec.outputFormat
                val csd0 = fmt.getByteBuffer("csd-0")
                val csd1 = fmt.getByteBuffer("csd-1")
                val buf = java.io.ByteArrayOutputStream()
                if (csd0 != null) {
                    val b0 = ByteArray(csd0.remaining())
                    csd0.duplicate().get(b0)
                    buf.write(b0)
                }
                if (csd1 != null) {
                    val b1 = ByteArray(csd1.remaining())
                    csd1.duplicate().get(b1)
                    buf.write(b1)
                }
                if (buf.size() > 0) csdBytes = buf.toByteArray()
                continue
            }
            if (idx < 0) continue
            val outBuf = codec.getOutputBuffer(idx)
            if (outBuf != null && info.size > 0) {
                val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                val isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                outBuf.position(info.offset)
                outBuf.limit(info.offset + info.size)

                if (isConfig) {
                    val cfgBytes = ByteArray(info.size)
                    outBuf.get(cfgBytes)
                    csdBytes = cfgBytes
                } else {
                    if (firstPtsUs < 0L) firstPtsUs = info.presentationTimeUs
                    val pts90khz = ((info.presentationTimeUs - firstPtsUs).coerceAtLeast(0L) * 90L) / 1000L
                    val h265Flag = if (useHevc) 1 else 0
                    val hasParamSet = if (useHevc) {
                        info.size >= 5 && ((outBuf.get(info.offset + 4).toInt() shr 1) and 0x3F) == 32
                    } else {
                        info.size >= 5 && (outBuf.get(info.offset + 4).toInt() and 0x1F) == 7
                    }
                    val needCsd = isKey && csdBytes.isNotEmpty() && !hasParamSet
                    val keyFlag = if (isKey) 1 else 0
                    if (!needCsd && outBuf.isDirect) {
                        for (session in sessions.values) {
                            if (session.connected) {
                                TailRtcHostNative.nativeSendVideoBuffer(
                                    session.nativeHandle, h265Flag, outBuf, info.offset, info.size, pts90khz, keyFlag
                                )
                            }
                        }
                    } else {
                        val totalLen = if (needCsd) csdBytes.size + info.size else info.size
                        if (scratch.size < totalLen) scratch = ByteArray(totalLen + 64 * 1024)
                        val writeOff = if (needCsd) {
                            System.arraycopy(csdBytes, 0, scratch, 0, csdBytes.size)
                            csdBytes.size
                        } else 0
                        outBuf.get(scratch, writeOff, info.size)
                        for (session in sessions.values) {
                            if (session.connected) {
                                TailRtcHostNative.nativeSendVideoFrame(
                                    session.nativeHandle, h265Flag, scratch, 0, totalLen, pts90khz, keyFlag
                                )
                            }
                        }
                    }
                    framesEncoded.incrementAndGet()
                    maybeRampBitrateUp()
                }
            }
            runCatching { codec.releaseOutputBuffer(idx, false) }
        }
    }

    override fun getToken(): String = getTokenFn()

    override fun getDevice(callerIp: String): HostDeviceResponse = HostDeviceResponse(
        service = "tailremote",
        name = getHostNameFn().ifBlank { NetworkUtils.deviceDisplayName() },
        deviceType = NetworkUtils.deviceType(context),
        language = "en",
        viewing = sessions.values.any { it.clientIp == callerIp },
    )

    override fun getStatus(callerIp: String): HostStatusResponse {
        val (rawW, rawH, _) = currentScreenMetrics()
        val displayName = getHostNameFn().ifBlank { NetworkUtils.deviceDisplayName() }
        return HostStatusResponse(
            name = displayName,
            platform = "android",
            deviceType = NetworkUtils.deviceType(context),
            url = hostUrlProvider(),
            screenRecording = mediaProjection != null,
            accessibility = TailRemoteAccessibilityService.instance != null,
            codecs = if (useHevc) listOf("H265") else listOf("H264"),
            sameDevice = false,
            displays = listOf(
                HostDisplay(
                    id = "0",
                    name = "$displayName Screen",
                    width = captureWidth,
                    height = captureHeight,
                    pixelWidth = rawW,
                    pixelHeight = rawH,
                    refreshRate = captureFps,
                    primary = true,
                    cursorBaked = false,
                )
            ),
            connections = sessions.values.count { it.connected },
            sessions = sessions.values.map {
                HostSessionSummary(
                    id = it.id,
                    clientIp = it.clientIp,
                    direct = true,
                    connectionState = if (it.connected) "connected" else "connecting",
                    iceState = if (it.connected) "connected" else "checking",
                    width = captureWidth,
                    height = captureHeight,
                    fps = it.fps,
                    framesEncoded = framesEncoded.get(),
                    encoder = "MediaCodec+TailRTC",
                )
            },
        )
    }

    override fun handleOffer(callerIp: String, localIp: String?, request: OfferRequest): Result<OfferResponse> = runCatching {
        if (callerIp != "wan" && !authorizeClient(callerIp, request.clientId, request.callerName)) {
            error("Connection denied by host")
        }

        // Replace any stale session from the same client ID so reconnects never double-count.
        if (request.clientId.isNotBlank() && request.clientId != "wan") {
            val staleIds = sessions.values
                .filter { it.clientId == request.clientId }
                .map { it.id }
            staleIds.forEach { oldId ->
                val old = sessions.remove(oldId)
                if (old != null) {
                    old.connected = false
                    closeExecutor.execute { TailRtcHostNative.nativeDestroy(old.nativeHandle) }
                }
            }
        }

        val sid = UUID.randomUUID().toString().replace("-", "").take(16)
        val maxBps = ((request.maxBitrateMbps ?: defaultBitrateMbps.toDouble()) * 1_000_000.0)
            .toInt()
            .coerceIn(500_000, 30_000_000)
        val minBps = if (adaptiveQuality) {
            (maxBps / 6).coerceAtLeast(300_000).coerceAtMost(maxBps)
        } else {
            (maxBps / 2).coerceAtLeast(500_000).coerceAtMost(maxBps)
        }
        val activeCodecName = if (useHevc) "H265" else "H264"
        Log.i(TAG, "Handling offer from $callerIp codec=$activeCodecName bps=$minBps..$maxBps")

        lateinit var sessionRef: ActiveSession
        val cb = object : TailRtcHostCallback {
            override fun onConnected() {
                Log.i(TAG, "Session $sid connected ($callerIp)")
                sessionRef.connected = true
                lastStableRampMs = System.currentTimeMillis()
                ensureCapturePipelineStarted()
                forceKeyframe = true
                notifyState()
            }
            override fun onDisconnected() {
                Log.i(TAG, "Session $sid disconnected ($callerIp)")
                sessionRef.connected = false
                if (sessions.remove(sid, sessionRef)) {
                    closeExecutor.execute { TailRtcHostNative.nativeDestroy(sessionRef.nativeHandle) }
                }
                if (sessions.values.none { it.connected }) {
                    closeExecutor.execute { stopCapturePipeline() }
                }
                notifyState()
            }
            override fun onRequestKeyframe() {
                forceKeyframe = true
                if (adaptiveQuality) {
                    val now = System.currentTimeMillis()
                    lastPliMs = now
                    if (now - lastPliWindowStartMs > 2_000L) {
                        lastPliWindowStartMs = now
                        recentPliCount = 1
                    } else {
                        recentPliCount++
                        if (recentPliCount >= 2) {
                            recentPliCount = 0
                            val stepped = (lastAppliedBitrateBps * 80) / 100
                            applyBitrate(stepped.coerceIn(minBps, maxBps))
                        }
                    }
                }
            }
            override fun onTargetBitrate(bitrateBps: Int) {
                val target = bitrateBps.coerceIn(minBps, maxBps)
                val now = System.currentTimeMillis()
                val prev = lastAppliedBitrateBps
                val deltaRatio = if (prev > 0) abs(target - prev).toFloat() / prev.toFloat() else 1f
                val threshold = if (adaptiveQuality) 0.15f else 0.30f
                val cooldown = if (adaptiveQuality) 1_000L else 2_000L
                if (deltaRatio >= threshold && now - lastBitrateUpdateMs >= cooldown) {
                    applyBitrate(target)
                }
            }
            override fun onDataChannelOpen(label: String) {
                if (label == "input") {
                    // Android MediaProjection frames do NOT bake a cursor, so tell the browser to SHOW its cursor.
                    val cursorEmbedded = TailRemoteWireProtocol.encodeCursorEmbedded(false)
                    TailRtcHostNative.nativeSendDataBinary(sessionRef.nativeHandle, cursorEmbedded)
                    val shape = "default".toByteArray(Charsets.UTF_8)
                    val shapeMsg = ByteArray(2 + shape.size)
                    shapeMsg[0] = TailRemoteWireProtocol.OP_CURSOR_SHAPE
                    shapeMsg[1] = shape.size.toByte()
                    System.arraycopy(shape, 0, shapeMsg, 2, shape.size)
                    TailRtcHostNative.nativeSendDataBinary(sessionRef.nativeHandle, shapeMsg)
                }
            }
            override fun onDataChannelMessage(data: ByteArray) {
                val event = TailRemoteWireProtocol.decodeClientEvent(data)
                if (event != null) {
                    TailRemoteAccessibilityService.instance?.handleClientEvent(event)
                } else {
                    val text = String(data, Charsets.UTF_8)
                    val action = AndroidRemoteAction.fromWire(text)
                    if (action != null) {
                        TailRemoteAccessibilityService.instance?.performRemoteAction(action)
                    } else if (text == "request-keyframe") {
                        forceKeyframe = true
                    }
                }
            }
        }

        val handle = TailRtcHostNative.nativeCreate(cb, minBps, maxBps, 0)
        check(handle != 0L) { "TailRTC native init failed" }
        sessionRef = ActiveSession(
            id = sid,
            clientId = request.clientId,
            clientIp = callerIp,
            nativeHandle = handle,
            fps = request.fps,
            maxBitrateMbps = request.maxBitrateMbps ?: defaultBitrateMbps.toDouble(),
        )

        val allIps = NetworkUtils.allHostIpsCsv()
        val hostIp = if (localIp.isNullOrBlank() || localIp == "0.0.0.0") {
            allIps
        } else {
            (listOf(localIp) + allIps.split(",")).distinct().take(7).joinToString(",")
        }
        val answerSdp = TailRtcHostNative.nativeHandleOffer(handle, request.sdp, hostIp, activeCodecName)
        if (answerSdp.isNullOrBlank()) {
            TailRtcHostNative.nativeDestroy(handle)
            error("TailRTC SDP negotiation failed")
        }

        sessions[sid] = sessionRef
        notifyState()
        OfferResponse(sessionID = sid, sdp = answerSdp)
    }

    override fun deleteSession(callerIp: String, sessionId: String): Boolean = closeSession(sessionId)

    override fun getSessionStats(callerIp: String, sessionId: String): SessionStatsResponse? {
        val s = sessions[sessionId] ?: return null
        return SessionStatsResponse(
            encoderImplementation = "MediaCodec+TailRTC",
            powerEfficientEncoder = true,
            framesEncoded = framesEncoded.get(),
            frameWidth = captureWidth,
            frameHeight = captureHeight,
            targetBitrate = (s.maxBitrateMbps * 1_000_000).toLong(),
            maxBitrate = (s.maxBitrateMbps * 1_000_000).toLong(),
            captureFps = s.fps,
        )
    }

    override fun updateSessionStream(
        callerIp: String,
        sessionId: String,
        request: StreamUpdateRequest,
    ): Boolean {
        val s = sessions[sessionId] ?: return false
        request.fps?.let { s.fps = it.coerceIn(15, 60) }
        if (request.updateBitrate && request.maxBitrateMbps != null) {
            s.maxBitrateMbps = request.maxBitrateMbps.coerceIn(2.0, 30.0)
            val bps = (s.maxBitrateMbps * 1_000_000.0).toInt()
            val floor = (bps / 4).coerceAtLeast(300_000).coerceAtMost(bps)
            TailRtcHostNative.nativeSetBitrateLimits(s.nativeHandle, floor, bps)
        }
        return true
    }

    override fun getClipboard(): String {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        return cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
    }

    override fun setClipboard(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TailRemote", text))
    }

    private fun closeSession(sid: String): Boolean {
        val s = sessions.remove(sid) ?: return false
        TailRtcHostNative.nativeDestroy(s.nativeHandle)
        notifyState()
        return true
    }

    private fun applyBitrate(targetBps: Int) {
        lastAppliedBitrateBps = targetBps
        lastBitrateUpdateMs = System.currentTimeMillis()
        runCatching {
            val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBps) }
            encoder?.setParameters(b)
        }
        notifyState()
    }

    private fun maybeRampBitrateUp() {
        if (!adaptiveQuality || sessions.values.none { it.connected }) return
        val maxBps = defaultBitrateMbps.coerceIn(1, 30) * 1_000_000
        if (lastAppliedBitrateBps >= maxBps) return
        val now = System.currentTimeMillis()
        if (now - lastPliMs >= 4_000L && now - lastStableRampMs >= 4_000L) {
            lastStableRampMs = now
            val next = ((lastAppliedBitrateBps * 115) / 100).coerceAtMost(maxBps)
            if (next > lastAppliedBitrateBps) applyBitrate(next)
        }
    }

    private fun notifyState() {
        val activeCount = sessions.values.count { it.connected }
        onStateChanged(
            activeCount,
            sessions.values.lastOrNull { it.connected }?.clientIp,
            if (useHevc) "HEVC" else "H.264",
            captureWidth,
            captureHeight,
            lastAppliedBitrateBps / 1_000_000f,
        )
    }

    private fun currentScreenMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val m = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(m)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), m.densityDpi)
        } else {
            Triple(m.widthPixels, m.heightPixels, m.densityDpi)
        }
    }

    fun release() {
        releasing.set(true)
        sessions.keys.toList().forEach { closeSession(it) }
        stopCapturePipeline()
        closeExecutor.shutdown()
        virtualDisplay?.release()
        virtualDisplay = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    companion object {
        private const val TAG = "TailRemoteHostEngine"

        private fun findHardwareCodecName(mime: String, isEncoder: Boolean): String? = runCatching {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
                info.isEncoder == isEncoder &&
                    info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                    (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isHardwareAccelerated)
            }?.name
        }.getOrNull()

        private fun hasHardwareEncoder(mime: String): Boolean =
            findHardwareCodecName(mime, isEncoder = true) != null

        private fun shouldUseHevc(pref: CodecPreference, hwHevc: Boolean): Boolean = when (pref) {
            CodecPreference.H264 -> false
            CodecPreference.H265, CodecPreference.AUTO -> hwHevc
        }
    }
}
