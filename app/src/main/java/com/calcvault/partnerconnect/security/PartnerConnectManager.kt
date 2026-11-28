package com.calcvault.partnerconnect.security

import android.content.Context
import com.calcvault.companion.CompanionSessionCrypto
import com.calcvault.crypto.E2EKeyManager
import com.calcvault.partnerconnect.core.AuditEvent
import com.calcvault.partnerconnect.core.AuditEventType
import com.calcvault.partnerconnect.core.AuditLedger
import com.calcvault.partnerconnect.core.CheckIn
import com.calcvault.partnerconnect.core.ContextMark
import com.calcvault.partnerconnect.core.EmergencyRequest
import com.calcvault.partnerconnect.core.EmergencySupportManager
import com.calcvault.partnerconnect.core.JournalEntry
import com.calcvault.partnerconnect.core.LiveSessionType
import com.calcvault.partnerconnect.core.PairingException
import com.calcvault.partnerconnect.core.PairingIdentity
import com.calcvault.partnerconnect.core.PairingProtocol
import com.calcvault.partnerconnect.core.PairingResult
import com.calcvault.partnerconnect.core.PartnerKeyStore
import com.calcvault.partnerconnect.core.PartnerStore
import com.calcvault.partnerconnect.core.PermissionPhase
import com.calcvault.partnerconnect.core.SensitiveCapability
import com.calcvault.partnerconnect.core.SessionCredentialManager
import com.calcvault.partnerconnect.core.SessionEndReason
import com.calcvault.partnerconnect.core.SharedMomentsManager
import com.calcvault.partnerconnect.core.TrustedDevice
import com.calcvault.partnerconnect.core.TrustedDeviceRegistry
import java.security.PublicKey

data class SecurityAlert(
    val id: String,
    val severity: Int,
    val title: String,
    val message: String,
    val actionHint: String,
    val timestamp: Long,
    val relatedDeviceId: String = "",
    val relatedSessionId: String = ""
)

data class PendingPairing(
    val role: PairingProtocol.Role,
    val offerOrResponse: String,
    val pairingCode: String,
    val safetyNumber: String? = null
)

/**
 * PartnerConnectManager
 *
 * Android orchestrator for CalcVault Partner Connect. Wires the pure-JVM core
 * (pairing, trusted devices, sessions, permissions, moments, emergency, audit)
 * to Android services: Keystore identity (via [E2EKeyManager]), encrypted
 * storage ([StoragePartnerStore]), notifications and the desktop companion
 * bridge.
 *
 * Every sensitive transition is recorded in the tamper-evident [ledger].
 */
class PartnerConnectManager private constructor(context: Context) {

    companion object {
        @Volatile
        private var instance: PartnerConnectManager? = null

        fun getInstance(context: Context): PartnerConnectManager =
            instance ?: synchronized(this) {
                instance ?: PartnerConnectManager(context.applicationContext).also { instance = it }
            }
    }

    private val appContext: Context = context

    val store: PartnerStore = StoragePartnerStore()
    val devices = TrustedDeviceRegistry(store)
    val keyStore = PartnerKeyStore(store)
    val sessions = SessionCredentialManager(devices, keyStore)
    val ledger = AuditLedger(
        store = store,
        macProvider = KeystoreAuditMac(),
        localDeviceId = localDeviceId()
    )
    val permissions = com.calcvault.partnerconnect.core.SessionPermissionTracker()
    val moments = SharedMomentsManager(store, localDeviceId())
    val emergency = EmergencySupportManager(store, localDeviceId())

    private var activePairing: PairingProtocol? = null

    init {
        runCatching { E2EKeyManager.getInstance().generateIdentityKeypair() }
        permissions.addListener { event ->
            val phaseToType = when (event.phase) {
                PermissionPhase.REQUESTED -> AuditEventType.PERMISSION_REQUESTED
                PermissionPhase.GRANTED -> AuditEventType.PERMISSION_GRANTED
                PermissionPhase.DENIED -> AuditEventType.PERMISSION_DENIED
                PermissionPhase.ACTIVE -> AuditEventType.SENSOR_ACTIVE
                PermissionPhase.STOPPED -> AuditEventType.SENSOR_STOPPED
                PermissionPhase.REVOKED -> AuditEventType.PERMISSION_REVOKED
            }
            ledger.record(
                type = phaseToType,
                sessionId = event.sessionId,
                capability = event.capability,
                phase = event.phase,
                detail = mapOf("reason" to event.reason)
            )
            PartnerConnectNotifications.getInstance(appContext)
                .notifyPermissionChange(event.capability.label, event.phase.name)
        }
    }

    // ── Identity ────────────────────────────────────────────────────────────

    fun localDeviceId(): String = runCatching {
        E2EKeyManager.getInstance().getDeviceId()
    }.getOrElse { "local-device" }

    private fun pairingIdentity(): PairingIdentity {
        val e2e = E2EKeyManager.getInstance()
        e2e.generateIdentityKeypair()
        return object : PairingIdentity {
            override val deviceId: String get() = e2e.getDeviceId()
            override val publicKey: PublicKey get() = e2e.identityPublicKey()
            override fun sign(data: ByteArray): ByteArray = e2e.signWithIdentity(data)
        }
    }

    // ── Pairing ─────────────────────────────────────────────────────────────

    /** Initiator: create a pairing offer and code to show the partner. */
    fun beginPairing(): PendingPairing {
        val protocol = PairingProtocol(
            identity = pairingIdentity(),
            role = PairingProtocol.Role.INITIATOR,
            isRevoked = { fp -> devices.isRevoked(fp) }
        )
        val offer = protocol.createOffer()
        activePairing = protocol
        ledger.record(AuditEventType.PAIRING_REQUESTED, detail = mapOf("role" to "initiator"))
        return PendingPairing(protocol.role, offer, protocol.currentCode())
    }

    /** Responder: accept an offer typed/scanned from the partner. */
    fun acceptPairingOffer(offerJson: String, typedCode: String): PendingPairing {
        val protocol = PairingProtocol(
            identity = pairingIdentity(),
            role = PairingProtocol.Role.RESPONDER,
            isRevoked = { fp -> devices.isRevoked(fp) }
        )
        val response = try {
            protocol.acceptOffer(offerJson, typedCode)
        } catch (e: PairingException) {
            ledger.record(
                AuditEventType.PAIRING_FAILED,
                detail = mapOf("reason" to e.reason, "role" to "responder")
            )
            throw e
        }
        activePairing = protocol
        ledger.record(AuditEventType.PAIRING_REQUESTED, detail = mapOf("role" to "responder"))
        return PendingPairing(protocol.role, response, typedCode)
    }

    /**
     * Drive one protocol step with an incoming partner message.
     * Returns the reply message to send back, or null when no reply is due.
     */
    fun advancePairing(incoming: String): String? {
        val protocol = activePairing
            ?: throw IllegalStateException("no_active_pairing")
        return try {
            val reply = when (protocol.state) {
                PairingProtocol.State.OFFER_CREATED -> protocol.processResponse(incoming)
                PairingProtocol.State.OFFER_ACCEPTED -> protocol.processIdentity(incoming)
                PairingProtocol.State.KEY_EXCHANGED -> {
                    protocol.processIdentityAck(incoming)
                    null
                }
                PairingProtocol.State.IDENTITIES_VERIFIED,
                PairingProtocol.State.LOCAL_CONFIRMED,
                PairingProtocol.State.PARTNER_CONFIRMED -> {
                    protocol.processConfirmation(incoming)
                    null
                }
                else -> throw IllegalStateException("pairing_not_in_progress")
            }
            reply
        } catch (e: PairingException) {
            ledger.record(
                AuditEventType.PAIRING_FAILED,
                detail = mapOf("reason" to e.reason)
            )
            activePairing = null
            throw e
        }
    }

    /** Current safety number for out-of-band comparison, if identities are verified. */
    fun pairingSafetyNumber(): String? {
        val protocol = activePairing ?: return null
        return runCatching { protocol.safetyNumber() }.getOrNull()
    }

    /**
     * Record the local user's safety-number confirmation. Returns the message
     * to send the partner when confirmed, or null after a decline.
     */
    fun confirmSafetyNumber(matches: Boolean): String? {
        val protocol = activePairing ?: throw IllegalStateException("no_active_pairing")
        val message = protocol.confirmSafetyNumberLocally(matches)
        if (matches) {
            ledger.record(AuditEventType.PAIRING_APPROVED)
        } else {
            ledger.record(AuditEventType.PAIRING_DECLINED)
            activePairing = null
        }
        return message
    }

    /** Finish pairing once both sides confirmed: persist device + root key. */
    fun completePairing(): TrustedDevice {
        val protocol = activePairing ?: throw IllegalStateException("no_active_pairing")
        val result: PairingResult = protocol.establish()
        val device = TrustedDevice(
            deviceId = result.partnerDeviceId,
            displayName = result.partnerDisplayName,
            identityKeyFingerprint = result.partnerIdentityFingerprint,
            pairedAt = System.currentTimeMillis()
        )
        devices.add(device)
        keyStore.saveRootKey(result.partnerDeviceId, result.pairingRootKey)
        result.pairingRootKey.fill(0)
        activePairing = null
        ledger.record(
            AuditEventType.PAIRING_COMPLETED,
            targetDeviceId = device.deviceId,
            detail = mapOf("fingerprint" to device.identityKeyFingerprint)
        )
        PartnerConnectNotifications.getInstance(appContext).notifyPairingChanged("Paired with ${device.displayName}")
        return device
    }

    // ── Live sessions ───────────────────────────────────────────────────────

    fun startLiveSession(deviceId: String, type: LiveSessionType): SessionCredentialManager.SessionCredential {
        val session = sessions.openSession(deviceId)
        ledger.record(
            AuditEventType.SESSION_STARTED,
            targetDeviceId = deviceId,
            sessionId = session.sessionId,
            detail = mapOf("sessionType" to type.name)
        )
        return session
    }

    fun endLiveSession(sessionId: String, reason: SessionEndReason) {
        permissions.endSession(sessionId, reason.name.lowercase())
        sessions.terminateSession(sessionId)
        ledger.record(
            AuditEventType.SESSION_ENDED,
            sessionId = sessionId,
            detail = mapOf("reason" to reason.name)
        )
    }

    // ── Security controls (Security Command Center) ─────────────────────────

    fun revokeDevice(deviceId: String) {
        sessions.terminateAllFor(deviceId)
        devices.revoke(deviceId)
        keyStore.deleteRootKey(deviceId)
        ledger.record(AuditEventType.DEVICE_REVOKED, targetDeviceId = deviceId)
        PartnerConnectNotifications.getInstance(appContext)
            .notifySecurityAlert("Trusted device revoked", "Sessions for $deviceId were terminated.")
    }

    fun terminateSession(sessionId: String) {
        permissions.endSession(sessionId, "security_termination")
        sessions.terminateSession(sessionId)
        ledger.record(
            AuditEventType.SESSION_TERMINATED,
            sessionId = sessionId,
            detail = mapOf("reason" to "manual_termination")
        )
    }

    fun terminateAllSessions() {
        val active = sessions.activeSessions().map { it.sessionId }
        sessions.terminateEverything()
        active.forEach {
            permissions.endSession(it, "terminate_all")
            ledger.record(
                AuditEventType.SESSION_TERMINATED,
                sessionId = it,
                detail = mapOf("reason" to "terminate_all")
            )
        }
    }

    fun suspendPartnerConnect() {
        sessions.suspendPartnerConnect()
        ledger.record(AuditEventType.SUSPEND_TOGGLED, detail = mapOf("state" to "suspended"))
    }

    fun resumePartnerConnect() {
        sessions.resumePartnerConnect()
        ledger.record(AuditEventType.SUSPEND_TOGGLED, detail = mapOf("state" to "resumed"))
    }

    fun isSuspended(): Boolean = sessions.isSuspended()

    /** Rotate a device's credentials: bump its trust epoch and re-issue keys. */
    fun rotateCredentials(deviceId: String) {
        val rootKey = keyStore.loadRootKey(deviceId)
        if (rootKey != null) {
            // New root key content derived by re-saving random bytes forces new
            // session derivation; epoch bump invalidates existing sessions.
            val fresh = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
            keyStore.saveRootKey(deviceId, fresh)
            rootKey.fill(0)
            fresh.fill(0)
        }
        sessions.terminateAllFor(deviceId)
        ledger.record(AuditEventType.CREDENTIAL_ROTATED, targetDeviceId = deviceId)
    }

    fun setCapabilityGloballyEnabled(capability: SensitiveCapability, enabled: Boolean) {
        permissions.setGlobalEnabled(capability, enabled, "security_control")
    }

    // ── Audit & alerts ──────────────────────────────────────────────────────

    fun recentAuditEvents(limit: Int = 200): List<AuditEvent> = ledger.events(limit = limit)

    fun securityAlerts(): List<SecurityAlert> {
        val alerts = mutableListOf<SecurityAlert>()
        val events = ledger.events()

        events.filter { it.type == AuditEventType.PAIRING_FAILED }.takeLast(5).forEach { e ->
            alerts.add(
                SecurityAlert(
                    id = "pairing-failed-${e.seq}",
                    severity = 2,
                    title = "Pairing attempt failed",
                    message = "A pairing attempt failed (${e.detail["reason"] ?: "unknown"}).",
                    actionHint = "Verify you are pairing with your partner and retry.",
                    timestamp = e.timestamp
                )
            )
        }
        events.filter { it.type == AuditEventType.AUTH_FAILURE }.takeLast(5).forEach { e ->
            alerts.add(
                SecurityAlert(
                    id = "auth-failure-${e.seq}",
                    severity = 3,
                    title = "Repeated authentication failures",
                    message = "A device failed authentication ${e.detail["count"] ?: "again"}.",
                    actionHint = "Review active devices and revoke anything unfamiliar.",
                    timestamp = e.timestamp
                )
            )
        }
        events.filter { it.type == AuditEventType.DEVICE_RE_PAIR_ATTEMPT }.forEach { e ->
            alerts.add(
                SecurityAlert(
                    id = "repair-${e.seq}",
                    severity = 4,
                    title = "Revoked device tried to re-pair",
                    message = "A previously revoked device attempted to pair again.",
                    actionHint = "Do not approve. Keep the device revoked.",
                    timestamp = e.timestamp,
                    relatedDeviceId = e.targetDeviceId
                )
            )
        }
        return alerts.sortedByDescending { it.timestamp }.take(50)
    }

    // ── Partner sync envelopes (shared moments / emergency) ─────────────────

    /**
     * Build an encrypted envelope of explicitly shared items for the partner.
     * Only SHARED journal/check-in/context items are included — private content
     * never leaves the device.
     */
    fun exportSharedItems(sessionKey: ByteArray, sessionId: String): String {
        val cipher = CompanionSessionCrypto.SessionCipher(sessionId, sessionKey, 1, 2)
        val payload = org.json.JSONObject()
            .put("journal", org.json.JSONArray().apply {
                moments.sharedJournalEntries().forEach { e -> put(journalToJson(e)) }
            })
            .put("checkIns", org.json.JSONArray().apply {
                moments.checkIns(mineOnly = true)
                    .filter { it.visibility == com.calcvault.partnerconnect.core.Visibility.SHARED }
                    .forEach { c -> put(checkInToJson(c)) }
            })
            .put("contextMarks", org.json.JSONArray().apply {
                moments.contextMarks(mineOnly = true)
                    .filter { it.visibility == com.calcvault.partnerconnect.core.Visibility.SHARED }
                    .forEach { m -> put(contextMarkToJson(m)) }
            })
        return cipher.encrypt(payload).toString()
    }

    /** Import an encrypted envelope from the partner. */
    fun importSharedItems(sessionKey: ByteArray, sessionId: String, envelopeJson: String) {
        val cipher = CompanionSessionCrypto.SessionCipher(sessionId, sessionKey, 2, 1)
        val payload = cipher.decrypt(org.json.JSONObject(envelopeJson))
        payload.optJSONArray("journal")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                moments.importPartnerJournal(
                    JournalEntry(
                        id = o.getString("id"),
                        authorDeviceId = o.getString("authorDeviceId"),
                        body = o.getString("body"),
                        attachmentKeys = emptyList(),
                        visibility = com.calcvault.partnerconnect.core.Visibility.SHARED,
                        createdAt = o.getLong("createdAt"),
                        sharedAt = o.optLong("sharedAt", o.getLong("createdAt"))
                    )
                )
            }
        }
        payload.optJSONArray("checkIns")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                moments.importPartnerCheckIn(
                    CheckIn(
                        id = o.getString("id"),
                        authorDeviceId = o.getString("authorDeviceId"),
                        mood = com.calcvault.partnerconnect.core.CheckInMood.valueOf(o.getString("mood")),
                        customText = o.optString("customText", ""),
                        need = com.calcvault.partnerconnect.core.NeedType.valueOf(o.optString("need", "NONE")),
                        visibility = com.calcvault.partnerconnect.core.Visibility.SHARED,
                        createdAt = o.getLong("createdAt")
                    )
                )
            }
        }
        payload.optJSONArray("contextMarks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                moments.importPartnerContextMark(
                    ContextMark(
                        id = o.getString("id"),
                        authorDeviceId = o.getString("authorDeviceId"),
                        relatedText = o.getString("relatedText"),
                        explanation = o.optString("explanation", ""),
                        visibility = com.calcvault.partnerconnect.core.Visibility.SHARED,
                        createdAt = o.getLong("createdAt")
                    )
                )
            }
        }
    }

    private fun journalToJson(e: JournalEntry): org.json.JSONObject = org.json.JSONObject()
        .put("id", e.id)
        .put("authorDeviceId", e.authorDeviceId)
        .put("body", e.body)
        .put("createdAt", e.createdAt)
        .put("sharedAt", e.sharedAt ?: e.createdAt)

    private fun checkInToJson(c: CheckIn): org.json.JSONObject = org.json.JSONObject()
        .put("id", c.id)
        .put("authorDeviceId", c.authorDeviceId)
        .put("mood", c.mood.name)
        .put("customText", c.customText)
        .put("need", c.need.name)
        .put("createdAt", c.createdAt)

    private fun contextMarkToJson(m: ContextMark): org.json.JSONObject = org.json.JSONObject()
        .put("id", m.id)
        .put("authorDeviceId", m.authorDeviceId)
        .put("relatedText", m.relatedText)
        .put("explanation", m.explanation)
        .put("createdAt", m.createdAt)

    // ── Emergency ───────────────────────────────────────────────────────────

    fun raiseEmergency(
        message: String,
        includeLocation: Boolean,
        locationText: String?,
        locationPrecise: Boolean
    ): EmergencyRequest {
        val request = try {
            emergency.create(message, includeLocation, locationText, locationPrecise)
        } catch (e: IllegalStateException) {
            ledger.record(AuditEventType.RATE_LIMITED, detail = mapOf("feature" to "emergency"))
            throw e
        }
        ledger.record(
            AuditEventType.EMERGENCY_REQUESTED,
            sessionId = request.id,
            detail = mapOf(
                "includesLocation" to request.includesLocation.toString(),
                "locationPrecise" to request.locationPrecise.toString()
            )
        )
        if (request.includesLocation) {
            ledger.record(
                AuditEventType.LOCATION_SHARED,
                sessionId = request.id,
                capability = SensitiveCapability.LOCATION,
                phase = PermissionPhase.ACTIVE,
                detail = mapOf("precise" to request.locationPrecise.toString())
            )
        }
        PartnerConnectNotifications.getInstance(appContext)
            .notifySecurityAlert("Emergency request sent", "Your partner has been notified.")
        return request
    }

    fun revokeEmergency(id: String) {
        val request = emergency.revoke(id)
        ledger.record(AuditEventType.EMERGENCY_REVOKED, sessionId = request.id)
        if (request.includesLocation) {
            ledger.record(
                AuditEventType.LOCATION_SHARING_STOPPED,
                sessionId = request.id,
                capability = SensitiveCapability.LOCATION
            )
        }
    }
}
