# PulseMesh security and pairing foundation

## Device encryption

`DeviceKeyVault` encrypts and decrypts small application payloads with AES-256-GCM using a non-exportable Android Keystore key. Its binary envelope is versioned and contains the 12-byte nonce followed by authenticated ciphertext and tag. Never reuse a nonce with the same key; the implementation delegates nonce generation to Android Keystore.

Use this for small secrets and metadata, not large media files. For large files, use streaming authenticated encryption or encrypt independently authenticated chunks.

## First-contact device pairing

Nearby network discovery advertises a display name, the call-signaling port, the pairing port, and the SHA-256 fingerprint of the Android Keystore public identity. BLE advertisements carry a short display name for the nearby-device list; legacy seven-byte BLE records remain readable.

Selecting Add device opens a signed first-contact request over the local network. The requester signs a fresh 256-bit nonce together with its device name and identity fingerprint. The receiving device verifies that signature and displays the name and fingerprint to the user. It stores the identity only after explicit confirmation. The response is also signed and binds the approval decision, both identities, the requester nonce, and the responder's display name. The requester verifies the responder's key against the fingerprint seen during discovery before storing it.

The pairing listener uses TCP port 8991. Discovery beacons are unauthenticated hints only; they never establish trust. Both peers validate signed messages and require user approval before adding a new trusted identity. Device names are display metadata, not identity credentials. Changing a device name does not change its key or fingerprint.

## Pairing sessions

`PairingSessionManager` issues six-digit, short-lived, one-time pairing codes and exchanges them for random 256-bit bearer tokens. It stores only SHA-256 digests of session tokens and supports expiry and revocation.

This is an in-memory primitive. The application must:
- display pairing codes only in an intentional local pairing flow;
- rate-limit failed pairing attempts at the transport boundary;
- bind sessions to a peer identity and permissions;
- transmit session tokens only over an authenticated encrypted channel;
- avoid placing bearer tokens in URLs, logs, analytics, or crash reports;
- revoke sessions when a device is unpaired.

Do not expose a browser portal on an untrusted network until authentication is enforced by that server.

## Transfer integrity\n\nThe media-transfer module includes a streaming SHA-256 helper in `TransferIntegrity`. The current chunked TCP wire protocol does not yet exchange or enforce a digest automatically; the sender/receiver protocol must be versioned before digest negotiation is integrated without breaking compatibility.\n\n## Current limitations

The existing raw TCP media protocol and UDP voice prototype are not authenticated or encrypted. Do not use them for sensitive data on untrusted networks. Production voice should use an authenticated media protocol and a codec/jitter buffer; production file transfer should verify a cryptographic digest before publishing a completed file.
