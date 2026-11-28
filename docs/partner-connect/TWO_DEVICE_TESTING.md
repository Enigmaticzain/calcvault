# Partner Connect — Two-Device Test Guide

Unit tests cover the protocol and ledger logic. The items below involve real Android
hardware and **must be verified on two physical devices** before release. Nothing on this
list is claimed as verified by CI alone.

## Setup

1. Install the same debug/release APK on both phones (Device A, Device B).
2. Unlock the vault on both (passphrase + biometric as configured).
3. Optional but recommended: run the CalcVault Companion on the same LAN and launch the
   Security Command Center from the printed secure URL.

## 1. Pairing (Phase 1)

| Step | Expected |
|---|---|
| A: Partner Connect → Trusted partner & pairing → "Create pairing offer" | QR + 8-character code shown |
| B: paste offer + code → "Accept partner's offer" | Reply message shown |
| Exchange messages (QR scan or copy/paste) until both show the same safety number | Safety numbers identical on both devices |
| Both tap "It matches" → "Complete pairing" | Both list the other as trusted; PAIRING_COMPLETED appears in both audit ledgers |
| Repeat with a *wrong* typed code | Identity MAC check fails; PAIRING_FAILED audited; no device added |
| One side taps "It does NOT match" | Pairing aborts; ABORTED state; nothing stored |
| Wait 5+ minutes before accepting an offer | offer_expired |
| Revoke device on A; try to pair again from B | Re-pair refused (revoked_identity) and audited; only explicit "clear revocation" on A allows re-pairing |

## 2. Shared moments (Phase 2)

| Step | Expected |
|---|---|
| A creates a private journal entry; runs sync | B does not see it; A's daily summary excludes it |
| A shares an entry + check-in ("Save & share"); sync | B sees exactly those items after `importSharedItems` |
| A marks a message as emotionally important | B can respond without reply pressure; timeline shows both |
| Check daily summary on both | Contains only explicitly shared items; no inferred mood |

## 3. Live audio/video (Phase 3)

| Step | Expected |
|---|---|
| A starts voice conversation (explicit permission dialog) | Call connects via existing CallActivity; PERMISSION_GRANTED + SENSOR_ACTIVE (microphone) in ledger |
| During call, check Security Command Center | Session listed; microphone shown ACTIVE (not merely granted) |
| End call | SENSOR_STOPPED + SESSION_ENDED; notification indicator disappears |
| Deny the camera permission | Session fails cleanly; PERMISSION_DENIED audited; no hidden retry |
| Kill the app process mid-call | On restart: SESSION_ENDED(reason=APP_TERMINATED) or TIMEOUT recorded; no zombie sessions |

## 4. Screen sharing & remote assistance (Phase 4)

| Step | Expected |
|---|---|
| A: "Share my screen" | Android MediaProjection consent required; a sharing indicator + notification is visible while sharing |
| Stop sharing / terminate from Security Center | Sharing ends immediately; SENSOR_STOPPED + SESSION_TERMINATED audited |
| Enable "Partner Assist" in accessibility settings | Service shows as enabled; notification states input is **disarmed** |
| Arm remote input during an approved session | Tap injection works while armed and unlocked |
| Press power to lock the screen | Any injected action is refused ("device_locked") and audited |
| Disarm (button or notification) | All remote input stops instantly |
| Revoke the partner device mid-session | Session terminated; remote input auto-disarms |

## 5. Emergency & availability (Phase 5)

| Step | Expected |
|---|---|
| A taps emergency assistance with message only | B notified; EMERGENCY_REQUESTED audited; no location transmitted |
| A includes location (approximate) | LOCATION_SHARED (precise=false) in ledger; B's request shows approximate label |
| A revokes the request | EMERGENCY_REVOKED + LOCATION_SHARING_STOPPED; B sees retraction |
| Wait past TTL (15 min) | Request auto-expires; EMERGENCY_EXPIRED |
| Rapid-fire the emergency button | Rate limited after 3; RATE_LIMITED audited |

## 6. Security Command Center (Phase 6)

| Step | Expected |
|---|---|
| Open SCC on desktop; enter launch URL | "New desktop session" alert on Android SCC |
| Trigger a failed pairing on a phone | Alert appears on both surfaces |
| Tamper with one audit record on the phone (debug build) | Desktop mirror shows UNVERIFIED + chain-inconsistency alert; phone verify() fails at that seq |
| Terminate a session from the desktop (with PIN step-up) | Phone session ends; command DELIVERED/acked; both ledgers record it |
| Revoke device from desktop while phone B is offline | Command stays PENDING; executes when B reconnects (documented offline behaviour) |
| Set PIN; attempt sensitive control with wrong PIN | step_up_required / invalid_pin; no action executed |
| Export ledger from desktop | JSON includes verification report and provenance per event |

## 7. Resilience

| Step | Expected |
|---|---|
| Turn off Wi-Fi mid-session; reconnect | Session recovers or ends cleanly with NETWORK_LOST; no duplicated audit seqs |
| Companion not running | All phone features work standalone; sync buttons report bridge unavailable |
| Reboot both phones | Pairing persists (encrypted store); active sessions do NOT persist (by design) |

Record results (device models, Android versions, screenshots) and attach to the release
checklist. Any deviation is a release blocker unless documented in `FEATURE_STATUS.md`.
