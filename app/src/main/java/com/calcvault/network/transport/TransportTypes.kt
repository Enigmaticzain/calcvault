package com.calcvault.network.transport

/**
 * Per-feature transport types.
 *
 * CalcVault does not push every feature through the same pipe:
 * chat/files/sync are delay tolerant and may fall back to an encrypted relay,
 * calls and screen sharing need a direct media path (WebRTC) and are never
 * relayed through the signaling server.
 */
enum class Feature(val wireName: String) {
    CONTROL("control"),
    CHAT("chat"),
    FILES("files"),
    SYNC("sync"),
    CALLS("calls"),
    SCREEN_SHARE("screen");

    companion object {
        fun fromWire(value: String?): Feature? =
            entries.firstOrNull { it.wireName.equals(value?.trim(), ignoreCase = true) }
    }
}

/** Direct peer-to-peer paths, in preference order. */
enum class DirectPath(val wireName: String) {
    /** WebRTC data channel (ICE/STUN/TURN). Works across NATs when TURN is configured. */
    WEBRTC("webrtc"),

    /** Encrypted TCP link to a LAN address discovered by the authenticated signaling channel. */
    LAN_TCP("lan_tcp")
}

/** Relay paths used only when no direct path is available. */
enum class RelayPath(val wireName: String) {
    /** Authenticated WSS relay (push, low latency). */
    WEBSOCKET("wss"),

    /** Authenticated HTTPS long-poll relay (works when WSS is blocked). */
    HTTP_POLL("https")
}

/** Concrete transport that carried (or will carry) a payload. */
enum class TransportKind(val wireName: String) {
    DIRECT_WEBRTC("direct_webrtc"),
    DIRECT_LAN_TCP("direct_lan_tcp"),
    RELAY_WS("relay_wss"),
    RELAY_HTTP("relay_https"),
    NONE("none");

    val isDirect: Boolean
        get() = this == DIRECT_WEBRTC || this == DIRECT_LAN_TCP

    val isRelay: Boolean
        get() = this == RELAY_WS || this == RELAY_HTTP

    companion object {
        fun fromDirect(path: DirectPath): TransportKind = when (path) {
            DirectPath.WEBRTC -> DIRECT_WEBRTC
            DirectPath.LAN_TCP -> DIRECT_LAN_TCP
        }

        fun fromRelay(path: RelayPath): TransportKind = when (path) {
            RelayPath.WEBSOCKET -> RELAY_WS
            RelayPath.HTTP_POLL -> RELAY_HTTP
        }
    }
}

/**
 * Transport selection policy for one feature.
 *
 * @param directOrder direct paths to try, in order
 * @param relayOrder relay paths to try, in order
 * @param allowRelayFallback when false the feature fails instead of relaying
 * @param allowTor whether the feature may run in Tor-only mode at all
 */
data class TransportPolicy(
    val directOrder: List<DirectPath>,
    val relayOrder: List<RelayPath>,
    val allowRelayFallback: Boolean,
    val allowTor: Boolean
)

object TransportPolicies {

    private val mediaDirect = listOf(DirectPath.WEBRTC)
    private val dataDirect = listOf(DirectPath.WEBRTC, DirectPath.LAN_TCP)
    private val relayOrder = listOf(RelayPath.WEBSOCKET, RelayPath.HTTP_POLL)

    val CONTROL = TransportPolicy(
        directOrder = dataDirect,
        relayOrder = relayOrder,
        allowRelayFallback = true,
        allowTor = true
    )

    val CHAT = TransportPolicy(
        directOrder = dataDirect,
        relayOrder = relayOrder,
        allowRelayFallback = true,
        allowTor = true
    )

    val FILES = TransportPolicy(
        directOrder = dataDirect,
        relayOrder = relayOrder,
        allowRelayFallback = true,
        allowTor = true
    )

    val SYNC = TransportPolicy(
        directOrder = dataDirect,
        relayOrder = relayOrder,
        allowRelayFallback = true,
        allowTor = true
    )

    /** Calls must be direct; a relay is never allowed to carry live media. */
    val CALLS = TransportPolicy(
        directOrder = mediaDirect,
        relayOrder = emptyList(),
        allowRelayFallback = false,
        allowTor = false
    )

    /** Screen sharing must be direct and is never available in Tor-only mode. */
    val SCREEN_SHARE = TransportPolicy(
        directOrder = mediaDirect,
        relayOrder = emptyList(),
        allowRelayFallback = false,
        allowTor = false
    )

    fun forFeature(feature: Feature): TransportPolicy = when (feature) {
        Feature.CONTROL -> CONTROL
        Feature.CHAT -> CHAT
        Feature.FILES -> FILES
        Feature.SYNC -> SYNC
        Feature.CALLS -> CALLS
        Feature.SCREEN_SHARE -> SCREEN_SHARE
    }
}

/** Result of attempting to deliver one envelope. Never claims success without a transport. */
data class SendOutcome(
    val delivered: Boolean,
    val transport: TransportKind?,
    val error: String? = null
) {
    companion object {
        fun success(transport: TransportKind) = SendOutcome(delivered = true, transport = transport)
        fun failure(error: String) = SendOutcome(delivered = false, transport = null, error = error)
    }
}

/** Stable transport error codes surfaced to the UI and the tests. */
object TransportErrorCodes {
    const val NO_SESSION = "e2e_session_unavailable"
    const val HANDSHAKE_FAILED = "handshake_failed"
    const val PEER_NOT_VERIFIED = "peer_not_verified"
    const val IDENTITY_CHANGED = "identity_changed"
    const val ENCRYPT_FAILED = "encrypt_failed"
    const val DECRYPT_FAILED = "decrypt_failed"
    const val REPLAY_REJECTED = "replay_rejected"
    const val DIRECT_UNAVAILABLE = "direct_unavailable"
    const val RELAY_UNAVAILABLE = "relay_unavailable"
    const val TURN_NOT_CONFIGURED = "turn_not_configured"
    const val TOR_UNAVAILABLE = "tor_unavailable"
    const val TOR_UNSUPPORTED_FEATURE = "tor_unsupported_feature"
    const val NO_TRANSPORT = "no_transport_available"
    const val STORAGE_LOCKED = "storage_locked"
    const val MALFORMED_FRAME = "malformed_frame"
    const val AUTH_REQUIRED = "auth_required"
    const val AUTH_FAILED = "auth_failed"
    const val STALE_TIMESTAMP = "stale_timestamp"
    const val NONCE_REUSED = "nonce_reused"
}
