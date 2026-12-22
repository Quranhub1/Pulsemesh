package com.wavelink.security

import android.content.Context

/**
 * Small persistent pin registry. Call trustPeerAfterUserConfirmation only after the user
 * has independently compared the displayed fingerprint with the remote peer.
 */
class TrustedPeerRegistry(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    fun isTrusted(fingerprint: String): Boolean {
        val normalized = normalize(fingerprint)
        return preferences.contains(normalized)
    }

    fun trustedLabel(fingerprint: String): String? =
        preferences.getString(normalize(fingerprint), null)

    /** Explicitly trust a peer after user confirmation; this must never be called automatically. */
    fun trustPeerAfterUserConfirmation(fingerprint: String, label: String) {
        val normalized = normalize(fingerprint)
        require(label.isNotBlank() && label.length <= 80) { "Peer label must contain 1..80 characters" }
        check(preferences.edit().putString(normalized, label.trim()).commit()) {
            "Could not persist trusted peer"
        }
    }

    fun forgetPeer(fingerprint: String) {
        check(preferences.edit().remove(normalize(fingerprint)).commit()) {
            "Could not remove trusted peer"
        }
    }

    fun trustedFingerprints(): Set<String> = preferences.all.keys.toSet()

    private fun normalize(fingerprint: String): String {
        require(fingerprint.matches(Regex("(?i)^[0-9a-f]{64}$"))) {
            "A 64-character SHA-256 identity fingerprint is required"
        }
        return fingerprint.lowercase()
    }

    companion object {
        private const val PREFERENCES_NAME = "pulsemesh_trusted_peers_v1"
    }
}
