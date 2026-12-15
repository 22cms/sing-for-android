package org.francasio.sing.audio.backend

import android.annotation.SuppressLint
import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Half
import android.util.Log
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import org.francasio.sing.audio.BandscnetDsp
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.util.ModelLoader

@SuppressLint("HalfFloat")
class OnnxInferenceBackend(
    val env: OrtEnvironment,
    val session: OrtSession,
    override val providerName: String,
    override val shortProviderName: String,
    override val modelInfo: ModelLoader.ModelInfo
) : InferenceBackend {

    companion object {
        private const val TAG = "AppleSing_ONNX"
    }

    override val numBins: Int = if (modelInfo.isTimeDomain || modelInfo.isBandScnet) {
        modelInfo.numBins
    } else {
        val inInfo = session.inputInfo.values.firstOrNull()?.info as? ai.onnxruntime.TensorInfo
        val inShape = inInfo?.shape
        if (inShape != null && inShape.size >= 4 && inShape[2] > 0) {
            inShape[2].toInt()
        } else {
            modelInfo.numBins
        }
    }

    // Determine tensor types dynamically from session
    private val isInputFp16: Boolean = run {
        val inInfo = session.inputInfo.values.firstOrNull()?.info as? ai.onnxruntime.TensorInfo
        inInfo?.type == OnnxJavaType.FLOAT16
    }
    private val isOutputFp16: Boolean = run {
        val outInfo = session.outputInfo.values.firstOrNull()?.info as? ai.onnxruntime.TensorInfo
        outInfo?.type == OnnxJavaType.FLOAT16
    }

    // STFT fields
    private val isVr = modelInfo.isVr3Band
    private val stftChannels = if (isVr) 2 else 4
    private val stftFrames = if (isVr) (if (modelInfo.numFrames > 256) modelInfo.numFrames else 512) else StftEngine.N_FRAMES
    private val vrNumBins = if (isVr && numBins <= 0) 769 else numBins
    private val floatCount = 1 * stftChannels * vrNumBins * stftFrames
    private val stftShape = longArrayOf(1, stftChannels.toLong(), vrNumBins.toLong(), stftFrames.toLong())
    private val stftShortBufferIn: ShortBuffer? = if (isInputFp16) {
        ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
    } else null

    // Time-domain fields
    private val inputNames: List<String>
    private val outputNames: List<String>
    private val isAudioInFp16: Boolean
    private val isAudioOutFp16: Boolean
    private val audioShape = longArrayOf(2, 1, 1, modelInfo.blockSize.toLong())
    private val inAudioFloatBuffer: FloatBuffer?
    private val inAudioShortBuffer: ShortBuffer?

    private val numStates: Int
    private val stateBuffersA: Array<Buffer>?
    private val stateBuffersB: Array<Buffer>?
    private var stateTensorsA: Array<OnnxTensor>? = null
    private var stateTensorsB: Array<OnnxTensor>? = null
    private var pingPong = 0

    // Band-SCNet streaming state: 1 audio tensor + 28 recurrent states.
    private val isBandscnet = modelInfo.isBandScnet
    private val bandscnetInSize = BandscnetDsp.INPUT_SIZE
    private val bandscnetOutSize = BandscnetDsp.OUTPUT_SIZE
    private var bandscnetMainIn: FloatBuffer? = null
    private var bandscnetMainTensor: OnnxTensor? = null
    private var bandscnetMainInName: String = ""
    private var bandscnetMainOutName: String = ""
    private var bandscnetStateInNames: List<String> = emptyList()
    private var bandscnetStateOutNames: List<String> = emptyList()
    private var bandscnetStateBuffersA: Array<FloatBuffer>? = null
    private var bandscnetStateBuffersB: Array<FloatBuffer>? = null
    private var bandscnetStateTensorsA: Array<OnnxTensor>? = null
    private var bandscnetStateTensorsB: Array<OnnxTensor>? = null
    private var bandscnetPingPong = 0
    private var closed = false

    init {
        if (modelInfo.isTimeDomain) {
            val audioInName: String
            val audioOutName: String
            val stateInNamesList: List<String>
            val stateOutNamesList: List<String>
            val mainInFloats: Int

                audioInName = session.inputNames.find { it == "audio" || !it.contains("in_state") } ?: session.inputNames.first()
                audioOutName = session.outputNames.find { it == "audio_out" || !it.contains("out_state") } ?: session.outputNames.first()
                stateInNamesList = session.inputNames.filter { it != audioInName && it.contains("in_state") }.sorted()
                stateOutNamesList = stateInNamesList.map { it.replace("__in_state", "__out_state") }
                mainInFloats = 2 * 1 * 1 * modelInfo.blockSize

            inputNames = listOf(audioInName) + stateInNamesList
            outputNames = listOf(audioOutName) + stateOutNamesList

            val inAudioInfo = session.inputInfo[audioInName]?.info as? ai.onnxruntime.TensorInfo
            isAudioInFp16 = inAudioInfo?.type == OnnxJavaType.FLOAT16
            val outAudioInfo = session.outputInfo[audioOutName]?.info as? ai.onnxruntime.TensorInfo
            isAudioOutFp16 = outAudioInfo?.type == OnnxJavaType.FLOAT16

            if (isAudioInFp16) {
                inAudioShortBuffer = ByteBuffer.allocateDirect(mainInFloats * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
                inAudioFloatBuffer = null
            } else {
                inAudioFloatBuffer = ByteBuffer.allocateDirect(mainInFloats * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                inAudioShortBuffer = null
            }

            numStates = stateInNamesList.size
            Log.i(TAG, "Configuring Time-Domain ONNX model: audioIn=$audioInName (fp16=$isAudioInFp16), audioOut=$audioOutName (fp16=$isAudioOutFp16), numStates=$numStates")

            if (numStates > 0) {
                val shapes = Array(numStates) { i ->
                    val info = session.inputInfo[stateInNamesList[i]]?.info as? ai.onnxruntime.TensorInfo
                    info?.shape ?: longArrayOf()
                }
                val types = Array(numStates) { i ->
                    val info = session.inputInfo[stateInNamesList[i]]?.info as? ai.onnxruntime.TensorInfo
                    info?.type ?: OnnxJavaType.FLOAT16
                }

                val buffersA: Array<Buffer> = Array(numStates) { i ->
                    val elemCount = shapes[i].fold(1L) { acc, d -> acc * if (d > 0) d else 1L }.toInt()
                    val byteCount = elemCount * if (types[i] == OnnxJavaType.FLOAT16) 2 else 4
                    val bb = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
                    (if (types[i] == OnnxJavaType.FLOAT16) bb.asShortBuffer() else bb.asFloatBuffer()) as Buffer
                }
                val buffersB: Array<Buffer> = Array(numStates) { i ->
                    val elemCount = shapes[i].fold(1L) { acc, d -> acc * if (d > 0) d else 1L }.toInt()
                    val byteCount = elemCount * if (types[i] == OnnxJavaType.FLOAT16) 2 else 4
                    val bb = ByteBuffer.allocateDirect(byteCount).order(ByteOrder.nativeOrder())
                    (if (types[i] == OnnxJavaType.FLOAT16) bb.asShortBuffer() else bb.asFloatBuffer()) as Buffer
                }
                stateBuffersA = buffersA
                stateBuffersB = buffersB

                val tensorsA = ArrayList<OnnxTensor>(numStates)
                val tensorsB = ArrayList<OnnxTensor>(numStates)
                try {
                    for (i in 0 until numStates) {
                        tensorsA.add(when (val b = buffersA[i]) {
                            is ShortBuffer -> OnnxTensor.createTensor(env, b, shapes[i], OnnxJavaType.FLOAT16)
                            is FloatBuffer -> OnnxTensor.createTensor(env, b, shapes[i])
                            else -> throw IllegalStateException("Unsupported buffer type")
                        })
                    }
                    for (i in 0 until numStates) {
                        tensorsB.add(when (val b = buffersB[i]) {
                            is ShortBuffer -> OnnxTensor.createTensor(env, b, shapes[i], OnnxJavaType.FLOAT16)
                            is FloatBuffer -> OnnxTensor.createTensor(env, b, shapes[i])
                            else -> throw IllegalStateException("Unsupported buffer type")
                        })
                    }
                } catch (t: Throwable) {
                    closeTensors(tensorsA)
                    closeTensors(tensorsB)
                    throw t
                }
                stateTensorsA = tensorsA.toTypedArray()
                stateTensorsB = tensorsB.toTypedArray()
            } else {
                stateBuffersA = null
                stateBuffersB = null
                stateTensorsA = null
                stateTensorsB = null
            }
        } else {
            inputNames = emptyList()
            outputNames = emptyList()
            isAudioInFp16 = false
            isAudioOutFp16 = false
            inAudioFloatBuffer = null
            inAudioShortBuffer = null
            numStates = 0
            stateBuffersA = null
            stateBuffersB = null
            stateTensorsA = null
            stateTensorsB = null
            Log.i(TAG, "Configured STFT ONNX model: numBins=$numBins, isInputFp16=$isInputFp16, isOutputFp16=$isOutputFp16")
            if (isBandscnet) {
                try {
                    initBandscnet()
                } catch (t: Throwable) {
                    closeOwnedTensors()
                    throw t
                }
            }
        }
    }

    /**
     * Binds the 29 Band-SCNet tensors. Input/output **position** decides the pairing,
     * so `input_2` must never sort before `input_10`; the numeric suffix is parsed.
     */
    private fun initBandscnet() {
        val inputs = session.inputNames.toList()
        val outputs = session.outputNames.toList()
        require(inputs.size == 29 && outputs.size == 29) {
            "Band-SCNet needs 29 inputs and 29 outputs, got ${inputs.size}/${outputs.size}"
        }
        val mainIn = inputs.first()
        val mainInInfo = session.inputInfo[mainIn]?.info as? ai.onnxruntime.TensorInfo
            ?: throw IllegalStateException("Missing input info for $mainIn")
        val mainShape = mainInInfo.shape
        require(mainShape.fold(1L) { a, d -> a * d } == bandscnetInSize.toLong()) {
            "Band-SCNet input $mainIn has shape ${mainShape.joinToString(",")}, expected $bandscnetInSize values"
        }
        val mainOut = outputs.first()
        val mainOutInfo = session.outputInfo[mainOut]?.info as? ai.onnxruntime.TensorInfo
            ?: throw IllegalStateException("Missing output info for $mainOut")
        require(mainOutInfo.shape.fold(1L) { a, d -> a * d } == bandscnetOutSize.toLong()) {
            "Band-SCNet output $mainOut has shape ${mainOutInfo.shape.joinToString(",")}, expected $bandscnetOutSize values"
        }

        val stateIn = inputs.drop(1)
            .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE }
        val stateOut = outputs.drop(1)
            .sortedBy { it.substringAfterLast('_').toIntOrNull() ?: Int.MAX_VALUE }
        require(stateIn.size == 28 && stateOut.size == 28) { "Expected 28 recurrent states" }

        val shapes = Array(28) { s ->
            (session.inputInfo[stateIn[s]]?.info as? ai.onnxruntime.TensorInfo)?.shape
                ?: throw IllegalStateException("Missing state shape for ${stateIn[s]}")
        }
        val counts = IntArray(28) { s -> shapes[s].fold(1L) { a, d -> a * d }.toInt() }

        bandscnetMainInName = mainIn
        bandscnetMainOutName = mainOut
        bandscnetStateInNames = stateIn
        bandscnetStateOutNames = stateOut

        val mainBuffer = ByteBuffer.allocateDirect(bandscnetInSize * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        bandscnetMainIn = mainBuffer
        bandscnetMainTensor = OnnxTensor.createTensor(env, mainBuffer, mainShape)

        fun makeBuffers() = Array(28) { s ->
            ByteBuffer.allocateDirect(counts[s] * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
        }
        fun makeTensors(buffers: Array<FloatBuffer>): Array<OnnxTensor> {
            val created = ArrayList<OnnxTensor>(28)
            try {
                for (s in 0 until 28) {
                    created.add(OnnxTensor.createTensor(env, buffers[s], shapes[s]))
                }
                return created.toTypedArray()
            } catch (t: Throwable) {
                closeTensors(created)
                throw t
            }
        }

        bandscnetStateBuffersA = makeBuffers()
        bandscnetStateBuffersB = makeBuffers()
        bandscnetStateTensorsA = makeTensors(bandscnetStateBuffersA!!)
        bandscnetStateTensorsB = makeTensors(bandscnetStateBuffersB!!)
        Log.i(
            TAG,
            "Configured Band-SCNet: main $mainIn $mainShape -> $mainOut ${mainOutInfo.shape.joinToString(",")}, " +
                "28 states, ${counts.sum() * 4} bytes"
        )
    }

    @Synchronized
    override fun runBandscnet(spectralIn: FloatArray, spectralOut: FloatArray) {
        check(!closed) { "ONNX engine closed" }
        val main = bandscnetMainIn ?: throw IllegalStateException("Band-SCNet backend not initialised")
        val mainTensor = bandscnetMainTensor ?: throw IllegalStateException("Band-SCNet input tensor missing")
        require(spectralIn.size >= bandscnetInSize) { "Input tensor too small" }
        require(spectralOut.size >= bandscnetOutSize) { "Output tensor too small" }

        main.clear()
        main.put(spectralIn, 0, bandscnetInSize)
        main.rewind()

        val useA = bandscnetPingPong == 0
        val inTensors = (if (useA) bandscnetStateTensorsA else bandscnetStateTensorsB)!!
        val outBuffers = (if (useA) bandscnetStateBuffersB else bandscnetStateBuffersA)!!

        val inputMap = HashMap<String, OnnxTensor>(29)
        inputMap[bandscnetMainInName] = mainTensor
        for (s in inTensors.indices) inputMap[bandscnetStateInNames[s]] = inTensors[s]

        val result = session.run(inputMap)
        try {
            val outTensor = result.get(bandscnetMainOutName).orElseThrow {
                IllegalStateException("Band-SCNet output ${bandscnetMainOutName} missing")
            } as OnnxTensor
            val fb = outTensor.floatBuffer
            fb.rewind()
            fb.get(spectralOut, 0, bandscnetOutSize)

            for (s in outBuffers.indices) {
                val outState = result.get(bandscnetStateOutNames[s]).orElseThrow {
                    IllegalStateException("Band-SCNet state ${bandscnetStateOutNames[s]} missing")
                } as OnnxTensor
                val src = outState.floatBuffer
                src.rewind()
                val dst = outBuffers[s]
                dst.clear()
                dst.put(src)
                dst.rewind()
            }
        } finally {
            result.close()
        }
        bandscnetPingPong = 1 - bandscnetPingPong
    }

    @Synchronized
    override fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        check(!closed) { "ONNX engine closed" }
        val inputName = session.inputNames.firstOrNull() ?: "input"
        val inputTensor = if (isInputFp16) {
            val sb = stftShortBufferIn ?: ByteBuffer.allocateDirect(floatCount * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
            sb.rewind()
            for (i in 0 until floatCount) {
                sb.put(i, Half.toHalf(stftInput[i]))
            }
            sb.rewind()
            OnnxTensor.createTensor(env, sb, stftShape, OnnxJavaType.FLOAT16)
        } else {
            OnnxTensor.createTensor(env, FloatBuffer.wrap(stftInput, 0, floatCount), stftShape)
        }

        try {
            val result = session.run(mapOf(inputName to inputTensor))
            try {
                val outputTensor = result.get(0) as OnnxTensor
                val outFloatCount = if (isVr) {
                    val roiFrames = if (stftFrames > 256) stftFrames - 256 else 256
                    1 * 2 * vrNumBins * roiFrames
                } else {
                    floatCount
                }
                if (isOutputFp16) {
                    val sb = outputTensor.shortBuffer
                    sb.rewind()
                    for (i in 0 until outFloatCount) {
                        vocalOutput[i] = Half.toFloat(sb.get(i))
                    }
                } else {
                    val fb = outputTensor.floatBuffer
                    fb.rewind()
                    fb.get(vocalOutput, 0, outFloatCount)
                }
            } finally {
                result.close()
            }
        } finally {
            inputTensor.close()
        }
    }

    @Synchronized
    override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        check(!closed) { "ONNX engine closed" }
        val blockSize = modelInfo.blockSize
        val toCopy = minOf(frameCount, blockSize)

        val audioTensor = if (isAudioInFp16) {
            val inSb = inAudioShortBuffer ?: throw IllegalStateException("inAudioShortBuffer is null")
            inSb.rewind()
            for (i in 0 until toCopy) {
                inSb.put(i, Half.toHalf(inPcm[i * 2]))
                inSb.put(blockSize + i, Half.toHalf(inPcm[i * 2 + 1]))
            }
            for (i in toCopy until blockSize) {
                inSb.put(i, 0.toShort())
                inSb.put(blockSize + i, 0.toShort())
            }
            inSb.rewind()
            OnnxTensor.createTensor(env, inSb, audioShape, OnnxJavaType.FLOAT16)
        } else {
            val inFb = inAudioFloatBuffer ?: throw IllegalStateException("inAudioFloatBuffer is null")
            inFb.rewind()
            for (i in 0 until toCopy) {
                inFb.put(i, inPcm[i * 2])
                inFb.put(blockSize + i, inPcm[i * 2 + 1])
            }
            for (i in toCopy until blockSize) {
                inFb.put(i, 0.0f)
                inFb.put(blockSize + i, 0.0f)
            }
            inFb.rewind()
            OnnxTensor.createTensor(env, inFb, audioShape)
        }

        val inTensors = if (pingPong == 0) stateTensorsA else stateTensorsB
        val outBuffers = if (pingPong == 0) stateBuffersB else stateBuffersA

        val inputMap = HashMap<String, OnnxTensor>(1 + numStates)
        inputMap[inputNames[0]] = audioTensor

        if (numStates > 0 && inTensors != null) {
            for (i in 0 until numStates) {
                inputMap[inputNames[i + 1]] = inTensors[i]
            }
        }

        try {
            val result = session.run(inputMap)
            try {
                // Audio output
                val outAudioOpt = result.get(outputNames[0])
                val outAudioTensor = if (outAudioOpt.isPresent) outAudioOpt.get() as OnnxTensor else result.get(0) as OnnxTensor
                if (isAudioOutFp16) {
                    val outSb = outAudioTensor.shortBuffer
                    outSb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = Half.toFloat(outSb.get(i))
                        outPcm[i * 2 + 1] = Half.toFloat(outSb.get(blockSize + i))
                    }
                } else {
                    val outFb = outAudioTensor.floatBuffer
                    outFb.rewind()
                    for (i in 0 until toCopy) {
                        outPcm[i * 2] = outFb.get(i)
                        outPcm[i * 2 + 1] = outFb.get(blockSize + i)
                    }
                }

                // Update recurrent states in outBuffers
                if (numStates > 0 && outBuffers != null) {
                    for (i in 0 until numStates) {
                        val outName = outputNames[i + 1]
                        val outOpt = result.get(outName)
                        val outTensor = if (outOpt.isPresent) outOpt.get() as OnnxTensor else result.get(i + 1) as OnnxTensor
                        when (val dest = outBuffers[i]) {
                            is ShortBuffer -> {
                                dest.clear()
                                val src = outTensor.shortBuffer
                                src.rewind()
                                dest.put(src)
                                dest.rewind()
                            }
                            is FloatBuffer -> {
                                dest.clear()
                                val src = outTensor.floatBuffer
                                src.rewind()
                                dest.put(src)
                                dest.rewind()
                            }
                        }
                    }
                    pingPong = 1 - pingPong
                }
            } finally {
                result.close()
            }
        } finally {
            audioTensor.close()
        }
    }


    @Synchronized
    override fun resetStates() {
        if (closed) return
        if (numStates > 0 && stateBuffersA != null && stateBuffersB != null) {
            for (i in 0 until numStates) {
                when (val b = stateBuffersA[i]) {
                    is ShortBuffer -> {
                        b.clear()
                        while (b.hasRemaining()) b.put(0.toShort())
                        b.rewind()
                    }
                    is FloatBuffer -> {
                        b.clear()
                        while (b.hasRemaining()) b.put(0.0f)
                        b.rewind()
                    }
                }
                when (val b = stateBuffersB[i]) {
                    is ShortBuffer -> {
                        b.clear()
                        while (b.hasRemaining()) b.put(0.toShort())
                        b.rewind()
                    }
                    is FloatBuffer -> {
                        b.clear()
                        while (b.hasRemaining()) b.put(0.0f)
                        b.rewind()
                    }
                }
            }
            pingPong = 0
            Log.i(TAG, "Reset all $numStates ONNX states to zero")
        }
        val bandscnetA = bandscnetStateBuffersA
        val bandscnetB = bandscnetStateBuffersB
        if (bandscnetA != null && bandscnetB != null) {
            for (buffer in bandscnetA) zeroBuffer(buffer)
            for (buffer in bandscnetB) zeroBuffer(buffer)
            bandscnetPingPong = 0
        }
    }

    private fun zeroBuffer(buffer: FloatBuffer) {
        buffer.clear()
        while (buffer.hasRemaining()) buffer.put(0.0f)
        buffer.rewind()
    }

    private fun closeTensors(tensors: Iterable<OnnxTensor>) {
        for (tensor in tensors) {
            try { tensor.close() } catch (_: Throwable) {}
        }
    }

    private fun closeTensors(tensors: Array<OnnxTensor>) = closeTensors(tensors.asIterable())

    private fun closeOwnedTensors() {
        stateTensorsA?.let { closeTensors(it) }
        stateTensorsB?.let { closeTensors(it) }
        bandscnetStateTensorsA?.let { closeTensors(it) }
        bandscnetStateTensorsB?.let { closeTensors(it) }
        try { bandscnetMainTensor?.close() } catch (_: Throwable) {}
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        closeOwnedTensors()
        // Free the native ORT session (model weights + memory arenas). All run/reset
        // methods are synchronized on this instance, so close() waits for an in-flight
        // inference to return instead of relying on a delay in ModelLoader.
        try {
            session.close()
        } catch (_: Throwable) {}
    }
}
