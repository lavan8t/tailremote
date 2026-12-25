package com.tailremote.android.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.UUID

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "tailremote_prefs")

class PreferencesStore(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    private object Keys {
        val CLIENT_ID = stringPreferencesKey("client_id")
        val DEVICE_NAME = stringPreferencesKey("device_name")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val PERMANENT_DEVICE_ID = stringPreferencesKey("permanent_device_id")
        val HOST_PORT = intPreferencesKey("host_port")
        val HOST_TOKEN = stringPreferencesKey("host_token")
        val HOST_FPS = intPreferencesKey("host_fps")
        val HOST_BITRATE = intPreferencesKey("host_bitrate")
        val HOST_CODEC = stringPreferencesKey("host_codec")
        val HOST_RESOLUTION = stringPreferencesKey("host_resolution")
        val ADAPTIVE_QUALITY = booleanPreferencesKey("adaptive_quality")
        val ADVERTISE_MDNS = booleanPreferencesKey("advertise_mdns")
        val VIEWER_PRESET = stringPreferencesKey("viewer_preset")
        val VIEWER_CODEC = stringPreferencesKey("viewer_codec")
        val VIEWER_AUDIO = booleanPreferencesKey("viewer_audio")
        val POINTER_MODE = stringPreferencesKey("pointer_mode")
        val HAPTICS_ENABLED = booleanPreferencesKey("haptics_enabled")
        val HAPTICS_STRENGTH = stringPreferencesKey("haptics_strength")
        val SAVED_HOSTS = stringPreferencesKey("saved_hosts")
    }

    val settings: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            clientId = prefs[Keys.CLIENT_ID].orEmpty(),
            deviceName = prefs[Keys.DEVICE_NAME].orEmpty(),
            onboardingDone = prefs[Keys.ONBOARDING_DONE] ?: false,
            permanentDeviceId = prefs[Keys.PERMANENT_DEVICE_ID].orEmpty(),
            hostPort = prefs[Keys.HOST_PORT] ?: 7444,
            hostToken = prefs[Keys.HOST_TOKEN].orEmpty(),
            hostFps = prefs[Keys.HOST_FPS] ?: 60,
            hostBitrateMbps = prefs[Keys.HOST_BITRATE] ?: 10,
            hostCodec = prefs[Keys.HOST_CODEC]
                ?.let { runCatching { CodecPreference.valueOf(it) }.getOrNull() }
                ?: CodecPreference.AUTO,
            hostResolution = prefs[Keys.HOST_RESOLUTION]
                ?.let { runCatching { HostResolution.valueOf(it) }.getOrNull() }
                ?: HostResolution.AUTO,
            adaptiveQuality = prefs[Keys.ADAPTIVE_QUALITY] ?: true,
            advertiseMdns = prefs[Keys.ADVERTISE_MDNS] ?: true,
            viewerPreset = prefs[Keys.VIEWER_PRESET]
                ?.let { runCatching { StreamPreset.valueOf(it) }.getOrNull() }
                ?: StreamPreset.BALANCED,
            viewerCodec = prefs[Keys.VIEWER_CODEC]
                ?.let { runCatching { CodecPreference.valueOf(it) }.getOrNull() }
                ?: CodecPreference.AUTO,
            viewerAudio = prefs[Keys.VIEWER_AUDIO] ?: false,
            pointerMode = prefs[Keys.POINTER_MODE]
                ?.let { runCatching { PointerMode.valueOf(it) }.getOrNull() }
                ?: PointerMode.DIRECT,
            hapticsEnabled = prefs[Keys.HAPTICS_ENABLED] ?: true,
            hapticsStrength = prefs[Keys.HAPTICS_STRENGTH] ?: "SUBTLE",
        )
    }

    val savedHosts: Flow<List<SavedHost>> = context.dataStore.data.map { prefs ->
        val raw = prefs[Keys.SAVED_HOSTS] ?: return@map emptyList()
        runCatching { json.decodeFromString<List<SavedHost>>(raw) }.getOrDefault(emptyList())
    }

    suspend fun ensureInitialized(): AppSettings {
        val current = settings.first()
        if (current.clientId.isBlank() || current.hostToken.isBlank() || current.permanentDeviceId.isBlank()) {
            val newClientId = current.clientId.ifBlank { UUID.randomUUID().toString() }
            val newToken = current.hostToken.ifBlank { generateToken() }
            val newDeviceId = current.permanentDeviceId.ifBlank { generateDeviceId() }
            context.dataStore.edit { prefs ->
                prefs[Keys.CLIENT_ID] = newClientId
                prefs[Keys.HOST_TOKEN] = newToken
                prefs[Keys.PERMANENT_DEVICE_ID] = newDeviceId
            }
            return current.copy(
                clientId = newClientId,
                hostToken = newToken,
                permanentDeviceId = newDeviceId,
            )
        }
        return current
    }

    suspend fun completeOnboarding(name: String) {
        val cleaned = name.trim().take(40)
        context.dataStore.edit { prefs ->
            if (cleaned.isNotEmpty()) prefs[Keys.DEVICE_NAME] = cleaned
            prefs[Keys.ONBOARDING_DONE] = true
        }
    }

    suspend fun updateDeviceName(name: String) {
        val cleaned = name.trim().take(40)
        context.dataStore.edit { prefs ->
            prefs[Keys.DEVICE_NAME] = cleaned
        }
    }

    suspend fun resetPermanentDeviceId(): String {
        val next = generateDeviceId()
        context.dataStore.edit { it[Keys.PERMANENT_DEVICE_ID] = next }
        return next
    }

    suspend fun rotateHostToken(): String {
        val next = generateToken()
        context.dataStore.edit { it[Keys.HOST_TOKEN] = next }
        return next
    }

    suspend fun updateHostConfig(
        port: Int,
        fps: Int,
        bitrateMbps: Int,
        advertiseMdns: Boolean,
        hostCodec: CodecPreference = CodecPreference.AUTO,
        hostResolution: HostResolution = HostResolution.AUTO,
        adaptiveQuality: Boolean = true,
    ) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HOST_PORT] = port.coerceIn(1024, 65535)
            prefs[Keys.HOST_FPS] = fps
            prefs[Keys.HOST_BITRATE] = bitrateMbps.coerceIn(1, 30)
            prefs[Keys.HOST_CODEC] = hostCodec.name
            prefs[Keys.HOST_RESOLUTION] = hostResolution.name
            prefs[Keys.ADAPTIVE_QUALITY] = adaptiveQuality
            prefs[Keys.ADVERTISE_MDNS] = advertiseMdns
        }
    }

    suspend fun updateViewerPreset(preset: StreamPreset) {
        context.dataStore.edit { it[Keys.VIEWER_PRESET] = preset.name }
    }

    suspend fun updateViewerCodec(codec: CodecPreference) {
        context.dataStore.edit { it[Keys.VIEWER_CODEC] = codec.name }
    }

    suspend fun updateViewerAudio(enabled: Boolean) {
        context.dataStore.edit { it[Keys.VIEWER_AUDIO] = enabled }
    }

    suspend fun updatePointerMode(mode: PointerMode) {
        context.dataStore.edit { it[Keys.POINTER_MODE] = mode.name }
    }

    suspend fun updateHaptics(enabled: Boolean, strength: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.HAPTICS_ENABLED] = enabled
            prefs[Keys.HAPTICS_STRENGTH] = strength
        }
    }

    suspend fun upsertSavedHost(host: SavedHost) {
        context.dataStore.edit { prefs ->
            val list = prefs[Keys.SAVED_HOSTS]
                ?.let { runCatching { json.decodeFromString<List<SavedHost>>(it) }.getOrNull() }
                .orEmpty()
                .filterNot { it.url.equals(host.url, ignoreCase = true) }
            val updated = (listOf(host) + list).take(20)
            prefs[Keys.SAVED_HOSTS] = json.encodeToString(updated)
        }
    }

    suspend fun removeSavedHost(url: String) {
        context.dataStore.edit { prefs ->
            val list = prefs[Keys.SAVED_HOSTS]
                ?.let { runCatching { json.decodeFromString<List<SavedHost>>(it) }.getOrNull() }
                .orEmpty()
                .filterNot { it.url.equals(url, ignoreCase = true) }
            prefs[Keys.SAVED_HOSTS] = json.encodeToString(list)
        }
    }

    companion object {
        fun generateToken(): String {
            val bytes = ByteArray(12)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun generateDeviceId(): String {
            val rng = SecureRandom()
            val num = (Math.floorMod(rng.nextLong(), 900_000_000_000L)) + 100_000_000_000L
            return num.toString().chunked(4).joinToString(" ")
        }
    }
}
