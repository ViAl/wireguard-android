package com.wireguard.android.olcrtc

import com.wireguard.android.olcrtc.OlcRtcRoomSelector.Adoption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OlcRtcRoomSelectorTest {

    @get:Rule val tmp = TemporaryFolder()

    private val key = "ab".repeat(32)

    private fun config(room: String) = OlcRtcConfig(
        name = "jazz", carrier = "jazz", roomId = room, clientId = "phone", keyHex = key, transport = "datachannel",
        subscriptionUrl = "http://127.0.0.1:8899/t.txt",
    )

    private fun sub(update: Long?, vararg rooms: String, k: String = key) = OlcRtcSubscription.parse(
        buildString {
            if (update != null) appendLine("#update: $update")
            rooms.forEach { appendLine("olcrtc://jazz?datachannel@$it#$k%phone") }
        }
    )

    // ── start ──

    @Test
    fun `no cache joins the saved room`() {
        assertEquals("a", OlcRtcRoomSelector(config("a"), null).activeRoom)
    }

    @Test
    fun `cache that knows the saved room moves to its newest room`() {
        assertEquals("new", OlcRtcRoomSelector(config("old"), sub(10, "new", "old")).activeRoom)
    }

    @Test
    fun `a freshly imported room wins over an old cache`() {
        val s = OlcRtcRoomSelector(config("fresh"), sub(10, "dead1", "dead2"))
        assertEquals("fresh", s.activeRoom)
        // The cache is still the fallback list for failover.
        assertEquals("dead1", s.failover())
    }

    @Test
    fun `cache of another server is ignored`() {
        val s = OlcRtcRoomSelector(config("a"), sub(99, "x", k = "cd".repeat(32)))
        assertEquals("a", s.activeRoom)
        assertNull(s.subscription)
        // ...and does not block that server's own, older-stamped subscription.
        assertEquals(Adoption.SWITCHED, s.adopt(sub(5, "b", "a")))
        assertEquals("b", s.activeRoom)
    }

    // ── refresh ──

    @Test
    fun `newer subscription switches, older one is ignored`() {
        val s = OlcRtcRoomSelector(config("a"), sub(10, "a"))
        assertEquals(Adoption.SWITCHED, s.adopt(sub(20, "b", "a")))
        assertEquals("b", s.activeRoom)
        assertEquals(Adoption.OLDER, s.adopt(sub(15, "a")))
        assertEquals("b", s.activeRoom)
        assertEquals(Adoption.SAME_ROOM, s.adopt(sub(20, "b", "a")))
        assertEquals(Adoption.NO_ROOMS, s.adopt(sub(30, "z", k = "cd".repeat(32))))
        assertEquals("b", s.activeRoom)
    }

    @Test
    fun `failover does not bounce back until the server republishes`() {
        val s = OlcRtcRoomSelector(config("a"), sub(10, "new", "a"))
        assertEquals("new", s.activeRoom)
        assertEquals("a", s.failover()) // "new" is broken
        assertEquals(Adoption.SAME_ROOM, s.adopt(sub(10, "new", "a")))
        assertEquals("a", s.activeRoom)
        assertEquals(Adoption.SWITCHED, s.adopt(sub(11, "new", "a"))) // republished
        assertEquals("new", s.activeRoom)
    }

    @Test
    fun `failover through the mirrors abandons the current room`() {
        val s = OlcRtcRoomSelector(config("a"), sub(10, "a", "b"))
        assertEquals("a", s.activeRoom)
        // Mirror still says "a" first, but "a" is what is failing.
        assertEquals(Adoption.SWITCHED, s.adopt(sub(10, "a", "b"), abandonCurrent = true))
        assertEquals("b", s.activeRoom)
    }

    @Test
    fun `no subscription updates keep null update stamps comparable`() {
        val s = OlcRtcRoomSelector(config("a"), sub(null, "a", "b"))
        assertEquals("b", s.failover())
        assertEquals(Adoption.SAME_ROOM, s.adopt(sub(null, "a", "b")))
        assertEquals("b", s.activeRoom)
    }

    @Test
    fun `failover needs another room`() {
        assertNull(OlcRtcRoomSelector(config("a"), null).failover())
        assertNull(OlcRtcRoomSelector(config("a"), sub(1, "a")).failover())
        assertEquals(2, OlcRtcRoomSelector(config("a"), sub(1, "a", "b")).roomCount())
    }

    // ── cache file ──

    @Test
    fun `subscription cache round trip, age and delete`() {
        val dir = tmp.root
        assertEquals(Long.MAX_VALUE, OlcRtcSubscriptionCache.ageMs(dir, "jazz"))
        OlcRtcSubscriptionCache.save(dir, "jazz", "#update: 7\nolcrtc://jazz?datachannel@r#$key%phone\n")
        OlcRtcSubscriptionCache.save(dir, "jazz", "#update: 8\nolcrtc://jazz?datachannel@r2#$key%phone\n")
        assertEquals(8L, OlcRtcSubscriptionCache.load(dir, "jazz")!!.updatedAtEpochSec)
        assertTrue(OlcRtcSubscriptionCache.ageMs(dir, "jazz") < 60_000)
        assertNull(OlcRtcSubscriptionCache.load(dir, "other"))
        OlcRtcSubscriptionCache.delete(dir, "jazz")
        assertNull(OlcRtcSubscriptionCache.load(dir, "jazz"))
        assertNotEquals(OlcRtcSubscriptionCache.file(dir, "a/b"), OlcRtcSubscriptionCache.file(dir, "a_b"))
    }
}
