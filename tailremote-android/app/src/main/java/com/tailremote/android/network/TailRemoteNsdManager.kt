package com.tailremote.android.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import com.tailremote.android.data.DiscoveredHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.net.Inet4Address

/**
 * Discovers and advertises TailRemote hosts over mDNS using `_tailremote._tcp.`.
 */
class TailRemoteNsdManager(context: Context) {
    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val _discovered = MutableStateFlow<List<DiscoveredHost>>(emptyList())
    val discovered: StateFlow<List<DiscoveredHost>> = _discovered.asStateFlow()

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var advertisedName: String? = null

    fun startDiscovery() {
        if (discoveryListener != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                Log.w(TAG, "Discovery start failed: $errorCode")
                discoveryListener = null
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {
                discoveryListener = null
            }

            override fun onDiscoveryStarted(serviceType: String?) = Unit
            override fun onDiscoveryStopped(serviceType: String?) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains("_tailremote._tcp")) return
                if (serviceInfo.serviceName == advertisedName) return
                @Suppress("DEPRECATION")
                nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) = Unit
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val attrs = info.attributes
                        val urlAttr = attrs["url"]?.let { String(it, Charsets.UTF_8) }
                        val platformAttr = attrs["platform"]?.let { String(it, Charsets.UTF_8) } ?: "unknown"
                        val deviceTypeAttr = attrs["deviceType"]?.let { String(it, Charsets.UTF_8) } ?: "desktop"
                        @Suppress("DEPRECATION")
                        val hostIp = (info.host as? Inet4Address)?.hostAddress ?: info.host?.hostAddress
                        val url = when {
                            !urlAttr.isNullOrBlank() -> urlAttr.trimEnd('/')
                            !hostIp.isNullOrBlank() -> "http://$hostIp:${info.port}"
                            else -> return
                        }
                        val host = DiscoveredHost(
                            id = "${info.serviceName}@$url",
                            name = info.serviceName,
                            url = url,
                            platform = platformAttr,
                            deviceType = deviceTypeAttr,
                            source = "mDNS",
                        )
                        _discovered.update { list ->
                            (list.filterNot { it.url == host.url } + host).sortedBy { it.name.lowercase() }
                        }
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _discovered.update { list -> list.filterNot { it.name == serviceInfo.serviceName } }
            }
        }
        discoveryListener = listener
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                discoveryListener = null
                Log.w(TAG, "discoverServices failed", it)
            }
    }

    fun stopDiscovery() {
        val listener = discoveryListener ?: return
        discoveryListener = null
        runCatching { nsd.stopServiceDiscovery(listener) }
    }

    fun registerHost(serviceName: String, port: Int, deviceType: String, url: String) {
        unregisterHost()
        advertisedName = serviceName
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("platform", "android")
            setAttribute("deviceType", deviceType)
            setAttribute("url", url)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                advertisedName = serviceInfo.serviceName
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
                registrationListener = null
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) = Unit
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) = Unit
        }
        registrationListener = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure {
                registrationListener = null
                Log.w(TAG, "registerService failed", it)
            }
    }

    fun unregisterHost() {
        val listener = registrationListener ?: return
        registrationListener = null
        advertisedName = null
        runCatching { nsd.unregisterService(listener) }
    }

    companion object {
        private const val TAG = "TailRemoteNsd"
        private const val SERVICE_TYPE = "_tailremote._tcp."
    }
}
