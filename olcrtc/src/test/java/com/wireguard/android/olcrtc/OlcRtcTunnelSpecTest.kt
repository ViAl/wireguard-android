package com.wireguard.android.olcrtc

import org.junit.Assert.*
import org.junit.Test

class OlcRtcTunnelSpecTest {

    @Test
    fun `hev config enables mapdns on the announced DNS address`() {
        val conf = OlcRtcTunnelSpec.hevConfig(1080, null, null)
        assertTrue(conf.contains("mapdns:\n  address: ${OlcRtcTunnelSpec.DNS_ADDRESS}\n  port: 53\n"))
        assertTrue(conf.contains("  network: ${OlcRtcTunnelSpec.FAKE_IP_NETWORK}\n"))
        assertTrue(conf.contains("  netmask: ${OlcRtcTunnelSpec.FAKE_IP_NETMASK}\n"))
        assertTrue(conf.contains("socks5:\n  address: 127.0.0.1\n  port: 1080\n"))
    }

    @Test
    fun `hev config has no credentials without a socks user`() {
        val conf = OlcRtcTunnelSpec.hevConfig(1080, "", "x")
        assertFalse(conf.contains("username"))
        assertFalse(conf.contains("password"))
    }

    @Test
    fun `hev config quotes credentials`() {
        val conf = OlcRtcTunnelSpec.hevConfig(2000, "us'er", "p: #ass")
        assertTrue(conf.contains("  username: 'us''er'\n"))
        assertTrue(conf.contains("  password: 'p: #ass'\n"))
    }

    @Test
    fun `hev config only uses keys hev understands`() {
        val known = setOf(
            "tunnel", "mtu", "socks5", "address", "port", "udp", "username", "password",
            "mapdns", "network", "netmask", "cache-size", "misc", "task-stack-size",
            "connect-timeout", "tcp-read-write-timeout", "udp-read-write-timeout", "log-level",
        )
        val keys = OlcRtcTunnelSpec.hevConfig(1080, "u", "p").lines()
            .filter { it.isNotBlank() }
            .map { it.trim().substringBefore(":") }
        assertEquals(emptyList<String>(), keys.filter { it !in known })
    }

    @Test
    fun `fake ip prefix matches netmask`() {
        val bits = OlcRtcTunnelSpec.FAKE_IP_NETMASK.split(".").sumOf { Integer.bitCount(it.toInt()) }
        assertEquals(OlcRtcTunnelSpec.FAKE_IP_PREFIX, bits)
    }

    @Test
    fun `dns address is inside the tun subnet`() {
        assertEquals(
            OlcRtcTunnelSpec.TUN_IPV4.substringBeforeLast("."),
            OlcRtcTunnelSpec.DNS_ADDRESS.substringBeforeLast(".")
        )
        assertNotEquals(OlcRtcTunnelSpec.TUN_IPV4, OlcRtcTunnelSpec.DNS_ADDRESS)
    }

    @Test
    fun `reconnect backoff grows and caps at one minute`() {
        val delays = (0..10).map { OlcRtcTunnelSpec.reconnectDelayMs(it) }
        assertEquals(listOf(0L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L), delays.take(7))
        assertTrue(delays.drop(6).all { it == 60_000L })
        assertTrue(delays.zipWithNext().all { (a, b) -> b >= a })
    }

    @Test
    fun `redact hides identifiers`() {
        assertEquals("<empty>", OlcRtcTunnelSpec.redact(null))
        assertEquals("***", OlcRtcTunnelSpec.redact("abcd"))
        assertEquals("roo…(10)", OlcRtcTunnelSpec.redact("room-12345"))
    }
}
