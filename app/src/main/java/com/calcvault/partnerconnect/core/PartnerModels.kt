package com.calcvault.partnerconnect.core

/**
 * PartnerModels
 *
 * Shared domain types for CalcVault Partner Connect.
 * Pure JVM — no Android dependencies.
 */

// ── Availability (Trusted Availability Mode) ─────────────────────────────────

enum class AvailabilityStatus(val label: String, val description: String) {
    AVAILABLE("Available for conversation", "Happy to talk right now."),
    BUSY("Busy", "Occupied, will reply later."),
    RESTING("Resting", "Taking a break or sleeping."),
    NEED_SPACE("Need some personal space", "Please give me a little time."),
    APPRECIATE_SUPPORT("Would appreciate support", "It would help to hear from you."),
    DIFFICULT_DAY("Having a difficult day", "Today is hard; kindness appreciated.")
}

// ── Emotional check-ins ──────────────────────────────────────────────────────

enum class CheckInMood(val label: String) {
    HAPPY("Happy"),
    CALM("Peaceful"),
    STRESSED("Stressed"),
    TIRED("Tired"),
    UPSET("Upset"),
    CONFUSED("Confused"),
    ANXIOUS("Anxious"),
    GRATEFUL("Grateful"),
    CUSTOM("Custom")
}

enum class NeedType(val label: String) {
    NONE("Not specified"),
    CONVERSATION("Would like to talk"),
    REASSURANCE("Would like reassurance"),
    SPACE("Would like space"),
    SUPPORT("Would like help/support")
}

enum class Visibility {
    PRIVATE,
    SHARED
}

// ── Live session permissions ─────────────────────────────────────────────────

enum class SensitiveCapability(val label: String) {
    MICROPHONE("Microphone"),
    CAMERA("Camera"),
    SCREEN_SHARE("Screen sharing"),
    REMOTE_INPUT("Remote assistance input"),
    LOCATION("Location")
}

/**
 * Lifecycle of one permission on one session.
 *
 * GRANTED and ACTIVE are deliberately distinct: a permission that has been
 * approved but whose sensor is not currently running must never be displayed
 * or logged as actively used.
 */
enum class PermissionPhase {
    REQUESTED,
    GRANTED,
    DENIED,
    ACTIVE,
    STOPPED,
    REVOKED
}

enum class LiveSessionType(val label: String) {
    AUDIO("Live voice"),
    VIDEO("Live video"),
    SCREEN_SHARE("Screen sharing"),
    REMOTE_ASSIST("Remote assistance"),
    EMERGENCY("Emergency support")
}

enum class SessionEndReason {
    NORMAL,
    LOCAL_HANGUP,
    REMOTE_HANGUP,
    PERMISSION_REVOKED,
    DEVICE_REVOKED,
    TIMEOUT,
    NETWORK_LOST,
    APP_TERMINATED,
    SECURITY_TERMINATION
}

// ── Trusted devices ──────────────────────────────────────────────────────────

enum class DeviceTrustState {
    ACTIVE,
    REVOKED
}

data class TrustedDevice(
    val deviceId: String,
    val displayName: String,
    val identityKeyFingerprint: String,
    val pairedAt: Long,
    val lastSeenAt: Long = pairedAt,
    val state: DeviceTrustState = DeviceTrustState.ACTIVE,
    val trustEpoch: Long = 1L,
    val revokedAt: Long? = null
)

// ── Audit ledger ─────────────────────────────────────────────────────────────

enum class AuditEventType(val label: String) {
    PAIRING_REQUESTED("Pairing requested"),
    PAIRING_APPROVED("Pairing approved"),
    PAIRING_DECLINED("Pairing declined"),
    PAIRING_COMPLETED("Pairing completed"),
    PAIRING_FAILED("Pairing failed"),
    DEVICE_REVOKED("Device revoked"),
    DEVICE_RE_PAIR_ATTEMPT("Re-pair attempt by revoked device"),
    SESSION_STARTED("Session started"),
    SESSION_ENDED("Session ended"),
    SESSION_TERMINATED("Session terminated"),
    PERMISSION_REQUESTED("Permission requested"),
    PERMISSION_GRANTED("Permission granted"),
    PERMISSION_DENIED("Permission denied"),
    SENSOR_ACTIVE("Sensor started"),
    SENSOR_STOPPED("Sensor stopped"),
    PERMISSION_REVOKED("Permission revoked"),
    LOCATION_SHARED("Location shared"),
    LOCATION_SHARING_STOPPED("Location sharing stopped"),
    EMERGENCY_REQUESTED("Emergency assistance requested"),
    EMERGENCY_REVOKED("Emergency assistance revoked"),
    EMERGENCY_EXPIRED("Emergency assistance expired"),
    AUTH_FAILURE("Authentication failure"),
    RATE_LIMITED("Rate limit applied"),
    CREDENTIAL_ROTATED("Credentials rotated"),
    SECURITY_ALERT("Security alert"),
    RETENTION_ANCHOR("Audit retention anchor"),
    SUSPEND_TOGGLED("Partner Connect suspended"),
    DESKTOP_LOGIN("Desktop session login"),
    DESKTOP_LOGOUT("Desktop session logout"),
    EXPORT_PERFORMED("Audit export performed"),
    CUSTOM("Custom security event")
}

/**
 * Provenance of an audit record, surfaced distinctly in the Security
 * Command Center:
 *  - VERIFIED: created by this device's security core and covered by the
 *    locally verified hash chain.
 *  - CLIENT_REPORTED: received from a partner device or companion and
 *    validated at ingest (signature/chain checked) but not created locally.
 *  - UNVERIFIED: could not be independently validated.
 */
enum class AuditSource {
    VERIFIED,
    CLIENT_REPORTED,
    UNVERIFIED
}

data class AuditEvent(
    val seq: Long,
    val timestamp: Long,
    val type: AuditEventType,
    val actorDeviceId: String,
    val targetDeviceId: String = "",
    val sessionId: String = "",
    val capability: SensitiveCapability? = null,
    val phase: PermissionPhase? = null,
    val source: AuditSource = AuditSource.VERIFIED,
    val detail: Map<String, String> = emptyMap(),
    val prevHash: String = "",
    val integrityMac: String = ""
)

data class AuditVerificationReport(
    val ok: Boolean,
    val eventCount: Long,
    val firstBrokenSeq: Long? = null,
    val missingSeqs: List<Long> = emptyList(),
    val reason: String = ""
)

// ── Daily moments (journal / check-ins / context marks) ──────────────────────

data class JournalEntry(
    val id: String,
    val authorDeviceId: String,
    val body: String,
    val attachmentKeys: List<String> = emptyList(),
    val visibility: Visibility = Visibility.PRIVATE,
    val createdAt: Long,
    val updatedAt: Long = createdAt,
    val sharedAt: Long? = null
)

data class CheckIn(
    val id: String,
    val authorDeviceId: String,
    val mood: CheckInMood,
    val customText: String = "",
    val need: NeedType = NeedType.NONE,
    val visibility: Visibility = Visibility.PRIVATE,
    val createdAt: Long
)

/**
 * A mark on a message or event that says "this mattered emotionally",
 * optionally explaining why it hurt, for the partner to read without pressure.
 */
data class ContextMark(
    val id: String,
    val authorDeviceId: String,
    val relatedText: String,
    val explanation: String = "",
    val visibility: Visibility = Visibility.SHARED,
    val createdAt: Long,
    val partnerResponse: String? = null,
    val resolvedAt: Long? = null
)

data class DailyMomentSummary(
    val dayStart: Long,
    val sharedJournalCount: Int,
    val sharedCheckInCount: Int,
    val contextMarkCount: Int,
    val availability: AvailabilityStatus?,
    val lines: List<String>
)

// ── Emergency assistance ─────────────────────────────────────────────────────

enum class EmergencyStatus {
    ACTIVE,
    ACKNOWLEDGED,
    REVOKED,
    EXPIRED
}

data class EmergencyRequest(
    val id: String,
    val requesterDeviceId: String,
    val message: String,
    val includesLocation: Boolean,
    val locationText: String? = null,
    val locationPrecise: Boolean = false,
    val createdAt: Long,
    val expiresAt: Long,
    val status: EmergencyStatus = EmergencyStatus.ACTIVE
)
