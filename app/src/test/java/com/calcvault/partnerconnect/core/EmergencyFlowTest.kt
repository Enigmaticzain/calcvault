package com.calcvault.partnerconnect.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class EmergencyFlowTest {

    private var now = 50_000_000L

    private fun newManager(limiter: RateLimiter = RateLimiter.forEmergency(clock = { now })) =
        EmergencySupportManager(
            store = InMemoryPartnerStore(),
            localDeviceId = "device-a",
            clock = { now },
            limiter = limiter
        )

    @Test
    fun requestIsCreatedActiveWithTtl() {
        val manager = newManager()
        val request = manager.create(message = "I need help now", includeLocation = false)
        assertEquals(EmergencyStatus.ACTIVE, request.status)
        assertEquals(EmergencySupportManager.DEFAULT_TTL_MS, request.expiresAt - request.createdAt)
        assertNotNull(manager.get(request.id))
    }

    @Test
    fun locationIsOnlyIncludedWhenExplicitlyAuthorized() {
        val manager = newManager()
        val withoutLocation = manager.create(message = "help", includeLocation = false)
        assertEquals(false, withoutLocation.includesLocation)
        assertNull(withoutLocation.locationText)

        val withLocation = manager.create(
            message = "help",
            includeLocation = true,
            locationText = "approx: 2 km from home",
            locationPrecise = false
        )
        assertTrue(withLocation.includesLocation)
        assertEquals("approx: 2 km from home", withLocation.locationText)
        assertFalse(withLocation.locationPrecise)
    }

    @Test
    fun locationFlagWithoutLocationTextIsRejected() {
        val manager = newManager()
        try {
            manager.create(message = "help", includeLocation = true, locationText = null)
            fail("location flag without location text must be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun overdueRequestsExpire() {
        val manager = newManager()
        val request = manager.create(message = "help", includeLocation = false)
        now += EmergencySupportManager.DEFAULT_TTL_MS + 1

        val expired = manager.expireOverdue()
        assertEquals(1, expired.size)
        assertEquals(EmergencyStatus.EXPIRED, expired.first().status)
        assertEquals(EmergencyStatus.EXPIRED, manager.get(request.id)?.status)
    }

    @Test
    fun revokedRequestCannotBeReactivated() {
        val manager = newManager()
        val request = manager.create(message = "help", includeLocation = false)
        val revoked = manager.revoke(request.id)
        assertEquals(EmergencyStatus.REVOKED, revoked.status)

        try {
            manager.acknowledge(request.id)
            fail("revoked request must not acknowledge")
        } catch (e: IllegalStateException) {
            assertEquals("request_not_active", e.message)
        }
    }

    @Test
    fun emergencyRequestsAreRateLimited() {
        val limiter = RateLimiter(capacity = 2, refillPerMinute = 1)
        val manager = newManager(limiter)
        manager.create(message = "1", includeLocation = false)
        manager.create(message = "2", includeLocation = false)
        try {
            manager.create(message = "3", includeLocation = false)
            fail("rate limit must apply")
        } catch (e: IllegalStateException) {
            assertEquals("rate_limited", e.message)
        }
    }

    @Test
    fun acknowledgeKeepsRequestVisible() {
        val manager = newManager()
        val request = manager.create(message = "help", includeLocation = false)
        val acked = manager.acknowledge(request.id)
        assertEquals(EmergencyStatus.ACKNOWLEDGED, acked.status)
        assertEquals(1, manager.activeRequests().size)
    }
}
