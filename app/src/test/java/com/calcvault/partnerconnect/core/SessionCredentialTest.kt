package com.calcvault.partnerconnect.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionCredentialTest {

    private var now = 100_000L

    private fun setupPairing(): Triple<TrustedDeviceRegistry, PartnerKeyStore, SessionCredentialManager> {
        val store = InMemoryPartnerStore()
        val registry = TrustedDeviceRegistry(store, clock = { now })
        val keyStore = PartnerKeyStore(store)
        val sessions = SessionCredentialManager(registry, keyStore, clock = { now })
        return Triple(registry, keyStore, sessions)
    }

    private fun addDevice(
        registry: TrustedDeviceRegistry,
        keyStore: PartnerKeyStore,
        deviceId: String = "partner-1",
        fingerprint: String = "fp-partner-1"
    ): TrustedDevice {
        val device = TrustedDevice(
            deviceId = deviceId,
            displayName = "Partner Phone",
            identityKeyFingerprint = fingerprint,
            pairedAt = now
        )
        registry.add(device)
        keyStore.saveRootKey(deviceId, ByteArray(32) { 7 })
        return device
    }

    @Test
    fun openSessionDerivesWorkingCredential() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        assertEquals("partner-1", session.deviceId)
        assertEquals(32, session.key.size)
        assertEquals(session, sessions.validateSession(session.sessionId))
    }

    @Test
    fun untrustedDeviceCannotOpenSession() {
        val (_, _, sessions) = setupPairing()
        try {
            sessions.openSession("unknown")
            fail("expected rejection")
        } catch (e: SessionException) {
            assertEquals("device_not_trusted", e.reason)
        }
    }

    @Test
    fun revokedDeviceInvalidatesExistingSessionsImmediately() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        assertNotNull(sessions.validateSession(session.sessionId))

        registry.revoke("partner-1")
        try {
            sessions.validateSession(session.sessionId)
            fail("revocation must invalidate sessions")
        } catch (e: SessionException) {
            assertTrue(e.reason == "device_revoked" || e.reason == "unknown_session")
        }
        assertEquals(0, sessions.activeSessions().size)
    }

    @Test
    fun replayedMessageSequenceIsRejected() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        sessions.registerInboundSeq(session.sessionId, 1)
        sessions.registerInboundSeq(session.sessionId, 2)
        try {
            sessions.registerInboundSeq(session.sessionId, 2)
            fail("replay must be rejected")
        } catch (e: SessionException) {
            assertEquals("replay_detected", e.reason)
        }
    }

    @Test
    fun expiredSessionIsRejected() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        now += SessionCredentialManager.DEFAULT_SESSION_TTL_MS + 1
        try {
            sessions.validateSession(session.sessionId)
            fail("expired session must be rejected")
        } catch (e: SessionException) {
            assertEquals("session_expired", e.reason)
        }
    }

    @Test
    fun actionTokensAreSingleUseAndActionBound() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        val token = sessions.issueActionToken(session.sessionId, "revoke_device")

        assertTrue(sessions.consumeActionToken(token, "revoke_device"))
        assertFalse("token must be single use", sessions.consumeActionToken(token, "revoke_device"))

        val token2 = sessions.issueActionToken(session.sessionId, "revoke_device")
        assertFalse("token must not authorize a different action", sessions.consumeActionToken(token2, "other"))
    }

    @Test
    fun expiredActionTokenIsRejected() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")
        val token = sessions.issueActionToken(session.sessionId, "rotate", ttlMs = 1_000L)
        now += 2_000L
        assertFalse(sessions.consumeActionToken(token, "rotate"))
    }

    @Test
    fun suspendBlocksNewSessionsAndTerminatesExisting() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore)
        val session = sessions.openSession("partner-1")

        sessions.suspendPartnerConnect()
        assertTrue(sessions.isSuspended())
        try {
            sessions.openSession("partner-1")
            fail("suspended manager must not open sessions")
        } catch (e: SessionException) {
            assertEquals("suspended", e.reason)
        }
        try {
            sessions.validateSession(session.sessionId)
            fail("suspended manager must not validate sessions")
        } catch (e: SessionException) {
            // session was terminated with everything else
        }

        sessions.resumePartnerConnect()
        assertNotNull(sessions.openSession("partner-1"))
    }

    @Test
    fun terminateAllForDeviceOnlyTouchesThatDevice() {
        val (registry, keyStore, sessions) = setupPairing()
        addDevice(registry, keyStore, deviceId = "partner-1", fingerprint = "fp-1")
        addDevice(registry, keyStore, deviceId = "partner-2", fingerprint = "fp-2")
        val s1 = sessions.openSession("partner-1")
        val s2 = sessions.openSession("partner-2")

        sessions.terminateAllFor("partner-1")

        try {
            sessions.validateSession(s1.sessionId)
            fail("terminated session must not validate")
        } catch (e: SessionException) {
            assertEquals("unknown_session", e.reason)
        }
        assertEquals(s2, sessions.validateSession(s2.sessionId))
    }

    @Test
    fun registryDenyListSurvivesReload() {
        val store = InMemoryPartnerStore()
        val registry = TrustedDeviceRegistry(store, clock = { now })
        addDevice(registry, PartnerKeyStore(store))
        registry.revoke("partner-1")

        val reloaded = TrustedDeviceRegistry(store, clock = { now })
        assertTrue(reloaded.isRevoked("fp-partner-1"))
        assertEquals(DeviceTrustState.REVOKED, reloaded.get("partner-1")?.state)
    }

    @Test
    fun revokedFingerprintCannotBeReAdded() {
        val store = InMemoryPartnerStore()
        val registry = TrustedDeviceRegistry(store, clock = { now })
        val keyStore = PartnerKeyStore(store)
        addDevice(registry, keyStore)
        registry.revoke("partner-1")

        try {
            registry.add(
                TrustedDevice(
                    deviceId = "partner-1-new",
                    displayName = "Sneaky",
                    identityKeyFingerprint = "fp-partner-1",
                    pairedAt = now
                )
            )
            fail("revoked fingerprint must not be re-addable")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        // Explicit local user action clears the deny-list.
        assertTrue(registry.clearRevocation("fp-partner-1"))
        assertFalse(registry.isRevoked("fp-partner-1"))
    }
}
