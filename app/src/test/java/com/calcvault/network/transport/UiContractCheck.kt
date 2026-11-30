package com.calcvault.network.transport

import com.calcvault.call.CallEngine
import com.calcvault.utils.SessionManager
import org.json.JSONObject

/**
 * Compile-time contract the UI depends on.
 *
 * This file has no test methods on purpose: it only has to compile. Kotlin
 * type-checks every call, so if `SessionBootstrap`, `PeerSession`, `CallEngine`
 * or the push wiring changes signature, this file fails the build instead of
 * letting an activity break silently at runtime. Two real bugs (a suspending
 * lambda passed as non-suspending, and a replaced session-key callback) were
 * found exactly this way.
 *
 * These are the exact calls MainVaultActivity and CallActivity make. They are
 * ordinary functions, never invoked: if any signature drifts, this file stops
 * compiling and the breakage is caught without an Android toolchain.
 */
object UiContractCheck {

    /** Mirrors MainVaultActivity.startTransportSession + showSasConfirmation. */
    fun mainVaultWiring(
        session: PeerSession,
        sendControlSignal: suspend (String, JSONObject) -> Boolean,
        launch: (suspend () -> Unit) -> Unit,
        showSas: (String) -> Unit
    ): Boolean {
        if (session.sasCode != null && session.verification() is PeerVerification.Verified) return false

        val bootstrap = SessionBootstrap(
            session = session,
            sendSignal = { type, payload ->
                launch { sendControlSignal(type, payload) }
                true
            },
            onSasAvailable = { code -> showSas(code) }
        )

        val localId = SessionManager.localDeviceId.ifBlank { SessionManager.localUserId }
        if (localId < session.peerId) bootstrap.startAsInitiator()

        if (bootstrap.awaitingLocalConfirmation()) {
            val confirmed: Boolean = bootstrap.confirmSas()
            if (!confirmed) session.close()
        }
        return SessionBootstrap.isTransportSignal(SessionBootstrap.TYPE_HELLO)
    }

    /** Signal interception in onControlSignalReceived. */
    fun handlesTransportSignal(type: String, payload: JSONObject): Boolean {
        val bootstrap = SessionBootstrap(
            session = Placeholders.session(),
            sendSignal = { _, _ -> true },
            onSasAvailable = {}
        )
        return bootstrap.handle(type, payload)
    }

    /** Mirrors CallActivity's transport attachment and key hand-off. */
    fun callWiring(callEngine: CallEngine, session: PeerSession, ice: IceServerConfig) {
        callEngine.attachTransport(session, ice)

        val previous = session.onSessionEstablished
        session.onSessionEstablished = { handshake ->
            previous?.invoke(handshake)
            callEngine.installMediaFrameCipher(handshake.sessionKey)
        }

        val encrypted: Boolean = callEngine.hasEncryptedTransport
        if (!encrypted) callEngine.handleSignaling(JSONObject().put("type", "call_webrtc_offline"))
    }

    /** `TransportSessionFactory.current(this)` is what the activity calls. */
    fun factoryLookup(lookup: () -> PeerSession?): PeerSession? = lookup()

    /** Push wiring: the socket factory feeds PeerSession.acceptPush. */
    fun pushWiring(
        session: PeerSession,
        open: (onFrame: (String) -> Unit, onClosed: (Int, String) -> Unit) -> PushSocket?,
        deliver: (String) -> Unit
    ): RelayPushConnector {
        return session.attachPush(
            identity = DeviceSigningIdentity.generate(),
            relayBaseUrl = "https://relay.example",
            openSocket = open,
            onEnvelope = { message ->
                val plain = session.acceptPush(message)
                if (plain != null) deliver(String(plain))
            }
        )
    }

    /** Only referenced so the object compiles without a live session. */
    private object Placeholders {
        fun session(): PeerSession = throw UnsupportedOperationException("compile-time only")
    }
}
