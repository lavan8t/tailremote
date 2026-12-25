package com.tailremote.android.network

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.net.URI

data class ParsedHostInput(
    val baseUrl: String,
    val token: String,
)

object NetworkUtils {
    /**
     * Checks if an IPv4 address belongs to the Tailscale CGNAT range (100.64.0.0/10).
     */
    fun isTailscaleIpv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        return o0 == 100 && o1 in 64..127
    }

    fun getLocalAddresses(): List<Pair<String, Boolean>> {
        val result = mutableListOf<Triple<String, Boolean, Int>>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.orEmpty().lowercase()
                val prio = when {
                    name.startsWith("tun") -> 3 // Tailscale
                    name.startsWith("wlan") || name.startsWith("ap") ||
                        name.startsWith("swlan") || name.startsWith("eth") -> 2 // Wi-Fi / hotspot / LAN
                    else -> 1 // Cellular (rmnet) etc.
                }
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val isTs = isTailscaleIpv4(ip) || name.startsWith("tun")
                        result += Triple(ip, isTs, if (isTs) 3 else prio)
                    }
                }
            }
        }
        return result.sortedByDescending { it.third }.map { it.first to it.second }
    }

    fun preferredHostIp(): String =
        getLocalAddresses().firstOrNull()?.first ?: "127.0.0.1"

    /** Comma-separated list of local IPv4 addresses (prioritizing Tailscale > Wi-Fi/hotspot > cellular). */
    fun allLocalIpv4Csv(maxCount: Int = 6): String =
        getLocalAddresses().map { it.first }.distinct().take(maxCount).joinToString(",")
            .ifBlank { "127.0.0.1" }

    /** Comma-separated list of local IPv4 addresses plus global IPv6 if present. */
    fun allHostIpsCsv(maxCount: Int = 7): String {
        val ips = getLocalAddresses().map { it.first }.distinct().toMutableList()
        preferredGlobalIpv6()?.let { v6 -> if (v6 !in ips) ips += v6 }
        return ips.take(maxCount).joinToString(",").ifBlank { "127.0.0.1" }
    }

    /**
     * Returns the first globally routable IPv6 address (excluding loopback, link-local,
     * site-local, multicast, and ULA fc00::/7), or null if unavailable.
     */
    fun preferredGlobalIpv6(): String? {
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr !is Inet6Address) continue
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                        addr.isSiteLocalAddress || addr.isMulticastAddress ||
                        addr.isAnyLocalAddress
                    ) continue
                    val raw = addr.address
                    // Exclude ULA (fc00::/7)
                    if (raw.size == 16 && (raw[0].toInt() and 0xFE) == 0xFC) continue
                    val ip = addr.hostAddress?.substringBefore('%') ?: continue
                    if (ip.isNotBlank()) return ip
                }
            }
        }
        return null
    }

    fun deviceDisplayName(): String {
        val mfr = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL
        return if (model.startsWith(mfr, ignoreCase = true)) model else "$mfr $model"
    }

    fun deviceType(context: Context): String {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return "tv"
        val sw = context.resources.configuration.smallestScreenWidthDp
        return if (sw >= 600) "tablet" else "phone"
    }

    /**
     * Parses user input such as:
     * - https://fed.tailed95e6.ts.net:7443
     * - http://192.168.1.50:7444/T/abcdef1234
     * - http://100.78.135.122:7444?token=abcdef1234
     * - 192.168.1.50:7444
     * - fed.tailed95e6.ts.net:7443
     */
    fun parseHostInput(raw: String, fallbackToken: String = ""): ParsedHostInput? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = when {
            trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.contains(".ts.net", ignoreCase = true) -> "https://$trimmed"
            else -> "http://$trimmed"
        }
        val uri = runCatching { URI(withScheme) }.getOrNull() ?: return null
        val host = uri.host ?: return null
        val scheme = uri.scheme?.lowercase() ?: "http"
        val defaultPort = if (scheme == "https") 443 else 80
        val portPart = if (uri.port != -1 && uri.port != defaultPort) ":${uri.port}" else ""
        val baseUrl = "$scheme://$host$portPart"

        var token = fallbackToken.trim()
        val path = uri.path.orEmpty()
        if (path.startsWith("/T/", ignoreCase = true)) {
            token = path.substring(3).substringBefore('/')
        }
        val query = uri.query.orEmpty()
        if (query.isNotEmpty()) {
            query.split("&").forEach { pair ->
                val kv = pair.split("=", limit = 2)
                if (kv.size == 2 && kv[0] == "token" && kv[1].isNotBlank()) token = kv[1]
            }
        }
        return ParsedHostInput(baseUrl = baseUrl, token = token)
    }

    fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].code xor b[i].code)
        }
        return diff == 0
    }
}
