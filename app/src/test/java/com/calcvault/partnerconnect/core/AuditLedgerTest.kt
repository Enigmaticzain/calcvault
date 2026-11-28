package com.calcvault.partnerconnect.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditLedgerTest {

    private val auditKey = ByteArray(32) { (it + 1).toByte() }

    private fun newLedger(
        store: InMemoryPartnerStore = InMemoryPartnerStore(),
        now: Long = 5_000L
    ): AuditLedger = AuditLedger(
        store = store,
        auditKey = auditKey,
        localDeviceId = "device-local",
        clock = { now }
    )

    @Test
    fun eventsAppendWithMonotonicSequence() {
        val ledger = newLedger()
        val e1 = ledger.record(AuditEventType.PAIRING_REQUESTED)
        val e2 = ledger.record(AuditEventType.PAIRING_APPROVED)
        val e3 = ledger.record(AuditEventType.SESSION_STARTED, sessionId = "s-1")
        assertEquals(1L, e1.seq)
        assertEquals(2L, e2.seq)
        assertEquals(3L, e3.seq)
        assertEquals(3L, ledger.lastSeq())
        assertEquals(AuditLedger.GENESIS_HASH, e1.prevHash)
        assertTrue(e2.prevHash.isNotEmpty())
        assertTrue(e2.prevHash != e1.prevHash)
    }

    @Test
    fun verifyPassesOnUntouchedLedger() {
        val ledger = newLedger()
        repeat(5) { ledger.record(AuditEventType.SESSION_STARTED, sessionId = "s-$it") }
        val report = ledger.verify()
        assertTrue(report.ok)
        assertEquals(5L, report.eventCount)
        assertEquals("ok", report.reason)
    }

    @Test
    fun tamperedEventIsDetected() {
        val store = InMemoryPartnerStore()
        val ledger = newLedger(store)
        ledger.record(AuditEventType.PAIRING_COMPLETED)
        ledger.record(AuditEventType.SESSION_STARTED, sessionId = "s-1")

        // Attacker rewrites event 1 in storage.
        val raw = String(store.read("audit/events/1")!!, Charsets.UTF_8)
        val tampered = raw.replace("PAIRING_COMPLETED", "SESSION_ENDED")
        store.write("audit/events/1", tampered.toByteArray(Charsets.UTF_8))

        val report = ledger.verify()
        assertFalse(report.ok)
        assertEquals(1L, report.firstBrokenSeq)
    }

    @Test
    fun deletedEventIsDetectedAsMissingSequence() {
        val store = InMemoryPartnerStore()
        val ledger = newLedger(store)
        repeat(4) { ledger.record(AuditEventType.SESSION_STARTED, sessionId = "s-$it") }
        store.delete("audit/events/2")

        val report = ledger.verify()
        assertFalse(report.ok)
        assertTrue(report.missingSeqs.contains(2L))
        assertEquals(2L, report.firstBrokenSeq)
    }

    @Test
    fun swappedEventOrderBreaksChainLink() {
        val store = InMemoryPartnerStore()
        val ledger = newLedger(store)
        val e1 = ledger.record(AuditEventType.PAIRING_REQUESTED)
        val e2 = ledger.record(AuditEventType.PAIRING_APPROVED)
        // Swap the two stored records.
        store.write("audit/events/1", ledger.canonicalRecord(e2).toByteArray(Charsets.UTF_8))
        store.write("audit/events/2", ledger.canonicalRecord(e1).toByteArray(Charsets.UTF_8))

        val report = ledger.verify()
        assertFalse(report.ok)
    }

    @Test
    fun remoteEventsAreNeverMarkedVerified() {
        val ledger = newLedger()
        val verified = ledger.record(AuditEventType.SESSION_STARTED)
        val reported = ledger.ingestRemote(
            type = AuditEventType.SENSOR_ACTIVE,
            actorDeviceId = "partner-device",
            timestamp = 6_000L,
            signatureValid = true
        )
        val unverified = ledger.ingestRemote(
            type = AuditEventType.SECURITY_ALERT,
            actorDeviceId = "unknown-device",
            timestamp = 7_000L,
            signatureValid = false
        )
        assertEquals(AuditSource.VERIFIED, verified.source)
        assertEquals(AuditSource.CLIENT_REPORTED, reported.source)
        assertEquals(AuditSource.UNVERIFIED, unverified.source)
        assertTrue(ledger.verify().ok)
    }

    @Test
    fun retentionCompactionKeepsChainVerifiable() {
        val store = InMemoryPartnerStore()
        val ledger = newLedger(store)
        repeat(10) { ledger.record(AuditEventType.SESSION_STARTED, sessionId = "s-$it") }

        val removed = ledger.compact(keepLast = 3)
        assertEquals(7, removed) // events 1..7 removed (keeps 3 newest + anchor)
        val report = ledger.verify()
        assertTrue("chain must remain verifiable after compaction: ${report.reason}", report.ok)
        assertTrue(store.list("audit/events/").none { it.endsWith("/7") })
    }

    @Test
    fun exportIncludesVerificationReport() {
        val ledger = newLedger()
        ledger.record(AuditEventType.PAIRING_COMPLETED)
        val export = ledger.exportJson()
        assertTrue(export.contains("calcvault-audit-export-v1"))
        assertTrue(export.contains("\"ok\": true") || export.contains("\"ok\":true"))
        assertTrue(export.contains("PAIRING_COMPLETED"))
    }

    @Test
    fun detailFieldSeparatorsAreSanitized() {
        val ledger = newLedger()
        ledger.record(
            type = AuditEventType.CUSTOM,
            detail = mapOf("reason" to "a|b;c=d")
        )
        assertTrue(ledger.verify().ok)
        val events = ledger.events()
        assertEquals("a_b_c_d", events.last().detail["reason"])
    }

    @Test
    fun filterNarrowsByCapabilityAndType() {
        val ledger = newLedger()
        ledger.record(AuditEventType.SENSOR_ACTIVE, capability = SensitiveCapability.MICROPHONE)
        ledger.record(AuditEventType.SENSOR_ACTIVE, capability = SensitiveCapability.CAMERA)
        ledger.record(AuditEventType.SENSOR_STOPPED, capability = SensitiveCapability.MICROPHONE)

        val micActive = ledger.filter(
            capability = SensitiveCapability.MICROPHONE,
            type = AuditEventType.SENSOR_ACTIVE
        )
        assertEquals(1, micActive.size)
        assertEquals(SensitiveCapability.MICROPHONE, micActive.first().capability)
    }
}
