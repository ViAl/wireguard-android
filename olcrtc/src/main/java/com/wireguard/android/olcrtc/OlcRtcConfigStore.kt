package com.wireguard.android.olcrtc

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile

/**
 * Saved OlcRTC configs (olcrtc_configs.json). Both the UI process and the :olcrtc service process
 * (which saves rotated rooms) write it, so every change is a locked read-modify-write and every
 * write is atomic (temp file + rename).
 */
class OlcRtcConfigStore(private val appContext: Context) {

    private val configFile = File(appContext.filesDir, "olcrtc_configs.json")
    private val lockFile = File(appContext.filesDir, "olcrtc_configs.lock")

    fun loadAll(): List<OlcRtcConfig> {
        if (!configFile.exists()) return emptyList()
        return try {
            parse(configFile.readText())
        } catch (e: Exception) {
            android.util.Log.e("OlcRtcConfigStore", "Failed to load configs", e)
            emptyList()
        }
    }

    /** Saves [config] (new, or replacing the one with the same name) and forgets its old room list. */
    fun save(config: OlcRtcConfig) = update { configs ->
        OlcRtcSubscriptionCache.delete(appContext.filesDir, config.name)
        val idx = configs.indexOfFirst { it.name == config.name }
        configs.toMutableList().also { if (idx >= 0) it[idx] = config else it.add(config) }
    }

    /** Remembers a rotated room for [name]; other fields are left as the user saved them. */
    fun updateRoom(name: String, roomId: String) = update { configs ->
        val idx = configs.indexOfFirst { it.name == name }
        if (idx < 0 || configs[idx].roomId == roomId) null
        else configs.toMutableList().also { it[idx] = it[idx].copy(roomId = roomId) }
    }

    fun delete(name: String) = update { configs ->
        OlcRtcSubscriptionCache.delete(appContext.filesDir, name)
        configs.filter { it.name != name }
    }

    /**
     * Read-modify-write under a lock shared by both processes. [change] returns the new list, or
     * null for no change. A file that cannot be parsed is never overwritten: that would silently
     * drop every saved config.
     */
    private fun update(change: (List<OlcRtcConfig>) -> List<OlcRtcConfig>?) {
        synchronized(PROCESS_LOCK) { // a FileLock is held per process; threads need this as well
            try {
                RandomAccessFile(lockFile, "rw").use { raf ->
                    raf.channel.lock().use {
                        val current = if (configFile.exists()) parse(configFile.readText()) else emptyList()
                        change(current)?.let { writeAll(it) }
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("OlcRtcConfigStore", "Failed to update configs", e)
            }
        }
    }

    private fun parse(text: String): List<OlcRtcConfig> {
        val arr = JSONArray(text)
        val result = mutableListOf<OlcRtcConfig>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            val stored = OlcRtcConfig(
                name = obj.getString("name"),
                carrier = obj.getString("carrier"),
                roomId = obj.getString("roomId"),
                clientId = obj.getString("clientId"),
                keyHex = obj.getString("keyHex"),
                transport = obj.optString("transport", "datachannel"),
                socksPort = obj.optInt("socksPort", 1080),
                vp8Fps = obj.optInt("vp8Fps", 60),
                vp8BatchSize = obj.optInt("vp8BatchSize", 64),
                dnsServer = obj.optString("dnsServer", "1.1.1.1:53"),
                excludedApplications = parseStringSet(obj, "excludedApplications"),
                includedApplications = parseStringSet(obj, "includedApplications"),
                socksUser = optStringOrNull(obj, "socksUser"),
                socksPass = optStringOrNull(obj, "socksPass"),
                appRoutingMode = try {
                    AppRoutingMode.valueOf(obj.optString("appRoutingMode", "ALL_APPS"))
                } catch (_: Exception) { AppRoutingMode.ALL_APPS },
                routeAllIpv4 = obj.optBoolean("routeAllIpv4", true),
                routeAllIpv6 = obj.optBoolean("routeAllIpv6", false),
                subscriptionUrl = optStringOrNull(obj, "subscriptionUrl"),
            )
            val config = OlcRtcConfig.migrate(stored)
            if (config !== stored) {
                android.util.Log.i("OlcRtcConfigStore", "${config.name}: Telemost ${stored.transport} -> ${config.transport}")
            }
            result.add(config)
        }
        return result
    }

    /** Throws on failure so [update] reports it; the old file stays intact. */
    private fun writeAll(configs: List<OlcRtcConfig>) {
        val arr = JSONArray()
        configs.forEach { c ->
            arr.put(JSONObject().apply {
                put("name", c.name)
                put("carrier", c.carrier)
                put("roomId", c.roomId)
                put("clientId", c.clientId)
                put("keyHex", c.keyHex)
                put("transport", c.transport)
                put("socksPort", c.socksPort)
                put("vp8Fps", c.vp8Fps)
                put("vp8BatchSize", c.vp8BatchSize)
                put("dnsServer", c.dnsServer)
                put("excludedApplications", JSONArray(c.excludedApplications.toList()))
                put("includedApplications", JSONArray(c.includedApplications.toList()))
                if (c.socksUser != null) put("socksUser", c.socksUser) else put("socksUser", JSONObject.NULL)
                if (c.socksPass != null) put("socksPass", c.socksPass) else put("socksPass", JSONObject.NULL)
                put("appRoutingMode", c.appRoutingMode.name)
                put("routeAllIpv4", c.routeAllIpv4)
                put("routeAllIpv6", c.routeAllIpv6)
                if (c.subscriptionUrl != null) put("subscriptionUrl", c.subscriptionUrl)
            })
        }
        configFile.parentFile?.mkdirs()
        // A reader in the other process must never see half a file.
        val tmp = File(configFile.path + ".tmp")
        tmp.writeText(arr.toString(2))
        if (!tmp.renameTo(configFile)) throw java.io.IOException("could not replace ${configFile.name}")
    }

    /**
     * Safely parses a JSON string set, handling missing keys and nulls.
     */
    private fun parseStringSet(json: JSONObject, key: String): Set<String> {
        return if (json.has(key) && !json.isNull(key)) {
            val arr = json.getJSONArray(key)
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        } else {
            emptySet()
        }
    }

    /**
     * Returns the string value for [key] or null if the key is missing or explicitly null.
     * Unlike optString(), this never returns an empty string when null was intended.
     */
    private fun optStringOrNull(json: JSONObject, key: String): String? {
        return if (json.has(key) && !json.isNull(key)) json.getString(key) else null
    }

    private companion object {
        val PROCESS_LOCK = Any()
    }
}
