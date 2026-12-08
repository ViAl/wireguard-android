package com.wireguard.android.olcrtc

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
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
        val req = HttpTarget.of(url)
        val target = Socks5Probe.Target(req.host, req.port, useIpv4Literal = IPV4.matches(req.host))
        Socks5Probe.openTunnel(socksPort, user, pass, target, connectTimeoutMs, readTimeoutMs).use { return req.exchange(it) }
    }

    /** Plain HTTP/1.0 GET over an already connected socket (tunnel or direct). */
    private class HttpTarget(val host: String, val port: Int, val path: String) {
        fun exchange(sock: Socket): String {
            val hostHeader = if (port == 80) host else "$host:$port"
            sock.getOutputStream().apply {
                write("GET $path HTTP/1.0\r\nHost: $hostHeader\r\nUser-Agent: olcrtc-android\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            return parseHttpResponse(readCapped(sock.getInputStream(), OlcRtcSubscription.MAX_SIZE_BYTES + 8 * 1024))
        }

        companion object {
            fun of(url: String): HttpTarget {
                val uri = URI(url)
                if (!uri.scheme.equals("http", ignoreCase = true)) throw IOException("only http:// is fetched over a raw socket")
                val host = uri.host?.removeSurrounding("[", "]") ?: throw IOException("no host in URL")
                val path = (uri.rawPath?.ifEmpty { "/" } ?: "/") + (uri.rawQuery?.let { "?$it" } ?: "")
                return HttpTarget(host, if (uri.port > 0) uri.port else 80, path)
            }
        }
    }

    /** A direct download; [viaHttpsOnly] is false if any hop (redirects included) was plain HTTP. */
    data class Download(val body: String, val viaHttpsOnly: Boolean)

    /** 3xx with a Location header; [fetchDirect] follows it. */
    internal class HttpRedirect(val location: String) : IOException("redirect to $location")

    private const val MAX_REDIRECTS = 3

    /**
     * Direct download (bypassing the tunnel); this app is always outside its own VPN. Follows up
     * to [MAX_REDIRECTS] redirects, also between http and https. `http://` goes over a raw socket:
     * Android's cleartext policy blocks HttpURLConnection there, and plain HTTP is fine for a
     * beacon (encrypted and authenticated). The caller must accept nothing but a beacon unless
     * [Download.viaHttpsOnly].
     */
    fun fetchDirect(url: String, timeoutMs: Int = 15_000): Download {
        var current = url
        var httpsOnly = true
        repeat(MAX_REDIRECTS + 1) {
            val plain = current.startsWith("http://", ignoreCase = true)
            if (plain) httpsOnly = false
            try {
                return Download(if (plain) fetchPlainHttp(current, timeoutMs) else fetchHttps(current, timeoutMs), httpsOnly)
            } catch (r: HttpRedirect) {
                current = URI(current).resolve(r.location.trim()).toString()
                if (!current.startsWith("http://", true) && !current.startsWith("https://", true)) {
                    throw IOException("redirect to an unsupported URL")
                }
            }
        }
        throw IOException("too many redirects")
    }

    private fun fetchPlainHttp(url: String, timeoutMs: Int): String {
        val req = HttpTarget.of(url)
        Socket().use { sock ->
            sock.connect(InetSocketAddress(req.host, req.port), timeoutMs)
            sock.soTimeout = timeoutMs
            return req.exchange(sock)
        }
    }

    private fun fetchHttps(url: String, timeoutMs: Int): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = false // handled by fetchDirect, which tracks plain hops
            conn.setRequestProperty("User-Agent", "olcrtc-android")
            val code = conn.responseCode
            if (code in REDIRECT_CODES) conn.getHeaderField("Location")?.let { throw HttpRedirect(it) }
            if (code != 200) throw IOException("HTTP $code")
            val body = readCapped(conn.inputStream, OlcRtcSubscription.MAX_SIZE_BYTES)
            return String(body, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)

    internal fun parseHttpResponse(raw: ByteArray): String {
        val headerEnd = indexOf(raw, "\r\n\r\n".toByteArray())
        if (headerEnd < 0) throw IOException("malformed HTTP response")
        val statusLine = String(raw, 0, raw.indexOfFirst { it == '\r'.code.toByte() }.coerceAtLeast(0), Charsets.ISO_8859_1)
        val code = statusLine.split(' ').getOrNull(1)?.toIntOrNull()
            ?: throw IOException("malformed status line")
        if (code in REDIRECT_CODES) {
            String(raw, 0, headerEnd, Charsets.ISO_8859_1).split("\r\n").drop(1)
                .firstOrNull { it.startsWith("location:", ignoreCase = true) }
                ?.let { throw HttpRedirect(it.substringAfter(':').trim()) }
        }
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
