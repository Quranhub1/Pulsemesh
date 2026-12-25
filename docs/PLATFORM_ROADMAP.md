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


## Extended offline transport families

The app now has a typed capability catalog and intent-aware policy entries for the following
families. Catalog registration is not a claim that an adapter or radio is implemented or
available. The runtime must only select a route after an adapter reports real availability and
measured health.

| Family | Intended role | Integration requirement / limit |
|---|---|---|
| LoRa / Meshtastic | Long-range encrypted text, telemetry and control | External compatible radio over BLE/USB; bytes-per-second class throughput; no voice/video or bulk files. Meshtastic protocol adapter and device pairing still required. |
| Wi-Fi HaLow (802.11ah) | Longer-range IP and moderate-rate file/voice | External compatible radio, driver and Android network binding; not exposed by ordinary phone Wi-Fi APIs. |
| BLE Coded PHY | Better-reliability small control/messages at longer range | Optional PHY negotiated only when both Bluetooth controllers and platform stack support it; not a guaranteed 1 km link and not a bulk transport. |
| APRS / packet radio | Licensed off-grid short messages and telemetry | External TNC/transceiver and jurisdiction-specific amateur-radio compliance; not a private general-purpose data channel. |
| Wi-Fi Aware / NAN | High-bandwidth direct local links | Android API/hardware capability gate and peer service discovery; separate from Wi-Fi 6/6E branding. |
| 60 GHz WiGig | Very high-rate short-range bulk transfer | Specialized compatible radios at both ends; line-of-sight, blockage and thermal constraints. |
| USB4 / Thunderbolt networking | Fast wired bulk transfer | Compatible hosts, cable, driver and IP-over-USB networking on both endpoints; USB-C connector alone does not imply USB4 or Thunderbolt. |
| Animated optical QR / fountain coding | Offline transfer and pairing bootstrap | Camera/display protocol, frame sequencing, fountain-code implementation, integrity/authentication and replay protection; low throughput and line-of-sight. |
| DTN / store-and-forward | Asynchronous message and bundle delivery | Encrypted persistent outbox, signed forwarding envelope, TTL, deduplication, quotas, hop limits and consent-aware forwarding. Existing relay cache is a foundation, not proof of a complete DTN protocol. |
| UWB | Secure proximity/ranging evidence | Optional UWB-capable devices and platform APIs; ranging is not a data transport and does not independently defeat relay attacks. Bind ranging evidence to a fresh authenticated session. |
| Ultrasonic / acoustic chirps | Short pairing bootstrap payload | Speaker/microphone support, acoustic framing and error correction; noisy-room and hardware limits. Never use for bulk data. |

### ShakeToPair integration contract

Shake is an explicit local-intent trigger, not a radio and not an authentication mechanism.
`PairingBootstrapPlanner` + " produces candidate bootstrap channels only after a confirmed shake and only from fresh, available transport observations. It can classify a channel as a normal control link, optical invitation, acoustic invitation or UWB proximity evidence. The subsequent exchange must still use the existing signed identity handshake, nonce/replay protection, verified fingerprint binding and explicit confirmation on the receiving device. UWB proximity evidence may strengthen a session but must never replace cryptographic authentication or user consent.

A robust pairing sequence is therefore: (1) deliberate shake on the initiating device; (2) discover supported nearby/bootstrap channels; (3) exchange a short-lived signed invitation containing peer identity, ephemeral key, nonce and expiry; (4) verify the signature and display the requesting device name on the receiving device; (5) require explicit acceptance; (6) complete the authenticated ephemeral key exchange and derive the session key; (7) upgrade to the best measured bulk transport without changing the authenticated peer/session identity. LoRa/APRS may carry only compact invitations and messages; bulk data must move to an actually available high-bandwidth route.

### Delivery stages

- [x] Add a transport capability catalog with explicit traffic-class constraints and integration maturity.
- [x] Add intent-aware routing filters so low-bandwidth radios and pairing-only channels cannot be selected for voice or bulk files.
- [x] Add a ShakeToPair bootstrap planner that refuses to act without explicit gesture intent and fresh available observations.
- [ ] Implement and test the Meshtastic BLE/USB adapter against supported radio firmware; add regulatory and payload-size policy.
- [ ] Implement Wi-Fi Aware/NAN with API/device checks and Android 8.1 fallback to existing Wi-Fi Direct/LAN.
- [ ] Implement BLE Coded PHY negotiation with a conventional BLE fallback.
- [ ] Build the DTN bundle protocol and connect it to encrypted relay storage and multi-hop forwarding.
- [ ] Prototype optical QR fountain-code transfer and ultrasonic bootstrap as opt-in methods.
- [ ] Add UWB ranging as authenticated proximity evidence only.
- [ ] Investigate HaLow, 60 GHz and USB4 adapters with concrete supported hardware before enabling their catalog entries for route selection.
- [ ] Add APRS only as an optional region-compliant integration with explicit licensing guidance.


The Android app also includes `AndroidTransportCapabilityProbe`, which checks platform support for BLE Coded PHY, Wi-Fi Aware availability, UWB feature presence, NFC enabled state, USB host, camera and microphone. These are local device capability checks only: they do not establish a peer connection or claim external LoRa, HaLow, APRS, 60 GHz or USB4 networking hardware is attached. External radio adapters must register themselves after a successful protocol-specific handshake.

The catalog and planner are software foundations. The external radio adapters, Android platform APIs, physical hardware and end-to-end transfer flows above are not represented as implemented until separately delivered and validated.
