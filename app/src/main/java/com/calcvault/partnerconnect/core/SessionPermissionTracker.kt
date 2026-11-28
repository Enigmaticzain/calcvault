package com.calcvault.partnerconnect.core

/**
 * SessionPermissionTracker
 *
 * Tracks the full lifecycle of every sensitive capability within live sessions.
 *
 * The central invariant — required by the Security Command Center — is that a
 * permission that has been *granted* must never be displayed or logged as
 * *actively used*. "Active" is only ever true between [activate] and [stop]
 * (or session end / revocation), i.e. while the sensor or media pipeline is
 * genuinely running.
 *
 * Phases per (session, capability):
 *   REQUESTED → GRANTED | DENIED
 *   GRANTED   → ACTIVE   (sensor started)
 *   ACTIVE    → STOPPED  (sensor stopped; permission still granted)
 *   STOPPED   → ACTIVE   (sensor restarted while still granted)
 *   any       → REVOKED  (explicit revocation; global switch off also does this)
 *
 * Every transition emits a [PermissionEvent] for the audit ledger.
 */
class SessionPermissionTracker(
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    data class PermissionRecord(
        val sessionId: String,
        val capability: SensitiveCapability,
        val phase: PermissionPhase,
        val requestedAt: Long,
        val grantedAt: Long? = null,
        val deniedAt: Long? = null,
        val activeSince: Long? = null,
        val stoppedAt: Long? = null,
        val revokedAt: Long? = null,
        val lastReason: String = ""
    )

    data class PermissionEvent(
        val sessionId: String,
        val capability: SensitiveCapability,
        val phase: PermissionPhase,
        val timestamp: Long,
        val reason: String
    )

    private val records = LinkedHashMap<String, MutableList<PermissionRecord>>()
    private val globalEnabled = LinkedHashMap<SensitiveCapability, Boolean>()
    private val listeners = mutableListOf<(PermissionEvent) -> Unit>()

    init {
        SensitiveCapability.values().forEach { globalEnabled[it] = true }
    }

    fun addListener(listener: (PermissionEvent) -> Unit) {
        listeners.add(listener)
    }

    // ── Global kill switches (Security Command Center emergency controls) ───

    @Synchronized
    fun setGlobalEnabled(capability: SensitiveCapability, enabled: Boolean, reason: String = "") {
        globalEnabled[capability] = enabled
        if (!enabled) {
            // Force-stop any active usage of this capability across sessions.
            records.values.forEach { list ->
                list.filter { it.capability == capability && it.phase == PermissionPhase.ACTIVE }
                    .forEach { forceStop(it.sessionId, capability, "global_switch_off") }
            }
        }
        val phase = if (enabled) PermissionPhase.GRANTED else PermissionPhase.REVOKED
        emit(PermissionEvent("", capability, phase, clock(), reason))
    }

    @Synchronized
    fun isGloballyEnabled(capability: SensitiveCapability): Boolean = globalEnabled[capability] ?: true

    // ── Lifecycle ───────────────────────────────────────────────────────────

    @Synchronized
    fun request(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        val record = PermissionRecord(
            sessionId = sessionId,
            capability = capability,
            phase = PermissionPhase.REQUESTED,
            requestedAt = clock(),
            lastReason = reason
        )
        put(record)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.REQUESTED, clock(), reason))
        return record
    }

    @Synchronized
    fun grant(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        val current = current(sessionId, capability)
            ?: throw IllegalStateException("permission was never requested")
        if (current.phase == PermissionPhase.REVOKED) {
            throw IllegalStateException("permission was revoked")
        }
        val updated = current.copy(
            phase = PermissionPhase.GRANTED,
            grantedAt = clock(),
            deniedAt = null,
            lastReason = reason
        )
        put(updated)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.GRANTED, clock(), reason))
        return updated
    }

    @Synchronized
    fun deny(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        val current = current(sessionId, capability)
            ?: throw IllegalStateException("permission was never requested")
        val updated = current.copy(phase = PermissionPhase.DENIED, deniedAt = clock(), lastReason = reason)
        put(updated)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.DENIED, clock(), reason))
        return updated
    }

    /**
     * Mark the sensor/media pipeline as actually running. Only legal for a
     * granted, non-revoked permission while the global switch is on.
     */
    @Synchronized
    fun activate(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        if (!isGloballyEnabled(capability)) {
            throw IllegalStateException("capability_globally_disabled")
        }
        val current = current(sessionId, capability)
            ?: throw IllegalStateException("permission was never requested")
        if (current.grantedAt == null || current.revokedAt != null || current.deniedAt != null) {
            throw IllegalStateException("permission_not_granted")
        }
        val updated = current.copy(
            phase = PermissionPhase.ACTIVE,
            activeSince = clock(),
            stoppedAt = null,
            lastReason = reason
        )
        put(updated)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.ACTIVE, clock(), reason))
        return updated
    }

    /** Stop the sensor/media pipeline. The underlying grant remains until revoked. */
    @Synchronized
    fun stop(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        val current = current(sessionId, capability)
            ?: throw IllegalStateException("permission was never requested")
        if (current.phase != PermissionPhase.ACTIVE) {
            throw IllegalStateException("permission_not_active")
        }
        return forceStop(sessionId, capability, reason)
    }

    private fun forceStop(sessionId: String, capability: SensitiveCapability, reason: String): PermissionRecord {
        val current = current(sessionId, capability)!!
        val updated = current.copy(phase = PermissionPhase.STOPPED, stoppedAt = clock(), lastReason = reason)
        put(updated)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.STOPPED, clock(), reason))
        return updated
    }

    /** Revoke a granted/active permission immediately (either partner, any time). */
    @Synchronized
    fun revoke(sessionId: String, capability: SensitiveCapability, reason: String = ""): PermissionRecord {
        val current = current(sessionId, capability)
            ?: throw IllegalStateException("permission was never requested")
        val updated = current.copy(phase = PermissionPhase.REVOKED, revokedAt = clock(), lastReason = reason)
        put(updated)
        emit(PermissionEvent(sessionId, capability, PermissionPhase.REVOKED, clock(), reason))
        return updated
    }

    /** End a live session: every active capability stops; grants end with the session. */
    @Synchronized
    fun endSession(sessionId: String, reason: String = "session_ended") {
        val snapshot = records[sessionId]?.toList() ?: return
        val latestByCapability = snapshot.groupBy { it.capability }.mapValues { entry -> entry.value.last() }
        latestByCapability.values.forEach { record ->
            when (record.phase) {
                PermissionPhase.ACTIVE -> forceStop(sessionId, record.capability, reason)
                PermissionPhase.GRANTED -> put(
                    record.copy(phase = PermissionPhase.STOPPED, stoppedAt = clock(), lastReason = reason)
                )
                else -> {
                    // DENIED / REVOKED / STOPPED / REQUESTED need no session-end transition.
                }
            }
        }
    }

    // ── Queries ─────────────────────────────────────────────────────────────

    @Synchronized
    fun current(sessionId: String, capability: SensitiveCapability): PermissionRecord? =
        records[sessionId]?.lastOrNull { it.capability == capability }

    /** True only while the sensor is genuinely running. */
    @Synchronized
    fun isActivelyUsing(sessionId: String, capability: SensitiveCapability): Boolean =
        current(sessionId, capability)?.phase == PermissionPhase.ACTIVE

    @Synchronized
    fun isGranted(sessionId: String, capability: SensitiveCapability): Boolean {
        val record = current(sessionId, capability) ?: return false
        return record.grantedAt != null && record.revokedAt == null && record.deniedAt == null
    }

    @Synchronized
    fun activeCapabilities(sessionId: String): Set<SensitiveCapability> =
        records[sessionId]?.filter { it.phase == PermissionPhase.ACTIVE }?.map { it.capability }?.toSet()
            ?: emptySet()

    /** Capabilities granted but NOT active — shown distinctly in the UI. */
    @Synchronized
    fun grantedNotActive(sessionId: String): Set<SensitiveCapability> =
        records[sessionId]
            ?.filter { isGranted(sessionId, it.capability) && it.phase != PermissionPhase.ACTIVE }
            ?.map { it.capability }
            ?.toSet()
            ?: emptySet()

    @Synchronized
    fun history(sessionId: String? = null): List<PermissionRecord> =
        if (sessionId == null) {
            records.values.flatten().sortedBy { it.requestedAt }
        } else {
            (records[sessionId] ?: emptyList()).toList()
        }

    // ── Internals ───────────────────────────────────────────────────────────

    private fun put(record: PermissionRecord) {
        val list = records.getOrPut(record.sessionId) { mutableListOf() }
        list.add(record)
    }

    private fun emit(event: PermissionEvent) {
        listeners.forEach { listener -> listener(event) }
    }
}
