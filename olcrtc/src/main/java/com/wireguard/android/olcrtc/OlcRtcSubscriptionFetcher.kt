package com.wireguard.android.olcrtc

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * Downloads an olcrtc subscription.
 *
 * [fetchViaSocks] goes through the running tunnel (the local olcrtc SOCKS listener), so a URL
 * such as `http://127.0.0.1:8899/…` reaches the exit node's own loopback: the subscription, which
 * carries the shared key, never has to be published on the internet. Only plain `http://` is
 * supported there; the olcrtc tunnel is already encrypted end to end.
 *
 * Pure JVM code so it can be unit-tested against a fake SOCKS/HTTP server.
 */
object OlcRtcSubscriptionFetcher {

    fun fetchViaSocks(
        url: String,
        socksPort: Int,
        user: String?,
        pass: String?,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 20_000,
    ): String {
        val uri = URI(url)
        if (uri.scheme != "http") throw IOException("only http:// is fetched through the tunnel")
        val host = uri.host ?: throw IOException("no host in $url")
        val port = if (uri.port > 0) uri.port else 80
        val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
        val target = Socks5Probe.Target(host, port, useIpv4Literal = IPV4.matches(host))
        Socks5Probe.openTunnel(socksPort, user, pass, target, connectTimeoutMs, readTimeoutMs).use { sock ->
            val hostHeader = if (port == 80) host else "$host:$port"
            sock.getOutputStream().apply {
                write("GET $path HTTP/1.0\r\nHost: $hostHeader\r\nUser-Agent: olcrtc-android\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            return parseHttpResponse(readCapped(sock.getInputStream(), OlcRtcSubscription.MAX_SIZE_BYTES + 8 * 1024))
        }
    }

    /** Direct download (bypassing the tunnel); the :olcrtc process is excluded from the VPN. */
    fun fetchDirect(url: String, timeoutMs: Int = 15_000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "olcrtc-android")
            val code = conn.responseCode
            if (code != 200) throw IOException("HTTP $code")
            val body = readCapped(conn.inputStream, OlcRtcSubscription.MAX_SIZE_BYTES)
            return String(body, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    internal fun parseHttpResponse(raw: ByteArray): String {
        val headerEnd = indexOf(raw, "\r\n\r\n".toByteArray())
        if (headerEnd < 0) throw IOException("malformed HTTP response")
        val statusLine = String(raw, 0, raw.indexOfFirst { it == '\r'.code.toByte() }.coerceAtLeast(0), Charsets.ISO_8859_1)
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw IOException("malformed status line")
        if (code != 200) throw IOException("HTTP $code")
        val body = raw.copyOfRange(headerEnd + 4, raw.size)
        if (body.size > OlcRtcSubscription.MAX_SIZE_BYTES) throw IOException("subscription too large")
        return String(body, Charsets.UTF_8)
    }

    private fun readCapped(inp: InputStream, cap: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = inp.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > cap) throw IOException("subscription too large")
        }
        return out.toByteArray()
    }

    private fun indexOf(data: ByteArray, pattern: ByteArray): Int {
        outer@ for (i in 0..data.size - pattern.size) {
            for (j in pattern.indices) if (data[i + j] != pattern[j]) continue@outer
            return i
        }
        return -1
    }

    /**
     * True for a source on the exit node's own loopback: it only exists at the far end of the
     * tunnel, so it is fetched through SOCKS and only while connected. Anything else is a public
     * mirror fetched directly (this app is always outside its own VPN).
     */
    fun isInTunnel(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase()?.removeSurrounding("[", "]") ?: return false
        return url.startsWith("http://", ignoreCase = true) &&
            (host == "localhost" || host == "::1" || host.startsWith("127.") && IPV4.matches(host))
    }

    private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
}
