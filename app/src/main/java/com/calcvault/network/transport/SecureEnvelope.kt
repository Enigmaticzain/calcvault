package com.calcvault.network.transport

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated and encrypted payload for one logical message.
 *
 * The envelope is sealed on the sender before it touches any relay. The relay
 * only ever sees [ciphertext]; the header identifiers are visible to the relay
 * (it needs them for routing) but are bound into the AEAD associated data so a
 * relay cannot re-target or replay a message without breaking decryption.
 *
 * Binary layout (`version || headerLen || header || ciphertext`):
 *   [0]      version
 *   [1..4]   header length (int32, big endian)
 *   [5..]    header JSON (utf-8), visible to relay
 *   [..]     AES-256-GCM ciphertext (tag appended), AD = header bytes
 *
 * Header fields: v, alg, mid (message id, string), typ (int feature payload
 * type), seq (per-session sequence), ts (ms), n (nonce, base64).
 *
 * The [n] nonce is the replay-protection token. It is transmitted in clear so a
 * relay can drop duplicates without seeing plaintext; it is echoed in the
 * relay's delivery acknowledgement so the sender learns what was accepted.
 */
data class SecureEnvelope(
    val messageId: String,
    val type: Int,
    val sequence: Long,
    val timestamp: Long,
    val nonce: String,
    val ciphertext: ByteArray
) {
    fun toBytes(): ByteArray {
        val header = Fields.headerJson(
            version = PROTOCOL_VERSION,
            algorithm = ALGORITHM,
            messageId = messageId,
            type = type,
            sequence = sequence,
            timestamp = timestamp,
            nonce = nonce
        ).toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(HEADER_PREFIX_BYTES + header.size + ciphertext.size)
        out.put(PROTOCOL_VERSION.toByte())
        out.putInt(header.size)
        out.put(header)
        out.put(ciphertext)
        return out.array()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SecureEnvelope) return false
        return messageId == other.messageId &&
            type == other.type &&
            sequence == other.sequence &&
            timestamp == other.timestamp &&
            nonce == other.nonce &&
            ciphertext.contentEquals(other.ciphertext)
    }

    override fun hashCode(): Int {
        var result = messageId.hashCode()
        result = 31 * result + type
        result = 31 * result + sequence.hashCode()
        result = 31 * result + nonce.hashCode()
        result = 31 * result + ciphertext.contentHashCode()
        return result
    }

    companion object {
        const val PROTOCOL_VERSION = 2
        const val ALGORITHM = "A256GCM"
        const val HEADER_PREFIX_BYTES = 5
        const val MAX_HEADER_BYTES = 4096

        /**
         * Parses an envelope without trusting any length field. Returns null on
         * malformed input; callers must fail closed rather than guessing.
         */
        fun fromBytes(bytes: ByteArray?): SecureEnvelope? {
            if (bytes == null || bytes.size <= HEADER_PREFIX_BYTES) return null
            return try {
                val buffer = ByteBuffer.wrap(bytes)
                val version = buffer.get().toInt() and 0xFF
                if (version != PROTOCOL_VERSION) return null
                val headerLength = buffer.int
                if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) return null
                if (buffer.remaining() <= headerLength) return null
                val header = ByteArray(headerLength).also { buffer.get(it) }
                val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }
                if (ciphertext.size <= Fields.GCM_IV_BYTES) return null

                val fields = Fields.parseHeader(header) ?: return null
                if (fields.version != PROTOCOL_VERSION) return null
                if (fields.algorithm != ALGORITHM) return null
                if (fields.messageId.isBlank() || fields.nonce.isBlank()) return null
                SecureEnvelope(
                    messageId = fields.messageId,
                    type = fields.type,
                    sequence = fields.sequence,
                    timestamp = fields.timestamp,
                    nonce = fields.nonce,
                    ciphertext = ciphertext
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Seals and opens envelopes using a per-peer 32-byte session key that was
 * derived during the authenticated handshake.
 *
 * Failures are never swallowed: [open] throws [TransportSecurityException] so
 * the caller can surface "decryption failed" instead of accepting garbage or
 * falling back to plaintext.
 */
class EnvelopeCipher(private val sessionKey: ByteArray) {

    init {
        require(sessionKey.size == Fields.KEY_BYTES) {
            "session key must be ${Fields.KEY_BYTES} bytes"
        }
    }

    fun seal(plaintext: ByteArray, messageId: String, type: Int, sequence: Long): SecureEnvelope {
        val nonceBytes = ByteArray(Fields.NONCE_BYTES).also { Fields.RNG.nextBytes(it) }
        val nonce = Fields.b64(nonceBytes)
        val timestamp = System.currentTimeMillis()
        val headerBytes = Fields.headerJson(
            version = SecureEnvelope.PROTOCOL_VERSION,
            algorithm = SecureEnvelope.ALGORITHM,
            messageId = messageId,
            type = type,
            sequence = sequence,
            timestamp = timestamp,
            nonce = nonce
        ).toByteArray(Charsets.UTF_8)

        val ciphertext = try {
            Fields.gcmEncrypt(sessionKey, nonceBytes, headerBytes, plaintext)
        } catch (e: Exception) {
            throw TransportSecurityException(TransportErrorCodes.ENCRYPT_FAILED, e)
        }
        return SecureEnvelope(
            messageId = messageId,
            type = type,
            sequence = sequence,
            timestamp = timestamp,
            nonce = nonce,
            ciphertext = ciphertext
        )
    }

    fun open(envelope: SecureEnvelope): ByteArray {
        val nonceBytes = try {
            Fields.unb64(envelope.nonce)
        } catch (e: Exception) {
            throw TransportSecurityException(TransportErrorCodes.DECRYPT_FAILED, e)
        }
        if (nonceBytes.size != Fields.NONCE_BYTES) {
            throw TransportSecurityException(TransportErrorCodes.DECRYPT_FAILED)
        }
        val headerBytes = Fields.headerJson(
            version = SecureEnvelope.PROTOCOL_VERSION,
            algorithm = SecureEnvelope.ALGORITHM,
            messageId = envelope.messageId,
            type = envelope.type,
            sequence = envelope.sequence,
            timestamp = envelope.timestamp,
            nonce = envelope.nonce
        ).toByteArray(Charsets.UTF_8)
        return try {
            Fields.gcmDecrypt(sessionKey, nonceBytes, headerBytes, envelope.ciphertext)
        } catch (e: Exception) {
            throw TransportSecurityException(TransportErrorCodes.DECRYPT_FAILED, e)
        }
    }

    fun copyKey(): ByteArray = sessionKey.copyOf()
}

/** Typed failure for every security-sensitive step in the transport layer. */
class TransportSecurityException(
    val code: String,
    cause: Throwable? = null,
    detail: String? = null
) : Exception(detail ?: code, cause)

/**
 * Replay protection for inbound envelopes.
 *
 * Two checks run independently because they defend different things:
 *  - nonce cache: a relay replaying the same ciphertext verbatim is rejected
 *  - sequence window: a relay replaying an *old* message (even re-wrapped) is rejected
 */
class ReplayGuard(
    private val capacity: Int = 4096,
    private val sequenceWindow: Long = 4096
) {
    private val seen = object : LinkedHashMap<String, Boolean>(capacity, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > capacity
    }
    private var highestSequence = -1L
    private val consumedSequences = LinkedHashSet<Long>()

    @Synchronized
    fun accept(nonce: String, sequence: Long): Boolean {
        if (nonce.isBlank()) return false
        if (seen.containsKey(nonce)) return false
        if (sequence >= 0) {
            if (sequence < highestSequence - sequenceWindow) return false
            if (!consumedSequences.add(sequence)) return false
            if (sequence > highestSequence) highestSequence = sequence
            // Keep the consumed set bounded: anything older than the window can
            // never be accepted again, so it no longer needs tracking.
            val cutoff = highestSequence - sequenceWindow
            val iterator = consumedSequences.iterator()
            while (iterator.hasNext()) {
                if (iterator.next() < cutoff) iterator.remove() else break
            }
        }
        return seen.put(nonce, true) == null
    }

    @Synchronized
    fun reset() {
        seen.clear()
        consumedSequences.clear()
        highestSequence = -1L
    }
}

internal object Fields {
    const val KEY_BYTES = 32
    const val GCM_IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val NONCE_BYTES = 16
    val RNG = SecureRandom()

    data class Header(
        val version: Int,
        val algorithm: String,
        val messageId: String,
        val type: Int,
        val sequence: Long,
        val timestamp: Long,
        val nonce: String
    )

    fun headerJson(
        version: Int,
        algorithm: String,
        messageId: String,
        type: Int,
        sequence: Long,
        timestamp: Long,
        nonce: String
    ): String = buildString {
        append('{')
        append("\"v\":").append(version).append(',')
        append("\"alg\":\"").append(algorithm).append("\",")
        append("\"mid\":\"").append(escape(messageId)).append("\",")
        append("\"typ\":").append(type).append(',')
        append("\"seq\":").append(sequence).append(',')
        append("\"ts\":").append(timestamp).append(',')
        append("\"n\":\"").append(escape(nonce)).append('"')
        append('}')
    }

    fun parseHeader(bytes: ByteArray): Header? {
        val text = bytes.toString(Charsets.UTF_8)
        val version = intField(text, "v") ?: return null
        val algorithm = stringField(text, "alg") ?: return null
        val messageId = stringField(text, "mid") ?: return null
        val type = intField(text, "typ") ?: return null
        val sequence = longField(text, "seq") ?: return null
        val timestamp = longField(text, "ts") ?: return null
        val nonce = stringField(text, "n") ?: return null
        return Header(version, algorithm, messageId, type, sequence, timestamp, nonce)
    }

    private fun intField(text: String, name: String): Int? =
        numberField(text, name)?.toLongOrNull()?.toInt()

    private fun longField(text: String, name: String): Long? =
        numberField(text, name)?.toLongOrNull()

    private fun numberField(text: String, name: String): String? {
        val marker = "\"$name\":"
        val start = text.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        val begin = index
        while (index < text.length && (text[index] == '-' || text[index].isDigit())) index++
        if (index == begin) return null
        return text.substring(begin, index)
    }

    private fun stringField(text: String, name: String): String? {
        val marker = "\"$name\":\""
        val start = text.indexOf(marker)
        if (start < 0) return null
        val begin = start + marker.length
        val builder = StringBuilder()
        var index = begin
        while (index < text.length) {
            val ch = text[index]
            if (ch == '\\' && index + 1 < text.length) {
                builder.append(text[index + 1])
                index += 2
                continue
            }
            if (ch == '"') return builder.toString()
            builder.append(ch)
            index++
        }
        return null
    }

    private fun escape(value: String): String {
        val builder = StringBuilder(value.length)
        for (ch in value) {
            when (ch) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                else -> if (ch.code < 0x20) builder.append(' ') else builder.append(ch)
            }
        }
        return builder.toString()
    }

    fun gcmEncrypt(key: ByteArray, nonce: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(ad)
        return cipher.doFinal(plaintext)
    }

    fun gcmDecrypt(key: ByteArray, nonce: ByteArray, ad: ByteArray, ciphertext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
        cipher.updateAAD(ad)
        return cipher.doFinal(ciphertext)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /**
     * HKDF-SHA256 (RFC 5869) extract+expand. Used for both the X25519 handshake
     * and the pairing SAS so every derived value is domain separated by `info`.
     */
    fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val infoBytes = info
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < length) {
            val block = hmacSha256(prk, previous + infoBytes + byteArrayOf(counter.toByte()))
            val take = minOf(block.size, length - offset)
            System.arraycopy(block, 0, out, offset, take)
            offset += take
            previous = block
            counter++
            if (counter > 255 && offset < length) break
        }
        prk.fill(0)
        return out
    }

    fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun unb64(value: String): ByteArray = Base64.getDecoder().decode(value)

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (index in a.indices) diff = diff or (a[index].toInt() xor b[index].toInt())
        return diff == 0
    }
}
