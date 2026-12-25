package com.wavelink.pulsemesh

import android.content.Context
import com.wavelink.security.AndroidPeerIdentityStore
import com.wavelink.security.AuthenticatedPeerHandshake

/**
 * Stable BLE/directory alias derived from the same Keystore public key used by
 * authenticated calls, pairing and file transfers. Android IDs and transport
 * addresses are deliberately not used as device identity.
 *
 * The 32-bit value is only a compact discovery hint; the full SHA-256
 * fingerprint remains the authoritative identity and must be verified by the
 * authenticated handshake before a peer is trusted.
 */
fun computeLocalPeerShortId(context: Context): Int {
    val publicKey = AndroidPeerIdentityStore().getOrCreate().public
    val fingerprint = AuthenticatedPeerHandshake.fingerprint(publicKey)
    return fingerprint.take(8).toLong(16).toInt()
}
