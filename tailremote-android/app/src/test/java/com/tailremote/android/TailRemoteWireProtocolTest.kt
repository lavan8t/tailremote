package com.tailremote.android

import com.tailremote.android.data.AndroidRemoteAction
import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.protocol.TailRemoteWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailRemoteWireProtocolTest {
    @Test
    fun mouseMoveRoundTrip() {
        val encoded = TailRemoteWireProtocol.encodeMouseMove(0.25f, 0.75f, TailRemoteWireProtocol.MOD_CTRL, 42u)
        assertEquals(10, encoded.size)
        assertEquals(0x01.toByte(), encoded[0])
        val decoded = TailRemoteWireProtocol.decodeClientEvent(encoded)
        assertTrue(decoded is TailRemoteWireProtocol.ClientEvent.MouseMove)
        val move = decoded as TailRemoteWireProtocol.ClientEvent.MouseMove
        assertEquals(0.25f, move.x, 0.001f)
        assertEquals(0.75f, move.y, 0.001f)
        assertEquals(TailRemoteWireProtocol.MOD_CTRL, move.modifiers)
        assertEquals(42u, move.seq)
    }

    @Test
    fun mouseButtonRoundTrip() {
        val encoded = TailRemoteWireProtocol.encodeMouseButton(
            isDown = true,
            button = TailRemoteWireProtocol.BUTTON_RIGHT,
            x = 0.5f,
            y = 0.5f,
            modifiers = TailRemoteWireProtocol.MOD_SHIFT,
            seq = 7u,
        )
        assertEquals(11, encoded.size)
        assertEquals(0x02.toByte(), encoded[0])
        val decoded = TailRemoteWireProtocol.decodeClientEvent(encoded) as TailRemoteWireProtocol.ClientEvent.MouseButton
        assertTrue(decoded.isDown)
        assertEquals(TailRemoteWireProtocol.BUTTON_RIGHT, decoded.button)
        assertEquals(TailRemoteWireProtocol.MOD_SHIFT, decoded.modifiers)
        assertEquals(7u, decoded.seq)
    }

    @Test
    fun wheelRoundTrip() {
        val encoded = TailRemoteWireProtocol.encodeWheel(dx = -12.5f, dy = 48.0f, x = 0.4f, y = 0.6f, isPixel = true)
        assertEquals(15, encoded.size)
        val decoded = TailRemoteWireProtocol.decodeClientEvent(encoded) as TailRemoteWireProtocol.ClientEvent.Wheel
        assertEquals(-12.5f, decoded.dx, 0.01f)
        assertEquals(48.0f, decoded.dy, 0.01f)
        assertTrue(decoded.isPixel)
        assertNotNull(decoded.x)
        assertNotNull(decoded.y)
    }

    @Test
    fun keyAndTextRoundTrip() {
        val keyBytes = TailRemoteWireProtocol.encodeKey(true, "KeyA", TailRemoteWireProtocol.MOD_CTRL)
        val keyEvt = TailRemoteWireProtocol.decodeClientEvent(keyBytes) as TailRemoteWireProtocol.ClientEvent.Key
        assertTrue(keyEvt.isDown)
        assertEquals("KeyA", keyEvt.code)
        assertEquals(TailRemoteWireProtocol.MOD_CTRL, keyEvt.modifiers)

        val textBytes = TailRemoteWireProtocol.encodeText("Hello Android 👋")
        val textEvt = TailRemoteWireProtocol.decodeClientEvent(textBytes) as TailRemoteWireProtocol.ClientEvent.Text
        assertEquals("Hello Android 👋", textEvt.text)
    }

    @Test
    fun hostClipboardRoundTrip() {
        val bytes = TailRemoteWireProtocol.encodeClipboardText("copied value")
        val decoded = TailRemoteWireProtocol.decodeHostEvent(bytes) as TailRemoteWireProtocol.HostEvent.ClipboardText
        assertEquals("copied value", decoded.text)
        assertFalse(decoded.fetchRequested)
    }

    @Test
    fun androidActionParsing() {
        assertEquals(AndroidRemoteAction.BACK, AndroidRemoteAction.fromWire("android-action:back"))
        assertEquals(AndroidRemoteAction.RECENTS, AndroidRemoteAction.fromWire("android-action:RECENTS"))
        assertNull(AndroidRemoteAction.fromWire("request-keyframe"))
    }

    @Test
    fun hostInputParsing() {
        val ts = NetworkUtils.parseHostInput("fed.tailed95e6.ts.net:7443")
        assertEquals("https://fed.tailed95e6.ts.net:7443", ts?.baseUrl)
        assertEquals("", ts?.token)

        val direct = NetworkUtils.parseHostInput("http://192.168.1.42:7444/T/deadbeef1234")
        assertEquals("http://192.168.1.42:7444", direct?.baseUrl)
        assertEquals("deadbeef1234", direct?.token)

        val query = NetworkUtils.parseHostInput("http://100.78.135.122:7444?token=abc999")
        assertEquals("http://100.78.135.122:7444", query?.baseUrl)
        assertEquals("abc999", query?.token)

        assertTrue(NetworkUtils.isTailscaleIpv4("100.127.3.77"))
        assertTrue(NetworkUtils.isTailscaleIpv4("100.64.0.1"))
        assertFalse(NetworkUtils.isTailscaleIpv4("192.168.1.2"))
        assertFalse(NetworkUtils.isTailscaleIpv4("100.128.0.1"))
    }
}
