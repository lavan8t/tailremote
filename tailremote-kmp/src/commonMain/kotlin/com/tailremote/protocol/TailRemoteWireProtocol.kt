package com.tailremote.protocol

import kotlin.math.roundToInt

/**
 * Pure Kotlin Multiplatform binary DataChannel wire protocol (byte-identical to Android & Web).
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

    const val MOD_SHIFT = 1
    const val MOD_CTRL = 2
    const val MOD_ALT = 4
    const val MOD_META = 8

    const val BUTTON_LEFT = 0
    const val BUTTON_MIDDLE = 1
    const val BUTTON_RIGHT = 2

    sealed interface ClientEvent {
        data class MouseMove(val x: Float, val y: Float, val modifiers: Int = 0, val seq: UInt = 1u) : ClientEvent
        data class MouseButton(val isDown: Boolean, val button: Int, val x: Float, val y: Float, val modifiers: Int = 0, val seq: UInt = 1u) : ClientEvent
        data class Wheel(val dx: Float, val dy: Float, val x: Float? = null, val y: Float? = null, val isPixel: Boolean = true, val modifiers: Int = 0) : ClientEvent
        data class Key(val isDown: Boolean, val code: String, val modifiers: Int = 0, val repeat: Boolean = false) : ClientEvent
        data class Text(val text: String) : ClientEvent
    }

    private fun toU16(normalized: Float): Int =
        (normalized.coerceIn(0f, 1f) * 65535f).roundToInt().coerceIn(0, 65535)

    private fun fromU16(value: Int): Float =
        (value and 0xFFFF).toFloat() / 65535f

    private fun ByteArray.putU16LE(offset: Int, v: Int) {
        this[offset] = (v and 0xFF).toByte()
        this[offset + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun ByteArray.putI32LE(offset: Int, v: Int) {
        this[offset] = (v and 0xFF).toByte()
        this[offset + 1] = ((v ushr 8) and 0xFF).toByte()
        this[offset + 2] = ((v ushr 16) and 0xFF).toByte()
        this[offset + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    private fun ByteArray.getU16LE(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.getI32LE(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)

    fun encodeMouseMove(x: Float, y: Float, modifiers: Int = 0, seq: UInt = 1u): ByteArray {
        val out = ByteArray(10)
        out[0] = OP_MOUSE_MOVE
        out[1] = (modifiers and 0xFF).toByte()
        out.putU16LE(2, toU16(x))
        out.putU16LE(4, toU16(y))
        out.putI32LE(6, seq.toInt())
        return out
    }

    fun encodeMouseButton(isDown: Boolean, button: Int, x: Float, y: Float, modifiers: Int = 0, seq: UInt = 1u): ByteArray {
        val out = ByteArray(11)
        out[0] = if (isDown) OP_MOUSE_DOWN else OP_MOUSE_UP
        out[1] = (modifiers and 0xFF).toByte()
        out[2] = (button and 0xFF).toByte()
        out.putU16LE(3, toU16(x))
        out.putU16LE(5, toU16(y))
        out.putI32LE(7, seq.toInt())
        return out
    }

    fun encodeWheel(dx: Float, dy: Float, x: Float? = null, y: Float? = null, isPixel: Boolean = true, modifiers: Int = 0): ByteArray {
        val hasCoords = x != null && y != null
        val flags = (if (isPixel) 1 else 0) or (if (hasCoords) 2 else 0)
        val out = ByteArray(15)
        out[0] = OP_WHEEL
        out[1] = (modifiers and 0xFF).toByte()
        out[2] = flags.toByte()
        out.putU16LE(3, if (hasCoords) toU16(x) else 0)
        out.putU16LE(5, if (hasCoords) toU16(y) else 0)
        out.putI32LE(7, dx.toRawBits())
        out.putI32LE(11, dy.toRawBits())
        return out
    }

    fun encodeKey(isDown: Boolean, code: String, modifiers: Int = 0, repeat: Boolean = false): ByteArray {
        val utf8 = code.encodeToByteArray()
        val len = utf8.size.coerceAtMost(255)
        val out = ByteArray(4 + len)
        out[0] = if (isDown) OP_KEY_DOWN else OP_KEY_UP
        out[1] = (modifiers and 0xFF).toByte()
        out[2] = if (repeat) 1 else 0
        out[3] = len.toByte()
        utf8.copyInto(out, 4, 0, len)
        return out
    }

    fun encodeText(text: String): ByteArray {
        val utf8 = text.encodeToByteArray()
        val len = utf8.size.coerceAtMost(0xFFFF)
        val out = ByteArray(3 + len)
        out[0] = OP_TEXT
        out.putU16LE(1, len)
        utf8.copyInto(out, 3, 0, len)
        return out
    }

    fun encodeCursorEmbedded(embedded: Boolean): ByteArray =
        byteArrayOf(OP_CURSOR_EMBEDDED, if (embedded) 1 else 0)

    fun decodeClientEvent(bytes: ByteArray): ClientEvent? {
        if (bytes.isEmpty()) return null
        return when (bytes[0]) {
            OP_MOUSE_MOVE -> {
                if (bytes.size != 10) return null
                ClientEvent.MouseMove(
                    x = fromU16(bytes.getU16LE(2)),
                    y = fromU16(bytes.getU16LE(4)),
                    modifiers = bytes[1].toInt() and 0xFF,
                    seq = bytes.getI32LE(6).toUInt(),
                )
            }
            OP_MOUSE_DOWN, OP_MOUSE_UP -> {
                if (bytes.size != 11) return null
                ClientEvent.MouseButton(
                    isDown = bytes[0] == OP_MOUSE_DOWN,
                    button = bytes[2].toInt() and 0xFF,
                    x = fromU16(bytes.getU16LE(3)),
                    y = fromU16(bytes.getU16LE(5)),
                    modifiers = bytes[1].toInt() and 0xFF,
                    seq = bytes.getI32LE(7).toUInt(),
                )
            }
            OP_WHEEL -> {
                if (bytes.size != 15) return null
                val flags = bytes[2].toInt() and 0xFF
                val hasCoords = (flags and 2) != 0
                ClientEvent.Wheel(
                    dx = Float.fromBits(bytes.getI32LE(7)),
                    dy = Float.fromBits(bytes.getI32LE(11)),
                    x = if (hasCoords) fromU16(bytes.getU16LE(3)) else null,
                    y = if (hasCoords) fromU16(bytes.getU16LE(5)) else null,
                    isPixel = (flags and 1) != 0,
                    modifiers = bytes[1].toInt() and 0xFF,
                )
            }
            OP_KEY_DOWN, OP_KEY_UP -> {
                if (bytes.size < 5) return null
                val len = bytes[3].toInt() and 0xFF
                if (4 + len > bytes.size) return null
                val code = bytes.decodeToString(4, 4 + len)
                ClientEvent.Key(bytes[0] == OP_KEY_DOWN, code, bytes[1].toInt() and 0xFF, bytes[2].toInt() != 0)
            }
            OP_TEXT -> {
                if (bytes.size < 3) return null
                val len = bytes.getU16LE(1)
                if (3 + len > bytes.size) return null
                ClientEvent.Text(bytes.decodeToString(3, 3 + len).replace("\u0000", ""))
            }
            else -> null
        }
    }
}
