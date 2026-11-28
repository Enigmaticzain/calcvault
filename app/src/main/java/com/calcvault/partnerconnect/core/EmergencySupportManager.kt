package com.calcvault.partnerconnect.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * EmergencySupportManager
 *
 * Optional one-tap emergency assistance requests to the trusted partner.
 *
 * Rules:
 *  - Rate limited (see [RateLimiter.forEmergency]) to prevent abuse.
 *  - Every request auto-expires (default 15 minutes) and can be revoked by the
 *    requester at any time; both transitions are auditable.
 *  - Location is included ONLY when the user explicitly authorizes it for that
 *    request, and is labelled precise/approximate. Nothing is inferred.
 *  - The manager never touches sensors; live communication is opened by the
 *    user from the emergency screen and goes through the normal session
 *    permission flow.
 */
class EmergencySupportManager(
    private val store: PartnerStore,
    private val localDeviceId: String,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val limiter: RateLimiter = RateLimiter.forEmergency(clock)
) {

    companion object {
        const val EMERGENCY_PREFIX = "moments/emergency/"
        const val DEFAULT_TTL_MS = 15 * 60_000L
    }

    /**
     * Create an emergency request. Throws [IllegalStateException] when rate
     * limited — callers surface this as "please wait before sending again".
     */
    fun create(
        message: String,
        includeLocation: Boolean,
        locationText: String? = null,
        locationPrecise: Boolean = false,
        ttlMs: Long = DEFAULT_TTL_MS,
        id: String = "e-" + randomId()
    ): EmergencyRequest {
        if (!limiter.tryAcquire()) {
            throw IllegalStateException("rate_limited")
        }
        require(!includeLocation || !locationText.isNullOrBlank()) {
            "location text required when location is included"
        }
        val now = clock()
        val request = EmergencyRequest(
            id = id,
            requesterDeviceId = localDeviceId,
            message = message,
            includesLocation = includeLocation,
            locationText = if (includeLocation) locationText else null,
            locationPrecise = includeLocation && locationPrecise,
            createdAt = now,
            expiresAt = now + ttlMs,
            status = EmergencyStatus.ACTIVE
        )
        save(request)
        return request
    }

    fun acknowledge(id: String): EmergencyRequest {
        val current = get(id) ?: throw IllegalArgumentException("unknown_request")
        if (current.status != EmergencyStatus.ACTIVE) {
            throw IllegalStateException("request_not_active")
        }
        val updated = current.copy(status = EmergencyStatus.ACKNOWLEDGED)
        save(updated)
        return updated
    }

    fun revoke(id: String): EmergencyRequest {
        val current = get(id) ?: throw IllegalArgumentException("unknown_request")
        if (current.status == EmergencyStatus.EXPIRED || current.status == EmergencyStatus.REVOKED) {
            return current
        }
        val updated = current.copy(status = EmergencyStatus.REVOKED)
        save(updated)
        return updated
    }

    /** Expire requests whose TTL has passed. Returns the requests that transitioned. */
    fun expireOverdue(): List<EmergencyRequest> {
        val now = clock()
        val transitioned = mutableListOf<EmergencyRequest>()
        list().filter { it.status == EmergencyStatus.ACTIVE || it.status == EmergencyStatus.ACKNOWLEDGED }
            .filter { now > it.expiresAt }
            .forEach {
                val expired = it.copy(status = EmergencyStatus.EXPIRED)
                save(expired)
                transitioned.add(expired)
            }
        return transitioned
    }

    fun get(id: String): EmergencyRequest? =
        store.read(EMERGENCY_PREFIX + id)?.let { parse(String(it, Charsets.UTF_8)) }

    fun list(): List<EmergencyRequest> =
        store.list(EMERGENCY_PREFIX)
            .mapNotNull { key -> store.read(key)?.let { parse(String(it, Charsets.UTF_8)) } }
            .sortedByDescending { it.createdAt }

    fun activeRequests(): List<EmergencyRequest> = expireOverdue().let {
        list().filter { r -> r.status == EmergencyStatus.ACTIVE || r.status == EmergencyStatus.ACKNOWLEDGED }
    }

    // ── Serialization ───────────────────────────────────────────────────────

    private fun save(request: EmergencyRequest) {
        val json = JSONObject()
            .put("id", request.id)
            .put("requesterDeviceId", request.requesterDeviceId)
            .put("message", request.message)
            .put("includesLocation", request.includesLocation)
            .put("locationText", request.locationText ?: JSONObject.NULL)
            .put("locationPrecise", request.locationPrecise)
            .put("createdAt", request.createdAt)
            .put("expiresAt", request.expiresAt)
            .put("status", request.status.name)
        store.write(EMERGENCY_PREFIX + request.id, json.toString().toByteArray(Charsets.UTF_8))
    }

    private fun parse(raw: String): EmergencyRequest? = try {
        val json = JSONObject(raw)
        EmergencyRequest(
            id = json.getString("id"),
            requesterDeviceId = json.getString("requesterDeviceId"),
            message = json.getString("message"),
            includesLocation = json.getBoolean("includesLocation"),
            locationText = if (json.isNull("locationText")) null else json.getString("locationText"),
            locationPrecise = json.getBoolean("locationPrecise"),
            createdAt = json.getLong("createdAt"),
            expiresAt = json.getLong("expiresAt"),
            status = EmergencyStatus.valueOf(json.getString("status"))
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

/** Marker for the JSON array helper used by exports. */
fun emergencyListToJson(requests: List<EmergencyRequest>): JSONArray {
    val arr = JSONArray()
    requests.forEach { r ->
        arr.put(
            JSONObject()
                .put("id", r.id)
                .put("requesterDeviceId", r.requesterDeviceId)
                .put("status", r.status.name)
                .put("createdAt", r.createdAt)
                .put("expiresAt", r.expiresAt)
                .put("includesLocation", r.includesLocation)
                .put("locationPrecise", r.locationPrecise)
        )
    }
    return arr
}
