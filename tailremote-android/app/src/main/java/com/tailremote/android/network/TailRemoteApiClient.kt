package com.tailremote.android.network

import com.tailremote.android.data.ApiErrorResponse
import com.tailremote.android.data.AuthRequest
import com.tailremote.android.data.ClipboardPayload
import com.tailremote.android.data.HostStatusResponse
import com.tailremote.android.data.OfferRequest
import com.tailremote.android.data.OfferResponse
import com.tailremote.android.data.StreamUpdateRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class TailRemoteApiException(
    val statusCode: Int,
    override val message: String,
    val authRequired: Boolean = false,
    val code: String? = null,
) : IOException(message)

/**
 * Zero-dependency HTTP/HTTPS signaling client using Android's built-in HttpURLConnection.
 */
class TailRemoteApiClient {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val cookies = ConcurrentHashMap<String, String>()

    fun setDirectTokenCookie(baseUrl: String, token: String) {
        if (token.isBlank()) return
        val host = runCatching { URI(baseUrl).host }.getOrNull() ?: return
        cookies[host] = "tr_auth=$token"
    }

    suspend fun authenticate(baseUrl: String, token: String): Result<Unit> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        execute("$normalized/api/auth", "POST", normalized, json.encodeToString(AuthRequest(token)))
        setDirectTokenCookie(normalized, token)
    }

    suspend fun getStatus(baseUrl: String, token: String = ""): Result<HostStatusResponse> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        if (token.isNotBlank()) setDirectTokenCookie(normalized, token)
        val text = execute("$normalized/api/status", "GET", normalized, null)
        json.decodeFromString<HostStatusResponse>(text)
    }

    suspend fun postOffer(baseUrl: String, req: OfferRequest): Result<OfferResponse> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        val text = execute("$normalized/api/offer", "POST", normalized, json.encodeToString(req))
        json.decodeFromString<OfferResponse>(text)
    }

    suspend fun deleteSession(baseUrl: String, sessionId: String): Result<Unit> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        execute("$normalized/api/sessions/$sessionId", "DELETE", normalized, null)
    }

    suspend fun updateStream(
        baseUrl: String,
        sessionId: String,
        req: StreamUpdateRequest,
    ): Result<Unit> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        execute("$normalized/api/sessions/$sessionId/stream", "POST", normalized, json.encodeToString(req))
    }

    suspend fun setClipboard(baseUrl: String, clipText: String): Result<Unit> = runCatchingIO {
        val normalized = baseUrl.trimEnd('/')
        execute("$normalized/api/clipboard", "POST", normalized, json.encodeToString(ClipboardPayload(clipText)))
    }

    private fun execute(urlStr: String, method: String, origin: String, body: String?): String {
        val url = URL(urlStr)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 6_000
            readTimeout = 35_000
            useCaches = false
            setRequestProperty("Cache-Control", "no-store")
            if (method != "GET") {
                setRequestProperty("Origin", origin)
            }
            cookies[url.host]?.let { setRequestProperty("Cookie", it) }
            if (method == "POST" || method == "PUT" || method == "PATCH") {
                doOutput = true
                val bytes = (body ?: "{}").toByteArray(Charsets.UTF_8)
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setFixedLengthStreamingMode(bytes.size)
                outputStream.use { it.write(bytes) }
            }
        }
        try {
            val code = conn.responseCode
            val setCookie = conn.headerFields
                ?.entries
                ?.firstOrNull { it.key?.equals("Set-Cookie", ignoreCase = true) == true }
                ?.value
                ?.firstOrNull { it.startsWith("tr_auth=") }
            if (setCookie != null) {
                cookies[url.host] = setCookie.substringBefore(';')
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val respText = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val err = runCatching { json.decodeFromString<ApiErrorResponse>(respText) }.getOrNull()
                throw TailRemoteApiException(
                    statusCode = code,
                    message = err?.error?.ifBlank { "HTTP $code" } ?: "HTTP $code",
                    authRequired = err?.authRequired == true || code == 401,
                    code = err?.code,
                )
            }
            return respText
        } finally {
            conn.disconnect()
        }
    }

    private suspend inline fun <T> runCatchingIO(crossinline block: () -> T): Result<T> =
        withContext(Dispatchers.IO) { runCatching { block() } }
}
