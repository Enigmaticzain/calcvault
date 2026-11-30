package com.calcvault.network.transport

import java.util.concurrent.ConcurrentHashMap

/** Result of checking a freshly handshaken peer against pinned identity keys. */
sealed class PeerVerification {
    /** First contact: nothing is pinned yet. Payloads must stay blocked until the user confirms the SAS. */
    data class Unverified(val fingerprint: String, val sasCode: String) : PeerVerification()

    /** Identity key matches the pinned value; traffic may flow. */
    data class Verified(val fingerprint: String) : PeerVerification()

    /**
     * Identity key differs from the pinned value. Either the peer reinstalled the
     * app or an active man-in-the-middle is present. Both are refused until the
     * user re-verifies out of band.
     */
    data class Changed(val pinnedFingerprint: String, val presentedFingerprint: String) : PeerVerification()
}

/** Persistent storage for pinned peer identities (implementation lives in the app). */
interface TrustPersistence {
    fun load(peerId: String): String?
    fun save(peerId: String, fingerprint: String, verifiedAt: Long)
    fun clear(peerId: String)
}

/**
 * In-memory + optionally persisted pinning of peer identity keys.
 *
 * Deliberately not trust-on-first-use: a fingerprint is only pinned after the
 * user confirms the SAS out of band. Until then [blockingReason] returns
 * [TransportErrorCodes.PEER_NOT_VERIFIED] and no payload is ever sent.
 */
class PeerTrustStore(private val persistence: TrustPersistence? = null) {

    private val pinned = ConcurrentHashMap<String, String>()
    private val pending = ConcurrentHashMap<String, String>()

    fun loadFromPersistence(peerIds: Collection<String>) {
        peerIds.forEach { peerId ->
            persistence?.load(peerId)?.takeIf { it.isNotBlank() }?.let { pinned[peerId] = it }
        }
    }

    fun pinnedFingerprint(peerId: String): String? = pinned[peerId]

    fun rememberPending(peerId: String, fingerprint: String) {
        pending[peerId] = fingerprint
    }

    fun pendingFingerprint(peerId: String): String? = pending[peerId]

    fun evaluate(peerId: String, presentedFingerprint: String): PeerVerification {
        if (presentedFingerprint.isBlank()) {
            return PeerVerification.Changed(pinned[peerId] ?: "", presentedFingerprint)
        }
        val known = pinned[peerId]
        return when {
            known == null -> PeerVerification.Unverified(presentedFingerprint, "")
            known == presentedFingerprint -> PeerVerification.Verified(presentedFingerprint)
            else -> PeerVerification.Changed(known, presentedFingerprint)
        }
    }

    /**
     * Called only after the user explicitly confirms the six-digit code matches
     * on both devices. Pins the key and unblocks sending.
     */
    fun confirm(peerId: String, fingerprint: String, now: Long = System.currentTimeMillis()): Boolean {
        if (fingerprint.isBlank()) return false
        val expected = pending[peerId]
        if (expected != null && expected != fingerprint) return false
        pinned[peerId] = fingerprint
        pending.remove(peerId)
        persistence?.save(peerId, fingerprint, now)
        return true
    }

    fun unpin(peerId: String) {
        pinned.remove(peerId)
        pending.remove(peerId)
        persistence?.clear(peerId)
    }

    /** Human readable error for the UI, and the code consumed by tests. */
    fun blockingReason(peerId: String, presentedFingerprint: String): String? = when (
        evaluate(peerId, presentedFingerprint)
    ) {
        is PeerVerification.Verified -> null
        is PeerVerification.Unverified -> TransportErrorCodes.PEER_NOT_VERIFIED
        is PeerVerification.Changed -> TransportErrorCodes.IDENTITY_CHANGED
    }
}

/** File-backed pin store used on device; wraps a simple key/value persistence port. */
class SharedPrefsTrustPersistence(
    private val readAll: () -> Map<String, String>,
    private val write: (String, String) -> Unit,
    private val remove: (String) -> Unit
) : TrustPersistence {

    override fun load(peerId: String): String? = readAll()[peerId]?.takeIf { it.isNotBlank() }

    override fun save(peerId: String, fingerprint: String, verifiedAt: Long) {
        write(peerId, fingerprint)
    }

    override fun clear(peerId: String) {
        remove(peerId)
    }
}
