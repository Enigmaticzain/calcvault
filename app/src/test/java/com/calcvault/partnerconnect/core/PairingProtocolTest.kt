package com.calcvault.partnerconnect.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PairingProtocolTest {

    private class Pair(
        val aliceIdentity: JcePairingIdentity = JcePairingIdentity.generate("alice-device"),
        val bobIdentity: JcePairingIdentity = JcePairingIdentity.generate("bob-device"),
        var now: Long = 1_000_000L
    ) {
        fun alice(isRevoked: (String) -> Boolean = { false }) = PairingProtocol(
            identity = aliceIdentity,
            role = PairingProtocol.Role.INITIATOR,
            clock = { now },
            isRevoked = isRevoked
        )

        fun bob(isRevoked: (String) -> Boolean = { false }) = PairingProtocol(
            identity = bobIdentity,
            role = PairingProtocol.Role.RESPONDER,
            clock = { now },
            isRevoked = isRevoked
        )
    }

    private fun establishHappyPath(p: Pair): Pair<PairingResult, PairingResult> {
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        val m4 = bob.processIdentity(m3)
        alice.processIdentityAck(m4)

        assertEquals(alice.safetyNumber(), bob.safetyNumber())

        val cAlice = alice.confirmSafetyNumberLocally(true)
        val cBob = bob.confirmSafetyNumberLocally(true)
        assertNotNull(cAlice)
        assertNotNull(cBob)
        bob.processConfirmation(cAlice!!)
        alice.processConfirmation(cBob!!)

        return alice.establish() to bob.establish()
    }

    @Test
    fun happyPathEstablishesMatchingRootKeysAndSafetyNumbers() {
        val p = Pair()
        val (aliceResult, bobResult) = establishHappyPath(p)

        assertEquals("bob-device", aliceResult.partnerDeviceId)
        assertEquals("alice-device", bobResult.partnerDeviceId)
        assertEquals(aliceResult.safetyNumber, bobResult.safetyNumber)
        assertArrayEquals(aliceResult.pairingRootKey, bobResult.pairingRootKey)
        assertEquals(32, aliceResult.pairingRootKey.size)
        assertEquals(
            PairingProtocol.fingerprint(p.bobIdentity.publicKey),
            aliceResult.partnerIdentityFingerprint
        )
    }

    @Test
    fun pairingCodeHasExpectedFormat() {
        val p = Pair()
        val alice = p.alice()
        alice.createOffer()
        val code = alice.currentCode()
        assertEquals(PairingProtocol.CODE_LENGTH, code.length)
        assertTrue(code.all { it in PairingProtocol.CODE_ALPHABET })
    }

    @Test
    fun wrongCodeFailsIntegrityCheck() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val wrong = "ZZZZZZZZ"
        val m2 = try {
            bob.acceptOffer(m1, wrong)
        } catch (e: PairingException) {
            fail("code is not validated until identity MAC check: ${e.reason}")
            return
        }
        val m3 = alice.processResponse(m2)
        try {
            bob.processIdentity(m3)
            fail("expected MAC failure with wrong code")
        } catch (e: PairingException) {
            assertEquals("identity_mac_mismatch", e.reason)
        }
    }

    @Test
    fun expiredOfferIsRejected() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        p.now += PairingProtocol.OFFER_TTL_MS + 1
        try {
            bob.acceptOffer(m1, alice.currentCode())
            fail("expected expired offer")
        } catch (e: PairingException) {
            assertEquals("offer_expired", e.reason)
        }
    }

    @Test
    fun bothUsersMustConfirmSafetyNumber() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        val m4 = bob.processIdentity(m3)
        alice.processIdentityAck(m4)

        // Only the initiator approves so far.
        alice.confirmSafetyNumberLocally(true)
        try {
            alice.establish()
            fail("establish must require both confirmations")
        } catch (e: IllegalStateException) {
            // expected
        }

        // The responder declines: pairing must abort.
        val m5 = bob.confirmSafetyNumberLocally(false)
        assertEquals(null, m5)
        assertEquals(PairingProtocol.State.ABORTED, bob.state)
    }

    @Test
    fun declineFromEitherSidePreventsEstablishment() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        val m4 = bob.processIdentity(m3)
        alice.processIdentityAck(m4)

        val cAlice = alice.confirmSafetyNumberLocally(true)!!
        bob.processConfirmation(cAlice)
        // Bob approved on his device too — but Alice cancels at the last moment.
        val cBob = bob.confirmSafetyNumberLocally(true)!!
        alice.abort("local_user_declined")
        try {
            alice.processConfirmation(cBob)
            fail("aborted protocol must not accept confirmations")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun revokedIdentityCannotPair() {
        val p = Pair()
        val aliceFp = PairingProtocol.fingerprint(p.aliceIdentity.publicKey)
        val alice = p.alice()
        val bob = p.bob(isRevoked = { it == aliceFp })
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        try {
            bob.processIdentity(m3)
            fail("revoked identity must be refused at verification")
        } catch (e: PairingException) {
            assertEquals("revoked_identity", e.reason)
        }
    }

    @Test
    fun replayedMessagesAreRejected() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        bob.processIdentity(m3)
        try {
            bob.processIdentity(m3)
            fail("replayed M3 must be rejected")
        } catch (e: IllegalStateException) {
            // expected: state machine has moved on
        }
        try {
            alice.processResponse(m2)
            fail("replayed M2 must be rejected")
        } catch (e: IllegalStateException) {
            // expected
        }
    }

    @Test
    fun forgedIdentitySignatureIsRejected() {
        val p = Pair()
        val alice = p.alice()
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)

        // Attacker replaces the signature inside M3.
        val tampered = org.json.JSONObject(m3).put("sig", "AAAA").toString()
        try {
            bob.processIdentity(tampered)
            fail("forged signature must be rejected")
        } catch (e: PairingException) {
            assertTrue(
                e.reason == "identity_mac_mismatch" || e.reason == "identity_signature_invalid"
            )
        }
    }

    @Test
    fun revokedDeviceCannotSilentlyRepair() {
        val p = Pair()
        val bobFp = PairingProtocol.fingerprint(p.bobIdentity.publicKey)
        val alice = p.alice(isRevoked = { it == bobFp })
        val bob = p.bob()
        val m1 = alice.createOffer()
        val m2 = bob.acceptOffer(m1, alice.currentCode())
        val m3 = alice.processResponse(m2)
        val m4 = bob.processIdentity(m3)
        try {
            alice.processIdentityAck(m4)
            fail("revoked device must not be accepted")
        } catch (e: PairingException) {
            assertEquals("revoked_identity", e.reason)
        }
    }

    @Test
    fun rateLimiterBlocksRepeatedAttempts() {
        val limiter = RateLimiter(capacity = 2, refillPerMinute = 1)
        assertTrue(limiter.tryAcquire())
        assertTrue(limiter.tryAcquire())
        assertFalse(limiter.tryAcquire())
    }

    @Test
    fun rateLimiterLocksOutAfterConsecutiveFailures() {
        var now = 0L
        val limiter = RateLimiter(
            capacity = 5,
            refillPerMinute = 1,
            lockoutAfter = 3,
            lockoutMs = 60_000L,
            clock = { now }
        )
        limiter.recordFailure()
        limiter.recordFailure()
        limiter.recordFailure()
        assertTrue(limiter.isLocked())
        assertFalse(limiter.tryAcquire())
        now += 61_000L
        assertFalse(limiter.isLocked())
        assertTrue(limiter.tryAcquire())
    }
}
