# PulseMesh development

## Project layout

- `shared-protocol`: platform-independent packet constants and wire headers.
- `android-app/core-discovery`: BLE advertisement scanning and peer metadata.
- `android-app/transport-wifi`: Wi-Fi Direct control and TCP/UDP primitives.
- `android-app/media-transfer`: resumable chunked transfers and browser portal.
- `android-app/relay-cache`: TTL/LRU disk-backed store-and-forward cache.
- `android-app/security-vault`: Android Keystore encryption and pairing sessions.
- `android-app/voice-engine`: low-level UDP/PCM voice prototype.
- `android-app/app-ui`: Compose dashboard components.

## Toolchain

- JDK 17
- Gradle 8.9
- Android Gradle Plugin 8.7.3
- Kotlin 2.0.21
- Android SDK Platform 35

The repository currently uses Gradle build scripts without a checked-in wrapper. On a machine with Gradle 8.9 installed:

```bash
gradle assembleDebug
gradle test
```

GitHub Actions runs both commands on pushes and pull requests.

## Module boundaries

Keep shared protocol code free of Android dependencies. Android-specific APIs belong in the Android library modules. Avoid coupling transport implementations directly to UI classes; expose state and operations through narrow interfaces.

## Security status

The browser portal now requires a high-entropy bearer token, available from `LocalBrowserPortalServer.accessToken`. Open the portal with `?token=<accessToken>`; generated download links preserve the token. For programmatic clients, use an `Authorization: Bearer <accessToken>` header.

The portal token is generated per server instance. Do not log it or expose it outside the intended pairing flow. PairingSessionManager currently provides an in-memory pairing/session primitive; it is not yet wired into a complete peer identity and authorization lifecycle.

The raw TCP transfer and UDP voice protocols remain prototypes without end-to-end authenticated encryption. Do not use them for sensitive traffic on untrusted networks.
