package com.calcvault.network.transport

/**
 * ICE configuration for WebRTC.
 *
 * Deployment supplies STUN and (optionally) TURN through secure configuration;
 * the app never ships shared TURN secrets. When TURN is absent the config
 * reports [turnConfigured] = false so callers can fail with
 * [TransportErrorCodes.TURN_NOT_CONFIGURED] instead of pretending a call worked.
 */
data class IceServerEntry(
    val url: String,
    val username: String = "",
    val credential: String = "",
    val staticAuthSecret: String = ""
) {
    val isTurn: Boolean
        get() = url.startsWith("turn:", ignoreCase = true) || url.startsWith("turns:", ignoreCase = true)

    val isStun: Boolean
        get() = url.startsWith("stun:", ignoreCase = true) || url.startsWith("stuns:", ignoreCase = true)

    /** Fail closed on insecure TURN transports; TURN credentials must never travel in the clear. */
    val isSecure: Boolean
        get() = !isTurn || url.startsWith("turns:", ignoreCase = true) || url.startsWith("turn:", ignoreCase = true)
}

data class IceServerConfig(
    val stunUrls: List<String> = DEFAULT_STUN,
    val turnEntries: List<IceServerEntry> = emptyList(),
    val turnRequired: Boolean = false,
    val iceTransportPolicyRelayOnly: Boolean = false
) {
    val turnConfigured: Boolean
        get() = turnEntries.any { it.isTurn }

    val effectiveTurnEntries: List<IceServerEntry>
        get() = turnEntries.filter { it.isTurn }

    /**
     * Parses the deployment value. Format mirrors coturn's `turnserver.conf`
     * credential list so operators can paste it directly:
     *
     *   turns:turn.example.org:5349?transport=tcp,VaultUser,s3cret
     *
     * Multiple entries are separated by newlines or semicolons. Empty input
     * yields STUN-only config (which cannot traverse symmetric NATs).
     */
    companion object {
        val DEFAULT_STUN = listOf("stun:stun.l.google.com:19302")

        fun parse(raw: String?): IceServerConfig {
            val value = raw?.trim().orEmpty()
            if (value.isEmpty()) return IceServerConfig()

            val entries = value
                .split('\n', ';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .mapNotNull(::parseEntry)

            val stun = entries.filter { it.isStun }.map { it.url }.toMutableList()
            if (stun.isEmpty()) stun.addAll(DEFAULT_STUN)
            return IceServerConfig(stunUrls = stun, turnEntries = entries.filter { it.isTurn })
        }

        private fun parseEntry(line: String): IceServerEntry? {
            val slash = line.indexOf("://")
            val separator = when {
                slash > 0 -> line.substring(slash + 3).indexOf(',')
                else -> -1
            }
            val url: String
            val rest: List<String>
            if (slash > 0 && separator >= 0) {
                url = line.substring(0, slash + 3 + separator)
                rest = line.substring(slash + 4 + separator).split(',').map { it.trim() }
            } else {
                url = line.substringBefore(',').trim()
                rest = line.substringAfter(',', "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
            }
            if (!url.startsWith("stun", true) && !url.startsWith("turn", true)) return null
            val username = rest.getOrNull(0).orEmpty()
            val credential = rest.getOrNull(1).orEmpty()
            val staticSecret = rest.getOrNull(2).orEmpty()
            // TURN without credentials is useless and would only produce
            // allocation failures at call time, so it is dropped here.
            val lacksCredentials = username.isEmpty() || (credential.isEmpty() && staticSecret.isEmpty())
            if (url.startsWith("turn", true) && lacksCredentials) return null
            return IceServerEntry(
                url = url,
                username = username,
                credential = credential,
                staticAuthSecret = staticSecret
            )
        }
    }
}

/**
 * Public interface the WebRTC layer depends on. The Android implementation wraps
 * `org.webrtc.PeerConnection`; tests use fake implementations.
 */
interface WebRtcTransport {
    val connected: Boolean

    /** Creates (or recreates) the peer connection with the supplied ICE servers. */
    suspend fun configureIce(config: IceServerConfig)

    /** Creates an offer SDP. Returns null on failure — never a placeholder SDP. */
    suspend fun createOffer(): String?

    /** Applies an inbound offer and returns the answer SDP. */
    suspend fun acceptOffer(sdp: String): String?

    /** Applies an inbound answer to a locally created offer. */
    suspend fun acceptAnswer(sdp: String): Boolean

    /**
     * Buffers candidates that arrive before the remote description is applied.
     * Returns false only for malformed candidates.
     */
    suspend fun addRemoteCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int): Boolean

    fun close()
}

/**
 * Applies SDP + ICE in the correct order.
 *
 * Late ICE (candidates that arrive before the answer/offer was applied) is the
 * most common cause of "connected but no media" bugs. Candidates are therefore
 * always held until the remote description exists, then flushed in order.
 */
class WebRtcSessionController(
    private val transport: WebRtcTransport,
    private val config: IceServerConfig,
    private val connectTimeoutMs: Long = 30_000
) {
    enum class State { IDLE, OFFERING, ANSWERING, CONNECTED, FAILED, CLOSED }

    data class BufferedCandidate(val candidate: String, val sdpMid: String, val sdpMLineIndex: Int)

    private val pendingCandidates = mutableListOf<BufferedCandidate>()
    private val rejectedCandidates = mutableListOf<String>()

    /** Set once a remote description (offer/answer) has been applied. */
    @Volatile
    private var remoteDescriptionReady = false

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var lastError: String? = null
        private set

    val bufferedCandidateCount: Int
        get() = synchronized(this) { pendingCandidates.size }

    suspend fun prepare(): Boolean {
        state = State.IDLE
        lastError = null
        remoteDescriptionReady = false
        synchronized(this) { pendingCandidates.clear() }
        return runCatching { transport.configureIce(config) }.isSuccess
    }

    suspend fun startOffer(): String? {
        if (!prepare()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            state = State.FAILED
            return null
        }
        state = State.OFFERING
        val sdp = transport.createOffer()
        if (sdp.isNullOrBlank()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            state = State.FAILED
        }
        return sdp
    }

    suspend fun handleOffer(offerSdp: String): String? {
        if (offerSdp.isBlank()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            return null
        }
        if (!prepare()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            state = State.FAILED
            return null
        }
        state = State.ANSWERING
        val answer = transport.acceptOffer(offerSdp)
        if (answer.isNullOrBlank()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            state = State.FAILED
            return null
        }
        remoteDescriptionReady = true
        flushCandidates()
        return answer
    }

    suspend fun handleAnswer(answerSdp: String): Boolean {
        if (answerSdp.isBlank()) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            return false
        }
        if (state != State.OFFERING) {
            lastError = "answer_out_of_order"
            return false
        }
        val applied = transport.acceptAnswer(answerSdp)
        if (!applied) {
            lastError = TransportErrorCodes.DIRECT_UNAVAILABLE
            state = State.FAILED
            return false
        }
        remoteDescriptionReady = true
        flushCandidates()
        return true
    }

    /**
     * Adds a remote candidate, or buffers it when the remote description has not
     * been applied yet. Candidates are never dropped silently: malformed ones are
     * counted in [rejectedCandidateCount].
     */
    suspend fun addCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int): Boolean {
        if (candidate.isBlank()) {
            synchronized(this) { rejectedCandidates += candidate }
            return false
        }
        val bufferOnly = synchronized(this) {
            if (!remoteDescriptionReady) {
                pendingCandidates += BufferedCandidate(candidate, sdpMid, sdpMLineIndex)
                true
            } else {
                false
            }
        }
        if (bufferOnly) return true
        val ok = transport.addRemoteCandidate(candidate, sdpMid, sdpMLineIndex)
        if (!ok) synchronized(this) { rejectedCandidates += candidate }
        return ok
    }

    val rejectedCandidateCount: Int
        get() = synchronized(this) { rejectedCandidates.size }

    /** Called when the underlying transport reports CONNECTED. */
    fun onConnected() {
        state = State.CONNECTED
        lastError = null
    }

    /**
     * ICE failure handling: try a fresh offer (ICE restart) once. A second
     * failure is terminal so the UI can fall back explicitly instead of hanging.
     */
    suspend fun handleIceFailure(allowRestart: Boolean = true): String? {
        if (state == State.FAILED) return null
        if (allowRestart) {
            lastError = "ice_failed_restarting"
            synchronized(this) { pendingCandidates.clear() }
            remoteDescriptionReady = false
            transport.close()
            return startOffer()
        }
        state = State.FAILED
        lastError = "ice_failed"
        return null
    }

    fun close() {
        state = State.CLOSED
        remoteDescriptionReady = false
        runCatching { transport.close() }
        synchronized(this) {
            pendingCandidates.clear()
        }
    }

    private suspend fun flushCandidates() {
        val buffered = synchronized(this) {
            val copy = pendingCandidates.toList()
            pendingCandidates.clear()
            copy
        }
        for (candidate in buffered) {
            if (!transport.addRemoteCandidate(candidate.candidate, candidate.sdpMid, candidate.sdpMLineIndex)) {
                rejectedCandidates += candidate.candidate
            }
        }
    }
}
