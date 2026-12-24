package com.wavelink.pulsemesh

import android.content.Context
import android.provider.Settings
import java.util.UUID

/** Stable per-install short ID derived from Android ID, shared by the UI and service. */
fun computeLocalPeerShortId(context: Context): Int {
    val androidId = Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        ?: context.packageName
    return UUID.nameUUIDFromBytes(androidId.toByteArray(Charsets.UTF_8)).mostSignificantBits.toInt()
}