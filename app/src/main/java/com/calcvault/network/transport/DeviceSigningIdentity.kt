package com.calcvault.network.transport

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/**
 * Device signing identity for the v2 relay service.
 *
 * The device id is sha256 of the DER-encoded SPKI signing key, so the relay can
 * prove the caller owns the key it registered without any shared secret. The
 * private key never leaves the device and is never sent to the relay.
 */
class DeviceSigningIdentity(
    val deviceId: String,
    val publicKeySpkiBase64: String,
    private val privateKey: PrivateKey
) {
    private val base64 = Base64.getEncoder()

    /** Canonical string the server verifies; must match `signing-server/v2.js` exactly. */
    fun canonical(method: String, pathWithQuery: String, timestampMs: Long, nonce: String, body: String): String {
        val bodyHash = MessageDigest.getInstance("SHA-256")
            .digest(body.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "v2\n$method\n$pathWithQuery\n$timestampMs\n$nonce\n$bodyHash"
    }

    fun sign(canonical: String): String {
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(privateKey)
        signature.update(canonical.toByteArray(Charsets.UTF_8))
        return base64.encodeToString(signature.sign())
    }

    /** Produces the headers the relay requires. Never includes the private key. */
    fun headers(
        method: String,
        pathWithQuery: String,
        body: String,
        nonce: String = newNonce(),
        now: Long = System.currentTimeMillis()
    ): Map<String, String> {
        val canonical = canonical(method, pathWithQuery, now, nonce, body)
        return mapOf(
            "x-device-id" to deviceId,
            "x-timestamp" to now.toString(),
            "x-nonce" to nonce,
            "x-signature" to sign(canonical)
        )
    }

    /**
     * Verifies a signature with the public key alone.
     *
     * Production code never needs this (the server verifies), but it lets tests
     * assert that the auth frame really is signed by the key the relay knows,
     * rather than just checking that a signature string exists.
     */
    fun verifyForTest(canonical: String, signatureBase64: String): Boolean = runCatching {
        val keyFactory = java.security.KeyFactory.getInstance("EC")
        val keyBytes = Base64.getDecoder().decode(publicKeySpkiBase64)
        val publicKey = keyFactory.generatePublic(java.security.spec.X509EncodedKeySpec(keyBytes))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey)
        verifier.update(canonical.toByteArray(Charsets.UTF_8))
        verifier.verify(Base64.getDecoder().decode(signatureBase64))
    }.getOrDefault(false)

    /**
     * Private key handle for the on-device credential store only.
     * Never send this anywhere; the relay only ever receives [publicKeySpkiBase64].
     */
    fun privateKeyForPersistence(): PrivateKey = privateKey

    companion object {
        private val counter = AtomicLong(0)

        fun newNonce(): String = Base64.getUrlEncoder().withoutPadding()
            .encodeToString((System.nanoTime().toString() + "-" + counter.incrementAndGet()).toByteArray())

        /** Generates a fresh P-256 key pair and derives the device id from it. */
        fun generate(): DeviceSigningIdentity {
            val generator = KeyPairGenerator.getInstance("EC")
            generator.initialize(ECGenParameterSpec("secp256r1"))
            return fromKeyPair(generator.generateKeyPair())
        }

        fun fromKeyPair(pair: KeyPair): DeviceSigningIdentity {
            val spki = pair.public.encoded
            val deviceId = MessageDigest.getInstance("SHA-256")
                .digest(spki)
                .joinToString("") { "%02x".format(it) }
            return DeviceSigningIdentity(
                deviceId = deviceId,
                publicKeySpkiBase64 = Base64.getEncoder().encodeToString(spki),
                privateKey = pair.private
            )
        }
    }
}

/**
 * Relay link that speaks the authenticated v2 API.
 *
 * Every request is signed with the device key, so the relay can attribute and
 * rate-limit traffic without ever being able to read payloads. A failed
 * signature check on the server side surfaces here as a rejected [RelayAck] —
 * it never degrades into a plaintext send.
 */
class SignedHttpRelayLink(
    private val client: SignedTransportHttpClient,
    private val endpoint: RelayEndpoint,
    private val identity: DeviceSigningIdentity,
    private val sessionId: () -> String,
    override val kind: TransportKind = TransportKind.RELAY_HTTP
) : RelayLink {

    @Volatile
    var lastAck: RelayAck? = null
        private set

    @Volatile
    private var registered = false

    /** Last failure reason from [register] / [publish] / [fetchTurnCredentials]. */
    @Volatile
    var lastError: String? = null
        private set

    override val available: Boolean
        get() = endpoint.httpBaseUrl.isNotBlank() && identity.deviceId.isNotBlank()

    /** Registers this device's public keys with the relay (idempotent). */
    suspend fun register(encryptionPublicKeyBase64: String): Boolean {
        val body = "{\"deviceId\":\"${identity.deviceId}\"," +
            "\"signingKey\":\"${identity.publicKeySpkiBase64}\"," +
            "\"encryptionKey\":\"$encryptionPublicKeyBase64\"}"
        val path = "/v2/register"
        val response = client.postSigned(
            url = endpoint.http(path),
            body = body,
            headers = identity.headers("POST", path, body),
            contentType = "application/json"
        ) ?: run {
            lastError = TransportErrorCodes.RELAY_UNAVAILABLE
            return false
        }
        registered = response.isSuccess
        if (!registered) {
            lastError = RelayWireCodec.extractString(response.body, "error") ?: "relay_registration_failed"
        }
        return registered
    }

    override suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck {
        if (!available || recipientId.isBlank()) return RelayAck.rejected(TransportErrorCodes.RELAY_UNAVAILABLE)
        val body = RelayWireCodec.encode(identity.deviceId, recipientId, sessionId(), envelope)
        val path = "/v2/relay"
        val response = client.postSigned(
            url = endpoint.http(path),
            body = body,
            headers = identity.headers("POST", path, body),
            contentType = "application/json"
        ) ?: return RelayAck.rejected(TransportErrorCodes.RELAY_UNAVAILABLE)

        val ack = when {
            response.status == 409 -> RelayAck.duplicate()
            !response.isSuccess -> RelayAck.rejected(
                RelayWireCodec.extractString(response.body, "error") ?: TransportErrorCodes.RELAY_UNAVAILABLE
            )
            else -> {
                val echoed = RelayWireCodec.extractString(response.body, "n")
                if (echoed != null && echoed != envelope.nonce) {
                    RelayAck.rejected(TransportErrorCodes.REPLAY_REJECTED)
                } else {
                    RelayAck.accepted(
                        RelayWireCodec.extractLong(response.body, "expiresAt")
                            ?: (System.currentTimeMillis() + 60_000)
                    )
                }
            }
        }
        lastAck = ack
        return ack
    }

    /** Polls the relay queue for envelopes addressed to this device. */
    suspend fun poll(limit: Int = 16): List<RelayedEnvelope> {
        val path = "/v2/poll/${identity.deviceId}?limit=$limit"
        val response = client.getSigned(
            url = endpoint.http(path),
            headers = identity.headers("GET", path, "")
        ) ?: return emptyList()
        if (!response.isSuccess) return emptyList()
        return RelayWireCodec.decodePollResponse(response.body)
    }

    /**
     * Fetches time-limited TURN credentials from the relay's broker.
     *
     * The deployment holds the coturn static secret; the app only ever receives
     * short-lived per-device credentials. When TURN is not configured the relay
     * answers `enabled:false` and this returns null so the caller can fail with
     * [TransportErrorCodes.TURN_NOT_CONFIGURED] instead of pretending.
     */
    suspend fun fetchTurnCredentials(): TurnCredentials? {
        // The broker only serves registered devices; without registration this
        // would be a 401 and we would silently lose TURN, so say so.
        if (!registered) {
            lastError = "relay_not_registered"
            return null
        }
        val path = "/v2/ice"
        val response = client.getSigned(
            url = endpoint.http(path),
            headers = identity.headers("GET", path, "")
        )
        if (response == null) {
            lastError = TransportErrorCodes.RELAY_UNAVAILABLE
            return null
        }
        if (!response.isSuccess) {
            lastError = RelayWireCodec.extractString(response.body, "error")
                ?: TransportErrorCodes.RELAY_UNAVAILABLE
            return null
        }
        if (!response.body.contains("\"enabled\":true")) {
            lastError = RelayWireCodec.extractString(response.body, "error")
                ?: TransportErrorCodes.TURN_NOT_CONFIGURED
            return null
        }
        val urls = RelayWireCodec.extractStringArray(response.body, "urls")
        if (urls.isEmpty()) {
            lastError = TransportErrorCodes.TURN_NOT_CONFIGURED
            return null
        }
        lastError = null
        return TurnCredentials(
            urls = urls,
            username = RelayWireCodec.extractString(response.body, "username").orEmpty(),
            credential = RelayWireCodec.extractString(response.body, "credential").orEmpty(),
            expiresAt = RelayWireCodec.extractLong(response.body, "expiresAt") ?: 0L
        )
    }

    override fun close() = Unit
}

/** Short-lived TURN credentials vended by the deployment's relay. */
data class TurnCredentials(
    val urls: List<String>,
    val username: String,
    val credential: String,
    val expiresAt: Long
) {
    /** Converts to an ICE config the WebRTC layer can consume directly. */
    fun toIceConfig(base: IceServerConfig = IceServerConfig()): IceServerConfig = base.copy(
        turnEntries = base.turnEntries + urls.map {
            IceServerEntry(url = it, username = username, credential = credential)
        }
    )
}

/** One envelope retrieved from the relay queue. */
data class RelayedEnvelope(
    val from: String,
    val sessionId: String,
    val nonce: String,
    val sequence: Long,
    val timestamp: Long,
    val ciphertext: String,
    val messageId: String,
    val type: Int
) {
    fun toEnvelope(): SecureEnvelope? = RelayWireCodec.envelopeFromPoll(this)
}

/** Adds signed POST/GET to the transport-agnostic client port. */
interface SignedTransportHttpClient : TransportHttpClient {
    fun postSigned(url: String, body: String, headers: Map<String, String>, contentType: String): HttpResponse?
    fun getSigned(url: String, headers: Map<String, String>): HttpResponse?
}
