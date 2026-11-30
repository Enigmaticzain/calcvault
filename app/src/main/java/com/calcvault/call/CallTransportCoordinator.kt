package com.calcvault.call

import android.content.Context
import com.calcvault.network.transport.AndroidWebRtcTransport
import com.calcvault.network.transport.DirectLink
import com.calcvault.network.transport.Feature
import com.calcvault.network.transport.IceServerConfig
import com.calcvault.network.transport.PeerSession
import com.calcvault.network.transport.TransportErrorCodes
import com.calcvault.network.transport.TransportKind
import com.calcvault.network.transport.WebRtcDirectLink
import com.calcvault.network.transport.WebRtcSessionController
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Builds and negotiates the media path for a call.
 *
 * Call order (mirrors the transport policy, enforced again here):
 *  1. WebRTC over ICE with the configured STUN/TURN servers.
 *  2. If ICE never reaches CONNECTED, the same-LAN raw TCP socket link is used.
 *     That link is still wrapped in the session encryption — it is a different
 *     path, not a different security level.
 *  3. If neither works, the call fails with a real error. There is no relay
 *     fallback for media and no "pretend connected" state.
 *
 * Under Tor the router refuses CALLS outright before this class is reached.
 */
class CallTransportCoordinator(
    private val context: Context,
    private val session: PeerSession,
    private val iceConfig: IceServerConfig,
    /** Same-LAN fallback; supplied by CallEngine because it owns the socket. */
    private val lanFallback: DirectLink? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
) {
    data class MediaPath(
        val kind: TransportKind,
        val webRtc: AndroidWebRtcTransport? = null,
        val lanLink: DirectLink? = null,
        val negotiatedSdp: String? = null
    ) {
        val isDirect: Boolean get() = kind == TransportKind.DIRECT_WEBRTC || kind == TransportKind.DIRECT_LAN_TCP
    }

    sealed class Result {
        data class Ready(val path: MediaPath) : Result()
        data class Failed(val code: String, val detail: String? = null) : Result()
    }

    private var transport: AndroidWebRtcTransport? = null
    private var controller: WebRtcSessionController? = null

    /** Signaling sinks the call UI must wire to its signaling channel. */
    var onLocalIceCandidate: ((String, String, Int) -> Unit)? = null
    var onLocalSdp: ((String, String) -> Unit)? = null

    /**
     * Initiator: create the offer, publish it through signaling, wait for the
     * answer, then confirm ICE actually connected.
     */
    suspend fun startMediaSession(): Result {
        if (session.precondition(Feature.CALLS) != null) {
            return Result.Failed(session.precondition(Feature.CALLS)!!)
        }
        if (!iceConfig.turnConfigured && iceConfig.turnRequired) {
            return Result.Failed(TransportErrorCodes.TURN_NOT_CONFIGURED)
        }

        val webrtc = AndroidWebRtcTransport(context, iceConfig).also { transport = it }
        val sessionController = WebRtcSessionController(webrtc, iceConfig).also { controller = it }
        webrtc.onLocalIceCandidate = { candidate, mid, index ->
            onLocalIceCandidate?.invoke(candidate, mid, index)
        }

        sessionController.prepare()
        val offer = sessionController.startOffer()
        if (offer == null) {
            return fallback("call_offer_failed")
        }
        onLocalSdp?.invoke("offer", offer)

        val answered = CompletableDeferred<String>()
        pendingAnswer = answered
        val answer = withTimeoutOrNull(ICE_NEGOTIATION_TIMEOUT_MS) { answered.await() }
            ?: return fallback("call_answer_timeout")

        if (!sessionController.handleAnswer(answer)) {
            return fallback("call_answer_rejected")
        }

        // Never report ready until ICE/DTLS really connected.
        val connected = withTimeoutOrNull(ICE_CONNECT_TIMEOUT_MS) {
            while (!webrtc.connected) kotlinx.coroutines.delay(100)
            true
        } ?: false

        if (!connected) {
            return fallback("ice_timeout")
        }

        session.attachDirect(WebRtcDirectLink(webrtc))
        return Result.Ready(MediaPath(kind = TransportKind.DIRECT_WEBRTC, webRtc = webrtc, negotiatedSdp = offer))
    }

    /** Responder: apply the remote offer and return the answer for signaling. */
    suspend fun acceptMediaSession(offerSdp: String): Result {
        session.precondition(Feature.CALLS)?.let { return Result.Failed(it) }

        val webrtc = AndroidWebRtcTransport(context, iceConfig).also { transport = it }
        val sessionController = WebRtcSessionController(webrtc, iceConfig).also { controller = it }
        webrtc.onLocalIceCandidate = { candidate, mid, index ->
            onLocalIceCandidate?.invoke(candidate, mid, index)
        }

        sessionController.prepare()
        val answer = sessionController.handleOffer(offerSdp)
        if (answer == null) {
            return fallback("call_offer_invalid")
        }
        onLocalSdp?.invoke("answer", answer)

        val connected = withTimeoutOrNull(ICE_CONNECT_TIMEOUT_MS) {
            while (!webrtc.connected) kotlinx.coroutines.delay(100)
            true
        } ?: false

        if (!connected) {
            return fallback("ice_timeout")
        }
        session.attachDirect(WebRtcDirectLink(webrtc))
        return Result.Ready(MediaPath(kind = TransportKind.DIRECT_WEBRTC, webRtc = webrtc, negotiatedSdp = answer))
    }

    /** Called by the signaling layer when the peer's answer arrives. */
    fun onRemoteAnswer(sdp: String) {
        pendingAnswer?.complete(sdp)
    }

    /** Called by the signaling layer for each remote ICE candidate. */
    fun onRemoteCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int) {
        scope.launch { controller?.addCandidate(candidate, sdpMid, sdpMLineIndex) }
    }

    /**
     * Raw TCP (same LAN) is the fallback media path. It is only used when the
     * socket link can actually be brought up, and the media bytes still travel
     * through [session] sealing — this class never touches plaintext.
     */
    private suspend fun fallback(reason: String): Result {
        closeWebRtc()
        val lan = lanFallback ?: return Result.Failed(reason, "no_lan_fallback")
        val up = runCatching { lan.connect(CONNECT_TIMEOUT_MS) }.getOrDefault(false)
        if (!up || !lan.connected) {
            return Result.Failed(reason, TransportErrorCodes.DIRECT_UNAVAILABLE)
        }
        session.attachDirect(lan)
        return Result.Ready(MediaPath(kind = lan.kind ?: TransportKind.DIRECT_LAN_TCP, lanLink = lan))
    }

    fun close() {
        closeWebRtc()
        pendingAnswer = null
    }

    private fun closeWebRtc() {
        runCatching { controller?.close() }
        runCatching { transport?.close() }
        controller = null
        transport = null
    }

    @Volatile
    private var pendingAnswer: CompletableDeferred<String>? = null

    private companion object {
        const val ICE_CONNECT_TIMEOUT_MS = 20_000L
        const val ICE_NEGOTIATION_TIMEOUT_MS = 45_000L
        const val CONNECT_TIMEOUT_MS = 15_000L
    }
}
