package org.francasio.sing.audio

import android.content.Context
import android.os.Handler
import android.util.Log
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ModelLoader
import org.francasio.sing.util.NativeLibDownloader
import org.francasio.sing.util.ReflectionUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.Executors

/**
 * MIME/codec eligibility for Apple Music Sing input.
 * Matching is exact canonical MIME or codec-id-prefix based, never an arbitrary substring.
 */
internal object AudioFormatPolicy {
    private val EXACT_MIMES = setOf(
        "audio/mp4a-latm",
        "audio/aac",
        "audio/aac-adts",
        "audio/aac-latm",
        "audio/he-aac",
        "audio/aac-he",
        "audio/alac",
        "audio/x-alac",
        "alac",
        "aac",
        "mp4a"
    )
    private val CODEC_ID_PREFIXES = setOf("mp4a", "aac", "alac")
    private val REJECTED_TOKENS = listOf("ac3", "ac-3", "ec-3", "joc")

    fun isAllowedMime(mimeType: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        val mime = mimeType.substringBefore(';').trim().lowercase()
        if (mime.isEmpty()) return false
        // Encoded surround/Atmos formats must never be routed through Sing.
        if (REJECTED_TOKENS.any { mime.contains(it) }) return false
        if (mime in EXACT_MIMES) return true
        // Bare codec-id strings such as "mp4a.40.2" from DASH/HLS metadata.
        val codec = mime.substringBefore('.')
        return '.' in mime && codec in CODEC_ID_PREFIXES
    }
}

/** PCM buffer framing helpers shared by the real-time input path and JVM tests. */
internal object PcmFraming {
    fun frameSize(channelCount: Int, bytesPerSample: Int): Int =
        if (channelCount > 0 && bytesPerSample > 0) channelCount * bytesPerSample else 0

    fun hasWholeFrames(remainingBytes: Int, channelCount: Int, bytesPerSample: Int): Boolean {
        val frameSize = frameSize(channelCount, bytesPerSample)
        return remainingBytes > 0 && frameSize > 0 && remainingBytes % frameSize == 0
    }
}

/**
 * Real-time Vocal Attenuation Engine for Apple Music Sing.
 * Operates directly on ExoPlayer's VocalsAudioProcessor pipeline.
 * Fully supports Standard AAC, Apple Lossless (ALAC), Hi-Res Lossless (44.1, 48, 96, 192 kHz),
 * 16-bit, 24-bit, and 32-bit float/integer PCM encodings.
 */
class SingAudioProcessor(
    private val context: Context,
    private val moduleApkPath: String,
    private val managerInfo: String? = null,
    private val onSettingsChanged: () -> Unit = {},
    private val onPitchSyncRequired: (Long) -> Unit = {}
) {
    companion object {
        private const val TAG = "AppleSing_Processor"
        private const val BURST_IDLE_TIMEOUT_NS = 50_000_000L
        private const val BURST_STEP_LIMIT = 32

        // ExoPlayer Encoding Constants
        const val ENCODING_PCM_16BIT = 2
        const val ENCODING_PCM_FLOAT = 4
        const val ENCODING_PCM_24BIT = 0x20000000 // 536,870,912
        const val ENCODING_PCM_32BIT = 0x30000000 // 805,306,368

        private fun isSupportedEncoding(encoding: Int): Boolean = when (encoding) {
            ENCODING_PCM_16BIT, ENCODING_PCM_FLOAT, ENCODING_PCM_24BIT, ENCODING_PCM_32BIT -> true
            else -> false
        }

        fun getBytesPerSample(encoding: Int): Int = when (encoding) {
            ENCODING_PCM_16BIT -> 2
            ENCODING_PCM_FLOAT -> 4
            ENCODING_PCM_24BIT -> 3
            ENCODING_PCM_32BIT -> 4
            else -> 2
        }

        /**
         * Safe fallback pass-through supporting 16-bit, 24-bit, 32-bit int, and float PCM.
         * Guarantees ExoPlayer never starves for buffers and never outputs garbled noise.
         */
        @JvmStatic
        fun passThrough(processorObj: Any, inputBuffer: ByteBuffer) {
            if (!inputBuffer.hasRemaining()) return

            try {
                val outputBytes = inputBuffer.remaining()
                val outputBuf = ReflectionUtils.callMethod(
                    processorObj,
                    "replaceOutputBuffer",
                    outputBytes
                ) as ByteBuffer

                outputBuf.clear()
                PcmOutput.copy(inputBuffer, outputBuf)

                inputBuffer.position(inputBuffer.limit())
                outputBuf.position(outputBytes)
                outputBuf.flip()
            } catch (e: Throwable) {
                Log.e(TAG, "Error in passThrough: ${e.message}", e)
                inputBuffer.position(inputBuffer.limit())
            }
        }
    }

    @Volatile
    var vocalLevel: Float = 0.0f

    @Volatile
    var isEnabled: Boolean = false
        set(value) {
            var shouldInitialize = false
            synchronized(this) {
                val wasEnabled = field
                field = value
                if (value && !wasEnabled) {
                    // Activation/reset belongs to the playback thread, not the UI.
                    if (aiEngine == null || !isEngineReady || isEngineFailed) shouldInitialize = true
                } else if (!value && wasEnabled) {
                    aiEngine?.deactivate()
                    downResampler?.reset()
                    upResampler?.reset()
                }
            }
            // Never run provider/JNI settings checks while holding the playback monitor.
            if (shouldInitialize) ensureEngineInitialized()
        }

    @Volatile
    var isEngineReady: Boolean = false
        private set

    @Volatile
    var isEngineFailed: Boolean = false
        private set

    @Volatile
    var onEngineReadyListener: (() -> Unit)? = null

    @Volatile
    var onEngineFailedListener: (() -> Unit)? = null

    val bufferedCushionMs: Long
        get() = aiEngine?.let { engine ->
            val cushion = engine.cushionFrames
            val rate = engine.modelSampleRate.toLong()
            if (cushion > 0L && rate > 0L) (cushion * 1000L) / rate else 0L
        } ?: 0L

    private var smoothedLevel: Float = 0.0f

    // Reusable arrays to prevent any GC churn on the audio playback thread
    private var inFloats = FloatArray(65536)
    private var outFloats = FloatArray(65536)
    private var inShorts = ShortArray(65536)

    // Resampler buffers for non-44.1 kHz tracks (Lossless 48k/96k/192k)
    private var resampledInFloats = FloatArray(65536)
    private var resampledOutFloats = FloatArray(65536)
    private var downResampler: StereoResampler? = null
    private var upResampler: StereoResampler? = null
    private var currentSampleRate: Int = -1
    private var sourceFrames = 0L
    private var outputFramesWritten = 0L
    private var sourceEnded = false
    private var outputResamplerDrained = false
    @Volatile private var released = false
    private val initializationGeneration = java.util.concurrent.atomic.AtomicLong()

    private var logCounter = 0
    private var hasSyncedPitchState = false
    private var lastSyncedPitchActive = false
    private var lastSyncedPreserveFormants = false
    private var lastSyncedPitchEcoMode = false

    @Volatile
    private var aiEngine: AiStemSeparationEngine? = null
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "AppleSing_EngineInit").apply { isDaemon = true }
    }

    init {
        // Initialize settings and register live update receiver
        SingSettings.initInAppleMusic(context, managerInfo) {
            ensureEngineInitialized()
            onSettingsChanged()
        }

        // Asynchronously warm up the engine in background executor
        ensureEngineInitialized()
    }

    private fun syncEngineFlags(engine: AiStemSeparationEngine?) {
        val nowPitchActive = SingSettings.pitchShiftEngaged
        val nowPreserveFormants = SingSettings.preserveVocalFormants
        val nowPitchEco = SingSettings.pitchShiftEcoMode

        if (hasSyncedPitchState && isEnabled) {
            val reengaged = !lastSyncedPitchActive && nowPitchActive
            val modeChanged = (nowPitchActive || engine?.isPitchActive == true) &&
                (nowPreserveFormants != lastSyncedPreserveFormants || nowPitchEco != lastSyncedPitchEcoMode)
            if (reengaged || modeChanged) {
                onPitchSyncRequired(if (reengaged) 220L else 150L)
            }
        }
        hasSyncedPitchState = true
        lastSyncedPitchActive = nowPitchActive
        lastSyncedPreserveFormants = nowPreserveFormants
        lastSyncedPitchEcoMode = nowPitchEco

        engine?.apply {
            preserveSide = SingSettings.preserveSide
            twoWaySlider = SingSettings.twoWaySlider
            pitchShiftEnabled = SingSettings.pitchShiftEngaged
            pitchSemitones = SingSettings.pitchSemitones
            preserveVocalFormants = nowPreserveFormants
            pitchShiftEcoMode = nowPitchEco
            ecoMode = SingSettings.ecoMode
            onPitchBypassCompleted = {
                if (isEnabled && !SingSettings.pitchShiftEngaged) {
                    onPitchSyncRequired(0L)
                }
            }
        }
    }

    fun ensureEngineInitialized() {
        if (released) return
        synchronized(this) {
            if (released) return
            syncEngineFlags(aiEngine)
        }
        val generation = initializationGeneration.incrementAndGet()
        val selectedModel = SingSettings.selectedModelId
        val threads = SingSettings.threadCount
        val target = SingSettings.hardwareTarget
        bgExecutor.execute {
            if (released || generation != initializationGeneration.get()) return@execute
            try {
                if (selectedModel.isEmpty()) {
                    val old = synchronized(this) {
                        if (released || generation != initializationGeneration.get()) return@execute
                        // No model selected means there is nothing to run; show the
                        // inactive state instead of a permanent loading blink.
                        isEngineFailed = true
                        aiEngine.also {
                            aiEngine = null
                            isEngineReady = false
                        }
                    }
                    old?.release()
                    onEngineReadyListener?.invoke()
                    return@execute
                }
                // Provider/JNI lookups can block; keep them off the playback monitor.
                val qnnMode = SingSettings.getQnnUnmappedSocMode(context)
                val variant = NativeLibDownloader.runtimeVariant(context)
                val threadCountMatters =
                    target != SingSettings.TARGET_NPU || ModelLoader.isFallbackActive
                val needsRecreation = ModelLoader.currentModelId != selectedModel ||
                    ModelLoader.currentTarget != target ||
                    ModelLoader.currentQnnMode != qnnMode ||
                    ModelLoader.currentRuntimeVariant != variant ||
                    (threadCountMatters && ModelLoader.threadCount != threads)
                if (needsRecreation) {
                    synchronized(this) {
                        if (generation == initializationGeneration.get()) isEngineReady = false
                    }
                }
                val activePath = SingSettings.resolvedModulePath ?: moduleApkPath
                val backend = ModelLoader.getOrCreateBackend(
                    context,
                    activePath,
                    threads,
                    target,
                    selectedModel
                )
                if (backend != null) {
                    val engine = synchronized(this) {
                        if (released || generation != initializationGeneration.get()) return@execute
                        aiEngine.also {
                            if (it == null || !it.usesBackend(backend)) isEngineReady = false
                        }
                    }
                    val changed = engine == null || !engine.usesBackend(backend)
                    // Waiting for inference must not hold the playback monitor.
                    engine?.updateBackend(backend)
                    val backendChanged = synchronized(this) {
                        if (released || generation != initializationGeneration.get()) return@execute
                        if (engine == null) aiEngine = AiStemSeparationEngine(backend)
                        if (changed) resetResampling()
                        syncEngineFlags(aiEngine)
                        isEngineFailed = false
                        isEngineReady = true
                        changed
                    }
                    Log.i(TAG, "Neural Stem Separation Engine initialized (${ModelLoader.activeProviderName})")
                    // A heartbeat causes a settings reply. Do not create a reply/heartbeat loop.
                    if (backendChanged) SingSettings.sendHeartbeat(context, managerInfo, ModelLoader.activeProviderShort)
                    onEngineReadyListener?.invoke()
                } else {
                    reportEngineFailure(generation, "Backend initialization returned null", null)
                }
            } catch (e: Throwable) {
                reportEngineFailure(generation, "Failed to initialize AI Engine: ${e.message}", e)
            }
        }
    }

    private fun reportEngineFailure(generation: Long, message: String, error: Throwable?) {
        if (released || generation != initializationGeneration.get()) return
        val notify = synchronized(this) {
            if (released || generation != initializationGeneration.get()) {
                false
            } else {
                // A failed recreation leaves the old engine unusable as the
                // active backend: report the failure so toggling Sing retries.
                isEngineReady = false
                isEngineFailed = true
                true
            }
        }
        if (!notify) return
        if (error != null) Log.e(TAG, message, error) else Log.w(TAG, message)
        onEngineFailedListener?.invoke()
    }

    private fun ensureCapacity(requiredSamples: Int) {
        if (inFloats.size < requiredSamples) {
            val newSize = maxOf(inFloats.size * 2, requiredSamples + 8192)
            inFloats = FloatArray(newSize)
            outFloats = FloatArray(newSize)
            inShorts = ShortArray(newSize)
            resampledInFloats = FloatArray(newSize)
            resampledOutFloats = FloatArray(newSize)
        }
    }

    private var currentTargetSampleRate = -1

    private fun configureResampling(sampleRate: Int, targetSampleRate: Int) {
        if (sampleRate == currentSampleRate && targetSampleRate == currentTargetSampleRate && downResampler != null && upResampler != null) return
        downResampler?.close()
        upResampler?.close()
        downResampler = StereoResampler(sampleRate, targetSampleRate)
        upResampler = StereoResampler(targetSampleRate, sampleRate)
        currentSampleRate = sampleRate
        currentTargetSampleRate = targetSampleRate
    }

    private fun resetResampling() {
        downResampler?.close()
        upResampler?.close()
        downResampler = null
        upResampler = null
        currentSampleRate = -1
        currentTargetSampleRate = -1
        sourceFrames = 0L
        outputFramesWritten = 0L
        sourceEnded = false
        outputResamplerDrained = false
    }

    private fun writePcmOutput(processorObj: Any, frames: Int, encoding: Int): Int {
        // A round trip through two rational sample rates may produce a final extra
        // frame. The source stream, not either resampler's rounded length, is authoritative.
        val count = minOf(frames.toLong(), maxOf(0L, sourceFrames - outputFramesWritten)).toInt()
        val bytes = count * 2 * getBytesPerSample(encoding)
        val output = ReflectionUtils.callMethod(processorObj, "replaceOutputBuffer", bytes) as ByteBuffer
        output.clear()
        output.order(ByteOrder.LITTLE_ENDIAN)
        if (count > 0) PcmOutput.write(output, outFloats, count * 2, encoding)
        output.position(bytes)
        output.flip()
        outputFramesWritten += count
        return count
    }

    private fun writeAvailableOutput(
        processorObj: Any, engine: AiStemSeparationEngine, sampleRate: Int, encoding: Int, framesModel: Int
    ): Int {
        val targetRate = engine.modelSampleRate
        val outputCapacity = ((framesModel * sampleRate.toLong() + targetRate - 1) / targetRate + 2).toInt()
        ensureCapacity(maxOf(65536, maxOf(framesModel, outputCapacity) * 2))
        val produced = if (sampleRate == targetRate) {
            engine.popVocalAndBlend(outFloats, framesModel, smoothedLevel)
        } else {
            configureResampling(sampleRate, targetRate)
            val popped = engine.popVocalAndBlend(resampledOutFloats, framesModel, smoothedLevel)
            upResampler!!.resample(resampledOutFloats, popped, outFloats)
        }
        return writePcmOutput(processorObj, produced, encoding)
    }

    private fun markHostBypassed(processorObj: Any) {
        try {
            ReflectionUtils.setFloatField(processorObj, "level", 1.0f)
            ReflectionUtils.setIntField(processorObj, "mode", 0)
        } catch (_: Throwable) {
        }
    }

    /** Byte-for-byte bypass that also tears down any active AI/resampler state. */
    private fun bypassUntouched(
        processorObj: Any,
        inputBuffer: ByteBuffer,
        engine: AiStemSeparationEngine?
    ) {
        if (engine?.active == true) {
            engine.deactivate()
        }
        resetResampling()
        passThrough(processorObj, inputBuffer)
        markHostBypassed(processorObj)
    }

    /**
     * Replaces VocalsAudioProcessor.queueInput(ByteBuffer inputBuffer).
     * Runs synchronously on ExoPlayer's playback thread,
     * delegating heavy neural network computation to the background AI streaming engine.
     */
    @Synchronized
    fun processQueueInput(processorObj: Any, inputBuffer: ByteBuffer) {
        if (!inputBuffer.hasRemaining()) {
            return
        }
        val fallbackInput = inputBuffer.duplicate()

        try {
            val singActive = isEnabled
            val engine = aiEngine

            // If Sing is OFF or AI engine uninitialized: byte-for-byte PCM bypass.
            if (!singActive || engine == null || !isEngineReady) {
                bypassUntouched(processorObj, inputBuffer, engine)
                return
            }

            val inputFormat = ReflectionUtils.getObjectField(processorObj, "inputAudioFormat")
            val encoding = ReflectionUtils.getIntField(inputFormat, "encoding")
            val channelCount = ReflectionUtils.getIntField(inputFormat, "channelCount")
            val sampleRate = ReflectionUtils.getIntField(inputFormat, "sampleRate")
            val bytesPerSample = getBytesPerSample(encoding)
            val remainingBytes = inputBuffer.remaining()
            val encodingSupported = isSupportedEncoding(encoding)
            val frameAligned = PcmFraming.hasWholeFrames(remainingBytes, channelCount, bytesPerSample)

            // This pipeline is stereo-only. Unsupported formats and non-frame-aligned
            // buffers are passed through untouched rather than dropping remainder bytes.
            if (channelCount != 2 || sampleRate !in 8000..384000 || !encodingSupported || !frameAligned) {
                bypassUntouched(processorObj, inputBuffer, engine)
                return
            }
            if (!engine.active) {
                engine.activate()
                resetResampling()
            }

            val frameCount = remainingBytes / PcmFraming.frameSize(channelCount, bytesPerSample)

            val targetRate = engine.modelSampleRate
            val framesToAdd = if (sampleRate == targetRate) frameCount else ((frameCount * targetRate.toLong() + sampleRate - 1) / sampleRate).toInt() + 1

            val canAccept = engine.canAcceptInput(framesToAdd)
            if (!canAccept) {
                // Emit already-decoded output without accepting more input. The host retries
                // this same input after consuming the output, avoiding a full-ring deadlock.
                if (writeAvailableOutput(processorObj, engine, sampleRate, encoding, framesToAdd) > 0) return
                engine.awaitProgress(20)
                val outputBuf = ReflectionUtils.callMethod(
                    processorObj,
                    "replaceOutputBuffer",
                    0
                ) as ByteBuffer
                outputBuf.position(0)
                outputBuf.flip()
                return
            }

            val totalSamples = frameCount * channelCount
            ensureCapacity(maxOf(65536, totalSamples * 8))

            val targetLevel = vocalLevel
            if (SingSettings.smoothVocalRamp) {
                smoothedLevel += 0.08f * (targetLevel - smoothedLevel)
            } else {
                smoothedLevel = targetLevel
            }

            if (++logCounter % 200 == 1) {
                Log.i(TAG, "Audio frames active: count=$logCounter, frames=$frameCount, enc=$encoding, ch=$channelCount, rate=$sampleRate, level=$smoothedLevel, singActive=$singActive, preserveSide=${engine.preserveSide}, twoWay=${engine.twoWaySlider}")
                if (logCounter % 600 == 1) {
                    SingSettings.sendHeartbeat(context, managerInfo, ModelLoader.activeProviderShort)
                }
            }

            // Decode incoming PCM bytes to normalized floats [-1.0, 1.0].
            inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
            when (encoding) {
                ENCODING_PCM_16BIT -> {
                    val shortBuf = inputBuffer.asShortBuffer()
                    shortBuf.get(inShorts, 0, totalSamples)
                    val factor = 1.0f / 32768.0f
                    for (i in 0 until totalSamples) {
                        inFloats[i] = inShorts[i] * factor
                    }
                }
                ENCODING_PCM_FLOAT -> {
                    inputBuffer.asFloatBuffer().get(inFloats, 0, totalSamples)
                }
                ENCODING_PCM_24BIT -> {
                    val startPos = inputBuffer.position()
                    val factor = 1.0f / 8388608.0f
                    for (i in 0 until totalSamples) {
                        val b0 = inputBuffer.get(startPos + i * 3).toInt() and 0xFF
                        val b1 = inputBuffer.get(startPos + i * 3 + 1).toInt() and 0xFF
                        val b2 = inputBuffer.get(startPos + i * 3 + 2).toInt()
                        val sampleInt = (b2 shl 16) or (b1 shl 8) or b0
                        inFloats[i] = sampleInt * factor
                    }
                }
                ENCODING_PCM_32BIT -> {
                    val intBuf = inputBuffer.asIntBuffer()
                    val factor = 1.0f / 2147483648.0f
                    for (i in 0 until totalSamples) {
                        inFloats[i] = intBuf.get() * factor
                    }
                }
            }
            inputBuffer.position(inputBuffer.limit())
            sourceFrames += frameCount

            val framesModel = if (sampleRate == targetRate) {
                engine.pushInput(inFloats, frameCount)
                frameCount
            } else {
                configureResampling(sampleRate, targetRate)
                val produced = downResampler!!.resample(inFloats, frameCount, resampledInFloats)
                engine.pushInput(resampledInFloats, produced)
                produced
            }
            // Use the actual resampler count, never independently round each buffer.
            writeAvailableOutput(processorObj, engine, sampleRate, encoding, framesModel)

            // Update VocalsAudioProcessor internal fields
            try {
                ReflectionUtils.setFloatField(processorObj, "level", smoothedLevel)
                ReflectionUtils.setIntField(processorObj, "mode", 1)
            } catch (t: Throwable) {}

        } catch (e: Throwable) {
            Log.e(TAG, "Error in processQueueInput: ${e.message}", e)
            try {
                aiEngine?.let { if (it.active) it.deactivate() }
            } catch (_: Throwable) {
            }
            try {
                resetResampling()
            } catch (_: Throwable) {
            }
            // Emit the original input bytes untouched. Replacing any partial processed
            // output with the original buffer keeps the host output length and input
            // consumption (position -> limit) consistent even if we failed mid-buffer.
            try {
                passThrough(processorObj, fallbackInput)
            } catch (_: Throwable) {
            }
            markHostBypassed(processorObj)
            try {
                inputBuffer.position(inputBuffer.limit())
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Reset state on track seeks or audio flushes.
     */
    @Synchronized
    fun reset() {
        aiEngine?.reset()
        resetResampling()
        java.util.Arrays.fill(inFloats, 0.0f)
        java.util.Arrays.fill(outFloats, 0.0f)
        java.util.Arrays.fill(inShorts, 0.toShort())
        java.util.Arrays.fill(resampledInFloats, 0.0f)
        java.util.Arrays.fill(resampledOutFloats, 0.0f)
        smoothedLevel = vocalLevel
    }

    @Synchronized
    fun onEndOfStream() {
        if (sourceEnded) return
        sourceEnded = true
        val engine = aiEngine
        if (isEnabled && engine?.active == true && currentSampleRate != engine.modelSampleRate) {
            val tail = downResampler?.finish(resampledInFloats) ?: 0
            if (tail > 0) engine.pushInput(resampledInFloats, tail)
        }
        aiEngine?.onEndOfStream()
    }

    @Synchronized
    fun isEnded(): Boolean {
        val engine = aiEngine ?: return true
        if (!isEnabled || !engine.active) return true
        return engine.isEnded() && (upResampler == null || outputResamplerDrained)
    }

    val needsBurst: Boolean
        get() = isEnabled && (aiEngine?.needsBurst == true)

    private class BurstDrive {
        var scheduled = false
        var buffers = 0
        var pumps = 0
        var startNs = 0L
        var lastProgressNs = 0L
    }

    private val burstDrives = Collections.synchronizedMap(WeakHashMap<Any, BurstDrive>())

    /**
     * Bounded burst decoding on SVAudioRendererV2 to prime initial chunks quickly
     * and maintain a healthy cushion of processed audio.
     *
     * Initial priming is driven through the renderer's own Handler rather than a
     * blocking loop inside render(): SVAudioRendererV2's native decoder frees its
     * five input buffers through Handler messages on that same looper, so blocking
     * here stalls decoding after five packets.
     */
    fun maybeBurstDecode(rendererObj: Any) {
        val engine = aiEngine ?: return
        if (!isEnabled || !engine.needsBurst) return

        if (engine.isReady) {
            // Steady-state burst (time-domain / VR cushion refill). Keep the
            // original single non-blocking pass per render tick.
            runImmediateBurst(rendererObj, engine)
            return
        }

        val handler = try {
            ReflectionUtils.getObjectField(rendererObj, "handler") as? Handler
        } catch (_: Throwable) {
            null
        }
        if (handler == null || handler.looper != android.os.Looper.myLooper()) {
            runImmediateBurst(rendererObj, engine)
            return
        }

        val state = synchronized(burstDrives) {
            val existing = burstDrives[rendererObj]
            if (existing != null) {
                existing
            } else {
                BurstDrive().also { burstDrives[rendererObj] = it }
            }
        }
        if (state.scheduled) return
        state.scheduled = true
        val now = System.nanoTime()
        if (state.startNs == 0L) {
            state.startNs = now
            state.buffers = 0
            state.pumps = 0
        }
        state.lastProgressNs = now
        postBurstPump(handler, rendererObj, engine, state, 0L)
    }

    private fun postBurstPump(
        handler: Handler,
        rendererObj: Any,
        engine: AiStemSeparationEngine,
        state: BurstDrive,
        delayMs: Long
    ) {
        val run = Runnable { pumpBurst(handler, rendererObj, engine, state) }
        val posted = if (delayMs > 0L) handler.postDelayed(run, delayMs) else handler.post(run)
        if (!posted) {
            clearBurstDrive(rendererObj, state, engine, false)
        }
    }

    private fun clearBurstDrive(
        rendererObj: Any,
        state: BurstDrive,
        engine: AiStemSeparationEngine,
        logSummary: Boolean
    ) {
        state.scheduled = false
        if (logSummary && state.buffers > 0) {
            val elapsedMs = (System.nanoTime() - state.startNs) / 1_000_000L
            Log.d(
                TAG,
                "Burst-decoded ${state.buffers} audio buffers for Chunk 0 priming " +
                    "(${elapsedMs} ms, ${state.pumps} handler steps)"
            )
        }
        state.startNs = 0L
        state.buffers = 0
        state.pumps = 0
        synchronized(burstDrives) {
            if (burstDrives[rendererObj] === state) burstDrives.remove(rendererObj)
        }
    }

    private fun pumpBurst(
        handler: Handler,
        rendererObj: Any,
        engine: AiStemSeparationEngine,
        state: BurstDrive
    ) {
        state.pumps++
        var progressed = false
        var rescheduleDelayMs = -1L
        try {
            if (!isEnabled || aiEngine !== engine || !engine.needsBurst ||
                ReflectionUtils.getObjectField(rendererObj, "handler") !== handler
            ) {
                clearBurstDrive(rendererObj, state, engine, true)
                return
            }
            var iterations = 0
            while (iterations < BURST_STEP_LIMIT && isEnabled && aiEngine === engine && engine.needsBurst) {
                val beforeInput = engine.inputFramesWritten
                val hasOutput = ReflectionUtils.callMethod(rendererObj, "consumeDecoderOutputBuffers") as? Boolean ?: false
                ReflectionUtils.callMethod(rendererObj, "consumeFromInputStream")
                val afterInput = engine.inputFramesWritten
                iterations++
                if (afterInput > beforeInput) {
                    state.buffers++
                    state.lastProgressNs = System.nanoTime()
                    progressed = true
                } else if (hasOutput) {
                    // Sink rejected the buffer (AudioTrack full) or engine cannot
                    // accept input yet; let the next render retry later.
                    break
                } else {
                    // Native decoder has not produced the next output buffer yet.
                    if (System.nanoTime() - state.lastProgressNs < BURST_IDLE_TIMEOUT_NS) {
                        rescheduleDelayMs = 1L
                    }
                    break
                }
            }
            if (isEnabled && aiEngine === engine && engine.needsBurst && rescheduleDelayMs < 0L) {
                if (iterations >= BURST_STEP_LIMIT && progressed) {
                    rescheduleDelayMs = 1L
                } else if (progressed) {
                    // Yield to decoder bufferToBeFilled messages before continuing.
                    rescheduleDelayMs = 1L
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error during burst decode: ${t.message}")
        }

        val stillPriming = isEnabled && aiEngine === engine && engine.needsBurst
        if (!stillPriming) {
            clearBurstDrive(rendererObj, state, engine, true)
        } else if (rescheduleDelayMs >= 0L) {
            postBurstPump(handler, rendererObj, engine, state, rescheduleDelayMs)
        } else {
            clearBurstDrive(rendererObj, state, engine, false)
        }
    }

    private fun runImmediateBurst(rendererObj: Any, engine: AiStemSeparationEngine) {
        try {
            var burstCount = 0
            var iterations = 0
            while (iterations < BURST_STEP_LIMIT && isEnabled && aiEngine === engine && engine.needsBurst) {
                val beforeInput = engine.inputFramesWritten
                val hasOutput = ReflectionUtils.callMethod(rendererObj, "consumeDecoderOutputBuffers") as? Boolean ?: false
                ReflectionUtils.callMethod(rendererObj, "consumeFromInputStream")
                iterations++
                if (engine.inputFramesWritten > beforeInput) {
                    burstCount++
                } else if (hasOutput) {
                    break
                } else {
                    break
                }
            }
            if (burstCount > 0) {
                Log.d(TAG, "Burst-decoded $burstCount audio buffers for cushion refill")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error during burst decode: ${t.message}")
        }
    }

    /**
     * Called by VocalsAudioProcessor.getOutput() hook at end of stream
     * to drain the trailing audio frames so songs don't end prematurely.
     */
    @Synchronized
    fun drainPendingOutput(processorObj: Any): ByteBuffer? {
        val engine = aiEngine ?: return null
        if (!isEnabled || !engine.active || !engine.isEndOfStream) return null

        val inputFormat = try {
            ReflectionUtils.getObjectField(processorObj, "inputAudioFormat")
        } catch (t: Throwable) {
            return null
        }
        val channelCount = ReflectionUtils.getIntField(inputFormat, "channelCount")
        val sampleRate = ReflectionUtils.getIntField(inputFormat, "sampleRate")
        val encoding = ReflectionUtils.getIntField(inputFormat, "encoding")

        if (channelCount != 2 || sampleRate !in 8000..384000 || !isSupportedEncoding(encoding)) return null

        val availableModel = engine.availableVocalFrames
        val written = if (availableModel > 0L) {
            writeAvailableOutput(processorObj, engine, sampleRate, encoding, minOf(2048L, availableModel).toInt())
        } else if (engine.isEnded() && sampleRate != engine.modelSampleRate && !outputResamplerDrained) {
            val tail = upResampler?.finish(outFloats) ?: 0
            outputResamplerDrained = true
            writePcmOutput(processorObj, tail, encoding)
        } else 0
        return if (written > 0) ReflectionUtils.getObjectField(processorObj, "outputBuffer") as? ByteBuffer else null
    }

    fun release() {
        val engine: AiStemSeparationEngine?
        val down: StereoResampler?
        val up: StereoResampler?
        synchronized(this) {
            if (released) return
            released = true
            initializationGeneration.incrementAndGet()
            engine = aiEngine
            aiEngine = null
            down = downResampler
            up = upResampler
            downResampler = null
            upResampler = null
        }
        // Join the inference worker and free native DSP outside the playback monitor.
        engine?.release()
        down?.close()
        up?.close()
        bgExecutor.shutdown()
    }

    /**
     * Stateful SpeexDSP stereo resampler (quality 8), including explicit EOS draining.
     */
    class StereoResampler(fromRate: Int, toRate: Int) : AutoCloseable {
        private val nativeResampler = StftEngine.NativeSpeexResampler(fromRate, toRate)

        fun reset() {
            nativeResampler.reset()
        }

        fun resample(inFloats: FloatArray, inFrames: Int, outFloats: FloatArray): Int {
            return nativeResampler.resample(inFloats, inFrames, outFloats)
        }

        fun finish(outFloats: FloatArray): Int = nativeResampler.finish(outFloats)

        override fun close() {
            nativeResampler.close()
        }
    }
}
