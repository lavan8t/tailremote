package com.tailremote.android.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Exact binary DataChannel wire protocol matching TailRemote:
 * - web/input-sender.js
 * - linux/src/host/tr_host_media.c
 */
object TailRemoteWireProtocol {
    const val OP_MOUSE_MOVE: Byte = 0x01
    const val OP_MOUSE_DOWN: Byte = 0x02
    const val OP_MOUSE_UP: Byte = 0x03
    const val OP_WHEEL: Byte = 0x04
    const val OP_KEY_DOWN: Byte = 0x05
    const val OP_KEY_UP: Byte = 0x06
    const val OP_TEXT: Byte = 0x07
    const val OP_MAGNIFY: Byte = 0x08

    const val OP_CURSOR_EMBEDDED: Byte = 0x10
    const val OP_CURSOR_SHAPE: Byte = 0x11
    const val OP_CLIPBOARD_TEXT: Byte = 0x12
    const val OP_CLIPBOARD_FILE: Byte = 0x13
    const val OP_SAS_RESULT: Byte = 0x14
    const val OP_CLIPBOARD_RICH: Byte = 0x15
    const val OP_HOST_UPDATE: Byte = 0x16

    const val MOD_SHIFT = 1
    const val MOD_CTRL = 2
    const val MOD_ALT = 4
    const val MOD_META = 8

    const val BUTTON_LEFT = 0
    const val BUTTON_MIDDLE = 1
    const val BUTTON_RIGHT = 2

    sealed interface ClientEvent {
        data class MouseMove(
            val x: Float,
            val y: Float,
            val modifiers: Int = 0,
            val seq: UInt = 1u,
        ) : ClientEvent

        data class MouseButton(
            val isDown: Boolean,
            val button: Int,
            val x: Float,
            val y: Float,
            val modifiers: Int = 0,
            val seq: UInt = 1u,
        ) : ClientEvent

        data class Wheel(
            val dx: Float,
            val dy: Float,
            val x: Float? = null,
            val y: Float? = null,
            val isPixel: Boolean = true,
            val modifiers: Int = 0,
        ) : ClientEvent

        data class Key(
            val isDown: Boolean,
            val code: String,
            val modifiers: Int = 0,
            val repeat: Boolean = false,
        ) : ClientEvent

        data class Text(val text: String) : ClientEvent

        data class Magnify(
            val phase: Int,
            val x: Float? = null,
            val y: Float? = null,
            val amount: Float = 0f,
        ) : ClientEvent
    }

    sealed interface HostEvent {
        data class CursorEmbedded(val embedded: Boolean) : HostEvent
        data class CursorShape(val shape: String) : HostEvent
        data class ClipboardText(val text: String, val fetchRequested: Boolean) : HostEvent
        data class SasResult(val ok: Boolean) : HostEvent
        data object ClipboardRich : HostEvent
    }

    fun toU16(normalized: Float): Int =
        (normalized.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)

    fun fromU16(value: Int): Float =
        (value and 0xFFFF).toFloat() / 65535f

    fun encodeMouseMove(x: Float, y: Float, modifiers: Int = 0, seq: UInt = 1u): ByteArray {
        return ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_MOUSE_MOVE)
            .put((modifiers and 0xFF).toByte())
            .putShort(toU16(x).toShort())
            .putShort(toU16(y).toShort())
            .putInt(seq.toInt())
            .array()
    }

    fun encodeMouseButton(
        isDown: Boolean,
        button: Int,
        x: Float,
        y: Float,
        modifiers: Int = 0,
        seq: UInt = 1u,
    ): ByteArray {
        return ByteBuffer.allocate(11).order(ByteOrder.LITTLE_ENDIAN)
            .put(if (isDown) OP_MOUSE_DOWN else OP_MOUSE_UP)
            .put((modifiers and 0xFF).toByte())
            .put((button and 0xFF).toByte())
            .putShort(toU16(x).toShort())
            .putShort(toU16(y).toShort())
            .putInt(seq.toInt())
            .array()
    }

    fun encodeWheel(
        dx: Float,
        dy: Float,
        x: Float? = null,
        y: Float? = null,
        isPixel: Boolean = true,
        modifiers: Int = 0,
    ): ByteArray {
        val hasCoords = x != null && y != null
        val flags = (if (isPixel) 1 else 0) or (if (hasCoords) 2 else 0)
        return ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_WHEEL)
            .put((modifiers and 0xFF).toByte())
            .put(flags.toByte())
            .putShort(if (hasCoords) toU16(x!!).toShort() else 0)
            .putShort(if (hasCoords) toU16(y!!).toShort() else 0)
            .putFloat(dx)
            .putFloat(dy)
            .array()
    }

    fun encodeKey(isDown: Boolean, code: String, modifiers: Int = 0, repeat: Boolean = false): ByteArray {
        val utf8 = code.toByteArray(Charsets.UTF_8)
        require(utf8.isNotEmpty() && utf8.size <= 255) { "Key code length must be 1..255 bytes" }
        return ByteBuffer.allocate(4 + utf8.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(if (isDown) OP_KEY_DOWN else OP_KEY_UP)
            .put((modifiers and 0xFF).toByte())
            .put(if (repeat) 1 else 0)
            .put(utf8.size.toByte())
            .put(utf8)
            .array()
    }

    fun encodeText(text: String): ByteArray {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val clampedLen = utf8.size.coerceAtMost(0xFFFF)
        return ByteBuffer.allocate(3 + clampedLen).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_TEXT)
            .putShort(clampedLen.toShort())
            .put(utf8, 0, clampedLen)
            .array()
    }

    fun decodeClientEvent(bytes: ByteArray): ClientEvent? {
        if (bytes.isEmpty()) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return when (bytes[0]) {
            OP_MOUSE_MOVE -> {
                if (bytes.size != 10) return null
                buf.position(1)
                val mods = buf.get().toInt() and 0xFF
                val x = fromU16(buf.short.toInt())
                val y = fromU16(buf.short.toInt())
                val seq = buf.int.toUInt()
                ClientEvent.MouseMove(x, y, mods, seq)
            }
            OP_MOUSE_DOWN, OP_MOUSE_UP -> {
                if (bytes.size != 11) return null
                buf.position(1)
                val mods = buf.get().toInt() and 0xFF
                val button = buf.get().toInt() and 0xFF
                val x = fromU16(buf.short.toInt())
                val y = fromU16(buf.short.toInt())
                val seq = buf.int.toUInt()
                ClientEvent.MouseButton(bytes[0] == OP_MOUSE_DOWN, button, x, y, mods, seq)
            }
            OP_WHEEL -> {
                if (bytes.size != 15) return null
                buf.position(1)
                val mods = buf.get().toInt() and 0xFF
                val flags = buf.get().toInt() and 0xFF
                val isPixel = (flags and 1) != 0
                val hasCoords = (flags and 2) != 0
                val x = buf.short.toInt()
                val y = buf.short.toInt()
                val dx = buf.float
                val dy = buf.float
                ClientEvent.Wheel(
                    dx = dx,
                    dy = dy,
                    x = if (hasCoords) fromU16(x) else null,
                    y = if (hasCoords) fromU16(y) else null,
                    isPixel = isPixel,
                    modifiers = mods,
                )
            }
            OP_KEY_DOWN, OP_KEY_UP -> {
                if (bytes.size < 5) return null
                val mods = bytes[1].toInt() and 0xFF
                val repeat = bytes[2].toInt() != 0
                val len = bytes[3].toInt() and 0xFF
                if (4 + len > bytes.size) return null
                val code = String(bytes, 4, len, Charsets.UTF_8)
                ClientEvent.Key(bytes[0] == OP_KEY_DOWN, code, mods, repeat)
            }
            OP_TEXT -> {
                if (bytes.size < 3) return null
                buf.position(1)
                val len = buf.short.toInt() and 0xFFFF
                if (3 + len > bytes.size) return null
                val text = String(bytes, 3, len, Charsets.UTF_8).replace("\u0000", "")
                ClientEvent.Text(text)
            }
            OP_MAGNIFY -> {
                if (bytes.size != 11) return null
                buf.position(1)
                val phase = buf.get().toInt() and 0xFF
                val hasPos = (buf.get().toInt() and 1) != 0
                val x = buf.short.toInt()
                val y = buf.short.toInt()
                val amount = buf.float
                ClientEvent.Magnify(
                    phase = phase,
                    x = if (hasPos) fromU16(x) else null,
                    y = if (hasPos) fromU16(y) else null,
                    amount = if (amount.isFinite()) amount else 0f,
                )
            }
            else -> null
        }
    }

    fun encodeCursorEmbedded(embedded: Boolean): ByteArray =
        byteArrayOf(OP_CURSOR_EMBEDDED, if (embedded) 1 else 0)

    fun encodeClipboardText(text: String, fetch: Boolean = false): ByteArray {
        val utf8 = if (fetch) ByteArray(0) else text.toByteArray(Charsets.UTF_8)
        return ByteBuffer.allocate(6 + utf8.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(OP_CLIPBOARD_TEXT)
            .put(if (fetch) 1 else 0)
            .putInt(utf8.size)
            .put(utf8)
            .array()
    }

    fun decodeHostEvent(bytes: ByteArray): HostEvent? {
        if (bytes.isEmpty()) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return when (bytes[0]) {
            OP_CURSOR_EMBEDDED -> {
                if (bytes.size < 2) return null
                HostEvent.CursorEmbedded(bytes[1].toInt() != 0)
            }
            OP_CURSOR_SHAPE -> {
                if (bytes.size < 2) return null
                val len = bytes[1].toInt() and 0xFF
                if (bytes.size < 2 + len) return null
                HostEvent.CursorShape(String(bytes, 2, len, Charsets.UTF_8))
            }
            OP_CLIPBOARD_TEXT -> {
                if (bytes.size < 6) return null
                buf.position(1)
                val flags = buf.get().toInt() and 0xFF
                val len = buf.int
                if ((flags and 1) != 0) return HostEvent.ClipboardText("", fetchRequested = true)
                if (len < 0 || bytes.size < 6 + len) return null
                HostEvent.ClipboardText(String(bytes, 6, len, Charsets.UTF_8), fetchRequested = false)
            }
            OP_SAS_RESULT -> {
                if (bytes.size < 2) return null
                HostEvent.SasResult(bytes[1].toInt() != 0)
            }
            OP_CLIPBOARD_RICH -> HostEvent.ClipboardRich
            else -> null
        }
    }
}
