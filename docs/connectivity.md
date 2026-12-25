# Connectivity architecture and integration guide

## Design goals

Pulsemesh is offline-first. A local transfer or call must not depend on a validated internet route.
The connectivity layer separates discovery, link establishment, authentication, and traffic routing.
A beacon or discovered endpoint is never treated as proof of identity.

## Transport roles and support

| Transport | Intended role | Availability / constraints |
| --- | --- | --- |
| BLE | Presence, discovery, small control messages | Android BLE hardware and runtime permissions required; not bulk or voice |
| Wi-Fi Direct | High-throughput local peer link | Vendor-dependent Android P2P support; group formation and routing require hardware testing |
| Local Wi-Fi / hotspot | IP transport on the same LAN | Works without internet when devices have reachable local addresses |
| Nearby Connections | Optional discovery/connection abstraction over supported radios | Requires Google Play services; optional, not the only path |
| Internet relay | Remote fallback and store-and-forward | Requires a reachable relay endpoint and deployment/credentials |
| USB networking | Wired fallback | Depends on USB tethering or an exposed network interface; no portable app-only USB network API |
| Wi-Fi Aware (NAN) | Direct discovery/data path on supported hardware | Platform API exists, but chipset/device support and radio concurrency vary |

QUIC, WebRTC, and TURN are extension points, not active transports in the current app. QUIC needs
an IP path and maintained implementation. WebRTC needs signaling and ICE; TURN needs a deployed
server and credentials. Do not advertise these as available until the adapter, authentication
binding, configuration, and device tests are complete.

## Smart transport decision layer

AdaptiveTransportPolicy ranks measured candidates for CONTROL, MESSAGE, FILE, and VOICE traffic.
SmartTransportCoordinator adds ordered fallbacks, sticky healthy-link selection, a configurable
minimum quality advantage before switching, failure quarantine until explicit recovery, and a
generation counter for stale-plan detection.

The coordinator operates on already-established and authenticated links. It does not create Wi-Fi
Direct groups, start BLE scans, or migrate a live socket itself. The session owner must:
1. request a fresh plan;
2. establish the selected link through its adapter;
3. perform the signed identity/fingerprint handshake;
4. resume a file transfer from the receiver's authenticated offset, or renegotiate a call media path;
5. mark the transport active only after the new secure session is ready;
6. mark failed transports unavailable and try the next ordered fallback.

Never copy session keys between transports without a protocol-defined rekey/migration handshake.
Do not silently downgrade authenticated IP traffic to unauthenticated BLE.

## Traffic policy

- CONTROL and small MESSAGE traffic may use authenticated BLE or IP links.
- FILE requires an IP transport with non-zero measured throughput. Existing encrypted chunk transfer,
  digest verification, quota, and resume protocol remain authoritative.
- VOICE requires an IP transport and bounded latency. BLE is excluded.
- Metered-network cost should be considered before internet relay; local links should win whenever
  they meet the traffic requirements.

## Measurements

Adapters should publish timestamped TransportHealth snapshots from real observations: round-trip
latency from bounded probes, throughput from completed transfer windows, rolling failure ratio,
battery-cost estimate, and availability only while the link is connected and usable. Expire stale
measurements. Avoid constant active probing and do not use RSSI alone as a quality score.

## Session continuity and failover

A transport change is not automatically a seamless session migration. For files, reconnect and resume
only from the receiver's authenticated offset and revalidate the final SHA-256 digest. For calls,
renegotiate the media endpoint and codec through authenticated signaling; if that cannot complete
within the recovery window, terminate cleanly rather than sending media to an unverified endpoint.
Messages should retain message IDs and deduplicate after retry.

## Security boundaries

- Pairing approval and pinned identity fingerprints remain the trust root.
- Discovery metadata is attacker-controlled until the signed pairing/session handshake verifies it.
- Every IP transport must use the authenticated handshake and AEAD framing before sensitive data.
- Relay nodes forward signed envelopes and opaque ciphertext; they are not trusted with content.
- Nearby Connections authentication tokens are proximity/connection checks, not a replacement for
  Pulsemesh identity verification.
- Never enable plaintext fallback for calls, files, or trusted-device control.

## Android compatibility

The app targets API 35 with minSdk 26. Optional radios must be capability-checked. Runtime
permissions differ by Android version: Android 12+ uses Nearby Devices permissions; older versions
require applicable Bluetooth/location permissions. Wi-Fi Direct, Wi-Fi Aware, BLE, and Nearby
Connections may have OEM-specific concurrency and background restrictions. Use foreground services
only for user-visible active calls/transfers and observe Android service-type/time limits.

## Verification matrix

### JVM/CI
- Rank candidates by traffic class.
- Reject BLE for FILE and VOICE.
- Keep a healthy active route unless a better route clears the switch threshold.
- Exclude failed links until explicit recovery.
- Test no-link and fallback ordering.

### Physical Android devices
- Two-device Wi-Fi Direct discovery, group formation, secure handshake, bidirectional transfer.
- LAN/hotspot operation with internet disabled.
- BLE discovery while Wi-Fi Direct is active.
- Nearby Connections with and without Google Play services.
- Switch a transfer between links and verify authenticated resume plus final digest.
- Recover a call after link loss and verify re-signaling, audio, and clean teardown.
- Verify permissions and background behavior on API 26, 29, 31, 33, and current Android.
- Test battery/thermal behavior and OEM-specific Wi-Fi/Bluetooth concurrency.

A CI build cannot validate radio interoperability, OEM behavior, or real audio quality. Record device
model, Android version, transport, latency, transfer throughput, battery impact, and logs for each
hardware run.
