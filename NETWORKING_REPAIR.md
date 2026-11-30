# Networking repair — what was broken and what changed

This is the audit trail behind the transport rewrite. `NETWORKING.md` describes
how the system works now; this file records what was actually wrong before and
why each change was necessary. Everything claimed as fixed here is covered by a
test unless it is listed under "Not verified here".

---

## Critical defects found and fixed

### 1. `/v2` push WebSocket never worked at all

`server.js` attached three `ws` servers to one HTTP server (`/ws`, `/v2`, `/`).
`ws` aborts **any** upgrade request it does not own with `400 Bad Request`. Whichever
server registered first answered every upgrade on that HTTP server, so `/v2`
handshakes were rejected before the relay ever saw them.

Verified by connecting a real client: `Unexpected server response: 400`, and a
pairing socket on `/ws` still worked — so the failure was invisible unless you
specifically tested push.

**Fix:** an explicit upgrade router (`attachUpgradeHandler`) in `server.js`.
Each endpoint claims only its own path; unmatched upgrades get exactly one `404`.
`/v2` is registered before the catch-all `/`.

**Test:** `signaling-server/tests/v2.test.js` →
"websocket upgrade routing keeps /v2 and /ws on the same HTTP server", plus the
Kotlin live test that authenticates a real socket.

### 2. Envelopes published over HTTP were never pushed

`broadcastTo` was only called from the WebSocket `relay` handler. A message sent
through `POST /v2/relay` — which is what the Android client uses — stayed in the
queue until the recipient polled. Push only worked for mail published over push.

**Fix:** `RelayV2.onEnqueue(listener)` fires after a successful enqueue, and the
socket layer broadcasts from that single hook, so HTTP and WS publishing behave
identically.

**Test:** the Kotlin `RelayPushClientTest.liveRelayPushesSealedEnvelope...` test
publishes over HTTP and receives over the socket.

### 3. Both peers derived different session keys

`E2EKeyManager` used a random HKDF salt per call, so two devices exchanging the
same key material derived different AES keys. Encrypted payloads could never be
decrypted by the peer.

**Fix:** deterministic salt (`ByteArray(32)`), plus `installSessionKey` so the
transport's authenticated key is what media/storage actually use.

### 4. Call setup silently un-wired encryption

`CallActivity` assigned `session.onSessionEstablished`, overwriting the callback
installed by `TransportSessionFactory` that pushes the session key into
`E2EKeyManager`. Media and storage kept using whatever key they had before.

**Fix:** chain the callback (`previousOnEstablished?.invoke(...)`) and add the
media frame cipher on top instead of replacing.

### 5. Media messages transmitted a URI instead of the file

`ChatActivity.sendMediaMessage` sent `uri.toString()` as the payload, while the
receiver stored the payload bytes as the media file. The partner received a
`content://...` string as an image.

**Fix:** read the bytes, keep a local copy via `MediaChunkManager`, send the
bytes, and report a failure instead of a false "sent" toast.

---

## Plaintext fallbacks removed (fail-closed)

Each of these silently degraded to plaintext or accepted unauthenticated data.

| Location | Before | After |
| --- | --- | --- |
| `NetworkMessageEngine` | accepted payloads that failed to decrypt | dropped + authentication error |
| `SocketCallEngine` | sent plaintext audio when encryption threw | call ends with a visible error |
| `USBStorageEngine` | returned plaintext when keys were missing | throws; callers report |
| `ListenTogetherCrypto` | shipped payload twice, plaintext in a `fallback` field | sealed only |
| `AppendOnlyMessageDB` | stored unencrypted when the ratchet failed | refuses the write |

---

## Security properties now enforced by tests

- Session keys are only usable after the user confirms the 6-digit SAS. Sends
  before confirmation fail with `peer_not_verified`.
- A changed peer identity blocks the session (`identity_changed`); there is no
  trust-on-first-use.
- A tampered handshake (`hello`) leaves no session, and both sides compute the
  same SAS from a tampered transcript differently, so the mismatch is visible.
- Envelopes are bound to their routing header via AEAD associated data, so a
  relay cannot re-target or reorder them without breaking decryption.
- Replay is rejected in both directions.
- The relay never sees plaintext: `RelayBlindnessTest` spawns the real server and
  inspects the captured bytes.
- Mail from a third device is rejected before decryption (`PeerSession.acceptPush`).

---

## Not verified here

These need hardware or infrastructure this environment does not have. They are
implemented but must be validated before claiming end-to-end success:

- WebRTC media between two physical devices.
- STUN/TURN traversal across a real NAT (needs coturn).
- TLS/WSS against a deployed relay with a certificate.
- Tor mode against a real SOCKS proxy and `.onion` service.
- The SAS dialog as actually rendered.
- FCM incoming-call notifications.

See `NETWORKING.md` §4 for the checklist.

---

## Verification commands

```bash
# Kotlin transport tests (87)
./gradlew :app:testDebugUnitTest --tests 'com.calcvault.network.transport.*'

# Relay server tests (8), including the upgrade-routing regression
cd signaling-server && npm install && npm test

# Legacy wrapper compatibility contract
npm install && node validate-signaling-wrappers.js
```
