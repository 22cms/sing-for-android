package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Test

class HashingTest {
    @Test
    fun sha256HexMatchesKnownVectors() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Hashing.sha256Hex("abc")
        )
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Hashing.sha256Hex("")
        )
        assertEquals(
            "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
            Hashing.sha256Hex("test".toByteArray(Charsets.UTF_8))
        )
    }
}
