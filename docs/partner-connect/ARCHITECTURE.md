# CalcVault Partner Connect — Architecture Decision Record (ADR-001)

Status: **Accepted** · Branch: `arena/54afc0a1-calcvault` · Date: 2026-11-28

## 1. Context

CalcVault is a calculator-disguised privacy vault (Kotlin, minSdk 26, targetSdk 35) with an
existing, working security stack:

| Existing asset | Location | Reused for Partner Connect |
|---|---|---|
| Android Keystore identity (EC P-256), fingerprints | `crypto/E2EKeyManager.kt` | Partner device identity |
| X3DH + Double Ratchet + persisted ratchet state | `crypto/ratchet/*` | Partner message E2E encryption |
| Encrypted KV storage (AES-GCM at rest) | `storage/provider/StorageManager.kt` | All Partner Connect persistence |
| Constant-time compare, HMAC, HKDF helpers | `utils/CryptoUtils.kt` | Protocol primitives |
| X25519 session crypto, sequence-based replay defence | `companion/CompanionSessionCrypto.kt` | Pattern reference for session ciphers |
| Signaling + WebRTC call engine, foreground call service | `call/*`, `network/*`, `network/webrtc` | Live audio/video assistance |
| MediaProjection screen share | `ui/settings/ScreenShareEngine.kt` | Screen-sharing assistance |
| Desktop companion (Node/Express/WS, token+cookie auth) | `companion/` | Security Command Center desktop UI |
| JUnit4 unit tests | `app/src/test/java/com/calcvault/*` | New protocol/ledger tests |
| CI (ktlint, assembleDebug, unit tests) | `.github/workflows/build-and-test.yml` | Verification path |

## 2. Decision summary

Partner Connect is implemented **inside** the existing app as a new package
`com.calcvault.partnerconnect`, split into:

1. **`core/` — pure-JVM protocol and state machines** (no `android.*` imports):
   pairing protocol, trusted-device registry, session credentials, permission lifecycle,
   audit ledger, journal/check-in/availability/emergency domain logic. Pure JVM keeps the
   security-critical logic unit-testable and reusable.
2. **`security/` — Android adapters**: StorageManager-backed persistence, Keystore-backed
   audit signing, accessibility-based permitted remote assistance, notification indicators.
3. **`ui/` — screens** built in the existing programmatic style (like `MoodActivity`), themed
   with `GlassUi`/`ThemeApplicator`.

The desktop **CalcVault Security Command Center** is a new surface in the existing companion
app (`companion/src/services/scc-service.js`, `companion/web/scc.html`), protected by the
companion's existing session cookie + per-session API token + origin validation, with step-up
re-authentication for sensitive controls.

## 3. Key architecture decisions

### ADR-001.1 — Pairing: signed ephemeral exchange + explicit dual approval
- Pairing code: 8 chars from a 32-symbol unambiguous alphabet (40 bits), TTL 5 minutes,
  single use, attempt rate limiting, SHA-256 stored (never the code itself).
- Both sides generate ephemeral ECDH (P-256) keys; the shared secret binds the transcript.
- Long-term identities (Android Keystore EC keys) **sign the full transcript**; both devices
  verify the other's signature → cryptographic device identity verification.
- A **safety number** (SHA-256 over both identity keys, sorted) is displayed on both devices
  and **both users must independently confirm** it. Either side declining aborts and wipes
  ephemeral material. This is the "mutual approval" gate.
- Revoked identity fingerprints are kept in a local deny-list; a revoked device cannot
  silently re-pair — re-pairing requires the local user to explicitly clear the deny-list,
  and any attempt is audited.

### ADR-001.2 — Session security: epoch-based revocation + short-lived credentials
- Each trusted device has a monotonically increasing **trust epoch**. Revocation bumps the
  epoch and invalidates every derived session credential immediately.
- Session keys derive via HKDF(pairingRoot, epoch, sessionId) and expire (default 1 h).
- Every authenticated message carries (sessionId, monotonic counter, timestamp) and is
  rejected on replay or on counter regression. Sensitive actions additionally require a
  one-time action token bound to (sessionId, action, expiry).

### ADR-001.3 — Audit ledger: hash-chained append-only log with HMAC + independent verification
- Events are append-only records: `{seq, ts, type, actor, target, session, permission,
  phase, source, detail, prevHash}` where `prevHash = SHA-256(prevHash ‖ canonical(core))`
  and each record carries `HMAC-SHA-256(auditKey, core ‖ prevHash)`.
- The audit key lives in the Android Keystore (or a test-injected key). **Encryption alone is
  not claimed to make logs tamper-proof** — tamper evidence comes from the hash chain + HMAC,
  verified by `AuditLedger.verify()` and independently by the desktop companion.
- Retention compaction writes a `RETENTION_ANCHOR` record (hash of last removed event +
  count) so the chain remains verifiable and deletion is itself logged.
- Events carry a `source` classification: `VERIFIED` (locally created and chain-checked),
  `CLIENT_REPORTED` (received from partner/companion and chain-checked at ingest),
  `UNVERIFIED` (could not be independently validated) — surfaced distinctly in the
  Security Command Center.

### ADR-001.4 — Permission lifecycle: granted ≠ active
- `SessionPermissionTracker` models every sensitive capability
  (MIC, CAMERA, SCREEN_SHARE, REMOTE_INPUT, LOCATION) through explicit phases:
  `REQUESTED → GRANTED/DENIED → ACTIVE → STOPPED → REVOKED`.
- UI and audit must only show **ACTIVE** while the sensor/media pipeline is actually running.
  Granting a permission never displays as usage.

### ADR-001.5 — Remote assistance: explicit, session-bound AccessibilityService
- Android does not permit one app to inject input into other apps outside an
  AccessibilityService. The compliant path is an AccessibilityService that is **off by
  default**, enabled only by the user in system settings after an in-app informed-consent
  screen, usable only while an approved assistance session is active, with a persistent
  notification, one-tap revocation, keyguard/secure-window refusal, and audit events for
  every injected action. No lock-screen or banking-app bypass is possible or attempted.

### ADR-001.6 — Desktop Security Command Center in the existing companion
- No new backend: the companion is local-first (LAN/USB), already has authenticated
  sessions (cookie + API token + origin checks) and a phone bridge (WebSocket, encrypted
  session). The SCC reuses that transport and auth.
- Server-side validation: the companion re-computes the audit hash chain over the events it
  receives; events matching its copy are marked `VERIFIED` at the desktop, otherwise
  `CLIENT_REPORTED`/`UNVERIFIED`. This satisfies "server-side validation of sensitive
  events" within a self-hosted, free, local-first architecture.

## 4. Data & trust boundaries

```
┌─────────────┐   X3DH/DR + signed pairing    ┌─────────────┐
│ Partner A   │◄─────────────────────────────►│ Partner B   │
│ (Android)   │   E2E encrypted envelopes     │ (Android)   │
└──────┬──────┘                                └──────┬──────┘
       │ CompanionBridge (X25519 session,            │
       │ pairing code, encrypted WS)                 │
┌──────▼──────────────────────────────────────────────▼──────┐
│ Desktop Companion — Security Command Center (local only)   │
│  · audit mirror + chain verification · live session panel  │
│  · emergency controls · export · incident investigation    │
└─────────────────────────────────────────────────────────────┘
```

- Private journal/voice/photo contents are never sent to the companion — only security
  metadata (who/what/when/which permission) as required by the access-ledger spec.
- Location is captured only after explicit per-event authorization and is labelled
  precise/approximate; never inferred from IP.

## 5. Alternatives considered

- **Cloud backend for pairing/relay** — rejected for v1: costs, trust, and the product's
  local-first privacy promise. Signaling remains the existing user-configured endpoint or
  the LAN companion; all sensitive payloads are E2E-encrypted regardless.
- **Replacing the existing X3DH/DoubleRatchet stack** — rejected: it is working, tested
  (`X3DHTest`, `DoubleRatchetTest`) and appropriate. Partner Connect composes it.
- **Simulated/in-app "remote control" without AccessibilityService** — rejected as fake
  functionality; the accessibility path (ADR-001.5) is the only real one.

## 6. Consequences

- All security-critical Partner Connect logic is pure JVM → unit tested without an emulator.
- Hardware-dependent behaviour (MediaProjection, AccessibilityService, two-device pairing)
  is implemented but verified only partially in CI; two-device verification steps are
  documented in `TWO_DEVICE_TESTING.md`.
- The companion becomes security-critical; it is protected by session auth + step-up
  re-auth for sensitive actions, and both partners' data remain isolated per device.
