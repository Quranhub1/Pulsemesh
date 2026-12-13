# Pulsemesh

Offline-first Android Wi-Fi calling, local media sharing, and delay-tolerant mesh platform with BLE peer discovery, Wi-Fi Direct/LAN sockets, Noise-encrypted sessions, and browser fallback.

## Why Pulsemesh?

| Feature | Xender / Quick Share / AirDroid | Pulsemesh |
|---------|-------------------------------|-----------|
| Works in airplane mode | ❌ Needs hotspot/internet | ✅ BLE + Wi-Fi Direct + LAN |
| Multi-hop relay | ❌ Direct only | ✅ Store-and-forward via intermediate nodes |
| Delay-tolerant (24h cache) | ❌ Both devices must be online | ✅ Relay cache holds files until target appears |
| Browser fallback (no app install) | ❌ App required both sides | ✅ HTTP portal on port 8080 |
| End-to-end encryption | ⚠️ Optional/transport-only | ✅ Noise IX + AES-256-GCM by default |
| Swarm (multi-source) download | ❌ Single source | ✅ Chunks from multiple peers simultaneously |
| No accounts, no phone number | ❌ Account required | ✅ Completely anonymous |
| No ads / no bloatware | ❌ Heavily monetized | ✅ Clean, open source |

## Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                         Pulsemesh App                            │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────────┐   │
│  │ Discovery│  │ Transport│  │   Voice  │  │  Media Xfer  │   │
│  │ (BLE +   │  │ (Wi-Fi   │  │  (Opus   │  │ (Chunked +   │   │
│  │  mDNS)   │  │  Direct  │  │   PCM)   │  │  Swarm)      │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────────┘   │
│  ┌──────────┐  ┌──────────┐  ┌──────────┐  ┌──────────────┐   │
│  │  Relay   │  │Security  │  │  Relay   │  │ Browser      │   │
│  │  Cache   │  │(Noise +  │  │ Dashboard│  │ Portal       │   │
│  │ (Room+   │  │ AES-GCM) │  │   (View) │  │ (HTTP PUT/   │   │
│  │  Disk)   │  │          │  │          │  │  GET)        │   │
│  └──────────┘  └──────────┘  └──────────┘  └──────────────┘   │
└─────────────────────────────────────────────────────────────────┘
```

### Modules

| Module | Responsibility |
|--------|---------------|
| `shared-protocol` | 16-byte MeshHeader binary frame, Noise handshake messages, Noise session state machine |
| `core-discovery` | BLE advertisement scanning + mDNS/DNS-SD LAN discovery, peer role recommendation by battery |
| `transport-wifi` | Wi-Fi Direct + length-prefixed TCP/UDP transport (coroutine-based) |
| `media-transfer` | Resumable encrypted file transfer with SHA-256 integrity, swarm multi-source download, HTTP browser portal |
| `relay-cache` | Disk-backed TTL/LRU store-and-forward cache (AES-256-GCM encrypted at rest), Room persistence |
| `security-vault` | Noise IX forward-secret key exchange, AES-256-GCM session encryption, Android Keystore master key, PBKDF2 key derivation |
| `voice-engine` | Full-duplex PCM voice over UDP (coroutine-based) |
| `app-ui` | Peer dashboard UI (View-based) |
| `app` | MainActivity, PulsemeshNode integration layer, Room database, SharedPreferences settings |

## Key Features

### 1. Offline-First Discovery
- **BLE**: Scans for Pulsemesh service UUID, decodes peer short ID, capabilities, and battery percentage
- **mDNS**: Discovers peers on the same LAN via `_pulsemesh._tcp.local.`
- **Role recommendation**: Battery < 25% → leaf-only; ≥ 70% → relay host; otherwise standard

### 2. Encrypted Communication
- **Noise IX handshake**: Forward-secret session keys between peers (Curve25519-style)
- **AES-256-GCM**: Per-chunk encryption with random nonces; tampering detected via GCM authentication tag
- **Android Keystore**: Long-lived identity key stored in TEE-backed hardware (non-extractable)
- **SHA-256**: File integrity verification on every transfer

### 3. Multi-Hop Store-and-Forward Relay
- Files can route `A → C → B` through intermediate nodes
- Each relay caches encrypted payloads for up to 24 hours (configurable TTL)
- 250 MB disk quota with LRU eviction
- Hop count enforced in MeshHeader (max 3 hops for voice)

### 4. Browser Portal (No App Required)
- Any device with a web browser can connect to `http://<phone-ip>:8080`
- **GET /download/<file>**: Download shared files
- **PUT /upload/<file>**: Upload files to the phone (drag-and-drop from laptop, iPhone, smart TV)
- No app installation required on the client side

### 5. Swarm Download
- Downloads file chunks from multiple peers in parallel
- Each chunk written at the correct offset in the output file
- SHA-256 verification after all chunks arrive
- Failed chunks automatically re-queued to other peers

### 6. Voice Calls
- Full-duplex PCM voice over UDP
- 3-hop limit for live voice frames
- Noise-encrypted session keys for call audio

## Getting Started

### Prerequisites
- Android SDK (API 34)
- JDK 21
- Gradle 8.11.1 (wrapper included)

### Build
```bash
cd /path/to/Pulsemesh
./gradlew assembleDebug
```

The APK is output to:
```
android-app/app/build/outputs/apk/debug/app-debug.apk
```

### Run Tests
```bash
./gradlew test
```

Note: Media-transfer tests involve localhost socket connections and require a device/emulator environment. Core unit tests (protocol, crypto, relay cache) run without a device.

### Install
```bash
./gradlew installDebug
```

## Protocol Specs

### MeshHeader (16 bytes)
| Offset | Field | Size |
|--------|-------|------|
| 0 | type | 1 byte |
| 1 | hopCount | 1 byte |
| 2 | maxHops | 1 byte |
| 3 | flags | 1 byte |
| 4-7 | senderShortId | 4 bytes (Int) |
| 8-11 | targetShortId | 4 bytes (Int; 0 = broadcast) |
| 12-15 | payloadLength | 4 bytes (Int) |

### Packet Types
- `0x01` PING / `0x02` PONG — connectivity
- `0x03` VOICE_FRAME — live audio
- `0x04` MEDIA_CHUNK — file transfer
- `0x05` RELAY_ENVELOPE — store-and-forward
- `0x06` SIGNED_PROMO — future
- `0x07` NOISE_HANDSHAKE — session key exchange

### Ports
- `48110` — Control TCP
- `48111` — Voice UDP
- `48112` — Media TCP
- `8080` — Browser portal HTTP

## Security Model

1. **Peer Discovery**: BLE+mDNS advertisements are unencrypted (metadata only: short ID, capabilities, battery)
2. **Session Establishment**: Noise IX handshake over TCP creates a forward-secret session key
3. **Data Plane**: All media and relay payloads encrypted with AES-256-GCM using the session key
4. **At Rest**: Relay cache and browser portal uploads encrypted before writing to disk
5. **Identity**: Long-term identity key in Android Keystore (TEE-backed, non-extractable)

## Roadmap

- [x] BLE + mDNS peer discovery
- [x] Encrypted file transfer with resume
- [x] Multi-hop store-and-forward relay
- [x] Browser upload/download portal
- [x] Swarm multi-source download
- [ ] Opus audio codec (replace raw PCM)
- [ ] iOS client (Swift + Multipeer Connectivity)
- [ ] Desktop client (Python/Rust)
- [ ] Offline-first group mesh rooms
- [ ] Sneakernet mode (USB/SD physical relay)

## License

MIT License. See [LICENSE](LICENSE).

## Contributing

Pulsemesh is designed to be the "best ever sharing app in human history" — not by having the most features, but by working when nothing else does: no internet, no accounts, no hotspots, no pairing codes. Just devices finding each other and moving data securely.

Contributions welcome. Focus areas: Opus voice, iOS/desktop ports, group mesh rooms, UI improvements.
