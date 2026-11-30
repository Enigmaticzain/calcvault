package com.calcvault.network.transport

/**
 * Android side: turns an [okhttp3.OkHttpClient] into the [PushSocket] contract.
 *
 * The URL is derived from the same relay base the HTTP client uses, so an
 * operator only configures one host. `https` becomes `wss`; anything else is
 * rejected instead of silently downgrading to plaintext.
 */
class OkHttpPushSocketFactory(
    private val client: okhttp3.OkHttpClient,
    private val relayBaseUrl: String
) {
    /** Returns `wss://host/v2`, or null when the relay URL is unusable. */
    fun webSocketUrl(): String? {
        val base = relayBaseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return null
        val wsBase = when {
            base.startsWith("wss://", true) -> base
            base.startsWith("https://", true) -> "wss://" + base.substringAfter("://")
            base.startsWith("ws://", true) || base.startsWith("http://", true) -> {
                // Loopback development only; production must be TLS.
                if (!isLoopback(base)) return null
                "ws://" + base.substringAfter("://")
            }
            else -> return null
        }
        return if (wsBase.endsWith("/v2")) wsBase else "$wsBase/v2"
    }

    fun open(
        onFrame: (String) -> Unit,
        onClosed: (Int, String) -> Unit
    ): PushSocket? {
        val url = webSocketUrl() ?: return null
        val request = okhttp3.Request.Builder().url(url).build()
        val listener = object : okhttp3.WebSocketListener() {
            override fun onOpen(webSocket: okhttp3.WebSocket, response: okhttp3.Response) = Unit
            override fun onMessage(webSocket: okhttp3.WebSocket, text: String) = onFrame(text)
            override fun onClosing(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                onClosed(code, reason)
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: okhttp3.WebSocket, code: Int, reason: String) {
                onClosed(code, reason)
            }
            override fun onFailure(webSocket: okhttp3.WebSocket, t: Throwable, response: okhttp3.Response?) {
                onClosed(0, t.message ?: "socket_failure")
            }
        }
        val socket = client.newWebSocket(request, listener)
        return object : PushSocket {
            override fun send(text: String): Boolean = socket.send(text)
            override fun close(code: Int, reason: String) {
                socket.close(code, reason)
            }
        }
    }

    private fun isLoopback(url: String): Boolean {
        val host = url.substringAfter("://").substringBefore('/').substringBefore(':')
        return host == "localhost" || host == "127.0.0.1" || host == "[::1]"
    }
}
