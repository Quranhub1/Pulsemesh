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

The `security-vault` module now contains an experimental ephemeral transport session using P-256 ECDH, HKDF-SHA256, and AES-256-GCM. It derives separate directional keys, authenticates packet sequence metadata, rejects replayed/out-of-order frames, and rejects modified ciphertext. Unit tests cover bidirectional encryption and tamper/replay rejection.

**This primitive does not authenticate peer identities.** Exchanging its ephemeral public keys over BLE or an unauthenticated socket is vulnerable to a man-in-the-middle attack. Do not treat a session as trusted until the public keys are verified using a signed identity, a trusted key store, or an out-of-band fingerprint comparison. The primitive is not yet integrated into TCP file transfer, voice, or the app's peer UI.

Additional limitations:

- Wi-Fi Direct discovery and group-owner negotiation require application lifecycle orchestration.
- The browser portal is read-only and uses a random per-session access token. The token is carried in the shared URL; anyone holding that URL can download the shared files. The portal uses plain HTTP, so the token and file contents are not encrypted in transit. Start it only on a trusted local network.
- The TCP file-transfer protocol and UDP voice frames are not yet protected by the secure-session primitive.
- The voice engine sends raw PCM and does not yet implement a production codec, jitter buffer, congestion control, or encrypted signaling.
- A production release still needs authenticated identity binding, secure handshake confirmation, user consent for incoming files, background-service lifecycle handling, and device-to-device integration tests.

Do not expose the local portal or transport ports to untrusted networks.
