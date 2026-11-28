package com.calcvault.partnerconnect.core

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SessionException(val reason: String, message: String = reason) : Exception(message)

/**
 * PartnerKeyStore
 *
 * Encrypted-at-rest storage for per-device pairing root keys. On Android the
 * backing [PartnerStore] is the AES-GCM encrypted StorageManager; the key bytes
 * are never written in plaintext by this class.
 */
class PartnerKeyStore(private val store: PartnerStore) {

    companion object {
        private const val KEY_PREFIX = "partnerconnect/keys/"
    }

    fun saveRootKey(deviceId: String, rootKey: ByteArray) {
        store.write(KEY_PREFIX + deviceId, rootKey.copyOf())
    }

    fun loadRootKey(deviceId: String): ByteArray? = store.read(KEY_PREFIX + deviceId)

    fun deleteRootKey(deviceId: String) {
        store.delete(KEY_PREFIX + deviceId)
    }
}

/**
 * SessionCredentialManager
 *
 * Issues and validates short-lived, epoch-bound session credentials and
 * one-time action tokens.
 *
 * Security properties:
 *  - Session keys derive via HKDF from the pairing root key, the device trust
 *    epoch and the session id — revoking a device bumps its epoch and
 *    immediately invalidates every existing session of that device.
 *  - Every authenticated message must present a strictly increasing sequence
 *    number per session ([registerInboundSeq]) — replays are rejected.
 *  - Sensitive one-off operations require a single-use [issueActionToken]
 *    bound to (session, action, expiry).
 *  - Global [suspend] blocks new sessions without revoking pairing — used by
 *    the Security Command Center "temporarily suspend Partner Connect" control.
 *
 * Sessions live in memory only: an app process restart forces re-authentication,
 * which is desirable for session hijack resistance.
 */
class SessionCredentialManager(
    private val registry: TrustedDeviceRegistry,
    private val keyStore: PartnerKeyStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom()
) {

    companion object {
        const val DEFAULT_SESSION_TTL_MS = 60 * 60_000L
        const val DEFAULT_ACTION_TOKEN_TTL_MS = 2 * 60_000L
    }

    data class SessionCredential(
        val sessionId: String,
        val deviceId: String,
        val trustEpoch: Long,
        val key: ByteArray,
        val createdAt: Long,
        val expiresAt: Long
    )

    private data class ActionToken(
        val sessionId: String,
        val action: String,
        val expiresAt: Long
    )

    private val sessions = LinkedHashMap<String, SessionCredential>()
    private val lastSeqBySession = HashMap<String, Long>()
    private val actionTokens = LinkedHashMap<String, ActionToken>()

    @Volatile
    private var suspended: Boolean = false

    // ── Sessions ────────────────────────────────────────────────────────────

    @Synchronized
    fun openSession(deviceId: String, ttlMs: Long = DEFAULT_SESSION_TTL_MS): SessionCredential {
        if (suspended) throw SessionException("suspended", "Partner Connect is suspended.")
        if (!registry.isActive(deviceId)) {
            throw SessionException("device_not_trusted", "Device is not an active trusted partner.")
        }
        val rootKey = keyStore.loadRootKey(deviceId)
            ?: throw SessionException("no_root_key", "No pairing root key for device.")
        val epoch = registry.currentEpoch(deviceId)
        val sessionId = randomHex(16)
        val now = clock()
        val key = deriveKey(rootKey, epoch, sessionId)
        val credential = SessionCredential(
            sessionId = sessionId,
            deviceId = deviceId,
            trustEpoch = epoch,
            key = key,
            createdAt = now,
            expiresAt = now + ttlMs
        )
        sessions[sessionId] = credential
        registry.touch(deviceId)
        return credential
    }

    /**
     * Validate a session id against the registry. Throws [SessionException] when
     * the session is unknown, expired, its device was revoked or its trust epoch
     * no longer matches (revocation or credential rotation).
     */
    @Synchronized
    fun validateSession(sessionId: String): SessionCredential {
        val session = sessions[sessionId] ?: throw SessionException("unknown_session", "Unknown session.")
        if (clock() > session.expiresAt) {
            sessions.remove(sessionId)
            lastSeqBySession.remove(sessionId)
            throw SessionException("session_expired", "Session expired.")
        }
        val device = registry.get(session.deviceId)
            ?: throw SessionException("device_not_trusted", "Device no longer trusted.")
        if (device.state != DeviceTrustState.ACTIVE) {
            sessions.remove(sessionId)
            throw SessionException("device_revoked", "Device was revoked.")
        }
        if (device.trustEpoch != session.trustEpoch) {
            sessions.remove(sessionId)
            throw SessionException("epoch_mismatch", "Credentials were rotated or revoked.")
        }
        return session
    }

    /**
     * Replay protection: register the sequence number of an inbound
     * authenticated message. Throws on replay or reordering.
     */
    @Synchronized
    fun registerInboundSeq(sessionId: String, seq: Long) {
        validateSession(sessionId)
        val last = lastSeqBySession[sessionId] ?: 0L
        if (seq <= last) {
            throw SessionException("replay_detected", "Message replay or reordering detected.")
        }
        lastSeqBySession[sessionId] = seq
    }

    @Synchronized
    fun activeSessions(): List<SessionCredential> {
        val now = clock()
        return sessions.values.filter { it.expiresAt > now && registry.isActive(it.deviceId) }
    }

    @Synchronized
    fun terminateSession(sessionId: String) {
        sessions.remove(sessionId)
        lastSeqBySession.remove(sessionId)
        actionTokens.entries.removeAll { it.value.sessionId == sessionId }
    }

    @Synchronized
    fun terminateAllFor(deviceId: String) {
        val ids = sessions.values.filter { it.deviceId == deviceId }.map { it.sessionId }
        ids.forEach { terminateSession(it) }
    }

    @Synchronized
    fun terminateEverything() {
        sessions.clear()
        lastSeqBySession.clear()
        actionTokens.clear()
    }

    // ── Suspend / resume ────────────────────────────────────────────────────

    fun suspendPartnerConnect() {
        suspended = true
        terminateEverything()
    }

    fun resumePartnerConnect() {
        suspended = false
    }

    fun isSuspended(): Boolean = suspended

    // ── One-time action tokens ──────────────────────────────────────────────

    @Synchronized
    fun issueActionToken(
        sessionId: String,
        action: String,
        ttlMs: Long = DEFAULT_ACTION_TOKEN_TTL_MS
    ): String {
        validateSession(sessionId)
        val token = randomHex(24)
        actionTokens[token] = ActionToken(sessionId, action, clock() + ttlMs)
        return token
    }

    /**
     * Consume a one-time action token. Returns true only once per token and only
     * when the token matches [action], belongs to a valid session and is unexpired.
     */
    @Synchronized
    fun consumeActionToken(token: String, action: String): Boolean {
        purgeExpiredTokens()
        val entry = actionTokens.remove(token) ?: return false
        if (entry.action != action) return false
        if (clock() > entry.expiresAt) return false
        return try {
            validateSession(entry.sessionId)
            true
        } catch (e: SessionException) {
            false
        }
    }

    private fun purgeExpiredTokens() {
        val now = clock()
        actionTokens.entries.removeAll { it.value.expiresAt <= now }
    }

    // ── Crypto ──────────────────────────────────────────────────────────────

    private fun deriveKey(rootKey: ByteArray, epoch: Long, sessionId: String): ByteArray {
        val macObj = Mac.getInstance("HmacSHA256")
        macObj.init(SecretKeySpec(rootKey, "HmacSHA256"))
        val prk = macObj.doFinal("calcvault-partner-session-v1|$epoch|$sessionId".toByteArray(Charsets.UTF_8))
        return prk.copyOf(32)
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        random.nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }
}

/** Constant-time string compare helper shared by session-authenticated callers. */
object SecureCompare {
    fun equals(a: String, b: String): Boolean =
        java.security.MessageDigest.isEqual(
            a.toByteArray(Charsets.UTF_8),
            b.toByteArray(Charsets.UTF_8)
        )
}
