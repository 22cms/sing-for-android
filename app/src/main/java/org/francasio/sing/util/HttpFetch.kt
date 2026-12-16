package org.francasio.sing.util

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset

/**
 * Small shared helper for the app's simple HTTP GET/POST requests.
 *
 * It owns only the low-level mechanics of one request: connection setup, optional body upload,
 * status reading, body reading, error-stream draining, text decoding and disconnect on every
 * path. Callers keep their own error handling, logging and return contracts. Exceptions thrown
 * while connecting, writing or reading are propagated to the caller after the connection has
 * been disconnected.
 */
internal object HttpFetch {
    data class Request(
        val url: String,
        val method: String = "GET",
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int = connectTimeoutMs,
        val userAgent: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray? = null,
        val contentType: String? = null,
        /** Optional cap on a successful response body; exceed it and [execute] throws. */
        val maxBodyBytes: Int? = null,
        /** Drain the error stream of non-2xx responses, as requestBytes has always done. */
        val drainErrorStream: Boolean = true,
        /** Optional cap on how much of an error stream is drained; null drains to EOF. */
        val maxErrorDrainBytes: Int? = null
    )

    data class Response(val status: Int, val body: ByteArray?) {
        val isSuccessful: Boolean get() = status in 200..299

        fun text(charset: Charset = Charsets.UTF_8): String? = body?.toString(charset)
    }

    /**
     * Performs one HTTP request. A 2xx response carries its body bytes; any other status has a
     * null body, with its error stream optionally drained so the connection can be consumed.
     */
    fun execute(request: Request): Response {
        var connection: HttpURLConnection? = null
        try {
            val conn = URL(request.url).openConnection() as HttpURLConnection
            connection = conn
            conn.requestMethod = request.method
            conn.connectTimeout = request.connectTimeoutMs
            conn.readTimeout = request.readTimeoutMs
            request.userAgent?.let { conn.setRequestProperty("User-Agent", it) }
            request.headers.forEach { (name, value) -> conn.setRequestProperty(name, value) }
            val payload = request.body
            if (payload != null) {
                conn.doOutput = true
                request.contentType?.let { conn.setRequestProperty("Content-Type", it) }
                conn.outputStream.use { it.write(payload) }
            }
            val status = conn.responseCode
            val body = if (status in 200..299) {
                conn.inputStream.use { readAll(it, request.maxBodyBytes) }
            } else {
                if (request.drainErrorStream) {
                    try {
                        conn.errorStream?.use { drain(it, request.maxErrorDrainBytes) }
                    } catch (_: Throwable) {
                        // The status is already known; a failed drain must not hide it.
                    }
                }
                null
            }
            return Response(status, body)
        } finally {
            if (connection != null) {
                try {
                    connection.disconnect()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun readAll(stream: InputStream, maxBytes: Int?): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            if (read == 0) continue
            total += read
            if (maxBytes != null && total > maxBytes) {
                throw IOException("HTTP response exceeds $maxBytes bytes")
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun drain(stream: InputStream, maxBytes: Int?) {
        if (maxBytes != null && maxBytes <= 0) return
        val buffer = ByteArray(4096)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read == -1) break
            if (read == 0) continue
            total += read
            if (maxBytes != null && total >= maxBytes) break
        }
    }
}
