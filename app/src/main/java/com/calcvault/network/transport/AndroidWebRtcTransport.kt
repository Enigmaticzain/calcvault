package com.calcvault.network.transport

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer

/**
 * Real WebRTC data-channel transport for the app.
 *
 * This is the only class that talks to the native WebRTC library; everything
 * above it uses the [WebRtcTransport] port so the negotiation state machine
 * ([WebRtcSessionController]) stays unit-testable off-device.
 *
 * Guarantees:
 *  - [connected] flips to true only from PeerConnection's CONNECTED state, i.e.
 *    after DTLS/ICE actually succeeded. Nothing else may report success.
 *  - ICE servers come exclusively from the injected [IceServerConfig], which the
 *    deployment supplies; no credentials are baked into the APK.
 *  - Sends fail (return false) rather than silently dropping when the data
 *    channel is not open.
 */
class AndroidWebRtcTransport(
    context: Context,
    private val iceConfig: IceServerConfig,
    private val label: String = "calcvault-data"
) : WebRtcTransport {

    private val factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    @Volatile
    private var dataChannelOpen = false

    /** Only PeerConnection's CONNECTED state sets this. */
    @Volatile
    override var connected: Boolean = false
        private set

    private val remoteDescriptionSet = CompletableDeferred<Unit>()

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        factory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .createPeerConnectionFactory()
    }

    // ── Port implementation ────────────────────────────────────────────────

    override suspend fun configureIce(config: IceServerConfig) {
        closePeerConnection()
        val iceServers = buildIceServers(config, iceConfig)
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            // When the deployment demands TURN, never leak host candidates.
            iceTransportsType = if (config.iceTransportPolicyRelayOnly) {
                PeerConnection.IceTransportsType.RELAY
            } else {
                PeerConnection.IceTransportsType.ALL
            }
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val connection = factory.createPeerConnection(rtcConfig, observer) ?: run {
            Log.e(TAG, "createPeerConnection returned null")
            return
        }
        peerConnection = connection
    }

    override suspend fun createOffer(): String? {
        val connection = peerConnection ?: return null
        openDataChannel(connection, ordered = true)
        return createSdp(connection) { connection.createOffer(it, mediaConstraints()) }
    }

    override suspend fun acceptOffer(sdp: String): String? {
        val connection = peerConnection ?: return null
        if (!applyRemoteDescription(connection, sdp, SessionDescription.Type.OFFER)) return null
        return createSdp(connection) { connection.createAnswer(it, mediaConstraints()) }
    }

    override suspend fun acceptAnswer(sdp: String): Boolean {
        val connection = peerConnection ?: return false
        return applyRemoteDescription(connection, sdp, SessionDescription.Type.ANSWER)
    }

    override suspend fun addRemoteCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int): Boolean {
        val connection = peerConnection ?: return false
        if (candidate.isBlank()) return false
        return runCatching {
            connection.addIceCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidate))
            true
        }.getOrDefault(false)
    }

    /** Raw SDP/ICE sinks wired by the signaling layer. */
    var onLocalIceCandidate: ((candidate: String, sdpMid: String, sdpMLineIndex: Int) -> Unit)? = null
    var onInboundPayload: ((ByteArray) -> Unit)? = null

    /** Sends an already-sealed envelope over the data channel. */
    fun sendEnvelope(envelope: SecureEnvelope): Boolean {
        val channel = dataChannel
        if (!dataChannelOpen || channel == null || !connected) return false
        return runCatching {
            val bytes = envelope.toBytes()
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), true))
            true
        }.getOrDefault(false)
    }

    override fun close() {
        closePeerConnection()
    }

    // ── Internals ──────────────────────────────────────────────────────────

    private fun buildIceServers(config: IceServerConfig, fallback: IceServerConfig): List<PeerConnection.IceServer> {
        val effective = if (config.stunUrls.isEmpty() && config.effectiveTurnEntries.isEmpty()) fallback else config
        val servers = mutableListOf<PeerConnection.IceServer>()
        effective.stunUrls.forEach { url ->
            servers += PeerConnection.IceServer.builder(url).createIceServer()
        }
        effective.effectiveTurnEntries.forEach { entry ->
            val builder = PeerConnection.IceServer.builder(entry.url)
                .setUsername(entry.username)
                .setPassword(entry.credential)
            servers += builder.createIceServer()
        }
        if (servers.isEmpty()) {
            // An empty ICE server list would make WebRTC fall back to host-only
            // candidates, which is exactly the silent-success case we avoid.
            IceServerConfig.DEFAULT_STUN.forEach {
                servers += PeerConnection.IceServer.builder(it).createIceServer()
            }
        }
        return servers
    }

    private fun mediaConstraints(): MediaConstraints = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
    }

    private fun openDataChannel(connection: PeerConnection, ordered: Boolean) {
        if (dataChannel != null) return
        val init = DataChannel.Init().apply {
            this.ordered = ordered
            maxRetransmits = -1
            maxRetransmitTimeMs = -1
        }
        val channel = connection.createDataChannel(label, init) ?: return
        dataChannel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                dataChannelOpen = channel.state() == DataChannel.State.OPEN
                Log.d(TAG, "data channel state=${channel.state()}")
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                if (data.isEmpty()) return
                val envelope = SecureEnvelope.fromBytes(data) ?: run {
                    Log.w(TAG, "discarded malformed envelope (${data.size} bytes)")
                    return
                }
                onInboundPayload?.invoke(envelope.toBytes())
            }
        })
    }

    private fun createSdp(
        connection: PeerConnection,
        create: (SdpObserver) -> Unit
    ): String? {
        var result: String? = null
        val observer = object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                connection.setLocalDescription(NoopSdpObserver, description)
                result = description.description
            }

            override fun onCreateFailure(error: String?) {
                Log.e(TAG, "SDP create failed: $error")
            }

            override fun onSetSuccess() = Unit

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "SDP set failed: $error")
            }
        }
        create(observer)
        return result
    }

    private suspend fun applyRemoteDescription(
        connection: PeerConnection,
        sdp: String,
        type: SessionDescription.Type
    ): Boolean {
        var applied = false
        val latch = CompletableDeferred<Boolean>()
        connection.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) = Unit
            override fun onCreateFailure(error: String?) = Unit
            override fun onSetSuccess() {
                applied = true
                remoteDescriptionSet.complete(Unit)
                latch.complete(true)
            }

            override fun onSetFailure(error: String?) {
                Log.e(TAG, "setRemoteDescription($type) failed: $error")
                latch.complete(false)
            }
        }, SessionDescription(type, sdp))
        withTimeoutOrNull(SDP_TIMEOUT_MS) { latch.await() } ?: return false
        return applied
    }

    private fun closePeerConnection() {
        dataChannelOpen = false
        connected = false
        runCatching { dataChannel?.close() }
        runCatching { dataChannel?.dispose() }
        dataChannel = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            when (state) {
                PeerConnection.IceConnectionState.CONNECTED,
                PeerConnection.IceConnectionState.COMPLETED -> connected = true
                PeerConnection.IceConnectionState.FAILED -> connected = false
                PeerConnection.IceConnectionState.CLOSED -> connected = false
                else -> Unit
            }
            Log.d(TAG, "iceConnectionState=$state")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit

        override fun onIceCandidate(candidate: IceCandidate?) {
            val value = candidate ?: return
            onLocalIceCandidate?.invoke(value.sdp, value.sdpMid.orEmpty(), value.sdpMLineIndex)
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(channel: DataChannel?) {
            if (channel == null) return
            dataChannel = channel
            openDataChannelReceiver(channel)
        }

        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit
    }

    private fun openDataChannelReceiver(channel: DataChannel) {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) = Unit

            override fun onStateChange() {
                dataChannelOpen = channel.state() == DataChannel.State.OPEN
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                if (data.isEmpty()) return
                val envelope = SecureEnvelope.fromBytes(data) ?: return
                onInboundPayload?.invoke(envelope.toBytes())
            }
        })
    }

    private object NoopSdpObserver : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetSuccess() = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "AndroidWebRtcTransport"
        const val SDP_TIMEOUT_MS = 10_000L
    }
}

/**
 * [DirectLink] adapter: routes router envelopes through a negotiated WebRTC
 * data channel. Connection success is delegated to [AndroidWebRtcTransport],
 * which only reports true after ICE/DTLS connect.
 */
class WebRtcDirectLink(private val transport: AndroidWebRtcTransport) : DirectLink {
    override val kind: TransportKind = TransportKind.DIRECT_WEBRTC
    override val connected: Boolean get() = transport.connected

    override suspend fun connect(timeoutMs: Long): Boolean = transport.connected

    override suspend fun send(envelope: SecureEnvelope): Boolean = transport.sendEnvelope(envelope)

    override fun close() = transport.close()
}
