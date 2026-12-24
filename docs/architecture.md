# Pulsemesh architecture

Pulsemesh is an offline-first Android mesh prototype. This document describes the modules, the
wired flows, and the boundaries between production-ready prototypes and remaining work.

## Modules

| Module | Responsibility |
| --- | --- |
| `shared-protocol` | Wire formats: BLE advertisement, 16-byte mesh header, signed relay envelope, relay forwarder/cache interface. Pure Kotlin/JVM. |
| `security-vault` | P-256 ephemeral ECDH, HKDF-SHA256, AES-256-GCM stream/datagram protection, signed offers, Keystore identity, trusted-pin registry. |
| `core-discovery` | BLE scanner/advertiser and battery-derived role advice. Discovery is not authentication. |
| `transport-wifi` | Wi-Fi Direct discovery/connect primitives plus length-prefixed TCP/UDP helpers. The plain TCP payload path is legacy and must not be used for sensitive data. |
| `media-transfer` | Authenticated encrypted chunked file transfer, resumable/retry behavior, read-only token portal, legacy plaintext transfer. |
| `relay-cache` | TTL/LRU disk cache with metadata persistence; implements the relay cache interface and optional at-rest encryption wrappers. |
| `voice-engine` | Audio codecs (PCM/interim logarithmic), jitter buffer, UDP voice engine, call signals, secure signaling channel, call manager. |
| `app-ui` | Shared Compose dashboard primitives. |
| `app` | MainActivity: BLE/Wi-Fi Direct UI, pinned-peer/trust UI, portal, secure receiver/send actions, call manager wiring, relay peer/messaging UI, and foreground relay service. |

## Wired flows

### BLE discovery
The app scans for the Pulsemesh service UUID and advertises a short ID, capability flags, and
battery. Peers are shown in the dashboard. BLE is discoverability only; identity requires the
out-of-band fingerprint pin.

### Wi-Fi Direct and secure file transfer
The app discovers/connects to Wi-Fi Direct peers and tracks the group-owner address. A group
owner can start/stop an authenticated receiver; a client can secure-send the newest file in its
local share directory to the selected pinned peer. The sender and receiver perform signed
ephemeral ECDH on the same TCP connection, then exchange AEAD-protected metadata/resume/chunks
and a SHA-256 finalization. Corrupt partials are deleted and the sender is asked to restart;
transfers have an aggregate quota, an overall deadline, bounded retries, and idempotent completion.

### Voice
The app starts a `CallManager` with the device identity. A client can call the connected group
owner; the group owner can accept/decline an invite. Signaling uses a pinned signed ECDH channel
and length-prefixed encrypted frames. Media uses the UDP voice engine with the same authenticated
session, an interim logarithmic codec (or PCM through the API), and a jitter buffer. The app
requests `RECORD_AUDIO` before starting/accepting. Calls are one-at-a-time and use the selected
trusted fingerprint for the peer; a foreground service, Opus, congestion control, and full
hold/revoke lifecycle remain production work.

### Relay
A `RelayEnvelope` carries routing metadata and an opaque end-to-end ciphertext payload, signed by
the sender. `RelayForwarder` rejects expired/over-hop/forged envelopes, deduplicates by message ID
in a persistent cache, stores the envelope, and forwards copies with an incremented hop count.
`RelayCacheStore` implements the cache interface with TTL/LRU eviction and metadata persistence;
`EncryptedRelayCacheStore` plus an AES-GCM codec (Android Keystore in the app) protects payloads
at rest. `TcpRelayTransport`/`RelayNode` provide a length-prefixed TCP listener/sender and are
covered by JVM tests that forward through three nodes, check hop counts, duplicates, and expiry.
The app runs the relay through the foreground service described below; relay peers are
persisted and a peer change requires a service restart.

### Relay messaging and foreground service
`RelayMessage` is a small typed message carried inside a signed `RelayEnvelope`.
`RelayMessenger` encrypts the encoded message with a `MessageProtector` (app ships
`AesGcmMessageProtector`, a standard AES-256-GCM construction) and binds ciphertext to the
envelope metadata except the mutable hop count. `RelayService` runs a `RelayNode` in a
foreground data-sync service, persists relay peers in `RelayPeerStore`, and exposes state
through `RelayRuntime`. Delivered message IDs are persisted so restarts do not duplicate, and
cached envelopes addressed to the local ID are replayed on start. The UI can add/remove peers,
supply a 32-byte message key, broadcast, and display received messages plus forwarding metrics.
Message keys are user-supplied and must be shared out of band; there is no automatic key exchange
or group-key distribution yet.

### Browser portal
The app can start a read-only HTTP portal on the local share directory and displays tokenized
URLs. The portal now has a 30-minute token expiry (restart to rotate), per-IP rate limiting,
CSP/referrer headers, optional interface binding, and single byte-range requests (`206` with
`Content-Range`, `416` for unsatisfiable ranges; multi-range requests fall back to a full
representation). It is still plain HTTP with the token in the URL; use it only on a trusted LAN
or put it behind TLS.

## Build and test

See the README for the wrapper commands. Core unit tests run on the JVM; instrumented/device
tests for Wi-Fi Direct/BLE/voice hardware are still manual work.

## Security boundaries

- Key material: Android Keystore identity; ephemeral private keys are zeroed after use where
  practical. Pins are stored in SharedPreferences and are public-key fingerprints, not secrets.
- Relay payloads are opaque end-to-end ciphertext; relays see routing metadata. The relay
  signature covers metadata and the payload hash but not the hop count (relays increment it).
  Relay messages add AES-GCM content protection under a caller-supplied key; relays still see
  message timing/routing, and keys are not persisted by the app.
- The portal token authorizes downloads of the shared directory and is not a substitute for TLS.
