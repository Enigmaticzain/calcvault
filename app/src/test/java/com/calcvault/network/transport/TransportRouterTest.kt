package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransportRouterTest {

    private class FakeDirectLink(
        override val kind: TransportKind,
        var connectResult: Boolean = true,
        var sendResult: Boolean = true
    ) : DirectLink {
        private var up = false
        var connectCalls = 0
        var sendCalls = 0
        override val connected: Boolean get() = up

        override suspend fun connect(timeoutMs: Long): Boolean {
            connectCalls += 1
            up = connectResult
            return connectResult
        }

        override suspend fun send(envelope: SecureEnvelope): Boolean {
            sendCalls += 1
            return up && sendResult
        }

        override fun close() {
            up = false
        }
    }

    private class FakeRelayLink(
        override val kind: TransportKind,
        override val available: Boolean = true,
        var accept: Boolean = true,
        var errorOnReject: String? = null
    ) : RelayLink {
        var published = mutableListOf<SecureEnvelope>()
        override suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck {
            published += envelope
            return if (accept) RelayAck.accepted(System.currentTimeMillis() + 60_000)
            else RelayAck.rejected(errorOnReject ?: TransportErrorCodes.RELAY_UNAVAILABLE)
        }

        override fun close() = Unit
    }

    private val envelope = EnvelopeCipher(ByteArray(32)).seal("x".toByteArray(), "m", 1, 0)

    @Test
    fun directPathIsPreferredForChat() = runBlocking {
        val router = TransportRouter()
        val lan = FakeDirectLink(TransportKind.DIRECT_LAN_TCP)
        val relay = FakeRelayLink(TransportKind.RELAY_HTTP)
        router.registerDirect(lan)
        router.registerRelay(relay)

        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.DIRECT_LAN_TCP, outcome.transport)
        assertTrue(relay.published.isEmpty())
    }

    @Test
    fun relayIsUsedOnlyAfterDirectSendFails() = runBlocking {
        val router = TransportRouter()
        val webrtc = FakeDirectLink(TransportKind.DIRECT_WEBRTC, sendResult = false)
        val relay = FakeRelayLink(TransportKind.RELAY_HTTP)
        router.registerDirect(webrtc)
        router.registerRelay(relay)

        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.RELAY_HTTP, outcome.transport)
        assertEquals(1, webrtc.sendCalls)
        assertEquals(1, relay.published.size)
    }

    @Test
    fun anUnconnectedDirectLinkIsNeverTreatedAsDelivered() = runBlocking {
        val router = TransportRouter()
        val webrtc = FakeDirectLink(TransportKind.DIRECT_WEBRTC, connectResult = false)
        router.registerDirect(webrtc)

        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.RELAY_UNAVAILABLE, outcome.error)
    }

    @Test
    fun callsNeverFallBackToTheRelay() = runBlocking {
        val router = TransportRouter()
        val relay = FakeRelayLink(TransportKind.RELAY_WS)
        router.registerRelay(relay)

        val outcome = router.send(Feature.CALLS, envelope, "bob")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.DIRECT_UNAVAILABLE, outcome.error)
        assertTrue(relay.published.isEmpty())
    }

    @Test
    fun callsReportMissingTurnWhenNoDirectPathExists() = runBlocking {
        val router = TransportRouter()
        val usable = router.establish(Feature.CALLS)
        assertTrue(usable.isEmpty())
        assertEquals(TransportErrorCodes.TURN_NOT_CONFIGURED, router.snapshot(relayAvailable = true).lastError)
    }

    @Test
    fun screenShareIsDirectOnlyEvenWhenRelayIsAvailable() = runBlocking {
        val router = TransportRouter()
        val relay = FakeRelayLink(TransportKind.RELAY_WS)
        router.registerRelay(relay)
        val outcome = router.send(Feature.SCREEN_SHARE, envelope, "bob")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.DIRECT_UNAVAILABLE, outcome.error)
        assertTrue(relay.published.isEmpty())
    }

    @Test
    fun filesAndSyncCanRelayButStillPreferDirect() = runBlocking {
        for (feature in listOf(Feature.FILES, Feature.SYNC)) {
            val router = TransportRouter()
            val relay = FakeRelayLink(TransportKind.RELAY_HTTP)
            router.registerRelay(relay)
            val outcome = router.send(feature, envelope, "bob")
            assertTrue("$feature should relay", outcome.delivered)
            assertEquals(TransportKind.RELAY_HTTP, outcome.transport)
        }
    }

    // ── Tor ────────────────────────────────────────────────────────────────

    @Test
    fun torRequestedButUnverifiedFailsClosedInsteadOfFallingBack() = runBlocking {
        val router = TransportRouter()
        val lan = FakeDirectLink(TransportKind.DIRECT_LAN_TCP)
        val relay = FakeRelayLink(TransportKind.RELAY_HTTP)
        router.registerDirect(lan)
        router.registerRelay(relay)
        router.setTorMode(requested = true, routeVerified = false)

        assertEquals(TransportErrorCodes.TOR_UNAVAILABLE, router.precondition(Feature.CHAT))
        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.TOR_UNAVAILABLE, outcome.error)
        assertEquals(0, lan.connectCalls)
        assertTrue(relay.published.isEmpty())
    }

    @Test
    fun verifiedTorUsesRelayOnlyAndNeverTouchesDirectLinks() = runBlocking {
        val router = TransportRouter()
        val lan = FakeDirectLink(TransportKind.DIRECT_LAN_TCP)
        val webrtc = FakeDirectLink(TransportKind.DIRECT_WEBRTC)
        val relay = FakeRelayLink(TransportKind.RELAY_HTTP)
        router.registerDirect(lan)
        router.registerDirect(webrtc)
        router.registerRelay(relay)
        router.setTorMode(requested = true, routeVerified = true)

        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.RELAY_HTTP, outcome.transport)
        // No direct connect attempt at all: no WebRTC/STUN/UDP/DNS traffic.
        assertEquals(0, lan.connectCalls)
        assertEquals(0, webrtc.connectCalls)
    }

    @Test
    fun callsAndScreenShareAreUnsupportedOverTor() = runBlocking {
        val router = TransportRouter()
        router.setTorMode(requested = true, routeVerified = true)
        assertEquals(TransportErrorCodes.TOR_UNSUPPORTED_FEATURE, router.precondition(Feature.CALLS))
        assertEquals(TransportErrorCodes.TOR_UNSUPPORTED_FEATURE, router.precondition(Feature.SCREEN_SHARE))
        val outcome = router.send(Feature.CALLS, envelope, "bob")
        assertFalse(outcome.delivered)
        assertEquals(TransportErrorCodes.TOR_UNSUPPORTED_FEATURE, outcome.error)
    }

    @Test
    fun leavingTorModeRestoresDirectTransport() = runBlocking {
        val router = TransportRouter()
        val lan = FakeDirectLink(TransportKind.DIRECT_LAN_TCP)
        router.registerDirect(lan)
        router.setTorMode(requested = true, routeVerified = true)
        val directAfterTor = router.establish(Feature.CHAT).firstOrNull { it.isDirect }
        assertEquals(TransportKind.NONE, directAfterTor ?: TransportKind.NONE)
        router.setTorMode(requested = false, routeVerified = false)
        val outcome = router.send(Feature.CHAT, envelope, "bob")
        assertTrue(outcome.delivered)
        assertEquals(TransportKind.DIRECT_LAN_TCP, outcome.transport)
    }

    @Test
    fun policyKeepsFeaturesOnSeparatePaths() {
        assertTrue(TransportPolicies.CALLS.directOrder == listOf(DirectPath.WEBRTC))
        assertTrue(TransportPolicies.CHAT.directOrder.contains(DirectPath.LAN_TCP))
        assertFalse(TransportPolicies.CALLS.allowRelayFallback)
        assertTrue(TransportPolicies.CHAT.allowRelayFallback)
        assertTrue(TransportPolicies.SYNC.allowRelayFallback)
        assertFalse(TransportPolicies.SCREEN_SHARE.allowTor)
    }
}

class TorRoutingGateTest {

    @Test
    fun gateStaysClosedWhenTheProbeFails() {
        val gate = TorRoutingGate("127.0.0.1", 9050, "example.onion:443") { _, _ -> false }
        assertFalse(gate.verify())
        assertEquals(TransportErrorCodes.TOR_UNAVAILABLE, gate.requireVerified())
        assertEquals(null, gate.relayEndpoint())
    }

    @Test
    fun gateOpensOnlyAfterARealProbe() {
        var probeCalled = false
        val gate = TorRoutingGate("127.0.0.1", 9050, "example.onion:443") { host, port ->
            probeCalled = true
            host == "127.0.0.1" && port == 9050
        }
        assertTrue(gate.verify())
        assertTrue(probeCalled)
        assertEquals(null, gate.requireVerified())
        assertEquals("example.onion:443", gate.relayEndpoint())
    }

    @Test
    fun misconfiguredProxyNeverVerifies() {
        val gate = TorRoutingGate("", 0, "example.onion:443") { _, _ -> true }
        assertFalse(gate.verify())
    }
}

class IceConfigTest {

    @Test
    fun emptyConfigurationIsStunOnlyAndReportsNoTurn() {
        val config = IceServerConfig.parse("")
        assertFalse(config.turnConfigured)
        assertTrue(config.stunUrls.isNotEmpty())
    }

    @Test
    fun turnEntriesParseFromDeploymentFormat() {
        val config = IceServerConfig.parse(
            "stun:stun.example.org:3478\n" +
                "turns:turn.example.org:5349?transport=tcp,VaultUser,secret"
        )
        assertTrue(config.turnConfigured)
        val turn = config.effectiveTurnEntries.single()
        assertEquals("turns:turn.example.org:5349?transport=tcp", turn.url)
        assertEquals("VaultUser", turn.username)
        assertEquals("secret", turn.credential)
    }

    @Test
    fun turnEntryWithoutCredentialsIsIgnored() {
        val config = IceServerConfig.parse("turn:turn.example.org:3478")
        assertFalse(config.turnConfigured)
    }
}
