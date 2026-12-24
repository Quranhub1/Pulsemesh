# Wire notes

This is a summary of the on-disk/on-wire formats used by the prototype. Treat the README as the
behavioral specification and these notes as an implementation reference.

## BLE advertisement (7 bytes, service data)

Big-endian: `peerShortId` (4), `capabilities` (2), `batteryPercent` (1). The service UUID is
`0000FE00-0000-1000-8000-00805F9B34FB`. Advertisements are unauthenticated.

## Mesh header (16 bytes)

`type` (1), `hopCount` (1), `maxHops` (1), `flags` (1), `senderShortId` (4),
`targetShortId` (4; 0 = broadcast), `payloadLength` (4), big-endian. The Python hop simulator
must stay byte-compatible. Validators must check that the actual payload length equals
`payloadLength`; the voice engine does so.

## Authenticated chunked file transfer

Transport: TCP. Framing: 4-byte big-endian length + AEAD-protected payload. The session comes
from `AuthenticatedPeerHandshake` (signed P-256 ephemeral offer + pinned identity fingerprint).
Plaintext frames after decryption:

- `1` metadata: name length (u16), UTF-8 name, total length (i64), SHA-256 digest (32)
- `3` resume: offset (i64)
- `2` chunk: length (i32), bytes
- `4` end: empty
- `5` complete: empty (receiver confirms digest/finalization)
- `6` restart: receiver discarded a corrupt partial and asks the sender to retry

The sender retries transient failures; the receiver deletes a partial whose final digest does
not match and requests a restart. An existing final file with the expected digest is treated as
idempotent success. There is no plaintext fallback on this path.

## Call signaling

Encrypted stream frames (4-byte length + AEAD) over the pinned authenticated TCP channel.
`CallSignal` format: magic `'C'`, version, type (1..6), call UUID (16), sender/recipient short IDs
(i32 each), IP length (u16) + UTF-8 IP, UDP port (i32), codec id (i32), sample rate (i32),
created-at (i64). INVITE carries the caller's media endpoint and codec; ACCEPT carries the
callee's UDP port and negotiated codec/rate; DECLINE/BYE/HOLD/UNHOLD carry no media endpoint.
The call manager keeps the channel open for BYE and uses the same session for UDP voice
(datagram keys are separate from stream keys).

## Voice datagrams

UDP: 16-byte mesh header (`TYPE_VOICE_FRAME`) + encoded frame. With a secure session, the whole
header+frame is encrypted with the datagram key; the AEAD sequence is the jitter-buffer order.
Without a session, a receiver-local sequence is used. The current UI uses the interim logarithmic
codec; `PcmCodec` remains available. Jitter concealment repeats the last good frame or emits
silence after the gap timeout.

## Relay envelope

Signed outer envelope: magic/version, message UUID, sender/recipient short IDs, sender identity
public key, creation/expiry, hop count, max hops, payload hash, and an ECDSA signature. The
signature covers everything except the hop count so relays can increment it; relays reject
expired/over-limit/forged envelopes and deduplicate by message ID. The payload is opaque
end-to-end ciphertext. `RelayTransport` is application-defined; `TcpRelayTransport` frames each
envelope as a 4-byte big-endian length followed by the encoded envelope and listens on
`MeshProtocol.DEFAULT_RELAY_TCP_PORT` (48113) by default. `RelayNode` combines that transport
with a `RelayForwarder` and cache; `EncryptedRelayCacheStore` can persist ciphertext instead of
plaintext payloads.

## Relay messages

`RelayMessage` is a framed application payload: magic `PMSG`, version, UUID, sender/recipient
short IDs (0 = broadcast), creation time, UTF-8 text length, and text. `RelayMessenger` encodes
it, encrypts it with a `MessageProtector` (AES-256-GCM in the app), and places the ciphertext in
the envelope. Associated data includes the message UUID, sender/recipient, sender key,
max hops, creation/expiry, and protocol context, but not the mutable hop count or payload. The
recipient verifies the envelope signature, decrypts, re-checks message/envelope metadata, and
delivers only when addressed to it or to broadcast. Keys are caller-supplied; the app uses a
user-provided 32-byte key shared out of band.

## Browser portal

HTTP GET-only read-only server: `/` serves an HTML index, `/download/<name>?token=...` streams a
file. Single byte ranges are supported with `206 Partial Content` and `Content-Range`;
unsatisfiable or malformed ranges return `416` with `Content-Range: bytes */<length>`, and
multi-range requests fall back to a full `200` response. The token is a 256-bit per-instance
value with a 30-minute expiry; requests are rate limited per IP. Responses include CSP, referrer
policy, nosniff, no-store, and `Accept-Ranges: bytes` headers. Path traversal is rejected. The
token is in the URL. The app runs this class with TLS and a self-signed certificate (clients
must accept it); the HTTP mode remains available for local tests and trusted-LAN diagnostics.
