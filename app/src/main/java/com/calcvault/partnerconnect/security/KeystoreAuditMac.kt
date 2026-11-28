package com.calcvault.partnerconnect.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.calcvault.partnerconnect.core.AuditMacProvider
import java.security.KeyStore
import javax.crypto.Mac
import javax.crypto.SecretKey

/**
 * KeystoreAuditMac
 *
 * HMAC-SHA256 backend for the audit ledger that keeps its key inside the
 * Android Keystore (hardware-backed where available). The key is generated once
 * and can never be exported — so audit records cannot be forged by code that
 * only has file access.
 */
class KeystoreAuditMac : AuditMacProvider {

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "cv_audit_hmac"
        private const val MAC_INFO = "calcvault-audit-v1"

        fun ensureKey() {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) return
            generateHmacKey()
        }

        private fun generateHmacKey() {
            val generator = javax.crypto.KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_HMAC_SHA256,
                ANDROID_KEYSTORE
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_SIGN
                )
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            generator.generateKey()
        }
    }

    override fun mac(data: ByteArray): ByteArray {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(KEY_ALIAS)) {
            ensureKey()
        }
        val key = ks.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("audit key unavailable")
        val macObj = Mac.getInstance("HmacSHA256")
        macObj.init(key)
        macObj.update(MAC_INFO.toByteArray(Charsets.UTF_8))
        return macObj.doFinal(data)
    }
}
