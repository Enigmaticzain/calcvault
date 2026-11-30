package com.calcvault.listen

import android.util.Base64
import com.calcvault.crypto.E2EKeyManager
import org.json.JSONObject

/**
 * Lightweight payload wrapper for listen-control signals.
 * Only control metadata is transmitted, never the music file itself.
 */
object ListenTogetherCrypto {

    /**
     * Wraps control metadata for transport.
     *
     * Fails closed: when no session key exists this throws instead of emitting a
     * plaintext container. (The previous version shipped the plaintext twice —
     * once as `fallback`, once as an unencrypted `blob`.)
     *
     * @throws IllegalStateException when no session key is established.
     */
    @Throws(IllegalStateException::class)
    fun wrap(payload: JSONObject): JSONObject {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val encrypted = E2EKeyManager.getInstance().encrypt(bytes)
        return JSONObject().apply {
            put("enc", true)
            put("blob", Base64.encodeToString(encrypted, Base64.NO_WRAP))
        }
    }

    /**
     * Unwraps control metadata. Anything that is not a decryptable container is
     * rejected — there is no plaintext or `fallback` path, so a modified signal
     * simply fails instead of being trustingly parsed.
     */
    fun unwrap(container: JSONObject?): JSONObject? {
        if (container == null) return null
        if (!container.optBoolean("enc", false)) return null
        val blob = container.optString("blob")
        if (blob.isBlank()) return null

        return try {
            val raw = Base64.decode(blob, Base64.DEFAULT)
            val decoded = E2EKeyManager.getInstance().decrypt(raw)
            JSONObject(decoded.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }
}
