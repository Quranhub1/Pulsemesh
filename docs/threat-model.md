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
  deletion/restart on digest mismatch, quota/deadline/retry, idempotent completion.
- Voice: encrypted datagrams with replay protection, jitter buffering, and no plaintext media on
  the wired UI path (the API retains a plaintext transport for diagnostics).
- Relay: sender signature over routing metadata/payload hash, duplicate suppression, TTL/hop
  limits, persistent cache; payload remains end-to-end opaque to relays.
- Portal: 256-bit per-instance token, expiry, per-IP rate limits, CSP/referrer/nosniff headers,
  path traversal checks, optional interface binding.

## Residual risks / non-goals

- BLE advertisements and identity fingerprints received over the network are not proof of identity.
- The legacy Wi-Fi TCP plaintext path and the HTTP portal are intentionally available for
  trusted-LAN/diagnostics; do not use them for sensitive data. The portal token in the URL and
  plain HTTP mean a URL observer or on-path attacker can access files.
- Shared files are not encrypted at rest in this prototype; a lost/compromised device with storage access may expose them. Relay cache payloads and relay message envelopes are encrypted when the encrypted relay cache/messenger is used (Android Keystore AES-GCM); relay metadata remains readable.
- The relay runs in a foreground data-sync service. Android 15+ limits dataSync foreground service time, and OEM background restrictions vary; a 24/7 relay may need a different FGS type/device policy or an always-on topology.
- The secure receive/call path uses a single selected pinned fingerprint; per-peer consent prompts remain limited. Individual trusted pins can now be revoked from the registry/UI, but a malicious peer with a pinned identity can still act within that trust.
- Relay forwarding, the TCP transport/node, and multi-hop forwarding are implemented and JVM-tested. The app runs a foreground relay service with persisted peer allowlists and AES-GCM protected messages using a user-supplied key; there is no automatic key exchange, group-key distribution, or peer-configuration UI beyond manual host:port entries. An end-to-end deployed relay mesh with real peers still needs device testing.
- Relay messages are confidential only where a strong shared key is genuinely shared out of band. The app does not implement a premium/security-reviewed key-exchange protocol; manual key distribution and replay/recipient checks are the boundary. Relay metadata and message timing remain visible to relays.
- Voice uses an interim codec and simple jitter handling; calls/transfers still run in the activity without a foreground service, and there is no congestion control, Opus FEC, or full call lifecycle. Network/radio attacks that exhaust the jitter buffer or starve the caller can degrade/block audio.
- Android vendor Wi-Fi Direct/BLE behavior and hardware security (Keystore/StrongBox, user
  authentication) require device testing. The Keystore key does not require user authentication.

## Deployment rules

- Do not expose the portal, relay, or voice/control ports to untrusted networks.
- Verify fingerprints out of band before pinning; revoke stale pins.
- Prefer secure file transfer or TLS-fronted portal sharing over the HTTP portal for sensitive data.
- Keep the app and dependencies patched; treat the relay/transport/portal as trusted-LAN components.
