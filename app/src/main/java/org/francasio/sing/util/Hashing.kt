package org.francasio.sing.util

import java.security.MessageDigest

/** Shared SHA-256 helpers for cache and integrity keys. */
internal object Hashing {
    fun sha256Hex(input: String): String = sha256Hex(input.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
