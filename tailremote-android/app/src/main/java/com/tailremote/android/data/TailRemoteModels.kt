package com.tailremote.android.data

import kotlinx.serialization.Serializable

@Serializable
data class SavedHost(
    val id: String,
    val name: String,
    val url: String,
    val token: String = "",
    val platform: String = "unknown",
    val deviceType: String = "desktop",
    val lastConnectedMs: Long = 0L,
)

@Serializable
data class HostDisplay(
    val id: String = "0",
    val name: String = "Primary Display",
    val width: Int = 1920,
    val height: Int = 1080,
    val pixelWidth: Int = 1920,
    val pixelHeight: Int = 1080,
    val refreshRate: Int = 60,
    val primary: Boolean = true,
    val isVirtual: Boolean = false,
    val cursorBaked: Boolean = false,
)

@Serializable
data class HostSessionSummary(
    val id: String = "",
    val clientIp: String = "",
    val direct: Boolean = true,
    val connectionState: String = "connecting",
    val iceState: String = "checking",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 60,
    val framesEncoded: Long = 0,
    val encoder: String = "",
)

@Serializable
data class HostDeviceResponse(
    val service: String = "",
    val name: String = "",
    val deviceType: String = "desktop",
    val language: String = "en",
    val viewing: Boolean = false,
)

@Serializable
data class HostStatusResponse(
    val name: String = "",
    val platform: String = "",
    val deviceType: String = "desktop",
    val url: String = "",
    val screenRecording: Boolean = false,
    val accessibility: Boolean = false,
    val codecs: List<String> = emptyList(),
    val sameDevice: Boolean = false,
    val displays: List<HostDisplay> = emptyList(),
    val connections: Int = 0,
    val sessions: List<HostSessionSummary> = emptyList(),
)

@Serializable
data class OfferRequest(
    val sdp: String,
    val displayID: String,
    val fps: Int = 60,
    val audio: Boolean = false,
    val showCursor: Boolean = false,
    val clientId: String,
    val callerName: String = "",
    val maxBitrateMbps: Double? = null,
    val codec: String? = null,
    val preferredCodec: String? = null,
    val maxWidth: Int? = null,
    val maxHeight: Int? = null,
)

@Serializable
data class OfferResponse(
    val sessionID: String,
    val sdp: String,
)

@Serializable
data class AuthRequest(
    val token: String,
)

@Serializable
data class StreamUpdateRequest(
    val fps: Int? = null,
    val updateBitrate: Boolean = false,
    val maxBitrateMbps: Double? = null,
    val showCursor: Boolean? = null,
)

@Serializable
data class ClipboardPayload(
    val text: String = "",
)

@Serializable
data class ApiErrorResponse(
    val error: String = "",
    val code: String? = null,
    val authRequired: Boolean = false,
)

@Serializable
data class SessionStatsResponse(
    val encoderImplementation: String = "",
    val powerEfficientEncoder: Boolean = true,
    val framesEncoded: Long = 0,
    val frameWidth: Int = 0,
    val frameHeight: Int = 0,
    val targetBitrate: Long = 0,
    val maxBitrate: Long = 0,
    val captureFps: Int = 60,
    val totalEncodeTime: Double = 0.0,
    val error: String = "",
)

enum class StreamPreset(
    val label: String,
    val fps: Int,
    val maxBitrateMbps: Double,
) {
    DATA_SAVER("Low", 30, 3.0),
    BALANCED("Balanced", 60, 12.0),
    MAXXING("High", 60, 30.0),
}

enum class CodecPreference(val label: String, val wireValue: String?) {
    AUTO("Auto", null),
    H265("HEVC", "H265"),
    H264("H.264", "H264"),
}

enum class HostResolution(val label: String, val maxDim: Int) {
    AUTO("Auto", 1280),
    HD("720p", 1280),
    FHD("1080p", 1920),
    NATIVE("Native", 0),
}

enum class PointerMode(val label: String) {
    DIRECT("Touch"),
    TRACKPAD("Trackpad"),
}

enum class AndroidRemoteAction(val wireName: String, val label: String) {
    BACK("back", "Back"),
    HOME("home", "Home"),
    RECENTS("recents", "Recents"),
    NOTIFICATIONS("notifications", "Shades"),
    QUICK_SETTINGS("quick_settings", "Quick"),
    LOCK("lock", "Lock"),
    POWER_DIALOG("power", "Power"),
    ;

    companion object {
        const val PREFIX = "android-action:"
        fun fromWire(text: String): AndroidRemoteAction? {
            if (!text.startsWith(PREFIX)) return null
            val name = text.removePrefix(PREFIX).trim().lowercase()
            return entries.firstOrNull { it.wireName == name }
        }
    }
}

data class DiscoveredHost(
    val id: String,
    val name: String,
    val url: String,
    val platform: String = "unknown",
    val deviceType: String = "desktop",
    val source: String = "LAN",
)

data class AppSettings(
    val clientId: String = "",
    val deviceName: String = "",
    val onboardingDone: Boolean = false,
    val permanentDeviceId: String = "",
    val hostPort: Int = 7444,
    val hostToken: String = "",
    val hostFps: Int = 60,
    val hostBitrateMbps: Int = 10,
    val hostCodec: CodecPreference = CodecPreference.AUTO,
    val hostResolution: HostResolution = HostResolution.AUTO,
    val adaptiveQuality: Boolean = true,
    val advertiseMdns: Boolean = true,
    val viewerPreset: StreamPreset = StreamPreset.BALANCED,
    val viewerCodec: CodecPreference = CodecPreference.AUTO,
    val viewerAudio: Boolean = false,
    val pointerMode: PointerMode = PointerMode.DIRECT,
    val hapticsEnabled: Boolean = true,
    val hapticsStrength: String = "SUBTLE",
)
