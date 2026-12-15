package org.francasio.sing.audio.backend

import java.io.File
import java.io.RandomAccessFile
import org.json.JSONArray

/** Classifies observed execution, never treating arbitrary Q/DQ nodes as graph I/O. */
internal object QnnPlacement {
    data class Node(val name: String, val op: String, val inputs: List<String>, val outputs: List<String>)
    data class Kernel(val name: String, val op: String, val provider: String)
    enum class Kind { QNN_ONLY, CPU_IO, MIXED, CPU_ONLY, UNVERIFIED }

    fun boundaryNodes(nodes: List<Node>, inputs: Set<String>, outputs: Set<String>): Map<String, String> =
        nodes.filter { node ->
            node.name.isNotEmpty() && (
                (node.op == "QuantizeLinear" && node.inputs.firstOrNull() in inputs) ||
                    (node.op == "DequantizeLinear" && node.outputs.any { it in outputs })
                )
        }.associate { it.name to it.op }

    private val synthesizedOutputDqRegex = Regex("DequantizeLinear_token_\\d+")
    private val supportedProviders = setOf("QNNExecutionProvider", "CPUExecutionProvider")

    fun classify(kernels: List<Kernel>, boundaries: Map<String, String>): Kind {
        if (kernels.isEmpty() || kernels.any { it.provider !in supportedProviders }) {
            return Kind.UNVERIFIED
        }
        val qnnCount = kernels.count { it.provider == "QNNExecutionProvider" }
        if (qnnCount == 0) return Kind.CPU_ONLY
        val cpu = kernels.filter { it.provider == "CPUExecutionProvider" }
        if (cpu.isEmpty()) return Kind.QNN_ONLY
        val hasOutputDqBoundary = boundaries.values.contains("DequantizeLinear")
        val allBoundaryIo = cpu.all {
            boundaries[it.name] == it.op ||
                (qnnCount == 1 && hasOutputDqBoundary && it.op == "DequantizeLinear" && synthesizedOutputDqRegex.matches(it.name))
        }
        return if (allBoundaryIo) Kind.CPU_IO else Kind.MIXED
    }

    fun readProfile(file: File): List<Kernel> {
        val events = JSONArray(file.readText())
        return buildList {
            for (i in 0 until events.length()) {
                val event = events.getJSONObject(i)
                if (event.optString("cat") != "Node" || !event.optString("name").endsWith("_kernel_time")) continue
                val args = event.optJSONObject("args")
                add(Kernel(event.getString("name").removeSuffix("_kernel_time"),
                    args?.optString("op_name") ?: "", args?.optString("provider") ?: ""))
            }
        }
    }

    /** Read only ONNX graph connectivity. Skip tensor payloads without loading weights into RAM.
     * ModelProto.graph=7; GraphProto.node/input/output=1/11/12; NodeProto input/output/name/op=1/2/3/4.
     * This is not an ONNX execution parser. Malformed/unsupported wire data fails closed.
     */
    fun readBoundaries(file: File): Map<String, String> = RandomAccessFile(file, "r").use { input ->
        val nodes = mutableListOf<Node>()
        val inputs = mutableSetOf<String>()
        val outputs = mutableSetOf<String>()
        fun varint(): Long {
            var value = 0L
            for (shift in 0..63 step 7) {
                val byte = input.readUnsignedByte()
                require(shift < 63 || byte <= 1) { "Invalid protobuf varint" }
                value = value or ((byte and 127).toLong() shl shift)
                if (byte and 128 == 0) return value
            }
            error("Invalid protobuf varint")
        }
        fun fields(end: Long, consume: (Int, Long) -> Unit) {
            require(end >= input.filePointer) { "Invalid protobuf field boundary" }
            while (input.filePointer < end) {
                val key = varint()
                val fieldNumber = key ushr 3
                require(fieldNumber in 1L..0x1FFF_FFFFL) { "Invalid protobuf field number" }
                when ((key and 7).toInt()) {
                    0 -> varint()
                    1 -> { require(end - input.filePointer >= 8); input.seek(input.filePointer + 8) }
                    5 -> { require(end - input.filePointer >= 4); input.seek(input.filePointer + 4) }
                    2 -> {
                        val size = varint()
                        require(size >= 0 && size <= end - input.filePointer) { "Invalid protobuf length" }
                        val next = input.filePointer + size
                        consume(fieldNumber.toInt(), next)
                        require(input.filePointer <= next)
                        input.seek(next)
                    }
                    else -> error("Unsupported protobuf wire type")
                }
            }
            require(input.filePointer == end)
        }
        fun text(end: Long): String {
            val length = end - input.filePointer
            require(length in 0..1_048_576)
            return ByteArray(length.toInt()).also { input.readFully(it) }.toString(Charsets.UTF_8)
        }
        var foundGraph = false
        fields(input.length()) { field, end ->
            if (field == 7) {
                require(!foundGraph)
                foundGraph = true
                fields(end) { graphField, graphEnd ->
                    when (graphField) {
                        1 -> {
                            var name = ""
                            var op = ""
                            val ins = mutableListOf<String>()
                            val outs = mutableListOf<String>()
                            fields(graphEnd) { nodeField, nodeEnd ->
                                when (nodeField) {
                                    1 -> ins.add(text(nodeEnd))
                                    2 -> outs.add(text(nodeEnd))
                                    3 -> name = text(nodeEnd)
                                    4 -> op = text(nodeEnd)
                                }
                            }
                            nodes.add(Node(name, op, ins, outs))
                        }
                        11, 12 -> fields(graphEnd) { infoField, infoEnd ->
                            if (infoField == 1) {
                                val name = text(infoEnd)
                                if (name.isNotEmpty()) {
                                    (if (graphField == 11) inputs else outputs).add(name)
                                }
                            }
                        }
                    }
                }
            }
        }
        require(foundGraph && inputs.isNotEmpty() && outputs.isNotEmpty())
        // Duplicate names are ambiguous: never whitelist them.
        val nameCounts = HashMap<String, Int>()
        for (node in nodes) nameCounts[node.name] = (nameCounts[node.name] ?: 0) + 1
        val uniqueNodes = nodes.filter { nameCounts[it.name] == 1 }
        boundaryNodes(uniqueNodes, inputs, outputs)
    }
}
