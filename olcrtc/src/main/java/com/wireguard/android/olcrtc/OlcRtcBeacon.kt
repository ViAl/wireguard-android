package com.wireguard.android.olcrtc

import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Encrypted subscription ("beacon") that the exit node uploads to public mirrors after every
 * room rotation, so a phone that was offline can find the current room without the tunnel.
 *
 * Format (one line of text, written by `olcrtc/server/olcrtc-rotate`):
 * ```
 * olcb1:<base64(iv[16] || AES-256-CTR(encKey, iv, subscription) || HMAC-SHA256(macKey, "olcb1" || iv || ct))>
 * encKey = HMAC-SHA256(key, "olcrtc beacon enc v1"), macKey = HMAC-SHA256(key, "olcrtc beacon mac v1")
 * ```
 * `key` is the olcrtc shared key, so only clients of this server can read or forge a beacon.
 */
object OlcRtcBeacon {
    const val PREFIX = "olcb1:"
    private const val IV_LEN = 16
    private const val TAG_LEN = 32

    fun isBeacon(text: String): Boolean = text.trimStart().startsWith(PREFIX)

    /** Returns the subscription text, or throws [IOException] if the beacon is malformed or forged. */
    fun decrypt(text: String, keyHex: String): String {
        val data = b64decode(text.trim().removePrefix(PREFIX))
        if (data.size < IV_LEN + TAG_LEN) throw IOException("beacon too short")
        val iv = data.copyOfRange(0, IV_LEN)
        val ct = data.copyOfRange(IV_LEN, data.size - TAG_LEN)
        val tag = data.copyOfRange(data.size - TAG_LEN, data.size)
        val (enc, mac) = keys(keyHex)
        if (!MessageDigest.isEqual(tag, tag(mac, iv, ct))) throw IOException("beacon signature mismatch (wrong key?)")
        return String(aesCtr(enc, iv, ct), Charsets.UTF_8)
    }

    /** Same as the server side; used by tests. */
    fun encrypt(plain: String, keyHex: String, iv: ByteArray = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }): String {
        val (enc, mac) = keys(keyHex)
        val ct = aesCtr(enc, iv, plain.toByteArray(Charsets.UTF_8))
        return PREFIX + b64encode(iv + ct + tag(mac, iv, ct))
    }

    /** Subscription text from a fetched source: beacons are decrypted, plain text passes through. */
    fun unwrap(text: String, keyHex: String): String = if (isBeacon(text)) decrypt(text, keyHex) else text

    private fun keys(keyHex: String): Pair<ByteArray, ByteArray> {
        val key = hex(keyHex)
        return hmac(key, "olcrtc beacon enc v1".toByteArray()) to hmac(key, "olcrtc beacon mac v1".toByteArray())
    }

    private fun tag(mac: ByteArray, iv: ByteArray, ct: ByteArray) = hmac(mac, PREFIX.dropLast(1).toByteArray() + iv + ct)

    private fun aesCtr(key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray =
        Cipher.getInstance("AES/CTR/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(input)
        }

    private fun hmac(key: ByteArray, msg: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(msg) }

    private fun hex(s: String): ByteArray {
        if (s.length % 2 != 0) throw IOException("bad key")
        return ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    // java.util.Base64 needs API 26 (minSdk is 24) and android.util.Base64 is absent in JVM tests.
    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    internal fun b64encode(data: ByteArray): String = buildString {
        for (i in data.indices step 3) {
            val n = (data[i].toInt() and 0xFF shl 16) or
                ((data.getOrNull(i + 1)?.toInt() ?: 0) and 0xFF shl 8) or
                ((data.getOrNull(i + 2)?.toInt() ?: 0) and 0xFF)
            append(B64[n shr 18 and 63]); append(B64[n shr 12 and 63])
            append(if (i + 1 < data.size) B64[n shr 6 and 63] else '=')
            append(if (i + 2 < data.size) B64[n and 63] else '=')
        }
    }

    /** Standard or URL-safe alphabet; whitespace is skipped, decoding stops at '='. */
    internal fun b64decode(s: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(s.length * 3 / 4)
        var buf = 0
        var bits = 0
        for (c in s) {
            val v = when (c) {
                in 'A'..'Z' -> c - 'A'
                in 'a'..'z' -> c - 'a' + 26
                in '0'..'9' -> c - '0' + 52
                '+', '-' -> 62
                '/', '_' -> 63
                '=' -> break
                ' ', '\n', '\r', '\t' -> continue
                else -> throw IOException("beacon is not valid base64")
            }
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write(buf shr bits and 0xFF)
            }
        }
        return out.toByteArray()
    }
}
