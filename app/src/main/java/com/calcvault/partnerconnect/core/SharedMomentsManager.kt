package com.calcvault.partnerconnect.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * SharedMomentsManager
 *
 * The Mutual Daily Understanding store: journal entries, emotional check-ins,
 * communication-context marks and availability status.
 *
 * Privacy rules enforced here:
 *  - Every item is PRIVATE by default; a partner can only see items the author
 *  explicitly marked SHARED (and un-sharing removes visibility going forward).
 *  - [dailySummary] is computed ONLY from explicitly shared items — the app
 *  never infers an emotional state from behaviour, and never claims to.
 *  - Reflection prompts never assign blame or diagnose.
 *
 * Persistence via [PartnerStore] (encrypted at rest on Android).
 */
class SharedMomentsManager(
    private val store: PartnerStore,
    private val localDeviceId: String,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    companion object {
        private const val JOURNAL_PREFIX = "moments/journal/"
        private const val CHECKIN_PREFIX = "moments/checkins/"
        private const val CONTEXT_PREFIX = "moments/context/"
        private const val AVAILABILITY_KEY = "moments/availability"

        /** Neutral, non-blaming reflection prompts. */
        val REFLECTION_PROMPTS: List<String> = listOf(
            "What did you wish your partner understood about this moment?",
            "Is there a pattern of misunderstandings you have noticed lately?",
            "What would a kind re-do of that conversation sound like?",
            "What support would have helped — words, space, or something practical?",
            "What is one thing you appreciate that your partner did recently?",
            "When did you last feel truly heard by each other?",
            "What small thing could make tomorrow easier for both of you?"
        )
    }

    // ── Journal ─────────────────────────────────────────────────────────────

    fun createJournalEntry(
        body: String,
        attachmentKeys: List<String> = emptyList(),
        visibility: Visibility = Visibility.PRIVATE,
        id: String = "j-" + randomId(),
        createdAt: Long = clock()
    ): JournalEntry {
        val entry = JournalEntry(
            id = id,
            authorDeviceId = localDeviceId,
            body = body,
            attachmentKeys = attachmentKeys,
            visibility = visibility,
            createdAt = createdAt,
            updatedAt = createdAt,
            sharedAt = if (visibility == Visibility.SHARED) createdAt else null
        )
        saveJournal(entry)
        return entry
    }

    fun updateJournalEntry(
        id: String,
        body: String? = null,
        visibility: Visibility? = null
    ): JournalEntry {
        val current = getJournalEntry(id) ?: throw IllegalArgumentException("unknown_entry")
        val now = clock()
        val updated = current.copy(
            body = body ?: current.body,
            visibility = visibility ?: current.visibility,
            updatedAt = now,
            sharedAt = when (visibility) {
                Visibility.SHARED -> current.sharedAt ?: now
                Visibility.PRIVATE -> null
                null -> current.sharedAt
            }
        )
        saveJournal(updated)
        return updated
    }

    fun deleteJournalEntry(id: String) {
        store.delete(JOURNAL_PREFIX + id)
    }

    fun getJournalEntry(id: String): JournalEntry? =
        store.read(JOURNAL_PREFIX + id)?.let { parseJournal(String(it, Charsets.UTF_8)) }

    fun journalEntries(mineOnly: Boolean = false): List<JournalEntry> =
        store.list(JOURNAL_PREFIX)
            .mapNotNull { key -> store.read(key)?.let { parseJournal(String(it, Charsets.UTF_8)) } }
            .filter { !mineOnly || it.authorDeviceId == localDeviceId }
            .sortedByDescending { it.createdAt }

    /** Entries the local user shared with the partner. */
    fun sharedJournalEntries(): List<JournalEntry> =
        journalEntries(mineOnly = true).filter { it.visibility == Visibility.SHARED }

    // ── Check-ins ───────────────────────────────────────────────────────────

    fun addCheckIn(
        mood: CheckInMood,
        customText: String = "",
        need: NeedType = NeedType.NONE,
        visibility: Visibility = Visibility.PRIVATE,
        id: String = "c-" + randomId(),
        createdAt: Long = clock()
    ): CheckIn {
        val checkIn = CheckIn(
            id = id,
            authorDeviceId = localDeviceId,
            mood = mood,
            customText = customText,
            need = need,
            visibility = visibility,
            createdAt = createdAt
        )
        store.write(CHECKIN_PREFIX + id, serializeCheckIn(checkIn).toString().toByteArray(Charsets.UTF_8))
        return checkIn
    }

    fun checkIns(mineOnly: Boolean = false): List<CheckIn> =
        store.list(CHECKIN_PREFIX)
            .mapNotNull { key -> store.read(key)?.let { parseCheckIn(String(it, Charsets.UTF_8)) } }
            .filter { !mineOnly || it.authorDeviceId == localDeviceId }
            .sortedByDescending { it.createdAt }

    fun latestCheckIn(authorDeviceId: String): CheckIn? =
        checkIns().firstOrNull { it.authorDeviceId == authorDeviceId }

    // ── Context marks ───────────────────────────────────────────────────────

    fun addContextMark(
        relatedText: String,
        explanation: String = "",
        visibility: Visibility = Visibility.SHARED,
        id: String = "m-" + randomId(),
        createdAt: Long = clock()
    ): ContextMark {
        val mark = ContextMark(
            id = id,
            authorDeviceId = localDeviceId,
            relatedText = relatedText,
            explanation = explanation,
            visibility = visibility,
            createdAt = createdAt
        )
        saveContextMark(mark)
        return mark
    }

    fun respondToContextMark(id: String, response: String): ContextMark {
        val mark = getContextMark(id) ?: throw IllegalArgumentException("unknown_mark")
        val updated = mark.copy(partnerResponse = response)
        saveContextMark(updated)
        return updated
    }

    fun resolveContextMark(id: String): ContextMark {
        val mark = getContextMark(id) ?: throw IllegalArgumentException("unknown_mark")
        val updated = mark.copy(resolvedAt = clock())
        saveContextMark(updated)
        return updated
    }

    fun getContextMark(id: String): ContextMark? =
        store.read(CONTEXT_PREFIX + id)?.let { parseContextMark(String(it, Charsets.UTF_8)) }

    fun contextMarks(mineOnly: Boolean = false): List<ContextMark> =
        store.list(CONTEXT_PREFIX)
            .mapNotNull { key -> store.read(key)?.let { parseContextMark(String(it, Charsets.UTF_8)) } }
            .filter { !mineOnly || it.authorDeviceId == localDeviceId }
            .sortedByDescending { it.createdAt }

    // ── Availability ────────────────────────────────────────────────────────

    fun setAvailability(status: AvailabilityStatus, note: String = "") {
        val json = JSONObject()
            .put("status", status.name)
            .put("note", note)
            .put("updatedAt", clock())
        store.write(AVAILABILITY_KEY, json.toString().toByteArray(Charsets.UTF_8))
    }

    fun availability(): Pair<AvailabilityStatus, Long>? {
        val raw = store.read(AVAILABILITY_KEY) ?: return null
        return try {
            val json = JSONObject(String(raw, Charsets.UTF_8))
            AvailabilityStatus.valueOf(json.getString("status")) to json.getLong("updatedAt")
        } catch (e: Exception) {
            null
        }
    }

    // ── Daily summary (explicitly shared items only) ────────────────────────

    /**
     * Build the daily summary strictly from items explicitly marked SHARED.
     * Never infers mood or emotional state; lists only what was shared.
     */
    fun dailySummary(dayStart: Long, dayEnd: Long = dayStart + 24 * 60 * 60_000L): DailyMomentSummary {
        val journal = journalEntries().filter {
            it.visibility == Visibility.SHARED && it.createdAt in dayStart until dayEnd
        }
        val checkInsShared = checkIns().filter {
            it.visibility == Visibility.SHARED && it.createdAt in dayStart until dayEnd
        }
        val marks = contextMarks().filter {
            it.visibility == Visibility.SHARED && it.createdAt in dayStart until dayEnd
        }
        val lines = mutableListOf<String>()
        journal.forEach { e ->
            lines.add("Journal (${e.authorDeviceId}): ${e.body.take(120)}")
        }
        checkInsShared.forEach { c ->
            val need = if (c.need == NeedType.NONE) "" else " — ${c.need.label}"
            lines.add("Check-in (${c.authorDeviceId}): ${c.mood.label}$need")
        }
        marks.forEach { m ->
            lines.add("Context (${m.authorDeviceId}): ${m.relatedText.take(120)}")
        }
        return DailyMomentSummary(
            dayStart = dayStart,
            sharedJournalCount = journal.size,
            sharedCheckInCount = checkInsShared.size,
            contextMarkCount = marks.size,
            availability = availability()?.first,
            lines = lines
        )
    }

    // ── Incoming partner items ──────────────────────────────────────────────

    /**
     * Store an item received from the partner (synced through the partner
     * session channel). The visibility the partner chose is preserved; items
     * arrive only because the partner explicitly shared them.
     */
    fun importPartnerJournal(entry: JournalEntry) {
        require(entry.authorDeviceId != localDeviceId) { "partner entry has wrong author" }
        require(entry.visibility == Visibility.SHARED) { "unshared entries must never be transmitted" }
        saveJournal(entry)
    }

    fun importPartnerCheckIn(checkIn: CheckIn) {
        require(checkIn.authorDeviceId != localDeviceId) { "partner check-in has wrong author" }
        require(checkIn.visibility == Visibility.SHARED) { "unshared check-ins must never be transmitted" }
        store.write(
            CHECKIN_PREFIX + checkIn.id,
            serializeCheckIn(checkIn).toString().toByteArray(Charsets.UTF_8)
        )
    }

    fun importPartnerContextMark(mark: ContextMark) {
        require(mark.authorDeviceId != localDeviceId) { "partner mark has wrong author" }
        require(mark.visibility == Visibility.SHARED) { "unshared marks must never be transmitted" }
        saveContextMark(mark)
    }

    // ── Reflection ──────────────────────────────────────────────────────────

    /** Rotate through neutral prompts; deterministic per day. */
    fun reflectionPromptForDay(dayStart: Long): String =
        REFLECTION_PROMPTS[((dayStart / (24 * 60 * 60_000L)) % REFLECTION_PROMPTS.size).toInt()]

    // ── Serialization ───────────────────────────────────────────────────────

    private fun saveJournal(entry: JournalEntry) {
        val json = JSONObject()
            .put("id", entry.id)
            .put("authorDeviceId", entry.authorDeviceId)
            .put("body", entry.body)
            .put("attachmentKeys", JSONArray(entry.attachmentKeys))
            .put("visibility", entry.visibility.name)
            .put("createdAt", entry.createdAt)
            .put("updatedAt", entry.updatedAt)
            .put("sharedAt", entry.sharedAt ?: JSONObject.NULL)
        store.write(JOURNAL_PREFIX + entry.id, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun parseJournal(raw: String): JournalEntry? = try {
        val json = JSONObject(raw)
        JournalEntry(
            id = json.getString("id"),
            authorDeviceId = json.getString("authorDeviceId"),
            body = json.getString("body"),
            attachmentKeys = json.optJSONArray("attachmentKeys")?.let { arr ->
                (0 until arr.length()).map { arr.getString(it) }
            } ?: emptyList(),
            visibility = Visibility.valueOf(json.getString("visibility")),
            createdAt = json.getLong("createdAt"),
            updatedAt = json.getLong("updatedAt"),
            sharedAt = if (json.isNull("sharedAt")) null else json.getLong("sharedAt")
        )
    } catch (e: Exception) {
        null
    }

    private fun serializeCheckIn(checkIn: CheckIn): JSONObject = JSONObject()
        .put("id", checkIn.id)
        .put("authorDeviceId", checkIn.authorDeviceId)
        .put("mood", checkIn.mood.name)
        .put("customText", checkIn.customText)
        .put("need", checkIn.need.name)
        .put("visibility", checkIn.visibility.name)
        .put("createdAt", checkIn.createdAt)

    private fun parseCheckIn(raw: String): CheckIn? = try {
        val json = JSONObject(raw)
        CheckIn(
            id = json.getString("id"),
            authorDeviceId = json.getString("authorDeviceId"),
            mood = CheckInMood.valueOf(json.getString("mood")),
            customText = json.optString("customText", ""),
            need = NeedType.valueOf(json.optString("need", NeedType.NONE.name)),
            visibility = Visibility.valueOf(json.getString("visibility")),
            createdAt = json.getLong("createdAt")
        )
    } catch (e: Exception) {
        null
    }

    private fun saveContextMark(mark: ContextMark) {
        val json = JSONObject()
            .put("id", mark.id)
            .put("authorDeviceId", mark.authorDeviceId)
            .put("relatedText", mark.relatedText)
            .put("explanation", mark.explanation)
            .put("visibility", mark.visibility.name)
            .put("createdAt", mark.createdAt)
            .put("partnerResponse", mark.partnerResponse ?: JSONObject.NULL)
            .put("resolvedAt", mark.resolvedAt ?: JSONObject.NULL)
        store.write(CONTEXT_PREFIX + mark.id, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun parseContextMark(raw: String): ContextMark? = try {
        val json = JSONObject(raw)
        ContextMark(
            id = json.getString("id"),
            authorDeviceId = json.getString("authorDeviceId"),
            relatedText = json.getString("relatedText"),
            explanation = json.optString("explanation", ""),
            visibility = Visibility.valueOf(json.getString("visibility")),
            createdAt = json.getLong("createdAt"),
            partnerResponse = if (json.isNull("partnerResponse")) null else json.getString("partnerResponse"),
            resolvedAt = if (json.isNull("resolvedAt")) null else json.getLong("resolvedAt")
        )
    } catch (e: Exception) {
        null
    }

    private fun randomId(): String {
        val bytes = ByteArray(6)
        java.security.SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
