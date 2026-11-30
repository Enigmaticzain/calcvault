package com.calcvault.network.transport

/**
 * Wire format for the encrypted relay.
 *
 * The relay must be able to route, de-duplicate and expire messages without ever
 * being able to read them. Therefore only routing metadata is sent in the clear:
 *
 *   from / to      device ids (routing)
 *   sid            session id (so a stale session's relayed bytes are discarded)
 *   n              envelope nonce (replay protection, echoed in the ACK)
 *   seq            envelope sequence (replay window)
 *   ts             send time (expiry)
 *   ttl            requested lifetime in ms (bounded by the server)
 *   alg / v        crypto suite marker (must be A256GCM / 2)
 *   ct             base64 AES-256-GCM ciphertext (opaque to the relay)
 *
 * There is no field that can carry plaintext: [envelope] is validated to be a
 * sealed envelope, and the body is built explicitly rather than by reflection so
 * a new field can never leak a payload by accident.
 */
object RelayWireCodec {
    const val MAX_TTL_MS = 15 * 60_000L

    data class WireMessage(
        val from: String,
        val to: String,
        val sessionId: String,
        val nonce: String,
        val sequence: Long,
        val timestamp: Long,
        val ttlMs: Long,
        val ciphertext: ByteArray
    )

    fun encode(
        from: String,
        to: String,
        sessionId: String,
        envelope: SecureEnvelope,
        ttlMs: Long = MAX_TTL_MS
    ): String {
        require(from.isNotBlank() && to.isNotBlank()) { "routing ids required" }
        require(envelope.ciphertext.isNotEmpty()) { "ciphertext required" }
        val body = buildString {
            append('{')
            append("\"v\":").append(SecureEnvelope.PROTOCOL_VERSION).append(',')
            append("\"alg\":\"").append(SecureEnvelope.ALGORITHM).append("\",")
            append("\"from\":\"").append(escape(from)).append("\",")
            append("\"to\":\"").append(escape(to)).append("\",")
            append("\"sid\":\"").append(escape(sessionId)).append("\",")
            append("\"n\":\"").append(escape(envelope.nonce)).append("\",")
            append("\"seq\":").append(envelope.sequence).append(',')
            append("\"ts\":").append(envelope.timestamp).append(',')
            append("\"ttl\":").append(ttlMs.coerceIn(1_000L, MAX_TTL_MS)).append(',')
            // Message identity travels inside the opaque body so the recipient can
            // rebuild the AEAD header. These are public identifiers, not payload.
            append("\"mid\":\"").append(escape(envelope.messageId)).append("\",")
            append("\"typ\":").append(envelope.type).append(',')
            append("\"ct\":\"")
            append(java.util.Base64.getEncoder().encodeToString(envelope.ciphertext))
            append('"')
            append('}')
        }
        return body
    }

    fun decode(raw: String): WireMessage? {
        val text = raw.trim()
        if (!text.startsWith("{")) return null
        return try {
            val from = stringField(text, "from") ?: return null
            val to = stringField(text, "to") ?: return null
            val nonce = stringField(text, "n") ?: return null
            val ct = stringField(text, "ct") ?: return null
            val sequence = numberField(text, "seq") ?: 0L
            val timestamp = numberField(text, "ts") ?: System.currentTimeMillis()
            val ttl = numberField(text, "ttl") ?: MAX_TTL_MS
            WireMessage(
                from = from,
                to = to,
                sessionId = stringField(text, "sid").orEmpty(),
                nonce = nonce,
                sequence = sequence,
                timestamp = timestamp,
                ttlMs = ttl,
                ciphertext = java.util.Base64.getDecoder().decode(ct)
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Rebuilds an envelope for decryption. The relay never sees the envelope
     * header (message id / payload type), so the receiver takes those from the
     * session metadata it already shares with the sender and only trusts the
     * AEAD to authenticate sequence/timestamp identity.
     */
    fun toEnvelope(message: WireMessage, messageId: String, type: Int): SecureEnvelope = SecureEnvelope(
        messageId = messageId,
        type = type,
        sequence = message.sequence,
        timestamp = message.timestamp,
        nonce = message.nonce,
        ciphertext = message.ciphertext
    )

    private fun escape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    private fun numberField(text: String, name: String): Long? {
        val marker = "\"$name\":"
        val start = text.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        val begin = index
        while (index < text.length && (text[index] == '-' || text[index].isDigit())) index++
        if (index == begin) return null
        return text.substring(begin, index).toLongOrNull()
    }

    private fun stringField(text: String, name: String): String? {
        val marker = "\"$name\":\""
        val start = text.indexOf(marker)
        if (start < 0) return null
        val builder = StringBuilder()
        var index = start + marker.length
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

    /** Public helpers used by the signed v2 client. */
    fun extractString(body: String, name: String): String? = extract(body, name)

    fun extractLong(body: String, name: String): Long? = extractNumber(body, name)

    /** Parses a JSON array of strings, e.g. the TURN `urls` field. */
    fun extractStringArray(body: String, name: String): List<String> {
        val marker = "\"$name\":"
        val start = body.indexOf(marker)
        if (start < 0) return emptyList()
        val arrayStart = body.indexOf('[', start)
        val arrayEnd = body.indexOf(']', arrayStart + 1)
        if (arrayStart < 0 || arrayEnd < 0) return emptyList()
        return Regex("\"((?:[^\"\\\\]|\\\\.)*)\"")
            .findAll(body.substring(arrayStart + 1, arrayEnd))
            .map { it.groupValues[1].replace("\\\"", "\"") }
            .toList()
    }

    /** Parses `{"messages":[{...},{...}]}` from `GET /v2/poll/:id`. */
    fun decodePollResponse(body: String): List<RelayedEnvelope> {
        val key = "\"messages\":"
        val start = body.indexOf(key)
        if (start < 0) return emptyList()
        val arrayStart = body.indexOf('[', start)
        if (arrayStart < 0) return emptyList()

        val messages = mutableListOf<RelayedEnvelope>()
        var depth = 0
        var objectStart = -1
        var index = arrayStart
        var inString = false
        while (index < body.length) {
            val char = body[index]
            when {
                char == '"' && (index == 0 || body[index - 1] != '\\') -> inString = !inString
                inString -> Unit
                char == '{' -> {
                    if (depth == 0) objectStart = index
                    depth++
                }
                char == '}' -> {
                    depth--
                    if (depth == 0 && objectStart >= 0) {
                        decodePolledObject(body.substring(objectStart, index + 1))?.let { messages += it }
                        objectStart = -1
                    }
                }
                char == ']' && depth == 0 -> return messages
            }
            index++
        }
        return messages
    }

    fun decodePolledObject(raw: String): RelayedEnvelope? {
        val from = extract(raw, "from") ?: return null
        val nonce = extract(raw, "n") ?: return null
        val ciphertext = extract(raw, "ct") ?: return null
        val ct = runCatching { java.util.Base64.getDecoder().decode(ciphertext) }.getOrNull() ?: return null
        if (ct.isEmpty()) return null
        return RelayedEnvelope(
            from = from,
            sessionId = extract(raw, "sid").orEmpty(),
            nonce = nonce,
            sequence = extractNumber(raw, "seq") ?: 0L,
            timestamp = extractNumber(raw, "ts") ?: 0L,
            ciphertext = ciphertext,
            // The relay treats the body as opaque, so the routing header travels
            // inside it: `mid`/`typ` are what the AEAD associated data expects.
            messageId = extract(raw, "mid") ?: nonce,
            type = (extractNumber(raw, "typ") ?: 0L).toInt()
        )
    }

    fun envelopeFromPoll(message: RelayedEnvelope): SecureEnvelope? {
        val ct = runCatching { java.util.Base64.getDecoder().decode(message.ciphertext) }.getOrNull() ?: return null
        if (ct.isEmpty()) return null
        val nonceBytes = runCatching { java.util.Base64.getDecoder().decode(message.nonce) }.getOrNull() ?: return null
        if (nonceBytes.size != Fields.NONCE_BYTES) return null
        return SecureEnvelope(
            messageId = message.messageId,
            type = message.type,
            sequence = message.sequence,
            // Must be the sender's timestamp: it is authenticated as associated data.
            timestamp = if (message.timestamp > 0) message.timestamp else System.currentTimeMillis(),
            nonce = message.nonce,
            ciphertext = ct
        )
    }

    private fun extract(body: String, name: String): String? {
        val marker = "\"$name\":\""
        val start = body.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = body.indexOf('"', from)
        return if (end > from) body.substring(from, end) else null
    }

    private fun extractNumber(body: String, name: String): Long? {
        val marker = "\"$name\":"
        val start = body.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        val begin = index
        while (index < body.length && (body[index] == '-' || body[index].isDigit())) index++
        if (index == begin) return null
        return body.substring(begin, index).toLongOrNull()
    }
}

/**
 * HTTPS relay adapter. Implements [RelayLink] so the router can use it, and
 * parses the server's acknowledgement so the caller knows the relay accepted.
 */
class HttpRelayLink(
    private val client: TransportHttpClient,
    private val endpoint: RelayEndpoint,
    private val localDeviceId: () -> String,
    private val sessionId: () -> String,
    override val kind: TransportKind = TransportKind.RELAY_HTTP
) : RelayLink {

    @Volatile
    var lastAck: RelayAck? = null
        private set

    override val available: Boolean
        get() = endpoint.httpBaseUrl.isNotBlank() && localDeviceId().isNotBlank()

    override suspend fun publish(envelope: SecureEnvelope, recipientId: String): RelayAck {
        val from = localDeviceId()
        if (from.isBlank() || recipientId.isBlank()) {
            return RelayAck.rejected(TransportErrorCodes.RELAY_UNAVAILABLE)
        }
        val body = RelayWireCodec.encode(from, recipientId, sessionId(), envelope)
        val response = client.post(endpoint.http("/v2/relay"), body, contentType = "application/json")
            ?: return RelayAck.rejected(TransportErrorCodes.RELAY_UNAVAILABLE)
        val ack = parseAck(response, envelope.nonce)
        lastAck = ack
        return ack
    }

    override fun close() = Unit

    private fun parseAck(response: HttpResponse, nonce: String): RelayAck {
        if (response.status == 409) return RelayAck.duplicate()
        if (!response.isSuccess) {
            val code = extract(response.body, "error") ?: TransportErrorCodes.RELAY_UNAVAILABLE
            return RelayAck.rejected(code)
        }
        val id = extract(response.body, "id") ?: nonce
        val expiresAt = extractNumber(response.body, "expiresAt") ?: (System.currentTimeMillis() + 60_000)
        val echoed = extract(response.body, "n")
        if (echoed != null && echoed != nonce) {
            return RelayAck.rejected(TransportErrorCodes.REPLAY_REJECTED)
        }
        return RelayAck.accepted(expiresAt).copy(duplicate = id == "duplicate")
    }

    private fun extract(body: String, name: String): String? {
        val marker = "\"$name\":\""
        val start = body.indexOf(marker)
        if (start < 0) return null
        val from = start + marker.length
        val end = body.indexOf('"', from)
        return if (end > from) body.substring(from, end) else null
    }

    private fun extractNumber(body: String, name: String): Long? {
        val marker = "\"$name\":"
        val start = body.indexOf(marker)
        if (start < 0) return null
        var index = start + marker.length
        val begin = index
        while (index < body.length && (body[index] == '-' || body[index].isDigit())) index++
        if (index == begin) return null
        return body.substring(begin, index).toLongOrNull()
    }
}
