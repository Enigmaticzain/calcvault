package com.calcvault.network.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PeerTrustAndSecurityTest {

    private class MemoryPersistence : TrustPersistence {
        val values = mutableMapOf<String, String>()
        override fun load(peerId: String): String? = values[peerId]
        override fun save(peerId: String, fingerprint: String, verifiedAt: Long) {
            values[peerId] = fingerprint
        }

        override fun clear(peerId: String) {
            values.remove(peerId)
        }
    }

    private fun pair(): Pair<EstablishedHandshake, EstablishedHandshake> {
        val alice = IdentityKeyPair.generate()
        val bob = IdentityKeyPair.generate()
        val initiator = HandshakeEngine(alice)
        val responder = HandshakeEngine(bob)
        val started = initiator.startInitiator("s")
        val responded = responder.acceptInitiator(started.init)
        return initiator.completeInitiator(responded.finish).state to responded.state
    }

    // ── Trust store ────────────────────────────────────────────────────────

    @Test
    fun firstContactIsUnverifiedUntilSasConfirmed() {
        val store = PeerTrustStore(MemoryPersistence())
        val result = store.evaluate("bob", "fingerprint")
        assertTrue(result is PeerVerification.Unverified)
        assertEquals(TransportErrorCodes.PEER_NOT_VERIFIED, store.blockingReason("bob", "fingerprint"))

        store.rememberPending("bob", "fingerprint")
        assertTrue(store.confirm("bob", "fingerprint"))
        assertEquals(PeerVerification.Verified("fingerprint"), store.evaluate("bob", "fingerprint"))
        assertNull(store.blockingReason("bob", "fingerprint"))
    }

    @Test
    fun changedIdentityIsDetectedAndBlocksSending() {
        val persistence = MemoryPersistence()
        val store = PeerTrustStore(persistence)
        store.rememberPending("bob", "fingerprint-a")
        assertTrue(store.confirm("bob", "fingerprint-a"))

        val result = store.evaluate("bob", "fingerprint-b")
        assertTrue(result is PeerVerification.Changed)
        assertEquals(TransportErrorCodes.IDENTITY_CHANGED, store.blockingReason("bob", "fingerprint-b"))
    }

    @Test
    fun confirmRefusesAFingerprintThatWasNotNegotiated() {
        val store = PeerTrustStore()
        store.rememberPending("bob", "negotiated")
        assertFalse(store.confirm("bob", "attacker"))
        assertNull(store.pinnedFingerprint("bob"))
    }

    @Test
    fun pinningSurvivesARestartViaPersistence() {
        val persistence = MemoryPersistence()
        val first = PeerTrustStore(persistence)
        first.rememberPending("bob", "fp")
        first.confirm("bob", "fp")

        val second = PeerTrustStore(persistence)
        second.loadFromPersistence(listOf("bob"))
        assertEquals(PeerVerification.Verified("fp"), second.evaluate("bob", "fp"))
    }

    // ── Security manager ──────────────────────────────────────────────────

    @Test
    fun sealFailsClosedWithoutSession() {
        val manager = TransportSecurityManager(PeerTrustStore())
        manager.installIdentity(IdentityKeyPair.generate())
        try {
            manager.seal("bob", "hi".toByteArray(), 1, "m")
            fail("sealing without a session must fail")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.NO_SESSION, error.code)
        }
    }

    @Test
    fun sealFailsClosedWhilePeerIsUnverified() {
        val manager = TransportSecurityManager(PeerTrustStore())
        manager.installIdentity(IdentityKeyPair.generate())
        val (aliceState, _) = pair()
        val verification = manager.registerSession("bob", aliceState)
        assertTrue(verification is PeerVerification.Unverified)
        assertEquals(aliceState.sasCode, (verification as PeerVerification.Unverified).sasCode)

        try {
            manager.seal("bob", "hi".toByteArray(), 1, "m")
            fail("unverified peers must not receive payloads")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.PEER_NOT_VERIFIED, error.code)
        }
    }

    @Test
    fun sealAndOpenRoundTripAfterConfirmation() {
        val (aliceState, bobState) = pair()
        val aliceManager = TransportSecurityManager(PeerTrustStore())
        aliceManager.installIdentity(IdentityKeyPair.generate())
        aliceManager.registerSession("bob", aliceState)
        assertTrue(aliceManager.confirmPeer("bob"))

        val bobManager = TransportSecurityManager(PeerTrustStore())
        bobManager.installIdentity(IdentityKeyPair.generate())
        bobManager.registerSession("alice", bobState)
        assertTrue(bobManager.confirmPeer("alice"))

        val payload = "end to end".toByteArray()
        val envelope = aliceManager.seal("bob", payload, 1, "m-1")
        assertArrayEquals(payload, bobManager.open("alice", envelope))
    }

    @Test
    fun sameCiphertextCannotBeOpenedTwice() {
        val (aliceState, bobState) = pair()
        val aliceManager = TransportSecurityManager(PeerTrustStore())
        aliceManager.registerSession("bob", aliceState)
        aliceManager.confirmPeer("bob")
        val bobManager = TransportSecurityManager(PeerTrustStore())
        bobManager.registerSession("alice", bobState)
        bobManager.confirmPeer("alice")

        val envelope = aliceManager.seal("bob", "once".toByteArray(), 1, "m-2")
        assertEquals("once", String(bobManager.open("alice", envelope)))
        try {
            bobManager.open("alice", envelope)
            fail("replay must be rejected")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.REPLAY_REJECTED, error.code)
        }
    }

    @Test
    fun openWithWrongSessionFailsClosed() {
        val (aliceState, _) = pair()
        val manager = TransportSecurityManager(PeerTrustStore())
        manager.registerSession("bob", aliceState)
        manager.confirmPeer("bob")
        val foreign = EnvelopeCipher(ByteArray(32) { 9 }).seal("x".toByteArray(), "m", 1, 0)
        try {
            manager.open("bob", foreign)
            fail("a foreign session key must not decrypt")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.DECRYPT_FAILED, error.code)
        }
    }

    @Test
    fun identityChangeBlocksSealingEvenWithALiveSession() {
        val persistence = MemoryPersistence()
        val store = PeerTrustStore(persistence)
        store.rememberPending("bob", "pinned")
        store.confirm("bob", "pinned")

        val manager = TransportSecurityManager(store)
        val (aliceState, _) = pair()
        manager.registerSession("bob", aliceState)

        // The freshly negotiated identity is not the pinned one.
        try {
            manager.seal("bob", "hi".toByteArray(), 1, "m")
            fail("identity change must block sending")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.IDENTITY_CHANGED, error.code)
        }
    }

    @Test
    fun identityFingerprintIsStableForTheSameKey() {
        val identity = IdentityKeyPair.generate()
        val restored = IdentityKeyPair.fromStored(identity.privateKeyBytes, identity.publicKeyBytes)
        assertNotNull(restored)
        assertEquals(identity.fingerprint, restored!!.fingerprint)
    }
}
