package com.wavelink.pulsemesh

/**
 * Declared transport families. A catalog entry is an architectural capability description,
 * not proof that a radio, dongle, driver, permission, or regional authorization is available.
 */
enum class TransportIntegration {
    INTEGRATED_BASELINE,
    PLATFORM_ADAPTER_REQUIRED,
    EXTERNAL_HARDWARE_REQUIRED,
    SEPARATE_CLIENT_REQUIRED,
    RESEARCH_ONLY
}

enum class TransportMedium { BLUETOOTH, SUB_GHZ_RF, WIFI, USB, CAMERA_DISPLAY, ACOUSTIC, RANGING, STORE_AND_FORWARD }

data class TransportCapability(
    val transport: MeshTransport,
    val medium: TransportMedium,
    val integration: TransportIntegration,
    val supportsControl: Boolean,
    val supportsMessages: Boolean,
    val supportsVoice: Boolean,
    val supportsFiles: Boolean,
    val requiresExternalHardware: Boolean = false,
    val notes: String
) {
    fun supports(intent: TransferIntent): Boolean = when (intent) {
        TransferIntent.CONTROL -> supportsControl
        TransferIntent.MESSAGE -> supportsMessages
        TransferIntent.VOICE -> supportsVoice
        TransferIntent.FILE -> supportsFiles
    }
}

object TransportCapabilityCatalog {
    private val entries = listOf(
        TransportCapability(MeshTransport.NEARBY, TransportMedium.WIFI, TransportIntegration.INTEGRATED_BASELINE, true, true, true, true, notes = "Google Play services Nearby; availability depends on device and services."),
        TransportCapability(MeshTransport.WIFI_DIRECT, TransportMedium.WIFI, TransportIntegration.INTEGRATED_BASELINE, true, true, true, true, notes = "Android Wi-Fi Direct; vendor behavior and concurrent Wi-Fi support vary."),
        TransportCapability(MeshTransport.LOCAL_WIFI, TransportMedium.WIFI, TransportIntegration.INTEGRATED_BASELINE, true, true, true, true, notes = "Existing authenticated LAN/TCP transport."),
        TransportCapability(MeshTransport.BLE, TransportMedium.BLUETOOTH, TransportIntegration.INTEGRATED_BASELINE, true, true, false, false, notes = "Discovery and small control/message payloads; not a bulk-file or voice route."),
        TransportCapability(MeshTransport.LORA_MESHTASTIC, TransportMedium.SUB_GHZ_RF, TransportIntegration.EXTERNAL_HARDWARE_REQUIRED, true, true, false, false, true, "External Meshtastic-compatible radio over BLE or USB; text/telemetry only, very low throughput."),
        TransportCapability(MeshTransport.WIFI_HALOW, TransportMedium.WIFI, TransportIntegration.EXTERNAL_HARDWARE_REQUIRED, true, true, true, true, true, "Requires a compatible 802.11ah radio, driver and Android integration; not generally exposed by phone Wi-Fi APIs."),
        TransportCapability(MeshTransport.BLE_CODED_PHY, TransportMedium.BLUETOOTH, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, true, false, false, notes = "Optional Bluetooth LE Coded PHY; both controllers and stack must support it. Range is environment-dependent."),
        TransportCapability(MeshTransport.APRS_PACKET_RADIO, TransportMedium.SUB_GHZ_RF, TransportIntegration.EXTERNAL_HARDWARE_REQUIRED, true, true, false, false, true, "External amateur-radio TNC/transceiver; licensing, callsign and band-plan rules apply. Not a general-purpose private data link."),
        TransportCapability(MeshTransport.WIFI_AWARE, TransportMedium.WIFI, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, true, true, true, notes = "Android Wi-Fi Aware/NAN; API and hardware support vary, capability must be checked at runtime."),
        TransportCapability(MeshTransport.WIFI_60_GHZ, TransportMedium.WIFI, TransportIntegration.EXTERNAL_HARDWARE_REQUIRED, true, true, true, true, true, "60 GHz WiGig requires compatible radios on both endpoints; short-range and line-of-sight sensitive."),
        TransportCapability(MeshTransport.USB4_DIRECT, TransportMedium.USB, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, true, true, true, notes = "Requires compatible USB-C/USB4 hosts, cable, networking driver and IP-over-USB implementation; connector shape alone is insufficient."),
        TransportCapability(MeshTransport.OPTICAL_QR, TransportMedium.CAMERA_DISPLAY, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, true, false, true, notes = "Camera/display optical transfer using animated frames and fountain coding; low throughput, line-of-sight and screen/camera constraints."),
        TransportCapability(MeshTransport.DTN_RELAY, TransportMedium.STORE_AND_FORWARD, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, true, false, true, notes = "Encrypted store-and-forward with TTL, quotas, deduplication and explicit forwarding policy; delivery is asynchronous."),
        TransportCapability(MeshTransport.UWB_RANGING, TransportMedium.RANGING, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, false, false, false, notes = "Ranging and proximity evidence only; UWB ranging is not a bulk data transport and does not alone prevent relay attacks."),
        TransportCapability(MeshTransport.ULTRASONIC_PAIRING, TransportMedium.ACOUSTIC, TransportIntegration.PLATFORM_ADAPTER_REQUIRED, true, false, false, false, notes = "Acoustic bootstrap for short pairing data only; noisy environments and device speaker/microphone limits apply.")
    )

    private val byTransport = entries.associateBy { it.transport }

    fun all(): List<TransportCapability> = entries.toList()

    fun get(transport: MeshTransport): TransportCapability =
        requireNotNull(byTransport[transport]) { "No capability descriptor for $transport" }

    fun supports(transport: MeshTransport, intent: TransferIntent): Boolean =
        get(transport).supports(intent)
}
