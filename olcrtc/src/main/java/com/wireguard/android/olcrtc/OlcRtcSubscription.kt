package com.wireguard.android.olcrtc

/**
 * A parsed OlcRTC subscription in the upstream `docs/sub.md` format:
 *
 * ```
 * #name: My servers
 * #update: 1778011200
 * #refresh: 10m
 *
 * olcrtc://telemost?vp8channel<vp8-fps=60&vp8-batch=64>@<room>#<key>%<client>$<comment>
 * ##name: RU-1
 * ```
 *
 * `#key: value` lines describe the whole subscription; `##key: value` lines belong to the
 * closest `olcrtc://` line above them. Unknown fields are kept but ignored.
 */
data class OlcRtcSubscription(
    val fields: Map<String, String>,
    val entries: List<Entry>,
) {
    data class Entry(val uri: ParsedUri, val fields: Map<String, String>) {
        val name: String? get() = fields["name"]
    }

    val name: String? get() = fields["name"]

    /** `#update:` (unix seconds) — when the publisher last changed the file. */
    val updatedAtEpochSec: Long? get() = fields["update"]?.trim()?.toLongOrNull()

    /** `#refresh:` as milliseconds, or null when absent or malformed. */
    val refreshIntervalMs: Long? get() = fields["refresh"]?.let { parseDuration(it) }

    /**
     * The entry that replaces [config]: same carrier, transport, client ID and key (the room is
     * what rotates). If several match, the one whose `##name` equals the config name wins.
     */
    fun findReplacementFor(config: OlcRtcConfig): Entry? {
        val candidates = entries.filter {
            it.uri.carrier == config.carrier &&
                it.uri.transport == config.transport &&
                it.uri.clientId == config.clientId &&
                it.uri.keyHex.equals(config.keyHex, ignoreCase = true)
        }
        return candidates.firstOrNull { it.name == config.name } ?: candidates.firstOrNull()
    }

    /**
     * Rooms usable with [config]'s carrier, transport, client ID and key, in publisher order
     * (olcrtc-rotate lists the newest room first, then the one being retired).
     */
    fun roomsFor(config: OlcRtcConfig): List<String> = entries
        .filter {
            it.uri.carrier == config.carrier &&
                it.uri.transport == config.transport &&
                it.uri.clientId == config.clientId &&
                it.uri.keyHex.equals(config.keyHex, ignoreCase = true)
        }
        .map { it.uri.roomId }
        .distinct()

    /** The room to try after [current] failed: the next usable one, cycling; null if none. */
    fun nextRoomAfter(config: OlcRtcConfig, current: String): String? {
        val rooms = roomsFor(config)
        if (rooms.isEmpty() || rooms == listOf(current)) return null
        val idx = rooms.indexOf(current)
        return rooms[(idx + 1) % rooms.size]
    }

    companion object {
        /** Clamp for `#refresh:` so a bad publisher cannot make the phone poll constantly. */
        const val MIN_REFRESH_MS = 60_000L
        const val DEFAULT_REFRESH_MS = 30 * 60_000L

        /** Upper bound for a downloaded subscription; real ones are a few hundred bytes. */
        const val MAX_SIZE_BYTES = 64 * 1024

        fun parse(text: String): OlcRtcSubscription {
            val global = LinkedHashMap<String, String>()
            val entries = mutableListOf<Entry>()
            var currentUri: ParsedUri? = null
            var currentFields = LinkedHashMap<String, String>()

            fun flush() {
                currentUri?.let { entries += Entry(it, currentFields) }
                currentUri = null
                currentFields = LinkedHashMap()
            }

            for (raw in text.removePrefix("﻿").lineSequence()) {
                val line = raw.trim()
                when {
                    line.isEmpty() -> Unit
                    line.startsWith("olcrtc://") -> {
                        flush()
                        currentUri = OlcRtcUriParser.parse(line)
                    }
                    line.startsWith("##") -> {
                        if (currentUri != null) parseField(line.substring(2))?.let { (k, v) -> currentFields[k] = v }
                    }
                    line.startsWith("#") -> {
                        // Global fields are only meaningful before the first server line, but
                        // accept them anywhere: the order is a convention, not a requirement.
                        parseField(line.substring(1))?.let { (k, v) -> global[k] = v }
                    }
                }
            }
            flush()
            return OlcRtcSubscription(global, entries)
        }

        private fun parseField(body: String): Pair<String, String>? {
            val colon = body.indexOf(':')
            if (colon <= 0) return null
            val key = body.substring(0, colon).trim().lowercase()
            if (key.isEmpty() || key.any { it.isWhitespace() }) return null
            return key to body.substring(colon + 1).trim()
        }

        /** Parses `5s`, `10m`, `6h`, `1d` (a bare number means seconds). */
        fun parseDuration(value: String): Long? {
            val v = value.trim().lowercase()
            if (v.isEmpty()) return null
            val unit = v.last()
            val (number, multiplier) = when (unit) {
                's' -> v.dropLast(1) to 1_000L
                'm' -> v.dropLast(1) to 60_000L
                'h' -> v.dropLast(1) to 3_600_000L
                'd' -> v.dropLast(1) to 86_400_000L
                else -> v to 1_000L
            }
            val n = number.trim().toLongOrNull() ?: return null
            if (n < 0) return null
            return n * multiplier
        }

        /** Effective poll interval for a subscription, clamped to sane bounds. */
        fun effectiveRefreshMs(sub: OlcRtcSubscription?): Long =
            (sub?.refreshIntervalMs ?: DEFAULT_REFRESH_MS).coerceIn(MIN_REFRESH_MS, 24 * 3_600_000L)
    }
}
