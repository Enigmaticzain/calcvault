package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * Cross-implementation test: the Android-side signed relay client against the
 * real Node v2 relay service.
 *
 * The signature canonical string is the contract between the two codebases, so
 * testing it against a mock would prove nothing. This boots
 * `signaling-server/server.js` on a free port, registers a device, publishes a
 * sealed envelope, polls it back and decrypts it — and checks the server never
 * saw the plaintext.
 */
class RelayV2ClientTest {

    private fun freePort(): Int = ServerSocket(0).use { it.localPort }

    private fun repoRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "signaling-server/v2.js").exists()) return dir
            dir = dir.parentFile
        }
        return null
    }

    private class NodeServer(val process: Process, val port: Int) {
        fun stop() {
            process.destroy()
            process.waitFor(3, TimeUnit.SECONDS)
            process.destroyForcibly()
        }
    }

    private fun startServer(turnUrls: String? = null): NodeServer? {
        val root = repoRoot() ?: return null
        if (!File(root, "signaling-server/node_modules/ws/package.json").exists()) return null
        val port = freePort()
        val builder = ProcessBuilder("node", "server.js")
            .directory(File(root, "signaling-server"))
            .redirectErrorStream(true)
        builder.environment().apply {
            put("PORT", port.toString())
            turnUrls?.let { put("TURN_URLS", it) }
        }
        val process = builder.start()
        // Drain output so the child never blocks on a full pipe.
        Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { }
            }
        }.apply { isDaemon = true }.start()

        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline) {
            val reachable = runCatching {
                java.net.Socket("127.0.0.1", port).use { true }
            }.getOrDefault(false)
            if (reachable) return NodeServer(process, port)
            Thread.sleep(100)
        }
        process.destroyForcibly()
        return null
    }

    @Test
    fun signedClientRegistersPublishesAndPollsAgainstTheRealRelay() = runBlocking {
        val server = startServer()
        assumeTrue("node signaling-server unavailable", server != null)
        val running = server ?: return@runBlocking

        try {
            val identity = DeviceSigningIdentity.generate()
            val endpoint = RelayEndpoint.fromHttpUrl("http://127.0.0.1:${running.port}")
            val client = JvmHttpClient(2_000, 5_000)
            val link = SignedHttpRelayLink(client, endpoint, identity, sessionId = { "session-1" })

            // 1. Registration must be accepted (server verifies the ES256 signature
            //    over the exact canonical string this client builds).
            val encryptionKey = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 7 })
            assertTrue("registration was rejected by the relay", link.register(encryptionKey))

            // 2. Publish a sealed envelope to a second device.
            val recipient = DeviceSigningIdentity.generate()
            val key = ByteArray(32) { it.toByte() }
            val plaintext = "relay-v2-secret-payload"
            val envelope = EnvelopeCipher(key).seal(plaintext.toByteArray(), "m-1", 4, 12)
            val ack = link.publish(envelope, recipient.deviceId)
            assertTrue("publish rejected: $ack", ack.accepted)

            // 3. The recipient reads its queue with its own signature.
            val recipientLink = SignedHttpRelayLink(client, endpoint, recipient, sessionId = { "session-1" })
            assertTrue(recipientLink.register(encryptionKey))
            val messages = recipientLink.poll()
            assertTrue("recipient queue empty", messages.isNotEmpty())

            val message = messages.first { it.nonce == envelope.nonce }
            assertEquals("alice->bob routing must be preserved", identity.deviceId, message.from)
            assertFalse("plaintext leaked through the relay", message.ciphertext.contains(plaintext))

            // 4. The recipient decrypts what the sender sealed.
            val rebuilt = message.toEnvelope()
            assertNotNull(rebuilt)
            assertEquals(plaintext, String(EnvelopeCipher(key).open(rebuilt!!)))
        } finally {
            server.stop()
        }
    }

    @Test
    fun anUnsignedRequestIsRejectedByTheRelay() {
        val server = startServer() ?: return
        try {
            val client = JvmHttpClient(2_000, 3_000)
            val deviceId = DeviceSigningIdentity.generate().deviceId
            val body = "{\"deviceId\":\"$deviceId\",\"signingKey\":\"x\",\"encryptionKey\":\"y\"}"
            val response = client.post(
                "http://127.0.0.1:${server.port}/v2/register",
                body,
                "application/json"
            )
            assertNotNull(response)
            assertFalse("unsigned v2 requests must never be accepted", response!!.isSuccess)
            assertEquals(401, response.status)
        } finally {
            server.stop()
        }
    }

    @Test
    fun turnVendingReportsNotConfiguredInsteadOfPretending() = runBlocking {
        // No TURN_URLS is passed at all: the service must report the gap, not invent credentials.
        val server = startServer()
        assumeTrue("node signaling-server unavailable", server != null)
        val running = server ?: return@runBlocking
        try {
            val identity = DeviceSigningIdentity.generate()
            val client = JvmHttpClient(2_000, 3_000)
            val link = SignedHttpRelayLink(
                client,
                RelayEndpoint.fromHttpUrl("http://127.0.0.1:${running.port}"),
                identity,
                sessionId = { "s" }
            )

            // Unregistered callers are refused, and the client reports that
            // instead of quietly losing TURN.
            assertNull(link.fetchTurnCredentials())
            assertEquals("relay_not_registered", link.lastError)

            // A placeholder encryption key is structurally valid, so the relay must accept it.
            assertTrue("registration failed: ${link.lastError}", link.register("enc-key-base64"))

            val path = "/v2/ice"
            val response = client.getSigned(
                "http://127.0.0.1:${running.port}$path",
                identity.headers("GET", path, "")
            )
            assertNotNull(response)
            assertTrue(response!!.isSuccess)
            assertTrue("missing TURN must be reported: ${response.body}", response.body.contains("turn_not_configured"))
            assertTrue(response.body.contains("\"enabled\":false"))

            // The production client must translate that into "no credentials",
            // never into a working-looking empty TURN entry.
            assertNull(link.fetchTurnCredentials())
            assertEquals("turn_not_configured", link.lastError)
        } finally {
            running.stop()
        }
    }
}
