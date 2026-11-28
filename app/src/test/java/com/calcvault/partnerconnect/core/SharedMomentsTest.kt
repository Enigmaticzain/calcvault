package com.calcvault.partnerconnect.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SharedMomentsTest {

    private var now = 10_000_000L
    private val dayStart = 10_000_000L

    private fun newManager() = SharedMomentsManager(
        store = InMemoryPartnerStore(),
        localDeviceId = "device-a",
        clock = { now }
    )

    @Test
    fun journalEntriesArePrivateByDefault() {
        val manager = newManager()
        val entry = manager.createJournalEntry("something hard happened today")
        assertEquals(Visibility.PRIVATE, entry.visibility)
        assertEquals(Visibility.PRIVATE, manager.getJournalEntry(entry.id)?.visibility)
    }

    @Test
    fun sharingAndUnsharingTracksVisibility() {
        val manager = newManager()
        val entry = manager.createJournalEntry("hard day")
        val shared = manager.updateJournalEntry(entry.id, visibility = Visibility.SHARED)
        assertEquals(Visibility.SHARED, shared.visibility)
        assertNotNull(shared.sharedAt)

        val unshared = manager.updateJournalEntry(entry.id, visibility = Visibility.PRIVATE)
        assertEquals(Visibility.PRIVATE, unshared.visibility)
        assertNull(unshared.sharedAt)
    }

    @Test
    fun dailySummaryUsesOnlyExplicitlySharedItems() {
        val manager = newManager()
        manager.createJournalEntry("private thought", visibility = Visibility.PRIVATE, createdAt = dayStart + 10)
        manager.createJournalEntry("shared thought", visibility = Visibility.SHARED, createdAt = dayStart + 20)
        manager.addCheckIn(CheckInMood.STRESSED, visibility = Visibility.PRIVATE, createdAt = dayStart + 30)
        manager.addCheckIn(
            CheckInMood.TIRED,
            need = NeedType.CONVERSATION,
            visibility = Visibility.SHARED,
            createdAt = dayStart + 40
        )

        val summary = manager.dailySummary(dayStart)
        assertEquals(1, summary.sharedJournalCount)
        assertEquals(1, summary.sharedCheckInCount)
        val text = summary.lines.joinToString("\n")
        assertTrue(text.contains("shared thought"))
        assertTrue(!text.contains("private thought"))
        assertTrue(!text.contains("Stressed"))
        assertTrue(text.contains("Tired"))
        assertTrue(text.contains("Would like to talk"))
    }

    @Test
    fun partnerImportsMustBeShared() {
        val manager = newManager()
        try {
            manager.importPartnerJournal(
                JournalEntry(
                    id = "p-1",
                    authorDeviceId = "device-b",
                    body = "clandestine",
                    visibility = Visibility.PRIVATE,
                    createdAt = now
                )
            )
            fail("unshared partner entries must be refused")
        } catch (e: IllegalArgumentException) {
            // expected
        }

        val ok = manager.importPartnerJournal(
            JournalEntry(
                id = "p-2",
                authorDeviceId = "device-b",
                body = "shared with love",
                visibility = Visibility.SHARED,
                createdAt = now,
                sharedAt = now
            )
        )
        assertEquals("device-b", ok.authorDeviceId)
        assertEquals(1, manager.journalEntries().size)
    }

    @Test
    fun contextMarksRecordResponsesAndResolution() {
        val manager = newManager()
        val mark = manager.addContextMark(
            relatedText = "you said X",
            explanation = "it hurt because Y",
            visibility = Visibility.SHARED
        )
        val responded = manager.respondToContextMark(mark.id, "I understand, I am sorry")
        assertEquals("I understand, I am sorry", responded.partnerResponse)
        val resolved = manager.resolveContextMark(mark.id)
        assertNotNull(resolved.resolvedAt)
    }

    @Test
    fun availabilityRoundTrips() {
        val manager = newManager()
        manager.setAvailability(AvailabilityStatus.DIFFICULT_DAY, "rough week")
        val loaded = manager.availability()
        assertNotNull(loaded)
        assertEquals(AvailabilityStatus.DIFFICULT_DAY, loaded!!.first)
    }

    @Test
    fun reflectionPromptsNeverAssignBlame() {
        val banned = listOf("your fault", "blame", "you always", "you never", "diagnos")
        SharedMomentsManager.REFLECTION_PROMPTS.forEach { prompt ->
            banned.forEach { word ->
                assertTrue(
                    "prompt must not contain '$word': $prompt",
                    !prompt.lowercase().contains(word)
                )
            }
        }
    }

    @Test
    fun dailySummaryReflectsAvailability() {
        val manager = newManager()
        manager.setAvailability(AvailabilityStatus.APPRECIATE_SUPPORT)
        val summary = manager.dailySummary(dayStart)
        assertEquals(AvailabilityStatus.APPRECIATE_SUPPORT, summary.availability)
    }

    @Test
    fun checkInNeedsArePreserved() {
        val manager = newManager()
        val checkIn = manager.addCheckIn(
            mood = CheckInMood.CUSTOM,
            customText = "overwhelmed but hopeful",
            need = NeedType.REASSURANCE,
            visibility = Visibility.SHARED
        )
        val loaded = manager.latestCheckIn("device-a")
        assertNotNull(loaded)
        assertEquals(checkIn.id, loaded!!.id)
        assertEquals(NeedType.REASSURANCE, loaded.need)
        assertEquals("overwhelmed but hopeful", loaded.customText)
    }
}
