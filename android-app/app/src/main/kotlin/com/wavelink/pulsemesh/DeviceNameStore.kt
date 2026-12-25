package com.wavelink.pulsemesh

import android.content.Context

/** Persistent display name advertised to nearby Pulsemesh devices. */
class DeviceNameStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("pulsemesh_device_profile_v1", Context.MODE_PRIVATE)

    fun get(): String = clean(preferences.getString(KEY_NAME, null) ?: defaultName())

    fun set(value: String): String {
        val normalized = clean(value)
        require(normalized.isNotBlank()) { "Device name cannot be empty" }
        check(preferences.edit().putString(KEY_NAME, normalized).commit()) { "Could not save device name" }
        return normalized
    }

    private fun defaultName(): String = android.os.Build.MANUFACTURER
        .replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() } +
        " " + android.os.Build.MODEL

    private fun clean(value: String): String =
        value.trim().replace(Regex("[\\r\\n\\u0000-\\u001f]"), " ").take(48)

    companion object { private const val KEY_NAME = "device_name" }
}
