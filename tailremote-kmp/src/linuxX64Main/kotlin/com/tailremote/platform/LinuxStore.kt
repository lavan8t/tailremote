@file:OptIn(ExperimentalForeignApi::class)

package com.tailremote.platform

import com.tailremote.data.AppSettings
import com.tailremote.data.SavedHost
import com.tailremote.nativebridge.tr_file_read_all
import com.tailremote.nativebridge.tr_file_write_all
import com.tailremote.nativebridge.tr_hostname
import com.tailremote.nativebridge.tr_mkdir_p
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import platform.posix.getenv

object LinuxStore {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val configDir: String by lazy {
        val xdg = getenv("XDG_CONFIG_HOME")?.toKString()?.takeIf { it.isNotBlank() }
        val base = xdg ?: "${getenv("HOME")?.toKString() ?: "/tmp"}/.config"
        "$base/tailremote".also { tr_mkdir_p(it) }
    }

    private val settingsPath: String get() = "$configDir/settings.json"
    private val savedPath: String get() = "$configDir/saved_hosts.json"

    fun systemHostname(): String = memScoped {
        val buf = allocArray<ByteVar>(128)
        tr_hostname(buf, 128u)
        buf.toKString().ifBlank { "Linux" }
    }

    fun loadSettings(): AppSettings {
        val raw = readFile(settingsPath) ?: return AppSettings(deviceName = systemHostname())
        val parsed = runCatching { json.decodeFromString<AppSettings>(raw) }.getOrNull()
            ?: return AppSettings(deviceName = systemHostname())
        return if (parsed.deviceName.isBlank()) parsed.copy(deviceName = systemHostname()) else parsed
    }

    fun saveSettings(settings: AppSettings) {
        tr_file_write_all(settingsPath, json.encodeToString(settings))
    }

    fun loadSavedHosts(): List<SavedHost> {
        val raw = readFile(savedPath) ?: return emptyList()
        return runCatching { json.decodeFromString<List<SavedHost>>(raw) }.getOrDefault(emptyList())
    }

    fun saveSavedHosts(list: List<SavedHost>) {
        tr_file_write_all(savedPath, json.encodeToString(list.take(20)))
    }

    private fun readFile(path: String): String? = memScoped {
        val buf = allocArray<ByteVar>(65536)
        val n = tr_file_read_all(path, buf, 65536u)
        if (n <= 0) null else buf.toKString()
    }
}
