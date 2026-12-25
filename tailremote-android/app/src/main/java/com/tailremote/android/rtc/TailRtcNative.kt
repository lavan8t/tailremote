package com.tailremote.android.rtc

interface TailRtcHostCallback {
    fun onConnected()
    fun onDisconnected()
    fun onRequestKeyframe()
    fun onTargetBitrate(bitrateBps: Int)
    fun onDataChannelOpen(label: String)
    fun onDataChannelMessage(data: ByteArray)
}

interface TailRtcClientCallback {
    fun onConnected()
    fun onDisconnected()
    fun onDataChannelOpen(label: String)
    fun onDataChannelMessage(data: ByteArray, isBinary: Boolean)
    fun onVideoFrame(isH265: Boolean, annexB: java.nio.ByteBuffer, rtpTs90khz: Long, isKeyframe: Boolean)
}

object TailRtcHostNative {
    init {
        System.loadLibrary("tailrtc_android")
    }

    external fun nativeCreate(
        callback: TailRtcHostCallback,
        minBitrateBps: Int,
        maxBitrateBps: Int,
        tailscaleOnly: Int,
    ): Long

    external fun nativeHandleOffer(
        handle: Long,
        offerSdp: String,
        hostIp: String,
        preferredCodec: String?,
    ): String?

    external fun nativeSendVideoFrame(
        handle: Long,
        isH265: Int,
        data: ByteArray,
        offset: Int,
        len: Int,
        pts90khz: Long,
        isKeyframe: Int,
    ): Int

    external fun nativeSendVideoBuffer(
        handle: Long,
        isH265: Int,
        directBuffer: java.nio.ByteBuffer,
        offset: Int,
        len: Int,
        pts90khz: Long,
        isKeyframe: Int,
    ): Int

    external fun nativeSendDataBinary(handle: Long, data: ByteArray): Int
    external fun nativeSetBitrateLimits(handle: Long, minBps: Int, maxBps: Int)
    external fun nativeDestroy(handle: Long)
}

object TailRtcClientNative {
    init {
        System.loadLibrary("tailrtc_android")
    }

    external fun nativeCreate(callback: TailRtcClientCallback, preferH265: Boolean): Long
    external fun nativeCreateOffer(handle: Long, localIp: String?, globalIpv6: String?): String?
    external fun nativeSetAnswer(handle: Long, answerSdp: String): Int
    external fun nativeSendBinary(handle: Long, data: ByteArray, unordered: Boolean): Int
    external fun nativeSendText(handle: Long, text: String): Int
    external fun nativeRequestKeyframe(handle: Long)
    external fun nativeIsLocalPath(handle: Long): Boolean
    external fun nativeGetLastRxAgeMs(handle: Long): Long
    external fun nativeDestroy(handle: Long)
}
