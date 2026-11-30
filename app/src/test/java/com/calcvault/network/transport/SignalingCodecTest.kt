package com.calcvault.network.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class SignalingCodecTest {

    private val alice = IdentityKeyPair.generate()
    private val bob = IdentityKeyPair.generate()

    private fun handshakeInit(): HandshakeInit {
        val started = HandshakeEngine(alice).startInitiator("sid-1")
        return started.init
    }

    @Test
    fun helloRoundTripsIdentityAndEphemeralKeys() {
        val init = handshakeInit()
        val flight = SignalingCodec.hello(init, "alice", "bob")
        val decoded = SignalingCodec.decode(flight.json)
        assertTrue(decoded is SignalingCodec.Signal.Hello)
        val hello = decoded as SignalingCodec.Signal.Hello
        assertEquals("alice", hello.from)
        assertEquals("bob", hello.to)
        assertEquals("sid-1", hello.init.sessionId)
        assertEquals(
            Base64.getEncoder().encodeToString(alice.publicKeyBytes),
            Base64.getEncoder().encodeToString(hello.init.identityPublicKey)
        )
    }

    @Test
    fun offerCarriesSignalAndHandshakeInitForLateJoiners() {
        val init = handshakeInit()
        val flight = SignalingCodec.offer("sid-1", "alice", "bob", "v=0\r\noffer", init)
        val decoded = SignalingCodec.decode(flight.json) as SignalingCodec.Signal.Offer
        assertEquals("v=0\r\noffer", decoded.sdp)
        assertNotNull(decoded.handshakeInit)
        assertEquals(Base64.getEncoder().encodeToString(alice.publicKeyBytes),
            Base64.getEncoder().encodeToString(decoded.handshakeInit!!.identityPublicKey))
    }

    @Test
    fun answerCarriesResponderIdentity() {
        val engineA = HandshakeEngine(alice)
        val engineB = HandshakeEngine(bob)
        val started = engineA.startInitiator("sid-1")
        val responded = engineB.acceptInitiator(started.init)
        val flight = SignalingCodec.answer("sid-1", "bob", "alice", "v=0\r\nanswer", responded.finish)
        val decoded = SignalingCodec.decode(flight.json) as SignalingCodec.Signal.Answer
        assertEquals("v=0\r\nanswer", decoded.sdp)
        assertEquals(
            Base64.getEncoder().encodeToString(bob.publicKeyBytes),
            Base64.getEncoder().encodeToString(decoded.handshakeFinish!!.identityPublicKey)
        )
    }

    @Test
    fun iceCandidatesKeepMidAndLineIndex() {
        val candidate = "candidate:1 1 udp 1 1.2.3.4 5000 typ host"
        val flight = SignalingCodec.ice("sid-1", "alice", "bob", candidate, "video", 3)
        val decoded = SignalingCodec.decode(flight.json) as SignalingCodec.Signal.Ice
        assertEquals("video", decoded.sdpMid)
        assertEquals(3, decoded.sdpMLineIndex)
        assertTrue(decoded.candidate.contains("candidate:1"))
    }

    @Test
    fun ackCarriesNonceAndResult() {
        val flight = SignalingCodec.ack("bob", "alice", "nonce-1", true)
        val decoded = SignalingCodec.decode(flight.json) as SignalingCodec.Signal.Ack
        assertEquals("nonce-1", decoded.nonce)
        assertTrue(decoded.accepted)
    }

    @Test
    fun malformedJsonIsRejected() {
        assertNull(SignalingCodec.decode(""))
        assertNull(SignalingCodec.decode("not-json"))
        assertNull(SignalingCodec.decode("{\"no_type\":1}"))
        assertNull(SignalingCodec.decode("{\"type\":\"hello\"}"))
    }

    @Test
    fun unknownTypesArePreservedForDiagnostics() {
        val decoded = SignalingCodec.decode("{\"type\":\"future_thing\",\"from\":\"a\",\"to\":\"b\"}")
        assertTrue(decoded is SignalingCodec.Signal.Unknown)
    }

    @Test
    fun quoteInjectionCannotBreakTheEnvelope() {
        val evil = "x\"}\u0000{\"type\":\"relay_ack\",\"n\":\"forged"
        val flight = SignalingCodec.bye("sid", "a", evil)
        val decoded = SignalingCodec.decode(flight.json)
        assertTrue(decoded is SignalingCodec.Signal.Bye)
        assertEquals(evil.take(128).length.coerceAtMost(evil.length), (decoded as SignalingCodec.Signal.Bye).to.length)
        assertNotEquals("forged", decoded.sessionId)
    }
}

class RelayWireCodecTest {

    private val key = ByteArray(32) { 3 }
    private val cipher = EnvelopeCipher(key)

    @Test
    fun relayBodyContainsNoPlaintextAndIsDecodable() {
        val secret = "wire me the vault key"
        val envelope = cipher.seal(secret.toByteArray(), "m-1", 2, 9)
        val body = RelayWireCodec.encode("alice", "bob", "sid", envelope)

        assertFalse(body.contains(secret))
        assertTrue(body.contains("A256GCM"))
        assertTrue(body.contains("\"ct\""))

        val decoded = RelayWireCodec.decode(body)
        assertNotNull(decoded)
        assertEquals("alice", decoded!!.from)
        assertEquals("bob", decoded.to)
        assertEquals("sid", decoded.sessionId)
        assertEquals(envelope.nonce, decoded.nonce)
        assertEquals(9L, decoded.sequence)
    }

    @Test
    fun decodedRelayPayloadDecryptsOnTheRecipient() {
        val envelope = cipher.seal("hello recipient".toByteArray(), "m-2", 1, 1)
        val body = RelayWireCodec.encode("alice", "bob", "sid", envelope)
        val decoded = RelayWireCodec.decode(body)!!
        val rebuilt = RelayWireCodec.toEnvelope(decoded, "m-2", 1)
        assertEquals("hello recipient", String(EnvelopeCipher(key).open(rebuilt)))
    }

    @Test
    fun relayBodyWithoutCiphertextIsRejected() {
        assertNull(RelayWireCodec.decode("{\"from\":\"a\",\"to\":\"b\",\"n\":\"x\"}"))
        assertNull(RelayWireCodec.decode("{\"from\":\"a\",\"to\":\"b\",\"n\":\"x\",\"ct\":\"!!!\"}"))
    }
}
