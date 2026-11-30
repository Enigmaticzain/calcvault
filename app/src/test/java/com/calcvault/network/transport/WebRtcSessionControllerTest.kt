package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebRtcSessionControllerTest {

    private class FakeWebRtcTransport(
        var offerSdp: String? = "v=0\r\noffer",
        var answerSdp: String? = "v=0\r\nanswer",
        var acceptOfferResult: String? = "v=0\r\nanswer-from-fake",
        var acceptAnswerResult: Boolean = true,
        var candidateResult: Boolean = true
    ) : WebRtcTransport {
        override var connected: Boolean = false
        val appliedCandidates = mutableListOf<String>()
        val bufferedAtTransport = mutableListOf<String>()
        var configureCalls = 0
        var lastConfig: IceServerConfig? = null
        var closeCalls = 0
        var answeredWith: String? = null

        override suspend fun configureIce(config: IceServerConfig) {
            configureCalls += 1
            lastConfig = config
        }

        override suspend fun createOffer(): String? = offerSdp

        override suspend fun acceptOffer(sdp: String): String? {
            answeredWith = sdp
            return acceptOfferResult
        }

        override suspend fun acceptAnswer(sdp: String): Boolean = acceptAnswerResult

        override suspend fun addRemoteCandidate(candidate: String, sdpMid: String, sdpMLineIndex: Int): Boolean {
            if (!candidateResult) return false
            bufferedAtTransport += candidate
            return true
        }

        override fun close() {
            closeCalls += 1
            connected = false
        }
    }

    private val config = IceServerConfig.parse("turns:turn.example.org:5349,VaultUser,secret")

    @Test
    fun candidatesArrivingBeforeTheAnswerAreBufferedThenFlushed() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)

        assertNotNull(controller.startOffer())
        // Candidate arrives before the answer has been applied.
        assertTrue(controller.addCandidate("candidate:1 1 udp", "audio", 0))
        assertTrue(controller.addCandidate("candidate:2 1 udp", "audio", 0))
        assertTrue(transport.bufferedAtTransport.isEmpty())
        assertEquals(2, controller.bufferedCandidateCount)

        assertTrue(controller.handleAnswer("v=0\r\nremote-answer"))
        assertEquals(listOf("candidate:1 1 udp", "candidate:2 1 udp"), transport.bufferedAtTransport)
        assertEquals(0, controller.bufferedCandidateCount)
    }

    @Test
    fun candidatesAreAppliedImmediatelyAfterNegotiation() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        controller.startOffer()
        controller.handleAnswer("v=0\r\nremote-answer")

        assertTrue(controller.addCandidate("candidate:3 1 udp", "video", 1))
        assertEquals(listOf("candidate:3 1 udp"), transport.bufferedAtTransport)
    }

    @Test
    fun malformedCandidateIsRejectedAndCounted() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        controller.startOffer()
        controller.handleAnswer("v=0")

        assertFalse(controller.addCandidate("", "audio", 0))
        assertEquals(1, controller.rejectedCandidateCount)
    }

    @Test
    fun answerBeforeOfferIsRejectedAsOutOfOrder() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        // No offer started: an unsolicited answer must not move the state machine.
        assertFalse(controller.handleAnswer("v=0\r\nanswer"))
        assertEquals("answer_out_of_order", controller.lastError)
    }

    @Test
    fun answeredOfferProducesAnswerSdp() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        val answer = controller.handleOffer("v=0\r\nremote-offer")
        assertEquals("v=0\r\nanswer-from-fake", answer)
        assertEquals("v=0\r\nremote-offer", transport.answeredWith)
    }

    @Test
    fun iceFailureTriggersOneRestartThenFailsClosed() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        controller.startOffer()
        controller.handleAnswer("v=0")

        val restartOffer = controller.handleIceFailure(allowRestart = true)
        assertEquals("v=0\r\noffer", restartOffer)
        assertEquals(1, transport.closeCalls)

        val secondAttempt = controller.handleIceFailure(allowRestart = false)
        assertNull(secondAttempt)
        assertEquals(WebRtcSessionController.State.FAILED, controller.state)
        assertEquals("ice_failed", controller.lastError)
    }

    @Test
    fun connectionStateIsOnlyConnectedWhenTransportSaysSo() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        controller.startOffer()
        assertEquals(WebRtcSessionController.State.OFFERING, controller.state)

        controller.onConnected()
        assertEquals(WebRtcSessionController.State.CONNECTED, controller.state)
    }

    @Test
    fun turnConfigIsAppliedToThePeerConnection() = runBlocking {
        val transport = FakeWebRtcTransport()
        val controller = WebRtcSessionController(transport, config)
        controller.startOffer()
        assertTrue(transport.lastConfig!!.turnConfigured)
        assertEquals("turns:turn.example.org:5349", transport.lastConfig!!.effectiveTurnEntries.single().url)
    }

    @Test
    fun missingOfferSdpFailsInsteadOfPretendingSuccess() = runBlocking {
        val transport = FakeWebRtcTransport(offerSdp = null)
        val controller = WebRtcSessionController(transport, config)
        assertNull(controller.startOffer())
        assertEquals(WebRtcSessionController.State.FAILED, controller.state)
        assertEquals(TransportErrorCodes.DIRECT_UNAVAILABLE, controller.lastError)
    }
}
