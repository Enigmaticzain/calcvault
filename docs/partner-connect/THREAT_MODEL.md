# CalcVault Partner Connect — Threat Model

Companion to [ARCHITECTURE.md](ARCHITECTURE.md). Scope: Partner Connect modules
(pairing, shared moments, live assistance, availability, emergency, Security Command Center).

## 1. Assets

| Asset | Sensitivity | Where it lives |
|---|---|---|
| Partner identity private keys | Critical | Android Keystore (hardware-backed where available) |
| Pairing root keys / session keys | Critical | Encrypted KV (`StorageManager`, AES-256-GCM) |
| Journal entries, check-ins, voice/photo attachments | High | Encrypted KV; shared only by explicit user action |
| Audit ledger | High (integrity-critical) | Append-only hash chain + HMAC (Keystore audit key) |
| Location shares | High | Transmitted only per explicit event authorization; minimal retention |
| Session/permission state | Medium | Memory + encrypted KV |
| Companion desktop sessions | Medium | Local process memory (cookie+token), TTL expiry |

## 2. Trust boundaries

1. Phone ↔ phone (untrusted network, possibly hostile signaling relay).
2. Phone ↔ desktop companion (LAN/USB; authenticated bridge).
3. User ↔ own device (stolen/compromised device, curious partner, third-party apps).
4. App ↔ Android OS (permissions, keyguard, secure windows, accessibility).

## 3. Adversaries, attacks, mitigations

| # | Adversary / scenario | Attack | Mitigation | Verified by |
|---|---|---|---|---|
| 1 | Network attacker | Eavesdrop/tamper partner traffic | X3DH + Double Ratchet E2E; AES-GCM session envelopes; no raw media over untrusted backend (WebRTC SRTP peer-to-peer) | `X3DHTest`, `DoubleRatchetTest`, `PairingProtocolTest` |
| 2 | Network attacker | Replay of pairing/session messages | Nonces + monotonic counters + timestamp window; single-use pairing codes; HMAC over transcript | `PairingProtocolTest`, `SessionCredentialTest` |
| 3 | Malicious third party | Guess pairing code | 40-bit code, 5-min TTL, single-use, rate limiting (5/min, 20/h), lockout on failures; only SHA-256 of code stored | `PairingProtocolTest`, `RateLimiterTest` |
| 4 | Impersonation / MitM at pairing | Fake device pairs as partner | Transcript signed by Keystore identity keys; safety-number dual confirmation; declined confirmation aborts | `PairingProtocolTest` |
| 5 | Account takeover / stolen phone | Attacker uses existing pairing | Keystore keys non-exportable; unlock gate (existing `UnlockManager`/biometric) precedes vault; epoch revocation from either device; step-up auth for credential changes and mass revocation | `SessionCredentialTest`, `AuditLedgerTest` |
| 6 | Stolen device | Offline extraction of local DB | All Partner Connect state under `StorageManager` (AES-GCM at rest); no plaintext secrets; `android:allowBackup="false"` | Code review + existing storage tests |
| 7 | Compromised partner device | Re-pairing after revocation | Revocation deny-list of identity fingerprints; re-pair requires explicit local user action; attempts audited | `PairingProtocolTest` |
| 8 | Paired partner overreach | Partner accesses sensors without consent | Per-session, per-capability consent; granted≠active; global kill switches; persistent indicators; audit of every transition | `SessionPermissionTrackerTest`, SCC acceptance tests |
| 9 | Session hijacking | Steal/forge session credentials | Short-lived HKDF-derived credentials bound to epoch+sessionId; one-time action tokens; immediate invalidation on revoke/terminate | `SessionCredentialTest` |
| 10 | Abuse of accessibility | Hidden remote control | Service off by default; explicit informed activation; only during approved sessions; persistent notification; keyguard + `FLAG_SECURE` refusal; per-action audit; one-tap revocation | `SessionPermissionTrackerTest`, manual two-device steps |
| 11 | Audit tampering (either partner or external) | Edit/delete audit records | Append-only hash chain + Keystore HMAC; retention anchors; independent re-verification on companion; missing-sequence detection | `AuditLedgerTest`, companion SCC tests |
| 12 | Surveillance creep | Automatic monitoring/recording | No ambient listening, no background camera, no automatic daily tracking; sharing is opt-in per item; summary uses only explicitly shared data | `MomentsCoreTest`, code review |
| 13 | Companion/web attack (XSS, CSRF, session theft) | Steal desktop session | HttpOnly+SameSite=Strict cookie, per-session API token in DOM only (never localStorage), strict Origin validation, CSP headers, no secrets in URLs after bootstrap | companion validation tests |
| 14 | Unauthorized dashboard use | Someone opens the SCC | Launch-token bootstrap → session cookie; sensitive controls require re-authentication (step-up); active desktop sessions listed with remote logout | companion SCC tests |
| 15 | Notification leakage | Sensitive content on lock screen | Notification settings support (existing); Partner Connect notifications use generic text with hidden detail until unlocked | Code review |
| 16 | Deep links / exported components | External app triggers sensitive flows | All Partner Connect activities `exported="false"`; no implicit intents for sensitive actions; inputs validated | Manifest review |
| 17 | Emergency abuse | Spam/false emergency | Rate limiting; explicit TTL expiry (15 min); revocation; audit of every emergency event | `EmergencyFlowTest` |
| 18 | Location over-collection | Silent/inferred location | Location only with per-event authorization; labelled precise/approximate; no IP-based inference; sharing end is audited | `EmergencyFlowTest`, SCC location history |

## 4. Explicit non-goals (never implemented)

- Hidden or unrestricted remote access; lock-screen/banking-app bypass.
- Persistent background recording, ambient listening, covert camera.
- Inferring emotional state from face, voice, typing or usage patterns.
- Storing encryption keys in plaintext, secrets in source, or insecure crypto fallbacks.

## 5. Residual risks

- **Device compromise with user unlocked** (malware with runtime access): Keystore keys are
  still non-exportable, but in-memory session keys can be abused while unlocked — mitigated
  by short session TTLs, auto-lock (existing `AutoLockManager`) and epoch revocation.
- **Companion host compromise**: desktop mirror of the audit log could be deleted locally;
  the phone's copy remains authoritative and the hash chain detects divergence.
- **Two-device hardware behaviour** (WebRTC NAT traversal, MediaProjection, accessibility):
  implemented but only partially verifiable in CI — see `TWO_DEVICE_TESTING.md`.
