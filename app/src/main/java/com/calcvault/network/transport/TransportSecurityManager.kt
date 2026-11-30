package com.calcvault.network.transport

import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The single crypto chokepoint for peer-to-peer traffic.
 *
 * Every outbound chat/file/sync payload goes through [seal] and every inbound
 * one through [open]. There is intentionally no interface that produces or
 * accepts plaintext envelopes, so a transport can never "fall back to plaintext".
 *
 * Invariants:
 *  - [seal] throws unless there is an established session *and* the peer identity
 *    is pinned through the SAS flow.
 *  - [open] throws on unknown session, replay, or AEAD failure. Callers must
 *    surface the error instead of accepting a partial payload.
 */
class TransportSecurityManager(
    private val trust: PeerTrustStore,
    private val random: SecureRandom = SecureRandom()
) {
    private data class PeerSession(
        val handshake: EstablishedHandshake,
        val cipher: EnvelopeCipher,
        val replay: ReplayGuard,
        val sequence: AtomicLong
    )

    private val sessions = ConcurrentHashMap<String, PeerSession>()
    private var localIdentity: IdentityKeyPair? = null

    /** Loads (or creates) the device identity. Key material stays in memory only. */
    fun installIdentity(identity: IdentityKeyPair) {
        localIdentity = identity
    }

    fun identity(): IdentityKeyPair =
        localIdentity ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "no_identity")

    fun identityFingerprint(): String = localIdentity?.fingerprint ?: ""

    /** Records a finished handshake for [peerId]. Existing sessions are replaced. */
    fun registerSession(peerId: String, handshake: EstablishedHandshake): PeerVerification {
        require(peerId.isNotBlank()) { "peerId required" }
        val verification = trust.evaluate(peerId, handshake.peerFingerprint)
        sessions[peerId] = PeerSession(
            handshake = handshake,
            cipher = EnvelopeCipher(handshake.sessionKey),
            replay = ReplayGuard(),
            sequence = AtomicLong(0)
        )
        if (verification is PeerVerification.Unverified) {
            trust.rememberPending(peerId, handshake.peerFingerprint)
        }
        return (verification as? PeerVerification.Unverified)
            ?.copy(sasCode = handshake.sasCode)
            ?: verification
    }

    fun hasSession(peerId: String): Boolean = sessions.containsKey(peerId)

    fun sessionSasCode(peerId: String): String? = sessions[peerId]?.handshake?.sasCode

    /** Async view of [PeerVerification] for the UI. */
    fun verificationFor(peerId: String): PeerVerification? {
        val session = sessions[peerId] ?: return null
        return trust.evaluate(peerId, session.handshake.peerFingerprint)
    }

    fun clearSession(peerId: String) {
        sessions.remove(peerId)
    }

    fun clearAllSessions() {
        sessions.clear()
    }

    /**
     * Encrypts [plaintext] for [peerId]. Fails closed:
     *  - no session      -> [TransportErrorCodes.NO_SESSION]
     *  - peer unverified -> [TransportErrorCodes.PEER_NOT_VERIFIED]
     *  - peer changed    -> [TransportErrorCodes.IDENTITY_CHANGED]
     */
    fun seal(peerId: String, plaintext: ByteArray, type: Int, messageId: String): SecureEnvelope {
        val session = sessions[peerId]
            ?: throw TransportSecurityException(TransportErrorCodes.NO_SESSION)
        when (val verification = trust.evaluate(peerId, session.handshake.peerFingerprint)) {
            is PeerVerification.Verified -> Unit
            is PeerVerification.Unverified -> throw TransportSecurityException(
                TransportErrorCodes.PEER_NOT_VERIFIED,
                detail = "confirm SAS ${session.handshake.sasCode}"
            )
            is PeerVerification.Changed -> throw TransportSecurityException(TransportErrorCodes.IDENTITY_CHANGED)
        }
        val sequence = session.sequence.getAndIncrement()
        return session.cipher.seal(plaintext, messageId, type, sequence)
    }

    /**
     * Decrypts an inbound envelope. Fails closed on replay or bad AEAD.
     *
     * Note: inbound envelopes from a peer whose identity *changed* are still
     * rejected by the AEAD itself (the key changed); we additionally block them
     * once sessions are rebuilt.
     */
    fun open(peerId: String, envelope: SecureEnvelope): ByteArray {
        val session = sessions[peerId]
            ?: throw TransportSecurityException(TransportErrorCodes.NO_SESSION)
        if (trust.evaluate(peerId, session.handshake.peerFingerprint) is PeerVerification.Changed) {
            throw TransportSecurityException(TransportErrorCodes.IDENTITY_CHANGED)
        }
        if (!session.replay.accept(envelope.nonce, envelope.sequence)) {
            throw TransportSecurityException(TransportErrorCodes.REPLAY_REJECTED)
        }
        return session.cipher.open(envelope)
    }

    /**
     * Pre-flight check used by the UI and by [PeerSession]: returns the reason
     * sending would fail, or null when the peer is trusted and a session exists.
     */
    fun blockingReason(peerId: String): String? {
        val session = sessions[peerId] ?: return TransportErrorCodes.NO_SESSION
        return trust.blockingReason(peerId, session.handshake.peerFingerprint)
    }

    /** Confirms the SAS for a peer, pinning the key that was negotiated. */
    fun confirmPeer(peerId: String, fingerprint: String? = null): Boolean {
        val session = sessions[peerId] ?: return false
        val target = fingerprint ?: session.handshake.peerFingerprint
        return trust.confirm(peerId, target)
    }
}
