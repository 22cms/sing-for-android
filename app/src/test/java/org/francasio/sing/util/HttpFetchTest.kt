package org.francasio.sing.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class HttpFetchTest {
    @Test
    fun `get sends user agent and headers and returns status and body`() {
        val body = """{"word":"città"}""".toByteArray(Charsets.UTF_8)
        val server = RawHttpServer {
            response(200, body = body, contentType = "application/json; charset=utf-8")
        }
        server.use {
            val result = HttpFetch.execute(
                HttpFetch.Request(
                    url = "http://127.0.0.1:${server.port}/hello?x=1",
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 2_000,
                    userAgent = "TestAgent/1.0",
                    headers = mapOf("X-Custom" to "secret", "Accept" to "application/json")
                )
            )
            assertEquals(200, result.status)
            assertTrue(result.isSuccessful)
            assertArrayEquals(body, result.body)
            assertEquals("""{"word":"città"}""", result.text())

            val request = server.requests.single()
            assertEquals("GET", request.method)
            assertEquals("/hello?x=1", request.path)
            assertEquals("TestAgent/1.0", request.headers["user-agent"])
            assertEquals("secret", request.headers["x-custom"])
            assertEquals("application/json", request.headers["accept"])
            assertEquals(0, request.body.size)
        }
    }

    @Test
    fun `post sends payload with its content type`() {
        val payload = """{"text":"ciao"}""".toByteArray(Charsets.UTF_8)
        val reply = "created".toByteArray(Charsets.UTF_8)
        val server = RawHttpServer { response(201, "Created", body = reply) }
        server.use {
            val result = HttpFetch.execute(
                HttpFetch.Request(
                    url = "http://127.0.0.1:${server.port}/generate",
                    method = "POST",
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 2_000,
                    userAgent = "TestAgent/1.0",
                    headers = mapOf("Accept" to "application/json"),
                    body = payload,
                    contentType = "application/json; charset=utf-8"
                )
            )
            assertEquals(201, result.status)
            assertTrue(result.isSuccessful)
            assertEquals("created", result.text())

            val request = server.requests.single()
            assertEquals("POST", request.method)
            assertEquals("/generate", request.path)
            assertEquals("application/json; charset=utf-8", request.headers["content-type"])
            assertEquals("application/json", request.headers["accept"])
            assertArrayEquals(payload, request.body)
        }
    }

    @Test
    fun `non 2xx response has no body and drains the error stream`() {
        val errorBody = "not found".toByteArray(Charsets.UTF_8)
        val server = RawHttpServer { response(404, "Not Found", body = errorBody) }
        server.use {
            val result = HttpFetch.execute(
                HttpFetch.Request(
                    url = "http://127.0.0.1:${server.port}/missing",
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 2_000
                )
            )
            assertEquals(404, result.status)
            assertFalse(result.isSuccessful)
            assertNull(result.body)
            assertNull(result.text())
        }
    }

    @Test
    fun `text decodes using the requested charset`() {
        val body = "città".toByteArray(Charsets.ISO_8859_1)
        val server = RawHttpServer {
            response(200, body = body, contentType = "text/plain; charset=iso-8859-1")
        }
        server.use {
            val result = HttpFetch.execute(
                HttpFetch.Request(
                    url = "http://127.0.0.1:${server.port}/latin",
                    connectTimeoutMs = 2_000,
                    readTimeoutMs = 2_000
                )
            )
            assertEquals("città", result.text(Charsets.ISO_8859_1))
        }
    }

    @Test
    fun `bounded body reading rejects an oversized response`() {
        val server = RawHttpServer { response(200, body = "0123456789".toByteArray()) }
        server.use {
            var failure: Throwable? = null
            try {
                HttpFetch.execute(
                    HttpFetch.Request(
                        url = "http://127.0.0.1:${server.port}/big",
                        connectTimeoutMs = 2_000,
                        readTimeoutMs = 2_000,
                        maxBodyBytes = 5
                    )
                )
            } catch (t: Throwable) {
                failure = t
            }
            assertNotNull(failure)
            assertTrue(failure is IOException)
            assertTrue(failure!!.message.orEmpty().contains("exceeds"))
        }
    }

    @Test
    fun `read timeout propagates an io error`() {
        val server = RawHttpServer {
            response(200, body = "late".toByteArray(), delayMs = 400L)
        }
        server.use {
            var failure: Throwable? = null
            try {
                HttpFetch.execute(
                    HttpFetch.Request(
                        url = "http://127.0.0.1:${server.port}/slow",
                        connectTimeoutMs = 1_000,
                        readTimeoutMs = 100
                    )
                )
            } catch (t: Throwable) {
                failure = t
            }
            assertNotNull(failure)
            assertTrue(failure is IOException)
        }
    }

    @Test
    fun `connection failure propagates an io error`() {
        val port = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        var failure: Throwable? = null
        try {
            HttpFetch.execute(
                HttpFetch.Request(
                    url = "http://127.0.0.1:$port/closed",
                    connectTimeoutMs = 500,
                    readTimeoutMs = 500
                )
            )
        } catch (t: Throwable) {
            failure = t
        }
        assertNotNull(failure)
        assertTrue(failure is IOException)
    }

    private data class CapturedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray
    )

    private data class RawResponse(val bytes: ByteArray, val delayMs: Long = 0L)

    private class RawHttpServer(
        private val handler: (CapturedRequest) -> RawResponse
    ) : AutoCloseable {
        private val socket = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<CapturedRequest>()

        private val worker = thread(isDaemon = true, name = "test-http-server") {
            try {
                while (!socket.isClosed) {
                    val client = try {
                        socket.accept()
                    } catch (_: Throwable) {
                        break
                    }
                    try {
                        client.use { stream ->
                            stream.soTimeout = 5000
                            val input = stream.getInputStream()
                            val requestLine = readLine(input) ?: return@use
                            val parts = requestLine.split(" ")
                            val method = parts.getOrNull(0).orEmpty()
                            val path = parts.getOrNull(1) ?: "/"
                            val headers = LinkedHashMap<String, String>()
                            while (true) {
                                val line = readLine(input) ?: break
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            val length = headers["content-length"]?.toIntOrNull() ?: 0
                            val buffer = ByteArray(length)
                            var offset = 0
                            while (offset < length) {
                                val read = input.read(buffer, offset, length - offset)
                                if (read <= 0) break
                                offset += read
                            }
                            val request = CapturedRequest(
                                method,
                                path,
                                headers,
                                buffer.copyOf(offset)
                            )
                            requests.add(request)
                            val reply = handler(request)
                            if (reply.delayMs > 0) Thread.sleep(reply.delayMs)
                            val out = stream.getOutputStream()
                            out.write(reply.bytes)
                            out.flush()
                        }
                    } catch (_: Throwable) {
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun close() {
            try {
                socket.close()
            } catch (_: Throwable) {
            }
            try {
                worker.join(1000)
            } catch (_: Throwable) {
            }
        }
    }

    private companion object {
        fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val byte = input.read()
                if (byte == -1) {
                    return if (out.size() == 0) {
                        null
                    } else {
                        String(out.toByteArray(), Charsets.ISO_8859_1)
                    }
                }
                if (byte == '\n'.code) {
                    val bytes = out.toByteArray()
                    val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                        bytes.size - 1
                    } else {
                        bytes.size
                    }
                    return String(bytes, 0, end, Charsets.ISO_8859_1)
                }
                out.write(byte)
            }
        }

        fun response(
            status: Int,
            reason: String = "OK",
            body: ByteArray = ByteArray(0),
            contentType: String? = null,
            delayMs: Long = 0L
        ): RawResponse {
            val head = buildString {
                append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                if (contentType != null) {
                    append("Content-Type: ").append(contentType).append("\r\n")
                }
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.ISO_8859_1)
            return RawResponse(head + body, delayMs)
        }
    }
}
