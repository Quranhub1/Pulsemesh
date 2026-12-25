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
| `media-transfer` | Authenticated encrypted chunked file transfer, resumable/retry behavior, read-only token portal with optional self-signed TLS, at-rest file encryption, and legacy plaintext transfer. |
| `relay-cache` | TTL/LRU disk cache with metadata persistence; implements the relay cache interface and optional at-rest encryption wrappers. |
| `voice-engine` | Audio codecs (PCM/interim logarithmic), jitter buffer, UDP voice engine, call signals, secure signaling channel, call manager. |
| `app-ui` | Shared Compose dashboard primitives. |
| `app` | MainActivity: BLE/Wi-Fi Direct UI, pinned-peer/trust UI, portal, secure receiver/send actions, call/transfer UI, relay peer/messaging UI, `CallService`/`TransferService`, and the relay foreground service. |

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
Incoming transfers accept any one of the saved pins, while outgoing sends use the selected pin.
Received and shared files are encrypted at rest with a non-exportable Android Keystore
AES-256-GCM key (`SharedFileCipher`); the sender decrypts at-rest files before sending and the
receiver re-encrypts with the receiving device's key before finalizing. The portal also decrypts
at-rest files on the fly.


### Adaptive transport health telemetry

The app's adaptive transport coordinator now receives measured outcomes from the authenticated
file-transfer path and lifecycle observations from the Nearby Connections, BLE, and Wi-Fi Direct
adapters. `AdaptiveTransportHealthMonitor` stores per-transport observations,
uses an EWMA for measured connection/setup latency and end-to-end goodput, raises a failure
penalty after unsuccessful attempts, and expires stale observations after 30 seconds. Three
consecutive failures mark a route unavailable; a later successful transfer restores availability.
`TransferSession` reports the first-progress delay as a setup-latency proxy, completed
file bytes and elapsed transfer time as goodput, and transfer exceptions as failures for the
`LOCAL_WIFI` route.

This is real telemetry for the currently wired authenticated LAN/TCP file-transfer path, not
proof of multi-radio failover. Nearby Connections, BLE, and Wi-Fi Direct do not yet report
measured health into this monitor, and active file transfers still use their existing TCP path.
The coordinator can recommend routes from observations but does not migrate an open socket or
resume a transfer across transports. Unknown routes are not assumed healthy.

### Voice
The app starts a `CallManager` with the device identity. A client can call the connected group
owner; the group owner can accept/decline an invite. Signaling uses a pinned signed ECDH channel
and length-prefixed encrypted frames. Media uses the UDP voice engine with the same authenticated
session, an interim logarithmic codec (or PCM through the API), and a jitter buffer. The app
requests `RECORD_AUDIO` before starting/accepting. Calls are one-at-a-time and use the selected
trusted fingerprint for the peer. A microphone-typed `CallService` keeps the process in the
foreground while a call is ringing/connected or an invite is pending; `CallSession` owns the
manager and UI state across activity recreation. Opus, congestion control, and full hold/revoke
lifecycle remain production work.

### Foreground services and at-rest files

`CallService` (microphone type) and `TransferService` (data-sync type) are started by
`CallSession`/`TransferSession`, which own process-wide call/transfer state. The services keep
the process alive and show persistent notifications while a call or transfer/receiver is active;
they stop themselves when idle. `SharedFileCipher` defines a self-describing
`PMF1`/AES-256-GCM file format (magic, version, plaintext size, nonce, ciphertext+tag) with the
filename as AEAD associated data. The app supplies a non-exportable Android Keystore AES key; the
pure-JVM implementation uses a raw key for tests. The sender, receiver, portal, and share-folder
copy paths all use this format, so at-rest files are ciphertext while wire files remain protected
by the authenticated transfer session.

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
Message keys are user-supplied and must be shared out of band. There is no automatic key
exchange or group-key distribution: with no initial secret there is no confidential way to derive
one, so the documented replacement is manual out-of-band key distribution plus the existing
AES-GCM protector.

### Browser portal
The app can start a read-only portal on the local share directory and displays tokenized
URLs. The portal now has a 30-minute token expiry (restart to rotate), per-IP rate limiting,
CSP/referrer headers, optional interface binding, and single byte-range requests (`206` with
`Content-Range`, `416` for unsatisfiable ranges; multi-range requests fall back to a full
representation). It decrypts at-rest encrypted files for download. The app runs the portal with
TLS using a self-signed RSA certificate generated on start, with DNS `localhost` and IP SANs for
the local IPv4 addresses and bind address; clients must accept the self-signed certificate. The
certificate is not persisted and is regenerated when the portal starts. The token is still in
the URL; use the portal only on a trusted LAN and do not bypass the certificate warning.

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
- The portal token authorizes downloads of the shared directory and is not a substitute for
  certificate validation. Shared/received files are encrypted at rest with the Keystore-backed
  AES-GCM key, and the app portal serves them over TLS with a self-signed certificate, but a
  client that accepts the certificate (or bypasses the warning) shares the portal's trust
  decision; the token remains in the URL.


### Voice transport health telemetry

Outgoing call setup duration is measured around the authenticated call-signaling operation and
recorded as a setup-latency observation for `WIFI_DIRECT`. While the UDP voice engine emits its
periodic jitter-buffer metrics, the app refreshes that route's availability timestamp. Media
engine failures increment the route failure penalty. This is not an RTT measurement: jitter and
packet concealment remain call-quality metrics shown separately in the call UI. A fresh voice
route can be recommended by `AdaptiveTransportCoordinator`, but the current call socket is not
automatically migrated. Reconnection still requires a new authenticated signaling/media session.


### Adapter availability semantics

Nearby Connections discovery/advertising is not reported as a usable route. The health monitor is
updated only after a successful endpoint connection result; multiple connected endpoints are
tracked so one disconnect does not incorrectly mark the entire Nearby transport unavailable.
Wi-Fi Direct availability follows Android's formed-group state, with connection setup duration
recorded on a successful group formation. Closing the lifecycle-bound UI controller does not by
itself mean the underlying P2P group has disconnected.
