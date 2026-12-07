package com.wireguard.android.olcrtc

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Runs [Socks5Probe] against a tiny fake SOCKS5 server on loopback.
 */
class Socks5ProbeTest {

    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))

    @After
    fun tearDown() {
        server.close()
    }

    private data class Seen(var method: Int = -1, var user: String? = null, var pass: String? = null, var atyp: Int = -1, var host: String? = null)

    /** Serve [connections] clients with the given behaviour. */
    private fun serve(
        connections: Int = 1,
        requireAuth: Boolean = false,
        validUser: String = "u",
        validPass: String = "p",
        rep: Int = 0,
        repsPerConnection: List<Int>? = null,
        httpReply: Boolean = true,
        seen: Seen = Seen(),
    ): Seen {
        thread(isDaemon = true) {
            repeat(repsPerConnection?.size ?: connections) { index ->
                val rep = repsPerConnection?.get(index) ?: rep
                val s = try { server.accept() } catch (_: Exception) { return@thread }
                s.use { sock ->
                    val inp = DataInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    check(inp.readUnsignedByte() == 5)
                    val n = inp.readUnsignedByte()
                    val methods = (0 until n).map { inp.readUnsignedByte() }
                    if (requireAuth) {
                        if (2 !in methods) { out.write(byteArrayOf(5, 0xFF.toByte())); return@use }
                        out.write(byteArrayOf(5, 2))
                        seen.method = 2
                        check(inp.readUnsignedByte() == 1)
                        val u = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
                        val p = ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) }
                        seen.user = String(u); seen.pass = String(p)
                        val ok = seen.user == validUser && seen.pass == validPass
                        out.write(byteArrayOf(1, if (ok) 0 else 1))
                        if (!ok) return@use
                    } else {
                        out.write(byteArrayOf(5, 0))
                        seen.method = 0
                    }
                    check(inp.readUnsignedByte() == 5)
                    check(inp.readUnsignedByte() == 1) // CONNECT only, like olcrtc
                    inp.readUnsignedByte()
                    seen.atyp = inp.readUnsignedByte()
                    seen.host = when (seen.atyp) {
                        1 -> ByteArray(4).also { inp.readFully(it) }.joinToString(".") { (it.toInt() and 0xFF).toString() }
                        3 -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                        else -> null
                    }
                    inp.readUnsignedShort()
                    out.write(byteArrayOf(5, rep.toByte(), 0, 1, 0, 0, 0, 0, 0, 0))
                    if (rep != 0) return@use
                    // Read the HTTP request line, then answer.
                    val req = ByteArray(16).also { inp.readFully(it) }
                    check(String(req).startsWith("GET / HTTP/1.0"))
                    if (httpReply) out.write("HTTP/1.0 204 No Content\r\n\r\n".toByteArray())
                    out.flush()
                }
            }
        }
        return seen
    }

    private val ipTarget = listOf(Socks5Probe.Target("1.1.1.1", 80, useIpv4Literal = true))

    @Test
    fun `succeeds without auth`() {
        val seen = serve()
        val r = Socks5Probe.probe(server.localPort, null, null, ipTarget)
        assertTrue(r.detail, r.success)
        assertEquals(0, seen.method)
        assertEquals(1, seen.atyp)
        assertEquals("1.1.1.1", seen.host)
    }

    @Test
    fun `authenticates with username and password`() {
        val seen = serve(requireAuth = true, validUser = "alice", validPass = "s3cret")
        val r = Socks5Probe.probe(server.localPort, "alice", "s3cret", ipTarget)
        assertTrue(r.detail, r.success)
        assertEquals("alice", seen.user)
        assertEquals("s3cret", seen.pass)
    }

    @Test
    fun `fails cleanly when server needs auth and none is configured`() {
        serve(requireAuth = true)
        val r = Socks5Probe.probe(server.localPort, null, null, ipTarget)
        assertFalse(r.success)
    }

    @Test
    fun `fails on wrong credentials`() {
        serve(requireAuth = true, validUser = "alice", validPass = "right")
        val r = Socks5Probe.probe(server.localPort, "alice", "wrong", ipTarget)
        assertFalse(r.success)
        assertTrue(r.detail, r.detail.contains("auth"))
    }

    @Test
    fun `reports SOCKS reply code`() {
        serve(rep = 4)
        val r = Socks5Probe.probe(server.localPort, null, null, ipTarget)
        assertFalse(r.success)
        assertTrue(r.detail, r.detail.contains("Host unreachable"))
    }

    @Test
    fun `fails when no HTTP data comes back`() {
        serve(httpReply = false)
        val r = Socks5Probe.probe(server.localPort, null, null, ipTarget, readTimeoutMs = 1_000)
        assertFalse(r.success)
    }

    @Test
    fun `falls through to the next target`() {
        // First connection (IPv4 target) is refused, the second (domain) succeeds.
        val seen = serve(repsPerConnection = listOf(5, 0))
        val targets = listOf(
            Socks5Probe.Target("1.1.1.1", 80, useIpv4Literal = true),
            Socks5Probe.Target("example.com", 80),
        )
        val r = Socks5Probe.probe(server.localPort, null, null, targets)
        assertTrue(r.detail, r.success)
        assertEquals(3, seen.atyp)
        assertEquals("example.com", seen.host)
    }

    @Test
    fun `fails when nothing listens`() {
        val port = server.localPort
        server.close()
        val r = Socks5Probe.probe(port, null, null, ipTarget, connectTimeoutMs = 500)
        assertFalse(r.success)
    }

    @Test
    fun `connect request encoding`() {
        val ipv4 = Socks5Probe.buildConnectRequest(Socks5Probe.Target("1.2.3.4", 443, useIpv4Literal = true))
        assertArrayEquals(byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 1, 0xBB.toByte()), ipv4)
        val domain = Socks5Probe.buildConnectRequest(Socks5Probe.Target("ab", 80))
        assertArrayEquals(byteArrayOf(5, 1, 0, 3, 2, 'a'.code.toByte(), 'b'.code.toByte(), 0, 80), domain)
    }
}
