package com.calcvault.partnerconnect.security

import com.calcvault.partnerconnect.core.PartnerStore
import com.calcvault.storage.provider.StorageManager

/**
 * StoragePartnerStore
 *
 * Android implementation of [PartnerStore] backed by the vault's encrypted
 * [StorageManager] (AES-256-GCM at rest). All Partner Connect state — pairing
 * roots, devices, audit events, journal entries — is stored through this class
 * and is therefore encrypted at rest with the vault master key.
 */
class StoragePartnerStore : PartnerStore {

    companion object {
        private const val PREFIX = "partnerconnect_store/"
    }

    override fun read(key: String): ByteArray? {
        if (!StorageManager.isReady()) return null
        return StorageManager.read(PREFIX + key)
    }

    override fun write(key: String, data: ByteArray) {
        if (!StorageManager.isReady()) {
            throw IllegalStateException("storage_not_ready")
        }
        StorageManager.write(PREFIX + key, data)
    }

    override fun delete(key: String) {
        if (!StorageManager.isReady()) return
        StorageManager.delete(PREFIX + key)
    }

    override fun list(prefix: String): List<String> {
        if (!StorageManager.isReady()) return emptyList()
        return StorageManager.list(PREFIX + prefix).map { it.removePrefix(PREFIX) }
    }

    override fun exists(key: String): Boolean {
        if (!StorageManager.isReady()) return false
        return StorageManager.exists(PREFIX + key)
    }
}
