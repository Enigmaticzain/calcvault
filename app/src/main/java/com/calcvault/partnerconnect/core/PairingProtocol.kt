package com.calcvault.partnerconnect.core

import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Long-term identity used by [PairingProtocol]. On Android this is Keystore-backed. */
interface PairingIdentity {
    val deviceId: String
    val publicKey: PublicKey
    fun sign(data: ByteArray): ByteArray
}

/** Plain-JCE [PairingIdentity] for tests and non-Android callers. */
class JcePairingIdentity private constructor(
    override val deviceId: String,
    private val keyPair: KeyPair
) : PairingIdentity {
    override val publicKey: PublicKey get() = keyPair.public

    override fun sign(data: ByteArray): ByteArray {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private)
        sig.update(data)
        return sig.sign()
    }

    companion object {
        private const val CURVE = "secp256r1"

        fun generate(deviceId: String): JcePairingIdentity {
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec(CURVE), SecureRandom())
            return JcePairingIdentity(deviceId, kpg.generateKeyPair())
        }
    }
}

class PairingException(val reason: String, message: String = reason) : Exception(message)

/** The data both sides keep after a successful pairing. */
data class PairingResult(
    val partnerDeviceId: String,
    val partnerDisplayName: String,
    val partnerIdentityFingerprint: String,
    val pairingRootKey: ByteArray,
    val safetyNumber: String
)

/**
 * PairingProtocol
 *
 * Secure device-to-device pairing for Partner Connect.
 *
 * Properties:
 *  - 40-bit single-use pairing code, 5-minute TTL, rate limited (see [RateLimiter]).
 *  - Ephemeral ECDH (P-256) whose output is bound to the code via HKDF — a MitM
 *    without the code cannot derive [pairingKey] and fails MAC verification.
 *  - Long-term identities (Keystore EC keys) sign the full transcript → both
 *    device identities are cryptographically verified.
 *  - A safety number (hash of both identity keys) must be confirmed by BOTH
 *    users. Either user declining aborts the pairing.
 *  - Revoked identities are refused via [isRevoked] before confirmation.
 *  - Every message carries a strictly ordered index and nonces bound into MACs,
 *    which prevents replay and reordering.
 *
 * Message flow:
 *  M1 offer     (initiator → responder)  sessionId + initiator ephemeral pub
 *  M2 response  (responder → initiator)  responder ephemeral pub + nonce
 *  M3 identity  (initiator → responder)  signed identity + MAC
 *  M4 identity  (responder → initiator)  signed identity + MAC
 *  M5 confirm   (both directions)        user-approved safety number + MAC
 *
 * Pure JVM. Transport is supplied by the caller (QR, LAN, existing signaling).
 */
class PairingProtocol(
    private val identity: PairingIdentity,
    private val role: Role,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val limiter: RateLimiter = RateLimiter.forPairing(clock),
    private val isRevoked: (String) -> Boolean = { false }
) {

    enum class Role { INITIATOR, RESPONDER }

    enum class State {
        NEW,
        OFFER_CREATED,
        OFFER_ACCEPTED,
        KEY_EXCHANGED,
        IDENTITIES_VERIFIED,
        LOCAL_CONFIRMED,
        PARTNER_CONFIRMED,
        ESTABLISHED,
        ABORTED
    }

    companion object {
        const val CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        const val CODE_LENGTH = 8
        const val OFFER_TTL_MS = 5 * 60_000L
        private const val PAIRING_INFO = "calcvault-pairing-v1"
        private const val ROOT_INFO = "calcvault-pairing-root-v1"
        private const val SKEW_WINDOW_MS = 60_000L

        fun generateCode(random: SecureRandom = SecureRandom()): String {
            val bytes = ByteArray(CODE_LENGTH)
            random.nextBytes(bytes)
            return bytes.joinToString("") { CODE_ALPHABET[(it.toInt() and 0xff) % CODE_ALPHABET.length] }
        }

        fun fingerprint(publicKey: PublicKey): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(publicKey.encoded)
            return digest.joinToString("") { "%02x".format(it) }
        }

        fun safetyNumberFor(identityA: ByteArray, identityB: ByteArray): String {
            val sorted = listOf(identityA, identityB)
            .sortedWith(compareBy { key -> key.joinToString("") { b -> "%02x".format(b) } })
            val digest = MessageDigest.getInstance("SHA-256")
            sorted.forEach { digest.update(it) }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    var state: State = State.NEW
        private set

    private var sessionId: String = ""
    private var pairingCode: String = ""
    private var offerCreatedAt: Long = 0
    private var ephemeralKeyPair: KeyPair? = null
    private var peerEphemeralPub: PublicKey? = null
    private var pairingKey: ByteArray? = null
    private var peerIdentityPub: PublicKey? = null
    private var peerDeviceId: String = ""
    private var peerDisplayName: String = ""
    private var peerNonce: String = ""
    private var myNonce: String = ""
    private var transcript: String = ""
    private var localConfirmed: Boolean = false
    private var partnerConfirmed: Boolean = false

    // ── Initiator: create offer (M1) ────────────────────────────────────────

    fun createOffer(): String {
        check(role == Role.INITIATOR) { "only the initiator creates offers" }
        check(state == State.NEW) { "offer already created" }
        if (!limiter.tryAcquire()) {
            throw PairingException("rate_limited", "Too many pairing attempts; try again later.")
        }
        sessionId = randomHex(16)
        pairingCode = generateCode()
        offerCreatedAt = clock()
        ephemeralKeyPair = generateEphemeral()
        transcript = "1|$sessionId|${encodePublic(ephemeralKeyPair!!.public)}"
        state = State.OFFER_CREATED
        return JSONObject()
            .put("type", "pc_offer")
            .put("sid", sessionId)
            .put("ts", offerCreatedAt)
            .put("eph", encodePublic(ephemeralKeyPair!!.public))
            .toString()
    }

    /** The locally displayed pairing code (only valid after [createOffer]). */
    fun currentCode(): String = pairingCode

    // ── Responder: accept offer with typed code (M2) ────────────────────────

    fun acceptOffer(m1: String, typedCode: String): String {
        check(role == Role.RESPONDER) { "only the responder accepts offers" }
        check(state == State.NEW) { "offer already accepted" }
        if (!limiter.tryAcquire()) {
            throw PairingException("rate_limited", "Too many pairing attempts; try again later.")
        }
        val msg = parse(m1)
        requireField(msg, "type", "pc_offer")
        val ts = msg.optLong("ts", 0L)
        val now = clock()
        if (now - ts > OFFER_TTL_MS || ts - now > SKEW_WINDOW_MS) {
            limiter.recordFailure()
            throw PairingException("offer_expired", "Pairing offer expired.")
        }
        sessionId = requireField(msg, "sid")
        val eph = decodePublic(requireField(msg, "eph"))
        pairingCode = typedCode.trim().uppercase(java.util.Locale.US)
        if (pairingCode.length != CODE_LENGTH) {
            limiter.recordFailure()
            throw PairingException("invalid_code", "Pairing code must be $CODE_LENGTH characters.")
        }
        offerCreatedAt = ts
        peerEphemeralPub = eph
        ephemeralKeyPair = generateEphemeral()
        myNonce = randomHex(16)
        transcript = "1|$sessionId|${encodePublic(eph)}" +
            "|2|${encodePublic(ephemeralKeyPair!!.public)}"
        derivePairingKey()
        state = State.OFFER_ACCEPTED
        limiter.recordSuccess()
        return JSONObject()
            .put("type", "pc_response")
            .put("sid", sessionId)
            .put("eph", encodePublic(ephemeralKeyPair!!.public))
            .put("nonce", myNonce)
            .toString()
    }

    // ── Initiator: process M2, emit signed identity (M3) ────────────────────

    fun processResponse(m2: String): String {
        check(role == Role.INITIATOR) { "wrong role" }
        check(state == State.OFFER_CREATED) { "unexpected state $state" }
        val msg = parse(m2)
        requireField(msg, "type", "pc_response")
        requireField(msg, "sid", sessionId)
        peerEphemeralPub = decodePublic(requireField(msg, "eph"))
        peerNonce = requireField(msg, "nonce")
        transcript += "|2|${encodePublic(peerEphemeralPub!!)}"
        derivePairingKey()
        state = State.KEY_EXCHANGED
        return buildIdentityMessage()
    }

    // ── Responder: process M3, verify, emit own identity (M4) ───────────────

    fun processIdentity(m3: String): String {
        check(role == Role.RESPONDER) { "wrong role" }
        check(state == State.OFFER_ACCEPTED) { "unexpected state $state" }
        val msg = parse(m3)
        requireField(msg, "type", "pc_identity")
        requireField(msg, "sid", sessionId)
        val stage = verifyIdentityMessage(msg, isInitiatorPeer = true)
        transcript = stage
        state = State.IDENTITIES_VERIFIED
        return buildIdentityMessage()
    }

    // ── Initiator: process M4 ───────────────────────────────────────────────

    fun processIdentityAck(m4: String) {
        check(role == Role.INITIATOR) { "wrong role" }
        check(state == State.KEY_EXCHANGED) { "unexpected state $state" }
        val msg = parse(m4)
        requireField(msg, "type", "pc_identity")
        requireField(msg, "sid", sessionId)
        val stage = verifyIdentityMessage(msg, isInitiatorPeer = false)
        transcript = stage
        state = State.IDENTITIES_VERIFIED
    }

    // ── Safety number confirmation (M5, both directions) ────────────────────

    fun safetyNumber(): String {
        check(
            state == State.IDENTITIES_VERIFIED || state == State.LOCAL_CONFIRMED ||
                state == State.PARTNER_CONFIRMED || state == State.ESTABLISHED
        ) { "identities not verified yet" }
        val peer = peerIdentityPub ?: throw PairingException("no_peer_identity")
        return safetyNumberFor(identity.publicKey.encoded, peer.encoded)
    }

    /**
     * Record the local user's answer to "does the safety number match?".
     * Returns the M5 message to send when approved, or null after aborting.
     */
    fun confirmSafetyNumberLocally(userConfirmed: Boolean): String? {
        check(state == State.IDENTITIES_VERIFIED || state == State.LOCAL_CONFIRMED ||
            state == State.PARTNER_CONFIRMED
        ) { "unexpected state $state" }
        if (!userConfirmed) {
            abort("local_user_declined")
            return null
        }
        localConfirmed = true
        if (state == State.PARTNER_CONFIRMED) {
            state = State.ESTABLISHED
        } else {
            state = State.LOCAL_CONFIRMED
        }
        return JSONObject()
            .put("type", "pc_confirm")
            .put("sid", sessionId)
            .put("side", if (role == Role.INITIATOR) "initiator" else "responder")
            .put("mac", mac("M5|confirm|$transcript"))
            .toString()
    }

    /** Process the partner's M5 confirmation. */
    fun processConfirmation(m5: String) {
        check(state == State.IDENTITIES_VERIFIED || state == State.LOCAL_CONFIRMED ||
            state == State.PARTNER_CONFIRMED
        ) { "unexpected state $state" }
        val msg = parse(m5)
        requireField(msg, "type", "pc_confirm")
        requireField(msg, "sid", sessionId)
        val expectedSide = if (role == Role.INITIATOR) "responder" else "initiator"
        requireField(msg, "side", expectedSide)
        val expectedMac = mac("M5|confirm|$transcript")
        if (!constantTimeEquals(expectedMac, requireField(msg, "mac"))) {
            abort("confirm_mac_mismatch")
            throw PairingException("confirm_mac_mismatch", "Partner confirmation failed integrity check.")
        }
        partnerConfirmed = true
        state = if (localConfirmed) State.ESTABLISHED else State.PARTNER_CONFIRMED
    }

    /**
     * Produce the final [PairingResult]. Both users must have confirmed and both
     * identities must be verified and unrevoked.
     */
    fun establish(): PairingResult {
        check(state == State.ESTABLISHED) { "pairing not fully confirmed (state=$state)" }
        val peer = peerIdentityPub ?: throw PairingException("no_peer_identity")
        val key = pairingKey ?: throw PairingException("no_pairing_key")
        val peerFp = fingerprint(peer)
        if (isRevoked(peerFp)) {
            abort("revoked_identity")
            throw PairingException("revoked_identity", "This device was previously revoked.")
        }
        val rootKey = hkdf(
            ikm = key,
            salt = sha256(transcript.toByteArray(Charsets.UTF_8)),
            info = (ROOT_INFO + "|" + safetyNumber()).toByteArray(Charsets.UTF_8),
            length = 32
        )
        return PairingResult(
            partnerDeviceId = peerDeviceId,
            partnerDisplayName = peerDisplayName,
            partnerIdentityFingerprint = peerFp,
            pairingRootKey = rootKey,
            safetyNumber = safetyNumber()
        )
    }

    fun abort(reason: String) {
        state = State.ABORTED
        wipeSecrets()
        if (reason.contains("code")) limiter.recordFailure()
    }

    // ── Internals ───────────────────────────────────────────────────────────

    private fun buildIdentityMessage(): String {
        val myIdEnc = encodePublic(identity.publicKey)
        val stage = if (role == Role.INITIATOR) {
            transcript + "|3|$myIdEnc|${identity.deviceId}"
        } else {
            transcript + "|4|$myIdEnc|${identity.deviceId}"
        }
        transcript = stage
        val sig = identity.sign(sha256(stage.toByteArray(Charsets.UTF_8)))
        myNonce = myNonce.ifEmpty { randomHex(16) }
        val macInput = if (role == Role.INITIATOR) {
            "M3|$stage|nonceI=$myNonce"
        } else {
            "M4|$stage|nonceR=$myNonce|nonceI=$peerNonce"
        }
        return JSONObject()
            .put("type", "pc_identity")
            .put("sid", sessionId)
            .put("device_id", identity.deviceId)
            .put("display_name", identity.deviceId)
            .put("identity_pub", myIdEnc)
            .put("nonce", myNonce)
            .put("sig", Base64.getEncoder().encodeToString(sig))
            .put("mac", mac(macInput))
            .toString()
    }

    private fun verifyIdentityMessage(msg: JSONObject, isInitiatorPeer: Boolean): String {
        val peerIdEnc = requireField(msg, "identity_pub")
        val peerIdPub = decodePublic(peerIdEnc)
        val peerDevice = requireField(msg, "device_id")
        val sigB64 = requireField(msg, "sig")
        val macB64 = requireField(msg, "mac")
        val nonce = requireField(msg, "nonce")

        val stage = if (isInitiatorPeer) {
            transcript + "|3|$peerIdEnc|$peerDevice"
        } else {
            transcript + "|4|$peerIdEnc|$peerDevice"
        }
        val macInput = if (isInitiatorPeer) {
            "M3|$stage|nonceI=$nonce"
        } else {
            "M4|$stage|nonceR=$nonce|nonceI=$myNonce"
        }
        val expectedMac = mac(macInput)
        if (!constantTimeEquals(expectedMac, macB64)) {
            abort("identity_mac_mismatch")
            limiter.recordFailure()
            throw PairingException("identity_mac_mismatch", "Identity message failed integrity check.")
        }
        val sigOk = verifySignature(
            data = sha256(stage.toByteArray(Charsets.UTF_8)),
            signature = Base64.getDecoder().decode(sigB64),
            publicKey = peerIdPub
        )
        if (!sigOk) {
            abort("identity_signature_invalid")
            throw PairingException("identity_signature_invalid", "Device identity signature is invalid.")
        }
        val peerFp = fingerprint(peerIdPub)
        if (isRevoked(peerFp)) {
            abort("revoked_identity")
            throw PairingException("revoked_identity", "This device was previously revoked.")
        }
        peerIdentityPub = peerIdPub
        peerDeviceId = peerDevice
        peerDisplayName = msg.optString("display_name", peerDevice)
        if (isInitiatorPeer) {
            peerNonce = nonce
        } else if (nonce != peerNonce) {
            abort("nonce_mismatch")
            throw PairingException("nonce_mismatch", "Partner nonce did not match the key exchange.")
        }
        return stage
    }

    private fun derivePairingKey() {
        val priv = ephemeralKeyPair?.private ?: throw PairingException("no_ephemeral")
        val peerPub = peerEphemeralPub ?: throw PairingException("no_peer_ephemeral")
        val ka = KeyAgreement.getInstance("ECDH")
        ka.init(priv)
        ka.doPhase(peerPub, true)
        val shared = ka.generateSecret()
        pairingKey = hkdf(
            ikm = shared,
            salt = sha256(pairingCode.toByteArray(Charsets.UTF_8)),
            info = PAIRING_INFO.toByteArray(Charsets.UTF_8),
            length = 32
        )
        shared.fill(0)
    }

    private fun mac(input: String): String {
        val key = pairingKey ?: throw PairingException("no_pairing_key")
        val macObj = Mac.getInstance("HmacSHA256")
        macObj.init(SecretKeySpec(key, "HmacSHA256"))
        return Base64.getEncoder().encodeToString(macObj.doFinal(input.toByteArray(Charsets.UTF_8)))
    }

    private fun wipeSecrets() {
        pairingKey?.fill(0)
        pairingKey = null
        ephemeralKeyPair = null
    }

    // ── Static crypto helpers ───────────────────────────────────────────────

    private fun generateEphemeral(): KeyPair {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        return kpg.generateKeyPair()
    }

    private fun encodePublic(key: PublicKey): String =
        Base64.getEncoder().encodeToString(key.encoded)

    private fun decodePublic(base64: String): PublicKey {
        val bytes = Base64.getDecoder().decode(base64)
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes))
    }

    private fun verifySignature(data: ByteArray, signature: ByteArray, publicKey: PublicKey): Boolean {
        return try {
            val sig = Signature.getInstance("SHA256withECDSA")
            sig.initVerify(publicKey)
            sig.update(data)
            sig.verify(signature)
        } catch (e: Exception) {
            false
        }
    }

    private fun parse(raw: String): JSONObject = try {
        JSONObject(raw)
    } catch (e: Exception) {
        throw PairingException("malformed_message", "Malformed pairing message.")
    }

    private fun requireField(msg: JSONObject, name: String): String {
        val value = msg.optString(name, "")
        if (value.isEmpty()) throw PairingException("missing_$name", "Missing field: $name")
        return value
    }

    private fun requireField(msg: JSONObject, name: String, expected: String): String {
        val value = requireField(msg, name)
        if (value != expected) throw PairingException("unexpected_$name", "Unexpected value for $name")
        return value
    }

    private fun randomHex(bytes: Int): String {
        val buf = ByteArray(bytes)
        SecureRandom().nextBytes(buf)
        return buf.joinToString("") { "%02x".format(it) }
    }

    private fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val macObj = Mac.getInstance("HmacSHA256")
        macObj.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = macObj.doFinal(ikm)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var generated = 0
        var counter = 1
        while (generated < length) {
            macObj.init(SecretKeySpec(prk, "HmacSHA256"))
            macObj.update(previous)
            macObj.update(info)
            macObj.update(byteArrayOf(counter.toByte()))
            val block = macObj.doFinal()
            val copy = minOf(block.size, length - generated)
            System.arraycopy(block, 0, out, generated, copy)
            generated += copy
            previous = block
            counter += 1
        }
        prk.fill(0)
        return out
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val ba = Base64.getDecoder().decode(a)
        val bb = Base64.getDecoder().decode(b)
        return MessageDigest.isEqual(ba, bb)
    }
}
