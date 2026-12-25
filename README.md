# Pulsemesh

Pulsemesh is an offline-first Android mesh communication prototype. The repository contains BLE peer discovery and self-advertising, Wi-Fi Direct control primitives, framed TCP transport, resumable file transfer, a local browser download portal, a bounded relay cache, and a low-level UDP voice engine.

## Build

Requirements: JDK 17, Android SDK Platform 35, and Android Build Tools installed.

```bash
./gradlew :android-app:app:assembleDebug
./gradlew :shared-protocol:test
./gradlew :android-app:security-vault:testDebugUnitTest
./gradlew :android-app:media-transfer:testDebugUnitTest
./gradlew :android-app:voice-engine:testDebugUnitTest
./gradlew :android-app:relay-cache:testDebugUnitTest
./gradlew :android-app:app:lintDebug
```

The Gradle wrapper is committed. GitHub Actions runs every module’s tests, Android lint, and debug/release builds.

The installable debug APK is produced at `android-app/app/build/outputs/apk/debug/app-debug.apk`. GitHub Actions runs the Android build and unit tests on pushes and pull requests.

## Current application behavior

The launcher scans and advertises Pulsemesh BLE presence signals. Advertisements include a stable per-installation short identifier, capability flags, and battery percentage. BLE discovery is not authentication.

The app also requests Nearby Wi-Fi permission, discovers Wi-Fi Direct peers, displays group state and the group-owner address, and lets the user initiate a connection. The app displays its local SHA-256 identity fingerprint. Add a peer fingerprint only after comparing it with that peer through a trusted out-of-band channel; saved pins can be selected in the UI.

For secure file transfer, form a Wi-Fi Direct group. On the group-owner device, select the sender's verified fingerprint and start the authenticated file receiver. On the client device, select the group owner's verified fingerprint, choose files to share, and use the Secure-send action. The sender and receiver perform signed ephemeral ECDH on the same TCP connection before transferring. The transfer encrypts metadata, resume offsets, chunks, and completion markers, checks a SHA-256 file digest, and only reports success after the receiver confirms integrity and finalization. Current UI flow supports client-to-group-owner sends; reverse-direction peer addressing is not yet implemented.

For browser-based sharing, choose files through Android's system document picker, start the local portal, and open one of the displayed tokenized URLs from another device on the same trusted Wi-Fi network. The portal supports read-only downloads of selected files.

## What is wired now

- Voice calls over Wi-Fi Direct: an outgoing call to the connected group owner and incoming invite accept/decline use the authenticated signaling channel, the jitter buffer, and an optional interim 8-bit logarithmic codec (PCM by default through the app API). The app prompts for `RECORD_AUDIO` and starts a microphone-typed foreground service (`CallService`) while a call is ringing/connected or an invite is pending, so the process is not backgrounded out from under an active call. Production Opus/congestion control remain future work.
- Secure file transfer: the group owner can start/stop the authenticated receiver, and a client can secure-send the newest file in the local share folder. Receivers discard corrupt partials and ask the sender to restart, aggregate quotas and an overall deadline bound resources, and successful sends retry safely with idempotent completion. Incoming calls and transfers accept any one of the saved peer pins (the handshake tries every pinned fingerprint), while outgoing sends/calls still use the single selected pin. Shared and received files are encrypted at rest with a non-exportable Android Keystore AES-256-GCM key; the portal and sender decrypt those files transparently, and files copied into the share folder are encrypted before they are finalized. A process-wide transfer budget bounds concurrent transfers and aggregate bytes.
- Trust: any trusted peer can be forgotten from the registry/UI; individual pins are removable. The multi-pin incoming authorization is implemented; per-peer consent prompts and a full revocation UX remain production work.
- Browser portal: tokens expire, per-IP rate limits apply, responses include CSP/referrer policy, single byte ranges are supported with `206`/`416`, and the portal can bind to a chosen interface. It decrypts at-rest encrypted files for download and serves them over TLS with a self-signed certificate containing LAN IP/DNS SANs; clients must accept that certificate. The token remains in the URL.
- Relay messaging: signed envelopes, the forwarder/deduplication/TTL/hop logic, a JVM-tested TCP transport/`RelayNode`, a persistent encrypted cache, and an AES-GCM message codec/protector are implemented. The app can persist relay peers, run the relay in a foreground service, broadcast/receive messages with a user-supplied 32-byte key, and shows live forwarding metrics. Relay peers are allowlisted/configured manually; message keys must be shared out of band, are passed to the service at start, and are not persisted, so re-enter them after a process/service restart. Relay peer changes require a service restart. Automatic key exchange is intentionally not implemented: with no initial secret there is no way to derive one confidentially, so the documented replacement is manual out-of-band key distribution followed by the existing AES-GCM protector.
- Release builds: the release signing config reads `PULSEMESH_RELEASE_STORE_FILE`, `..._STORE_PASSWORD`, `..._KEY_ALIAS`, and `..._KEY_PASSWORD` from the environment; without them `assembleRelease` produces an unsigned APK. CI can sign when a base64 keystore secret is configured.
- Foreground services: `CallService` (microphone) and `TransferService` (data-sync) keep calls, transfers, and receivers alive with persistent notifications. The app requests `RECORD_AUDIO` and `POST_NOTIFICATIONS` before starting them; they stop themselves when idle. Both are compile-verified but not instrumented-tested on hardware.
- Relay: the core forwarder/TTL/hop/duplicate logic and TCP transport/node remain available for other transports. The app's relay listener/messaging path is the foreground service described above.

## Security foundations and limitations

The `security-vault` module contains an experimental ephemeral transport session using P-256 ECDH, HKDF-SHA256, and AES-256-GCM. It derives separate directional keys, authenticates packet sequence metadata, enforces in-order delivery for streams, and uses a separate 64-packet replay window for datagrams so limited reordering/loss is tolerated while replays and modified ciphertext are rejected. Unit tests cover bidirectional encryption and tamper/replay rejection.

The module also provides signed ephemeral-key offers, SHA-256 identity fingerprints, and an Android Keystore-backed device signing identity. The app has an explicit fingerprint pin workflow; the user must compare fingerprints out of band before saving a trusted peer. The secure file-transfer API exchanges signed offers on the transfer socket and rejects clients without a matching trusted fingerprint. Do not trust a peer based solely on a BLE advertisement or an identity fingerprint received over the network.

Additional limitations:

- Wi-Fi Direct connection state is lifecycle-aware, but group formation and address discovery vary by Android vendor and require hardware testing.
- The browser portal is read-only and uses a random per-session access token. The token is carried in the shared URL; anyone holding that URL can download the shared files. The portal uses TLS with a self-signed certificate, so the token and file contents are protected in transit only if the client accepts the certificate; bypassing the certificate warning removes that protection. Start it only on a trusted local network.
- The standalone Wi-Fi TCP message primitive still supports a legacy plaintext mode when callers omit secure-session handling; do not use that mode for sensitive data. The secure chunked file-transfer path has no plaintext fallback. The voice engine encrypts the complete UDP mesh header plus encoded frame using separate datagram keys and a 64-packet replay window that tolerates reordering/loss; the app now passes a pinned session to the call UI. The replay window only permits bounded out-of-order decryption, and the jitter buffer handles playback reordering/loss, but this is not a production congestion or adaptive-jitter-management stack.

- The default UI voice path uses uncompressed PCM; `LogarithmicCodec` is available through the engine API as an interim 8-bit option, not Opus. Production still needs a native Opus integration, congestion control, and a full hold/revoke lifecycle. Calls and transfers now run behind their respective foreground services, but those services are not device-verified.
- Incoming calls/transfers accept any saved pin; outgoing operations still use the single selected pin. Per-peer consent prompts and full revocation UX remain production work.
- A production release still needs hardened cross-module quotas, device-to-device integration tests across Android vendors, and a production voice codec/jitter/congestion stack. Release signing is configurable but the checked-in CI/release artifact is unsigned unless signing secrets are provided.

Do not expose the local portal or transport ports to untrusted networks.


## Smart connectivity and route telemetry

Pulsemesh maintains separate measurements for authenticated LAN file transfers and the Wi-Fi Direct
voice media path. The voice path records call setup duration, refreshes route availability while
media metrics are flowing, and penalizes the route after UDP/audio transport failures. The shared
adaptive coordinator ranks only observed routes that satisfy the traffic class; it recommends
failover but does not migrate an active socket or call by itself. See
[docs/connectivity.md](docs/connectivity.md) for the current support matrix, security constraints,
and remaining integration work.
