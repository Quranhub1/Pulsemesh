package com.wavelink.app.settings

import android.content.Context
import android.content.SharedPreferences

private const val PREF_FILE_NAME = "pulsemesh_preferences"

object DataStoreKeys {
    const val NODE_NAME = "node_name"
    const val ENCRYPTION_ENABLED = "encryption_enabled"
    const val AUTO_RELAY_ENABLED = "auto_relay_enabled"
    const val BATTERY_ROLE_THRESHOLD = "battery_role_threshold"
}

class DataStoreSettings(private val context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences(
        PREF_FILE_NAME,
        Context.MODE_PRIVATE
    )

    fun setNodeName(value: String) {
        prefs.edit().putString(DataStoreKeys.NODE_NAME, value).apply()
    }

    fun getNodeName(): String {
        return prefs.getString(DataStoreKeys.NODE_NAME, "Pulsemesh Node") ?: "Pulsemesh Node"
    }

    fun setEncryptionEnabled(value: Boolean) {
        prefs.edit().putBoolean(DataStoreKeys.ENCRYPTION_ENABLED, value).apply()
    }

    fun isEncryptionEnabled(): Boolean {
        return prefs.getBoolean(DataStoreKeys.ENCRYPTION_ENABLED, true)
    }

    fun setAutoRelayEnabled(value: Boolean) {
        prefs.edit().putBoolean(DataStoreKeys.AUTO_RELAY_ENABLED, value).apply()
    }

    fun isAutoRelayEnabled(): Boolean {
        return prefs.getBoolean(DataStoreKeys.AUTO_RELAY_ENABLED, true)
    }

    fun setBatteryRoleThreshold(value: Int) {
        prefs.edit().putInt(DataStoreKeys.BATTERY_ROLE_THRESHOLD, value).apply()
    }

    fun getBatteryRoleThreshold(): Int {
        return prefs.getInt(DataStoreKeys.BATTERY_ROLE_THRESHOLD, 25)
    }
}
