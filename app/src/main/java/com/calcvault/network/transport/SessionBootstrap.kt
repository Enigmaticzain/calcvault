package com.calcvault.network.transport

import org.json.JSONObject

/**
 * Drives the authenticated session handshake over the existing signaling channel.
 *
 * The signaling server is only a post office: it forwards these frames verbatim
 * and cannot forge the handshake (it would have to produce a matching SAS on
 * both screens, which the users compare out of band).
 *
 * Frames (all inside the existing `sendControlSignal` envelope):
 *  - `transport_hello`  initiator identity + ephemeral key
 *  - `transport_accept` responder finish (ephemeral + identity key)
 *  - `transport_confirm` "I saw the same code" — both sides must send it
 *
 * Nothing here reports the session as usable until the local user confirms the
 * SAS in the UI (see [confirmSas]); until then [PeerSession.send] fails closed
 * with `peer_not_verified`.
 */
class SessionBootstrap(
    private val session: PeerSession,
    /** Sends one signaling frame. Returns false when the channel is down. */
    private val sendSignal: (type: String, payload: JSONObject) -> Boolean,
    /** Called on the main thread when a SAS must be shown to the user. */
    private val onSasAvailable: (sasCode: String) -> Unit
) {
    @Volatile
    private var peerConfirmed = false

    @Volatile
    private var started = false

    fun isReady(): Boolean = session.verification() is PeerVerification.Verified && peerConfirmed

    /** Initiator: kick off the handshake. Safe to call repeatedly. */
    fun startAsInitiator(sessionId: String = "transport-" + System.currentTimeMillis()): Boolean {
        if (started) return false
        started = true
        val (init, flight) = session.beginHandshake(sessionId)
        val sent = sendSignal(
            TYPE_HELLO,
            JSONObject().apply {
                put("sid", init.sessionId)
                put("idk", b64(init.identityPublicKey))
                put("eph", b64(init.ephemeralPublicKey))
                put("ts", init.timestamp)
            }
        )
        if (!sent) started = false
        return sent
    }

    /**
     * Handles a transport frame. Returns true when it belonged to this layer.
     * Any malformed frame is ignored (and therefore cannot establish a session).
     */
    fun handle(type: String, payload: JSONObject): Boolean = when (type) {
        TYPE_HELLO -> {
            handleHello(payload)
            true
        }
        TYPE_ACCEPT -> {
            handleAccept(payload)
            true
        }
        TYPE_CONFIRM -> {
            peerConfirmed = true
            true
        }
        else -> false
    }

    private fun handleHello(payload: JSONObject) {
        val sessionId = payload.optString("sid")
        val identityKey = decode(payload.optString("idk")) ?: return
        val ephemeralKey = decode(payload.optString("eph")) ?: return
        if (sessionId.isBlank()) return

        val init = HandshakeInit(
            sessionId = sessionId,
            identityPublicKey = identityKey,
            ephemeralPublicKey = ephemeralKey,
            timestamp = payload.optLong("ts", System.currentTimeMillis())
        )
        val responded = runCatching { session.acceptHandshake(init) }.getOrNull() ?: return
        val flight = session.acceptFlight(responded, sessionId)
        sendSignal(
            TYPE_ACCEPT,
            JSONObject().apply {
                put("sid", sessionId)
                put("eph", b64(responded.finish.ephemeralPublicKey))
                put("idk", b64(responded.finish.identityPublicKey))
            }
        )
        session.sasCode?.let(onSasAvailable)
    }

    private fun handleAccept(payload: JSONObject) {
        val sessionId = payload.optString("sid").ifBlank { "transport" }
        val ephemeralKey = decode(payload.optString("eph")) ?: return
        val identityKey = decode(payload.optString("idk")) ?: return

        val finish = HandshakeFinish(sessionId, ephemeralKey, identityKey)
        val verification = runCatching { session.completeHandshake(finish) }.getOrNull() ?: return
        // A changed identity must never silently re-establish; the UI shows it.
        if (verification is PeerVerification.Verified) {
            // Already pinned and unchanged: no SAS prompt needed.
            peerConfirmed = true
        }
        session.sasCode?.let(onSasAvailable)
    }

    /**
     * Called only when the user says "the codes match".
     * Pins the key and tells the peer we agree.
     */
    fun confirmSas(): Boolean {
        if (!session.confirmSas()) return false
        sendSignal(TYPE_CONFIRM, JSONObject())
        return true
    }

    /** True when the local user must still confirm the code. */
    fun awaitingLocalConfirmation(): Boolean = session.verification() is PeerVerification.Unverified

    private fun b64(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

    private fun decode(value: String): ByteArray? {
        if (value.isBlank()) return null
        return runCatching { java.util.Base64.getDecoder().decode(value) }.getOrNull()
    }

    companion object {
        const val TYPE_HELLO = "transport_hello"
        const val TYPE_ACCEPT = "transport_accept"
        const val TYPE_CONFIRM = "transport_confirm"

        fun isTransportSignal(type: String?): Boolean =
            type == TYPE_HELLO || type == TYPE_ACCEPT || type == TYPE_CONFIRM
    }
}
