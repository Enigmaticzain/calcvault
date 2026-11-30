package com.calcvault.call

import android.content.Context
import com.calcvault.messaging.AppendOnlyMessageDB
import com.calcvault.messaging.CallLogRecord
import com.calcvault.network.NetworkMessageEngine
import com.calcvault.network.transport.Feature
import com.calcvault.network.transport.IceServerConfig
import com.calcvault.network.transport.PeerSession
import com.calcvault.network.transport.TransportErrorCodes
import com.calcvault.storage.USBStorageEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import org.json.JSONObject
import java.util.UUID

/**
 * CallEngine - Stabilized Call Controller
 *
 * Enforces strict call state machine where ALL state transitions are driven by:
 * 1. Real signaling events (call_offer, call_accept, call_reject, call_end)
 * 2. Real transport state changes (socket connection established)
 * 3. Explicit timeouts (no artificial delays)
 *
 * Guarantees:
 * - ACTIVE state ONLY when transport truly confirms connection
 * - No fake/simulated success states
 * - Event-driven transitions only
 * - Strict validation of state changes
 */
class CallEngine(
    private val context: Context,
    private val storageEngine: USBStorageEngine,
    private val messageDB: AppendOnlyMessageDB
) {
    enum class CallState {
        IDLE,
        OUTGOING_RINGING,
        INCOMING_RINGING,
        CONNECTING,
        ACTIVE,
        ON_HOLD,
        ENDED,
        FAILED
    }

    enum class CallType { VOICE, VIDEO }

    enum class RecordingTarget { MINE, PARTNER, BOTH, NONE }

    data class ActiveCall(
        val callId: String,
        val type: CallType,
        val localUser: String,
        val remoteUser: String,
        val startTime: Long,
        var state: CallState,
        var signalingAddress: String = "",
        var isRecording: Boolean = false,
        var recordTarget: RecordingTarget = RecordingTarget.NONE,
        var isMuted: Boolean = false,
        var isSpeakerOn: Boolean = false,
        var isInitiator: Boolean = true
    )

    var currentCall: ActiveCall? = null
        private set

    var onCallStateChanged: ((CallState) -> Unit)? = null
    var onCallError: ((String) -> Unit)? = null
    var onInboundCall: ((String, String, CallType, String) -> Unit)? = null

    private val callScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val socketEngine = SocketCallEngine(context).apply {
        suppressInternalLogging = true
        onStateChanged = { state -> handleSocketConnectionState(state) }
        onError = { message -> handleSocketError(message) }
        onLocalAudioPacket = { packet -> onRecordedAudioPacket(packet, isLocal = true) }
        onRemoteAudioPacket = { packet -> onRecordedAudioPacket(packet, isLocal = false) }
    }

    private var signalingEngine: NetworkMessageEngine? = null

    /**
     * Encrypted peer session. When wired, calls negotiate WebRTC first and use
     * the raw TCP socket only as the same-LAN fallback.
     */
    private var peerSession: PeerSession? = null
    private var mediaCoordinator: CallTransportCoordinator? = null
    private var iceConfig: IceServerConfig = IceServerConfig()

    private var recordingJob: Job? = null
    private var timeoutJob: Job? = null
    private val recordingBuffer = mutableListOf<ByteArray>()
    private val chunkSizeBytes = 2 * 1024 * 1024
    private var activeEndReason = "NORMAL"
    private var isEnding = false

    private companion object {
        private const val OFFER_TIMEOUT_MS = 45_000L
        private const val CONNECT_TIMEOUT_MS = 15_000L
    }

    fun attachSignaling(engine: NetworkMessageEngine) {
        signalingEngine = engine
    }

    /**
     * Wires the encrypted transport. Must be called for WebRTC calls; without it
     * [startCall] refuses rather than silently using the legacy plaintext socket.
     */
    fun attachTransport(session: PeerSession, ice: IceServerConfig) {
        peerSession = session
        iceConfig = ice
    }

    val hasEncryptedTransport: Boolean
        get() = peerSession != null

    /**
     * Routes socket-media frames through the authenticated transport session key
     * (XChaCha/GCM envelope) instead of the legacy manager, which had no fallback
     * guarantee. The key is the same one the relay envelopes use.
     */
    fun installMediaFrameCipher(sessionKey: ByteArray) {
        val envelopeKey = sessionKey.copyOf(32)
        // One cipher per call: the replay guard is stateful, so a shared instance
        // would reject the peer's frames.
        val inboundCipher = com.calcvault.network.transport.EnvelopeCipher(envelopeKey)
        val outboundCipher = com.calcvault.network.transport.EnvelopeCipher(envelopeKey)
        val sequence = java.util.concurrent.atomic.AtomicLong(0)
        socketEngine.installFrameCipher(object : SocketCallEngine.FrameCipher {
            override fun encrypt(plaintext: ByteArray): ByteArray {
                val current = sequence.getAndIncrement()
                return outboundCipher.seal(plaintext, "media-$current", 7, current).toBytes()
            }

            override fun decrypt(blob: ByteArray): ByteArray {
                val envelope = com.calcvault.network.transport.SecureEnvelope.fromBytes(blob)
                    ?: throw IllegalStateException("malformed media frame")
                return inboundCipher.open(envelope)
            }
        })
    }

    /** Entry point for WebRTC negotiation frames forwarded by the UI. */
    fun handleSignaling(json: JSONObject) = handleIncomingSignal(json)

    fun attachSignalHandler() {
        signalingEngine?.onControlSignalReceived = { json ->
            handleIncomingSignal(json)
        }
    }

    fun startCall(localUser: String, remoteUser: String, type: CallType) {
        if (currentCall != null) {
            onCallError?.invoke("Already in a call")
            return
        }

        val signal = signalingEngine
        if (signal == null) {
            onCallError?.invoke("Call signaling unavailable")
            return
        }

        val session = peerSession
        if (session == null) {
            onCallError?.invoke("Encrypted transport unavailable — open Settings and pair again")
            return
        }
        // Refusals come from the transport policy, not from ad-hoc checks: under
        // Tor, or with no direct path and TURN required, this returns a code.
        session.precondition(Feature.CALLS)?.let { code ->
            onCallError?.invoke(callErrorText(code))
            return
        }

        val call = ActiveCall(
            callId = UUID.randomUUID().toString(),
            type = type,
            localUser = localUser,
            remoteUser = remoteUser,
            startTime = System.currentTimeMillis(),
            state = CallState.IDLE,
            isInitiator = true
        )
        currentCall = call
        activeEndReason = "NORMAL"

        callScope.launch {
            val sent = signal.sendControlSignal(
                "call_offer",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("callType", call.type.name)
                }
            )
            if (!sent) {
                onCallError?.invoke("Unable to notify partner")
                endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false)
                return@launch
            }
            updateCallState(call, CallState.OUTGOING_RINGING, "Waiting for peer acceptance")
            startTimeout(OFFER_TIMEOUT_MS, "NO_ANSWER")
        }
    }

    /** Human-readable text for a transport refusal code. */
    private fun callErrorText(code: String): String = when (code) {
        TransportErrorCodes.TOR_UNSUPPORTED_FEATURE ->
            "Calls are not available in Tor-only mode (WebRTC would leak your IP)."
        TransportErrorCodes.TURN_NOT_CONFIGURED ->
            "No direct path and TURN is not configured. Set TURN servers in Settings."
        TransportErrorCodes.PEER_NOT_VERIFIED ->
            "Confirm the 6-digit pairing code on both devices before calling."
        TransportErrorCodes.IDENTITY_CHANGED ->
            "Partner identity changed. Re-pair before calling."
        TransportErrorCodes.NO_SESSION -> "No encrypted session with your partner yet."
        else -> "Cannot start the call ($code)."
    }

    /**
     * Initiator after the peer accepts: negotiate WebRTC. Falls back to the
     * same-LAN socket only if ICE genuinely fails.
     */
    private fun beginMediaNegotiation(call: ActiveCall) {
        val session = peerSession ?: run {
            onCallError?.invoke("Encrypted transport unavailable")
            callScope.launch { endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false) }
            return
        }
        val coordinator = CallTransportCoordinator(
            context = context,
            session = session,
            iceConfig = iceConfig,
            lanFallback = null,
            scope = callScope
        )
        mediaCoordinator = coordinator
        coordinator.onLocalSdp = { kind, sdp -> sendSdpSignal(call, kind, sdp) }
        coordinator.onLocalIceCandidate = { candidate, mid, index ->
            sendIceSignal(call, candidate, mid, index)
        }

        callScope.launch {
            when (val result = coordinator.startMediaSession()) {
                is CallTransportCoordinator.Result.Ready -> {
                    if (result.path.kind == com.calcvault.network.transport.TransportKind.DIRECT_WEBRTC) {
                        updateCallState(call, CallState.ACTIVE, "WebRTC connected (encrypted)")
                    } else {
                        updateCallState(call, CallState.ACTIVE, "Direct LAN connected (encrypted)")
                    }
                }
                is CallTransportCoordinator.Result.Failed -> {
                    onCallError?.invoke(callErrorText(result.code))
                    endCallInternal(call, "FAILED", notifyRemote = true, stopSocket = false)
                }
            }
        }
    }

    private fun sendSdpSignal(call: ActiveCall, kind: String, sdp: String) {
        callScope.launch {
            signalingEngine?.sendControlSignal(
                if (kind == "offer") "call_webrtc_offer" else "call_webrtc_answer",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("sdp", sdp)
                }
            )
        }
    }

    private fun sendIceSignal(call: ActiveCall, candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        callScope.launch {
            signalingEngine?.sendControlSignal(
                "call_webrtc_ice",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("candidate", candidate)
                    put("sdpMid", sdpMid)
                    put("sdpMLineIndex", sdpMLineIndex)
                }
            )
        }
    }

    fun answerCall() {
        val call = currentCall ?: return
        if (call.state != CallState.INCOMING_RINGING) {
            onCallError?.invoke("Call is not in ringing state")
            return
        }
        if (peerSession?.precondition(Feature.CALLS) != null) {
            onCallError?.invoke(callErrorText(peerSession?.precondition(Feature.CALLS)!!))
            callScope.launch { endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false) }
            return
        }

        if (peerSession == null) {
            onCallError?.invoke("Encrypted transport unavailable — cannot answer safely")
            callScope.launch { endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false) }
            return
        }

        callScope.launch {
            val accepted = signalingEngine?.sendControlSignal(
                "call_accept",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("callType", call.type.name)
                }
            ) ?: false
            if (accepted) {
                // The offer SDP arrives in its own signal; negotiation starts then.
                updateCallState(call, CallState.CONNECTING, "Negotiating WebRTC")
                startTimeout(OFFER_TIMEOUT_MS + CONNECT_TIMEOUT_MS, "CONNECTION_TIMEOUT")
            } else {
                onCallError?.invoke("Unable to accept call")
                endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = true)
            }
        }
    }

    fun onIncomingCall(
        callId: String,
        fromUser: String,
        type: CallType,
        callerIp: String = "",
        localUser: String = ""
    ) {
        if (currentCall != null) return

        currentCall = ActiveCall(
            callId = callId.ifBlank { UUID.randomUUID().toString() },
            type = type,
            localUser = localUser,
            remoteUser = fromUser,
            startTime = System.currentTimeMillis(),
            state = CallState.INCOMING_RINGING,
            signalingAddress = callerIp,
            isInitiator = false
        )
        activeEndReason = "NORMAL"
        updateCallState(currentCall!!, CallState.INCOMING_RINGING, "Incoming call from $fromUser")
        startTimeout(OFFER_TIMEOUT_MS, "NO_ANSWER")
    }

    private fun handleIncomingSignal(json: JSONObject) {
        when (json.optString("type")) {
            "call_webrtc_offer" -> handleIncomingWebRtcOffer(json)
            "call_webrtc_answer" -> handleIncomingWebRtcAnswer(json)
            "call_webrtc_ice" -> handleIncomingWebRtcIce(json)
            "call_offer" -> {
                if (currentCall == null) {
                    val callId = json.optString("callId", UUID.randomUUID().toString())
                    val fromUser = json.optString("from", "UNKNOWN")
                    val callType = when (json.optString("callType", "VOICE").uppercase()) {
                        "VIDEO" -> CallType.VIDEO
                        else -> CallType.VOICE
                    }
                    val callerIp = json.optString("callerIp", "")
                    onIncomingCall(callId, fromUser, callType, callerIp)
                }
            }
        }
    }

    private fun handleIncomingWebRtcOffer(json: JSONObject) {
        val call = currentCall ?: return
        if (json.optString("callId").isNotBlank() && json.optString("callId") != call.callId) return
        if (call.isInitiator) return

        val sdp = json.optString("sdp")
        if (sdp.isBlank()) {
            onCallError?.invoke("Empty WebRTC offer")
            return
        }
        negotiateAsResponder(call, sdp)
    }

    private fun negotiateAsResponder(call: ActiveCall, offerSdp: String) {
        val session = peerSession ?: run {
            onCallError?.invoke("Encrypted transport unavailable")
            callScope.launch { endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false) }
            return
        }
        val coordinator = CallTransportCoordinator(
            context = context,
            session = session,
            iceConfig = iceConfig,
            lanFallback = null,
            scope = callScope
        )
        mediaCoordinator = coordinator
        coordinator.onLocalSdp = { kind, sdp -> sendSdpSignal(call, kind, sdp) }
        coordinator.onLocalIceCandidate = { candidate, mid, index ->
            sendIceSignal(call, candidate, mid, index)
        }

        callScope.launch {
            when (val result = coordinator.acceptMediaSession(offerSdp)) {
                is CallTransportCoordinator.Result.Ready -> {
                    updateCallState(call, CallState.ACTIVE, "WebRTC connected (encrypted)")
                }
                is CallTransportCoordinator.Result.Failed -> {
                    onCallError?.invoke(callErrorText(result.code))
                    endCallInternal(call, "FAILED", notifyRemote = true, stopSocket = false)
                }
            }
        }
    }

    private fun handleIncomingWebRtcAnswer(json: JSONObject) {
        val call = currentCall ?: return
        if (json.optString("callId").isNotBlank() && json.optString("callId") != call.callId) return
        val sdp = json.optString("sdp")
        if (sdp.isBlank()) return
        mediaCoordinator?.onRemoteAnswer(sdp)
    }

    private fun handleIncomingWebRtcIce(json: JSONObject) {
        val call = currentCall ?: return
        if (json.optString("callId").isNotBlank() && json.optString("callId") != call.callId) return
        val candidate = json.optString("candidate")
        if (candidate.isBlank()) return
        mediaCoordinator?.onRemoteCandidate(
            candidate,
            json.optString("sdpMid"),
            json.optInt("sdpMLineIndex", 0)
        )
    }

    fun onRemoteCallAccepted(callId: String?) {
        val call = currentCall ?: return
        if (callId != null && callId.isNotBlank() && call.callId != callId) return
        if (call.state != CallState.OUTGOING_RINGING) return

        timeoutJob?.cancel()
        updateCallState(call, CallState.CONNECTING, "Peer accepted, negotiating WebRTC")
        startTimeout(CONNECT_TIMEOUT_MS, "CONNECTION_TIMEOUT")
        beginMediaNegotiation(call)
    }

    fun onRemoteCallRejected(callId: String?, reason: String = "DECLINED") {
        val call = currentCall ?: return
        if (callId != null && callId.isNotBlank() && call.callId != callId) return

        onCallError?.invoke("Call declined by partner")
        activeEndReason = reason
        callScope.launch { endCallInternal(call, reason, notifyRemote = false, stopSocket = true) }
    }

    fun onRemoteCallEnded(callId: String?, reason: String = "REMOTE_ENDED") {
        val call = currentCall ?: return
        if (callId != null && callId.isNotBlank() && call.callId != callId) return

        onCallError?.invoke("Call ended by partner")
        activeEndReason = reason
        callScope.launch { endCallInternal(call, reason, notifyRemote = false, stopSocket = true) }
    }

    fun endCall() {
        val call = currentCall ?: return
        callScope.launch { endCallInternal(call, "NORMAL", notifyRemote = true, stopSocket = true) }
    }

    fun declineCall() {
        val call = currentCall ?: return
        callScope.launch {
            signalingEngine?.sendControlSignal(
                "call_reject",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("reason", "DECLINED")
                }
            )
            endCallInternal(call, "DECLINED", notifyRemote = false, stopSocket = true)
        }
    }

    fun toggleMute() {
        val call = currentCall ?: return
        call.isMuted = !call.isMuted
        socketEngine.toggleMute()
    }

    fun toggleSpeaker() {
        val call = currentCall ?: return
        call.isSpeakerOn = !call.isSpeakerOn
        socketEngine.toggleSpeaker(call.isSpeakerOn)
    }

    fun startRecording(target: RecordingTarget) {
        val call = currentCall ?: return
        if (call.state != CallState.ACTIVE) return
        call.isRecording = true
        call.recordTarget = target
        startRecordingPipeline(call)
    }

    fun stopRecording() {
        val call = currentCall ?: return
        call.isRecording = false
        recordingJob?.cancel()
        flushRecordingBuffer(call.callId)
    }

    private fun startRecordingPipeline(call: ActiveCall) {
        recordingJob?.cancel()
        recordingJob = callScope.launch {
            while (isActive && currentCall?.callId == call.callId && call.isRecording) {
                delay(30_000)
                flushRecordingBuffer(call.callId)
            }
        }
    }

    private fun onRecordedAudioPacket(encryptedPacket: ByteArray, isLocal: Boolean) {
        val call = currentCall ?: return
        if (!call.isRecording || call.state != CallState.ACTIVE) return

        val shouldStore = when (call.recordTarget) {
            RecordingTarget.NONE -> false
            RecordingTarget.BOTH -> true
            RecordingTarget.MINE -> isLocal
            RecordingTarget.PARTNER -> !isLocal
        }
        if (!shouldStore) return
        addToRecordingBuffer(call.callId, encryptedPacket.copyOf())
    }

    private fun addToRecordingBuffer(callId: String, chunk: ByteArray) {
        synchronized(recordingBuffer) {
            recordingBuffer.add(chunk)
            val totalSize = recordingBuffer.sumOf { it.size }
            if (totalSize >= chunkSizeBytes) {
                flushRecordingBuffer(callId)
            }
        }
    }

    private fun flushRecordingBuffer(callId: String) {
        callScope.launch {
            val chunks: List<ByteArray>
            synchronized(recordingBuffer) {
                if (recordingBuffer.isEmpty()) return@launch
                chunks = recordingBuffer.toList()
                recordingBuffer.clear()
            }

            val combined = chunks.fold(ByteArray(0)) { acc, next -> acc + next }
            val mediaId = callId.hashCode().toLong()
            storageEngine.writeMediaChunk(mediaId, System.currentTimeMillis().toInt(), combined)
        }
    }

    private fun startTimeout(durationMs: Long, reason: String) {
        timeoutJob?.cancel()
        timeoutJob = callScope.launch {
            delay(durationMs)
            currentCall?.let { call ->
                val errorMsg = when (reason) {
                    "NO_ANSWER" -> "No answer from partner."
                    "CONNECTION_TIMEOUT" -> "Connection timed out."
                    else -> "Call failed."
                }
                onCallError?.invoke(errorMsg)
                endCallInternal(call, reason, notifyRemote = true, stopSocket = true)
            }
        }
    }

    /**
     * Handle socket connection state changes.
     * Maps SocketCallEngine's ConnectionState to CallEngine's CallState.
     *
     * CRITICAL: ACTIVE state only set when socket reports CONNECTED.
     */
    private fun closeMediaCoordinator() {
        runCatching { mediaCoordinator?.close() }
        mediaCoordinator = null
    }

    private fun handleSocketConnectionState(state: SocketCallEngine.ConnectionState) {
        val call = currentCall ?: return

        when (state) {
            SocketCallEngine.ConnectionState.INIT -> {
                // Socket initialized, no action needed
            }
            SocketCallEngine.ConnectionState.CONNECTING -> {
                // Socket connection attempt in progress
                // Call should already be in CONNECTING state from answerCall() or OUTGOING_RINGING from startCall()
            }
            SocketCallEngine.ConnectionState.CONNECTED -> {
                // REAL TRANSPORT CONFIRMED - Socket is fully established and bidirectional
                timeoutJob?.cancel()
                if (call.state != CallState.ACTIVE) {
                    if (call.state == CallState.CONNECTING || call.state == CallState.OUTGOING_RINGING) {
                        updateCallState(call, CallState.ACTIVE, "Transport connected")
                    } else {
                        updateCallState(call, CallState.ACTIVE, "Transport connected (unexpected state: ${call.state})")
                    }
                }
            }
            SocketCallEngine.ConnectionState.DISCONNECTED -> {
                // Socket closed cleanly
                if (!isEnding) {
                    callScope.launch {
                        endCallInternal(call, activeEndReason, notifyRemote = false, stopSocket = false)
                    }
                }
            }
            SocketCallEngine.ConnectionState.FAILED -> {
                // Socket connection failed
                if (!isEnding) {
                    callScope.launch {
                        endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = false)
                    }
                }
            }
        }
    }

    private fun handleSocketError(message: String) {
        onCallError?.invoke(message)
        val call = currentCall ?: return
        activeEndReason = "FAILED"
        if (!isEnding) {
            callScope.launch {
                endCallInternal(call, "FAILED", notifyRemote = false, stopSocket = true)
            }
        }
    }

    private fun updateCallState(call: ActiveCall, newState: CallState, reason: String = "") {
        call.state = newState
        notifyStateChange(newState)
    }

    private suspend fun endCallInternal(
        call: ActiveCall,
        reason: String,
        notifyRemote: Boolean,
        stopSocket: Boolean
    ) {
        if (currentCall?.callId != call.callId || isEnding) return
        isEnding = true
        timeoutJob?.cancel()
        closeMediaCoordinator()

        activeEndReason = reason
        val isFailure = reason in listOf("FAILED", "NO_ANSWER", "CONNECTION_TIMEOUT", "DECLINED")
        call.state = if (isFailure) CallState.FAILED else CallState.ENDED

        if (notifyRemote) {
            signalingEngine?.sendControlSignal(
                if (reason == "DECLINED") "call_reject" else "call_end",
                JSONObject().apply {
                    put("callId", call.callId)
                    put("reason", reason)
                }
            )
        }

        recordingJob?.cancel()
        if (call.isRecording) {
            flushRecordingBuffer(call.callId)
        }

        if (stopSocket && socketEngine.connectionState != SocketCallEngine.ConnectionState.DISCONNECTED) {
            socketEngine.endCall()
        }

        val duration = System.currentTimeMillis() - call.startTime
        try {
            messageDB.saveCallLog(
                CallLogRecord(
                    callId = call.callId,
                    type = call.type.name,
                    initiator = call.localUser.ifBlank { "USER_A" },
                    receiver = call.remoteUser,
                    startTime = call.startTime,
                    duration = duration,
                    ended = reason
                )
            )
        } catch (_: Exception) {
        }

        currentCall = null
        notifyStateChange(CallState.ENDED)
        isEnding = false
    }

    fun destroy() {
        if (currentCall != null) {
            callScope.launch { currentCall?.let { endCallInternal(it, "ENDED", notifyRemote = false, stopSocket = true) } }
        }
        callScope.cancel()
    }

    private fun notifyStateChange(state: CallState) {
        callScope.launch(Dispatchers.Main) { onCallStateChanged?.invoke(state) }
    }
}
