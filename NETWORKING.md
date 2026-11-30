# Networking & Transport

This document describes how CalcVault actually moves data between two devices,
what is verified by automated tests, and what still requires deployed
infrastructure or physical devices.

See `NETWORKING_REPAIR.md` for the defect audit behind this design: the two
server bugs that made relay push non-functional, the key-derivation mismatch, and
every plaintext fallback that was removed.

Short version:

- **Every payload is sealed on the sending device** with AES-256-GCM before any
  relay sees it. Relays route ciphertext and never receive plaintext.
- **Direct paths are preferred; relays are a fallback**, chosen per feature.
- **Calls and screen share never use a relay** and never use Tor.
- **Tor is opt-in, must verify a route first, and fails closed.**
- Nothing is reported as "connected" until the transport really is connected.

---

## 1. Architecture

```
 UI / features (chat, files, calls, sync, screen share)
        │
        ▼
 PeerSession  ── X25519 handshake + SAS pin + session keys
        │
        ▼
 TransportSecurityManager ── seal / open, replay guard, identity pinning
        │
        ▼
 TransportRouter ── per-feature policy, Tor gate, direct vs relay
        │
        ├── DirectLink  (WebRTC data channel | same-LAN TCP)
        └── RelayLink   (authenticated HTTPS relay, WSS push)
```

Code lives in `app/src/main/java/com/calcvault/network/transport/`.

| File | Responsibility |
| --- | --- |
| `TransportTypes.kt` | `Feature`, `TransportPolicy`, `TransportKind`, error codes |
| `SecureEnvelope.kt` | wire frame format, AES-256-GCM sealing, `ReplayGuard` |
| `HandshakeEngine.kt` | X25519 3-DH handshake, HKDF session key, 6-digit SAS |
| `PeerTrustStore.kt` | SAS pinning, identity-change detection (no TOFU) |
| `TransportSecurityManager.kt` | session registry, seal/open, fail-closed checks |
| `TransportRouter.kt` | feature policies, Tor gate, fallback ordering |
| `WebRtcIceServerConfig.kt` | ICE/STUN/TURN config, `WebRtcSessionController` |
| `AndroidWebRtcTransport.kt` | real WebRTC data channel implementation |
| `SignalingCodec.kt` | signaling post-office JSON codec |
| `RelayWireCodec.kt` + `DeviceSigningIdentity.kt` | relay wire format, signed v2 client |
| `PeerSession.kt` | the single object features talk to |
| `SessionBootstrap.kt` | runs the handshake over the signaling channel |
| `TransportConfig.kt` | persisted settings (Tor, ICE, relay URL) |
| `TransportSessionFactory.kt` | builds the live session from persisted state |

### Transport matrix

| Feature | Direct order | Relay fallback | Under Tor |
| --- | --- | --- | --- |
| Chat | WebRTC → LAN TCP | yes | relay only |
| Files | WebRTC → LAN TCP | yes | relay only |
| Sync | WebRTC → LAN TCP | yes | relay only |
| Control signals | WebRTC → LAN TCP | yes | relay only |
| Calls | WebRTC only | **never** | **blocked** |
| Screen share | WebRTC only | **never** | **blocked** |

Blocked features return a stable error code (`tor_unsupported_feature`,
`direct_unavailable`, `turn_not_configured`) which the UI surfaces verbatim.

---

## 2. Security model

### Handshake (X3DH-style, ephemeral-ephemeral)

1. Initiator sends identity + ephemeral public keys (`transport_hello`).
2. Responder replies with its ephemeral + identity public keys (`transport_accept`).
3. Both derive three DH secrets:
   `DH1 = E_i × E_r`, `DH2 = I_i × E_r`, `DH3 = E_i × I_r`.
4. `sessionKey = HKDF(shared, transcriptHash, "calcvault-transport-v2:<sid>")`
5. `SAS = 6 digits` derived from `HKDF(transcript ‖ sessionKey, "calcvault-sas-v2")`.

A relay that swaps keys changes the session key **and** the SAS on both devices,
which is exactly what the 6-digit comparison detects.

### SAS confirmation (required before first send)

- The first pairing shows the 6-digit code on both screens
  (`MainVaultActivity` → verification dialog).
- **Nothing can be sent until the user confirms**: `PeerSession.send` fails with
  `peer_not_verified` and the UI explains why.
- Confirming pins the peer's identity fingerprint. A later handshake that presents
  a different identity yields `identity_changed` and blocks sending.

### Sealing

Frame layout: `version(1B) ‖ headerLen(4B BE) ‖ JSON header ‖ AES-256-GCM ciphertext+tag`

The JSON header (`v, alg, mid, typ, seq, ts, n`) is the AEAD associated data, so a
relay cannot re-target, reorder, or modify a message without breaking decryption.
The header carries no payload content.

Replay protection runs in both directions: 16-byte nonce reuse is rejected, and
each sequence number is accepted at most once inside a sliding window.

### Fail-closed rule

If encryption, decryption, or authentication fails, the operation **fails and
reports**. No plaintext fallback path exists anywhere in the send path
(`NetworkMessageEngine.decodeOpaquePayload`, `SocketCallEngine` media frames,
`USBStorageEngine`, `ListenTogetherCrypto`, `AppendOnlyMessageDB` were all
converted to fail closed).

---

## 3. Verified by automated tests

Run locally:

```bash
# Kotlin transport tests (Gradle)
./gradlew :app:testDebugUnitTest --tests 'com.calcvault.network.transport.*'

# Signaling + relay service (8 tests, boots the real HTTP/WS server)
cd signaling-server && npm install && npm test

# Legacy wrapper compatibility contract (needs the root dev dependency, `ws`)
npm install
node validate-signaling-wrappers.js
```

If Gradle cannot reach `services.gradle.org`, the same 87 transport assertions run
without an Android SDK:

```bash
COROUTINES_JAR=<kotlinx-coroutines-core-jvm.jar> scripts/run-transport-tests.sh
```

This only affects *running the tests locally* — it is not a replacement for the
real Android build in CI.

`app/src/test/java/com/calcvault/network/transport/` contains 77 tests:

| Test class | What it proves |
| --- | --- |
| `TransportCryptoTest` | envelope round-trip, tamper detection, AD binding, handshake agreement, replay rejection |
| `PeerTrustAndSecurityTest` | unverified peers cannot receive data, pinning survives restart, identity change blocks sending |
| `TransportRouterTest` | direct preferred, relay only after direct fails, calls never relay, Tor fail-closed, verified Tor never touches direct links |
| `WebRtcSessionControllerTest` | ICE candidates buffered until remote description, out-of-order answer rejected, one ICE restart then terminal failure, no fake "connected" |
| `SignalingCodecTest` | signal round-trip, quote-injection safety, malformed frames rejected |
| `RelayWireCodecTest` | relay body contains no plaintext and is decodable by the recipient |
| `RelayBlindnessTest` | **spawns the real relay process** and asserts the captured bytes contain ciphertext only, then decrypts on the recipient |
| `RelayV2ClientTest` | **the Android signed client against the real Node v2 server**: register, publish, poll, decrypt; unsigned requests rejected; missing TURN reported |
| `PeerSessionTest` | full two-device flow: same SAS both sides, sends blocked until confirm, direct wins, calls refused without WebRTC, Tor rules |
| `SessionBootstrapTest` | handshake through a fake signaling post office, both sides derive the same SAS, tampered hello leaves no session |

`signaling-server/tests/v2.test.js` (7 tests) additionally proves, against the
real server over loopback:

- a device cannot register an id that does not match its signing key,
- unsigned, stale, and replayed requests are rejected,
- relayed payloads are stored and returned as opaque bytes,
- a device cannot publish as another device,
- queues are bounded and messages expire,
- TURN credentials are only vended when configured,
- the `/v2` WebSocket requires authentication and pushes queued messages.

Also verified: `node validate-signaling-wrappers.js` passes all nine legacy
compatibility checks (HTTP register/signal forwarding, WS pairing proxy, relay
UDP↔WS flows, canonical-failure response).

---

## 4. Requires infrastructure or device testing

These are implemented but **not** verified end to end here, because they need
things this environment does not have. Do not read them as "tested".

| Item | Why it is not verified | How to verify |
| --- | --- | --- |
| WebRTC media between two real devices | needs two Android devices on real networks | make a call on two phones, watch logcat `AndroidWebRtcTransport` |
| STUN/TURN traversal across NAT | needs a deployed TURN server | deploy coturn (§5), make a call over mobile data |
| Relay over TLS | needs a deployed relay with a certificate | deploy (§5), check `wss://` connects |
| Tor mode | needs a running Tor/SOCKS proxy and a `.onion` service | run Orbot + onion service, enable Tor in Settings |
| SAS dialog | needs two devices paired | pair, compare codes, confirm |
| Push notifications for incoming calls | needs FCM setup | make a call with the app backgrounded |

---

## 5. Deployment prerequisites

### Relay / signaling service

`signaling-server/server.js` runs both the legacy endpoints and the v2 API on
one port (default `3000`).

```bash
cd signaling-server
npm install
PORT=3000 \
TURN_URLS="turns:turn.example.org:5349?transport=tcp" \
TURN_STATIC_SECRET="<coturn static-auth-secret>" \
TURN_CREDENTIAL_TTL_SECONDS=3600 \
node server.js
```

Environment variables:

| Variable | Meaning |
| --- | --- |
| `PORT` | HTTP/WS listen port (default 3000) |
| `TURN_URLS` | comma/newline separated `turn:`/`turns:` URLs to vend |
| `TURN_STATIC_SECRET` | coturn `static-auth-secret`; used to mint per-device credentials |
| `TURN_CREDENTIAL_TTL_SECONDS` | lifetime of vended credentials (default 3600) |

TLS termination is required in production: see `signaling-server/DEPLOY.md`
(nginx reverse proxy, WSS upgrade for `/ws` and `/v2`).

**Never commit TURN credentials or the static secret.** They are read from the
environment only. The app never ships a shared TURN secret; it either reads
operator-supplied entries from Settings or asks the relay broker for short-lived
per-device credentials (`GET /v2/ice`).

### TURN (coturn)

```
listening-port=3478
tls-listening-port=5349
fingerprint
lt-cred-mech
use-auth-secret
static-auth-secret=<same value as TURN_STATIC_SECRET>
realm=turn.example.org
```

### Tor (optional)

1. Run Tor (Orbot on Android, or `tor` on a server).
2. Publish your relay as a hidden service (`HiddenServicePort 443 127.0.0.1:443`).
3. In CalcVault: **Settings → Private Networking** → set SOCKS host/port and the
   `.onion` address, then enable **Route through Tor**.

Tor is only enabled after a real SOCKS probe succeeds. If the route later breaks,
sends fail with `tor_unavailable` rather than falling back to a direct connection.

---

## 6. v2 relay protocol

All v2 requests are signed with the device's P-256 key.

```
canonical = "v2\n" + METHOD + "\n" + pathWithQuery + "\n" + timestampMs
          + "\n" + nonce + "\n" + sha256hex(body)
```

Headers: `x-device-id`, `x-timestamp`, `x-nonce`, `x-signature` (ES256, base64).
`deviceId = sha256hex(SPKI DER of the signing key)`.

| Endpoint | Purpose |
| --- | --- |
| `GET /v2/health` | liveness |
| `POST /v2/register` | bind device id → signing + encryption public keys |
| `POST /v2/relay` | enqueue an opaque sealed envelope |
| `GET /v2/poll/:deviceId?limit=` | drain queued envelopes |
| `GET /v2/status/:nonce` | delivery status |
| `GET /v2/ice` | mint TURN credentials (registered devices only) |
| `WS /v2` | authenticated push |

Relay body fields: `v, alg, from, to, sid, n, seq, ts, ttl, mid, typ, ct`.
Only `ct` holds ciphertext; everything else is routing or AEAD header metadata.

Server protections: ±2 min timestamp window, 10 min request-nonce cache, 15 min
max relay TTL, bounded queue (256 per device), 1 MB body cap, rate limiting,
and 30 min delivery-status retention.

**Protocol compatibility:** v1 remains available on all the legacy endpoints. The
v2 API is additive; the only breaking changes are on the app side (below).

---

## 7. Behaviour changes in the app

These were deliberate, because the previous behaviour silently weakened security:

| Before | After |
| --- | --- |
| `NetworkMessageEngine` accepted payloads that failed to decrypt | dropped + reported as an authentication failure |
| `SocketCallEngine` sent plaintext audio if encryption threw | call ends with a visible error |
| `USBStorageEngine.encrypt/decrypt` returned plaintext on missing keys | throws; callers report |
| `ListenTogetherCrypto` shipped payloads twice (plaintext `fallback`) | sealed only; non-decryptable signals are dropped |
| `AppendOnlyMessageDB` stored messages unencrypted when the ratchet failed | refuses the write and reports |
| `E2EKeyManager` used a random HKDF salt (both sides derived different keys) | deterministic salt; keys now agree |
| Calls required a peer IP and dialed raw TCP first | WebRTC first, LAN TCP only as fallback |
| `IncomingCallLauncher` required `callerIp` | no longer required |
| Any control signal could carry a call invite | only partner-authenticated frames |

If an older peer sends a plaintext-wrapped frame, the new client rejects it. Both
devices must run this build. There is no downgrade path by design.

---

## 8. Troubleshooting

| Symptom | Meaning |
| --- | --- |
| "Confirm the 6-digit pairing code on both devices" | SAS not confirmed yet — open the vault screen and confirm |
| "Partner identity changed. Re-pair." | pinned fingerprint mismatch → possible impersonation |
| "No direct path and TURN is not configured" | symmetric NAT without TURN; configure TURN |
| "Calls are not available in Tor-only mode" | expected: WebRTC would leak the IP |
| "Tor route not reachable" | SOCKS proxy/onion not running |
| Message "failed authentication" toast | ciphertext was modified, replayed, or keys diverged |
