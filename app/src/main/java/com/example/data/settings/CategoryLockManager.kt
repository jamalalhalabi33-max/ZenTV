package com.example.data.settings

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Persists per-favorite-category 4-digit PIN locks as salted SHA-256 digests.
 * Plaintext PINs are never written to disk.
 */
class CategoryLockManager(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val secureRandom = SecureRandom()

    fun isLocked(key: String): Boolean {
        if (key.isBlank()) return false
        return prefs.contains(hashPrefKey(key)) && prefs.contains(saltPrefKey(key))
    }

    fun setPin(key: String, pin: String): Boolean {
        if (key.isBlank() || !isValidPinFormat(pin)) return false
        val salt = ByteArray(SALT_BYTES)
        secureRandom.nextBytes(salt)
        val saltHex = salt.toHex()
        val digestHex = computeDigestHex(salt, pin)
        prefs.edit()
            .putString(saltPrefKey(key), saltHex)
            .putString(hashPrefKey(key), digestHex)
            .apply()
        return true
    }

    fun verifyPin(key: String, pin: String): Boolean {
        if (key.isBlank() || !isValidPinFormat(pin)) return false
        val saltHex = prefs.getString(saltPrefKey(key), null) ?: return false
        val expectedHash = prefs.getString(hashPrefKey(key), null) ?: return false
        val salt = hexToBytes(saltHex) ?: return false
        val candidateHash = computeDigestHex(salt, pin)
        return MessageDigest.isEqual(
            candidateHash.toByteArray(Charsets.UTF_8),
            expectedHash.toByteArray(Charsets.UTF_8)
        )
    }

    fun unlock(key: String, pin: String): Boolean {
        if (!verifyPin(key, pin)) return false
        removeLock(key)
        return true
    }

    fun removeLock(key: String) {
        if (key.isBlank()) return
        prefs.edit()
            .remove(saltPrefKey(key))
            .remove(hashPrefKey(key))
            .apply()
    }

    companion object {
        const val PREFS_NAME = "zentv_category_locks"
        const val PIN_LENGTH = 4
        private const val SALT_BYTES = 16
        private const val KEY_HASH_PREFIX = "hash_"
        private const val KEY_SALT_PREFIX = "salt_"

        fun m3uKey(categoryId: String): String = "m3u:$categoryId"
        fun stalkerKey(favoriteId: String): String = "stalker:$favoriteId"

        fun isValidPinFormat(pin: String): Boolean =
            pin.length == PIN_LENGTH && pin.all { it in '0'..'9' }

        private fun hashPrefKey(key: String): String = "$KEY_HASH_PREFIX$key"
        private fun saltPrefKey(key: String): String = "$KEY_SALT_PREFIX$key"

        private fun computeDigestHex(salt: ByteArray, pin: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            md.update(salt)
            md.update(pin.toByteArray(Charsets.UTF_8))
            return md.digest().toHex()
        }

        private fun ByteArray.toHex(): String {
            val out = CharArray(size * 2)
            val hex = "0123456789abcdef"
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                out[i * 2] = hex[v ushr 4]
                out[i * 2 + 1] = hex[v and 0x0F]
            }
            return String(out)
        }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0 || hex.isEmpty()) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(hex[i * 2], 16)
                val lo = Character.digit(hex[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }
    }
}
