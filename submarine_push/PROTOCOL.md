# Submarine Push Relay · RTDB v2

Push is an optional wake-up channel. WebRTC and Yandex Disk remain responsible for publishing, authenticating, decrypting and delivering conversation data. Firebase requests never carry message bodies, attachment names, contact names or the keys used to encrypt messages. With device statistics enabled, the device sends its own profile name and model inside the encrypted registration body.

## Trust and enrollment

The operator initializes a Relay with separate Ed25519 signing and X25519 encryption keys. A connection ticket contains the Relay descriptor, a random 64-hex Firebase device UID, a 32-hex epoch, and a short-lived Firebase custom token. The operator distributes tickets privately, can issue batches, and does not approve each redemption. The client confirms the public signing fingerprint using a trusted copy of the ticket. An arbitrary URL or anonymous Firebase session never authorizes registration. Tickets use the deployment's Firebase project and package. A fresh ticket is required per device, including for two devices belonging to one profile.

The client uses the public Firebase API key to exchange the custom token for an ID token and a refresh token. It signs registration using the existing Submarine P-256 account key or supported profile-transfer certificate. The Relay derives the account fingerprint from the canonical DER SPKI and binds the first valid use of the ticket to that account. The ticket permits only one Firebase UID to write its bounded slots for the lifetime of the lease. Once redeemed, only signatures for the bound account are accepted. Firebase credentials do not authenticate Submarine messages.

## RTDB paths

All paths start at `spr_v2/<relayId>`. Root reads and writes are denied by default.

| Path | Access and purpose |
| --- | --- |
| `info` | Server-written, expiring signed heartbeat readable by a ticket holder for this Relay |
| `access/<device>` | Server-written epoch and deadline for Firebase rules |
| `queue/<device>/<kind>` | One write-only slot for each of `register`, `wake`, `call`. The server clears a request by replacing it with `handledAt`. The rules enforce a cooldown of 10, 3 or 5 seconds respectively |
| `status/<device>` | A client reads only its own signed registration result. The server writes status and expiry |

The Relay uses one outbound SSE connection to its queue, a bounded SQLite journal, and short REST requests to acknowledge and clear slots. The client uses short REST calls, with no persistent RTDB listener. Reconnects use jitter and reread the bounded queue snapshot. Do not deploy the example rules wholesale over unrelated RTDB applications. Merge only the `spr_v2` subtree and keep global writes closed.

## Request encoding

All JSON uses UTF-8. Binary fields use unpadded base64url. Numbers represent Unix milliseconds. Identifiers are case-sensitive lowercase hex. The slot is `{ "request": { "epoch", "id", "op", "iat", "exp", "box", "sig" } }`.

- Context bytes are ASCII lines `submarine-push/request/v2`, Relay ID, device UID, slot kind, epoch, request ID, operation, issued time and expiry, with LF between fields and no final LF.
- `box` contains 32 bytes of ephemeral X25519 public key, a 12-byte random AES-GCM nonce, and ciphertext plus a 16-byte tag. The key is HKDF-SHA-256 of the shared secret with no salt and info `submarine-push/token/v2`. The context bytes are AEAD associated data. `sig` authenticates the context, LF and exact base64url `box` string using the existing Submarine account signature format.
- `register` contains `profile`, `spki`, `token` and `allow` JSON fields. Grants are keyed by receiving **device** and contain 64-hex sender profile fingerprints with separate `wake` and `call` arrays. A signed registration replaces that device's grants. Grants are set from known contacts and compatible members of active groups. The server independently checks them before sending.
- A Relay that supports device statistics sets `deviceStatistics: true` in the signed registration result. A compatible client may then include `statistics: {"name": "...", "model": "..."}` in the encrypted `register` body when sharing is enabled. The fields are limited to 80 and 64 characters. They are stored in the Relay's local SQLite, omitted from RTDB status and FCM data, and deleted by a subsequent registration without `statistics` or by revocation.
- `revoke` occupies the `register` slot and contains only `profile`. It removes that device's token and grants. Other installations of the profile remain registered.
- `wake` and `call` contain `profile` and `targets`. The list contains one to 32 profile fingerprints for packets already published through the existing transport. TTL is 120 seconds for wakes and 25 seconds for calls. The Relay limits the queue to one pending wake and one pending call per target device. Clients batch wakes per Relay and retain an unexpired request only for a bounded retry window.

Server status records use `{ "data", "signature" }`. The signature is Ed25519 over ASCII `submarine-push/record/v2`, LF, and the exact base64url `data`. Heartbeats include the full descriptor and validity interval. Registration results bind Relay ID, Firebase device, profile fingerprint and request ID. FCM data contains only `spr_v=2`, Relay ID, device UID, type, random event ID and expiration. No FCM topic contains a recipient or group identifier. The SSH administration interface may submit `test` and `info` to an active registration. They are rate limited and unavailable through the client RTDB slots. The phone displays a test notification or refreshes permitted device statistics, respectively.

## Abuse and failures

Firebase Security Rules admit only authenticated custom sessions matching a server-provisioned device and epoch. They bound the size, operations, age and number of slots. Cryptography, replay defense, grant checking, per-target coalescing and terminal expiry are enforced independently on the Relay. Each device has daily mailbox budgets of 24 registration controls, 120 call batches and 600 wake batches. A slot beyond its budget stays occupied until the next UTC day. Firebase can observe project, timing, random device identifiers and payload sizes. The Relay learns authorization fingerprints and FCM registration tokens. Those tokens are encrypted in transit through RTDB and stored under private filesystem permissions on OpenWrt. Logs contain no credential values.

A Firebase write only means the request entered the mailbox. FCM is best effort. The Relay uses high priority for calls and visible administrative test notifications. Google can downgrade high priority when a signal does not result in a visible notification. Android always verifies the actual incoming call through the existing transport before presenting it.

Spark bounds are per project, across all Relays. Ticket issuance, per-device leases, coalescing and REST-only clients reduce usage but cannot guarantee quotas or real-time delivery. An operator can stop issuing tickets or revoke a compromised device. The protocol does not provide public self-enrollment on Spark.
