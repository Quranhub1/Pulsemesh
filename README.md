# Pulsemesh

Pulsemesh is an offline-first Android mesh communication prototype. The repository contains BLE peer discovery, Wi-Fi Direct control primitives, framed TCP transport, resumable file transfer, a local browser download portal, a bounded relay cache, and a low-level UDP voice engine.

## Build

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools installed.

```bash
gradle :android-app:app:assembleDebug
gradle :shared-protocol:test
```

The installable debug APK is produced at `android-app/app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the same build and protocol tests on pushes and pull requests.

## Current application behavior

The launcher app requests the required Bluetooth permissions and scans for BLE advertisements using the Pulsemesh service UUID. Discovered peers are shown with their advertised battery level and an advisory node role. The dashboard exposes call and media actions, but those actions currently report that a peer transport/session must be established first.

The lower-level transport, media, relay, and voice modules are library primitives. They are not yet orchestrated into a complete end-to-end calling or file-sharing session by the launcher app.

## Network and security limitations

- BLE discovery is advertisement-only; it does not authenticate a peer or establish a session.
- Wi-Fi Direct discovery and group-owner negotiation require additional lifecycle and connection orchestration.
- The browser portal is read-only and uses a random per-session access token. The token is carried in the shared URL; anyone holding that URL can download the shared files. The portal uses plain HTTP, so the token and file contents are not encrypted in transit. Start it only on a trusted local network.
- The TCP file-transfer protocol and UDP voice frames do not provide peer authentication or end-to-end encryption.
- The voice engine sends raw PCM and does not yet implement a production codec, jitter buffer, congestion control, or encrypted signaling.
- A production release needs authenticated key exchange, encrypted transport, user consent for incoming files, background-service lifecycle handling, and device-to-device integration tests.

Do not expose the local portal or transport ports to untrusted networks.
