package com.wavelink.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey

/** Device-local signing identity backed by Android Keystore (private key is non-exportable). */
class AndroidPeerIdentityStore(context: Context) {
    private val appContext = context.applicationContext

    fun getOrCreate(alias: String = DEFAULT_ALIAS): KeyPair {
        require(alias.matches(Regex("^[A-Za-z0-9._-]{1,80}$"))) { "Invalid identity alias" }
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = store.getCertificate(alias)
        if (existing != null) {
            val privateKey = store.getKey(alias, null) as? PrivateKey
                ?: error("Android Keystore identity private key is unavailable")
            return KeyPair(existing.publicKey, privateKey)
        }

        val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE)
        generator.initialize(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
            )
                .setAlgorithmParameterSpec(java.security.spec.ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(false)
                .build()
        )
        return generator.generateKeyPair()
    }

    fun fingerprint(alias: String = DEFAULT_ALIAS): String =
        AuthenticatedPeerHandshake.fingerprint(getOrCreate(alias).public)

    companion object {
        const val DEFAULT_ALIAS = "pulsemesh.peer.identity.v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}
