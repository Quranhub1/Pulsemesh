# Pulsemesh platform roadmap

This roadmap describes the intended evolution from the current Android prototype into a secure, local-first communications platform. It is deliberately staged: each milestone must pass automated tests and real-device validation before the next is treated as production-ready.

## Existing foundations (do not duplicate)

- BLE discovery and advertisements.
- Android Wi-Fi Direct discovery/association and LAN/TCP transport primitives.
- Signed relay envelopes, hop limits, duplicate suppression, TTL, encrypted persistent relay cache and relay metrics.
- Device signing identity, fingerprint pinning, signed ephemeral ECDH handshake and AES-GCM secure sessions.
- Authenticated chunked file transfer, encrypted-at-rest shared files and a tokenized local browser portal.
- Voice signaling, encrypted UDP frames and a jitter buffer.
- Foreground services for calls, transfers and relay operation.

These foundations are prototypes until tested across real devices and Android vendors.

## Milestone 1 — Resilient network core

- [x] Deterministic transport-selection policy with traffic-class constraints, link scoring and route hysteresis (core policy added in this milestone).
- [ ] Wire Android BLE, Wi-Fi Direct, Nearby and LAN observations into the policy and coordinator.
- [ ] Add bounded health probes, link failure detection and automatic reconnection.
- [x] Add a stateful route coordinator with per-intent route state, challenger hysteresis and immediate recommendation when the active route disappears (decision layer only; adapters still need wiring).
- [ ] Add relay route discovery and multi-hop route integration; never forward private payloads without end-to-end authentication.
- [ ] Add topology diagnostics and distinguish measured signal data from estimates.

Acceptance: deterministic unit tests, no BLE bulk transfer/voice routing, no unauthenticated application payloads, and Android device tests for transport loss/recovery.

## Milestone 2 — Identity and secure sessions

- [ ] QR-based exchange of identity fingerprints/public identity material.
- [ ] Explicit peer-consent flow and per-peer revocation.
- [ ] Authenticated session establishment for messaging, voice, browser access and file transfer.
- [ ] Session expiry, key rotation and secure handling of process death.
- [ ] Encrypted backup/export with recovery semantics.

Acceptance: negative tests for unknown, revoked, expired, replayed and mismatched identities; no plaintext fallback for sensitive operations.

## Milestone 3 — Reliable communication

- [ ] Persistent outbox/inbox and delivery receipts for direct and relayed messages.
- [ ] Store-and-forward delivery with TTL, deduplication, bounded quotas and retry backoff.
- [ ] Voice notes and push-to-talk.
- [ ] Group membership, group-key lifecycle and encrypted group messaging.
- [ ] Production Opus codec, congestion control and adaptive jitter management.

Acceptance: process-restart recovery, duplicate suppression, offline-to-online delivery tests, battery and network profiling.

## Milestone 4 — Local digital ecosystem

- [ ] Permission-scoped shared spaces and local service discovery.
- [ ] Offline content bundles with integrity manifests and resumable distribution.
- [ ] Safer browser portal: short-lived scoped grants, revocation and verified TLS trust.
- [ ] Community announcements and local noticeboards with abuse controls.
- [ ] Optional network gateway between isolated mesh clusters.

Acceptance: explicit user consent, least-privilege access, quotas, content integrity and clear trust boundaries.

## Milestone 5 — Platform and developer ecosystem

- [ ] Stable, versioned protocol and capability negotiation.
- [ ] Desktop companion for Windows and Linux.
- [ ] Public SDK and sample applications.
- [ ] Sandboxed extension/plugin model with permission declarations.
- [ ] Observability, diagnostics export and compatibility testing.

Acceptance: protocol compatibility tests, signed extension packages, permission isolation and documented API stability.

## Cross-cutting release gates

- Automated unit, integration, lint and dependency checks.
- Android instrumentation tests on multiple vendors and API levels.
- Threat modelling and security review before exposing new network services.
- Battery, latency, throughput and thermal measurements.
- Accessibility, localization, privacy disclosures and clear permission prompts.
- Signed release builds, reproducible versioning and rollback-ready releases.

A feature is not complete merely because a UI control exists. It must be connected to its real transport/service, handle failure, have tests, and document its operational limits.


## Transport coordinator implementation note

`AdaptiveTransportCoordinator` is the stateful decision layer above
`AdaptiveTransportPolicy`. It accepts measured `TransportHealth` observations per
traffic intent, maintains an independent active route for each intent, requires a
configurable number of consecutive challenger wins before migrating away from a
healthy route, and recommends immediate failover when the active route is no longer
viable. It does not open sockets, move bytes, probe radios, or preserve transfer
checkpoints by itself. Those responsibilities remain in the platform adapters and
transfer service and must be integrated and tested before automatic failover is
considered complete.

New discovery methods remain capability-gated: NFC and QR are pairing triggers,
not bulk transports; UWB is optional ranging; Wi-Fi Aware and LocalOnlyHotspot
require Android/API/device support; WebRTC requires signaling and ICE/STUN/TURN
policy; USB-C requires a host/accessory implementation. iOS Multipeer Connectivity
belongs in a separate iOS client.
