package com.wireguard.android.olcrtc

import java.io.File

/**
 * Last subscription text seen for a config, kept in the app's files dir so a phone that was
 * offline still knows the server's recent rooms. Keyed by config name: [OlcRtcConfigStore] drops
 * it whenever a config is saved or deleted, so a re-imported link never inherits an old list.
 */
object OlcRtcSubscriptionCache {

    fun file(dir: File, name: String): File {
        val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(64)
        return File(dir, "olcrtc_sub_${safe}_${name.hashCode().toUInt().toString(16)}.txt")
    }

    fun load(dir: File, name: String): OlcRtcSubscription? {
        val f = file(dir, name)
        return if (f.exists()) OlcRtcSubscription.parse(f.readText()) else null
    }

    fun save(dir: File, name: String, text: String) {
        val f = file(dir, name)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    /** Milliseconds since the cache was last written; [Long.MAX_VALUE] if there is none. */
    fun ageMs(dir: File, name: String, now: Long = System.currentTimeMillis()): Long {
        val f = file(dir, name)
        return if (f.exists()) now - f.lastModified() else Long.MAX_VALUE
    }

    fun delete(dir: File, name: String) {
        file(dir, name).delete()
    }
}
