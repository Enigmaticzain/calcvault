package com.calcvault.network.transport

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64

class TransportCryptoTest {

    private val alice = IdentityKeyPair.generate()
    private val bob = IdentityKeyPair.generate()

    private fun handshake(): Pair<EstablishedHandshake, EstablishedHandshake> {
        val initiator = HandshakeEngine(alice)
        val responder = HandshakeEngine(bob)
        val started = initiator.startInitiator("session-1")
        val responded = responder.acceptInitiator(started.init)
        val completed = initiator.completeInitiator(responded.finish)
        return completed.state to responded.state
    }

    // ── SecureEnvelope ─────────────────────────────────────────────────────

    @Test
    fun envelopeRoundTripsThroughWireBytes() {
        val key = ByteArray(32) { it.toByte() }
        val envelope = EnvelopeCipher(key).seal("hello world".toByteArray(), "msg-1", 5, 42)
        val parsed = SecureEnvelope.fromBytes(envelope.toBytes())
        assertNotNull(parsed)
        assertEquals("msg-1", parsed!!.messageId)
        assertEquals(5, parsed.type)
        assertEquals(42L, parsed.sequence)
        assertEquals(envelope.ciphertext.size, parsed.ciphertext.size)
    }

    @Test
    fun envelopeRejectsTruncatedAndCorruptFrames() {
        val key = ByteArray(32) { it.toByte() }
        val envelope = EnvelopeCipher(key).seal("payload".toByteArray(), "msg-2", 1, 0)
        val bytes = envelope.toBytes()

        assertNull(SecureEnvelope.fromBytes(null))
        assertNull(SecureEnvelope.fromBytes(ByteArray(0)))
        assertNull(SecureEnvelope.fromBytes(bytes.copyOfRange(0, 4)))
        // Header + at least one GCM byte must be present; a header-only frame is rejected.
        val headerLength = java.nio.ByteBuffer.wrap(bytes, 1, 4).int
        assertNull(SecureEnvelope.fromBytes(bytes.copyOfRange(0, 5 + headerLength)))

        val wrongVersion = bytes.copyOf().also { it[0] = 9 }
        assertNull(SecureEnvelope.fromBytes(wrongVersion))

        val impossibleHeader = bytes.copyOf().also {
            // header length far beyond the buffer must not allocate blindly
            it[1] = 0x7F
            it[2] = 0xFF.toByte()
        }
        assertNull(SecureEnvelope.fromBytes(impossibleHeader))
    }

    @Test
    fun ciphertextDoesNotContainPlaintext() {
        val key = ByteArray(32) { it.toByte() }
        val secret = "the vault code is 1234".toByteArray()
        val envelope = EnvelopeCipher(key).seal(secret, "msg-3", 1, 0)
        val haystack = envelope.toBytes().toString(Charsets.ISO_8859_1)
        assertFalse(haystack.contains(String(secret, Charsets.ISO_8859_1)))
    }

    @Test
    fun tamperedCiphertextFailsClosed() {
        val key = ByteArray(32) { it.toByte() }
        val cipher = EnvelopeCipher(key)
        val envelope = cipher.seal("integrity".toByteArray(), "msg-4", 1, 0)
        val tampered = envelope.copy(ciphertext = envelope.ciphertext.copyOf().also { it[0] = (it[0] + 1).toByte() })
        try {
            cipher.open(tampered)
            fail("tampered ciphertext must not decrypt")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.DECRYPT_FAILED, error.code)
        }
    }

    @Test
    fun headerTamperingBreaksAssociatedData() {
        val key = ByteArray(32) { it.toByte() }
        val cipher = EnvelopeCipher(key)
        val envelope = cipher.seal("bound".toByteArray(), "msg-5", 3, 7)
        // A relay that re-targets a message id must break AEAD verification.
        val retargeted = envelope.copy(messageId = "other-message")
        try {
            cipher.open(retargeted)
            fail("associated data must bind the routing header")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.DECRYPT_FAILED, error.code)
        }
    }

    // ── Handshake ──────────────────────────────────────────────────────────

    @Test
    fun handshakeDerivesIdenticalKeysAndSas() {
        val (a, b) = handshake()
        assertArrayEquals(a.sessionKey, b.sessionKey)
        assertEquals(a.sasCode, b.sasCode)
        assertEquals(6, a.sasCode.length)
        assertTrue(a.sasCode.all { it.isDigit() })
        assertArrayEquals(a.peerIdentityPublicKey, bob.publicKeyBytes)
        assertArrayEquals(b.peerIdentityPublicKey, alice.publicKeyBytes)
    }

    @Test
    fun handshakeRejectsSubstitutedIdentityKey() {
        val mallory = IdentityKeyPair.generate()
        val initiator = HandshakeEngine(alice)
        val started = initiator.startInitiator("session-x")
        // Mallory answers pretending to be Bob; the initiator derives a key with
        // Mallory, so the SAS differs from the one Bob would show.
        val responded = HandshakeEngine(mallory).acceptInitiator(started.init)
        val completed = initiator.completeInitiator(responded.finish)

        val withBob = HandshakeEngine(bob).acceptInitiator(started.init)
        assertNotEquals(completed.state.sasCode, withBob.state.sasCode)
        assertNotEquals(
            Base64.getEncoder().encodeToString(completed.state.sessionKey),
            Base64.getEncoder().encodeToString(withBob.state.sessionKey)
        )
    }

    @Test
    fun handshakeFailsClosedOnGarbage() {
        try {
            HandshakeEngine(bob).acceptInitiator(
                HandshakeInit("s", ByteArray(8), ByteArray(8), 0)
            )
            fail("invalid key material must be rejected")
        } catch (error: TransportSecurityException) {
            assertEquals(TransportErrorCodes.HANDSHAKE_FAILED, error.code)
        }
    }

    // ── Replay guard ───────────────────────────────────────────────────────

    @Test
    fun replayGuardRejectsDuplicateNonceAndStaleSequence() {
        val guard = ReplayGuard()
        assertTrue(guard.accept("nonce-1", 1))
        assertTrue(guard.accept("nonce-2", 2))

        // identical nonce replayed
        assertFalse(guard.accept("nonce-1", 1))
        // re-wrapped old sequence
        assertFalse(guard.accept("nonce-3", 2))
        // brand new sequence is still accepted
        assertTrue(guard.accept("nonce-4", 3))
    }

    @Test
    fun replayGuardRejectsSequencesFarBehindTheWindow() {
        val guard = ReplayGuard(capacity = 16, sequenceWindow = 4)
        assertTrue(guard.accept("a", 1))
        assertTrue(guard.accept("b", 100))
        assertFalse(guard.accept("c", 90))
        assertTrue(guard.accept("d", 101))
    }
}
