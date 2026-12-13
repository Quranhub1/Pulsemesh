# PulseMesh

Offline-first Android Wi-Fi mesh platform for nearby device discovery, local media transfer, store-and-forward relay, and experimental low-latency voice communication.

## Modules

See [development documentation](docs/DEVELOPMENT.md) for the module map, build toolchain, and local build commands.

## Current capabilities

- BLE service-data peer discovery, battery-based role recommendations, and a shared StateFlow peer directory.
- Wi-Fi Direct control and TCP/UDP transport primitives.
- Resumable chunked TCP file transfer and streaming SHA-256 verification helpers.
- Token-protected local browser download portal.
- Disk-backed TTL/LRU relay cache.
- Android Keystore AES-GCM envelope encryption and one-time pairing/session primitives.
- Compose dashboard components.
- UDP/PCM voice prototype (not production-secure).

## Build

Requires JDK 17, Gradle 8.9, and Android SDK Platform 35.

```bash
gradle assembleDebug
gradle test
```

## Security notice

The media-transfer and voice wire protocols are still prototypes and do not yet provide end-to-end authenticated encryption. Do not use them for sensitive data on untrusted networks. See [security and pairing notes](docs/SECURITY-AND-PAIRING.md).
