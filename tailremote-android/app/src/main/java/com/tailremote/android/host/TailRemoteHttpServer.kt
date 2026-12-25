package com.tailremote.android.host

import android.content.res.AssetManager
import android.util.Log
import com.tailremote.android.data.ApiErrorResponse
import com.tailremote.android.data.AuthRequest
import com.tailremote.android.data.ClipboardPayload
import com.tailremote.android.data.HostDeviceResponse
import com.tailremote.android.data.HostStatusResponse
import com.tailremote.android.data.OfferRequest
import com.tailremote.android.data.OfferResponse
import com.tailremote.android.data.SessionStatsResponse
import com.tailremote.android.data.StreamUpdateRequest
import com.tailremote.android.network.NetworkUtils
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

interface TailRemoteHostHandler {
    fun getToken(): String
    fun getDevice(callerIp: String): HostDeviceResponse
    fun getStatus(callerIp: String): HostStatusResponse
    fun handleOffer(callerIp: String, localIp: String?, request: OfferRequest): Result<OfferResponse>
    fun deleteSession(callerIp: String, sessionId: String): Boolean
    fun getSessionStats(callerIp: String, sessionId: String): SessionStatsResponse?
    fun updateSessionStream(callerIp: String, sessionId: String, request: StreamUpdateRequest): Boolean
    fun getClipboard(): String
    fun setClipboard(text: String)
}

/**
 * Embedded HTTP/1.1 server implementing TailRemote's Direct Network contract AND
 * serving the full installable PWA web viewer from Android assets/web/.
 * Only the Android host needs an app; any Linux/macOS/Windows browser connects by URL.
 */
class TailRemoteHttpServer(
    private val port: Int,
    private val assets: AssetManager?,
    private val handler: TailRemoteHostHandler,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val workers: ExecutorService = Executors.newCachedThreadPool()
    private val authFailures = ConcurrentHashMap<String, AuthFailWindow>()

    private data class AuthFailWindow(var windowStartMs: Long, var count: Int)

    private data class HttpRequest(
        val method: String,
        val path: String,
        val query: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun cookie(name: String): String? {
            val raw = header("cookie") ?: return null
            return raw.split(";").map { it.trim() }.firstNotNullOfOrNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0 && part.substring(0, idx).trim() == name) {
                    part.substring(idx + 1).trim()
                } else null
            }
        }
        fun queryParam(name: String): String? {
            if (query.isEmpty()) return null
            return query.split("&").firstNotNullOfOrNull { part ->
                val idx = part.indexOf('=')
                if (idx > 0 && part.substring(0, idx) == name) part.substring(idx + 1) else null
            }
        }
    }

    fun start(): Int {
        if (!running.compareAndSet(false, true)) return serverSocket?.localPort ?: port
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress("0.0.0.0", port))
        }
        serverSocket = socket
        acceptThread = Thread({
            while (running.get()) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                workers.execute { handleClient(client) }
            }
        }, "TailRemote-HTTP").apply { start() }
        return socket.localPort
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        workers.shutdownNow()
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            runCatching {
                sock.soTimeout = 10_000
                sock.tcpNoDelay = true
                val callerIp = sock.inetAddress?.hostAddress.orEmpty()
                val localAddr = sock.localAddress
                val localIp = (localAddr as? Inet4Address)?.hostAddress
                    ?: localAddr?.hostAddress?.removePrefix("::ffff:")
                val input = BufferedInputStream(sock.getInputStream())
                val output = BufferedOutputStream(sock.getOutputStream())
                val req = readRequest(input) ?: return
                route(callerIp, localIp, req, output)
                output.flush()
            }.onFailure {
                Log.d(TAG, "Client handling error: ${it.message}")
            }
        }
    }

    private fun readRequest(input: BufferedInputStream): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var prev = -1
        var cur: Int
        var endState = 0
        while (true) {
            cur = input.read()
            if (cur == -1) return null
            headerBuf.write(cur)
            endState = when {
                cur == '\r'.code && (endState == 0 || endState == 2) -> endState + 1
                cur == '\n'.code && (endState == 1 || endState == 3) -> endState + 1
                cur == '\n'.code && prev == '\n'.code -> 4
                else -> 0
            }
            prev = cur
            if (endState == 4) break
            if (headerBuf.size() > 64 * 1024) return null
        }

        val headerText = headerBuf.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val startParts = lines.first().split(" ")
        if (startParts.size < 2) return null
        val method = startParts[0].uppercase()
        val rawTarget = startParts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = if (qIdx >= 0) rawTarget.substring(qIdx + 1) else ""

        val headers = LinkedHashMap<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase()] =
                    lines[i].substring(colon + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2 * 1024 * 1024) ?: 0
        val body = ByteArray(contentLength)
        var readTotal = 0
        while (readTotal < contentLength) {
            val n = input.read(body, readTotal, contentLength - readTotal)
            if (n <= 0) break
            readTotal += n
        }
        return HttpRequest(method, path, query, headers, body.copyOf(readTotal))
    }

    private fun route(callerIp: String, localIp: String?, req: HttpRequest, out: BufferedOutputStream) {
        val currentToken = handler.getToken()

        // GET /T/<token> token link -> sets cookie & redirects to web viewer
        if (req.method == "GET" && (req.path.startsWith("/T/") || req.path.startsWith("/t/"))) {
            val provided = req.path.substring(3).substringBefore('/')
            val retry = rateLimitRetryAfter(callerIp)
            if (retry > 0) {
                sendRateLimited(out, retry)
                return
            }
            if (provided.isNotEmpty() && NetworkUtils.constantTimeEquals(provided, currentToken)) {
                authFailures.remove(callerIp)
                sendResponse(
                    out,
                    302,
                    "Found",
                    "text/plain",
                    ByteArray(0),
                    mapOf(
                        "Location" to "/",
                        "Cache-Control" to "no-store",
                        "Referrer-Policy" to "no-referrer",
                        "Set-Cookie" to "tr_auth=$currentToken; HttpOnly; SameSite=Lax; Path=/; Max-Age=31536000",
                    ),
                )
            } else {
                recordAuthFailure(callerIp)
                sendResponse(
                    out,
                    302,
                    "Found",
                    "text/plain",
                    ByteArray(0),
                    mapOf("Location" to "/", "Cache-Control" to "no-store"),
                )
            }
            return
        }

        // GET /?token=<token> -> sets cookie & serves web viewer
        val queryToken = req.queryParam("token").orEmpty()
        if (req.method == "GET" && !req.path.startsWith("/api/") && queryToken.isNotEmpty()) {
            val retry = rateLimitRetryAfter(callerIp)
            if (retry > 0) {
                sendRateLimited(out, retry)
                return
            }
            if (NetworkUtils.constantTimeEquals(queryToken, currentToken)) {
                authFailures.remove(callerIp)
                serveIndexHtml(
                    out,
                    callerIp,
                    inlineStatus = true,
                    extraHeaders = mapOf(
                        "Referrer-Policy" to "no-referrer",
                        "Set-Cookie" to "tr_auth=$currentToken; HttpOnly; SameSite=Strict; Path=/; Max-Age=31536000",
                    ),
                )
                return
            }
            recordAuthFailure(callerIp)
        }

        // POST /api/auth
        if (req.method == "POST" && req.path == "/api/auth") {
            val retry = rateLimitRetryAfter(callerIp)
            if (retry > 0) {
                sendRateLimited(out, retry)
                return
            }
            val authReq = runCatching {
                json.decodeFromString<AuthRequest>(req.body.toString(Charsets.UTF_8))
            }.getOrNull()
            if (authReq != null && NetworkUtils.constantTimeEquals(authReq.token.trim(), currentToken)) {
                authFailures.remove(callerIp)
                sendJson(
                    out,
                    200,
                    "{}",
                    mapOf("Set-Cookie" to "tr_auth=$currentToken; HttpOnly; SameSite=Strict; Path=/; Max-Age=31536000"),
                )
            } else {
                recordAuthFailure(callerIp)
                sendError(out, 401, "Invalid access token.", authRequired = true)
            }
            return
        }

        // Check auth cookie for /api/ routes
        val cookieToken = req.cookie("tr_auth").orEmpty()
        val isAuthed = currentToken.isEmpty() ||
            NetworkUtils.constantTimeEquals(cookieToken, currentToken) ||
            (queryToken.isNotEmpty() && NetworkUtils.constantTimeEquals(queryToken, currentToken))

        if (req.path.startsWith("/api/")) {
            if (!isAuthed) {
                if (cookieToken.isNotEmpty()) {
                    recordAuthFailure(callerIp)
                }
                sendError(out, 401, "Authentication required.", authRequired = true)
                return
            }
            routeApi(callerIp, localIp, req, out)
            return
        }

        // Web viewer SPA entry points (always served so browsers can show the built-in auth form)
        if (req.path == "/" || req.path == "/index.html" || req.path.startsWith("/display/")) {
            serveIndexHtml(out, callerIp, inlineStatus = isAuthed, extraHeaders = emptyMap())
            return
        }

        // Static web & PWA assets (JS modules, CSS, icons, manifest, sw.js, i18n JSON)
        if (req.method == "GET" && serveStaticAsset(req.path, out)) {
            return
        }

        sendError(out, 404, "Endpoint not found")
    }

    private fun routeApi(callerIp: String, localIp: String?, req: HttpRequest, out: BufferedOutputStream) {
        when {
            req.method == "GET" && req.path == "/api/device" -> {
                sendJson(out, 200, json.encodeToString(handler.getDevice(callerIp)))
            }
            req.method == "GET" && req.path == "/api/status" -> {
                sendJson(out, 200, json.encodeToString(handler.getStatus(callerIp)))
            }
            req.method == "GET" && req.path == "/api/displays" -> {
                sendJson(out, 200, json.encodeToString(handler.getStatus(callerIp).displays))
            }
            (req.method == "GET" || req.method == "POST") && req.path == "/api/control-state" -> {
                sendJson(out, 200, "{\"viewing\":false}")
            }
            req.method == "GET" && req.path == "/api/drop-target" -> {
                sendJson(out, 200, "{\"supported\":false}")
            }
            req.method == "POST" && req.path == "/api/offer" -> {
                val offerReq = runCatching {
                    json.decodeFromString<OfferRequest>(req.body.toString(Charsets.UTF_8))
                }.getOrNull()
                if (offerReq == null || offerReq.sdp.isBlank()) {
                    sendError(out, 400, "Invalid offer payload")
                    return
                }
                handler.handleOffer(callerIp, localIp, offerReq)
                    .onSuccess { sendJson(out, 200, json.encodeToString(it)) }
                    .onFailure {
                        val msg = it.message ?: "Offer negotiation failed"
                        val status = if (msg.contains("denied", ignoreCase = true)) 403 else 500
                        sendError(out, status, msg)
                    }
            }
            req.path.startsWith("/api/sessions/") -> handleSessionRoute(callerIp, req, out)
            req.method == "GET" && req.path == "/api/clipboard" -> {
                sendJson(out, 200, json.encodeToString(ClipboardPayload(handler.getClipboard())))
            }
            req.method == "POST" && req.path == "/api/clipboard" -> {
                val payload = runCatching {
                    json.decodeFromString<ClipboardPayload>(req.body.toString(Charsets.UTF_8))
                }.getOrNull()
                if (payload != null) handler.setClipboard(payload.text)
                sendJson(out, 200, "{}")
            }
            else -> sendError(out, 404, "Endpoint not found")
        }
    }

    private fun serveIndexHtml(
        out: BufferedOutputStream,
        callerIp: String,
        inlineStatus: Boolean,
        extraHeaders: Map<String, String>,
    ) {
        val rawBytes = readAsset("web/index.html")
        if (rawBytes == null) {
            val fallback = "TailRemote Android Host (${NetworkUtils.deviceDisplayName()})".toByteArray(Charsets.UTF_8)
            sendResponse(out, 200, "OK", "text/plain; charset=utf-8", fallback, extraHeaders)
            return
        }
        val html = if (inlineStatus) {
            val statusJson = json.encodeToString(handler.getStatus(callerIp))
                .replace("</", "<\\/")
            val inject = "<script>window.__trInitialStatus=$statusJson;</script>"
            rawBytes.toString(Charsets.UTF_8).replaceFirst("<script", "$inject<script")
        } else {
            rawBytes.toString(Charsets.UTF_8)
        }
        sendResponse(
            out,
            200,
            "OK",
            "text/html; charset=utf-8",
            html.toByteArray(Charsets.UTF_8),
            extraHeaders + mapOf(
                "Cache-Control" to "no-store",
                "X-Frame-Options" to "DENY",
            ),
        )
    }

    private fun serveStaticAsset(reqPath: String, out: BufferedOutputStream): Boolean {
        val clean = reqPath.removePrefix("/")
        if (clean.isEmpty() || clean.contains("..") || clean.contains("\\") || clean.startsWith("api/")) {
            return false
        }
        val bytes = readAsset("web/$clean") ?: return false
        val mime = when {
            clean.endsWith(".js") -> "application/javascript; charset=utf-8"
            clean.endsWith(".css") -> "text/css; charset=utf-8"
            clean.endsWith(".html") -> "text/html; charset=utf-8"
            clean.endsWith(".json") -> "application/json; charset=utf-8"
            clean.endsWith(".webmanifest") -> "application/manifest+json; charset=utf-8"
            clean.endsWith(".svg") -> "image/svg+xml"
            clean.endsWith(".png") -> "image/png"
            clean.endsWith(".ico") -> "image/x-icon"
            else -> "application/octet-stream"
        }
        val headers = if (clean == "sw.js") {
            mapOf("Cache-Control" to "no-cache", "Service-Worker-Allowed" to "/")
        } else {
            mapOf("Cache-Control" to "public, max-age=3600")
        }
        sendResponse(out, 200, "OK", mime, bytes, headers)
        return true
    }

    private fun readAsset(assetPath: String): ByteArray? {
        val mgr = assets ?: return null
        return runCatching { mgr.open(assetPath).use { it.readBytes() } }.getOrNull()
    }

    private fun handleSessionRoute(callerIp: String, req: HttpRequest, out: BufferedOutputStream) {
        val rest = req.path.removePrefix("/api/sessions/")
        val slashIdx = rest.indexOf('/')
        val sid = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
        val sub = if (slashIdx >= 0) rest.substring(slashIdx) else ""
        when {
            req.method == "DELETE" && sub.isEmpty() -> {
                if (handler.deleteSession(callerIp, sid)) sendJson(out, 200, "{}")
                else sendError(out, 404, "Session closed")
            }
            req.method == "GET" && sub == "/stats" -> {
                val stats = handler.getSessionStats(callerIp, sid)
                if (stats != null) sendJson(out, 200, json.encodeToString(stats))
                else sendError(out, 404, "Session closed")
            }
            req.method == "POST" && sub == "/stream" -> {
                val update = runCatching {
                    json.decodeFromString<StreamUpdateRequest>(req.body.toString(Charsets.UTF_8))
                }.getOrNull() ?: StreamUpdateRequest()
                if (handler.updateSessionStream(callerIp, sid, update)) sendJson(out, 200, "{}")
                else sendError(out, 404, "Session closed")
            }
            req.method == "POST" && sub == "/audio" -> {
                sendError(out, 501, "Audio streaming not enabled on Android host yet")
            }
            else -> sendError(out, 404, "Session endpoint not found")
        }
    }

    private fun rateLimitRetryAfter(ip: String): Int {
        val now = System.currentTimeMillis()
        val w = authFailures[ip] ?: return 0
        if (now - w.windowStartMs >= AUTH_WINDOW_MS) {
            authFailures.remove(ip)
            return 0
        }
        return if (w.count >= AUTH_MAX_FAILS) {
            ((AUTH_WINDOW_MS - (now - w.windowStartMs) + 999L) / 1000L).toInt().coerceIn(1, 60)
        } else 0
    }

    private fun recordAuthFailure(ip: String) {
        val now = System.currentTimeMillis()
        authFailures.compute(ip) { _, existing ->
            if (existing == null || now - existing.windowStartMs >= AUTH_WINDOW_MS) {
                AuthFailWindow(now, 1)
            } else {
                existing.apply { count++ }
            }
        }
    }

    private fun sendRateLimited(out: BufferedOutputStream, retryAfter: Int) {
        val body = json.encodeToString(
            ApiErrorResponse("Too many failed attempts. Try again in a minute.", authRequired = true)
        )
        sendJson(out, 429, body, mapOf("Retry-After" to retryAfter.toString()))
    }

    private fun sendError(
        out: BufferedOutputStream,
        code: Int,
        message: String,
        authRequired: Boolean = false,
    ) {
        val body = json.encodeToString(ApiErrorResponse(error = message, authRequired = authRequired))
        sendJson(out, code, body)
    }

    private fun sendJson(
        out: BufferedOutputStream,
        code: Int,
        jsonBody: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val statusText = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            501 -> "Not Implemented"
            else -> "Status"
        }
        sendResponse(
            out,
            code,
            statusText,
            "application/json; charset=utf-8",
            jsonBody.toByteArray(Charsets.UTF_8),
            extraHeaders + ("Cache-Control" to "no-store"),
        )
    }

    private fun sendResponse(
        out: BufferedOutputStream,
        code: Int,
        statusText: String,
        contentType: String,
        body: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (body.isNotEmpty()) out.write(body)
    }

    companion object {
        private const val TAG = "TailRemoteHttpServer"
        private const val AUTH_MAX_FAILS = 5
        private const val AUTH_WINDOW_MS = 60_000L
    }
}
