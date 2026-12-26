# Windows call-signalling test peer

This tool lets a Windows PC act as a trusted Pulsemesh caller while a real Android phone runs the Pulsemesh incoming-call path. It uses the current Pulsemesh signed ECDH handshake, HKDF-SHA256, AES-256-GCM signal frames, and INVITE/ACCEPT/DECLINE/BYE message encoding. It uses only the Java 17 standard library.

## Requirements

- Windows 10/11
- JDK 17 or newer (not just a JRE)
- The PC and Android phone on the same Wi-Fi network, or connect the PC to the phone's hotspot
- Pulsemesh open on the Android phone so its call signalling server is running

Do not use `adb forward` for this test: the call media endpoint is UDP, and ADB TCP forwarding does not forward the UDP media path. A direct LAN/hotspot connection lets Android see the PC's real IP address.

## 1. Check Java

Open CMD in this folder and run:

```cmd
java -version
```

It should report version 17 or newer.

## 2. Create the PC test identity

```cmd
java PulsemeshCallPeer.java identity
```

The program prints a 64-character SHA-256 fingerprint and creates two local files:

- `pulsemesh-test-identity.pk8` — private key; keep private and do not upload/share it
- `pulsemesh-test-identity.pub` — public key

Keep these files in the same folder for future runs. The fingerprint is stable as long as these files are retained.

## 3. Trust the PC from Pulsemesh

On the phone, open **Trusted devices** → **Manual fingerprint entry**.

- Label: `Windows call test peer`
- SHA-256 fingerprint: paste the fingerprint printed by the identity command
- Tap **Trust verified fingerprint**

Only trust the fingerprint printed by your own PC tool. This is the normal explicit trust-pin requirement; the tool does not bypass authentication.

## 4. Get the phone's IP and identity fingerprint

Find the phone's IPv4 address on the same Wi-Fi network. If the PC is connected to the phone's hotspot, run `ipconfig` on Windows and use the **Default Gateway** as the phone's hotspot address. On a normal Wi-Fi router, use the phone's Wi-Fi network details.

Find the phone's Pulsemesh identity SHA-256 fingerprint in **Settings & identity** inside the app. Copy the full 64-character value.

## 5. Start the incoming call test

Keep Pulsemesh open on the phone. From CMD in this folder, run:

```cmd
java PulsemeshCallPeer.java call <PHONE_IP> 48110 <PHONE_SHA256_FINGERPRINT> 10000
```

Replace both placeholders with the actual values. Example shape only:

```cmd
java PulsemeshCallPeer.java call 192.168.43.1 48110 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef 10000
```

The PC sends a real authenticated INVITE. Accept or decline the incoming call on the phone. The PC reports whether it receives ACCEPT or DECLINE. If accepted, it keeps the signalling session open for 10 seconds, then sends BYE. It binds a local UDP port and advertises it in INVITE so the Android media engine has a valid peer endpoint; this test client does not implement audio encoding/playback.

## Test outcomes

- `AUTHENTICATED`: TCP and the signed fingerprint-pinned ECDH handshake succeeded.
- `INVITE sent`: Android received the invitation only if the app displays an incoming call.
- `ACCEPT received`: Android's accept path successfully returned an encrypted ACCEPT on the same authenticated channel.
- `PHONE DECLINED`: Android returned DECLINE.
- `Phone closed signalling before replying`: connection was closed before a response; capture Android logcat at that time.
- `Phone fingerprint mismatch` or handshake rejection: verify the phone fingerprint and that the phone is running the expected Pulsemesh build.

## Security

The private key file is a test identity and must be treated as a credential. Do not commit it, upload it, or send it to anyone. The repository ignores local key files. Remove the identity only if you intend to create a new PC identity; doing so changes the fingerprint and requires re-trusting the new one on the phone.
