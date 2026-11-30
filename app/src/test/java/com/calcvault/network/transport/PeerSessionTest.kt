package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end two-device flow at the level the UI actually uses.
 *
 * Alice and Bob each own a [PeerSession]; the test plays the part of the
 * signaling server (moving flights between them byte-for-byte) and of the
 * network (direct link / relay link).
 */
class PeerSessionTest {

    private val aliceId = IdentityKeyPair.generate()
    private val bobId = IdentityKeyPair.generate()

    private class CaptureDirectLink(override val kind: TransportKind) : DirectLink {
        private var up = false
        var sent = mutableListOf<SecureEnvelope>()
        override val connected: Boolean get() = up
        override suspend fun connect(timeoutMs: Long): Boolean { up = true; return true }
        override suspend fun send(envelope: SecureEnvelope): Boolean {
            sent += envelope
            return up
        }
        override fun close() { up = false }
    }

    private class CaptureRelayLink(override val kind: TransportKind) : RelayLink {
        var sent = mutableListOf<SecureEnvelope>()
        override val available: Boolean get() = true
        override suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck {
            sent += envelope
            return RelayAck.accepted(System.currentTimeMillis() + 60_000)
        }
        override fun close() = Unit
    }

    /** Runs a full initiator/responder handshake through the signaling codec. */
    private fun handshake(
        alice: PeerSession,
        bob: PeerSession,
        sid: String = "call-1"
    ): Pair<PeerVerification, PeerVerification> {
        val (init, helloFlight) = alice.beginHandshake(sid)

        // Bob receives the raw JSON, decodes it with the production codec.
        val hello = SignalingCodec.decode(helloFlight.json) as SignalingCodec.Signal.Hello
        val responded = bob.acceptHandshake(hello.init)
        val acceptFlight = bob.acceptFlight(responded, sid)

        // Alice receives the accept flight and completes.
        val accept = SignalingCodec.decode(acceptFlight.json) as SignalingCodec.Signal.Accept
        val aliceVerification = alice.completeHandshake(accept.finish)
        assertNotNull(init.sessionId)
        return aliceVerification to (bob.verification() ?: error("bob has no session"))
    }

    @Test
    fun bothDevicesShowTheSameSasAndStartUnverified() {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        val (aliceVerification, bobVerification) = handshake(alice, bob)

        assertTrue(aliceVerification is PeerVerification.Unverified)
        assertTrue(bobVerification is PeerVerification.Unverified)
        assertEquals(alice.sasCode, bob.sasCode)
        assertEquals(6, alice.sasCode!!.length)
    }

    @Test
    fun sendingIsBlockedUntilTheSasIsConfirmedOnBothSides() = runBlocking {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        val relay = CaptureRelayLink(TransportKind.RELAY_HTTP)
        alice.attachRelay(relay)
        handshake(alice, bob)

        val blocked = alice.send(Feature.CHAT, "ping".toByteArray(), 1, "m-1")
        assertFalse("unverified peer must not receive anything", blocked.delivered)
        assertEquals(TransportErrorCodes.PEER_NOT_VERIFIED, blocked.error)
        assertTrue("no ciphertext should have left the device", relay.sent.isEmpty())

        assertTrue(alice.confirmSas())
        assertTrue(bob.confirmSas())

        val outcome = alice.send(Feature.CHAT, "ping".toByteArray(), 1, "m-2")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.RELAY_HTTP, outcome.transport)
        assertEquals(1, relay.sent.size)

        // Bob decrypts exactly what Alice sent.
        assertEquals("ping", String(bob.open(relay.sent.single())))
    }

    @Test
    fun aMismatchedSasIsCaughtBecauseTheCodesDiffer() {
        // Mallory sits in the middle: Alice handshakes with Mallory, Bob separately.
        val malloryId = IdentityKeyPair.generate()
        val alice = PeerSession("bob", aliceId)
        val mallory = PeerSession("alice", malloryId)
        val bob = PeerSession("alice", bobId)

        handshake(alice, mallory, "sid-mitm")
        val bobInitiator = PeerSession("alice", bobId)
        handshake(bobInitiator, bob, "sid-real")

        // This is exactly what the human eyeballs: Alice's screen shows a code
        // derived from the Mallory handshake, Bob's from his own.
        assertTrue(alice.sasCode != bob.sasCode)
    }

    @Test
    fun directPathWinsAndRelayStayUntouched() = runBlocking {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        val direct = CaptureDirectLink(TransportKind.DIRECT_LAN_TCP)
        val relay = CaptureRelayLink(TransportKind.RELAY_HTTP)
        alice.attachDirect(direct)
        alice.attachRelay(relay)
        handshake(alice, bob)
        alice.confirmSas()
        bob.confirmSas()

        val outcome = alice.send(Feature.FILES, "file-bytes".toByteArray(), 2, "f-1")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.DIRECT_LAN_TCP, outcome.transport)
        assertTrue(relay.sent.isEmpty())
        assertEquals("file-bytes", String(bob.open(direct.sent.single())))
    }

    @Test
    fun callsAreRefusedWithoutWebRtcEvenThoughARelayIsUp() = runBlocking {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        alice.attachRelay(CaptureRelayLink(TransportKind.RELAY_WS))
        handshake(alice, bob)
        alice.confirmSas()
        bob.confirmSas()

        val outcome = alice.send(Feature.CALLS, byteArrayOf(1, 2, 3), 3, "call-frame")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.DIRECT_UNAVAILABLE, outcome.error)
    }

    @Test
    fun torModeRefusesCallsAndNeverTouchesDirectLinks() = runBlocking {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        val direct = CaptureDirectLink(TransportKind.DIRECT_WEBRTC)
        alice.attachDirect(direct)
        alice.attachRelay(CaptureRelayLink(TransportKind.RELAY_HTTP))
        handshake(alice, bob)
        alice.confirmSas()
        bob.confirmSas()

        alice.setTorMode(requested = true, routeVerified = true)
        assertEquals(TransportErrorCodes.TOR_UNSUPPORTED_FEATURE, alice.precondition(Feature.CALLS))

        val chat = alice.send(Feature.CHAT, "over tor".toByteArray(), 1, "t-1")
        assertTrue(chat.delivered)
        assertEquals(TransportKind.RELAY_HTTP, chat.transport)
        assertTrue(direct.sent.isEmpty())

        // Unverified Tor fails closed rather than silently going direct.
        alice.setTorMode(requested = true, routeVerified = false)
        val blocked = alice.send(Feature.CHAT, "nope".toByteArray(), 1, "t-2")
        assertFalse(blocked.delivered)
        assertEquals(TransportErrorCodes.TOR_UNAVAILABLE, blocked.error)
        assertEquals("Tor must never open a direct link", 0, direct.sent.size)
    }

    @Test
    fun aFingerprintChangeIsReportedToTheUser() {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        handshake(alice, bob)
        assertTrue(alice.confirmSas())

        // Bob reinstalls: a brand new identity, new handshake.
        val bobReborn = PeerSession("alice", IdentityKeyPair.generate())
        handshake(alice, bobReborn)
        assertEquals(TransportErrorCodes.IDENTITY_CHANGED, alice.precondition(Feature.CHAT))
        assertTrue(alice.verification() is PeerVerification.Changed)
    }

    @Test
    fun closingASessionForgetsTheKeyButKeepsThePin() = runBlocking {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        handshake(alice, bob)
        alice.confirmSas()
        bob.confirmSas()

        alice.close()
        assertNull(alice.sasCode)
        val blocked = alice.send(Feature.CHAT, "x".toByteArray(), 1, "m")
        assertEquals(TransportErrorCodes.NO_SESSION, blocked.error)

        // A new handshake against the same pinned key is accepted without re-confirming.
        handshake(alice, bob)
        assertEquals(PeerVerification.Verified(bobId.fingerprint), alice.verification())
    }

    @Test
    fun forgettingAPeerClearsThePin() {
        val alice = PeerSession("bob", aliceId)
        val bob = PeerSession("alice", bobId)
        handshake(alice, bob)
        alice.confirmSas()
        alice.forgetPeer()
        handshake(alice, bob)
        assertTrue(alice.verification() is PeerVerification.Unverified)
    }
}
