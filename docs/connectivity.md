# Connectivity architecture and implementation status

## Core model

Pulsemesh separates peer discovery, link establishment, peer authentication, transport health,
route selection, and application sessions. Discovery metadata is untrusted until the signed
identity/fingerprint handshake succeeds. The transport coordinator recommends a route; it does
not create a radio connection or silently move an authenticated socket.

## Current transport matrix

| Transport | Current status | Intended use / limits |
|---|---|---|
| BLE | Integrated baseline | Discovery and small control/message payloads; not bulk file or voice |
| Wi-Fi Direct | Integrated baseline | Local IP path for authenticated calls and supported peer transfers; OEM concurrency varies |
| Local Wi-Fi / hotspot | Integrated baseline | Authenticated LAN/TCP file transfer without internet |
| Google Nearby Connections | Integrated optional adapter | Uses Google Play services; availability depends on device and services |
| LoRa / Meshtastic | External hardware required | Short text/telemetry over compatible radio; not voice or large files |
| Wi-Fi HaLow | External hardware + driver required | Long-range IP networking; not exposed by ordinary phone Wi-Fi APIs |
| BLE Coded PHY | Platform adapter / hardware capability | Optional extended-range BLE, only if both controllers support it |
| APRS packet radio | External amateur-radio hardware | Licensing, callsign and band-plan rules apply; not general-purpose private data |
| Wi-Fi Aware / NAN | Platform adapter required | Runtime feature and hardware checks; support/concurrency varies |
| 60 GHz WiGig | External compatible radios | Very high throughput, short range and line-of-sight sensitive |
| USB networking | Platform/driver integration required | Requires actual IP-over-USB or tethered interface; USB-C connector alone is insufficient |
| Optical QR | Platform adapter required | Camera/display bootstrap or low-rate transfer; line-of-sight and throughput constraints |
| DTN relay | Existing relay primitives; adapter integration required for general routing | Encrypted store-and-forward, TTL, quotas and deduplication; asynchronous delivery |
| UWB | Ranging only | Proximity evidence, not a data transport or standalone relay-attack defense |
| Ultrasonic | Pairing bootstrap only | Small payloads; acoustic noise and device hardware constraints |

The capability catalog describes intended capabilities, not a guarantee that the hardware, radio,
permissions, external dongle, driver, or regional authorization is present. `AndroidTransportCapabilityProbe`
checks selected platform features. A positive feature check does not prove that a peer is reachable.

## Health measurement and route selection

`AdaptiveTransportHealthMonitor` stores expiring observations. It uses measured setup latency and
goodput from completed secure LAN file transfers, failure penalties, explicit adapter availability,
and a 30-second default stale window. Three consecutive failures mark an observed route unavailable;
a later successful transfer restores it. Unknown transports are not presumed healthy.

`NearbyConnectionsTransport` marks its route available only after a connection result succeeds; peer
advertising and endpoint discovery do not count as an established transport. It tracks multiple
connected endpoints so one peer disconnecting does not incorrectly mark all Nearby links offline.
`WifiDirectController` marks `WIFI_DIRECT` available only after Android reports a formed P2P group,
records the connection-attempt duration, and marks it unavailable when the group disappears or
the system channel is interrupted. Closing the UI controller alone does not claim that the radio
group disconnected.

`AdaptiveTransportCoordinator` maintains independent route preferences by `TransferIntent`, and
requires a challenger to remain preferred for multiple observations before switching away from a
healthy route. If the active route disappears, it recommends the best remaining eligible route
immediately. `TransportCapabilityCatalog` prevents a transport from being selected for traffic it
cannot support.

### File transfer telemetry

`TransferSession` records first-progress delay as a setup-latency proxy, completed bytes and elapsed
time as goodput for `LOCAL_WIFI`, and failures against that route. The transfer protocol still owns
authentication, chunk integrity, resume offsets and final SHA-256 validation.

### Voice telemetry

`CallSession` measures outgoing authenticated call setup duration for `WIFI_DIRECT`. Periodic
jitter-buffer metric callbacks refresh route availability only when the received-packet counter
advances; a quiet player thread cannot keep a dead network route healthy. I/O failures in the voice
media engine add a failure penalty. Jitter, concealed frames, late/duplicate drops and
overflow drops remain media-quality indicators, not fabricated network RTT measurements.
Incoming calls are not yet assigned an independently measured setup-latency sample.

**Important:** route telemetry and route recommendations are not live session migration. Current
voice UDP sockets and active file-transfer TCP sockets are not transparently moved to another
transport. A future migration implementation must reconnect, repeat the signed identity handshake,
then renegotiate voice media or resume a file only from the receiver's authenticated offset.

## Security rules

- A discovered peer is not trusted merely because it advertises a fingerprint or name.
- Keep the saved identity fingerprint and signed handshake as the trust root across all transports.
- Never move sensitive traffic to a new link before completing a fresh authenticated handshake.
- Never reuse session keys across transports without a protocol-defined authenticated rekey.
- Relay nodes should forward signed opaque ciphertext; they must not need message plaintext.
- Nearby Connections authentication tokens do not replace Pulsemesh identity authentication.
- No plaintext fallback for calls, trusted-device control, or secure file transfer.
- Apply quotas, TTL, deduplication, rate limits and replay protection to store-and-forward paths.

## Future adapters

QUIC can provide a modern encrypted IP transport but needs an IP path and a maintained implementation.
WebRTC requires signaling and ICE integration; TURN requires deployed relay infrastructure and
credentials. These are not currently advertised as active transports. Wi-Fi Aware, USB networking,
Wi-Fi HaLow and other radio integrations must remain capability-gated until adapter implementation,
permission handling, authentication binding and device testing are complete.

## Android compatibility

The app's minimum Android API is 26. Optional radio APIs must be guarded by runtime SDK and hardware
checks. Android 12+ Nearby Devices permissions differ from earlier Bluetooth/location permissions.
OEM background limits and Wi-Fi/Bluetooth concurrency can vary even when APIs are present. Foreground
services should only be used for user-visible active calls/transfers and must follow the relevant
Android service-type restrictions.

## Verification

### CI tests
- Traffic-class capability restrictions and candidate ranking.
- Stale observation expiry and failure quarantine.
- File-transfer goodput and recovery after successful completion.
- Voice route availability refresh and stale expiry.
- Coordinator stability and immediate recommendation when the active route disappears.

### Physical-device matrix
- Test at least two Android vendors, including the Galaxy A07.
- Verify BLE discovery while Wi-Fi Direct is active.
- Verify Wi-Fi Direct call setup, one-way/two-way audio, teardown and re-call.
- Disable internet and test local Wi-Fi/hotspot file transfer.
- Interrupt a transfer and verify authenticated resume and final digest.
- Remove a route during a call and verify current behavior is a clean failure/reconnect, not an assumed seamless handover.
- Test permissions/background behavior on API 26, 29, 31, 33 and current Android.
- Record model, Android version, transport, setup latency, goodput, jitter, packet concealment, battery impact and logs.

CI cannot validate OEM radio interoperability, physical range, microphone behavior or real-world call
quality. Those require device-to-device tests.
