# Pulsemesh

Pulsemesh is an offline-first Android mesh communication prototype. The repository contains BLE peer discovery and self-advertising, Wi-Fi Direct control primitives, framed TCP transport, resumable file transfer, a local browser download portal, a bounded relay cache, and a low-level UDP voice engine.

## Build

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools installed.

```bash
gradle :android-app:app:assembleDebug
gradle :shared-protocol:test
gradle :android-app:security-vault:testDebugUnitTest
```

The installable debug APK is produced at `android-app/app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the Android build and unit tests on pushes and pull requests.

## Current application behavior

The launcher requests the required Bluetooth permissions and scans for Pulsemesh BLE service advertisements while also advertising its own service-data identity. Advertisements include a stable per-installation short identifier, capability flags, and battery percentage. Discovery and advertising are unauthenticated presence signals only; they do not establish a trusted peer session.

For browser-based sharing, choose files through Android's system document picker, start the local portal, and open one of the displayed tokenized URLs from another device on the same trusted Wi-Fi network. The portal supports read-only downloads of the selected files.

The dashboard's Wi-Fi call and direct peer media actions are intentionally unavailable until a trusted peer session exists. The lower-level Wi-Fi, TCP, resumable transfer, relay, and voice modules remain primitives rather than a complete end-to-end mesh orchestration layer.

## Security foundations and limitations

The `security-vault` module contains an experimental ephemeral transport session using P-256 ECDH, HKDF-SHA256, and AES-256-GCM. It derives separate directional keys, authenticates packet sequence metadata, rejects replayed/out-of-order frames, and rejects modified ciphertext. Unit tests cover bidirectional encryption and tamper/replay rejection.

The module also provides signed ephemeral-key offers, SHA-256 identity fingerprints, and an Android Keystore-backed device signing identity. The app displays its local identity fingerprint for out-of-band comparison. A small trusted-peer registry persists fingerprints only when the caller explicitly invokes its user-confirmation method. Handshake tests cover pinned identity verification, role mismatch, modified keys, and an authenticated ECDH session.

**These are security building blocks, not a finished pairing flow.** The app does not yet exchange signed offers with discovered peers, ask users to compare and approve remote fingerprints, or pass resulting sessions into TCP file transfer and voice. Do not mark a peer trusted based solely on a BLE advertisement or an unverified fingerprint.

Additional limitations:

- Wi-Fi Direct discovery and group-owner negotiation require application lifecycle orchestration.
- The browser portal is read-only and uses a random per-session access token. The token is carried in the shared URL; anyone holding that URL can download the shared files. The portal uses plain HTTP, so the token and file contents are not encrypted in transit. Start it only on a trusted local network.
- The Wi-Fi TCP transport now exposes an encrypted single-frame send path and an optional server-side per-connection session provider. The caller must complete the signed, fingerprint-pinned handshake first and supply a fresh matching session for each TCP connection. The app does not yet orchestrate that handshake over the network or connect the transfer UI to it. The chunked file-transfer module and UDP voice frames are still not protected by the secure-session primitive.
- The voice engine sends raw PCM and does not yet implement a production codec, jitter buffer, congestion control, or encrypted signaling.
- A production release still needs authenticated identity binding, secure handshake confirmation, user consent for incoming files, background-service lifecycle handling, and device-to-device integration tests.

Do not expose the local portal or transport ports to untrusted networks.
