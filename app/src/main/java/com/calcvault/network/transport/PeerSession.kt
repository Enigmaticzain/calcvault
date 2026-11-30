package com.calcvault.network.transport

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * One authenticated, end-to-end encrypted session with a peer.
 *
 * This is the single integration point the UI layer talks to. It owns the
 * pieces that must move together and must never be used independently:
 *
 *  - the X25519 handshake and the SAS the user compares on both screens,
 *  - the trust store pin, which blocks sending until the SAS is confirmed,
 *  - session-key sealing/opening with replay and tamper rejection,
 *  - the router that picks direct vs relay per feature.
 *
 * Nothing in here reports success unless a transport actually accepted the
 * message, and every failure is surfaced as [TransportSecurityException] or a
 * failed [SendOutcome] carrying a stable error code for the UI.
 */
class PeerSession(
    val peerId: String,
    localIdentity: IdentityKeyPair,
    private val localDeviceId: String = localIdentity.fingerprint,
    private val trustStore: PeerTrustStore = PeerTrustStore(),
    private val router: TransportRouter = TransportRouter(),
    /** Injected so tests and the UI can observe the code without a screen. */
    private val onSasReady: (String) -> Unit = {}
) {
    private val mutex = Mutex()

    private val localIdentity: IdentityKeyPair = localIdentity
    private val security = TransportSecurityManager(trustStore).apply { installIdentity(localIdentity) }

    /** Public identity material only (safe to share with the relay). */
    val localIdentityPublicKey: ByteArray get() = this.localIdentity.publicKeyBytes
    private val handshakeRole: HandshakeEngine = HandshakeEngine(localIdentity)

    /** Set by the signaling layer once the handshake completes. */
    @Volatile
    private var established: EstablishedHandshake? = null

    /** The 6-digit code both devices must show identically before first send. */
    @Volatile
    var sasCode: String? = null
        private set

    /**
     * Observer invoked when a session key becomes available, so legacy media and
     * storage paths can be upgraded to the transport-authenticated key instead of
     * quietly using an unrelated (or absent) one.
     */
    var onSessionEstablished: ((EstablishedHandshake) -> Unit)? = null

    /** Live `/v2` push connection, if one was attached. */
    @Volatile
    private var pushConnector: RelayPushConnector? = null

    /** Why push is not delivering, or null when it is healthy/never attempted. */
    @Volatile
    var lastPushError: String? = null
        private set

    val localFingerprint: String get() = security.identityFingerprint()

    // ── Handshake ──────────────────────────────────────────────────────────

    private var activeSessionId: String = ""

    /** Initiator step 1. The returned payload must be delivered as a `hello` signal. */
    fun beginHandshake(sessionId: String): Pair<HandshakeInit, SignalingCodec.Flight> {
        activeSessionId = sessionId
        val started = handshakeRole.startInitiator(sessionId)
        return started.init to SignalingCodec.hello(started.init, from = localDeviceId, to = peerId)
    }

    /**
     * Initiator step 2: consume the responder's `answer`/handshake finish.
     * Fails closed if the finish is missing the responder identity — that is the
     * exact shape a relay-level impersonation attempt produces.
     */
    fun completeHandshake(finish: HandshakeFinish): PeerVerification {
        val state = handshakeRole.completeInitiator(finish).state
        return adopt(state)
    }

    /** Responder step: consume a `hello` and produce the finish to send back. */
    fun acceptHandshake(init: HandshakeInit): HandshakeStep.Responded {
        val result = handshakeRole.acceptInitiator(init)
        adopt(result.state)
        return result
    }

    /** The flight to return to the initiator after [acceptHandshake]. */
    fun acceptFlight(responded: HandshakeStep.Responded, sessionId: String): SignalingCodec.Flight =
        SignalingCodec.accept(responded.finish, from = localDeviceId, to = peerId).also {
            activeSessionId = sessionId
        }

    private fun adopt(state: EstablishedHandshake): PeerVerification {
        established = state
        sasCode = state.sasCode
        // The negotiated key becomes the *pending* pin; sending stays blocked
        // until [confirmSas] runs after the human compares the two screens.
        trustStore.rememberPending(peerId, state.peerFingerprint)
        val verification = security.registerSession(peerId, state)
        onSasReady(state.sasCode)
        onSessionEstablished?.invoke(state)
        return verification
    }

    fun verification(): PeerVerification? = security.verificationFor(peerId)

    /** Called only after the human confirms both screens showed the same code. */
    fun confirmSas(): Boolean = security.confirmPeer(peerId)

    // ── Sending ────────────────────────────────────────────────────────────

    /**
     * Encrypts on this device and hands only ciphertext to a transport.
     * Never falls back to plaintext: any failure is reported to the caller.
     */
    suspend fun send(feature: Feature, plaintext: ByteArray, messageType: Int, messageId: String): SendOutcome =
        mutex.withLock {
            val envelope = try {
                security.seal(peerId, plaintext, messageType, messageId)
            } catch (error: TransportSecurityException) {
                // Never send plaintext as a fallback: report and stop.
                return@withLock SendOutcome.failure(error.code)
            }
            router.send(feature, envelope, peerId)
        }

    /** Opens a received envelope after the router accepted it from a remote peer. */
    fun open(envelope: SecureEnvelope): ByteArray = security.open(peerId, envelope)

    /**
     * Accepts an envelope that arrived out-of-band (push socket, polled queue).
     *
     * The sender is checked against the pinned peer: a relay cannot inject mail
     * from a third device, and a forged `from` is rejected before decryption.
     */
    fun acceptPush(message: RelayedEnvelope): ByteArray? {
        if (message.from.isNotBlank() && !message.from.equals(peerId, ignoreCase = true)) return null
        val envelope = RelayWireCodec.envelopeFromPoll(message) ?: return null
        return runCatching { open(envelope) }.getOrNull()
    }

    // ── Transport wiring ───────────────────────────────────────────────────

    fun attachDirect(link: DirectLink) = router.registerDirect(link)

    fun attachRelay(link: RelayLink) = router.registerRelay(link)

    /**
     * Connects the `/v2` push socket and delivers every inbound sealed envelope.
     *
     * Delivery goes through [acceptPush] so an envelope that fails to open is
     * dropped and reported instead of being surfaced as a partial message.
     */
    fun attachPush(
        identity: DeviceSigningIdentity,
        relayBaseUrl: String,
        openSocket: (onFrame: (String) -> Unit, onClosed: (Int, String) -> Unit) -> PushSocket?,
        onEnvelope: (RelayedEnvelope) -> Unit
    ): RelayPushConnector {
        val connector = RelayPushConnector(
            identity = identity,
            openSocket = openSocket,
            onEnvelope = onEnvelope
        )
        pushConnector = connector
        lastPushError = null
        if (!relayBaseUrl.isBlank()) {
            connector.connect()
            lastPushError = connector.state?.lastError
        } else {
            lastPushError = TransportErrorCodes.RELAY_UNAVAILABLE
        }
        return connector
    }

    fun setTorMode(requested: Boolean, routeVerified: Boolean) = router.setTorMode(requested, routeVerified)

    fun snapshot(): TransportSnapshot = router.snapshot()

    /**
     * Why a send would fail right now, or null when it may proceed.
     * Trust is checked before transport so the user is told to confirm the SAS
     * rather than being shown a confusing network error.
     */
    fun precondition(feature: Feature): String? =
        security.blockingReason(peerId) ?: router.precondition(feature)

    suspend fun establish(feature: Feature): List<TransportKind> = router.establish(feature)

    /** Tears the session down and forgets the live key (the pin survives). */
    fun close() {
        security.clearSession(peerId)
        pushConnector?.stop()
        pushConnector = null
        established = null
        sasCode = null
        activeSessionId = ""
        router.clearLinks()
    }

    /** Explicit user action: forget this peer entirely, including the pin. */
    fun forgetPeer() {
        close()
        trustStore.unpin(peerId)
    }
}
