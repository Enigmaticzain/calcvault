package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/**
 * The handshake as it actually runs in the app: two devices, a dumb signaling
 * post office in the middle, and a SAS the humans compare.
 */
class SessionBootstrapTest {

    private class FakeSignalWire {
        val inboxA = mutableListOf<Pair<String, JSONObject>>()
        val inboxB = mutableListOf<Pair<String, JSONObject>>()
        val forwarded = mutableListOf<String>()

        fun deliver(fromA: Boolean, type: String, payload: JSONObject) {
            forwarded += type
            val copy = JSONObject(payload.toString())
            if (fromA) inboxB += type to copy else inboxA += type to copy
        }
    }

    private class FakeRelay : RelayLink {
        val published = mutableListOf<SecureEnvelope>()
        override val kind: TransportKind = TransportKind.RELAY_HTTP
        override val available: Boolean get() = true
        override suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck {
            published += envelope
            return RelayAck.accepted(System.currentTimeMillis() + 60_000)
        }
        override fun close() = Unit
    }

    private fun scenario(): Triple<SessionBootstrap, SessionBootstrap, FakeSignalWire> {
        val wire = FakeSignalWire()
        val aliceSession = PeerSession("bob", IdentityKeyPair.generate(), localDeviceId = "alice")
        val bobSession = PeerSession("alice", IdentityKeyPair.generate(), localDeviceId = "bob")
        val alice = SessionBootstrap(aliceSession, { type, payload ->
            wire.deliver(fromA = true, type = type, payload = payload); true
        }, onSasAvailable = {})
        val bob = SessionBootstrap(bobSession, { type, payload ->
            wire.deliver(fromA = false, type = type, payload = payload); true
        }, onSasAvailable = {})
        return Triple(alice, bob, wire)
    }

    /** Plays the post office: moves every queued frame into the other transport. */
    private fun drain(wire: FakeSignalWire, alice: SessionBootstrap, bob: SessionBootstrap) {
        var guard = 0
        while (guard++ < 20) {
            var moved = false
            if (wire.inboxB.isNotEmpty()) {
                val (type, payload) = wire.inboxB.removeAt(0)
                bob.handle(type, payload)
                moved = true
            }
            if (wire.inboxA.isNotEmpty()) {
                val (type, payload) = wire.inboxA.removeAt(0)
                alice.handle(type, payload)
                moved = true
            }
            if (!moved) return
        }
    }

    @Test
    fun handshakeCompletesThroughTheSignalingPostOffice() {
        val (alice, bob, wire) = scenario()
        assertTrue(alice.startAsInitiator("sid-1"))
        drain(wire, alice, bob)
        assertTrue("hello should be forwarded", wire.forwarded.contains(SessionBootstrap.TYPE_HELLO))
        assertTrue("accept should be forwarded", wire.forwarded.contains(SessionBootstrap.TYPE_ACCEPT))
    }

    @Test
    fun bothSidesGetTheSameSasAndNothingSendsBeforeConfirmation() = runBlocking {
        val wire = FakeSignalWire()
        val aliceSession = PeerSession("bob", IdentityKeyPair.generate(), localDeviceId = "alice")
        val bobSession = PeerSession("alice", IdentityKeyPair.generate(), localDeviceId = "bob")
        val aliceSas = mutableListOf<String>()
        val bobSas = mutableListOf<String>()
        val alice = SessionBootstrap(aliceSession, { t, p -> wire.deliver(true, t, p); true }) { aliceSas += it }
        val bob = SessionBootstrap(bobSession, { t, p -> wire.deliver(false, t, p); true }) { bobSas += it }

        alice.startAsInitiator("sid-1")
        drain(wire, alice, bob)

        assertEquals(aliceSas.last(), bobSas.last())

        // Neither side may send yet: the SAS has not been confirmed by a human.
        val relay = FakeRelay()
        aliceSession.attachRelay(relay)
        val blocked = aliceSession.send(Feature.CHAT, "hi".toByteArray(), 1, "m-1")
        assertFalse(blocked.delivered)
        assertEquals(TransportErrorCodes.PEER_NOT_VERIFIED, blocked.error)
        assertTrue(relay.published.isEmpty())

        // Alice confirms; Bob has not, so Alice still cannot be sure Bob verified her.
        assertTrue(alice.confirmSas())
        drain(wire, alice, bob)
        assertTrue(bob.confirmSas())
        drain(wire, alice, bob)
        assertTrue(alice.isReady())
        assertTrue(bob.isReady())

        val delivered = aliceSession.send(Feature.CHAT, "verified".toByteArray(), 1, "m-2")
        assertTrue(delivered.delivered)
        assertEquals("verified", String(bobSession.open(relay.published.single())))
    }

    @Test
    fun aTamperedHelloIsRejectedAndLeavesNoSession() {
        val wire = FakeSignalWire()
        val aliceSession = PeerSession("bob", IdentityKeyPair.generate(), localDeviceId = "alice")
        val bobSession = PeerSession("alice", IdentityKeyPair.generate(), localDeviceId = "bob")
        val bob = SessionBootstrap(bobSession, { t, p -> wire.deliver(false, t, p); true }) {}

        bob.handle(
            SessionBootstrap.TYPE_HELLO,
            JSONObject().apply {
                put("sid", "sid-1")
                put("idk", "not-base64!!")
                put("eph", "also-not-base64")
            }
        )
        assertEquals(null, bobSession.sasCode)
    }

    @Test
    fun transportSignalTypesAreRecognisedAndOthersAreNot() {
        assertTrue(SessionBootstrap.isTransportSignal(SessionBootstrap.TYPE_HELLO))
        assertTrue(SessionBootstrap.isTransportSignal(SessionBootstrap.TYPE_ACCEPT))
        assertTrue(SessionBootstrap.isTransportSignal(SessionBootstrap.TYPE_CONFIRM))
        assertFalse(SessionBootstrap.isTransportSignal("call_offer"))
        assertFalse(SessionBootstrap.isTransportSignal(null))
        assertFalse(SessionBootstrap.isTransportSignal("transport_unknown"))
    }
}
