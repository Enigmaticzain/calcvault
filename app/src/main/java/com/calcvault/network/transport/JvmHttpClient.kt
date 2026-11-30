package com.calcvault.network.transport

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/** Minimal HttpURLConnection client used by the relay link (pure JVM, unit-testable). */
class JvmHttpClient(
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 8_000
) : SignedTransportHttpClient {

    override fun post(url: String, body: String, contentType: String): HttpResponse? =
        request(url, "POST", body, contentType)

    override fun get(url: String): HttpResponse? = request(url, "GET", null, "application/json")

    override fun postSigned(
        url: String,
        body: String,
        headers: Map<String, String>,
        contentType: String
    ): HttpResponse? = request(url, "POST", body, contentType, headers)

    override fun getSigned(url: String, headers: Map<String, String>): HttpResponse? =
        request(url, "GET", null, "application/json", headers)

    private fun request(
        url: String,
        method: String,
        body: String?,
        contentType: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): HttpResponse? {
        val connection = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return null
        }
        return try {
            connection.requestMethod = method
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.useCaches = false
            connection.doInput = true
            connection.setRequestProperty("Accept", "application/json")
            extraHeaders.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "$contentType; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it)).use { reader -> reader.readText() }
            }.orEmpty()
            HttpResponse(status = status, body = text)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}
