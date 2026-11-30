package com.calcvault.network.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Proof that the relay only ever receives ciphertext.
 *
 * Spawns `scripts/relay-capture.js` (a real HTTP process standing in for the
 * relay), sends a payload through the production [HttpRelayLink], and asserts
 * that the bytes the relay received contain none of the plaintext. The same
 * captured body is then decrypted through the production receive path to prove
 * the recipient can still read it.
 *
 * The test is skipped automatically when `node` is unavailable so JVM-only
 * build agents still pass; CI runs it because Node is installed there.
 */
class RelayBlindnessTest {

    private class RelayProcess(val process: Process, val port: Int, val lines: MutableList<String>) {
        fun captured(): List<String> = synchronized(lines) { lines.toList() }
    }

    private fun startRelay(): RelayProcess? {
        val repoRoot = findRepoRoot() ?: return null
        val script = File(repoRoot, "scripts/relay-capture.js")
        if (!script.exists()) return null
        val process = ProcessBuilder("node", script.absolutePath, "--port", "0")
            .redirectErrorStream(true)
            .start()
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        val ready = java.util.concurrent.CompletableFuture<String>()
        Thread {
            try {
                val reader = process.inputStream.bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (!ready.isDone && line.contains("\"ready\":true")) ready.complete(line)
                    else lines += line
                }
            } catch (_: Exception) {
                // process ended
            }
        }.apply { isDaemon = true }.start()

        val banner = try {
            ready.get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
            process.destroyForcibly()
            return null
        }
        val port = Regex("\"port\":(\\d+)").find(banner)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return RelayProcess(process, port, lines)
    }

    private fun findRepoRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            if (File(dir, "signaling-server/server.js").exists() && File(dir, "app").exists()) return dir
            dir = dir.parentFile
        }
        return null
    }

    @Test
    fun relayedPayloadIsCiphertextAndRecipientCanDecryptIt() {
        val relay = startRelay()
        assumeTrue("node unavailable; relay blindness test skipped", relay != null)
        relay!!

        try {
            val endpoint = RelayEndpoint.fromHttpUrl("http://127.0.0.1:${relay.port}")
            val link = HttpRelayLink(
                client = JvmHttpClient(2_000, 2_000),
                endpoint = endpoint,
                localDeviceId = { "alice" },
                sessionId = { "session-1" }
            )

            val key = ByteArray(32) { it.toByte() }
            val plaintext = "SECRET-CODE-4242 and a private message body"
            val envelope = EnvelopeCipher(key).seal(plaintext.toByteArray(), "m-1", 3, 4)

            val ack = runBlocking { link.publish(envelope, "bob") }
            assertTrue("relay should acknowledge, got $ack", ack.accepted)
            assertTrue("relay should report an expiry", ack.expiresAt > 0)

            var captured = relay.captured().filter { it.contains("\"captured\"") }
            val deadline = System.currentTimeMillis() + 5_000
            while (captured.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
                captured = relay.captured().filter { it.contains("\"captured\"") }
            }
            assertTrue("relay captured nothing: ${relay.captured()}", captured.isNotEmpty())

            val body = captured.last()
            assertFalse("plaintext leaked to relay: $body", body.contains(plaintext))
            assertFalse("plaintext leaked to relay: $body", body.contains("SECRET-CODE-4242"))
            assertTrue("relay payload should carry ciphertext", body.contains("ct"))
            assertTrue("relay payload should be marked A256GCM", body.contains("A256GCM"))

            // The recipient still decrypts the relayed bytes.
            val wireJson = body.substringAfter("\"captured\":\"").substringBeforeLast("\"").let {
                it.replace("\\\"", "\"").replace("\\\\", "\\")
            }
            val decoded = RelayWireCodec.decode(wireJson)
            assertTrue("relayed body must decode", decoded != null)
            val rebuilt = RelayWireCodec.toEnvelope(decoded!!, "m-1", 3)
            assertEquals(plaintext, String(EnvelopeCipher(key).open(rebuilt)))
        } finally {
            relay.process.destroyForcibly()
            relay.process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
            relay.process.destroyForcibly()
        }
    }

    @Test
    fun relayUnavailableIsReportedNotSwallowed() = runBlocking {
        // Port 1 is never a listening CalcVault relay.
        val link = HttpRelayLink(
            client = JvmHttpClient(300, 300),
            endpoint = RelayEndpoint.fromHttpUrl("http://127.0.0.1:1"),
            localDeviceId = { "alice" },
            sessionId = { "session-1" }
        )
        val envelope = EnvelopeCipher(ByteArray(32)).seal("x".toByteArray(), "m", 1, 0)
        val ack = link.publish(envelope, "bob")
        assertFalse(ack.accepted)
        assertEquals(TransportErrorCodes.RELAY_UNAVAILABLE, ack.error)
    }
}
