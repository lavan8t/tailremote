@file:OptIn(ExperimentalForeignApi::class)

package com.tailremote.platform

import com.tailremote.data.RelayEnvelope
import com.tailremote.nativebridge.tr_global_ipv6
import com.tailremote.nativebridge.tr_http_post_text
import com.tailremote.nativebridge.tr_http_sse_listen
import com.tailremote.nativebridge.tr_local_ipv4_csv
import com.tailremote.nativebridge.tr_random_bytes
import com.tailremote.nativebridge.tr_relay_decrypt
import com.tailremote.nativebridge.tr_relay_encrypt
import com.tailremote.nativebridge.tr_sha256
import com.tailremote.network.RelayCode
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.IntVar
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import platform.posix.free
import platform.posix.malloc

data class LinuxRelayLink(
    val code: String,
    val roomId: String,
    val keyBytes: ByteArray,
    val relayBase: String = RelayCode.DEFAULT_RELAY_BASE,
) {
    companion object {
        private fun sha256(text: String): ByteArray {
            val input = text.encodeToByteArray()
            val out = ByteArray(32)
            input.usePinned { ip ->
                out.usePinned { op ->
                    @Suppress("UNCHECKED_CAST")
                    tr_sha256(
                        ip.addressOf(0) as CPointer<UByteVar>,
                        input.size.toULong(),
                        op.addressOf(0) as CPointer<UByteVar>,
                    )
                }
            }
            return out
        }

        private fun fromDigits(digits: String): LinuxRelayLink {
            val hash = sha256("tailremote-room-v1:$digits").take(10)
                .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
            val key = sha256("tailremote-key-v1:$digits")
            return LinuxRelayLink(
                code = RelayCode.format(digits),
                roomId = "tr-$hash",
                keyBytes = key,
            )
        }

        fun generate(): LinuxRelayLink {
            val rnd = ByteArray(8)
            rnd.usePinned { rp ->
                @Suppress("UNCHECKED_CAST")
                tr_random_bytes(rp.addressOf(0) as CPointer<UByteVar>, 8u)
            }
            var v = 0UL
            for (b in rnd) v = (v shl 8) or (b.toInt() and 0xFF).toULong()
            val num = (v % 900_000_000_000UL) + 100_000_000_000UL
            return fromDigits(num.toString())
        }

        fun parse(raw: String): LinuxRelayLink? {
            val digits = RelayCode.normalizeDigits(raw) ?: return null
            return fromDigits(digits)
        }
    }
}

object LinuxNetworkInfo {
    fun localIpv4Csv(): String = memScoped {
        val buf = allocArray<ByteVar>(512)
        tr_local_ipv4_csv(buf, 512u)
        buf.toKString().ifBlank { "127.0.0.1" }
    }

    fun globalIpv6(): String? = memScoped {
        val buf = allocArray<ByteVar>(128)
        if (tr_global_ipv6(buf, 128u) == 0) buf.toKString().takeIf { it.isNotBlank() } else null
    }
}

private class SseBox(
    val keyBytes: ByteArray,
    val cancelPtr: CPointer<IntVar>,
    val expectedType: String,
    val onEnvelope: (RelayEnvelope) -> Unit,
)

private val sseCallback = staticCFunction<CPointer<ByteVar>?, kotlinx.cinterop.COpaquePointer?, Unit> { dataPtr, ud ->
    if (dataPtr == null || ud == null) return@staticCFunction
    val box = ud.asStableRef<SseBox>().get()
    val rawJson = dataPtr.toKString()
    val env = LinuxRelayClient.decodeSseMessage(box.keyBytes, rawJson) ?: return@staticCFunction
    if (env.type == box.expectedType || (box.expectedType == "answer" && env.type == "denied")) {
        box.onEnvelope(env)
        if (box.expectedType == "answer") {
            box.cancelPtr.pointed.value = 1
        }
    }
}

object LinuxRelayClient {
    internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun encrypt(keyBytes: ByteArray, plaintext: String): String? = memScoped {
        val outCap = (plaintext.length * 2 + 256).coerceAtLeast(1024)
        val out = allocArray<ByteVar>(outCap)
        val n = keyBytes.usePinned { kp ->
            @Suppress("UNCHECKED_CAST")
            tr_relay_encrypt(kp.addressOf(0) as CPointer<UByteVar>, plaintext, out, outCap.toULong())
        }
        if (n <= 0) null else out.toKString()
    }

    fun decrypt(keyBytes: ByteArray, b64: String): String? = memScoped {
        val outCap = 32768
        val out = allocArray<ByteVar>(outCap)
        val n = keyBytes.usePinned { kp ->
            @Suppress("UNCHECKED_CAST")
            tr_relay_decrypt(kp.addressOf(0) as CPointer<UByteVar>, b64, out, outCap.toULong())
        }
        if (n < 0) null else out.toKString()
    }

    internal fun decodeSseMessage(keyBytes: ByteArray, dataJson: String): RelayEnvelope? {
        val msg = runCatching {
            json.parseToJsonElement(dataJson).jsonObject["message"]?.jsonPrimitive?.content
        }.getOrNull() ?: return null
        val plain = decrypt(keyBytes, msg) ?: return null
        return runCatching { json.decodeFromString<RelayEnvelope>(plain) }.getOrNull()
    }

    suspend fun publish(link: LinuxRelayLink, suffix: String, env: RelayEnvelope, maxAttempts: Int = 3): Result<Unit> =
        withContext(Dispatchers.IO) {
            val payload = encrypt(link.keyBytes, json.encodeToString(env))
                ?: return@withContext Result.failure(IllegalStateException("Encrypt failed"))
            val url = "${link.relayBase}/${link.roomId}-$suffix"
            val delays = longArrayOf(250L, 700L, 1_500L)
            var lastRc = -1
            for (attempt in 1..maxAttempts) {
                val rc = tr_http_post_text(url, payload, 8_000)
                if (rc == 0) return@withContext Result.success(Unit)
                lastRc = rc
                if (attempt < maxAttempts) delay(delays.getOrElse(attempt - 1) { 1_500L })
            }
            Result.failure(IllegalStateException("Relay publish failed ($lastRc)"))
        }

    suspend fun exchangeOffer(
        link: LinuxRelayLink,
        offer: RelayEnvelope,
        timeoutMs: Long = 35_000L,
    ): Result<RelayEnvelope> = withContext(Dispatchers.IO) {
        val answerUrl = "${link.relayBase}/${link.roomId}-answer/sse"
        val cancelPtr = malloc(4.toULong())!!.reinterpret<IntVar>()
        cancelPtr.pointed.value = 0
        var received: RelayEnvelope? = null
        val box = SseBox(link.keyBytes, cancelPtr, "answer") { env ->
            received = env
        }
        val ref = StableRef.create(box)
        try {
            val pubResult = coroutineScope {
                var err: Throwable? = null
                val pubJob = launch(Dispatchers.IO) {
                    delay(450L)
                    publish(link, "offer", offer).onFailure {
                        err = it
                        cancelPtr.pointed.value = 1
                    }
                }
                tr_http_sse_listen(answerUrl, timeoutMs, cancelPtr, sseCallback, ref.asCPointer())
                pubJob.join()
                err
            }
            if (pubResult != null) {
                return@withContext Result.failure(pubResult)
            }
            val reply = received ?: return@withContext Result.failure(
                IllegalStateException("Timed out waiting for host answer")
            )
            if (reply.type == "denied") {
                return@withContext Result.failure(IllegalStateException("Connection denied by host"))
            }
            Result.success(reply)
        } finally {
            cancelPtr.pointed.value = 1
            ref.dispose()
            free(cancelPtr)
        }
    }
}
