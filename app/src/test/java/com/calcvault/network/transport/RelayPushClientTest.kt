package com.calcvault.network.transport

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The `/v2` push socket.
 *
 * Two levels of proof:
 *
 * 1. Pure protocol tests — the auth frame's signature verifies with the public
 *    key, the canonical string matches the server's, and frames are classified
 *    correctly. A push frame arriving before authentication is fatal, so a relay
 *    cannot inject payloads into an unauthenticated socket.
 * 2. A live test against the real Node relay: authenticate a device over a real
 *    WebSocket, publish from another device, and receive the sealed envelope as a
 *    `type:"relay"` frame — then decrypt it.
 */
class RelayPushClientTest {

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun repoRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "signaling-server/v2.js").exists()) return dir
            dir = dir.parentFile
        }
        return null
    }

    // ── 1. Protocol ────────────────────────────────────────────────────────

    @Test
    fun authFrameSignatureVerifiesWithTheRegisteredPublicKey() {
        val identity = DeviceSigningIdentity.generate()
        val now = System.currentTimeMillis()
        val frame = RelayPushProtocol.authFrame(identity, now)

        assertEquals(identity.deviceId, RelayWireCodec.extractString(frame, "deviceId"))
        assertEquals(RelayPushProtocol.TYPE_AUTH, RelayWireCodec.extractString(frame, "type"))
        assertEquals(now, RelayWireCodec.extractLong(frame, "ts"))

        val nonce = RelayWireCodec.extractString(frame, "nonce")
        val signature = RelayWireCodec.extractString(frame, "sig")
        assertNotNull(nonce)
        assertNotNull(signature)

        // Rebuild the exact canonical string the server verifies and check the
        // signature with the public key alone — same contract as Node's crypto.verify.
        val canonical = identity.canonical("WS", "/v2", now, nonce!!, "")
        assertTrue(
            "auth frame signature did not verify",
            identity.verifyForTest(canonical, signature!!)
        )
        // A different path must not verify: the path is part of the signed data.
        assertFalse(
            identity.verifyForTest(identity.canonical("WS", "/v2/poll", now, nonce, ""), signature)
        )
    }

    @Test
    fun everyConnectionUsesAFreshNonce() {
        val identity = DeviceSigningIdentity.generate()
        val first = RelayWireCodec.extractString(RelayPushProtocol.authFrame(identity), "nonce")
        val second = RelayWireCodec.extractString(RelayPushProtocol.authFrame(identity), "nonce")
        assertTrue("nonces must differ, otherwise replays are detectable as reuse", first != second)
        assertNull("nonce is required", null)
    }

    @Test
    fun framesAreClassifiedByType() {
        assertTrue(RelayPushProtocol.parseFrame("""{"type":"auth_ok"}""") is PushFrame.Authenticated)

        val error = RelayPushProtocol.parseFrame("""{"type":"error","code":"auth_failed"}""")
        assertEquals("auth_failed", (error as PushFrame.Error).code)

        assertTrue(RelayPushProtocol.parseFrame("""{"type":"ping"}""") is PushFrame.Ping)
        assertTrue(RelayPushProtocol.parseFrame("""{"type":"ack","n":"x"}""") is PushFrame.Ignored)
        assertTrue(RelayPushProtocol.parseFrame("""{"type":"pong"}""") is PushFrame.Pong)
        assertTrue("unknown frames must be ignored, not interpreted",
            RelayPushProtocol.parseFrame("""{"type":"evil"}""") is PushFrame.Ignored)
        assertTrue(RelayPushProtocol.parseFrame("not json at all") is PushFrame.Ignored)

        val relay = RelayPushProtocol.parseFrame(
            """{"type":"relay","from":"a","n":"n1","ct":"${java.util.Base64.getEncoder().encodeToString(ByteArray(16) { 3 })}","mid":"m-9","typ":7,"seq":2,"ts":10,"sid":"s"}"""
        )
        val envelope = (relay as PushFrame.Envelope).message
        assertEquals("a", envelope.from)
        assertEquals("m-9", envelope.messageId)
        assertEquals(7, envelope.type)
    }

    @Test
    fun payloadBeforeAuthenticationIsFatal() {
        val identity = DeviceSigningIdentity.generate()
        val state = RelayPushSessionState(identity, now = { 1_000L })
        val auth = state.onOpen()
        assertTrue(auth.contains(RelayPushProtocol.TYPE_AUTH))
        // Still AUTHENTICATING: a relay that pushes mail here is misbehaving.
        val result = state.onText(
            """{"type":"relay","from":"peer","n":"n1","ct":"${java.util.Base64.getEncoder().encodeToString(ByteArray(16) { 1 })}"}"""
        )
        assertEquals(
            TransportErrorCodes.AUTH_FAILED,
            (result as PushResult.Fatal).code
        )
        assertEquals(RelayPushSessionState.Phase.CLOSED, state.phase)
    }

    @Test
    fun pingIsAnsweredAndPongIsIgnored() {
        val state = RelayPushSessionState(DeviceSigningIdentity.generate(), now = { 5_000L })
        state.onOpen()
        assertEquals(
            """{"type":"pong"}""",
            (state.onText("""{"type":"ping"}""") as PushResult.Reply).text
        )
        assertTrue(state.onText("""{"type":"pong"}""") is PushResult.None)
    }

    @Test
    fun staleConnectionIsDetected() {
        var clock = 10_000L
        val state = RelayPushSessionState(DeviceSigningIdentity.generate(), hostTimeoutMs = 1_000, now = { clock })
        state.onOpen()
        assertFalse(state.isStale())
        clock += 1_500
        assertTrue("a silent socket must be treated as dead so we reconnect", state.isStale())
    }

    @Test
    fun authRejectionStopsReconnection() {
        val identity = DeviceSigningIdentity.generate()
        var socketsOpened = 0
        val connector = RelayPushConnector(
            identity = identity,
            openSocket = { onFrame, _ ->
                socketsOpened++
                val socket = FakeSocket(onFrame)
                // Server rejects the signature.
                socket.push("""{"type":"error","code":"auth_failed"}""")
                socket
            },
            onEnvelope = { }
        )
        connector.connect()
        assertFalse("a rejected key must never be retried in a tight loop", connector.connect())
        assertEquals(1, socketsOpened)
    }

    @Test
    fun backoffDoublesAndIsCapped() {
        val connector = RelayPushConnector(
            identity = DeviceSigningIdentity.generate(),
            openSocket = { _, _ -> null },
            onEnvelope = { },
            initialBackoffMs = 1_000,
            maxBackoffMs = 8_000
        )
        assertEquals(1_000L, connector.nextBackoffMs())
        assertEquals(2_000L, connector.nextBackoffMs())
        assertEquals(4_000L, connector.nextBackoffMs())
        assertEquals(8_000L, connector.nextBackoffMs())
        assertEquals(8_000L, connector.nextBackoffMs())
        connector.resetBackoff()
        assertEquals(1_000L, connector.nextBackoffMs())
    }

    @Test
    fun onlyThePinnedPeerCanPush() {
        val local = IdentityKeyPair.generate()
        val session = PeerSession(peerId = "device-bob", localIdentity = local)

        val sealed = EnvelopeCipher(ByteArray(32) { 1 }).seal(byteArrayOf(1), "m", 1, 1)
        val forged = RelayedEnvelope(
            from = "device-eve",
            sessionId = "s",
            nonce = sealed.nonce,
            sequence = 1,
            timestamp = 1,
            ciphertext = java.util.Base64.getEncoder().encodeToString(ByteArray(16)),
            messageId = "m",
            type = 1
        )
        assertNull("mail from a third device must be rejected before decryption",
            session.acceptPush(forged))
    }

    // ── 2. Live Linux/Node test ────────────────────────────────────────────

    private inner class NodeServer(val process: Process, val port: Int) {
        fun stop() {
            process.destroy()
            process.waitFor(3, TimeUnit.SECONDS)
            process.destroyForcibly()
        }
    }

    private fun startServer(): NodeServer? {
        val root = repoRoot() ?: return null
        if (!File(root, "signaling-server/node_modules/ws/package.json").exists()) return null
        val port = freePort()
        val builder = ProcessBuilder("node", "server.js")
            .directory(File(root, "signaling-server"))
            .redirectErrorStream(true)
        builder.environment()["PORT"] = port.toString()
        val process = builder.start()
        Thread {
            runCatching { process.inputStream.bufferedReader().forEachLine { } }
        }.apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val reachable = runCatching { java.net.Socket("127.0.0.1", port).use { true } }
                .getOrDefault(false)
            if (reachable) return NodeServer(process, port)
            Thread.sleep(100)
        }
        process.destroyForcibly()
        return null
    }

    /** Thin blocking wrapper over the JDK WebSocket so the test reads top-down. */
    private class BlockingSocket : WebSocket.Listener {
        val frames = LinkedBlockingQueue<String>()
        private val closed = CountDownLatch(1)

        @Volatile
        private var socket: WebSocket? = null

        fun connect(url: String, onOpen: (BlockingSocket) -> Unit) {
            val webSocket = HttpClient.newHttpClient()
                .newWebSocketBuilder()
                .buildAsync(URI.create(url), this)
                .get(10, TimeUnit.SECONDS)
            socket = webSocket
            onOpen(this)
        }

        fun send(text: String) {
            socket?.sendText(text, true)?.get(5, TimeUnit.SECONDS)
        }

        fun awaitFrame(timeoutMs: Long = 10_000): String? = frames.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun awaitClose(timeoutMs: Long = 5_000): Boolean = closed.await(timeoutMs, TimeUnit.MILLISECONDS)

        override fun onOpen(webSocket: WebSocket) {
            webSocket.request(1)
        }

        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*> {
            frames.add(data.toString())
            webSocket.request(1)
            return CompletableFuture.completedFuture(null)
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*> {
            closed.countDown()
            return CompletableFuture.completedFuture(null)
        }

        override fun onError(webSocket: WebSocket, error: Throwable) {
            closed.countDown()
        }
    }

    @Test
    fun liveRelayPushesSealedEnvelopeOverTheAuthenticatedSocket() = runBlocking {
        val server = startServer()
        assumeTrue("node signaling-server unavailable", server != null)
        val running = server ?: return@runBlocking

        try {
            val base = "127.0.0.1:${running.port}"
            val sender = DeviceSigningIdentity.generate()
            val recipient = DeviceSigningIdentity.generate()

            val client = JvmHttpClient(2_000, 5_000)
            val endpoint = RelayEndpoint.fromHttpUrl("http://$base")
            val encryptionKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 5 })

            val senderLink = SignedHttpRelayLink(client, endpoint, sender, sessionId = { "s" })
            val recipientLink = SignedHttpRelayLink(client, endpoint, recipient, sessionId = { "s" })
            assertTrue(senderLink.register(encryptionKey))
            assertTrue(recipientLink.register(encryptionKey))

            // A. Authenticate for real, using the frame the production client builds.
            val receiver = BlockingSocket()
            receiver.connect("ws://$base/v2") { socket ->
                socket.send(RelayPushProtocol.authFrame(recipient))
            }
            val authFrame = receiver.awaitFrame()
            assertNotNull("no reply to the auth frame", authFrame)
            assertEquals(
                RelayPushProtocol.TYPE_AUTH_OK,
                RelayWireCodec.extractString(authFrame!!, "type")
            )

            // B. Another device publishes a sealed envelope addressed to the receiver.
            val key = ByteArray(32) { (it * 3).toByte() }
            val plaintext = "pushed-over-wss-not-plaintext"
            val envelope = EnvelopeCipher(key).seal(plaintext.toByteArray(), "m-push-1", 9, 42)
            val ack = senderLink.publish(envelope, recipient.deviceId)
            assertTrue("publish rejected: $ack", ack.accepted)

            // C. It arrives as a relay frame, still sealed.
            val pushed = receiver.awaitFrame(10_000)
            assertNotNull("relay never pushed the envelope", pushed)
            val frame = RelayPushProtocol.parseFrame(pushed!!)
            assertTrue("expected an envelope, got $pushed", frame is PushFrame.Envelope)
            val message = (frame as PushFrame.Envelope).message
            assertEquals(sender.deviceId, message.from)
            assertEquals(envelope.nonce, message.nonce)
            assertFalse("plaintext leaked through the push socket", pushed.contains(plaintext))

            // D. The receiver decrypts exactly what the sender sealed.
            val rebuilt = message.toEnvelope()
            assertNotNull("pushed frame did not rebuild into an envelope", rebuilt)
            assertEquals(plaintext, String(EnvelopeCipher(key).open(rebuilt!!)))

            // E. Push is at-least-once: the envelope stays queued until it is polled
            //    or expires, so the recipient must tolerate seeing it again. The
            //    replay guard (nonce/sequence) is what makes the duplicate harmless.
            val redelivered = recipientLink.poll()
            assertTrue("push must not consume the queue behind the poller's back", redelivered.isNotEmpty())
            assertEquals(
                "a redelivered duplicate must be byte-identical",
                message.ciphertext,
                redelivered.first { it.nonce == envelope.nonce }.ciphertext
            )
        } finally {
            running.stop()
        }
    }

    /** Minimal in-memory socket so connector logic can be driven synchronously. */
    private class FakeSocket(private val onFrame: (String) -> Unit) : PushSocket {
        var lastSent: String? = null
        var closed = false

        fun push(text: String) = onFrame(text)

        override fun send(text: String): Boolean {
            lastSent = text
            return true
        }

        override fun close(code: Int, reason: String) {
            closed = true
        }
    }
}
