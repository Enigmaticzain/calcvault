package com.calcvault.partnerconnect.core

/**
 * PartnerStore
 *
 * Minimal persistence abstraction used by every Partner Connect core component.
 *
 * The Android implementation (security/StoragePartnerStore) delegates to
 * [com.calcvault.storage.provider.StorageManager], which encrypts all values at rest
 * with AES-256-GCM. Unit tests use [InMemoryPartnerStore].
 *
 * Contract: implementations MUST treat keys case-sensitively and MUST NOT cache
 * secrets in plaintext outside the returned byte arrays.
 */
interface PartnerStore {
    fun read(key: String): ByteArray?
    fun write(key: String, data: ByteArray)
    fun delete(key: String)
    fun list(prefix: String = ""): List<String>
    fun exists(key: String): Boolean = read(key) != null
}

/**
 * Simple in-memory [PartnerStore] for unit tests and ephemeral state.
 */
class InMemoryPartnerStore : PartnerStore {
    private val map = LinkedHashMap<String, ByteArray>()

    override fun read(key: String): ByteArray? = synchronized(map) { map[key]?.copyOf() }

    override fun write(key: String, data: ByteArray) {
        synchronized(map) { map[key] = data.copyOf() }
    }

    override fun delete(key: String) {
        synchronized(map) { map.remove(key) }
    }

    override fun list(prefix: String): List<String> =
        synchronized(map) { map.keys.filter { it.startsWith(prefix) }.sorted() }

    override fun exists(key: String): Boolean = synchronized(map) { map.containsKey(key) }

    fun clear() = synchronized(map) { map.clear() }
}
