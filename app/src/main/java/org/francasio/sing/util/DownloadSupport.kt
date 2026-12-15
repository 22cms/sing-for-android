package org.francasio.sing.util

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * Optional SHA-256 metadata parsing/verification shared by model and native
 * library downloads. Missing checksum metadata is always accepted so old
 * catalogs/selections keep working unchanged.
 */
internal object DownloadIntegrity {
    private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

    /**
     * JSON fields checked in order, on both model-level and version/selected
     * model records (version fields override model-level fields).
     */
    val JSON_FIELDS: List<String> = listOf(
        "sha256",
        "fileSha256",
        "file_sha256",
        "checksum",
        "fileChecksum",
        "file_checksum"
    )

    /**
     * Accepts a plain 64-character hex digest, optionally prefixed with
     * `sha256:`, `sha256=` or `sha256-` (case-insensitive), and returns the
     * normalized lowercase hex digest. Returns null for missing/invalid values.
     */
    fun normalizeSha256(raw: String?): String? {
        if (raw == null) return null
        var value = raw.trim().removePrefix("\uFEFF").trim()
        if (value.isEmpty()) return null
        val lower = value.lowercase()
        value = when {
            lower.startsWith("sha256:") -> value.substring(7)
            lower.startsWith("sha256=") -> value.substring(7)
            lower.startsWith("sha256-") -> value.substring(7)
            else -> value
        }.trim()
        if (value.length >= 2 &&
            ((value.startsWith("\"") && value.endsWith("\"")) ||
                (value.startsWith("'") && value.endsWith("'")))
        ) {
            value = value.substring(1, value.length - 1).trim()
        }
        return if (SHA256_REGEX.matches(value)) value.lowercase() else null
    }

    fun parseSha256Json(obj: JSONObject?): String? {
        if (obj == null) return null
        for (field in JSON_FIELDS) {
            if (!obj.has(field) || obj.isNull(field)) continue
            val normalized = normalizeSha256(obj.optString(field, ""))
            if (normalized != null) return normalized
        }
        return null
    }

    fun sha256Hex(file: File): String? {
        if (!file.isFile) return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) break
                    if (read > 0) digest.update(buffer, 0, read)
                }
            }
            toHex(digest.digest())
        } catch (_: Throwable) {
            null
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val chars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = chars[v ushr 4]
            out[i * 2 + 1] = chars[v and 0x0f]
        }
        return String(out)
    }

    /** True when there is no usable checksum, or [file] matches [expectedSha256]. */
    fun verifySha256(file: File, expectedSha256: String?): Boolean {
        val expected = normalizeSha256(expectedSha256) ?: return true
        val actual = sha256Hex(file) ?: return false
        return actual == expected
    }
}

internal object DownloadFiles {
    fun writeTextAtomically(target: File, text: String): Boolean {
        val dir = target.parentFile ?: return false
        return try {
            val tmp = AtomicFiles.tempFile(dir, "${target.name}-", ".tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                    out.flush()
                    try { out.fd.sync() } catch (_: Throwable) {}
                }
                AtomicFiles.replace(tmp, target)
            } finally {
                tmp.delete()
            }
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Shared HTTP download helper for model files, native library archives and
 * catalog JSON. Verifies redirects, HTTP Content-Length, minimum size,
 * optional SHA-256, and reports byte progress consistently.
 */
internal object DownloadHttp {
    class HttpDownloadException(message: String, cause: Throwable? = null) : Exception(message, cause)

    data class Options(
        val connectTimeoutMs: Int = 10_000,
        val readTimeoutMs: Int = 30_000,
        val maxRedirects: Int = 6,
        val rejectInsecureRedirects: Boolean = false,
        val userAgent: String = "AppleMusicSing-Android",
        val minBytes: Long = 0L,
        val expectedSize: Long? = null,
        val expectedSha256: String? = null,
        val progressIntervalMs: Long = 150L,
        val maxTextBytes: Int = 8 * 1024 * 1024
    )

    data class Result(val bytes: Long, val finalUrl: String)

    fun downloadFromCandidates(
        urls: List<String>,
        dest: File,
        options: Options = Options(),
        isCancelled: () -> Boolean = { false },
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
        onAttemptFailed: (String, Throwable) -> Unit = { _, _ -> }
    ): Result {
        var lastError: Throwable? = null
        for (url in urls) {
            if (isCancelled()) throw CancellationException("Download cancelled")
            try {
                return downloadToFile(url, dest, options, isCancelled, onProgress)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                lastError = t
                try { dest.delete() } catch (_: Throwable) {}
                onAttemptFailed(url, t)
            }
        }
        throw HttpDownloadException(
            lastError?.message ?: "No download URL available",
            lastError
        )
    }

    private fun openConnection(
        initialUrl: String,
        options: Options,
        isCancelled: () -> Boolean
    ): Pair<HttpURLConnection, String> {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (isCancelled()) throw CancellationException("Download cancelled")
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = options.connectTimeoutMs
                readTimeout = options.readTimeoutMs
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", options.userAgent)
            }
            try {
                val code = conn.responseCode
                if (code in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw HttpDownloadException("Redirected with no Location header")
                    val resolved = if (location.startsWith("http://") || location.startsWith("https://")) {
                        URL(location)
                    } else {
                        URL(URL(currentUrl), location)
                    }
                    if (options.rejectInsecureRedirects &&
                        !resolved.protocol.equals("https", ignoreCase = true)
                    ) {
                        throw HttpDownloadException("Refusing insecure redirect")
                    }
                    if (redirects >= options.maxRedirects) {
                        throw HttpDownloadException("Too many redirects")
                    }
                    redirects++
                    currentUrl = resolved.toString()
                    conn.disconnect()
                    continue
                }
                if (code !in 200..299) {
                    throw HttpDownloadException("HTTP error $code: ${conn.responseMessage}")
                }
                return conn to currentUrl
            } catch (t: Throwable) {
                try { conn.disconnect() } catch (_: Throwable) {}
                throw t
            }
        }
    }

    private fun declaredContentLength(conn: HttpURLConnection): Long? {
        val parsedHeader = conn.getHeaderField("Content-Length")?.trim()?.toLongOrNull()
        if (parsedHeader != null && parsedHeader >= 0L) return parsedHeader
        val fromConn = conn.contentLengthLong
        return if (fromConn >= 0L) fromConn else null
    }

    private fun downloadToFile(
        url: String,
        dest: File,
        options: Options,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result {
        val (conn, finalUrl) = openConnection(url, options, isCancelled)
        try {
            val declaredLength = declaredContentLength(conn)
            val expectedSize = options.expectedSize
            if (expectedSize != null && expectedSize >= 0L &&
                declaredLength != null && declaredLength != expectedSize
            ) {
                throw HttpDownloadException(
                    "Content-Length mismatch: server declared $declaredLength, expected $expectedSize"
                )
            }
            val totalForProgress = declaredLength
                ?: expectedSize?.takeIf { it > 0L }
                ?: 0L
            dest.parentFile?.mkdirs()
            if (dest.exists()) dest.delete()
            var downloaded = 0L
            var lastReported = -1L
            var lastProgressUpdate = 0L
            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (isCancelled()) throw CancellationException("Download cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        if (read == 0) continue
                        if (isCancelled()) throw CancellationException("Download cancelled")
                        output.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastProgressUpdate >= options.progressIntervalMs ||
                            (totalForProgress > 0L && downloaded >= totalForProgress)
                        ) {
                            lastProgressUpdate = now
                            lastReported = downloaded
                            onProgress(downloaded, totalForProgress)
                        }
                    }
                    output.flush()
                    try { output.fd.sync() } catch (_: Throwable) {}
                }
            }
            if (lastReported != downloaded) {
                onProgress(downloaded, totalForProgress)
            }
            if (declaredLength != null && downloaded != declaredLength) {
                throw HttpDownloadException("Incomplete download: $downloaded of $declaredLength bytes")
            }
            if (expectedSize != null && expectedSize >= 0L && downloaded != expectedSize) {
                throw HttpDownloadException("Download size mismatch: got $downloaded, expected $expectedSize")
            }
            if (downloaded < options.minBytes) {
                throw HttpDownloadException("Downloaded file is too small ($downloaded bytes)")
            }
            if (!DownloadIntegrity.verifySha256(dest, options.expectedSha256)) {
                throw HttpDownloadException("SHA-256 checksum mismatch for ${dest.name}")
            }
            return Result(downloaded, finalUrl)
        } catch (t: Throwable) {
            try { dest.delete() } catch (_: Throwable) {}
            throw t
        } finally {
            try { conn.disconnect() } catch (_: Throwable) {}
        }
    }

    fun fetchTextFromUrls(
        urls: List<String>,
        options: Options = Options(),
        isCancelled: () -> Boolean = { false },
        onAttemptFailed: (String, Throwable) -> Unit = { _, _ -> }
    ): String? {
        for (url in urls) {
            if (isCancelled()) throw CancellationException("Download cancelled")
            try {
                val (conn, _) = openConnection(url, options, isCancelled)
                try {
                    val declaredLength = declaredContentLength(conn)
                    val out = ByteArrayOutputStream()
                    var readTotal = 0L
                    conn.inputStream.use { input ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            if (isCancelled()) throw CancellationException("Download cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            if (read == 0) continue
                            readTotal += read
                            if (readTotal > options.maxTextBytes) {
                                throw HttpDownloadException("Response exceeds ${options.maxTextBytes} bytes")
                            }
                            out.write(buffer, 0, read)
                        }
                    }
                    if (declaredLength != null && readTotal != declaredLength) {
                        throw HttpDownloadException("Incomplete response: $readTotal of $declaredLength bytes")
                    }
                    return out.toByteArray().toString(Charsets.UTF_8)
                } finally {
                    try { conn.disconnect() } catch (_: Throwable) {}
                }
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                onAttemptFailed(url, t)
            }
        }
        return null
    }
}
