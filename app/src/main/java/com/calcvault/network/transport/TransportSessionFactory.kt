package com.calcvault.network.transport

import android.content.Context
import com.calcvault.utils.SessionManager
import java.security.KeyFactory
import java.security.KeyPair
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/**
 * Builds the live transport objects from persisted settings.
 *
 * This is the single place that decides "what does the network look like right
 * now" so every feature (chat, files, calls, sync) gets identical behaviour:
 *
 *  - one device identity, one signing identity,
 *  - a trust store backed by storage (pins survive restarts),
 *  - the relay endpoint, signing client and relay links,
 *  - Tor mode, which is only ever "on" if the user enabled it *and* the route
 *    verifies; otherwise the routers fail closed.
 *
 * No secrets are bundled: TURN comes from [TransportConfig] (operator entries or
 * short-lived vended credentials), the signing key is generated on device.
 */
object TransportSessionFactory {

    private const val TRUST_PREFS = "calcvault_trust"
    private const val IDENTITY_PREFS = "calcvault_transport_identity"

    @Volatile
    private var cachedSession: PeerSession? = null

    @Volatile
    private var cachedFingerprint: String? = null

    fun clearCache() {
        cachedSession?.close()
        cachedSession = null
        cachedFingerprint = null
    }

    /**
     * Returns the current peer session, or null when the app has no paired peer
     * yet (nothing to talk to — callers must not invent one).
     */
    fun current(context: Context): PeerSession? {
        val peerId = SessionManager.partnerUserId
        if (peerId.isBlank()) return null
        val deviceId = SessionManager.localDeviceId
        if (deviceId.isBlank()) return null
        val cached = cachedSession
        if (cached != null && cached.peerId == peerId && cachedFingerprint == deviceId) return cached
        return build(context.applicationContext, peerId, deviceId).also {
            cachedSession = it
            cachedFingerprint = deviceId
        }
    }

    /** Builds a fresh session (used by [current] and by tests). */
    fun build(context: Context, peerId: String, localDeviceId: String): PeerSession {
        val identity = loadOrCreateIdentity(context, localDeviceId)
        val trust = PeerTrustStore(trustPersistence(context))
        trust.loadFromPersistence(listOf(peerId))
        val config = TransportConfig(context)
        val router = TransportRouter()

        val endpointValue = config.relayBaseUrl.ifBlank {
            SessionManager.signalingUrl.ifBlank { DEFAULT_RELAY_URL }
        }
        val endpoint = RelayEndpoint.fromHttpUrl(endpointValue)
        val signing = loadOrCreateSigningIdentity(context)
        val httpClient = JvmHttpClient()

        val relay = SignedHttpRelayLink(
            client = httpClient,
            endpoint = endpoint,
            identity = signing,
            sessionId = { peerId }
        )
        router.registerRelay(relay)

        val session = PeerSession(
            peerId = peerId,
            localIdentity = identity,
            localDeviceId = localDeviceId,
            trustStore = trust,
            router = router
        )

        val torEnabled = config.torEnabled
        val torRouteOk = torEnabled && config.torConfigured()
        session.setTorMode(requested = torEnabled, routeVerified = torRouteOk)

        // Bridge the transport session into the legacy media/storage crypto so
        // chat, mood, recording and socket media all use the SAME authenticated
        // key as the transport instead of silently falling back.
        session.onSessionEstablished = { handshake ->
            runCatching {
                com.calcvault.crypto.E2EKeyManager.getInstance().installSessionKey(handshake.sessionKey)
            }.onFailure { error ->
                android.util.Log.e(TAG, "Could not install session key for media/storage: ${error.message}")
            }
        }
        return session
    }

    /** ICE config for the current user, including any vended credentials. */
    fun iceConfig(context: Context): IceServerConfig = TransportConfig(context).iceConfig()

    /**
     * Refreshes short-lived TURN credentials if the deployment vends them.
     * Failure is not fatal: STUN-only calling still works on many networks, and
     * when TURN is *required* the call path reports turn_not_configured.
     */
    suspend fun refreshTurnCredentials(context: Context, session: PeerSession): TurnCredentials? {
        val config = TransportConfig(context)
        val endpointValue = config.relayBaseUrl.ifBlank {
            SessionManager.signalingUrl.ifBlank { DEFAULT_RELAY_URL }
        }
        val link = SignedHttpRelayLink(
            client = JvmHttpClient(),
            endpoint = RelayEndpoint.fromHttpUrl(endpointValue),
            identity = loadOrCreateSigningIdentity(context),
            sessionId = { session.peerId }
        )
        if (!link.register(encryptionPublicKeyBase64(session))) return null
        val credentials = link.fetchTurnCredentials() ?: return null
        config.storeVendedCredentials(credentials)
        return credentials
    }

    // ── Persistence ────────────────────────────────────────────────────────

    private fun trustPersistence(context: Context): TrustPersistence {
        val prefs = context.getSharedPreferences(TRUST_PREFS, 0)
        return SharedPrefsTrustPersistence(
            readAll = { prefs.all.entries.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap() },
            write = { peerId, fingerprint -> prefs.edit().putString(peerId, fingerprint).apply() },
            remove = { peerId -> prefs.edit().remove(peerId).apply() }
        )
    }

    private fun loadOrCreateIdentity(context: Context, deviceId: String): IdentityKeyPair {
        val prefs = context.getSharedPreferences(IDENTITY_PREFS, 0)
        val storedOwner = prefs.getString(KEY_IDENTITY_OWNER, null)
        val privateKey = prefs.getString(KEY_IDENTITY_PRIVATE, null)
        val publicKey = prefs.getString(KEY_IDENTITY_PUBLIC, null)
        if (storedOwner == deviceId && privateKey != null && publicKey != null) {
            val restored = runCatching {
                IdentityKeyPair.fromStored(decode(privateKey), decode(publicKey))
            }.getOrNull()
            if (restored != null) return restored
        }
        // No usable identity: generate one and persist it immediately so the SAS
        // pin stays valid across restarts.
        val generated = IdentityKeyPair.generate()
        prefs.edit()
            .putString(KEY_IDENTITY_OWNER, deviceId)
            .putString(KEY_IDENTITY_PRIVATE, encode(generated.privateKeyBytes))
            .putString(KEY_IDENTITY_PUBLIC, encode(generated.publicKeyBytes))
            .apply()
        return generated
    }

    private fun loadOrCreateSigningIdentity(context: Context): DeviceSigningIdentity {
        val prefs = context.getSharedPreferences(IDENTITY_PREFS, 0)
        val privateKey = prefs.getString(KEY_SIGNING_PRIVATE, null)
        val publicKey = prefs.getString(KEY_SIGNING_PUBLIC, null)
        if (privateKey != null && publicKey != null) {
            val restored = runCatching { restoreSigning(publicKey, privateKey) }.getOrNull()
            if (restored != null) return restored
        }
        val generated = DeviceSigningIdentity.generate()
        prefs.edit()
            .putString(KEY_SIGNING_PRIVATE, encode(generated.privateKeyForPersistence().encoded))
            .putString(KEY_SIGNING_PUBLIC, encode(java.util.Base64.getDecoder().decode(generated.publicKeySpkiBase64)))
            .apply()
        return generated
    }

    private fun restoreSigning(publicBase64: String, privateBase64: String): DeviceSigningIdentity {
        val factory = KeyFactory.getInstance("EC")
        val publicKey = factory.generatePublic(X509EncodedKeySpec(decode(publicBase64)))
        val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(decode(privateBase64)))
        return DeviceSigningIdentity.fromKeyPair(KeyPair(publicKey, privateKey))
    }

    private fun encryptionPublicKeyBase64(session: PeerSession): String {
        // The relay stores this for future key-directory features; it is a public
        // key only, never a secret.
        return java.util.Base64.getEncoder().encodeToString(session.localIdentityPublicKey)
    }

    private fun encode(bytes: ByteArray): String = java.util.Base64.getEncoder().encodeToString(bytes)

    private fun decode(value: String): ByteArray = java.util.Base64.getDecoder().decode(value)

    private const val TAG = "TransportSessionFactory"
    private const val DEFAULT_RELAY_URL = "https://calcvault-signal.onrender.com"
    private const val KEY_IDENTITY_OWNER = "identity_owner"
    private const val KEY_IDENTITY_PRIVATE = "identity_private"
    private const val KEY_IDENTITY_PUBLIC = "identity_public"
    private const val KEY_SIGNING_PRIVATE = "signing_private"
    private const val KEY_SIGNING_PUBLIC = "signing_public"
}
