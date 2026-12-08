package com.wireguard.android.olcrtc

import org.junit.Assert.*
import org.junit.Test

class OlcRtcSubscriptionTest {

    private val key = "d823fa01cb3e0609b67322f7cf984c4ee2e4ce2e294936fc24ef38c9e59f4799"

    private val sample = """
        #name: Zarazaex Free RU
        #update: 1778011200
        #refresh: 10m
        #color: #4A90E2

        olcrtc://telemost?vp8channel<vp8-fps=60&vp8-batch=64>@11111111111111#$key%phone-01${'$'}RU / main
        ##name: RU-1
        ##comment: basic node

        olcrtc://wbstream?datachannel@abc123xyz#${"a".repeat(64)}%android-01${'$'}DE / backup
        ##name: DE-Backup
    """.trimIndent()

    private fun config(name: String = "ru1", room: String = "old-room", client: String = "phone-01") = OlcRtcConfig(
        name = name, carrier = "telemost", roomId = room, clientId = client, keyHex = key, transport = "vp8channel",
    )

    @Test
    fun `parses global and per-server fields`() {
        val sub = OlcRtcSubscription.parse(sample)
        assertEquals("Zarazaex Free RU", sub.name)
        assertEquals(1778011200L, sub.updatedAtEpochSec)
        assertEquals(600_000L, sub.refreshIntervalMs)
        assertEquals("#4A90E2", sub.fields["color"])
        assertEquals(2, sub.entries.size)
        assertEquals("RU-1", sub.entries[0].name)
        assertEquals("basic node", sub.entries[0].fields["comment"])
        assertEquals("11111111111111", sub.entries[0].uri.roomId)
        assertEquals(60, sub.entries[0].uri.vp8Fps)
        assertEquals("DE-Backup", sub.entries[1].name)
    }

    @Test
    fun `server fields do not leak into globals`() {
        val sub = OlcRtcSubscription.parse(sample)
        assertNull(sub.fields["comment"])
        assertEquals("Zarazaex Free RU", sub.name)
    }

    @Test
    fun `finds the rotated room for a config`() {
        val sub = OlcRtcSubscription.parse(sample)
        val entry = sub.findReplacementFor(config())
        assertNotNull(entry)
        assertEquals("11111111111111", entry!!.uri.roomId)
    }

    @Test
    fun `no replacement when client id or key differ`() {
        val sub = OlcRtcSubscription.parse(sample)
        assertNull(sub.findReplacementFor(config(client = "someone-else")))
        assertNull(sub.findReplacementFor(config().copy(keyHex = "b".repeat(64))))
        assertNull(sub.findReplacementFor(config().copy(transport = "videochannel")))
    }

    @Test
    fun `prefers the entry named like the config`() {
        val text = """
            olcrtc://telemost?vp8channel@room-a#$key%phone-01
            ##name: other
            olcrtc://telemost?vp8channel@room-b#$key%phone-01
            ##name: ru1
        """.trimIndent()
        assertEquals("room-b", OlcRtcSubscription.parse(text).findReplacementFor(config())!!.uri.roomId)
    }

    @Test
    fun `ignores garbage lines and broken uris`() {
        val text = "﻿hello\n#broken\nolcrtc://nonsense\n##name: orphan\nolcrtc://telemost?vp8channel@r#$key%c\n"
        val sub = OlcRtcSubscription.parse(text)
        assertEquals(1, sub.entries.size)
        assertEquals("r", sub.entries[0].uri.roomId)
        assertNull(sub.entries[0].name)
    }

    @Test
    fun `parses durations`() {
        assertEquals(5_000L, OlcRtcSubscription.parseDuration("5s"))
        assertEquals(600_000L, OlcRtcSubscription.parseDuration("10m"))
        assertEquals(21_600_000L, OlcRtcSubscription.parseDuration("6h"))
        assertEquals(86_400_000L, OlcRtcSubscription.parseDuration("1d"))
        assertEquals(30_000L, OlcRtcSubscription.parseDuration("30"))
        assertNull(OlcRtcSubscription.parseDuration("soon"))
        assertNull(OlcRtcSubscription.parseDuration(""))
    }

    @Test
    fun `refresh interval is clamped`() {
        assertEquals(OlcRtcSubscription.MIN_REFRESH_MS, OlcRtcSubscription.effectiveRefreshMs(OlcRtcSubscription.parse("#refresh: 5s")))
        assertEquals(OlcRtcSubscription.DEFAULT_REFRESH_MS, OlcRtcSubscription.effectiveRefreshMs(null))
        assertEquals(24 * 3_600_000L, OlcRtcSubscription.effectiveRefreshMs(OlcRtcSubscription.parse("#refresh: 30d")))
    }
}
