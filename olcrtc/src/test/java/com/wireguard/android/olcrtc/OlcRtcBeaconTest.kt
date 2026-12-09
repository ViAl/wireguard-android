package com.wireguard.android.olcrtc

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

class OlcRtcBeaconTest {

    private val key = (0 until 32).joinToString("") { "%02x".format(it) }
    private val plain = "#name: vec\n#update: 1800000123\n\nolcrtc://jazz?datachannel@room1:pw#$key%phone\n"

    /** Produced by the `beacon` function of olcrtc/server/olcrtc-rotate (openssl) for [plain]. */
    private val serverVector = "olcb1:P5FgCK7ZWHQfeFITz1vcM+CM+VYESgkOx6q0MVC340WiizIiiBl2L7vXQitIkYGcAXehajAc3ElT2CbwdEtc" +
        "HqhBKITeLF4UbCnMXxhdnQJIZush+W5/1s3tOdmJB4InO+5JD4rOyWaN3QLAjyxhoFWTwraWWoYjKQutXZ4LDVLacchjBikiOawE" +
        "J8IjG5adtDM6ya3M58V+4vs1Cy5XMqqaQSq4IETy2ha9rlMgVbIztAwLgyrxjyfS"

    @Test
    fun `decrypts what the server script produces`() {
        assertEquals(plain, OlcRtcBeacon.decrypt(serverVector, key))
        val sub = OlcRtcSubscription.parse(OlcRtcBeacon.unwrap(serverVector + "\n", key))
        assertEquals(1800000123L, sub.updatedAtEpochSec)
        assertEquals("room1:pw", sub.entries.single().uri.roomId)
    }

    @Test
    fun `round trip and fresh iv every time`() {
        val a = OlcRtcBeacon.encrypt(plain, key)
        val b = OlcRtcBeacon.encrypt(plain, key)
        assertNotEquals(a, b)
        assertEquals(plain, OlcRtcBeacon.decrypt(a, key))
        assertEquals(plain, OlcRtcBeacon.decrypt(b, key.uppercase()))
    }

    @Test
    fun `wrong key and tampering are rejected`() {
        assertThrows { OlcRtcBeacon.decrypt(serverVector, "ff".repeat(32)) }
        val body = serverVector.removePrefix(OlcRtcBeacon.PREFIX).toCharArray()
        body[40] = if (body[40] == 'A') 'B' else 'A'
        assertThrows { OlcRtcBeacon.decrypt(OlcRtcBeacon.PREFIX + String(body), key) }
        assertThrows { OlcRtcBeacon.decrypt("olcb1:AAAA", key) }
        assertThrows { OlcRtcBeacon.decrypt("olcb1:not*base64", key) }
    }

    @Test
    fun `plain subscriptions pass through unwrap`() {
        assertEquals(plain, OlcRtcBeacon.unwrap(plain, key))
        assertFalse(OlcRtcBeacon.isBeacon(plain))
        assertTrue(OlcRtcBeacon.isBeacon("  olcb1:xyz"))
    }

    @Test
    fun `base64 codec matches the JDK`() {
        val rnd = Random(7)
        for (len in 0..70) {
            val data = rnd.nextBytes(len)
            val jdk = java.util.Base64.getEncoder().encodeToString(data)
            assertEquals(jdk, OlcRtcBeacon.b64encode(data))
            assertArrayEquals(data, OlcRtcBeacon.b64decode(jdk))
            assertArrayEquals(data, OlcRtcBeacon.b64decode(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(data)))
            assertArrayEquals(data, OlcRtcBeacon.b64decode(java.util.Base64.getMimeEncoder().encodeToString(data)))
        }
    }

    @Test
    fun `in-tunnel sources are the exit node loopback only`() {
        assertTrue(OlcRtcSubscriptionFetcher.isInTunnel("http://127.0.0.1:8899/t.txt"))
        assertTrue(OlcRtcSubscriptionFetcher.isInTunnel("http://localhost/t.txt"))
        assertTrue(OlcRtcSubscriptionFetcher.isInTunnel("http://[::1]:8899/t.txt"))
        assertFalse(OlcRtcSubscriptionFetcher.isInTunnel("https://127.0.0.1/t.txt"))
        assertFalse(OlcRtcSubscriptionFetcher.isInTunnel("http://127.evil.example/t.txt"))
        assertFalse(OlcRtcSubscriptionFetcher.isInTunnel("https://storage.example/b.txt"))
    }

    @Test
    fun `several sources in one config`() {
        val cfg = OlcRtcConfig(
            name = "j", carrier = "jazz", roomId = "r", clientId = "c", keyHex = key, transport = "datachannel",
            subscriptionUrl = "http://127.0.0.1:8899/t.txt| https://a.example/b.txt |",
        )
        assertEquals(listOf("http://127.0.0.1:8899/t.txt", "https://a.example/b.txt"), cfg.subscriptionUrls)
        assertNull(OlcRtcConfig.validate(cfg))
        assertNotNull(OlcRtcConfig.validate(cfg.copy(subscriptionUrl = "http://127.0.0.1/x|ftp://y")))
        assertNull(OlcRtcConfig.validate(cfg.copy(subscriptionUrl = "HTTP://127.0.0.1/x|Https://a.example/b")))
        val parsed = OlcRtcUriParser.parse(
            "olcrtc://jazz?datachannel<sub=http://127.0.0.1:8899/t.txt|https://a.example/b%3Fx%3D1%26y%3D2>@r#$key%c"
        )!!
        assertEquals(
            listOf("http://127.0.0.1:8899/t.txt", "https://a.example/b?x=1&y=2"),
            OlcRtcUriParser.applyPayload(cfg.copy(subscriptionUrl = null), parsed).subscriptionUrls,
        )
    }

    @Test
    fun yandexDiskShareLinkUsesPublicDownloadApi() {
        val api = "https://cloud-api.yandex.net/v1/disk/public/resources/download?public_key="
        assertEquals(api + "https%3A%2F%2Fdisk.yandex.ru%2Fd%2FAbC-12_x", OlcRtcSubscriptionFetcher.yandexDiskApiUrl("https://disk.yandex.ru/d/AbC-12_x"))
        assertEquals(api + "https%3A%2F%2Fyadi.sk%2Fi%2Fq1", OlcRtcSubscriptionFetcher.yandexDiskApiUrl(" https://yadi.sk/i/q1 "))
        assertNull(OlcRtcSubscriptionFetcher.yandexDiskApiUrl("https://disk.yandex.ru.evil.example/d/x"))
        assertNull(OlcRtcSubscriptionFetcher.yandexDiskApiUrl("http://disk.yandex.ru/d/x"))
        assertNull(OlcRtcSubscriptionFetcher.yandexDiskApiUrl("https://storage.example/b.txt"))
    }

    @Test
    fun jsonHrefIsUnescaped() {
        val json = """{"href":"https:\/\/downloader.disk.yandex.ru\/disk\/x?a=1&b=\"2\"","method":"GET","templated":false}"""
        assertEquals("https://downloader.disk.yandex.ru/disk/x?a=1&b=\"2\"", OlcRtcSubscriptionFetcher.jsonHref(json))
        assertNull(OlcRtcSubscriptionFetcher.jsonHref("""{"error":"DiskNotFoundError"}"""))
    }

    private fun assertThrows(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (_: IOException) {
        }
    }
}
