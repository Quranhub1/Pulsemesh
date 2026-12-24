# Testing

## Unit/integration tests (JVM)

```bash
./gradlew :shared-protocol:test
./gradlew :android-app:security-vault:testDebugUnitTest
./gradlew :android-app:media-transfer:testDebugUnitTest
./gradlew :android-app:voice-engine:testDebugUnitTest
./gradlew :android-app:relay-cache:testDebugUnitTest
./gradlew :android-app:app:testDebugUnitTest
./gradlew :android-app:app:lintDebug
./gradlew :android-app:app:assembleDebug
./gradlew :android-app:app:assembleRelease
```

CI runs all of the above on pushes/pull requests. The wrapper is committed; Gradle 8.9,
JDK 17, Android SDK platform 35, and build-tools 35/34 are required.

## What is covered

- Secure session: directional keys, stream replay/tamper rejection, datagram reordering, replay
  window, and key separation.
- Authenticated handshake: pinned fingerprint, role, signed ephemeral key, modified-key rejection.
- Secure transfer: end-to-end encrypted/resumed transfer, authenticated sender/receiver, rejection
  without a session, corrupt partial discard + sender restart, idempotent retry, aggregate quota.
- Relay: envelope roundtrip/signature/tamper rejection, forwarder storage/dedup/expiry/hop limit,
  the persistent cache adapter, encrypted-at-rest caching (ciphertext on disk, tamper/wrong-key
  rejection, reopen), TCP relay node forwarding through three nodes with hop-count increments,
  duplicate suppression, and expiry rejection, relay message codec roundtrips/rejections,
  encrypted messenger delivery through a relay node (including wrong-key/recipient/tamper
  rejection and duplicate suppression), cached-envelope replay on startup, delivered-message ID
  persistence/reload, and relay forwarder/node metrics.
- Voice: codec roundtrip/sine fidelity, jitter reordering/gap concealment/late/overflow behavior,
  secure signaling channel handshake/rejects, and a two-manager call connect/hangup test with fake
  media handles.
- Portal: token-required serving, download, traversal rejection, expiry, rate limiting, single
  byte ranges (`206`/`Content-Range`), unsatisfiable/malformed ranges (`416`), multi-range
  fallback to a full response, encrypted-at-rest download/range support, plaintext legacy
  files remaining servable when encryption is enabled, and a TLS mode that serves encrypted
  downloads over HTTPS with a generated self-signed certificate.
- Shared files: AES-256-GCM roundtrip, tamper/tag/filename/AAD rejection, truncated header/
  ciphertext rejection, plaintext detection, and streaming decrypt-without-full-buffer behavior.
- Receiver encryption: an authenticated receiver with a cipher encrypts before finalization and
  removes plaintext partials/temp files; an encrypted source is decrypted by the sender and
  re-encrypted by the receiver, with the plaintext digest verified end to end.
- Transfer budget: concurrency/aggregate-byte limits, idempotent release, and reuse after release.

## Manual / hardware tests still needed

- Two Android devices (or emulator + device) on the same Wi-Fi Direct group: file transfer both
  directions where wired, voice call audio, jitter/loss behavior, and reconnect/teardown.
- BLE discovery/advertising across vendors; permissions on Android 12/13/14+.
- Relay foreground-service lifecycle/notification, persisted peers, offline message replay on
  startup, message key distribution, received-message UI, and end-to-end multi-hop
  store-and-forward deployment on real devices, including malicious relay metadata rejection.
  The JVM tests cover transport/forwarder/messenger logic over localhost.
- Call/transfer foreground-service behavior on real devices: microphone/data-sync notification
  visibility, background continuation, Android 15+ dataSync time limits, OEM battery-optimization
  exemptions, and idle shutdown. The services are compile-verified but not instrumented-tested.
- Portal exposure on trusted vs untrusted networks; accepting the generated self-signed
  certificate on client devices, certificate renewal after an IP change, and TLS handshake
  behavior on older Android clients. The legacy plaintext portal remains for diagnostics.
- Release signing with a supplied keystore (CI unsigned-by-default path), including v1/v2 signing
  and APK verification.
- Performance/battery/thermal behavior for voice and transfers; foreground service reliability.
- Fuzz/property tests for additional protocol decoders and adversarial network truncation.

## Testability notes

`UdpVoiceEngine` uses Android audio APIs, so the engine itself is not covered by pure JVM tests;
the jitter buffer, codecs, signaling channel, and call manager are tested with fakes/loopback.
The portal and transfer tests use localhost sockets and temporary directories.
