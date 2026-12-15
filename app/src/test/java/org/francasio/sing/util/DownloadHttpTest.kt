package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

class DownloadHttpTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    @Test
    fun downloadsWithContentLengthChecksumAndFinalProgress() {
        val body = "hello model payload"
        val server = RawHttpServer { okResponse(body) }
        server.use {
            val dest = File(tempFolder.root, "model.onnx")
            val progress = mutableListOf<Pair<Long, Long>>()
            val result = DownloadHttp.downloadFromCandidates(
                urls = listOf("http://127.0.0.1:${server.port}/model.onnx"),
                dest = dest,
                options = DownloadHttp.Options(expectedSha256 = sha256(body)),
                onProgress = { downloaded, total -> progress.add(downloaded to total) }
            )
            assertEquals(body.length.toLong(), result.bytes)
            assertEquals(body, dest.readText())
            assertTrue(progress.isNotEmpty())
            assertEquals(body.length.toLong(), progress.last().first)
            assertEquals(body.length.toLong(), progress.last().second)
        }
    }

    @Test
    fun rejectsContentLengthMismatchAndDeletesPartialFile() {
        val server = RawHttpServer {
            "HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\nshort"
        }
        server.use {
            val dest = File(tempFolder.root, "broken.onnx")
            var failed = false
            try {
                DownloadHttp.downloadFromCandidates(
                    urls = listOf("http://127.0.0.1:${server.port}/broken.onnx"),
                    dest = dest,
                    options = DownloadHttp.Options()
                )
            } catch (_: Throwable) {
                failed = true
            }
            assertTrue(failed)
            assertFalse(dest.exists())
        }
    }

    @Test
    fun rejectsChecksumMismatch() {
        val body = "payload"
        val server = RawHttpServer { okResponse(body) }
        server.use {
            val dest = File(tempFolder.root, "corrupt.onnx")
            var message: String? = null
            try {
                DownloadHttp.downloadFromCandidates(
                    urls = listOf("http://127.0.0.1:${server.port}/corrupt.onnx"),
                    dest = dest,
                    options = DownloadHttp.Options(expectedSha256 = "0".repeat(64))
                )
            } catch (t: Throwable) {
                message = t.message
            }
            assertNotNull(message)
            assertTrue(message!!.contains("SHA-256"))
            assertFalse(dest.exists())
        }
    }

    @Test
    fun fallsBackToNextCandidateUrl() {
        val body = "fallback body"
        val requests = CopyOnWriteArrayList<String>()
        val server = RawHttpServer { path ->
            requests.add(path)
            if (path == "/missing") {
                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            } else {
                okResponse(body)
            }
        }
        server.use {
            val dest = File(tempFolder.root, "fallback.onnx")
            val failures = mutableListOf<String>()
            val result = DownloadHttp.downloadFromCandidates(
                urls = listOf(
                    "http://127.0.0.1:${server.port}/missing",
                    "http://127.0.0.1:${server.port}/present"
                ),
                dest = dest,
                options = DownloadHttp.Options(),
                onAttemptFailed = { url, _ -> failures.add(url) }
            )
            assertEquals(body.length.toLong(), result.bytes)
            assertEquals(body, dest.readText())
            assertEquals(1, failures.size)
            assertTrue(failures.single().endsWith("/missing"))
            assertEquals(listOf("/missing", "/present"), requests)
        }
    }

    @Test
    fun fetchesCatalogText() {
        val body = "{\"models\":[]}"
        val server = RawHttpServer { okResponse(body) }
        server.use {
            val text = DownloadHttp.fetchTextFromUrls(listOf("http://127.0.0.1:${server.port}/models.json"))
            assertEquals(body, text)
        }
    }

    private class RawHttpServer(private val handler: (String) -> String) : AutoCloseable {
        private val socket = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
        val port: Int get() = socket.localPort

        private val worker = thread(isDaemon = true, name = "test-http-server") {
            try {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Throwable) { break }
                    client.use { s ->
                        s.soTimeout = 5000
                        val reader = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val requestLine = reader.readLine() ?: return@use
                        val path = requestLine.split(" ").getOrNull(1) ?: "/"
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val response = handler(path)
                        val out = s.getOutputStream()
                        out.write(response.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
            }
        }

        override fun close() {
            try { socket.close() } catch (_: Throwable) {}
            try { worker.join(1000) } catch (_: Throwable) {}
        }
    }

    private companion object {
        fun okResponse(body: String): String {
            val bytes = body.toByteArray(Charsets.UTF_8).size
            return "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\n" +
                "Content-Length: $bytes\r\nConnection: close\r\n\r\n$body"
        }
    }
}
