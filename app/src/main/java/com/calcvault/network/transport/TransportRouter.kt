package com.calcvault.network.transport

import java.util.concurrent.atomic.AtomicBoolean

/**
 * A single direct path to the peer.
 *
 * Implementations must only report [connected] after the underlying channel is
 * actually usable. A "connecting" link is never treated as delivered.
 */
interface DirectLink {
    val kind: TransportKind
    val connected: Boolean

    /** Attempt to bring the link up. Must not throw for ordinary network failures. */
    suspend fun connect(timeoutMs: Long): Boolean

    /** Sends one already-sealed envelope. Returns true only when the peer link accepted it. */
    suspend fun send(envelope: SecureEnvelope): Boolean

    fun close()
}

/**
 * A relay path. Relays never see plaintext: they receive the [SecureEnvelope]
 * bytes and their acknowledgement is keyed by the public envelope nonce.
 */
interface RelayLink {
    val kind: TransportKind
    val available: Boolean

    /** Publishes an envelope. The acknowledgement reports what the relay accepted. */
    suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck

    fun close()
}

data class RelayAck(
    val accepted: Boolean,
    val duplicate: Boolean = false,
    val expiresAt: Long = 0L,
    val error: String? = null
) {
    companion object {
        fun accepted(expiresAt: Long) = RelayAck(accepted = true, expiresAt = expiresAt)
        fun duplicate() = RelayAck(accepted = true, duplicate = true)
        fun rejected(error: String) = RelayAck(accepted = false, error = error)
    }
}

/** Snapshot of what the router currently has available. Consumed by the UI status line. */
data class TransportSnapshot(
    val webRtcConnected: Boolean = false,
    val lanConnected: Boolean = false,
    val relayAvailable: Boolean = false,
    val torActive: Boolean = false,
    val torVerified: Boolean = false,
    val lastError: String? = null
) {
    val directAvailable: Boolean
        get() = webRtcConnected || lanConnected
}

/**
 * Chooses a transport per feature.
 *
 * Rules (all enforced here, not in the callers):
 *  - Tor-only mode: media features are refused outright, no direct path is ever
 *    attempted (prevents WebRTC/STUN/UDP/DNS IP leaks), only relay paths are used.
 *  - Media features (calls, screen share) may only use direct paths.
 *  - Chat/files/sync may fall back to the relay only if the policy allows it.
 *  - Nothing is reported as delivered unless a transport actually accepted it.
 */
class TransportRouter(
    private val policies: Map<Feature, TransportPolicy> =
        Feature.entries.associateWith { TransportPolicies.forFeature(it) }
) {
    private val directLinks = java.util.concurrent.CopyOnWriteArrayList<DirectLink>()
    private val relayLinks = java.util.concurrent.CopyOnWriteArrayList<RelayLink>()
    private var torActive = false
    private var torVerified = false
    private var lastError: String? = null
    private val directAttempted = AtomicBoolean(false)

    private companion object {
        const val DIRECT_SEND_CONNECT_TIMEOUT_MS = 5_000L
    }

    fun policyFor(feature: Feature): TransportPolicy = policies[feature] ?: TransportPolicies.forFeature(feature)

    fun registerDirect(link: DirectLink) {
        directLinks.add(link)
    }

    fun registerRelay(link: RelayLink) {
        relayLinks.add(link)
    }

    fun clearLinks() {
        directLinks.forEach { runCatching { it.close() } }
        directLinks.clear()
        relayLinks.forEach { runCatching { it.close() } }
        relayLinks.clear()
        directAttempted.set(false)
    }

    /**
     * Tor mode is only honoured as *active* when a route was verified. If Tor is
     * requested but not verified the router refuses to use any transport rather
     * than silently falling back to direct networking.
     */
    fun setTorMode(requested: Boolean, routeVerified: Boolean) {
        torActive = requested
        torVerified = requested && routeVerified
        if (requested && !routeVerified) {
            lastError = TransportErrorCodes.TOR_UNAVAILABLE
        } else if (lastError == TransportErrorCodes.TOR_UNAVAILABLE) {
            lastError = null
        }
    }

    fun snapshot(relayAvailable: Boolean = relayLinks.any { it.available }): TransportSnapshot = TransportSnapshot(
        webRtcConnected = directLinks.any { it.kind == TransportKind.DIRECT_WEBRTC && it.connected },
        lanConnected = directLinks.any { it.kind == TransportKind.DIRECT_LAN_TCP && it.connected },
        relayAvailable = relayAvailable,
        torActive = torActive,
        torVerified = torVerified,
        lastError = lastError
    )

    /**
     * Fails before any network activity when Tor was requested but the route is
     * not verified. This is the "fail closed" gate for Tor-only mode.
     */
    fun precondition(feature: Feature): String? {
        if (torActive && !torVerified) return TransportErrorCodes.TOR_UNAVAILABLE
        val policy = policyFor(feature)
        if (torActive && !policy.allowTor) return TransportErrorCodes.TOR_UNSUPPORTED_FEATURE
        return null
    }

    /**
     * Establishes the best available path for a feature.
     *
     * Returns the transport kinds now usable for this feature, in preference
     * order. An empty list means "cannot send" — callers must surface the error.
     */
    suspend fun establish(feature: Feature, connectTimeoutMs: Long = 8_000): List<TransportKind> {
        precondition(feature)?.let {
            lastError = it
            return emptyList()
        }
        val policy = policyFor(feature)
        val usable = mutableListOf<TransportKind>()

        // In Tor-only mode direct links are never touched, not even to test them.
        if (!torActive) {
            for (path in policy.directOrder) {
                if (path == DirectPath.WEBRTC && policy.directOrder.contains(DirectPath.WEBRTC)) {
                    directAttempted.set(true)
                }
                val link = directLinks.firstOrNull { it.kind == TransportKind.fromDirect(path) } ?: continue
                if (link.connected || runCatching { link.connect(connectTimeoutMs) }.getOrDefault(false)) {
                    if (link.connected) usable.add(link.kind)
                }
            }
        }

        if (usable.isEmpty() && policy.allowRelayFallback) {
            usable.addAll(availableRelays(policy, feature))
        }

        if (usable.isEmpty()) {
            lastError = when {
                torActive -> TransportErrorCodes.TOR_UNAVAILABLE
                policy.allowRelayFallback -> TransportErrorCodes.NO_TRANSPORT
                policy.directOrder == emptyList<DirectPath>() -> TransportErrorCodes.DIRECT_UNAVAILABLE
                feature == Feature.CALLS || feature == Feature.SCREEN_SHARE -> TransportErrorCodes.TURN_NOT_CONFIGURED
                else -> TransportErrorCodes.DIRECT_UNAVAILABLE
            }
        } else {
            lastError = null
        }
        return usable
    }

    /** True when a direct path was ever attempted for media (drives TURN guidance). */
    fun hasAttemptedDirect(): Boolean = directAttempted.get()

    private fun availableRelays(policy: TransportPolicy, feature: Feature): List<TransportKind> {
        val allowed = if (torActive) {
            policy.relayOrder.filter { it == RelayPath.WEBSOCKET || it == RelayPath.HTTP_POLL }
        } else {
            policy.relayOrder
        }
        return allowed.mapNotNull { path ->
            val link = relayLinks.firstOrNull {
                it.kind == TransportKind.fromRelay(path) && it.available
            } ?: return@mapNotNull null
            link.kind
        }
    }

    /**
     * Delivers an already-sealed envelope using only transports allowed for the
     * feature. Returns a failure (never a fake success) when nothing is usable.
     */
    suspend fun send(feature: Feature, envelope: SecureEnvelope, recipientId: String): SendOutcome {
        precondition(feature)?.let { return SendOutcome.failure(it) }
        val policy = policyFor(feature)

        if (!torActive) {
            for (path in policy.directOrder) {
                val kind = TransportKind.fromDirect(path)
                val link = directLinks.firstOrNull { it.kind == kind } ?: continue
                // A registered-but-idle link is brought up here so callers do not
                // have to care about connection timing; it still counts as
                // delivered only after send() returns true.
                val ready = link.connected ||
                    runCatching { link.connect(DIRECT_SEND_CONNECT_TIMEOUT_MS) }.getOrDefault(false)
                if (!ready) continue
                if (runCatching { link.send(envelope) }.getOrDefault(false)) {
                    return SendOutcome.success(kind)
                }
            }
        }

        if (!policy.allowRelayFallback) {
            return SendOutcome.failure(
                if (torActive) TransportErrorCodes.TOR_UNSUPPORTED_FEATURE else TransportErrorCodes.DIRECT_UNAVAILABLE
            )
        }

        if (torActive && !torVerified) return SendOutcome.failure(TransportErrorCodes.TOR_UNAVAILABLE)

        for (path in policy.relayOrder) {
            val kind = TransportKind.fromRelay(path)
            val link = relayLinks.firstOrNull { it.kind == kind && it.available } ?: continue
            val ack = runCatching { link.publish(envelope, recipientId) }.getOrNull()
            if (ack != null && ack.accepted) {
                return SendOutcome.success(kind)
            }
            if (ack?.error != null) lastError = ack.error
        }

        return SendOutcome.failure(TransportErrorCodes.RELAY_UNAVAILABLE)
    }
}

/**
 * Optional Tor routing gate.
 *
 * A Tor route counts as verified only when a real request to the hidden service
 * (or SOCKS-verified echo endpoint) succeeds through the proxy. Anything else
 * leaves [verified] false, which makes Tor-only mode fail closed.
 */
class TorRoutingGate(
    private val socksHost: String,
    private val socksPort: Int,
    private val onionTarget: String,
    private val probe: (host: String, port: Int) -> Boolean
) {
    @Volatile
    var verified: Boolean = false
        private set

    @Volatile
    var lastProbeAt: Long = 0L
        private set

    fun verify(): Boolean {
        val ok = runCatching { probe(socksHost, socksPort) }.getOrDefault(false)
        verified = ok && socksHost.isNotBlank() && socksPort in 1..65535
        lastProbeAt = System.currentTimeMillis()
        return verified
    }

    /** Tor-only traffic is relayed through the onion target; never direct. */
    fun relayEndpoint(): String? = if (verified && onionTarget.isNotBlank()) onionTarget else null

    fun requireVerified(): String? = if (verified) null else TransportErrorCodes.TOR_UNAVAILABLE
}
