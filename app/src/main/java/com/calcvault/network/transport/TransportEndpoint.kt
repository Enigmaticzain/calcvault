package com.calcvault.network.transport

/** Resolved HTTP(S)/WSS base for the signaling + relay service (deployment supplied). */
data class RelayEndpoint(
    val httpBaseUrl: String,
    val wsBaseUrl: String,
    val relayOnly: Boolean = false
) {
    fun http(path: String): String = httpBaseUrl.trimEnd('/') + "/" + path.trimStart('/')

    fun ws(path: String): String = wsBaseUrl.trimEnd('/') + "/" + path.trimStart('/')

    companion object {
        fun fromHttpUrl(value: String): RelayEndpoint {
            val trimmed = value.trim().trimEnd('/')
            val wsBase = when {
                trimmed.startsWith("https://", ignoreCase = true) ->
                    "wss://" + trimmed.removePrefix("https://").removePrefix("HTTPS://")
                trimmed.startsWith("http://", ignoreCase = true) ->
                    "ws://" + trimmed.removePrefix("http://").removePrefix("HTTP://")
                trimmed.startsWith("wss://", ignoreCase = true) || trimmed.startsWith("ws://", ignoreCase = true) ->
                    trimmed
                else -> "wss://$trimmed"
            }
            val httpBase = when {
                trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
                trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
                else -> trimmed
            }
            return RelayEndpoint(httpBaseUrl = httpBase, wsBaseUrl = wsBase)
        }
    }
}

/** Transport-agnostic HTTP client so the codec is testable without Android or OkHttp. */
interface TransportHttpClient {
    /** POST [body] with the given content type. Returns null on network failure. */
    fun post(url: String, body: String, contentType: String = "application/octet-stream"): HttpResponse?
    fun get(url: String): HttpResponse?
}

data class HttpResponse(val status: Int, val body: String) {
    val isSuccess: Boolean
        get() = status in 200..299
}

/** Raised when the relay rejects an envelope so callers can report details to the user. */
class RelayRejectedException(val code: String, detail: String? = null) : Exception(detail ?: code)
