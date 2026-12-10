package com.wireguard.android.olcrtc

import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Minimal SOCKS5 client used to verify that the local olcrtc SOCKS listener can
 * actually reach the internet through the remote peer.
 *
 * Pure JVM code (no Android dependencies) so it can be unit-tested against a fake
 * SOCKS server.
 */
object Socks5Probe {

    data class Target(val host: String, val port: Int, val useIpv4Literal: Boolean = false)

    data class Result(val success: Boolean, val detail: String)

    /** Default targets: an IPv4 literal (no DNS needed) and two domains (resolved by the server). */
    val DEFAULT_TARGETS = listOf(
        Target("1.1.1.1", 80, useIpv4Literal = true),
        Target("connectivitycheck.gstatic.com", 80),
        Target("example.com", 80),
    )

    private val REP_CODES = mapOf(
        0x00 to "Success",
        0x01 to "General SOCKS server failure",
        0x02 to "Connection not allowed by ruleset",
        0x03 to "Network unreachable",
        0x04 to "Host unreachable",
        0x05 to "Connection refused",
        0x06 to "TTL expired",
        0x07 to "Command not supported",
        0x08 to "Address type not supported",
    )

    /**
     * Try each target in turn; succeed as soon as one returns HTTP response bytes.
     * Every target uses a fresh TCP connection to the SOCKS listener.
     */
    fun probe(
        socksPort: Int,
        user: String?,
        pass: String?,
        targets: List<Target> = DEFAULT_TARGETS,
        connectTimeoutMs: Int = 5_000,
        readTimeoutMs: Int = 15_000,
        isCancelled: () -> Boolean = { false },
    ): Result {
        val failures = mutableListOf<String>()
        for (target in targets) {
            if (isCancelled()) return Result(false, "cancelled")
            val r = probeOne(socksPort, user, pass, target, connectTimeoutMs, readTimeoutMs)
            if (r.success) return r
            failures += "${target.host}: ${r.detail}"
        }
        return Result(false, failures.joinToString("; "))
    }

    /** A SOCKS handshake step failed; [message] is a short human-readable detail. */
    class TunnelException(message: String) : java.io.IOException(message)

    /**
     * Opens a TCP stream to [target] through the local SOCKS5 listener on [socksPort].
     * The returned socket is past CONNECT and ready for application data; the caller closes it.
     */
    fun openTunnel(
        socksPort: Int,
        user: String?,
        pass: String?,
        target: Target,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Socket {
        val sock = Socket()
        try {
            sock.connect(InetSocketAddress("127.0.0.1", socksPort), connectTimeoutMs)
            sock.soTimeout = readTimeoutMs
            handshake(sock, user, pass, target)
            return sock
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
    }

    private fun handshake(sock: Socket, user: String?, pass: String?, target: Target) {
        val out = sock.getOutputStream()
        val inp = sock.getInputStream()

        // ── Greeting ──
        val withAuth = !user.isNullOrEmpty()
        if (withAuth) out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02)) else out.write(byteArrayOf(0x05, 0x01, 0x00))
        out.flush()
        val greet = readExactly(inp, 2) ?: throw TunnelException("EOF in greeting")
        if (greet[0] != 0x05.toByte()) throw TunnelException("bad SOCKS version ${greet[0].toInt() and 0xFF}")
        when (greet[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> {
                if (!withAuth) throw TunnelException("server requires username/password")
                val u = user!!.toByteArray()
                val p = (pass ?: "").toByteArray()
                if (u.size > 255 || p.size > 255) throw TunnelException("credentials too long")
                out.write(byteArrayOf(0x01, u.size.toByte()) + u + byteArrayOf(p.size.toByte()) + p)
                out.flush()
                val authResp = readExactly(inp, 2) ?: throw TunnelException("EOF in auth")
                if (authResp[1] != 0x00.toByte()) throw TunnelException("SOCKS auth rejected")
            }
            else -> throw TunnelException("no acceptable auth method")
        }

        // ── CONNECT ──
        out.write(buildConnectRequest(target))
        out.flush()
        val hdr = readExactly(inp, 4) ?: throw TunnelException("EOF in CONNECT reply")
        val rep = hdr[1].toInt() and 0xFF
        if (rep != 0x00) throw TunnelException("REP=$rep (${REP_CODES[rep] ?: "unknown"})")
        val addrLen = when (hdr[3].toInt() and 0xFF) {
            0x01 -> 4
            0x04 -> 16
            0x03 -> (inp.read().takeIf { it >= 0 } ?: throw TunnelException("EOF in BND.ADDR"))
            else -> throw TunnelException("bad ATYP in reply")
        }
        readExactly(inp, addrLen + 2) ?: throw TunnelException("EOF in BND.ADDR")
    }

    fun probeOne(
        socksPort: Int,
        user: String?,
        pass: String?,
        target: Target,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): Result {
        return try {
            openTunnel(socksPort, user, pass, target, connectTimeoutMs, readTimeoutMs).use { sock ->
                val out = sock.getOutputStream()
                val inp = sock.getInputStream()
                // ── HTTP over the tunnelled stream ──
                out.write("GET / HTTP/1.0\r\nHost: ${target.host}\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush()
                val buf = ByteArray(64)
                val n = inp.read(buf)
                if (n > 0 && String(buf, 0, n).startsWith("HTTP/")) {
                    Result(true, "HTTP reply from ${target.host}")
                } else {
                    Result(false, "no HTTP reply after CONNECT")
                }
            }
        } catch (e: TunnelException) {
            Result(false, e.message ?: "SOCKS error")
        } catch (e: java.net.SocketTimeoutException) {
            Result(false, "timeout")
        } catch (e: Exception) {
            Result(false, e.javaClass.simpleName + (e.message?.let { ": $it" } ?: ""))
        }
    }

    internal fun buildConnectRequest(target: Target): ByteArray {
        val portHi = ((target.port shr 8) and 0xFF).toByte()
        val portLo = (target.port and 0xFF).toByte()
        return if (target.useIpv4Literal) {
            val parts = target.host.split(".").map { it.toInt().toByte() }
            require(parts.size == 4) { "not an IPv4 literal: ${target.host}" }
            byteArrayOf(0x05, 0x01, 0x00, 0x01) + parts.toByteArray() + byteArrayOf(portHi, portLo)
        } else {
            val host = target.host.toByteArray()
            require(host.size <= 255) { "host too long" }
            byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()) + host + byteArrayOf(portHi, portLo)
        }
    }

    private fun readExactly(inp: InputStream, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = inp.read(buf, off, len - off)
            if (n < 0) return null
            off += n
        }
        return buf
    }
}
