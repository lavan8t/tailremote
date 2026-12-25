package com.tailremote.android.network

import android.util.Base64
import android.util.Log
import com.tailremote.android.data.OfferRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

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

data class RelayLink(
    val code: String, // Formatted 9-digit TeamViewer-style code: "482 917 305"
    val roomId: String,
    val keyBytes: ByteArray,
    val relayBase: String = DEFAULT_RELAY_BASE,
) {
    fun toUriString(): String = code

    companion object {
        const val DEFAULT_RELAY_BASE = "https://ntfy.sh"

        private fun sha256(input: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))

        fun formatCode(digits: String): String =
            if (digits.length == 12) digits.chunked(4).joinToString(" ")
            else digits.chunked(3).joinToString(" ")

        private fun fromDigits(digits: String, relayBase: String = DEFAULT_RELAY_BASE): RelayLink {
            val roomHash = sha256("tailremote-room-v1:$digits").take(10)
                .joinToString("") { "%02x".format(it) }
            val key = sha256("tailremote-key-v1:$digits")
            return RelayLink(
                code = formatCode(digits),
                roomId = "tr-$roomHash",
                keyBytes = key,
                relayBase = relayBase.trimEnd('/'),
            )
        }

        fun generate(relayBase: String = DEFAULT_RELAY_BASE): RelayLink {
            val rng = SecureRandom()
            val num = Math.floorMod(rng.nextLong(), 900_000_000_000L) + 100_000_000_000L // 12 digits
            return fromDigits(num.toString(), relayBase)
        }

        fun parse(raw: String, relayBase: String = DEFAULT_RELAY_BASE): RelayLink? {
            val trimmed = raw.trim()
            // Accept 12-digit (or legacy 9-digit) code with optional spaces or dashes
            val compact = trimmed.replace(" ", "").replace("-", "")
            if ((compact.length == 12 || compact.length == 9) && compact.all { it.isDigit() }) {
                return fromDigits(compact, relayBase)
            }
            // Keep backwards compatibility for tr://<room>#<key>
            if (!trimmed.startsWith("tr://", ignoreCase = true)) return null
            val withoutScheme = trimmed.substring(5)
            val hashIdx = withoutScheme.indexOf('#')
            if (hashIdx <= 0 || hashIdx >= withoutScheme.length - 1) return null
            val roomId = withoutScheme.substring(0, hashIdx).trim()
            val keyStr = withoutScheme.substring(hashIdx + 1).trim()
            val keyBytes = runCatching {
                Base64.decode(keyStr, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            }.getOrNull() ?: return null
            if (keyBytes.size != 32 || roomId.length < 6) return null
            return RelayLink(roomId, roomId, keyBytes, relayBase.trimEnd('/'))
        }
    }
}

/**
 * Zero-account, free-forever E2E-encrypted signaling over ntfy.sh (HTTPS POST + SSE).
 * Payloads are gzip-compressed then AES-256-GCM encrypted (prefixed with 0x01) so SDP
 * always stays well under ntfy.sh's 4 KB message limit.
 */
object TailRemoteRelayClient {
    private const val TAG = "TailRemoteRelay"
    private const val FORMAT_GZIP_GCM: Byte = 0x01
    private const val SSE_READ_TIMEOUT_MS = 30_000
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    internal fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    internal fun gunzip(data: ByteArray): ByteArray =
        GZIPInputStream(ByteArrayInputStream(data)).use { it.readBytes() }

    internal fun encryptPayload(keyBytes: ByteArray, plaintext: String): ByteArray {
        val compressed = gzip(plaintext.toByteArray(Charsets.UTF_8))
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val ct = cipher.doFinal(compressed)
        val out = ByteArray(1 + iv.size + ct.size)
        out[0] = FORMAT_GZIP_GCM
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        return out
    }

    internal fun decryptPayload(keyBytes: ByteArray, raw: ByteArray): String? = runCatching {
        val compressed = raw.isNotEmpty() && raw[0] == FORMAT_GZIP_GCM
        val header = if (compressed) 1 else 0
        if (raw.size <= header + 12) return null
        val iv = raw.copyOfRange(header, header + 12)
        val ct = raw.copyOfRange(header + 12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        val plain = cipher.doFinal(ct)
        val bytes = if (compressed) gunzip(plain) else plain
        String(bytes, Charsets.UTF_8)
    }.getOrNull()

    private fun encrypt(keyBytes: ByteArray, plaintext: String): String =
        Base64.encodeToString(encryptPayload(keyBytes, plaintext), Base64.NO_WRAP)

    private fun decrypt(keyBytes: ByteArray, b64: String): String? = runCatching {
        decryptPayload(keyBytes, Base64.decode(b64.trim(), Base64.DEFAULT))
    }.getOrNull()

    private fun decodeSseEnvelope(line: String, keyBytes: ByteArray): RelayEnvelope? {
        if (!line.startsWith("data:")) return null
        val body = line.removePrefix("data:").trim()
        val msg = runCatching {
            json.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.content
        }.getOrNull() ?: return null
        val plain = decrypt(keyBytes, msg) ?: return null
        return runCatching { json.decodeFromString<RelayEnvelope>(plain) }.getOrNull()
    }

    suspend fun publish(
        link: RelayLink,
        channelSuffix: String,
        envelope: RelayEnvelope,
        maxAttempts: Int = 3,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var lastError: Throwable? = null
        val delays = longArrayOf(250L, 700L, 1_500L)
        for (attempt in 1..maxAttempts) {
            val res = runCatching {
                val payload = encrypt(link.keyBytes, json.encodeToString(envelope))
                val bytes = payload.toByteArray(Charsets.UTF_8)
                val url = URL("${link.relayBase}/${link.roomId}-$channelSuffix")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    setRequestProperty("Content-Type", "text/plain")
                    setRequestProperty("Cache", "no")
                    setFixedLengthStreamingMode(bytes.size)
                }
                try {
                    conn.outputStream.use { it.write(bytes) }
                    val code = conn.responseCode
                    check(code in 200..299) { "Signaling relay HTTP $code" }
                    Log.i(TAG, "Published ${envelope.type} (${bytes.size} B) to $channelSuffix (try $attempt)")
                    Unit
                } finally {
                    conn.disconnect()
                }
            }
            if (res.isSuccess) return@withContext res
            lastError = res.exceptionOrNull()
            Log.w(TAG, "Publish try $attempt/$maxAttempts failed: ${lastError?.message}")
            if (attempt < maxAttempts && currentCoroutineContext().isActive) {
                delay(delays.getOrElse(attempt - 1) { 1_500L })
            }
        }
        Result.failure(lastError ?: IllegalStateException("Failed to publish signaling message"))
    }

    /**
     * Streams encrypted envelopes on `${roomId}-offer` via Server-Sent Events.
     * Uses finite read timeout, exponential backoff, and immediate disconnect on cancel.
     */
    suspend fun listenOffers(
        link: RelayLink,
        onError: ((String) -> Unit)? = null,
        onOffer: suspend (RelayEnvelope) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) activeConn.getAndSet(null)?.disconnect()
        }
        var backoffMs = 1_000L
        try {
            while (currentCoroutineContext().isActive) {
                var conn: HttpURLConnection? = null
                var openedOk = false
                val result = runCatching {
                    val url = URL("${link.relayBase}/${link.roomId}-offer/sse")
                    conn = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 10_000
                        readTimeout = SSE_READ_TIMEOUT_MS
                        setRequestProperty("Accept", "text/event-stream")
                    }
                    activeConn.set(conn)
                    val httpCode = conn.responseCode
                    check(httpCode in 200..299) { "Relay SSE HTTP $httpCode" }
                    openedOk = true
                    backoffMs = 1_000L
                    Log.i(TAG, "Listening for offers on ${link.roomId}")
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        while (currentCoroutineContext().isActive) {
                            val line = reader.readLine() ?: break
                            val env = decodeSseEnvelope(line, link.keyBytes) ?: continue
                            if (env.type == "offer" && env.sdp.isNotBlank()) {
                                Log.i(TAG, "Received remote offer from '${env.callerName}' (${env.sdp.length} chars)")
                                onOffer(env)
                            }
                        }
                    }
                }
                activeConn.compareAndSet(conn, null)
                conn?.disconnect()
                result.onFailure { err ->
                    if (currentCoroutineContext().isActive) {
                        val isTimeout = err is java.net.SocketTimeoutException
                        if (!isTimeout) {
                            Log.w(TAG, "Offer SSE error: ${err.message} (retry in ${backoffMs}ms)")
                            onError?.invoke(err.message ?: "Relay unreachable")
                        }
                    }
                }
                if (currentCoroutineContext().isActive) {
                    delay(if (openedOk) 500L else backoffMs)
                    if (!openedOk) backoffMs = (backoffMs * 2).coerceAtMost(6_000L)
                }
            }
        } finally {
            cancelHandle?.dispose()
            activeConn.getAndSet(null)?.disconnect()
        }
    }

    /**
     * Viewer sends encrypted offer and waits up to [timeoutMs] for the Host's encrypted answer.
     */
    suspend fun exchangeOffer(
        link: RelayLink,
        offer: OfferRequest,
        localIps: List<String> = emptyList(),
        timeoutMs: Long = 35_000L,
    ): Result<RelayEnvelope> = withContext(Dispatchers.IO) {
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) activeConn.getAndSet(null)?.disconnect()
        }
        try {
            runCatching {
                val env = RelayEnvelope(
                    type = "offer",
                    sdp = offer.sdp,
                    fps = offer.fps,
                    bitrateMbps = offer.maxBitrateMbps,
                    codec = offer.codec,
                    callerName = offer.callerName,
                    localIps = localIps,
                )
                val answerUrl = URL("${link.relayBase}/${link.roomId}-answer/sse")
                val conn = (answerUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = timeoutMs.toInt()
                    setRequestProperty("Accept", "text/event-stream")
                }
                activeConn.set(conn)
                try {
                    val code = conn.responseCode
                    check(code in 200..299) { "Relay SSE HTTP $code" }
                    publish(link, "offer", env).getOrThrow()

                    val deadline = System.currentTimeMillis() + timeoutMs
                    BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                        while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadline) {
                            val line = reader.readLine() ?: break
                            val reply = decodeSseEnvelope(line, link.keyBytes) ?: continue
                            if (reply.type == "answer" && reply.sdp.isNotBlank()) {
                                Log.i(TAG, "Received remote answer from '${reply.hostName}' (${reply.sdp.length} chars)")
                                return@runCatching reply
                            }
                            if (reply.type == "denied") {
                                error("Connection denied by host")
                            }
                        }
                    }
                    error("Timed out waiting for host answer")
                } finally {
                    activeConn.compareAndSet(conn, null)
                    conn.disconnect()
                }
            }.onFailure { err ->
                Log.w(TAG, "Offer exchange failed: ${err.message}")
            }
        } finally {
            cancelHandle?.dispose()
            activeConn.getAndSet(null)?.disconnect()
        }
    }
}
