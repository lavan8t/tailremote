package com.tailremote.data

import kotlinx.serialization.Serializable

@Serializable
data class SavedHost(
    val id: String,
    val name: String,
    val code: String,
    val lastConnectedMs: Long = 0L,
)

@Serializable
data class RelayEnvelope(
    val type: String, // "offer" | "answer" | "denied"
    val sdp: String,
    val fps: Int = 60,
    val bitrateMbps: Double? = null,
    val codec: String? = null,
    val hostName: String = "",
    val callerName: String = "",
    val localIps: List<String> = emptyList(),
    val httpPort: Int = 7444,
    val width: Int = 0,
    val height: Int = 0,
)

@Serializable
enum class StreamPreset(
    val label: String,
    val fps: Int,
    val maxBitrateMbps: Double,
) {
    DATA_SAVER("Low", 30, 3.0),
    BALANCED("Balanced", 60, 12.0),
    MAXXING("High", 60, 30.0),
}

@Serializable
enum class CodecPreference(val label: String, val wireValue: String?) {
    AUTO("Auto", null),
    H265("HEVC", "H265"),
    H264("H.264", "H264"),
}

@Serializable
enum class HostResolution(val label: String, val maxDim: Int) {
    AUTO("Auto", 1280),
    HD("720p", 1280),
    FHD("1080p", 1920),
    NATIVE("Native", 0),
}

@Serializable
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

@Serializable
data class AppSettings(
    val deviceName: String = "",
    val onboardingDone: Boolean = false,
    val hostFps: Int = 60,
    val hostBitrateMbps: Int = 10,
    val hostCodec: CodecPreference = CodecPreference.H264,
    val hostResolution: HostResolution = HostResolution.AUTO,
    val adaptiveQuality: Boolean = true,
    val viewerPreset: StreamPreset = StreamPreset.BALANCED,
    val viewerCodec: CodecPreference = CodecPreference.AUTO,
    val pointerMode: PointerMode = PointerMode.DIRECT,
)

data class IncomingConnectionRequest(
    val requestId: String,
    val source: String,
)

data class HostRuntimeState(
    val running: Boolean = false,
    val shareCode: String = "",
    val activeSessions: Int = 0,
    val activeCodec: String = "H.264",
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val activeBitrateMbps: Float = 0f,
    val pendingAuthRequest: IncomingConnectionRequest? = null,
    val error: String? = null,
)

enum class ViewerPhase {
    IDLE,
    CONNECTING,
    CONNECTED,
    DISCONNECTED,
    ERROR,
}

data class ViewerConnectionState(
    val phase: ViewerPhase = ViewerPhase.IDLE,
    val hostName: String = "",
    val code: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val isLocalPath: Boolean = false,
    val attempt: Int = 0,
    val error: String? = null,
)
