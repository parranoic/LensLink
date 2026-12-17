# LensLink Wi-Fi protocol, version 1

A listener binds to the active Wi-Fi interface’s IPv4 address. A Windows client broadcasts ASCII `LENSLINK/1 FIND` to UDP port 47827. A phone replies with UTF-8 `LENSLINK/1 HERE ` and its display name. Discovery carries no credentials. TCP port 47826 carries all control and video inside TLS 1.2 or TLS 1.3.

TLS messages use an unsigned one-byte type, a four-byte big-endian byte count, and a payload. Version 1 accepts at most 4 MiB per media message. Text is UTF-8. Camera frames remain unavailable until authentication succeeds.

| Type | Payload |
| --- | --- |
| 1 | Version byte, 32-byte saved token or 32 zero bytes, computer name |
| 2 | SHA-256 commitment to the phone’s TLS certificate SHA-256 and a random 32-byte secret |
| 3 | Client’s random 32-byte nonce |
| 4 | Phone’s revealed 32-byte secret |
| 5 | Empty pairing confirmation after the PC validates the entered short code |
| 6 | 32-byte device token followed by phone name, sent after authorization |
| 8 | Authentication or pairing error text |
| 16 | Width and height as two-byte integers, clockwise quarter turns, keyframe flag, signed 64-bit camera time in microseconds, H.264 Annex B access unit |
| 20 | One-byte control. 1 requests a keyframe, 2 switches cameras, 3 toggles phone blackout |
| 21, 22 | Eight-byte ping and pong token |

The commitment hashes the ASCII string `LensLink pairing commitment v1`, certificate fingerprint, and secret. The code hashes `LensLink pairing code v1`, fingerprint, secret, and nonce. Interpret the first four code-hash bytes as an unsigned big-endian value, reduce it modulo 100,000,000, and format it as eight decimal digits. The phone requires local approval. Subsequent connections pin the certificate and require the device token. Windows protects saved tokens with DPAPI, and Android stores token hashes in private preferences.

A video message carries one complete access unit. Keyframes include codec configuration. Both ends bound pending access units. After skipped frames, the decoder and sender wait for a keyframe. TLS/TCP handles retransmission. The application measures FPS, receive bitrate, and ping RTT separately.

## Version 2 extensions

A v2 receiver appends bytes `00 02` to the authenticated hello’s computer name. A v1 phone strips both control characters and runs the unchanged v1 protocol. A v2 phone sends type 23 as confirmation after type 6, with a `device` message announcing protocol 2 and the camera-control capability. A v1 receiver receives only v1 packets and is bounded to 1080p30.

Type 23 carries UTF-8 JSON. Its `device` message has model and Android data, `camera` carries the lens list, mode candidates, numeric domains, accepted state, preset names and current camera epoch, `telemetry` carries measured sensor and phone data, and `ack` reports a command ID and success or rejection. Type 24 carries an authenticated UTF-8 JSON command with a positive `id`, the current `epoch`, and an `op`. Operations include `set`, `mode`, `lens`, `reset`, `focus`, and `preset`.

The phone authorizes at most four concurrent requests and caps commands at 4 KiB. Commands are rejected when their epoch does not match the open camera or their values exceed the current capability domain. Settings received by either UI use the same camera-thread validator. Quality changes acknowledge only after the replacement session emits video. A regular capture-request change keeps the encoder running. Focus positions are normalized to the unrotated, unmirrored video after each UI maps its local preview coordinates.
