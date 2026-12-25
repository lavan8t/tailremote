package com.tailremote.android

import com.tailremote.android.network.NetworkUtils
import com.tailremote.android.network.RelayLink
import com.tailremote.android.network.TailRemoteRelayClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TailRemoteNetworkTest {
    @Test
    fun relayCodeGenerateAndParseRoundTrip() {
        val link = RelayLink.generate()
        assertEquals(14, link.code.length) // "XXXX XXXX XXXX"
        assertTrue(link.code.matches(Regex("\\d{4} \\d{4} \\d{4}")))

        val parsedSpaced = RelayLink.parse(link.code)
        val parsedCompact = RelayLink.parse(link.code.replace(" ", ""))
        val parsedDashed = RelayLink.parse(link.code.replace(" ", "-"))
        val parsedLegacy = RelayLink.parse("482 917 305")

        assertNotNull(parsedSpaced)
        assertNotNull(parsedCompact)
        assertNotNull(parsedDashed)
        assertNotNull(parsedLegacy)
        assertEquals(link.roomId, parsedSpaced?.roomId)
        assertEquals(link.roomId, parsedCompact?.roomId)
        assertEquals(link.roomId, parsedDashed?.roomId)
        assertTrue(link.keyBytes.contentEquals(parsedSpaced?.keyBytes))
    }

    @Test
    fun relayCodeRejectsInvalidInput() {
        assertNull(RelayLink.parse(""))
        assertNull(RelayLink.parse("12345678"))
        assertNull(RelayLink.parse("1234567890"))
        assertNull(RelayLink.parse("abc def ghi"))
        assertNull(RelayLink.parse("tr://short#bad"))
    }

    @Test
    fun relayPayloadGzipAesGcmRoundTripAndShrinksSdp() {
        val link = RelayLink.generate()
        val fakeSdp = buildString {
            appendLine("v=0")
            appendLine("o=- 123456789 2 IN IP4 127.0.0.1")
            appendLine("s=-")
            appendLine("t=0 0")
            repeat(18) { i ->
                appendLine("a=candidate:$i 1 udp 2122260223 192.168.1.${10 + i} ${50000 + i} typ host generation 0")
            }
            appendLine("a=fingerprint:sha-256 AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99")
            appendLine("a=ice-ufrag:tailremoteufrag")
            appendLine("a=ice-pwd:tailremoteicepassword1234567890")
        }

        val encrypted = TailRemoteRelayClient.encryptPayload(link.keyBytes, fakeSdp)
        assertEquals(0x01.toByte(), encrypted[0])
        assertTrue("Expected gzip+GCM payload to stay under ntfy 4KB limit (was ${encrypted.size})", encrypted.size < 2048)

        val decrypted = TailRemoteRelayClient.decryptPayload(link.keyBytes, encrypted)
        assertEquals(fakeSdp, decrypted)

        val otherKey = RelayLink.generate().keyBytes
        assertNull(TailRemoteRelayClient.decryptPayload(otherKey, encrypted))
    }

    @Test
    fun parseHostInputHandlesEdgeCases() {
        assertNull(NetworkUtils.parseHostInput("   "))
        val bareIp = NetworkUtils.parseHostInput("192.168.0.12:7444")
        assertEquals("http://192.168.0.12:7444", bareIp?.baseUrl)
        assertEquals("", bareIp?.token)

        val tsPath = NetworkUtils.parseHostInput("https://phone.tailnet.ts.net:7443/T/secret42")
        assertEquals("https://phone.tailnet.ts.net:7443", tsPath?.baseUrl)
        assertEquals("secret42", tsPath?.token)

        val withQuery = NetworkUtils.parseHostInput("10.0.0.5:7444?token=xyz123", fallbackToken = "fallback")
        assertEquals("http://10.0.0.5:7444", withQuery?.baseUrl)
        assertEquals("xyz123", withQuery?.token)

        val fallback = NetworkUtils.parseHostInput("10.0.0.5:7444", fallbackToken = "kept")
        assertEquals("kept", fallback?.token)
    }
}
