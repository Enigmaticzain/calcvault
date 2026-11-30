package com.calcvault.network.transport

import android.content.Context

/**
 * Persisted networking configuration for the transport layer.
 *
 * Nothing secret is compiled into the app: the TURN credential list is either
 * supplied by the operator through this screen or vended per-device by the relay
 * broker at runtime. The Tor proxy is a local SOCKS endpoint the user runs.
 *
 * Defaults are deliberately conservative: Tor off, no TURN, so a missing
 * deployment setting shows up as a clear error instead of a silent downgrade.
 */
class TransportConfig(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, 0)

    // ── Tor ────────────────────────────────────────────────────────────────

    var torEnabled: Boolean
        get() = prefs.getBoolean(KEY_TOR_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_TOR_ENABLED, value).apply()

    var torSocksHost: String
        get() = prefs.getString(KEY_TOR_HOST, "127.0.0.1").orEmpty()
        set(value) = prefs.edit().putString(KEY_TOR_HOST, value.trim()).apply()

    var torSocksPort: Int
        get() = prefs.getInt(KEY_TOR_PORT, 9050)
        set(value) = prefs.edit().putInt(KEY_TOR_PORT, value).apply()

    var torOnionTarget: String
        get() = prefs.getString(KEY_TOR_ONION, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TOR_ONION, value.trim()).apply()

    // ── ICE / TURN ─────────────────────────────────────────────────────────

    /** Operator-supplied ICE list, coturn credential format. May be empty. */
    var iceServerList: String
        get() = prefs.getString(KEY_ICE_LIST, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_ICE_LIST, value.trim()).apply()

    var relayRequiresTurn: Boolean
        get() = prefs.getBoolean(KEY_TURN_REQUIRED, false)
        set(value) = prefs.edit().putBoolean(KEY_TURN_REQUIRED, value).apply()

    /** Credentials vended at runtime by the relay broker and cached briefly. */
    var vendedTurnUrls: String
        get() = prefs.getString(KEY_TURN_VENDED_URLS, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TURN_VENDED_URLS, value).apply()

    var vendedTurnUsername: String
        get() = prefs.getString(KEY_TURN_VENDED_USER, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TURN_VENDED_USER, value).apply()

    var vendedTurnCredential: String
        get() = prefs.getString(KEY_TURN_VENDED_CREDENTIAL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_TURN_VENDED_CREDENTIAL, value).apply()

    var vendedTurnExpiresAt: Long
        get() = prefs.getLong(KEY_TURN_VENDED_EXPIRES, 0L)
        set(value) = prefs.edit().putLong(KEY_TURN_VENDED_EXPIRES, value).apply()

    // ── Relay endpoint override ────────────────────────────────────────────

    /** Empty means "use SessionManager.signalingUrl / the resolver default". */
    var relayBaseUrl: String
        get() = prefs.getString(KEY_RELAY_URL, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_RELAY_URL, value.trim()).apply()

    // ── Derived views ──────────────────────────────────────────────────────

    /**
     * Effective ICE configuration: operator list first, then any credentials
     * still valid from the broker. Expired vended credentials are ignored.
     */
    fun iceConfig(now: Long = System.currentTimeMillis()): IceServerConfig {
        val base = IceServerConfig.parse(iceServerList).copy(turnRequired = relayRequiresTurn)
        if (vendedTurnExpiresAt <= now || vendedTurnUrls.isBlank()) return base
        val vended = vendedTurnUrls
            .split('\n', ';', ',')
            .map { it.trim() }
            .filter { it.startsWith("turn:", ignoreCase = true) || it.startsWith("turns:", ignoreCase = true) }
            .map { IceServerEntry(url = it, username = vendedTurnUsername, credential = vendedTurnCredential) }
        return base.copy(turnEntries = base.turnEntries + vended)
    }

    fun storeVendedCredentials(credentials: TurnCredentials) {
        prefs.edit()
            .putString(KEY_TURN_VENDED_URLS, credentials.urls.joinToString("\n"))
            .putString(KEY_TURN_VENDED_USER, credentials.username)
            .putString(KEY_TURN_VENDED_CREDENTIAL, credentials.credential)
            .putLong(KEY_TURN_VENDED_EXPIRES, credentials.expiresAt)
            .apply()
    }

    fun clearVendedCredentials() {
        prefs.edit()
            .remove(KEY_TURN_VENDED_URLS)
            .remove(KEY_TURN_VENDED_USER)
            .remove(KEY_TURN_VENDED_CREDENTIAL)
            .remove(KEY_TURN_VENDED_EXPIRES)
            .apply()
    }

    /** True when the network can work in Tor-only mode (route fields present). */
    fun torConfigured(): Boolean = torSocksHost.isNotBlank() && torSocksPort in 1..65535 && torOnionTarget.isNotBlank()

    private companion object {
        const val PREFS_NAME = "calcvault_transport"
        const val KEY_TOR_ENABLED = "tor_enabled"
        const val KEY_TOR_HOST = "tor_socks_host"
        const val KEY_TOR_PORT = "tor_socks_port"
        const val KEY_TOR_ONION = "tor_onion_target"
        const val KEY_ICE_LIST = "ice_server_list"
        const val KEY_TURN_REQUIRED = "turn_required"
        const val KEY_TURN_VENDED_URLS = "turn_vended_urls"
        const val KEY_TURN_VENDED_USER = "turn_vended_user"
        const val KEY_TURN_VENDED_CREDENTIAL = "turn_vended_credential"
        const val KEY_TURN_VENDED_EXPIRES = "turn_vended_expires"
        const val KEY_RELAY_URL = "relay_base_url"
    }
}
