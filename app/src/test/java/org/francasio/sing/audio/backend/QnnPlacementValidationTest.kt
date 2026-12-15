package org.francasio.sing.audio.backend

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QnnPlacementValidationTest {
    private fun varint(value: Int): ByteArray {
        var remaining = value
        val bytes = mutableListOf<Byte>()
        do {
            val next = remaining and 127
            remaining = remaining ushr 7
            bytes.add((next or if (remaining != 0) 128 else 0).toByte())
        } while (remaining != 0)
        return bytes.toByteArray()
    }

    private fun field(number: Int, value: ByteArray): ByteArray =
        varint(number * 8 + 2) + varint(value.size) + value

    private fun text(number: Int, value: String): ByteArray =
        field(number, value.toByteArray())

    private fun withTempFile(bytes: ByteArray, block: (File) -> Unit) {
        val file = File.createTempFile("onnx-graph-", ".onnx")
        try {
            file.writeBytes(bytes)
            block(file)
        } finally {
            file.delete()
        }
    }

    @Test
    fun rejectsZeroFieldNumberAndLengthPastEnd() {
        withTempFile(byteArrayOf(0)) { file ->
            try {
                QnnPlacement.readBoundaries(file)
                fail("expected malformed field number to fail")
            } catch (_: IllegalArgumentException) {
            }
        }
        // ModelProto.graph (field 7, length-delimited) declares 10 bytes but has none.
        withTempFile(varint(7 * 8 + 2) + varint(10)) { file ->
            try {
                QnnPlacement.readBoundaries(file)
                fail("expected truncated graph payload to fail")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun rejectsUnsupportedProtobufWireType() {
        // Field 1 with wire type 3 (start group) must fail closed.
        withTempFile(byteArrayOf(((1 shl 3) or 3).toByte())) { file ->
            try {
                QnnPlacement.readBoundaries(file)
                fail("expected unsupported wire type to fail")
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Test
    fun ignoresBlankGraphInputAndOutputNames() {
        val node = field(
            1,
            text(1, "") + text(2, "q") + text(3, "input_q") + text(4, "QuantizeLinear")
        )
        val graphBody = field(1, node) +
            field(11, text(1, "")) +
            field(11, text(1, "real_input")) +
            field(12, text(1, "out"))
        val model = field(7, graphBody)

        withTempFile(model) { file ->
            val boundaries = QnnPlacement.readBoundaries(file)
            assertTrue("blank input must not whitelist a boundary conversion", boundaries.isEmpty())
            assertEquals(emptyMap<String, String>(), boundaries)
        }
    }
}
