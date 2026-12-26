package com.wavelink.pulsemesh

import android.content.Context
import android.util.Base64
import com.wavelink.security.DeviceKeyVault
import java.security.SecureRandom

/**
 * Creates one 256-bit mesh-message key per installation and protects its stored copy
 * with Android Keystore. The base64 value can be copied to trusted peers so they share
 * the same group key; independently generated keys are intentionally not interoperable.
 */
class MeshMessageKeyStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )
    private val vault = DeviceKeyVault(KEY_ALIAS)

    fun getOrCreateBase64(): String {
        val stored = preferences.getString(KEY_VALUE, null)
        if (!stored.isNullOrBlank()) {
            val recovered = runCatching {
                vault.decrypt(Base64.decode(stored, Base64.NO_WRAP))
            }.getOrNull()
            if (recovered?.size == KEY_BYTES) {
                return Base64.encodeToString(recovered, Base64.NO_WRAP)
            }
        }
        val key = ByteArray(KEY_BYTES).also { SecureRandom().nextBytes(it) }
        save(key)
        return Base64.encodeToString(key, Base64.NO_WRAP)
    }

    fun saveBase64IfValid(encoded: String): Boolean {
        val key = runCatching { Base64.decode(encoded.trim(), Base64.NO_WRAP) }.getOrNull()
            ?: return false
        if (key.size != KEY_BYTES) return false
        save(key)
        return true
    }

    private fun save(key: ByteArray) {
        preferences.edit()
            .putString(KEY_VALUE, Base64.encodeToString(vault.encrypt(key), Base64.NO_WRAP))
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "pulsemesh_mesh_message_key_v1"
        const val KEY_VALUE = "encrypted_key"
        const val KEY_ALIAS = "pulsemesh.mesh.message-key.v1"
        const val KEY_BYTES = 32
    }
}
