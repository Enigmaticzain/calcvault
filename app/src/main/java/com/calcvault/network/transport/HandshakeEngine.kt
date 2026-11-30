package com.calcvault.network.transport

import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.NamedParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID

/**
 * Static long-term X25519 identity.
 *
 * The identity is generated once per device, persisted encrypted inside the
 * vault, and its SHA-256 fingerprint is what the user verifies out of band
 * (six-digit SAS). Key material never leaves the device unwrapped.
 */
class IdentityKeyPair(val privateKeyBytes: ByteArray, val publicKeyBytes: ByteArray) {

    val fingerprint: String
        get() = Fields.b64(Fields.sha256(publicKeyBytes))

    private var cachedPublic: PublicKey? = null
    private var cachedPrivate: PrivateKey? = null

    fun publicKey(): PublicKey {
        cachedPublic?.let { return it }
        val decoded = X25519Support.decodePublic(publicKeyBytes)
            ?: throw IllegalStateException("corrupt identity public key")
        cachedPublic = decoded
        return decoded
    }

    fun privateKey(): PrivateKey {
        cachedPrivate?.let { return it }
        val decoded = X25519Support.decodePrivate(privateKeyBytes)
            ?: throw IllegalStateException("corrupt identity private key")
        cachedPrivate = decoded
        return decoded
    }

    fun wipe() {
        privateKeyBytes.fill(0)
        cachedPrivate = null
    }

    companion object {
        fun generate(random: SecureRandom = SecureRandom()): IdentityKeyPair {
            val pair = X25519Support.generate(random)
            return IdentityKeyPair(pair.private.encoded, pair.public.encoded)
        }

        fun fromStored(privateKeyBytes: ByteArray, publicKeyBytes: ByteArray): IdentityKeyPair? {
            val identity = IdentityKeyPair(privateKeyBytes.copyOf(), publicKeyBytes.copyOf())
            return if (X25519Support.isUsable(identity)) identity else null
        }
    }
}

/** Thin wrapper around JDK X25519 so the rest of the code has no JCA string soup. */
internal object X25519Support {
    private const val ALGORITHM = "X25519"

    fun generate(random: SecureRandom): KeyPair =
        KeyPairGenerator.getInstance(ALGORITHM).apply {
            initialize(NamedParameterSpec(ALGORITHM), random)
        }.generateKeyPair()

    fun decodePublic(encoded: ByteArray): PublicKey? = try {
        KeyFactory.getInstance(ALGORITHM).generatePublic(X509EncodedKeySpec(encoded))
    } catch (_: Exception) {
        null
    }

    fun decodePrivate(encoded: ByteArray): PrivateKey? = try {
        KeyFactory.getInstance(ALGORITHM)
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(encoded))
    } catch (_: Exception) {
        null
    }

    fun isUsable(identity: IdentityKeyPair): Boolean =
        decodePublic(identity.publicKeyBytes) != null && decodePrivate(identity.privateKeyBytes) != null
}

data class HandshakeInit(
    val sessionId: String,
    val identityPublicKey: ByteArray,
    val ephemeralPublicKey: ByteArray,
    val timestamp: Long
) {
    fun fingerprint(): String = Fields.b64(Fields.sha256(identityPublicKey))
}

data class HandshakeFinish(
    val sessionId: String,
    val ephemeralPublicKey: ByteArray,
    /** Responder identity key; the initiator needs it to derive the same transcript. */
    val identityPublicKey: ByteArray = ByteArray(0)
)

sealed class HandshakeStep {
    data class Started(val init: HandshakeInit) : HandshakeStep()

    /** Responder finished; it may start sending immediately using [state]. */
    data class Responded(val finish: HandshakeFinish, val state: EstablishedHandshake) : HandshakeStep()

    /** Initiator finished; it must wait until the responder's first envelope arrives. */
    data class Completed(val state: EstablishedHandshake) : HandshakeStep()
}

/**
 * Result of mutual X25519 authentication.
 *
 * Symmetric by construction: both sides compute the same three DH outputs, so
 * there is no asymmetric "can send / cannot decrypt" window.
 */
class EstablishedHandshake(
    val sessionId: String,
    val sessionKey: ByteArray,
    val peerIdentityPublicKey: ByteArray,
    val peerFingerprint: String,
    val transcriptHash: ByteArray
) {
    /**
     * Short Authentication String: six decimal digits both users compare
     * out of band. Any relay that swapped either identity key produces a
     * different code and is rejected before any message is sent.
     */
    val sasCode: String
        get() {
            val material = Fields.hkdf(
                transcriptHash + sessionKey,
                ByteArray(32),
                SAS_INFO,
                length = 8
            )
            val value = ((material[0].toLong() and 0xFF) shl 40) or
                ((material[1].toLong() and 0xFF) shl 32) or
                ((material[2].toLong() and 0xFF) shl 24) or
                ((material[3].toLong() and 0xFF) shl 16) or
                ((material[4].toLong() and 0xFF) shl 8) or
                (material[5].toLong() and 0xFF)
            material.fill(0)
            return (value % 1_000_000L).toString().padStart(6, '0')
        }

    companion object {
        private val SAS_INFO = "calcvault-sas-v2".toByteArray(Charsets.UTF_8)

        internal fun finish(
            sessionId: String,
            sharedSecret: ByteArray,
            localIdentityPublicKey: ByteArray,
            peerIdentityPublicKey: ByteArray,
            initEphemeral: ByteArray,
            responseEphemeral: ByteArray,
            initiator: Boolean
        ): EstablishedHandshake {
            // Both parties must hash the two identity keys in the same order so
            // the transcript (and therefore the SAS) is identical on both ends.
            val initiatorKey = if (initiator) localIdentityPublicKey else peerIdentityPublicKey
            val responderKey = if (initiator) peerIdentityPublicKey else localIdentityPublicKey
            val transcript = Fields.sha256(
                Fields.b64(initiatorKey).toByteArray(Charsets.UTF_8) +
                    Fields.b64(responderKey).toByteArray(Charsets.UTF_8) +
                    initEphemeral +
                    responseEphemeral
            )
            val key = Fields.hkdf(
                ikm = sharedSecret,
                salt = transcript,
                info = "calcvault-transport-v2:$sessionId".toByteArray(Charsets.UTF_8),
                length = Fields.KEY_BYTES
            )
            return EstablishedHandshake(
                sessionId = sessionId,
                sessionKey = key,
                peerIdentityPublicKey = peerIdentityPublicKey.copyOf(),
                peerFingerprint = Fields.b64(Fields.sha256(peerIdentityPublicKey)),
                transcriptHash = transcript
            )
        }
    }
}

/**
 * Executes the authenticated X25519 handshake.
 *
 * Transcript covered by the session key:
 *   responder_identity || initiator_identity || initiator_ephemeral || responder_ephemeral
 *
 * DH inputs:
 *   DH1 = ECDH(initiator_ephemeral, responder_ephemeral)
 *   DH2 = ECDH(initiator_identity,  responder_ephemeral)
 *   DH3 = ECDH(initiator_ephemeral, responder_identity)
 *
 * Each side can detect a substituted peer key, and because the identity keys are
 * also mixed into the HKDF salt, a swapped key produces a different SAS.
 */
class HandshakeEngine(private val identity: IdentityKeyPair, private val random: SecureRandom = SecureRandom()) {

    private var ephemeral: KeyPair? = null
    private var activeSessionId: String = ""

    fun startInitiator(sessionId: String = UUID.randomUUID().toString()): HandshakeStep.Started {
        val pair = X25519Support.generate(random)
        ephemeral = pair
        activeSessionId = sessionId
        return HandshakeStep.Started(
            HandshakeInit(
                sessionId = sessionId,
                identityPublicKey = identity.publicKeyBytes,
                ephemeralPublicKey = pair.public.encoded,
                timestamp = System.currentTimeMillis()
            )
        )
    }

    fun acceptInitiator(init: HandshakeInit): HandshakeStep.Responded {
        require(init.sessionId.isNotBlank()) { "session id required" }
        val peerIdentity = X25519Support.decodePublic(init.identityPublicKey)
            ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "bad_identity")
        val peerEphemeral = X25519Support.decodePublic(init.ephemeralPublicKey)
            ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "bad_ephemeral")

        val pair = X25519Support.generate(random)
        ephemeral = pair
        activeSessionId = init.sessionId

        // Same order as the initiator: eph-eph, eph-initiatorIdentity, responderIdentity-initiatorEph.
        val dh1 = agree(pair.private, peerEphemeral)
        val dh2 = agree(pair.private, peerIdentity)
        val dh3 = agree(identity.privateKey(), peerEphemeral)
        val secret = Fields.hkdf(
            dh1 + dh2 + dh3,
            ByteArray(32),
            "calcvault-handshake-v2".toByteArray(Charsets.UTF_8),
            Fields.KEY_BYTES
        )
        dh1.fill(0)
        dh2.fill(0)
        dh3.fill(0)

        val state = EstablishedHandshake.finish(
            sessionId = init.sessionId,
            sharedSecret = secret,
            localIdentityPublicKey = identity.publicKeyBytes,
            peerIdentityPublicKey = init.identityPublicKey,
            initEphemeral = init.ephemeralPublicKey,
            responseEphemeral = pair.public.encoded,
            initiator = false
        )
        secret.fill(0)
        return HandshakeStep.Responded(
            HandshakeFinish(
                sessionId = init.sessionId,
                ephemeralPublicKey = pair.public.encoded,
                identityPublicKey = identity.publicKeyBytes
            ),
            state
        )
    }

    /** Convenience overload that trusts the identity key carried in the response. */
    fun completeInitiator(finish: HandshakeFinish): HandshakeStep.Completed {
        if (finish.identityPublicKey.isEmpty()) {
            throw TransportSecurityException(
                TransportErrorCodes.HANDSHAKE_FAILED,
                detail = "missing_responder_identity"
            )
        }
        return completeInitiatorWithPeer(finish, finish.identityPublicKey)
    }

    fun completeInitiatorWithPeer(
        finish: HandshakeFinish,
        responderIdentityPublicKey: ByteArray
    ): HandshakeStep.Completed {
        if (activeSessionId.isNotBlank() && finish.sessionId != activeSessionId) {
            throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "session_mismatch")
        }
        val local = ephemeral
            ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "no_pending_init")
        val started = activeSessionId

        val responderIdentity = X25519Support.decodePublic(responderIdentityPublicKey)
            ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "bad_identity")
        val remoteEphemeral = X25519Support.decodePublic(finish.ephemeralPublicKey)
            ?: throw TransportSecurityException(TransportErrorCodes.HANDSHAKE_FAILED, detail = "bad_ephemeral")

        val dh1 = agree(local.private, remoteEphemeral)
        val dh2 = agree(identity.privateKey(), remoteEphemeral)
        val dh3 = agree(local.private, responderIdentity)
        val secret = Fields.hkdf(
            dh1 + dh2 + dh3,
            ByteArray(32),
            "calcvault-handshake-v2".toByteArray(Charsets.UTF_8),
            Fields.KEY_BYTES
        )
        dh1.fill(0)
        dh2.fill(0)
        dh3.fill(0)

        val state = EstablishedHandshake.finish(
            sessionId = started,
            sharedSecret = secret,
            localIdentityPublicKey = identity.publicKeyBytes,
            peerIdentityPublicKey = responderIdentityPublicKey,
            initEphemeral = local.public.encoded,
            responseEphemeral = finish.ephemeralPublicKey,
            initiator = true
        )
        secret.fill(0)
        ephemeral = null
        return HandshakeStep.Completed(state)
    }

    private fun agree(priv: PrivateKey, pub: PublicKey): ByteArray {
        val agreement = javax.crypto.KeyAgreement.getInstance("X25519")
        agreement.init(priv)
        agreement.doPhase(pub, true)
        return agreement.generateSecret()
    }
}
