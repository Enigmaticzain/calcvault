# CalcVault Security Command Center

The Security Command Center (SCC) is the security monitoring and management system for
Partner Connect. Both partners have **independent, equal** access to their own security
information; neither can hide access events, disable the other's alerts or modify the
other's audit records.

## Surfaces

1. **Android app** — `SecurityCenterActivity` (Partner Connect → "Security Command Center"):
   ledger integrity status, security alerts, active sessions with terminate controls,
   trusted-device revocation, emergency controls (end all sessions, suspend Partner Connect,
   disable microphone/camera/screen-share/remote-input), access-event list with provenance
   tags, audit export (clipboard/JSON).
2. **Laptop/desktop** — `companion/web/scc.html` inside CalcVault Companion:
   a full investigation interface, **not** a scaled-down mobile view:
   - Security overview (counts, chain verification per device, PIN state)
   - Access ledger with filtering by date/time, device, permission (capability), event type,
     validation provenance and severity
   - Live monitoring: active sessions, connected devices, current permissions,
     failed-auth events, permission changes
   - Security alerts with severity, explanation, involved device and recommended action
   - Device management + desktop session management (list, remote logout, login history)
   - Incident investigation: interval-scoped timeline + summary that excludes unrelated data
   - Audit log export (JSON with verification report)
   - Settings: security PIN (step-up authentication)

## Access ledger semantics

Every sensitive access produces a **lifecycle**, never a single "granted" flag:

| Phase | Meaning |
|---|---|
| REQUESTED | A capability was requested for a session |
| GRANTED / DENIED | The user approved or refused |
| ACTIVE | The sensor/media pipeline is genuinely running |
| STOPPED | The pipeline stopped (permission may remain granted) |
| REVOKED | Explicit revocation at any point |

The UI and the ledger **never** display GRANTED as usage. Location events additionally
record precise/approximate and sharing-stop times. IP addresses are never presented as
GPS location.

## Provenance & verification

Each record is displayed with one of:

- **verified** — created locally by the security core and covered by the verified hash
  chain; on the desktop: chain linkage independently recomputed from the mirror.
- **client-reported** — accepted from the partner device/companion as reported (the
  starting anchor of a mirrored chain); contents carry the phone's own HMAC but cannot be
  independently proven by the desktop.
- **UNVERIFIED** — linkage broken, sequence gap or malformed; raised as a security alert.

The phone's ledger is hash-chained (`chainHash(n) = SHA-256(chainHash(n-1) ‖ canonical(n))`)
and HMAC-authenticated with a non-exportable Android Keystore key
(`KeystoreAuditMac`). Retention compaction writes `RETENTION_ANCHOR` records so deletion is
itself logged and the chain stays verifiable. We do **not** claim the log is tamper-proof;
we claim tamper **evidence**, independently checkable via exports and the desktop mirror.

## Authentication & session protection (desktop)

- Bootstrap: single-use launch token → HttpOnly, SameSite=Strict session cookie +
  per-session API token (delivered in the page DOM, **never** stored in browser
  localStorage). Origin validation on API calls.
- **Step-up re-authentication**: sensitive controls (session termination, mass revocation,
  credential rotation, PIN changes, remote desktop logout) require a single-use 2-minute
  token issued against the user's SCC security PIN (4–12 digits, salted SHA-256 at rest).
- Desktop sessions are listed with remote logout; every new desktop login raises a
  security alert ("New desktop session") with the source address.

## Emergency controls

Independent controls work even when the partner's device is offline:

- Terminate an active session / all sessions
- Disable camera, microphone, screen sharing, remote input (global capability switches —
  active usage is force-stopped immediately, not just future grants)
- Revoke a trusted device (epoch bump invalidates every session credential instantly)
- Revoke all active sessions
- Temporarily suspend Partner Connect
- Rotate credentials for a device

Controls issued from the desktop are queued as commands (`PENDING`) and delivered over the
encrypted phone bridge (`security.command` op) when the phone is connected; when offline,
they remain queued for delivery on reconnect. The phone executes them through
`PartnerConnectManager` and each execution is audited on the phone.

## Phone ↔ desktop synchronization

Over the existing encrypted companion bridge (X25519 session, sequence-replay protection):
- `security.sync` (desktop → phone): pulls audit events since `seq`, live sessions and
  suspension state; the desktop ingests them into its mirror and validates chain linkage.
- `security.command` (desktop → phone): delivers queued emergency controls.

Security metadata only crosses the bridge — never journal contents, recordings or media.

## Acceptance criteria status

| Criterion | Status |
|---|---|
| Both partners can inspect their own access history | Implemented (Android + desktop) |
| Every sensitive session produces auditable lifecycle events | Implemented (`SessionPermissionTracker` → audit) |
| Active sensor usage distinguishable from granted permission | Implemented & unit tested |
| Unauthorized access attempts generate security events | Implemented (PAIRING_FAILED, AUTH_FAILURE, DEVICE_RE_PAIR_ATTEMPT, malformed ingest alerts) |
| Device revocation invalidates existing authorization | Implemented & unit tested (epoch bump) |
| Session termination reflected in audit trail | Implemented & unit tested |
| Desktop dashboard displays synchronized security information | Implemented (`/api/scc/*`, sync op); verified via 17 automated tests |
| Audit integrity can be independently verified | Implemented (chain + HMAC; desktop recomputes linkage; export reports) |
| A compromised account cannot silently disable monitoring | Partially: audit is append-only and alerts are independent; a full local compromise of both Keystore and store can rewrite history — detected by offline/desktop copies |
| Security alerts tested against realistic attack scenarios | Automated tests: forged pairing signatures, replayed messages, revoked re-pairing, chain tampering, sequence gaps, step-up abuse |

Automated tests: `app/src/test/java/com/calcvault/partnerconnect/core/*` (JUnit) and
`companion/tests/run-scc-tests.js` (17 end-to-end tests against the real HTTP server).
