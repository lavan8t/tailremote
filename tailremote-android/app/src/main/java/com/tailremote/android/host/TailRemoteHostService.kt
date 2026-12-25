package com.tailremote.android.host

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.tailremote.android.MainActivity
import com.tailremote.android.R
import com.tailremote.android.TailRemoteApp
import com.tailremote.android.data.OfferRequest
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.network.RelayEnvelope
import com.tailremote.android.network.RelayLink
import com.tailremote.android.network.TailRemoteNsdManager
import com.tailremote.android.network.TailRemoteRelayClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class IncomingConnectionRequest(
    val requestId: String,
    val source: String,
    val viaPermanentId: Boolean = false,
)

data class HostRuntimeState(
    val running: Boolean = false,
    val port: Int = 7444,
    val token: String = "",
    val primaryUrl: String = "",
    val internetLink: String = "",
    val permanentDeviceId: String = "",
    val activeSessions: Int = 0,
    val lastClientIp: String? = null,
    val activeCodec: String = "H.264",
    val captureWidth: Int = 0,
    val captureHeight: Int = 0,
    val activeBitrateMbps: Float = 0f,
    val pendingAuthRequest: IncomingConnectionRequest? = null,
    val error: String? = null,
)

class TailRemoteHostService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var httpServer: TailRemoteHttpServer? = null
    private var hostEngine: TailRemoteHostEngine? = null
    private var nsdManager: TailRemoteNsdManager? = null
    private var relayJob: Job? = null
    private var deviceIdRelayJob: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var currentToken: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        nsdManager = TailRemoteNsdManager(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopHosting()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_AUTH_ALLOW -> {
                val reqId = intent.getStringExtra(EXTRA_AUTH_REQUEST_ID).orEmpty()
                if (reqId.isNotEmpty()) respondToAuthRequest(reqId, true)
                dismissAuthNotification()
                return START_STICKY
            }
            ACTION_AUTH_DENY -> {
                val reqId = intent.getStringExtra(EXTRA_AUTH_REQUEST_ID).orEmpty()
                if (reqId.isNotEmpty()) respondToAuthRequest(reqId, false)
                dismissAuthNotification()
                return START_STICKY
            }
            ACTION_UPDATE_TOKEN -> {
                currentToken = intent.getStringExtra(EXTRA_TOKEN).orEmpty()
                _state.update { it.copy(token = currentToken) }
                return START_STICKY
            }
            ACTION_UPDATE_DEVICE_ID -> {
                val newId = intent.getStringExtra(EXTRA_DEVICE_ID).orEmpty()
                _state.update { it.copy(permanentDeviceId = newId) }
                return START_STICKY
            }
            ACTION_START -> {
                @Suppress("DEPRECATION")
                val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                if (projectionData == null) {
                    _state.update { it.copy(error = "Screen capture permission missing") }
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundCompat()
                startHosting(projectionData)
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, TailRemoteHostService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentTitle(getString(R.string.host_notification_title))
            .setContentText(getString(R.string.host_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun acquirePerformanceLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "TailRemote:LowLatencyWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val pm = applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TailRemote:HostCpu").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releasePerformanceLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    private fun startHosting(projectionData: Intent) {
        stopHosting()
        acquirePerformanceLocks()
        serviceScope.launch {
            runCatching {
                val app = application as TailRemoteApp
                val settings = app.preferencesStore.ensureInitialized()
                val hostDisplayName = settings.deviceName.ifBlank { NetworkUtils.deviceDisplayName() }
                currentToken = settings.hostToken
                val port = settings.hostPort
                val addrs = NetworkUtils.getLocalAddresses()
                val primaryIp = addrs.firstOrNull()?.first ?: "127.0.0.1"
                val primaryUrl = "http://$primaryIp:$port"

                val engine = TailRemoteHostEngine(
                    context = applicationContext,
                    projectionData = projectionData,
                    getTokenFn = { currentToken },
                    getHostNameFn = { hostDisplayName },
                    defaultFps = settings.hostFps,
                    defaultBitrateMbps = settings.hostBitrateMbps,
                    preferredCodec = settings.hostCodec,
                    hostResolution = settings.hostResolution,
                    adaptiveQuality = settings.adaptiveQuality,
                    hostUrlProvider = { primaryUrl },
                    authorizeClient = { callerIp, _, callerName ->
                        val label = callerName.ifBlank { callerIp.ifBlank { "Someone" } }
                        runBlocking {
                            awaitAuthorization(
                                source = label,
                                viaPermanentId = false,
                                notifyContext = applicationContext,
                            )
                        }
                    },
                    onProjectionStopped = {
                        serviceScope.launch {
                            stopHosting()
                            stopSelf()
                        }
                    },
                    onStateChanged = { count, lastIp, codec, w, h, mbps ->
                        _state.update {
                            it.copy(
                                activeSessions = count,
                                lastClientIp = lastIp,
                                activeCodec = codec,
                                captureWidth = w,
                                captureHeight = h,
                                activeBitrateMbps = mbps,
                            )
                        }
                    },
                )
                hostEngine = engine

                val server = TailRemoteHttpServer(
                    port = port,
                    assets = applicationContext.assets,
                    handler = engine,
                )
                val boundPort = server.start()
                httpServer = server

                val boundUrl = "http://$primaryIp:$boundPort"
                if (settings.advertiseMdns) {
                    nsdManager?.registerHost(
                        serviceName = hostDisplayName,
                        port = boundPort,
                        deviceType = NetworkUtils.deviceType(applicationContext),
                        url = boundUrl,
                    )
                }

                // Single 12-digit code per session.
                val relayLink = RelayLink.generate()
                val internetUri = relayLink.toUriString()
                relayJob?.cancel()
                deviceIdRelayJob?.cancel()
                relayJob = serviceScope.launch {
                    listenRelayChannel(relayLink, engine, primaryIp, boundPort, viaPermanentId = false)
                }

                _state.value = _state.value.copy(
                    running = true,
                    port = boundPort,
                    token = currentToken,
                    primaryUrl = boundUrl,
                    internetLink = internetUri,
                    permanentDeviceId = settings.permanentDeviceId,
                    activeSessions = 0,
                    lastClientIp = null,
                    pendingAuthRequest = null,
                    error = null,
                )
            }.onFailure { err ->
                stopHosting()
                _state.value = HostRuntimeState(running = false, error = err.message ?: "Failed to start host")
                stopSelf()
            }
        }
    }

    private suspend fun listenRelayChannel(
        link: RelayLink,
        engine: TailRemoteHostEngine,
        primaryIp: String,
        httpPort: Int,
        viaPermanentId: Boolean,
    ) {
        TailRemoteRelayClient.listenOffers(
            link = link,
            onError = { err -> _state.update { it.copy(error = "Relay: $err") } },
        ) { env ->
            val requester = env.callerName.ifBlank { "Remote viewer" }
            val allowed = awaitAuthorization(
                source = requester,
                viaPermanentId = viaPermanentId,
                notifyContext = applicationContext,
            )
            if (!allowed) {
                TailRemoteRelayClient.publish(
                    link,
                    "answer",
                    RelayEnvelope(type = "denied", sdp = ""),
                )
                return@listenOffers
            }
            val answer = engine.handleOffer(
                callerIp = "wan",
                localIp = primaryIp,
                request = OfferRequest(
                    sdp = env.sdp,
                    displayID = "0",
                    fps = env.fps,
                    clientId = env.callerName.ifBlank { "wan" },
                    callerName = requester,
                    maxBitrateMbps = env.bitrateMbps,
                    codec = env.codec,
                ),
            ).getOrNull() ?: return@listenOffers
            val st = engine.getStatus("wan")
            val disp = st.displays.firstOrNull()
            TailRemoteRelayClient.publish(
                link,
                "answer",
                RelayEnvelope(
                    type = "answer",
                    sdp = answer.sdp,
                    hostName = st.name,
                    localIps = NetworkUtils.getLocalAddresses().map { it.first },
                    httpPort = httpPort,
                    width = disp?.pixelWidth ?: 0,
                    height = disp?.pixelHeight ?: 0,
                ),
            )
        }
    }

    private fun stopHosting() {
        relayJob?.cancel()
        relayJob = null
        deviceIdRelayJob?.cancel()
        deviceIdRelayJob = null
        pendingAuthMap.values.forEach { it.complete(false) }
        pendingAuthMap.clear()
        dismissAuthNotification()
        releasePerformanceLocks()
        nsdManager?.unregisterHost()
        httpServer?.stop()
        httpServer = null
        hostEngine?.release()
        hostEngine = null
        _state.update {
            it.copy(
                running = false,
                internetLink = "",
                activeSessions = 0,
                lastClientIp = null,
                pendingAuthRequest = null,
            )
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep foreground host sharing alive when user swipes away the app task.
        super.onTaskRemoved(rootIntent)
    }

    private fun dismissAuthNotification() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(AUTH_NOTIFICATION_ID)
        }
    }

    override fun onDestroy() {
        stopHosting()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.host_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
        val authChannel = NotificationChannel(
            AUTH_CHANNEL_ID,
            "Connection requests",
            NotificationManager.IMPORTANCE_HIGH,
        )
        manager.createNotificationChannel(authChannel)
    }

    companion object {
        const val ACTION_START = "com.tailremote.android.action.HOST_START"
        const val ACTION_STOP = "com.tailremote.android.action.HOST_STOP"
        const val ACTION_AUTH_ALLOW = "com.tailremote.android.action.AUTH_ALLOW"
        const val ACTION_AUTH_DENY = "com.tailremote.android.action.AUTH_DENY"
        const val ACTION_UPDATE_TOKEN = "com.tailremote.android.action.HOST_UPDATE_TOKEN"
        const val ACTION_UPDATE_DEVICE_ID = "com.tailremote.android.action.HOST_UPDATE_DEVICE_ID"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        const val EXTRA_AUTH_REQUEST_ID = "extra_auth_request_id"
        const val EXTRA_TOKEN = "extra_token"
        const val EXTRA_DEVICE_ID = "extra_device_id"

        private const val AUTH_TIMEOUT_MS = 30_000L
        private const val CHANNEL_ID = "tailremote_host_channel"
        private const val AUTH_CHANNEL_ID = "tailremote_auth_channel"
        private const val NOTIFICATION_ID = 7444
        private const val AUTH_NOTIFICATION_ID = 7445

        private val _state = MutableStateFlow(HostRuntimeState())
        val state: StateFlow<HostRuntimeState> = _state.asStateFlow()
        private val pendingAuthMap = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

        suspend fun awaitAuthorization(
            source: String,
            viaPermanentId: Boolean,
            notifyContext: Context? = null,
        ): Boolean {
            val id = UUID.randomUUID().toString()
            val deferred = CompletableDeferred<Boolean>()
            pendingAuthMap[id] = deferred
            val req = IncomingConnectionRequest(
                requestId = id,
                source = source,
                viaPermanentId = viaPermanentId,
            )
            _state.update { it.copy(pendingAuthRequest = req) }
            if (notifyContext != null) {
                showAuthNotification(notifyContext, id, source)
            }
            return try {
                withTimeoutOrNull(AUTH_TIMEOUT_MS) { deferred.await() } ?: false
            } finally {
                pendingAuthMap.remove(id)
                if (notifyContext != null) {
                    runCatching {
                        val nm = notifyContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                        nm.cancel(AUTH_NOTIFICATION_ID)
                    }
                }
                _state.update { cur ->
                    if (cur.pendingAuthRequest?.requestId == id) cur.copy(pendingAuthRequest = null) else cur
                }
            }
        }

        private fun showAuthNotification(context: Context, requestId: String, source: String) {
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                val openIntent = PendingIntent.getActivity(
                    context,
                    10,
                    Intent(context, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val allowIntent = PendingIntent.getService(
                    context,
                    11,
                    Intent(context, TailRemoteHostService::class.java).apply {
                        action = ACTION_AUTH_ALLOW
                        putExtra(EXTRA_AUTH_REQUEST_ID, requestId)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val denyIntent = PendingIntent.getService(
                    context,
                    12,
                    Intent(context, TailRemoteHostService::class.java).apply {
                        action = ACTION_AUTH_DENY
                        putExtra(EXTRA_AUTH_REQUEST_ID, requestId)
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
                val notif = NotificationCompat.Builder(context, AUTH_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_menu_share)
                    .setContentTitle("Allow connection?")
                    .setContentText("$source wants to view and control this screen.")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_CALL)
                    .setAutoCancel(true)
                    .setContentIntent(openIntent)
                    .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Deny", denyIntent)
                    .addAction(android.R.drawable.ic_menu_send, "Allow", allowIntent)
                    .build()
                nm.notify(AUTH_NOTIFICATION_ID, notif)
            }
        }

        fun respondToAuthRequest(requestId: String, accept: Boolean) {
            pendingAuthMap.remove(requestId)?.complete(accept)
            _state.update { cur ->
                if (cur.pendingAuthRequest?.requestId == requestId) cur.copy(pendingAuthRequest = null) else cur
            }
        }

        fun start(context: Context, projectionData: Intent) {
            val intent = Intent(context, TailRemoteHostService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
            }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, TailRemoteHostService::class.java).setAction(ACTION_STOP)
            )
        }

        fun notifyTokenChanged(context: Context, newToken: String) {
            if (!_state.value.running) return
            context.startService(
                Intent(context, TailRemoteHostService::class.java).apply {
                    action = ACTION_UPDATE_TOKEN
                    putExtra(EXTRA_TOKEN, newToken)
                }
            )
        }

        fun notifyDeviceIdChanged(context: Context, newDeviceId: String) {
            if (!_state.value.running) return
            context.startService(
                Intent(context, TailRemoteHostService::class.java).apply {
                    action = ACTION_UPDATE_DEVICE_ID
                    putExtra(EXTRA_DEVICE_ID, newDeviceId)
                }
            )
        }
    }
}
