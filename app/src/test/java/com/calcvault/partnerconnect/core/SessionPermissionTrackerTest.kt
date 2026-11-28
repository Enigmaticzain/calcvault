package com.calcvault.partnerconnect.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SessionPermissionTrackerTest {

    @Test
    fun grantedPermissionIsNotActiveUntilSensorStarts() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.MICROPHONE)
        tracker.grant("s-1", SensitiveCapability.MICROPHONE)

        assertTrue(tracker.isGranted("s-1", SensitiveCapability.MICROPHONE))
        assertFalse(
            "granted permission must not be displayed as active",
            tracker.isActivelyUsing("s-1", SensitiveCapability.MICROPHONE)
        )
        assertTrue(tracker.grantedNotActive("s-1").contains(SensitiveCapability.MICROPHONE))

        tracker.activate("s-1", SensitiveCapability.MICROPHONE)
        assertTrue(tracker.isActivelyUsing("s-1", SensitiveCapability.MICROPHONE))
        assertFalse(tracker.grantedNotActive("s-1").contains(SensitiveCapability.MICROPHONE))
    }

    @Test
    fun activateRequiresGrant() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.CAMERA)
        try {
            tracker.activate("s-1", SensitiveCapability.CAMERA)
            fail("must not activate ungranted permission")
        } catch (e: IllegalStateException) {
            assertEquals("permission_not_granted", e.message)
        }

        tracker.grant("s-1", SensitiveCapability.CAMERA)
        tracker.deny("s-1", SensitiveCapability.CAMERA)
        try {
            tracker.activate("s-1", SensitiveCapability.CAMERA)
            fail("must not activate denied permission")
        } catch (e: IllegalStateException) {
            assertEquals("permission_not_granted", e.message)
        }
    }

    @Test
    fun lifecycleTransitionsAreRecordedInOrder() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.SCREEN_SHARE)
        tracker.grant("s-1", SensitiveCapability.SCREEN_SHARE)
        tracker.activate("s-1", SensitiveCapability.SCREEN_SHARE)
        tracker.stop("s-1", SensitiveCapability.SCREEN_SHARE)

        val history = tracker.history("s-1")
        assertEquals(4, history.size)
        assertEquals(
            listOf(
                PermissionPhase.REQUESTED,
                PermissionPhase.GRANTED,
                PermissionPhase.ACTIVE,
                PermissionPhase.STOPPED
            ),
            history.map { it.phase }
        )
        // Stopping the sensor does not revoke the grant.
        assertTrue(tracker.isGranted("s-1", SensitiveCapability.SCREEN_SHARE))
        assertFalse(tracker.isActivelyUsing("s-1", SensitiveCapability.SCREEN_SHARE))
    }

    @Test
    fun revocationStopsActiveUsage() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.CAMERA)
        tracker.grant("s-1", SensitiveCapability.CAMERA)
        tracker.activate("s-1", SensitiveCapability.CAMERA)

        val record = tracker.revoke("s-1", SensitiveCapability.CAMERA, "partner_revoked")
        assertEquals(PermissionPhase.REVOKED, record.phase)
        assertFalse(tracker.isActivelyUsing("s-1", SensitiveCapability.CAMERA))
        assertFalse(tracker.isGranted("s-1", SensitiveCapability.CAMERA))
    }

    @Test
    fun globalSwitchOffStopsActiveUsageImmediately() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.MICROPHONE)
        tracker.grant("s-1", SensitiveCapability.MICROPHONE)
        tracker.activate("s-1", SensitiveCapability.MICROPHONE)

        tracker.setGlobalEnabled(SensitiveCapability.MICROPHONE, false, "emergency_control")
        assertFalse(tracker.isGloballyEnabled(SensitiveCapability.MICROPHONE))
        assertFalse(tracker.isActivelyUsing("s-1", SensitiveCapability.MICROPHONE))

        try {
            tracker.activate("s-1", SensitiveCapability.MICROPHONE)
            fail("globally disabled capability must not activate")
        } catch (e: IllegalStateException) {
            assertEquals("capability_globally_disabled", e.message)
        }

        tracker.setGlobalEnabled(SensitiveCapability.MICROPHONE, true)
        assertTrue(tracker.isGloballyEnabled(SensitiveCapability.MICROPHONE))
    }

    @Test
    fun endSessionStopsAllActiveCapabilities() {
        val tracker = SessionPermissionTracker()
        tracker.request("s-1", SensitiveCapability.MICROPHONE)
        tracker.request("s-1", SensitiveCapability.CAMERA)
        tracker.grant("s-1", SensitiveCapability.MICROPHONE)
        tracker.grant("s-1", SensitiveCapability.CAMERA)
        tracker.activate("s-1", SensitiveCapability.MICROPHONE)
        tracker.activate("s-1", SensitiveCapability.CAMERA)

        tracker.endSession("s-1", "local_hangup")
        assertTrue(tracker.activeCapabilities("s-1").isEmpty())
        assertFalse(tracker.isActivelyUsing("s-1", SensitiveCapability.MICROPHONE))
    }

    @Test
    fun permissionEventsAreEmittedForAudit() {
        val tracker = SessionPermissionTracker()
        val seen = mutableListOf<SessionPermissionTracker.PermissionEvent>()
        tracker.addListener { event -> seen.add(event) }

        tracker.request("s-1", SensitiveCapability.LOCATION)
        tracker.grant("s-1", SensitiveCapability.LOCATION)
        tracker.activate("s-1", SensitiveCapability.LOCATION)
        tracker.stop("s-1", SensitiveCapability.LOCATION)
        tracker.revoke("s-1", SensitiveCapability.LOCATION)

        assertEquals(
            listOf(
                PermissionPhase.REQUESTED,
                PermissionPhase.GRANTED,
                PermissionPhase.ACTIVE,
                PermissionPhase.STOPPED,
                PermissionPhase.REVOKED
            ),
            seen.map { it.phase }
        )
        assertTrue(seen.all { it.sessionId == "s-1" })
    }
}
