package com.wireguard.android.olcrtc

/**
 * Static parameters of the OlcRTC TUN interface and the hev-socks5-tunnel config.
 *
 * Pure Kotlin so it can be unit-tested.
 *
 * Why mapdns: the olcrtc SOCKS5 listener only implements CONNECT (no UDP ASSOCIATE),
 * so plain UDP DNS can never reach a resolver through the tunnel. hev-socks5-tunnel's
 * mapdns answers DNS queries sent to [DNS_ADDRESS] locally with fake IPs from
 * [FAKE_IP_NETWORK]; TCP connections to those fake IPs are then sent to the server
 * as SOCKS CONNECT requests with the original domain name, so the remote side resolves it.
 */
object OlcRtcTunnelSpec {
    const val MTU = 1500

    /**
     * A /30 in 172.19.0.0/16, which home and mobile networks rarely use. The previous 10.0.2.0/24
     * collided with the Android emulator LAN (gateway 10.0.2.2) and with some Wi-Fi networks:
     * the /32 route to DNS_ADDRESS then hijacked the real gateway.
     */
    const val TUN_IPV4 = "172.19.0.1"
    const val TUN_IPV4_PREFIX = 30

    /**
     * IPv6 is always captured into the TUN. The olcrtc server cannot carry IPv6
     * destinations (SOCKS ATYP 4 is rejected), so IPv6 connections fail fast and
     * apps fall back to IPv4 — instead of leaking the real address outside the VPN.
     */
    const val TUN_IPV6 = "fd00:1:2:3::1"
    const val TUN_IPV6_PREFIX = 64

    /** DNS server announced to the system; answered locally by hev mapdns. */
    const val DNS_ADDRESS = "172.19.0.2"
    const val DNS_PORT = 53

    /** Fake-IP pool for mapdns (RFC 2544 benchmarking range, never routed on the internet). */
    const val FAKE_IP_NETWORK = "198.18.0.0"
    const val FAKE_IP_NETMASK = "255.254.0.0"
    const val FAKE_IP_PREFIX = 15

    fun hevConfig(socksPort: Int, socksUser: String?, socksPass: String?): String = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $MTU")
        appendLine("socks5:")
        appendLine("  address: 127.0.0.1")
        appendLine("  port: $socksPort")
        // The olcrtc SOCKS server supports neither UDP ASSOCIATE nor hev's UDP-in-TCP,
        // so non-DNS UDP is dropped either way; 'udp' fails fast instead of holding TCP streams.
        appendLine("  udp: 'udp'")
        if (!socksUser.isNullOrEmpty()) {
            appendLine("  username: ${yamlQuote(socksUser)}")
            appendLine("  password: ${yamlQuote(socksPass ?: "")}")
        }
        appendLine("mapdns:")
        appendLine("  address: $DNS_ADDRESS")
        appendLine("  port: $DNS_PORT")
        appendLine("  network: $FAKE_IP_NETWORK")
        appendLine("  netmask: $FAKE_IP_NETMASK")
        appendLine("  cache-size: 10000")
        appendLine("misc:")
        appendLine("  task-stack-size: 24576")
        appendLine("  connect-timeout: 10000")
        appendLine("  tcp-read-write-timeout: 300000")
        appendLine("  udp-read-write-timeout: 60000")
        appendLine("  log-level: warn")
    }

    /** YAML single-quoted scalar: the only escape is doubling the quote. */
    internal fun yamlQuote(s: String): String = "'" + s.replace("'", "''") + "'"

    /** Reconnect backoff: 0s, 2s, 4s, 8s, 16s, 32s, then 60s. */
    fun reconnectDelayMs(attempt: Int): Long = when {
        attempt <= 0 -> 0L
        attempt >= 6 -> 60_000L
        else -> 1_000L shl attempt
    }

    /** Shorten identifiers before logging them. */
    fun redact(value: String?): String = when {
        value.isNullOrEmpty() -> "<empty>"
        value.length <= 4 -> "***"
        else -> value.take(3) + "…(${value.length})"
    }
}
