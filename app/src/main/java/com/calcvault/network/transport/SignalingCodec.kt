package com.calcvault.network.transport

import java.util.Base64

/**
 * Encode/decode for the `signal` post office used to bootstrap WebRTC.
 *
 * The server is a dumb, unauthenticated store-and-forward queue: it must never
 * interpret these bodies. Everything security relevant is signed or encrypted
 * by the peers themselves, and the peer identity carried in `from`/`to` is only
 * a routing hint (the SAS pins the real key).
 */
object SignalingCodec {
    private const val VERSION = 2
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()

    data class Flight(val json: String, val type: String, val sessionId: String)

    sealed class Signal {
        data class Hello(val init: HandshakeInit, val from: String, val to: String) : Signal()
        data class Accept(val finish: HandshakeFinish, val from: String, val to: String) : Signal()

        data class Offer(
            val sessionId: String,
            val from: String,
            val to: String,
            val sdp: String,
            val handshakeInit: HandshakeInit?
        ) : Signal()

        data class Answer(
            val sessionId: String,
            val from: String,
            val to: String,
            val sdp: String,
            val handshakeFinish: HandshakeFinish?
        ) : Signal()

        data class Ice(
            val sessionId: String,
            val from: String,
            val to: String,
            val candidate: String,
            val sdpMid: String,
            val sdpMLineIndex: Int
        ) : Signal()

        data class IceComplete(val sessionId: String, val from: String, val to: String) : Signal()
        data class Bye(val sessionId: String, val from: String, val to: String) : Signal()
        data class Ack(
            val from: String,
            val to: String,
            val nonce: String,
            val accepted: Boolean,
            val error: String?
        ) : Signal()
        data class Unknown(val type: String, val json: String) : Signal()
    }

    fun hello(init: HandshakeInit, from: String, to: String): Flight {
        val json = base("hello", from, to) {
            put("sid", init.sessionId)
            put("idk", b64.encodeToString(init.identityPublicKey))
            put("eph", b64.encodeToString(init.ephemeralPublicKey))
        }
        return Flight(json, "hello", init.sessionId)
    }

    fun accept(finish: HandshakeFinish, from: String, to: String): Flight {
        val json = base("peer_accept", from, to) {
            put("sid", finish.sessionId)
            put("eph", b64.encodeToString(finish.ephemeralPublicKey))
            put("idk", b64.encodeToString(finish.identityPublicKey))
        }
        return Flight(json, "peer_accept", finish.sessionId)
    }

    /** Caller keeps the handshake init attached so the offer and key exchange arrive together. */
    fun offer(
        sessionId: String,
        from: String,
        to: String,
        sdp: String,
        handshakeInit: HandshakeInit? = null
    ): Flight {
        val json = base("offer", from, to) {
            put("sid", sessionId)
            put("sdp", sdp)
            if (handshakeInit != null) {
                put("idk", b64.encodeToString(handshakeInit.identityPublicKey))
                put("eph", b64.encodeToString(handshakeInit.ephemeralPublicKey))
            }
        }
        return Flight(json, "offer", sessionId)
    }

    fun answer(
        sessionId: String,
        from: String,
        to: String,
        sdp: String,
        handshakeFinish: HandshakeFinish? = null
    ): Flight {
        val json = base("answer", from, to) {
            put("sid", sessionId)
            put("sdp", sdp)
            if (handshakeFinish != null) {
                put("eph", b64.encodeToString(handshakeFinish.ephemeralPublicKey))
                if (handshakeFinish.identityPublicKey.isNotEmpty()) {
                    put("idk", b64.encodeToString(handshakeFinish.identityPublicKey))
                }
            }
        }
        return Flight(json, "answer", sessionId)
    }

    fun ice(
        sessionId: String,
        from: String,
        to: String,
        candidate: String,
        sdpMid: String,
        sdpMLineIndex: Int
    ): Flight {
        val json = base("ice", from, to) {
            put("sid", sessionId)
            put("candidate", candidate)
            put("sdpMid", sdpMid)
            put("sdpMLineIndex", sdpMLineIndex)
        }
        return Flight(json, "ice", sessionId)
    }

    fun iceComplete(sessionId: String, from: String, to: String): Flight =
        Flight(base("ice_complete", from, to) { put("sid", sessionId) }, "ice_complete", sessionId)

    fun bye(sessionId: String, from: String, to: String): Flight =
        Flight(base("bye", from, to) { put("sid", sessionId) }, "bye", sessionId)

    fun ack(from: String, to: String, nonce: String, accepted: Boolean, error: String? = null): Flight {
        val json = base("relay_ack", from, to) {
            put("n", nonce)
            put("ok", accepted)
            error?.let { put("err", it) }
        }
        return Flight(json, "relay_ack", "")
    }

    fun decode(raw: String): Signal? {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return null
        return try {
            val type = stringField(trimmed, "type") ?: return null
            val from = stringField(trimmed, "from").orEmpty()
            val to = stringField(trimmed, "to").orEmpty()
            val sid = stringField(trimmed, "sid").orEmpty()
            when (type) {
                "hello" -> Signal.Hello(readInit(trimmed, sid) ?: return null, from, to)
                "peer_accept" -> Signal.Accept(readFinish(trimmed, sid) ?: return null, from, to)
                "offer" -> Signal.Offer(sid, from, to, stringField(trimmed, "sdp").orEmpty(), readInit(trimmed, sid))
                "answer" -> Signal.Answer(
                    sid,
                    from,
                    to,
                    stringField(trimmed, "sdp").orEmpty(),
                    readFinish(trimmed, sid)
                )
                "ice" -> Signal.Ice(
                    sessionId = sid,
                    from = from,
                    to = to,
                    candidate = stringField(trimmed, "candidate").orEmpty(),
                    sdpMid = stringField(trimmed, "sdpMid").orEmpty(),
                    sdpMLineIndex = (numberField(trimmed, "sdpMLineIndex") ?: 0L).toInt()
                )
                "ice_complete" -> Signal.IceComplete(sid, from, to)
                "bye" -> Signal.Bye(sid, from, to)
                "relay_ack" -> Signal.Ack(
                    from = from,
                    to = to,
                    nonce = stringField(trimmed, "n").orEmpty(),
                    accepted = booleanField(trimmed, "ok") == true,
                    error = stringField(trimmed, "err")
                )
                else -> Signal.Unknown(type, trimmed)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readInit(json: String, sessionId: String): HandshakeInit? {
        val idk = stringField(json, "idk") ?: return null
        val eph = stringField(json, "eph") ?: return null
        return HandshakeInit(
            sessionId = sessionId,
            identityPublicKey = safeDecode(idk) ?: return null,
            ephemeralPublicKey = safeDecode(eph) ?: return null,
            timestamp = numberField(json, "ts") ?: System.currentTimeMillis()
        )
    }

    private fun readFinish(json: String, sessionId: String): HandshakeFinish? {
        val eph = stringField(json, "eph") ?: return null
        val idk = stringField(json, "idk").orEmpty()
        return HandshakeFinish(
            sessionId = sessionId,
            ephemeralPublicKey = safeDecode(eph) ?: return null,
            identityPublicKey = safeDecode(idk) ?: ByteArray(0)
        )
    }

    fun isSignalType(type: String?): Boolean = type in setOf(
        "hello", "peer_accept", "offer", "answer", "ice", "ice_complete", "bye", "relay_ack",
        "call_offer", "call_accept", "call_reject", "call_end", "screenshare_offer",
        "screenshare_answer", "screenshare_ice", "screenshare_pause", "screenshare_resume",
        "screenshare_stop", "screenshare_end"
    )

    private fun safeDecode(value: String): ByteArray? = try {
        unb64.decode(value)
    } catch (_: Exception) {
        null
    }

    private fun base(type: String, from: String, to: String, block: MutableMap<String, Any>.() -> Unit): String {
        val map = LinkedHashMap<String, Any>()
        map["v"] = VERSION
        map["type"] = type
        map["from"] = from
        map["to"] = to
        map["ts"] = System.currentTimeMillis()
        block(map)
        return toJson(map)
    }

    private fun toJson(map: Map<String, Any>): String = buildString {
        append('{')
        var first = true
        for ((key, value) in map) {
            if (!first) append(',')
            first = false
            append('"').append(key).append("\":")
            when (value) {
                is String -> append('"').append(value.replace("\\", "\\\\").replace("\"", "\\\"")).append('"')
                is Number, is Boolean -> append(value.toString())
                else -> append("\"\"")
            }
        }
        append('}')
    }

    private fun booleanField(text: String, name: String): Boolean? {
        val marker = "\"$name\":"
        val start = text.indexOf(marker)
        if (start < 0) return null
        val rest = text.substring(start + marker.length)
        return when {
            rest.startsWith("true") -> true
            rest.startsWith("false") -> false
            rest.startsWith("1") -> true
            rest.startsWith("0") -> false
            rest.startsWith("\"true\"") -> true
            rest.startsWith("\"false\"") -> false
            else -> null
        }
    }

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
}
