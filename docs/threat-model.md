# Threat model (prototype)

## Assets

- Device signing private key (Android Keystore) and pinned peer fingerprints/labels.
- Files in the local share directory and received file storage.
- Voice media and signaling metadata.
- Relay cache payloads and metadata.
- Portal token and shared files.
- Peer identities/short IDs and network topology.

## Adversaries

- On-path attacker on a local/Wi-Fi network (can read/modify/drop/replay).
- Malicious or compromised peer that completes a connection.
- Malicious relay node or relay participant.
- Observer of a shared URL/portal token.
- Device thief/lost device with app storage access.
- Other apps/processes on the device (sandbox limits, but rooted/compromised devices are out of scope).

## Protections

- Ephemeral P-256 ECDH + HKDF-SHA256 + AES-256-GCM with directional keys, authenticated sequence
  numbers, in-order streams, and a 64-packet datagram replay window.
- Signed ephemeral offers and a user-confirmed SHA-256 pin; the app refuses unauthenticated
  transfers and never trusts a fingerprint received only from the network.
- File transfer: AEAD per frame, SHA-256 finalization, path traversal checks, partial-file
  deletion/restart on digest mismatch, quota/deadline/retry, idempotent completion, and
  at-rest AES-256-GCM encryption with a Keystore non-exportable key (filename as AAD).
- Multi-peer incoming: the handshake tries every pinned fingerprint, and per-peer pins can be
  forgotten; outgoing calls/sends still use the single selected pin.
- Foreground services: calls run under a microphone-typed service, transfers/receivers under a
  data-sync service, both with persistent notifications and idle shutdown.
- Foreground services: calls run under a microphone-typed service, transfers/receivers under a
  data-sync service, both with persistent notifications and idle shutdown. The app requests
  `POST_NOTIFICATIONS` and `RECORD_AUDIO` before starting them. Android 15+ dataSync time limits
  and OEM battery-optimization behavior remain device-dependent.
- Voice: encrypted datagrams with replay protection, jitter buffering, and no plaintext media on
  the wired UI path (the API retains a plaintext transport for diagnostics).
- Relay: sender signature over routing metadata/payload hash, duplicate suppression, TTL/hop
  limits, persistent cache; payload remains end-to-end opaque to relays.
- Portal: 256-bit per-instance token, expiry, per-IP rate limits, CSP/referrer/nosniff headers,
  path traversal checks, optional interface binding, and self-signed TLS for the app portal
  (clients must accept the certificate).

## Residual risks / non-goals

- BLE advertisements and identity fingerprints received over the network are not proof of identity.
- The legacy Wi-Fi TCP plaintext path and the HTTP-style portal token flow are intentionally
  available for trusted-LAN/diagnostics; do not use them for sensitive data. The app portal uses
  self-signed TLS, but a client that accepts the certificate (or bypasses the warning) shares the
  portal's trust decision, and the token is in the URL. The legacy plaintext portal server remains
  available for diagnostics only.
- Shared files and received files are encrypted at rest with a Keystore non-exportable
  AES-256-GCM key; the key is non-exportable and the ciphertext includes a per-file nonce and
  filename-bound AAD. A compromised unlocked app/process can still decrypt files it is authorized
  to access, and relay keys are not persisted. Relay cache payloads and relay message envelopes
  are encrypted when the encrypted relay cache/messenger is used; relay metadata remains readable.
- The relay runs in a foreground data-sync service. Android 15+ limits dataSync foreground service time, and OEM background restrictions vary; a 24/7 relay may need a different FGS type/device policy or an always-on topology.
- The secure receive/call path now accepts any one of several saved pins (multi-peer incoming);
  per-peer consent prompts remain limited. Individual trusted pins can be revoked from the
  registry/UI, but a malicious peer with a pinned identity can still act within that trust.
- Relay forwarding, the TCP transport/node, and multi-hop forwarding are implemented and JVM-tested. The app runs a foreground relay service with persisted peer allowlists and AES-GCM protected messages using a user-supplied key; there is no automatic key exchange, group-key distribution, or peer-configuration UI beyond manual host:port entries. An end-to-end deployed relay mesh with real peers still needs device testing.
- Relay messages are confidential only where a strong shared key is genuinely shared out of band. The app does not implement a premium/security-reviewed key-exchange protocol; manual key distribution and replay/recipient checks are the boundary. Relay metadata and message timing remain visible to relays.
- Voice uses an interim codec and simple jitter handling; calls and transfers now run behind
  foreground services, but those services are not device-verified. There is still no congestion
  control, Opus FEC, or full call lifecycle. Network/radio attacks that exhaust the jitter buffer
  or starve the caller can degrade/block audio.
- Android vendor Wi-Fi Direct/BLE behavior and hardware security (Keystore/StrongBox, user
  authentication) require device testing. The Keystore key does not require user authentication.

## Deployment rules

- Do not expose the portal, relay, or voice/control ports to untrusted networks.
- Verify fingerprints out of band before pinning; revoke stale pins.
- Prefer secure file transfer or the portal's self-signed TLS (accepting the certificate) over
  the legacy plaintext portal for sensitive data.
- Keep the app and dependencies patched; treat the relay/transport/portal as trusted-LAN components.
