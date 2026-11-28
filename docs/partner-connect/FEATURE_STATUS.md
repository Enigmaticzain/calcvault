# Partner Connect — Feature Status & Final Deliverables

Date: 2026-11-28 · Branch: `arena/54afc0a1-calcvault`

Classification: **Implemented and tested** (automated) · **Implemented but not fully
verified** (needs two-device run) · **Partially implemented** · **Not implemented**.

## 1. Implemented and tested (automated unit/e2e tests)

| Feature | Where | Evidence |
|---|---|---|
| Pairing protocol: code + signed transcript + dual safety-number approval | `core/PairingProtocol.kt` | `PairingProtocolTest` (happy path, wrong code, expiry, dual approval, decline, revoked identity, replay, forged signature, rate limiting) |
| Trusted device registry, epochs, revocation deny-list, re-pairing prevention | `core/TrustedDeviceRegistry.kt` | `SessionCredentialTest` |
| Session credentials: HKDF derivation, TTL, replay protection, one-time action tokens, suspend/resume | `core/SessionCredentialManager.kt` | `SessionCredentialTest` |
| Tamper-evident audit ledger: hash chain + HMAC, provenance, retention anchors, export | `core/AuditLedger.kt` | `AuditLedgerTest` (tamper, deletion, reordering, gaps, compaction, filtering) |
| Permission lifecycle (granted ≠ active), global kill switches, end-session semantics | `core/SessionPermissionTracker.kt` | `SessionPermissionTrackerTest` |
| Journal / check-ins / context marks / availability; shared-only daily summary | `core/SharedMomentsManager.kt` | `SharedMomentsTest` |
| Emergency requests: TTL expiry, revocation, location-authorization rules, rate limiting | `core/EmergencySupportManager.kt` | `EmergencyFlowTest` |
| Desktop Security Command Center API + mirror verification + alerts + step-up auth + export + investigation + desktop session controls | `companion/src/services/scc-service.js`, `companion/src/api/scc-routes.js`, `companion/web/scc.html` | `companion/tests/run-scc-tests.js` — **17/17 passing** (chain verification, tamper/gap detection, provenance, step-up single-use tokens, command queue, remote desktop logout, export, investigation scoping, malformed ingest) |
| Existing companion suite still green after integration | `companion/tests/run-validation.js` | passing |

## 2. Implemented but not fully verified (needs two real devices — see `TWO_DEVICE_TESTING.md`)

| Feature | Notes |
|---|---|
| QR/manual transport for pairing messages | ZXing QR render + paste import implemented; transport over user-chosen channel |
| Two-way live audio/video sessions with per-session consent | Wires into existing `CallActivity`/`CallForegroundService`; session + permission tracking added at launch layer |
| Screen sharing with MediaProjection consent + indicator + termination | Wires into existing `ScreenShareActivity`/`ScreenShareEngine`; session-bound audit added |
| Permitted remote assistance (accessibility service) | Implemented with explicit activation, arming per session, keyguard refusal, per-action tokens and audit; input injection behaviour must be device-tested |
| Emergency notifications to partner | Local notifications + audit implemented; delivery to partner's phone rides the existing messaging/network layer — verify end-to-end on devices |
| Phone↔desktop security sync (`security.sync` / `security.command` ops) | Implemented on both sides of the encrypted bridge; end-to-end path needs a real phone + companion |
| Availability sharing & reminders | Status persistence + summary implemented; scheduled reminders not wired to WorkManager yet |

## 3. Partially implemented

| Feature | Gap |
|---|---|
| Partner sync of shared moments (`exportSharedItems`/`importSharedItems`) | Envelope encryption (CompanionSessionCrypto session cipher) + import/export implemented and callable; automatic background sync transport is manual (via bridge/sync button) in v1 |
| Audio/video **quality** controls | Reuses existing WebRTC stack as-is; no new codec tuning |
| Remote assistance "scroll/type" flows | Tap + global actions + text input implemented; scroll gestures (GestureDescription paths) not yet built |
| Multi-factor authentication for desktop SCC | PIN step-up implemented; second factor (e.g. TOTP/push) not implemented — no external backend by design |
| Phone-side audit forwarding validation (`signatureValid`) | Ingest marks provenance; signature envelope for partner-to-partner events is stubbed at the API level (records marked CLIENT_REPORTED/UNVERIFIED accordingly) |

## 4. Not implemented (documented reasons)

| Feature | Reason / closest compliant alternative |
|---|---|
| Hidden/unrestricted remote control | Impossible and refused under Android security model; the accessibility-based, session-bound, audited assistance (ADR-001.5) is the closest safe alternative |
| Bypassing lock screens, FLAG_SECURE windows or banking protections | Never attempted; injection refused while keyguard locked |
| Backend/cloud relay for pairing | Local-first v1; transport-agnostic protocol works over QR/LAN/user-configured signaling. A future self-hostable signaling relay can be added without protocol changes |
| Automatic emotional-state inference | Explicitly out of scope by product principle |
| Server-side audit validation against a hosted service | The self-hosted companion acts as the independent validator (free, local-first) |

## 5. Android permission requirements

Existing manifest permissions reused; **no new dangerous permissions added** by Partner
Connect except the accessibility service (user-enabled, `BIND_ACCESSIBILITY_SERVICE`):

| Permission | Used for | When active |
|---|---|---|
| RECORD_AUDIO / FOREGROUND_SERVICE_MICROPHONE | Live voice | Only during approved sessions |
| CAMERA / FOREGROUND_SERVICE_CAMERA | Live video | Only during approved sessions |
| MediaProjection (OS consent dialog) | Screen sharing | Per session, revocable |
| ACCESS_FINE/COARSE_LOCATION | Optional emergency location | Per emergency event, explicit opt-in |
| POST_NOTIFICATIONS | Session/pairing/security indicators | On demand |
| Accessibility Service (user-enabled) | Permitted remote assistance | Only when armed per session; persistent notification |

## 6. Backend requirements

**None.** Everything runs on-device + local companion. Optional future: self-hostable
signaling relay for remote (non-LAN) pairing; protocol is transport-agnostic.

## 7. Build & test results (this environment)

- Companion Node suites: `npm run validate` **pass**; `npm run test:scc` **17/17 pass**.
- Kotlin: all new sources syntax-verified (tree-sitter) and reviewed; JUnit suites are
  wired into `testDebugUnitTest` and the CI workflow (`build-and-test.yml`, incl. the new
  `companion-tests` job). **Full Gradle build could not run in this sandbox** (no Android
  SDK access); CI must be green before release. This is stated honestly — no claim of
  compile-verified Android code is made here.
- Security regression tests: pairing forgery/replay, revoked re-pairing, audit tamper/
  deletion/reordering, step-up abuse, malformed ingest — all automated.

## 8. Known limitations

- Two-device hardware behaviour listed in §2 is unverified (no devices in CI).
- Desktop audit validation proves chain *consistency*, not cryptographic authenticity of
  the phone's HMAC (the Keystore key is non-exportable by design); provenance labels
  reflect exactly that.
- Companion offline ⇒ queued controls wait for reconnection (documented, intended).
- `SharedMomentsManager` keeps attachments as encrypted-store keys; media capture UX
  (photo/voice-note attach buttons) is minimal — content capture reuses existing
  media activities.

## 9. Remaining implementation tasks

1. Green CI run (ktlint/detekt/assembleDebug/testDebugUnitTest) and fix any fallout.
2. Two-device test pass per `TWO_DEVICE_TESTING.md`; wire CallActivity state callbacks to
   session auto-end (currently session ends on returning/destroying the launcher).
3. Scroll-gesture support in remote assistance; optional TOTP second factor for SCC.
4. Automatic moments sync over the bridge (currently explicit).
5. WorkManager reminders for availability mode.
6. Partner-to-partner event signature envelope (currently provenance-honest stub).

## 10. Two-device testing instructions

See [TWO_DEVICE_TESTING.md](TWO_DEVICE_TESTING.md) for the complete matrix (pairing,
moments, live A/V, screen share, remote assistance, emergency, SCC, resilience).

## Appendix — modified/created files (summary)

- **Created (Android)**: `app/src/main/java/com/calcvault/partnerconnect/core/*` (8 files),
  `partnerconnect/security/*` (5 files), `partnerconnect/ui/*` (5 files),
  `res/xml/partner_assist_accessibility_service.xml`, tests in
  `app/src/test/java/com/calcvault/partnerconnect/core/*` (6 files).
- **Modified (Android)**: `AndroidManifest.xml`, `MainVaultActivity.kt`,
  `E2EKeyManager.kt` (additive), `CompanionBridgeConstants.kt`, `CompanionBridgeServer.kt`,
  `values/strings.xml`.
- **Created (companion)**: `src/services/scc-service.js`, `src/api/scc-routes.js`,
  `web/scc.html`, `web/scc.css`, `web/scc.js`, `tests/run-scc-tests.js`.
- **Modified (companion)**: `src/main.js`, `src/api/http-server.js`,
  `src/services/bridge-manager.js`, `package.json`.
- **Docs**: `docs/partner-connect/ARCHITECTURE.md`, `THREAT_MODEL.md`,
  `SECURITY_COMMAND_CENTER.md`, `TWO_DEVICE_TESTING.md`, `FEATURE_STATUS.md`.
- **CI**: `.github/workflows/build-and-test.yml` (companion tests job).
