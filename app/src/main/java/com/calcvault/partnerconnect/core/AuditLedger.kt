package com.calcvault.partnerconnect.core

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * AuditLedger
 *
 * Append-only, hash-chained, HMAC-authenticated security event log.
 *
 * Integrity model:
 *  - Every record binds to the previous one:
 *      chainHash(n) = SHA-256(chainHash(n-1) + "|" + canonical(core(n)))
 *      integrityMac = HMAC-SHA256(auditKey, chainHash(n))
 *  - Records are written under separate keys (`audit/events/<seq>`), so adding
 *    a record never rewrites earlier ones.
 *  - [verify] recomputes the whole chain and reports the first broken sequence
 *    and any missing sequences.
 *  - Retention compaction deletes old records ONLY after appending a
 *    [AuditEventType.RETENTION_ANCHOR] record that commits to the hash of the
 *    last deleted record — deletion is itself logged and the chain remains
 *    verifiable.
 *
 * This design provides *tamper evidence*, not tamper-proofing: an attacker with
 * full store + key access can rewrite history, but any offline copy (desktop
 * Security Command Center mirror) detects the divergence. We do not claim that
 * encryption alone protects the log.
 *
 * Events are security metadata only — never conversation or recording contents.
 */
class AuditLedger(
    private val store: PartnerStore,
    private val macProvider: AuditMacProvider,
    private val localDeviceId: String,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    constructor(
        store: PartnerStore,
        auditKey: ByteArray,
        localDeviceId: String,
        clock: () -> Long = { System.currentTimeMillis() }
    ) : this(store, ByteArrayAuditMac(auditKey), localDeviceId, clock)

    companion object {
        const val GENESIS_HASH = "0".repeat(64)
        private const val EVENTS_PREFIX = "audit/events/"
        private const val HEAD_KEY = "audit/head"
        private const val ANCHOR_KEY = "audit/anchor"
    }

    // ── Appending ───────────────────────────────────────────────────────────

    /**
     * Append a locally produced event (source [AuditSource.VERIFIED]).
     */
    @Synchronized
    fun record(
        type: AuditEventType,
        targetDeviceId: String = "",
        sessionId: String = "",
        capability: SensitiveCapability? = null,
        phase: PermissionPhase? = null,
        detail: Map<String, String> = emptyMap()
    ): AuditEvent = append(
        type = type,
        actorDeviceId = localDeviceId,
        targetDeviceId = targetDeviceId,
        sessionId = sessionId,
        capability = capability,
        phase = phase,
        source = AuditSource.VERIFIED,
        detail = detail
    )

    /**
     * Append an event received from a partner device or the desktop companion.
     * The caller states whether the record's signature/chain could be validated
     * at ingest; the record is marked [AuditSource.CLIENT_REPORTED] or
     * [AuditSource.UNVERIFIED] accordingly so the Security Command Center can
     * distinguish provenance. A remote record can never claim [AuditSource.VERIFIED].
     */
    @Synchronized
    fun ingestRemote(
        type: AuditEventType,
        actorDeviceId: String,
        timestamp: Long,
        targetDeviceId: String = "",
        sessionId: String = "",
        capability: SensitiveCapability? = null,
        phase: PermissionPhase? = null,
        detail: Map<String, String> = emptyMap(),
        signatureValid: Boolean
    ): AuditEvent = append(
        type = type,
        actorDeviceId = actorDeviceId,
        targetDeviceId = targetDeviceId,
        sessionId = sessionId,
        capability = capability,
        phase = phase,
        source = if (signatureValid) AuditSource.CLIENT_REPORTED else AuditSource.UNVERIFIED,
        detail = detail,
        timestampOverride = timestamp
    )

    private fun append(
        type: AuditEventType,
        actorDeviceId: String,
        targetDeviceId: String,
        sessionId: String,
        capability: SensitiveCapability?,
        phase: PermissionPhase?,
        source: AuditSource,
        detail: Map<String, String>,
        timestampOverride: Long? = null
    ): AuditEvent {
        val seq = lastSeq() + 1
        val prevHash = headHash()
        val cleanDetail = detail.entries.associate { (k, v) -> sanitize(k) to sanitize(v) }
        val event = AuditEvent(
            seq = seq,
            timestamp = timestampOverride ?: clock(),
            type = type,
            actorDeviceId = sanitize(actorDeviceId),
            targetDeviceId = sanitize(targetDeviceId),
            sessionId = sanitize(sessionId),
            capability = capability,
            phase = phase,
            source = source,
            detail = cleanDetail,
            prevHash = prevHash,
            integrityMac = ""
        )
        val chainHash = chainHashOf(event)
        val signed = event.copy(integrityMac = macOf(chainHash))
        store.write(EVENTS_PREFIX + seq, canonicalRecord(signed).toByteArray(Charsets.UTF_8))
        store.write(
            HEAD_KEY,
            JSONObject().put("seq", seq).put("hash", chainHash).toString().toByteArray(Charsets.UTF_8)
        )
        return signed
    }

    // ── Query ───────────────────────────────────────────────────────────────

    @Synchronized
    fun lastSeq(): Long {
        val raw = store.read(HEAD_KEY) ?: return 0L
        return try {
            JSONObject(String(raw, Charsets.UTF_8)).getLong("seq")
        } catch (e: Exception) {
            0L
        }
    }

    @Synchronized
    fun headHash(): String {
        val raw = store.read(HEAD_KEY) ?: return GENESIS_HASH
        return try {
            JSONObject(String(raw, Charsets.UTF_8)).getString("hash")
        } catch (e: Exception) {
            GENESIS_HASH
        }
    }

    @Synchronized
    fun events(fromSeq: Long = 1, limit: Int = Int.MAX_VALUE): List<AuditEvent> {
        val out = ArrayList<AuditEvent>()
        for (key in store.list(EVENTS_PREFIX)) {
            val seq = key.removePrefix(EVENTS_PREFIX).toLongOrNull() ?: continue
            if (seq < fromSeq) continue
            out.add(parseEvent(store.read(key) ?: continue))
        }
        out.sortBy { it.seq }
        return if (out.size > limit) out.takeLast(limit) else out
    }

    @Synchronized
    fun filter(
        fromTime: Long = 0,
        toTime: Long = Long.MAX_VALUE,
        actorDeviceId: String? = null,
        targetDeviceId: String? = null,
        capability: SensitiveCapability? = null,
        type: AuditEventType? = null,
        sessionId: String? = null
    ): List<AuditEvent> = events().filter { e ->
        e.timestamp in fromTime..toTime &&
            (actorDeviceId == null || e.actorDeviceId == actorDeviceId) &&
            (targetDeviceId == null || e.targetDeviceId == targetDeviceId) &&
            (capability == null || e.capability == capability) &&
            (type == null || e.type == type) &&
            (sessionId == null || e.sessionId == sessionId)
    }

    // ── Verification ────────────────────────────────────────────────────────

    /**
     * Recompute the full chain: ordering, links, hashes and HMACs.
     * Reports missing sequence numbers and the first broken record.
     */
    @Synchronized
    fun verify(): AuditVerificationReport {
        val keys = store.list(EVENTS_PREFIX).sortedBy { it.removePrefix(EVENTS_PREFIX).toLongOrNull() ?: 0L }
        if (keys.isEmpty()) {
            return AuditVerificationReport(ok = true, eventCount = 0, reason = "empty_ledger")
        }
        val missing = mutableListOf<Long>()
        val seqs = keys.mapNotNull { it.removePrefix(EVENTS_PREFIX).toLongOrNull() }.sorted()
        val firstSeq = seqs.first()
        val last = seqs.last()
        var expected = firstSeq
        for (seq in seqs) {
            while (expected < seq) {
                missing.add(expected)
                expected += 1
            }
            expected = seq + 1
        }

        var prevHash: String = if (firstSeq == 1L) {
            GENESIS_HASH
        } else {
            // After retention compaction the chain continues from the anchor.
            val anchorRaw = store.read(ANCHOR_KEY)
                ?: return AuditVerificationReport(
                    ok = false,
                    eventCount = seqs.size.toLong(),
                    reason = "missing_retention_anchor"
                )
            JSONObject(String(anchorRaw, Charsets.UTF_8)).getString("lastRemovedHash")
        }

        for (seq in seqs) {
            val raw = store.read(EVENTS_PREFIX + seq) ?: continue
            val event = try {
                parseEvent(raw)
            } catch (e: Exception) {
                return AuditVerificationReport(
                    ok = false,
                    eventCount = seqs.size.toLong(),
                    firstBrokenSeq = seq,
                    missingSeqs = missing,
                    reason = "malformed_record"
                )
            }
            if (event.seq != seq) {
                return AuditVerificationReport(
                    ok = false,
                    eventCount = seqs.size.toLong(),
                    firstBrokenSeq = seq,
                    missingSeqs = missing,
                    reason = "sequence_mismatch"
                )
            }
            if (event.prevHash != prevHash) {
                return AuditVerificationReport(
                    ok = false,
                    eventCount = seqs.size.toLong(),
                    firstBrokenSeq = seq,
                    missingSeqs = missing,
                    reason = "chain_link_broken"
                )
            }
            val chainHash = chainHashOf(event)
            if (!constantTimeEquals(macOf(chainHash), event.integrityMac)) {
                return AuditVerificationReport(
                    ok = false,
                    eventCount = seqs.size.toLong(),
                    firstBrokenSeq = seq,
                    missingSeqs = missing,
                    reason = "integrity_mac_mismatch"
                )
            }
            prevHash = chainHash
        }
        return AuditVerificationReport(
            ok = missing.isEmpty(),
            eventCount = seqs.size.toLong(),
            firstBrokenSeq = if (missing.isEmpty()) null else missing.first(),
            missingSeqs = missing,
            reason = if (missing.isEmpty()) "ok" else "missing_sequences"
        )
    }

    // ── Retention ───────────────────────────────────────────────────────────

    /**
     * Compact old events, keeping the most recent [keepLast]. The anchor record
     * commits to the hash of the last deleted event so the remaining chain can
     * still be verified and the deletion is auditable.
     */
    @Synchronized
    fun compact(keepLast: Int): Int {
        require(keepLast > 0) { "keepLast must be > 0" }
        val seqs = store.list(EVENTS_PREFIX)
            .mapNotNull { it.removePrefix(EVENTS_PREFIX).toLongOrNull() }
            .sorted()
        val lastSeq = seqs.lastOrNull() ?: return 0
        val cutoff = lastSeq - keepLast
        val toRemove = seqs.filter { it <= cutoff }
        if (toRemove.isEmpty()) return 0

        val lastRemovedHash = headHashAfter(toRemove.last()) ?: return 0

        val anchor = record(
            type = AuditEventType.RETENTION_ANCHOR,
            detail = mapOf(
                "removedUpToSeq" to toRemove.last().toString(),
                "removedCount" to toRemove.size.toString(),
                "lastRemovedHash" to lastRemovedHash
            )
        )
        store.write(
            ANCHOR_KEY,
            JSONObject()
                .put("removedUpToSeq", toRemove.last())
                .put("removedCount", toRemove.size)
                .put("lastRemovedHash", lastRemovedHash)
                .put("anchorSeq", anchor.seq)
                .toString()
                .toByteArray(Charsets.UTF_8)
        )
        toRemove.forEach { store.delete(EVENTS_PREFIX + it) }
        return toRemove.size
    }

    private fun headHashAfter(seq: Long): String? {
        val raw = store.read(EVENTS_PREFIX + seq) ?: return null
        return try {
            chainHashOf(parseEvent(raw))
        } catch (e: Exception) {
            null
        }
    }

    // ── Export ──────────────────────────────────────────────────────────────

    /** Canonical export for backup or incident investigation. */
    @Synchronized
    fun exportJson(): String {
        val report = verify()
        val arr = JSONArray()
        events().forEach { arr.put(eventToJson(it)) }
        return JSONObject()
            .put("format", "calcvault-audit-export-v1")
            .put("exportedAt", clock())
            .put("deviceId", localDeviceId)
            .put("verification", JSONObject()
                .put("ok", report.ok)
                .put("eventCount", report.eventCount)
                .put("reason", report.reason)
                .put("firstBrokenSeq", report.firstBrokenSeq ?: JSONObject.NULL)
                .put("missingSeqs", JSONArray(report.missingSeqs))
            )
            .put("events", arr)
            .toString(2)
    }

    /** JSON object form of an event (used by exports and the desktop mirror). */
    fun eventToJson(e: AuditEvent): JSONObject = JSONObject()
        .put("seq", e.seq)
        .put("timestamp", e.timestamp)
        .put("type", e.type.name)
        .put("actorDeviceId", e.actorDeviceId)
        .put("targetDeviceId", e.targetDeviceId)
        .put("sessionId", e.sessionId)
        .put("capability", e.capability?.name ?: JSONObject.NULL)
        .put("phase", e.phase?.name ?: JSONObject.NULL)
        .put("source", e.source.name)
        .put("detail", JSONObject(e.detail as Map<*, *>))
        .put("prevHash", e.prevHash)
        .put("integrityMac", e.integrityMac)

    // ── Serialization & crypto ──────────────────────────────────────────────

    /**
     * Canonical, deterministic text form of a record's core fields.
     * Field order is fixed and detail keys are sorted so hashing is stable.
     */
    fun canonicalRecord(e: AuditEvent): String {
        val detail = e.detail.toSortedMap().entries.joinToString(";") { "${it.key}=${it.value}" }
        return listOf(
            e.seq.toString(),
            e.timestamp.toString(),
            e.type.name,
            e.actorDeviceId,
            e.targetDeviceId,
            e.sessionId,
            e.capability?.name ?: "",
            e.phase?.name ?: "",
            e.source.name,
            detail,
            e.prevHash,
            e.integrityMac
        ).joinToString("|")
    }

    private fun chainHashOf(e: AuditEvent): String {
        // Hash over the core (excluding the MAC itself) + prev link.
        val core = canonicalRecord(e.copy(integrityMac = ""))
        val input = e.prevHash + "|" + core
        return sha256hex(input.toByteArray(Charsets.UTF_8))
    }

    private fun macOf(chainHash: String): String {
        return Base64.getEncoder().encodeToString(macProvider.mac(chainHash.toByteArray(Charsets.UTF_8)))
    }

    private fun sanitize(value: String): String =
        value.replace("|", "_").replace(";", "_").replace("=", "_").replace("\n", " ")

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return try {
            val ba = Base64.getDecoder().decode(a)
            val bb = Base64.getDecoder().decode(b)
            java.security.MessageDigest.isEqual(ba, bb)
        } catch (e: Exception) {
            false
        }
    }

    private fun sha256hex(data: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(data)
            .joinToString("") { "%02x".format(it) }

    private fun parseEvent(raw: ByteArray): AuditEvent {
        val parts = String(raw, Charsets.UTF_8).split("|")
        if (parts.size != 12) throw IllegalStateException("bad_record")
        val detail = if (parts[9].isEmpty()) {
            emptyMap()
        } else {
            parts[9].split(";").associate {
                val kv = it.split("=", limit = 2)
                kv[0] to (if (kv.size > 1) kv[1] else "")
            }
        }
        return AuditEvent(
            seq = parts[0].toLong(),
            timestamp = parts[1].toLong(),
            type = AuditEventType.valueOf(parts[2]),
            actorDeviceId = parts[3],
            targetDeviceId = parts[4],
            sessionId = parts[5],
            capability = if (parts[6].isEmpty()) null else SensitiveCapability.valueOf(parts[6]),
            phase = if (parts[7].isEmpty()) null else PermissionPhase.valueOf(parts[7]),
            source = AuditSource.valueOf(parts[8]),
            detail = detail,
            prevHash = parts[10],
            integrityMac = parts[11]
        )
    }
}

/**
 * Pluggable HMAC backend for the audit ledger. The Android implementation keeps
 * the audit key inside the Android Keystore (non-exportable); tests inject raw
 * key bytes through [ByteArrayAuditMac].
 */
interface AuditMacProvider {
    fun mac(data: ByteArray): ByteArray
}

/** HMAC-SHA256 over "calcvault-audit-v1" || data with a raw key. */
class ByteArrayAuditMac(private val key: ByteArray) : AuditMacProvider {

    init {
        require(key.size >= 16) { "audit key must be at least 16 bytes" }
    }

    override fun mac(data: ByteArray): ByteArray {
        val macObj = Mac.getInstance("HmacSHA256")
        macObj.init(SecretKeySpec(key, "HmacSHA256"))
        macObj.update("calcvault-audit-v1".toByteArray(Charsets.UTF_8))
        return macObj.doFinal(data)
    }
}
