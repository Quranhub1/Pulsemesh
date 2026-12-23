# Pulsemesh

Pulsemesh is an offline-first Android mesh communication prototype. The repository contains BLE peer discovery and self-advertising, Wi-Fi Direct control primitives, framed TCP transport, resumable file transfer, a local browser download portal, a bounded relay cache, and a low-level UDP voice engine.

## Build

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools installed.

```bash
gradle :android-app:app:assembleDebug
gradle :shared-protocol:test
gradle :android-app:security-vault:testDebugUnitTest
gradle :android-app:media-transfer:testDebugUnitTest
```

The installable debug APK is produced at `android-app/app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the Android build and unit tests on pushes and pull requests.

## Current application behavior

The launcher scans and advertises Pulsemesh BLE presence signals. Advertisements include a stable per-installation short identifier, capability flags, and battery percentage. BLE discovery is not authentication.

The app also requests Nearby Wi-Fi permission, discovers Wi-Fi Direct peers, displays group state and the group-owner address, and lets the user initiate a connection. The app displays its local SHA-256 identity fingerprint. Add a peer fingerprint only after comparing it with that peer through a trusted out-of-band channel; saved pins can be selected in the UI.

For secure file transfer, form a Wi-Fi Direct group. On the group-owner device, select the sender's verified fingerprint and start the authenticated file receiver. On the client device, select the group owner's verified fingerprint, choose files to share, and use the Secure-send action. The sender and receiver perform signed ephemeral ECDH on the same TCP connection before transferring. The transfer encrypts metadata, resume offsets, chunks, and completion markers, checks a SHA-256 file digest, and only reports success after the receiver confirms integrity and finalization. Current UI flow supports client-to-group-owner sends; reverse-direction peer addressing is not yet implemented.

For browser-based sharing, choose files through Android's system document picker, start the local portal, and open one of the displayed tokenized URLs from another device on the same trusted Wi-Fi network. The portal supports read-only downloads of selected files.

## Security foundations and limitations

The `security-vault` module contains an experimental ephemeral transport session using P-256 ECDH, HKDF-SHA256, and AES-256-GCM. It derives separate directional keys, authenticates packet sequence metadata, enforces in-order delivery for streams, and uses a separate 64-packet replay window for datagrams so limited reordering/loss is tolerated while replays and modified ciphertext are rejected. Unit tests cover bidirectional encryption and tamper/replay rejection.

The module also provides signed ephemeral-key offers, SHA-256 identity fingerprints, and an Android Keystore-backed device signing identity. The app has an explicit fingerprint pin workflow; the user must compare fingerprints out of band before saving a trusted peer. The secure file-transfer API exchanges signed offers on the transfer socket and rejects clients without a matching trusted fingerprint. Do not trust a peer based solely on a BLE advertisement or an identity fingerprint received over the network.

Additional limitations:

- Wi-Fi Direct connection state is lifecycle-aware, but group formation and address discovery vary by Android vendor and require hardware testing.
- The browser portal is read-only and uses a random per-session access token. The token is carried in the shared URL; anyone holding that URL can download the shared files. The portal uses plain HTTP, so the token and file contents are not encrypted in transit. Start it only on a trusted local network.
- The standalone Wi-Fi TCP message primitive still supports a legacy plaintext mode when callers omit secure-session handling; do not use that mode for sensitive data. The secure chunked file-transfer path has no plaintext fallback. The voice engine now accepts an authenticated session and encrypts the complete UDP mesh header plus PCM frame using separate datagram keys and a 64-packet replay window that tolerates reordering/loss. The app does not yet establish or pass a voice session to the call UI; calls remain unavailable until signaling and session lifecycle are wired. The replay window only permits bounded out-of-order decryption; a playback jitter/reordering buffer is still required for clean audio.

- Voice still sends uncompressed raw PCM and does not yet implement a production codec, jitter buffer, congestion control, or call-signaling protocol.
- The current secure receive UI accepts a single selected peer fingerprint for incoming sessions. Add a per-peer authorization/consent prompt before production use, especially when supporting multiple peers.
- A production release still needs background-service lifecycle handling, hardened transfer quotas, device-to-device integration tests across Android vendors, and a production voice codec/jitter/congestion stack.

Do not expose the local portal or transport ports to untrusted networks.
