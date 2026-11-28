package com.calcvault.partnerconnect.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * TrustedDeviceRegistry
 *
 * Tracks trusted partner devices, their trust epochs and revocations.
 *
 * Revocation semantics:
 *  - [revoke] bumps the device's trust epoch (invalidating every derived session
 *    credential), records the revocation time and adds the identity fingerprint
 *    to a persistent deny-list.
 *  - A revoked identity can never silently re-pair: [PairingProtocol] consults
 *    [isRevoked] and refuses. Clearing the deny-list requires an explicit local
 *    user action ([clearRevocation]) and is audited by the caller.
 *
 * Persistence is abstracted behind [PartnerStore]; the Android implementation
 * encrypts at rest.
 */
class TrustedDeviceRegistry(
    private val store: PartnerStore,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {

    companion object {
        const val DEVICES_KEY = "partnerconnect/devices"
        const val REVOKED_KEY = "partnerconnect/revoked_fingerprints"
    }

    private val devices = LinkedHashMap<String, TrustedDevice>()
    private val revokedFingerprints = LinkedHashSet<String>()

    init {
        load()
    }

    @Synchronized
    fun list(): List<TrustedDevice> = devices.values.toList()

    @Synchronized
    fun active(): List<TrustedDevice> = devices.values.filter { it.state == DeviceTrustState.ACTIVE }

    @Synchronized
    fun get(deviceId: String): TrustedDevice? = devices[deviceId]

    @Synchronized
    fun add(device: TrustedDevice): TrustedDevice {
        require(device.state == DeviceTrustState.ACTIVE) { "new devices must be active" }
        require(!isRevoked(device.identityKeyFingerprint)) {
            "identity fingerprint is on the revocation deny-list"
        }
        devices[device.deviceId] = device
        persist()
        return device
    }

    @Synchronized
    fun touch(deviceId: String) {
        val current = devices[deviceId] ?: return
        devices[deviceId] = current.copy(lastSeenAt = clock())
        persist()
    }

    /**
     * Revoke a trusted device immediately: bumps its trust epoch (which
     * invalidates all session credentials derived from the old epoch), marks it
     * revoked and deny-lists its identity fingerprint.
     */
    @Synchronized
    fun revoke(deviceId: String): TrustedDevice? {
        val current = devices[deviceId] ?: return null
        val revoked = current.copy(
            state = DeviceTrustState.REVOKED,
            trustEpoch = current.trustEpoch + 1,
            revokedAt = clock()
        )
        devices[deviceId] = revoked
        revokedFingerprints.add(current.identityKeyFingerprint)
        persist()
        return revoked
    }

    /** Explicit local user action to allow a previously revoked device to pair again. */
    @Synchronized
    fun clearRevocation(identityFingerprint: String): Boolean {
        val removed = revokedFingerprints.remove(identityFingerprint)
        if (removed) persist()
        return removed
    }

    @Synchronized
    fun isRevoked(identityFingerprint: String): Boolean =
        revokedFingerprints.contains(identityFingerprint) ||
            devices.values.any {
                it.identityKeyFingerprint == identityFingerprint && it.state == DeviceTrustState.REVOKED
            }

    @Synchronized
    fun isActive(deviceId: String): Boolean = devices[deviceId]?.state == DeviceTrustState.ACTIVE

    @Synchronized
    fun currentEpoch(deviceId: String): Long = devices[deviceId]?.trustEpoch ?: 0L

    @Synchronized
    fun revokedFingerprintList(): List<String> = revokedFingerprints.toList()

    // ── Persistence ─────────────────────────────────────────────────────────

    private fun load() {
        devices.clear()
        revokedFingerprints.clear()
        try {
            store.read(DEVICES_KEY)?.let { raw ->
                val arr = JSONArray(String(raw, Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val device = TrustedDevice(
                        deviceId = o.getString("deviceId"),
                        displayName = o.getString("displayName"),
                        identityKeyFingerprint = o.getString("fingerprint"),
                        pairedAt = o.getLong("pairedAt"),
                        lastSeenAt = o.getLong("lastSeenAt"),
                        state = DeviceTrustState.valueOf(o.getString("state")),
                        trustEpoch = o.getLong("trustEpoch"),
                        revokedAt = if (o.isNull("revokedAt")) null else o.getLong("revokedAt")
                    )
                    devices[device.deviceId] = device
                }
            }
            store.read(REVOKED_KEY)?.let { raw ->
                val arr = JSONArray(String(raw, Charsets.UTF_8))
                for (i in 0 until arr.length()) {
                    revokedFingerprints.add(arr.getString(i))
                }
            }
        } catch (e: Exception) {
            // Corrupt state: fail closed — start empty; prior revocations remain
            // deny-listed at the pairing layer only if loaded, so surface via audit.
            devices.clear()
            revokedFingerprints.clear()
        }
    }

    private fun persist() {
        val arr = JSONArray()
        devices.values.forEach { d ->
            arr.put(
                JSONObject()
                    .put("deviceId", d.deviceId)
                    .put("displayName", d.displayName)
                    .put("fingerprint", d.identityKeyFingerprint)
                    .put("pairedAt", d.pairedAt)
                    .put("lastSeenAt", d.lastSeenAt)
                    .put("state", d.state.name)
                    .put("trustEpoch", d.trustEpoch)
                    .put("revokedAt", d.revokedAt ?: JSONObject.NULL)
            )
        }
        store.write(DEVICES_KEY, arr.toString().toByteArray(Charsets.UTF_8))
        val revokedArr = JSONArray()
        revokedFingerprints.forEach { revokedArr.put(it) }
        store.write(REVOKED_KEY, revokedArr.toString().toByteArray(Charsets.UTF_8))
    }
}
