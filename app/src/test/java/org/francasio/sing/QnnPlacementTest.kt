package org.francasio.sing

import java.io.File
import org.francasio.sing.audio.backend.QnnPlacement
import org.francasio.sing.audio.backend.QnnPlacement.Kind
import org.francasio.sing.audio.backend.QnnPlacement.Kernel
import org.francasio.sing.audio.backend.QnnPlacement.Node
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class QnnPlacementTest {
    private val qnn = Kernel("qnn_partition", "QNN", "QNNExecutionProvider")
    private fun cpu(name: String, op: String) = Kernel(name, op, "CPUExecutionProvider")
    private val nodes = listOf(
        Node("input_Q", "QuantizeLinear", listOf("input", "scale", "zp"), listOf("q")),
        Node("internal_Q", "QuantizeLinear", listOf("hidden", "scale", "zp"), listOf("hidden_q")),
        Node("output_DQ", "DequantizeLinear", listOf("out_q", "scale", "zp"), listOf("output"))
    )
    private val boundary = QnnPlacement.boundaryNodes(nodes, setOf("input"), setOf("output"))

    @Test fun onlyBoundaryConversionsAreWhitelisted() {
        assertEquals(mapOf("input_Q" to "QuantizeLinear", "output_DQ" to "DequantizeLinear"), boundary)
        assertEquals(Kind.CPU_IO, QnnPlacement.classify(listOf(qnn, cpu("input_Q", "QuantizeLinear"), cpu("output_DQ", "DequantizeLinear")), boundary))
        assertEquals(Kind.MIXED, QnnPlacement.classify(listOf(qnn, cpu("internal_Q", "QuantizeLinear")), boundary))
        assertEquals(Kind.MIXED, QnnPlacement.classify(listOf(qnn, cpu("input_Q", "Conv")), boundary))
        assertEquals(Kind.MIXED, QnnPlacement.classify(listOf(qnn, cpu("Conv_0", "Conv")), boundary))
        assertEquals(Kind.MIXED, QnnPlacement.classify(listOf(qnn, cpu("unknown_DQ", "DequantizeLinear")), boundary))
        assertEquals(Kind.CPU_IO, QnnPlacement.classify(listOf(qnn, cpu("input_Q", "QuantizeLinear"), cpu("DequantizeLinear_token_1140", "DequantizeLinear")), boundary))
        assertEquals(Kind.MIXED, QnnPlacement.classify(listOf(qnn, qnn, cpu("DequantizeLinear_token_1140", "DequantizeLinear")), boundary))
    }

    @Test fun requiresObservedQnnExecution() {
        assertEquals(Kind.QNN_ONLY, QnnPlacement.classify(listOf(qnn), boundary))
        assertEquals(Kind.CPU_ONLY, QnnPlacement.classify(listOf(cpu("input_Q", "QuantizeLinear")), boundary))
        assertEquals(Kind.UNVERIFIED, QnnPlacement.classify(emptyList(), boundary))
        assertEquals(Kind.UNVERIFIED, QnnPlacement.classify(listOf(qnn, Kernel("x", "Conv", "")), boundary))
    }

    /**
     * Band-SCNet has 29 graph inputs and 29 graph outputs (STFT bin + 28 recurrent
     * states), so its QNN partition leaves one QuantizeLinear and one
     * DequantizeLinear per boundary on the CPU. All 58 are legitimate I/O
     * conversions and must classify as CPU_IO, not MIXED.
     */
    @Test fun classifiesManyBoundaryConversionsAsIo() {
        val many = (1..29).flatMap { i ->
            listOf(
                Node("input_${i}_Q", "QuantizeLinear", listOf("input_$i", "scale", "zp"), listOf("q_$i")),
                Node("output_${i}_DQ", "DequantizeLinear", listOf("out_q_$i", "scale", "zp"), listOf("output_$i"))
            )
        }
        val io = QnnPlacement.boundaryNodes(many, (1..29).map { "input_$it" }.toSet(), (1..29).map { "output_$it" }.toSet())
        assertEquals(58, io.size)
        val kernels = listOf(qnn) + many.map {
            cpu(it.name, it.op)
        }
        assertEquals(Kind.CPU_IO, QnnPlacement.classify(kernels, io))
        // A single unsupported compute node still has to be reported as mixed.
        assertEquals(Kind.MIXED, QnnPlacement.classify(kernels + cpu("n130_Conv", "Conv"), io))
    }

    @Test fun parsesOnlyKernelEvents() {
        val file = File.createTempFile("ort-profile", ".json")
        try {
            file.writeText("""[
              {"cat":"Session","name":"model_run"},
              {"cat":"Node","name":"input_Q_fence_before"},
              {"cat":"Node","name":"input_Q_kernel_time","args":{"provider":"CPUExecutionProvider","op_name":"QuantizeLinear"}},
              {"cat":"Node","name":"partition_kernel_time","args":{"provider":"QNNExecutionProvider","op_name":"QNN"}}
            ]""")
            assertEquals(Kind.CPU_IO, QnnPlacement.classify(QnnPlacement.readProfile(file), boundary))
            file.writeText("""[{"cat":"Node","name":"x_kernel_time","args":{}}]""")
            assertEquals(Kind.UNVERIFIED, QnnPlacement.classify(QnnPlacement.readProfile(file), boundary))
        } finally { file.delete() }
    }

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
    private fun field(number: Int, value: ByteArray) = varint(number * 8 + 2) + varint(value.size) + value
    private fun text(number: Int, value: String) = field(number, value.toByteArray())
    private fun graph(duplicate: Boolean = false): ByteArray {
        val nodeBytes = nodes.map { node ->
            field(1, node.inputs.fold(byteArrayOf()) { bytes, input -> bytes + text(1, input) } +
                node.outputs.fold(byteArrayOf()) { bytes, output -> bytes + text(2, output) } + text(3, node.name) + text(4, node.op))
        }
        return field(7, nodeBytes.fold(byteArrayOf()) { bytes, node -> bytes + node } +
            (if (duplicate) nodeBytes[0] else byteArrayOf()) +
            field(5, ByteArray(200_000)) + // skipped TensorProto payload
            field(11, text(1, "input")) + field(12, text(1, "output")))
    }

    @Test fun readsConnectivityWithoutTensorPayloadsAndRejectsDuplicateNames() {
        val file = File.createTempFile("onnx-graph", ".onnx")
        try {
            file.writeBytes(graph())
            assertEquals(boundary, QnnPlacement.readBoundaries(file))
            file.writeBytes(graph(duplicate = true))
            assertFalse(QnnPlacement.readBoundaries(file).containsKey("input_Q"))
        } finally { file.delete() }
    }

    @Test(expected = IllegalArgumentException::class) fun rejectsTruncatedGraph() {
        val file = File.createTempFile("onnx-truncated", ".onnx")
        try {
            file.writeBytes(graph().dropLast(1).toByteArray())
            QnnPlacement.readBoundaries(file)
        } finally { file.delete() }
    }
}
