package com.wireguard.android.olcrtc

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Room rotation pieces: the `sub=` URI payload, picking rooms from a subscription, and
 * fetching the subscription through the olcrtc SOCKS listener (fake SOCKS/HTTP server here).
 */
class OlcRtcRotationTest {

    private val key = "ab".repeat(32)
    private val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))

    @After
    fun tearDown() {
        server.close()
    }

    private fun config(room: String = "room-a") = OlcRtcConfig(
        name = "jazz", carrier = "jazz", roomId = room, clientId = "phone", keyHex = key, transport = "datachannel",
    )

    private fun sub(vararg rooms: String) = OlcRtcSubscription.parse(
        buildString {
            appendLine("#name: test")
            appendLine("#update: 1800000000")
            rooms.forEach { appendLine("olcrtc://jazz?datachannel@$it#$key%phone") }
        }
    )

    // ── URI payload ──

    @Test
    fun `sub payload sets the subscription URL`() {
        val uri = "olcrtc://jazz?datachannel<sub=http://127.0.0.1:8899/tok-en.txt>@room-a:pw#$key%phone"
        val parsed = OlcRtcUriParser.parse(uri)!!
        assertEquals("room-a:pw", parsed.roomId)
        val cfg = OlcRtcUriParser.applyPayload(config(parsed.roomId), parsed)
        assertEquals("http://127.0.0.1:8899/tok-en.txt", cfg.subscriptionUrl)
        assertNull(OlcRtcConfig.validate(cfg))
    }

    @Test
    fun `no sub payload leaves rotation off`() {
        val parsed = OlcRtcUriParser.parse("olcrtc://jazz?datachannel@room-a#$key%phone")!!
        assertNull(OlcRtcUriParser.applyPayload(config(), parsed).subscriptionUrl)
    }

    @Test
    fun `non-http subscription URL is rejected`() {
        assertNotNull(OlcRtcConfig.validate(config().copy(subscriptionUrl = "ftp://x/y")))
    }

    // ── room selection ──

    @Test
    fun `roomsFor keeps publisher order and skips other clients and keys`() {
        val s = OlcRtcSubscription.parse(
            """
            olcrtc://jazz?datachannel@new#$key%phone
            olcrtc://jazz?datachannel@other-client#$key%tablet
            olcrtc://jazz?datachannel@other-key#${"cd".repeat(32)}%phone
            olcrtc://telemost?datachannel@other-carrier#$key%phone
            olcrtc://jazz?datachannel@old#${key.uppercase()}%phone
            olcrtc://jazz?datachannel@new#$key%phone
            """.trimIndent()
        )
        assertEquals(listOf("new", "old"), s.roomsFor(config()))
    }

    @Test
    fun `nextRoomAfter cycles through the rooms`() {
        val s = sub("new", "old")
        assertEquals("old", s.nextRoomAfter(config(), "new"))
        assertEquals("new", s.nextRoomAfter(config(), "old"))
        // A room the server no longer lists falls back to the newest one.
        assertEquals("new", s.nextRoomAfter(config(), "retired"))
    }

    @Test
    fun `nextRoomAfter has nothing when only the current room is listed`() {
        assertNull(sub("only").nextRoomAfter(config(), "only"))
        assertEquals("only", sub("only").nextRoomAfter(config(), "retired"))
        assertNull(sub().nextRoomAfter(config(), "x"))
    }

    // ── HTTP parsing ──

    @Test
    fun `parseHttpResponse returns the body of a 200`() {
        val raw = "HTTP/1.0 200 OK\r\nContent-Type: text/plain\r\n\r\nhello\nworld".toByteArray()
        assertEquals("hello\nworld", OlcRtcSubscriptionFetcher.parseHttpResponse(raw))
    }

    @Test
    fun `parseHttpResponse rejects errors and garbage`() {
        assertThrowsIo("HTTP 404") { OlcRtcSubscriptionFetcher.parseHttpResponse("HTTP/1.0 404 Not Found\r\n\r\n".toByteArray()) }
        assertThrowsIo(null) { OlcRtcSubscriptionFetcher.parseHttpResponse("no headers here".toByteArray()) }
        assertThrowsIo(null) { OlcRtcSubscriptionFetcher.parseHttpResponse("HTTP/1.0 abc\r\n\r\n".toByteArray()) }
        val big = "HTTP/1.0 200 OK\r\n\r\n" + "x".repeat(OlcRtcSubscription.MAX_SIZE_BYTES + 1)
        assertThrowsIo("subscription too large") { OlcRtcSubscriptionFetcher.parseHttpResponse(big.toByteArray()) }
    }

    // ── fetch through SOCKS ──

    private class Seen(@Volatile var host: String? = null, @Volatile var port: Int = -1, @Volatile var request: String? = null)

    /** One-connection SOCKS5 server (with user/pass auth) that answers the HTTP request with [response]. */
    private fun serveSocksHttp(response: String): Seen {
        val seen = Seen()
        thread(isDaemon = true) {
            val s = try { server.accept() } catch (_: Exception) { return@thread }
            s.use { sock ->
                val inp = DataInputStream(sock.getInputStream())
                val out = sock.getOutputStream()
                check(inp.readUnsignedByte() == 5)
                val methods = (0 until inp.readUnsignedByte()).map { inp.readUnsignedByte() }
                check(2 in methods)
                out.write(byteArrayOf(5, 2))
                check(inp.readUnsignedByte() == 1)
                val u = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                val p = String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                val ok = u == "u" && p == "p"
                out.write(byteArrayOf(1, if (ok) 0 else 1))
                if (!ok) return@use
                check(inp.readUnsignedByte() == 5)
                check(inp.readUnsignedByte() == 1)
                inp.readUnsignedByte()
                seen.host = when (inp.readUnsignedByte()) {
                    1 -> ByteArray(4).also { inp.readFully(it) }.joinToString(".") { (it.toInt() and 0xFF).toString() }
                    3 -> String(ByteArray(inp.readUnsignedByte()).also { inp.readFully(it) })
                    else -> null
                }
                seen.port = inp.readUnsignedShort()
                out.write(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0))
                val req = StringBuilder()
                while (!req.endsWith("\r\n\r\n")) req.append(inp.readUnsignedByte().toChar())
                seen.request = req.toString()
                out.write(response.toByteArray())
                out.flush()
            }
        }
        return seen
    }

    @Test
    fun `fetchViaSocks downloads the subscription through the tunnel`() {
        val body = "#name: test\nolcrtc://jazz?datachannel@new#$key%phone\n"
        val seen = serveSocksHttp("HTTP/1.0 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body")
        val text = OlcRtcSubscriptionFetcher.fetchViaSocks(
            "http://127.0.0.1:8899/secret-token.txt", server.localPort, "u", "p", readTimeoutMs = 5_000,
        )
        assertEquals(body, text)
        assertEquals("127.0.0.1", seen.host)
        assertEquals(8899, seen.port)
        assertTrue(seen.request!!, seen.request!!.startsWith("GET /secret-token.txt HTTP/1.0\r\n"))
        assertTrue(seen.request!!.contains("Host: 127.0.0.1:8899\r\n"))
        assertEquals(listOf("new"), OlcRtcSubscription.parse(text).roomsFor(config()))
    }

    @Test
    fun `fetchViaSocks uses a domain name target for hostnames`() {
        val seen = serveSocksHttp("HTTP/1.0 200 OK\r\n\r\nx")
        OlcRtcSubscriptionFetcher.fetchViaSocks("http://sub.example/a?b=c", server.localPort, "u", "p", readTimeoutMs = 5_000)
        assertEquals("sub.example", seen.host)
        assertEquals(80, seen.port)
        assertTrue(seen.request!!.startsWith("GET /a?b=c HTTP/1.0\r\n"))
        assertTrue(seen.request!!.contains("Host: sub.example\r\n"))
    }

    @Test
    fun `fetchViaSocks surfaces HTTP errors and SOCKS auth failures`() {
        serveSocksHttp("HTTP/1.0 404 File not found\r\n\r\n")
        assertThrowsIo("HTTP 404") {
            OlcRtcSubscriptionFetcher.fetchViaSocks("http://127.0.0.1:8899/x.txt", server.localPort, "u", "p", readTimeoutMs = 5_000)
        }
        serveSocksHttp("unused")
        assertThrowsIo(null) {
            OlcRtcSubscriptionFetcher.fetchViaSocks("http://127.0.0.1:8899/x.txt", server.localPort, "u", "wrong", readTimeoutMs = 5_000)
        }
    }

    @Test
    fun `fetchDirect reads plain http mirrors over a raw socket`() {
        val beacon = OlcRtcBeacon.encrypt("#update: 5\nolcrtc://jazz?datachannel@new#$key%phone\n", key)
        var request = ""
        thread(isDaemon = true) {
            server.accept().use { s ->
                val inp = s.getInputStream()
                val req = StringBuilder()
                while (!req.endsWith("\r\n\r\n")) req.append(inp.read().toChar())
                request = req.toString()
                s.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n\r\n$beacon\n".toByteArray())
            }
        }
        val got = OlcRtcSubscriptionFetcher.fetchDirect("http://127.0.0.1:${server.localPort}/b/x.txt", 5_000)
        assertTrue(request, request.startsWith("GET /b/x.txt HTTP/1.0\r\n"))
        assertFalse(got.viaHttpsOnly)
        assertEquals(listOf("new"), OlcRtcSubscription.parse(OlcRtcBeacon.unwrap(got.body, key)).roomsFor(config()))
    }

    @Test
    fun `fetchDirect follows redirects on plain http`() {
        val paths = mutableListOf<String>()
        thread(isDaemon = true) {
            repeat(2) { i ->
                server.accept().use { s ->
                    val inp = s.getInputStream()
                    val req = StringBuilder()
                    while (!req.endsWith("\r\n\r\n")) req.append(inp.read().toChar())
                    synchronized(paths) { paths += req.lineSequence().first() }
                    val reply = if (i == 0) "HTTP/1.1 302 Found\r\nLocation: /real.txt\r\n\r\n" else "HTTP/1.1 200 OK\r\n\r\nolcb1:xyz"
                    s.getOutputStream().write(reply.toByteArray())
                }
            }
        }
        val got = OlcRtcSubscriptionFetcher.fetchDirect("http://127.0.0.1:${server.localPort}/old.txt", 5_000)
        assertEquals("olcb1:xyz", got.body)
        assertEquals(listOf("GET /old.txt HTTP/1.0", "GET /real.txt HTTP/1.0"), synchronized(paths) { paths.toList() })
    }

    @Test
    fun `parseHttpResponse reports redirects`() {
        try {
            OlcRtcSubscriptionFetcher.parseHttpResponse("HTTP/1.0 301 Moved\r\nX: y\r\nlocation: https://m.example/b\r\n\r\n".toByteArray())
            fail("expected a redirect")
        } catch (r: OlcRtcSubscriptionFetcher.HttpRedirect) {
            assertEquals("https://m.example/b", r.location)
        }
        // A 3xx without Location is just an error.
        assertThrowsIo("HTTP 304") { OlcRtcSubscriptionFetcher.parseHttpResponse("HTTP/1.0 304 Not Modified\r\n\r\n".toByteArray()) }
    }

    @Test
    fun `fetchViaSocks refuses https`() {
        assertThrowsIo(null) { OlcRtcSubscriptionFetcher.fetchViaSocks("https://x/y", server.localPort, null, null) }
    }

    private fun assertThrowsIo(message: String?, block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (e: IOException) {
            if (message != null) assertEquals(message, e.message)
        }
    }
}
