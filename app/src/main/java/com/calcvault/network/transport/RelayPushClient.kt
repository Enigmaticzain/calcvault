package com.calcvault.network.transport

/**
 * Client side of the authenticated `/v2` push WebSocket.
 *
 * The relay is blind: it only ever forwards sealed envelopes. But a device still
 * has to prove which queue belongs to it, so the first frame on the socket is an
 * authentication frame signed with the same P-256 key used for HTTP:
 *
 * ```
 * {"type":"auth","deviceId":"…","ts":<ms>,"nonce":"…","sig":"<b64>"}
 * ```
 *
 * `sig` covers `canonical("WS", "/v2", ts, nonce, "")` — the empty body hash is
 * literal, the server signs nothing else on this channel.
 *
 * Everything in this file that matters for correctness is pure JVM so it can be
 * unit-tested without Android; [RelayPushSocketTransport] is the only part that
 * touches a real socket.
 */
object RelayPushProtocol {

    const val TYPE_AUTH = "auth"
    const val TYPE_AUTH_OK = "auth_ok"
    const val TYPE_ERROR = "error"
    const val TYPE_RELAY = "relay"
    const val TYPE_PUSH = "push"
    const val TYPE_ACK = "ack"
    const val TYPE_NACK = "nack"
    const val TYPE_PING = "ping"
    const val TYPE_PONG = "pong"

    /** Server closes with this code when the auth frame never arrived in time. */
    const val CLOSE_AUTH_REQUIRED = 4401
    const val CLOSE_AUTH_FAILED = 4403

    /** Builds the authentication frame. The nonce must be fresh for every connection. */
    fun authFrame(identity: DeviceSigningIdentity, now: Long = System.currentTimeMillis()): String {
        val nonce = DeviceSigningIdentity.newNonce()
        val signature = identity.sign(identity.canonical("WS", "/v2", now, nonce, ""))
        return buildString {
            append("{\"type\":\"").append(TYPE_AUTH).append("\",")
            append("\"deviceId\":\"").append(jsonEscape(identity.deviceId)).append("\",")
            append("\"ts\":").append(now).append(',')
            append("\"nonce\":\"").append(jsonEscape(nonce)).append("\",")
            append("\"sig\":\"").append(jsonEscape(signature)).append("\"}")
        }
    }

    /**
     * Classifies an inbound frame.
     *
     * Unknown frame types are reported as [PushFrame.Ignored] rather than being
     * treated as payloads: a relay must never be able to smuggle data into the
     * parser by inventing a frame type.
     */
    fun parseFrame(text: String): PushFrame {
        val type = RelayWireCodec.extractString(text, "type")?.lowercase() ?: return PushFrame.Ignored
        return when (type) {
            TYPE_AUTH_OK -> PushFrame.Authenticated
            TYPE_ERROR -> PushFrame.Error(
                RelayWireCodec.extractString(text, "code")
                    ?: RelayWireCodec.extractString(text, "error")
                    ?: TransportErrorCodes.AUTH_FAILED
            )
            // The server pushes stored envelopes as `{"type":"relay", …}`; the
            // aliases are tolerated so a future rename cannot silently drop mail.
            TYPE_RELAY, TYPE_PUSH, "message" -> {
                val envelope = RelayWireCodec.decodePolledObject(text)
                if (envelope == null) PushFrame.Error(TransportErrorCodes.MALFORMED_FRAME)
                else PushFrame.Envelope(envelope)
            }
            TYPE_ACK, TYPE_NACK -> PushFrame.Ignored
            TYPE_PING -> PushFrame.Ping
            TYPE_PONG -> PushFrame.Pong
            else -> PushFrame.Ignored
        }
    }

    private fun jsonEscape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}

/** A frame the push socket understands. */
sealed class PushFrame {
    data object Authenticated : PushFrame()
    data object Ping : PushFrame()
    data object Pong : PushFrame()
    data object Ignored : PushFrame()
    data class Error(val code: String) : PushFrame()
    data class Envelope(val message: RelayedEnvelope) : PushFrame()
}

/**
 * Heartbeat + auth bookkeeping, with no I/O of its own.
 *
 * Called from the socket callbacks; returns the frames that must be written back.
 * Keeping it here means the auth timeout and ping cadence are testable.
 */
class RelayPushSessionState(
    private val identity: DeviceSigningIdentity,
    private val hostTimeoutMs: Long = 45_000,
    private val now: () -> Long = System::currentTimeMillis
) {
    enum class Phase { CONNECTING, AUTHENTICATING, READY, CLOSED }

    @Volatile
    var phase: Phase = Phase.CONNECTING
        private set

    @Volatile
    var lastInboundAt: Long = 0L
        private set

    @Volatile
    var lastError: String? = null
        private set

    fun onOpen(): String {
        phase = Phase.AUTHENTICATING
        lastInboundAt = now()
        return RelayPushProtocol.authFrame(identity)
    }

    /**
     * Handles one inbound text frame. Returns the reply to send, if any.
     *
     * Authentication must complete before payload frames are surfaced, so a relay
     * cannot push data into an unauthenticated socket.
     */
    fun onText(text: String): PushResult {
        lastInboundAt = now()
        val frame = RelayPushProtocol.parseFrame(text)
        return when (frame) {
            is PushFrame.Authenticated -> {
                if (phase == Phase.CLOSED) PushResult.None
                else {
                    phase = Phase.READY
                    PushResult.None
                }
            }
            is PushFrame.Error -> {
                lastError = frame.code
                phase = Phase.CLOSED
                PushResult.Fatal(frame.code)
            }
            is PushFrame.Envelope -> {
                if (phase == Phase.READY) PushResult.Deliver(frame.message)
                else {
                    lastError = TransportErrorCodes.AUTH_FAILED
                    phase = Phase.CLOSED
                    PushResult.Fatal(TransportErrorCodes.AUTH_FAILED)
                }
            }
            PushFrame.Ping -> PushResult.Reply("""{"type":"pong"}""")
            PushFrame.Pong -> PushResult.None
            else -> PushResult.None
        }
    }

    /** True when the server has gone quiet for longer than its advertised window. */
    fun isStale(): Boolean = phase != Phase.CLOSED && (now() - lastInboundAt) > hostTimeoutMs

    fun onClosed(code: Int, reason: String) {
        phase = Phase.CLOSED
        lastError = when {
            reason.isNotBlank() -> reason
            code == RelayPushProtocol.CLOSE_AUTH_REQUIRED -> TransportErrorCodes.AUTH_REQUIRED
            code == RelayPushProtocol.CLOSE_AUTH_FAILED -> TransportErrorCodes.AUTH_FAILED
            else -> null
        }
    }

    fun markClosed() {
        phase = Phase.CLOSED
    }
}

/** Result of feeding one frame to [RelayPushSessionState]. */
sealed class PushResult {
    data object None : PushResult()
    data class Reply(val text: String) : PushResult()
    data class Deliver(val message: RelayedEnvelope) : PushResult()
    data class Fatal(val code: String) : PushResult()
}

/**
 * Socket abstraction so the reconnect logic is testable without a network.
 */
interface PushSocket {
    fun send(text: String): Boolean
    fun close(code: Int, reason: String)
}

/**
 * Opens [PushSocket]s and keeps one alive, backing off on failure.
 *
 * Reconnect policy: exponential backoff capped at [maxBackoffMs], and no
 * reconnect at all after an authentication failure — retrying a rejected key
 * would just hammer the relay.
 */
class RelayPushConnector(
    private val identity: DeviceSigningIdentity,
    private val openSocket: (onFrame: (String) -> Unit, onClosed: (Int, String) -> Unit) -> PushSocket?,
    private val onEnvelope: (RelayedEnvelope) -> Unit,
    private val initialBackoffMs: Long = 1_000,
    private val maxBackoffMs: Long = 60_000
) {
    @Volatile
    var state: RelayPushSessionState? = null
        private set

    @Volatile
    var currentBackoffMs: Long = initialBackoffMs
        private set

    @Volatile
    private var stopped = false

    @Volatile
    private var fatal: String? = null

    fun connect(): Boolean {
        if (stopped || fatal != null) return false
        val session = RelayPushSessionState(identity)
        state = session
        var socket: PushSocket? = null
        val handle = openSocket(
            { text ->
                val result = session.onText(text)
                when (result) {
                    is PushResult.Reply -> socket?.send(result.text)
                    is PushResult.Deliver -> onEnvelope(result.message)
                    is PushResult.Fatal -> {
                        fatal = result.code
                        socket?.close(RelayPushProtocol.CLOSE_AUTH_FAILED, result.code)
                    }
                    PushResult.None -> Unit
                }
            },
            { code, reason ->
                session.onClosed(code, reason)
                if (session.lastError?.startsWith("auth") == true) fatal = session.lastError
            }
        ) ?: return false
        socket = handle
        val auth = session.onOpen()
        if (!handle.send(auth)) {
            session.markClosed()
            return false
        }
        return true
    }

    /** Next backoff delay, doubled for the following attempt. */
    fun nextBackoffMs(): Long {
        val delay = currentBackoffMs
        currentBackoffMs = (currentBackoffMs * 2).coerceAtMost(maxBackoffMs)
        return delay
    }

    fun resetBackoff() {
        currentBackoffMs = initialBackoffMs
    }

    fun stop() {
        stopped = true
        state?.markClosed()
        state = null
    }
}
