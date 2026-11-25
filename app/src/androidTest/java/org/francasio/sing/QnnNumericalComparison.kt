package org.francasio.sing

import android.content.Context
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.francasio.sing.audio.backend.OnnxBackendFactory
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ModelLoader
import org.json.JSONArray
import org.json.JSONObject

/** Opt-in on-device experiment. Never changes selected-model settings or the live catalog. */
internal object QnnNumericalComparison {
    fun run(context: Context) {
        val directory = File(context.filesDir, "qnn_numerical")
        val request = JSONObject(File(directory, "request.json").readText())
        val models = ModelLoader.parseModelsJson(File(directory, "catalog.json").readText()).second
        val results = JSONArray()
        val cases = request.getJSONArray("cases")
        for (index in 0 until cases.length()) {
            val case = cases.getJSONObject(index)
            val label = case.getString("label")
            require(label.matches(Regex("[a-zA-Z0-9_-]+")))
            val info = models.single { it.id == case.getString("model_id") }
            val filename = case.getString("model_file")
            require(filename == File(filename).name)
            val model = File(directory, filename)
            val count = 4 * info.numBins * info.numFrames
            val strict = case.getBoolean("strict")
            val target = case.optString("target", SingSettings.TARGET_NPU)
            require(target == SingSettings.TARGET_NPU || target == SingSettings.TARGET_CPU)
            OnnxBackendFactory.qnnDebug = if (strict) 256 else 0
            Log.i("SingQnnNumerical", "Starting $label (strict=$strict)")
            val backend = OnnxBackendFactory.createBackend(
                context, model, 4, target, info, context.applicationInfo.sourceDir
            )
            try {
                val expectedProvider = if (target == SingSettings.TARGET_CPU) backend.shortProviderName.contains("CPU")
                      else if (strict) backend.shortProviderName == "QNN (Hexagon HTP NPU)"
                      else backend.shortProviderName.startsWith("QNN HTP+CPU") ||
                          backend.shortProviderName == "QNN (HTP, CPU I/O conversion)"
                if (!expectedProvider && case.optBoolean("allow_unsupported", false)) {
                    results.put(JSONObject().put("label", label).put("strict", strict)
                        .put("provider", backend.shortProviderName).put("unsupported", true))
                    File(directory, "results.json").writeText(JSONObject().put("cases", results).toString(2))
                    Log.w("SingQnnNumerical", "Unsupported diagnostic case $label: ${backend.shortProviderName}")
                    continue
                }
                check(expectedProvider) {
                    "Unexpected execution provider for $label: ${backend.shortProviderName}"
                }
                val inputs = case.getJSONArray("inputs")
                val outputs = JSONArray()
                // Repeat the first real input at the end to measure same-session repeatability.
                val passes = inputs.length() + if (case.optBoolean("repeat_first", true)) 1 else 0
                for (pass in 0 until passes) {
                    val inputIndex = pass % inputs.length()
                    val inputFile = inputs.getString(inputIndex)
                    require(inputFile == File(inputFile).name)
                    val bytes = File(directory, inputFile).readBytes()
                    val inputCount = if (case.optBoolean("capture_intermediates", false)) {
                        val onnx = backend as org.francasio.sing.audio.backend.OnnxInferenceBackend
                        val shape = (onnx.session.inputInfo.values.single().info as ai.onnxruntime.TensorInfo).shape
                        val size = shape.fold(1L) { size, dim -> size * (if (dim <= 0) 1 else dim) }
                        require(size in 1..33_554_432L)
                        size.toInt()
                    } else count
                    require(bytes.size == inputCount * 4)
                    val input = FloatArray(inputCount)
                    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(input)
                    if (case.optBoolean("capture_intermediates", false)) {
                        val onnx = backend as org.francasio.sing.audio.backend.OnnxInferenceBackend
                        val info = onnx.session.inputInfo.values.single().info as ai.onnxruntime.TensorInfo
                        val shape = info.shape.clone().also { if (it[0] <= 0) it[0] = 1 }
                        ai.onnxruntime.OnnxTensor.createTensor(onnx.env, java.nio.FloatBuffer.wrap(input), shape).use { tensor ->
                            onnx.session.run(mapOf(onnx.session.inputNames.single() to tensor)).use { result ->
                                for ((outputIndex, name) in onnx.session.outputNames.withIndex()) {
                                    val value = result.get(name).get() as ai.onnxruntime.OnnxTensor
                                    check(value.info.type == ai.onnxruntime.OnnxJavaType.FLOAT)
                                    val floats = value.floatBuffer
                                    val values = FloatArray(floats.remaining()).also { floats.get(it) }
                                    check(values.all { it.isFinite() })
                                    val outputName = "${label}_${pass}_${outputIndex}.f32"
                                    val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                                    buffer.asFloatBuffer().put(values)
                                    File(directory, outputName).writeBytes(buffer.array())
                                    outputs.put(JSONObject().put("file", outputName).put("input", inputFile)
                                        .put("tensor", name).put("shape", JSONArray(value.info.shape.toList()))
                                        .put("repeat", pass == inputs.length()))
                                }
                            }
                        }
                        continue
                    }
                    val output = FloatArray(count)
                    backend.run(input, output)
                    check(output.all { it.isFinite() }) { "Nonfinite output: $label pass $pass" }
                    val name = "${label}_${pass}.f32"
                    val buffer = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
                    buffer.asFloatBuffer().put(output)
                    File(directory, name).outputStream().use { it.write(buffer.array()) }
                    outputs.put(JSONObject().put("file", name).put("input", inputFile).put("repeat", pass == inputs.length()))
                }
                results.put(JSONObject().put("label", label).put("strict", strict)
                    .put("target", target).put("precision", info.precision)
                    .put("provider", backend.shortProviderName).put("outputs", outputs))
                File(directory, "results.json").writeText(JSONObject().put("cases", results).toString(2))
                Log.i("SingQnnNumerical", "Completed $label: ${backend.shortProviderName}")
            } finally {
                backend.close()
                OnnxBackendFactory.qnnDebug = 0
            }
        }
    }
}
