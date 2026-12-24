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
  byte ranges (`206`/`Content-Range`), unsatisfiable/malformed ranges (`416`), and multi-range
  fallback to a full response.

## Manual / hardware tests still needed

- Two Android devices (or emulator + device) on the same Wi-Fi Direct group: file transfer both
  directions where wired, voice call audio, jitter/loss behavior, and reconnect/teardown.
- BLE discovery/advertising across vendors; permissions on Android 12/13/14+.
- Relay foreground-service lifecycle/notification, persisted peers, offline message replay on
  startup, message key distribution, received-message UI, and end-to-end multi-hop
  store-and-forward deployment on real devices, including malicious relay metadata rejection.
  The JVM tests cover transport/forwarder/messenger logic over localhost.
- Portal exposure on trusted vs untrusted networks; TLS deployment if required.
- Performance/battery/thermal behavior for voice and transfers; foreground service reliability.
- Fuzz/property tests for additional protocol decoders and adversarial network truncation.

## Testability notes

`UdpVoiceEngine` uses Android audio APIs, so the engine itself is not covered by pure JVM tests;
the jitter buffer, codecs, signaling channel, and call manager are tested with fakes/loopback.
The portal and transfer tests use localhost sockets and temporary directories.
