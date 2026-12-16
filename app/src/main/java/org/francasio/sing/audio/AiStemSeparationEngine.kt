package org.francasio.sing.audio

import android.os.Process
import android.util.Log
import org.francasio.sing.audio.backend.InferenceBackend
import org.francasio.sing.util.ModelLoader
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Streaming Neural Stem Separation Engine.
 * Supports both STFT spectrogram models (UVR-MDX-NET, Kim Inst)
 * and direct Time-Domain streaming models (Apple Sing Vi-NNet).
 * Uses a bounded ring-buffer pipeline with background inference and
 * serialized seek/backend resets.
 */
class AiStemSeparationEngine(
    initialBackend: InferenceBackend
) {
    companion object {
        private const val TAG = "AppleSing_AiEngine"
        const val CHUNK_SAMPLES = StftEngine.TOTAL_SAMPLES // 261,120 frames (~5.92s @ 44.1kHz)
        const val CROSSFADE_SAMPLES = 44100               // 44,100 frames (~1.0s crossfade between chunks)
        const val HOP_SAMPLES = CHUNK_SAMPLES - CROSSFADE_SAMPLES // 217,020 frames (~4.92s step, 1.4x+ real-time)
        const val VR_CROSSFADE_SAMPLES = VrChunking.CROSSFADE_SAMPLES // 4,096 frames (~93 ms)
        const val PRE_ROLL_FRAMES = CHUNK_SAMPLES + HOP_SAMPLES // 478,140 frames (~10.84s initial buffer)
        const val MAX_CUSHION_FRAMES = CHUNK_SAMPLES + 2 * HOP_SAMPLES // 695,160 frames (~15.76s max cushion)
        const val ECO_TARGET_CUSHION_FRAMES = CHUNK_SAMPLES // 261,120 frames (~5.92s target buffer)
        /** How long a starved producer may hold back the read cursor before the raw fallback. */
        private const val STARVE_FALLBACK_MS = 250L
        private const val RING_SIZE = 1 shl 20             // 1,048,576 frames (~23.7s ring buffer)
        private const val RING_MASK = RING_SIZE - 1
    }

    private val stftEngine = StftEngine()
    private val vrDspEngine = VrDspEngine()
    private val bandscnetDsp = BandscnetDsp()
    private var pitchShiftRate = 44100
    private var pitchShiftEngine = PitchShiftEngine(pitchShiftRate, 2)
    private val pitchLock = Any()
    private var pitchShiftActive = false
    private var pitchMixBuf = FloatArray(16384)
    private var pitchInstBuf = FloatArray(16384)
    private var pitchVocalBuf = FloatArray(16384)
    private var pitchSideBuf = FloatArray(16384)
    @Volatile var onPitchBypassCompleted: (() -> Unit)? = null

    val isPitchActive: Boolean
        get() = synchronized(pitchLock) { pitchShiftEngine.isActive() }

    init {
        require(ModelLoader.isGeometryCompatible(
            initialBackend.modelInfo.networkType,
            initialBackend.modelInfo.blockSize,
            initialBackend.modelInfo.numBins,
            initialBackend.modelInfo.numFrames
        )) { "Unsupported model geometry for ${initialBackend.modelInfo.id}" }
        stftEngine.configure(
            initialBackend.modelInfo.fftSize,
            initialBackend.modelInfo.compensation,
            initialBackend.modelInfo.isInstrumental
        )
        syncPitchShiftRate(initialBackend.modelInfo.sampleRate)
    }

    /** Rubber Band runs at the model's sample rate, so a 48 kHz model needs 48 kHz pitch shifting. */
    private fun syncPitchShiftRate(sampleRate: Int) {
        if (sampleRate == pitchShiftRate) return
        synchronized(pitchLock) {
            pitchShiftEngine.close()
            pitchShiftRate = sampleRate
            pitchShiftEngine = PitchShiftEngine(pitchShiftRate, 2)
        }
    }

    // Circular ring buffers (stereo interleaved: 2 floats per frame)
    private val inRing = FloatArray(RING_SIZE * 2)
    @Volatile private var inWriteFrames = 0L
    @Volatile private var inProcessedFrames = 0L

    private val vocalRing = FloatArray(RING_SIZE * 2)
    private val centerRing = FloatArray(RING_SIZE * 2)
    @Volatile private var centerStartFrame = 0L
    @Volatile private var centerEndFrame = 0L
    @Volatile private var vocalWriteFrames = 0L
    @Volatile private var vocalReadFrames = 0L

    // Dedicated STFT worker buffers
    private val chunkInPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkStftTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val chunkVocalTensor = FloatArray(StftEngine.MAX_TENSOR_SIZE)
    private val chunkVocalPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkCenterPcm = FloatArray(CHUNK_SAMPLES * 2)
    private val chunkRawVocalPcm = FloatArray(CHUNK_SAMPLES * 2)

    // Dedicated Band-SCNet worker buffers
    private val bandscnetSpectralIn = FloatArray(BandscnetDsp.INPUT_SIZE)
    private val bandscnetSpectralOut = FloatArray(BandscnetDsp.OUTPUT_SIZE)

    // Dedicated VR 3-band worker buffers
    private val vrChunkInPcm = FloatArray(512 * 512 * 2)
    private val vrInputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 512)
    private val vrOutputTensor = FloatArray(2 * VrDspEngine.VR_TOTAL_BINS * 256)
    private val vrVocalPcm = FloatArray(256 * 512 * 2)
    private val vrCenterPcm = FloatArray(256 * 512 * 2)

    // Dedicated Time-domain worker buffers (Apple Sing Vi-NNet)
    private val timeDomainInPcm = FloatArray(4096 * 2)
    private val timeDomainOutPcm = FloatArray(4096 * 2)
    private val timeDomainVocalPcm = FloatArray(4096 * 2)
    private val previousVocalPcm = FloatArray(4096 * 2)
    private val pendingVocalPcm = FloatArray(4096 * 2)
    private val centerContextPcm = FloatArray((4096 + 2048) * 2)
    private val centerContextOutPcm = FloatArray((4096 + 2048) * 2)
    private var pendingStartFrame = Long.MIN_VALUE
    private var pendingGeneration = -1L
    private var hasPreviousVocal = false

    private val lock = ReentrantLock()
    // Lock order: processingLock, then lock. Never hold this while waiting for input/pacing.
    private val processingLock = ReentrantLock(true)
    private val workCond = lock.newCondition()
    private val pacingCond = lock.newCondition()
    @Volatile private var running = true

    // Generation counter to immediately invalidate in-flight chunks on seek
    private val seekGeneration = AtomicLong(0L)

    private val workerThread = Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
        workerLoop()
    }, "AppleSing_AiWorker").apply {
        isDaemon = true
    }

    @Volatile var active: Boolean = false
    private var isBufferingInitialChunk = false
    @Volatile private var endOfStreamSignaled = false
    /** When the producer first fell behind a pop, for the bounded raw fallback. */
    private var starveSinceMs = 0L
    /**
     * Armed by reset()/activate() on the playback thread instead of resetting the
     * model there. The NN call runs for seconds on a heavy MDX-Net chunk while it
     * holds [processingLock], so the playback thread must never wait for it. The
     * worker claims this flag (under [lock]) right before it gathers a chunk.
     */
    private var pendingPipelineReset = false

    // Feature toggles
    @Volatile var preserveSide: Boolean = false
        set(value) {
            if (field != value) {
                centerStartFrame = 0L
                centerEndFrame = 0L
            }
            field = value
        }
    val isPreserveSideActive: Boolean
        get() = preserveSide && !currentBackend.modelInfo.keepsBackingVocals
    @Volatile var twoWaySlider: Boolean = false
    @Volatile var pitchSemitones: Int = 0
    @Volatile var pitchShiftEnabled: Boolean = false
    @Volatile var preserveVocalFormants: Boolean = false
    @Volatile var pitchShiftEcoMode: Boolean = false
    @Volatile var ecoMode: Boolean = true
        set(value) {
            val changed = (field != value)
            field = value
            if (changed && !value) {
                lock.withLock {
                    pacingCond.signalAll()
                }
            }
        }

    @Volatile private var currentBackend: InferenceBackend = initialBackend

    init {
        workerThread.start()
    }

    private fun <T> withPipelineState(action: () -> T): T =
        processingLock.withLock { lock.withLock(action) }

    val isTimeDomain: Boolean
        get() = currentBackend.modelInfo.isTimeDomain

    /** Oppo Band-SCNet: 48 kHz, 4096-sample blocks, 1536-sample latency. */
    val isBandScnet: Boolean
        get() = currentBackend.modelInfo.isBandScnet

    val isVr3Band: Boolean
        get() = currentBackend.modelInfo.isVr3Band

    val isInstrumental: Boolean
        get() = currentBackend.modelInfo.isInstrumental

    val modelSampleRate: Int
        get() = currentBackend.modelInfo.sampleRate

    internal fun usesBackend(backend: InferenceBackend): Boolean = currentBackend === backend

    private fun flushBuffersLocked() {
        java.util.Arrays.fill(inRing, 0.0f)
        java.util.Arrays.fill(vocalRing, 0.0f)
        java.util.Arrays.fill(centerRing, 0.0f)
        clearScratchLocked()
    }

    /**
     * Clears every buffer the inference worker owns, plus the model state. The frame
     * rings are left alone: a reset also puts both read cursors back to zero, so no
     * stale frame can be read, and the playback thread may already have pushed the
     * first buffers of the new position into them.
     */
    private fun clearScratchLocked() {
        java.util.Arrays.fill(chunkInPcm, 0.0f)
        java.util.Arrays.fill(chunkStftTensor, 0.0f)
        java.util.Arrays.fill(chunkVocalTensor, 0.0f)
        java.util.Arrays.fill(chunkVocalPcm, 0.0f)
        java.util.Arrays.fill(chunkCenterPcm, 0.0f)
        java.util.Arrays.fill(chunkRawVocalPcm, 0.0f)
        java.util.Arrays.fill(vrChunkInPcm, 0.0f)
        java.util.Arrays.fill(vrInputTensor, 0.0f)
        java.util.Arrays.fill(vrOutputTensor, 0.0f)
        java.util.Arrays.fill(vrVocalPcm, 0.0f)
        java.util.Arrays.fill(vrCenterPcm, 0.0f)
        java.util.Arrays.fill(timeDomainInPcm, 0.0f)
        java.util.Arrays.fill(timeDomainOutPcm, 0.0f)
        java.util.Arrays.fill(timeDomainVocalPcm, 0.0f)
        java.util.Arrays.fill(previousVocalPcm, 0.0f)
        java.util.Arrays.fill(pendingVocalPcm, 0.0f)
        java.util.Arrays.fill(centerContextPcm, 0.0f)
        java.util.Arrays.fill(centerContextOutPcm, 0.0f)
        java.util.Arrays.fill(bandscnetSpectralIn, 0.0f)
        java.util.Arrays.fill(bandscnetSpectralOut, 0.0f)
        bandscnetDsp.reset()
        pendingStartFrame = Long.MIN_VALUE
        pendingGeneration = -1L
        hasPreviousVocal = false
    }

    /**
     * Runs on the inference worker only, with [lock] held and no NN call in flight.
     * Only state that survives between chunks is cleared: every PCM/tensor scratch
     * buffer is fully rewritten before it is read, so clearing those here would only
     * add tens of megabytes of memset in front of chunk 0 on a fast device.
     */
    private fun applyPendingPipelineResetLocked() {
        if (!pendingPipelineReset) return
        pendingPipelineReset = false
        currentBackend.resetStates()
        vrDspEngine.reset()
        bandscnetDsp.reset()
        synchronized(pitchLock) {
            pitchShiftEngine.reset()
        }
        pendingStartFrame = Long.MIN_VALUE
        pendingGeneration = -1L
        hasPreviousVocal = false
    }

    fun updateBackend(newBackend: InferenceBackend) {
        if (currentBackend === newBackend) return
        withPipelineState {
            if (!running) return@withPipelineState
            // Settings/heartbeat refreshes can return the cached instance.
            // Flushing it would drop the entire decoded-ahead audio cushion.
            if (currentBackend === newBackend) return@withPipelineState
            val newInfo = newBackend.modelInfo
            require(ModelLoader.isGeometryCompatible(
                newInfo.networkType, newInfo.blockSize, newInfo.numBins, newInfo.numFrames
            )) { "Unsupported model geometry for ${newInfo.id}" }
            val previousInfo = currentBackend.modelInfo
            try {
                stftEngine.configure(
                    newInfo.fftSize,
                    newInfo.compensation,
                    newInfo.isInstrumental
                )
                syncPitchShiftRate(newInfo.sampleRate)
                newBackend.resetStates()
            } catch (t: Throwable) {
                // Leave the engine on its previous configuration if the new one
                // could not be configured/reset.
                try {
                    stftEngine.configure(
                        previousInfo.fftSize,
                        previousInfo.compensation,
                        previousInfo.isInstrumental
                    )
                    syncPitchShiftRate(previousInfo.sampleRate)
                } catch (_: Throwable) {
                }
                throw t
            }
            currentBackend = newBackend
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            centerStartFrame = 0L
            centerEndFrame = 0L
            endOfStreamSignaled = false
            isBufferingInitialChunk = active
            starveSinceMs = 0L
            pendingPipelineReset = false
            vrDspEngine.reset()
            synchronized(pitchLock) {
                pitchShiftEngine.reset()
            }
            flushBuffersLocked()
            workCond.signalAll()
            pacingCond.signalAll()
            Log.i(TAG, "AI engine updated with new inference backend (${newBackend.providerName}, timeDomain=${newInfo.isTimeDomain})")
        }
    }

    fun activate() {
        lock.withLock {
            if (running && !active) {
                active = true
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = true
                starveSinceMs = 0L
                endOfStreamSignaled = false
                inWriteFrames = 0L
                inProcessedFrames = 0L
                vocalWriteFrames = 0L
                vocalReadFrames = 0L
                centerStartFrame = 0L
                centerEndFrame = 0L
                // Model/DSP state is cleared by the worker before it first touches it.
                pendingPipelineReset = true
                workCond.signalAll()
                pacingCond.signalAll()
                Log.i(TAG, "AI engine activated")
            }
        }
    }

    fun deactivate() {
        // Invalidate publication immediately without making the UI wait for a
        // potentially long NN call. activate() resets buffers before reusing them.
        lock.withLock {
            if (active) {
                active = false
                seekGeneration.incrementAndGet()
                isBufferingInitialChunk = false
                endOfStreamSignaled = false
                workCond.signalAll()
                pacingCond.signalAll()
                Log.i(TAG, "AI engine deactivated; in-flight output invalidated")
            }
        }
    }

    /**
     * Called by ExoPlayer's audio thread to push incoming raw PCM floats.
     * Only shares the short buffer/publication lock, not the inference lock.
     */
    fun pushInput(samples: FloatArray, frameCount: Int) = lock.withLock {
        if (!active || !running) return@withLock
        require(frameCount >= 0 && frameCount <= samples.size / 2)
        check(inWriteFrames + frameCount - minOf(vocalReadFrames, inProcessedFrames) < RING_SIZE) {
            "Input ring capacity exceeded"
        }

        val totalFloats = frameCount * 2
        val wp = inWriteFrames
        for (i in 0 until totalFloats) {
            val idx = ((wp * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
            inRing[idx] = samples[i]
        }
        inWriteFrames = wp + frameCount

        workCond.signal()
    }

    val isReady: Boolean
        get() = active && vocalWriteFrames > 0L

    val isEndOfStream: Boolean
        get() = active && endOfStreamSignaled

    private fun hasPitchPendingLocked(): Boolean = synchronized(pitchLock) {
        pitchShiftEngine.hasPendingOutput()
    }

    private fun pendingPitchFramesLocked(): Long = synchronized(pitchLock) {
        if (!pitchShiftEngine.hasPendingOutput()) 0L
        else maxOf(
            pitchShiftEngine.pendingFrames().toLong(),
            if (endOfStreamSignaled) 2048L else 0L
        )
    }

    val hasPendingOutput: Boolean
        get() = active && endOfStreamSignaled &&
            (vocalWriteFrames > vocalReadFrames || hasPitchPendingLocked())

    val availableVocalFrames: Long
        get() = if (active) maxOf(0L, vocalWriteFrames - vocalReadFrames) + pendingPitchFramesLocked() else 0L

    val cushionFrames: Long
        get() = if (active) maxOf(0L, inWriteFrames - vocalReadFrames) else 0L

    /** Total input frames pushed into the ring; used to detect burst-decode progress. */
    val inputFramesWritten: Long
        get() = inWriteFrames

    val targetCushionFrames: Long
        get() = when {
            isTimeDomain -> 88200L // ~2.0s
            // Band-SCNet is block-based like the time-domain models: it only needs
            // one block plus the 1536-sample synthesis history. Falling through to
            // PRE_ROLL_FRAMES made needsBurst() permanently true (11s target that
            // the host never queues), so burst decoding ran on every render.
            isBandScnet -> 2L * modelSampleRate // ~2.0s, matches paceWorker()
            isVr3Band -> vrDspEngine.chunkSamples.toLong() + 2L * VrChunking.hopSamples(vrDspEngine.windowFrames)
            else -> PRE_ROLL_FRAMES.toLong() // 478,140 (~10.8s)
        }

    val needsBurst: Boolean
        get() = active && !endOfStreamSignaled && run {
            val cushion = cushionFrames
            if (isTimeDomain || isBandScnet || isVr3Band) {
                cushion < targetCushionFrames
            } else {
                // STFT needs the initial burst to fill Chunk 0's window, but after the
                // first chunk is published each push/pop keeps the cushion constant,
                // so a PRE_ROLL_FRAMES target can never be reached and would burst on
                // every render forever. Only burst again if the cushion actually falls
                // below one chunk.
                cushion < targetCushionFrames &&
                    (vocalWriteFrames == 0L || cushion < ECO_TARGET_CUSHION_FRAMES)
            }
        }

    /**
     * Flow control check called before accepting new audio frames into the pipeline.
     */
    fun canAcceptInput(frameCount: Int): Boolean {
        if (!active) return true

        if (vocalWriteFrames == 0L) {
            val initialTarget = targetCushionFrames
            return (inWriteFrames + frameCount) <= (initialTarget + 8192)
        }

        // Steady-state backpressure: enforce max cushion to guarantee zero ring buffer wraparound
        // Retain input until BOTH playback and inference have passed it.
        val cushion = inWriteFrames - minOf(vocalReadFrames, inProcessedFrames)
        return (cushion + frameCount) < MAX_CUSHION_FRAMES
    }

    fun awaitProgress(timeoutMs: Long) {
        lock.withLock {
            try {
                workCond.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                // Thread interrupted
            }
        }
    }

    fun onEndOfStream() {
        lock.withLock {
            endOfStreamSignaled = true
            workCond.signalAll()
            pacingCond.signalAll()
            Log.i(TAG, "End of stream signaled to AI engine (inWrite=$inWriteFrames, inProcessed=$inProcessedFrames)")
        }
    }

    fun isEnded(): Boolean = lock.withLock {
        // inProcessedFrames advances when work is gathered, before inference
        // publishes it. EOS must also account for every frame of source audio.
        !active || (endOfStreamSignaled && inProcessedFrames >= inWriteFrames &&
            vocalReadFrames >= inWriteFrames && vocalReadFrames >= vocalWriteFrames &&
            !hasPitchPendingLocked())
    }

    private fun ensurePitchBuffers(frames: Int) {
        val required = frames * 2
        if (pitchMixBuf.size < required) pitchMixBuf = FloatArray(required)
        if (pitchInstBuf.size < required) pitchInstBuf = FloatArray(required)
        if (pitchVocalBuf.size < required) pitchVocalBuf = FloatArray(required)
        if (pitchSideBuf.size < required) pitchSideBuf = FloatArray(required)
    }

    /** Mix-time gain for each stem. Side vocals are not a function of the Sing slider. */
    private data class StemGains(val inst: Float, val vocal: Float, val side: Float)

    private fun computeStemGains(isTwoWay: Boolean, vocalLevel: Float): StemGains {
        // With Preserve Side on, the non-pitch path leaves the side vocals inside the
        // instrumental stem: they are never scaled by the Sing slider and only follow
        // instGain in the acapella range. The pitch path must match, or the backing
        // vocals fade out alongside the lead in the karaoke range.
        if (!isTwoWay) return StemGains(1.0f, vocalLevel, 1.0f)
        return if (vocalLevel <= 0.5f) {
            StemGains(1.0f, vocalLevel / 0.5f, 1.0f)
        } else {
            val beta = ((vocalLevel - 0.5f) / 0.5f).coerceIn(0.0f, 1.0f)
            StemGains(1.0f - beta, 1.0f, 1.0f - beta)
        }
    }

    private fun clampSample(sample: Float, fallback: Float): Float {
        if (sample.isNaN() || sample.isInfinite()) return fallback
        return sample.coerceIn(-1.0f, 1.0f)
    }

    /**
     * Called by ExoPlayer's audio thread to blend neural stem with original audio.
     * Supports both instrumental and vocal models, Preserve-Side, Two-Way Slider,
     * and real-time Rubber Band pitch shifting modes.
     */
    fun popVocalAndBlend(
        outSamples: FloatArray,
        frameCount: Int,
        vocalLevel: Float
    ): Int {
        val semitones = pitchSemitones
        val formantPreserved = preserveVocalFormants
        val pitchEco = pitchShiftEcoMode
        val pitchEnabled = synchronized(pitchLock) {
            // The engine stays engaged while pitch shifting is enabled even at 0 semitones
            // (scale 1.0), so stepping back to 0 never triggers a bypass/rebuild stutter.
            pitchShiftEngine.configure(semitones.toFloat(), formantPreserved, pitchEco, pitchShiftEnabled)
        }

        var framesToOutput = 0
        var isFinalPitchChunk = false
        var instGain = 1.0f
        var vocalGain = vocalLevel
        var sideGain = 1.0f

        val directReturn = lock.withLock {
            if (!active) {
                return@withLock 0
            }

            if (vocalWriteFrames == 0L) {
                return@withLock 0
            }

            if (isBufferingInitialChunk) {
                isBufferingInitialChunk = false
                Log.i(TAG, "AI pipeline primed! Zero-latency start.")
            }

            val availableVocal = (vocalWriteFrames - vocalReadFrames).toInt()
            framesToOutput = minOf(frameCount, maxOf(0L, inWriteFrames - vocalReadFrames).toInt())
            val requested = framesToOutput
            val toBlend = minOf(requested, maxOf(0, availableVocal))
            var rp = vocalReadFrames

            val isEosDrain = endOfStreamSignaled &&
                vocalWriteFrames >= inWriteFrames &&
                (vocalReadFrames + requested >= inWriteFrames)
            isFinalPitchChunk = isEosDrain

            // A pop can run a whole host buffer ahead of the producer, which is
            // always lookahead + one block behind the input head. Padding that
            // tail with the raw input is what makes attenuated vocals pump in
            // and out, so hold the request back instead: the read cursor lags
            // and keeps the shortfall queued for the next pop. Only a model
            // that cannot keep up with real time falls back to the ramp.
            val missing = requested - toBlend
            if (missing > 0 && !isEosDrain) {
                val now = System.currentTimeMillis()
                if (starveSinceMs == 0L) starveSinceMs = now
                if (now - starveSinceMs < STARVE_FALLBACK_MS) {
                    // Hold the whole request: one deferred pop adds a full
                    // buffer of read lag, which is what the producer was
                    // missing, and the next pop is fully covered.
                    framesToOutput = 0
                }
                // Otherwise the ramp below fills the tail, so a model that
                // really cannot keep up still produces continuous audio.
            } else if (missing == 0) {
                starveSinceMs = 0L
            }

            if (framesToOutput == 0 && !(pitchEnabled && isEosDrain && hasPitchPendingLocked())) {
                return@withLock 0
            }

            val isPreserveSide = isPreserveSideActive
            val isTwoWay = twoWaySlider
            val isInst = isInstrumental
            val gains = computeStemGains(isTwoWay, vocalLevel)
            instGain = gains.inst
            vocalGain = gains.vocal
            sideGain = gains.side

            val targetBlendOut: FloatArray
            if (!pitchEnabled) {
                targetBlendOut = outSamples
            } else {
                ensurePitchBuffers(maxOf(framesToOutput, 1))
                targetBlendOut = pitchMixBuf
            }

            // 1. Blend or extract stems frame-by-frame
            for (i in 0 until toBlend) {
                val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                val inL = inRing[idx]
                val inR = inRing[idx + 1]
                val stemL = vocalRing[idx]
                val stemR = vocalRing[idx + 1]

                val rawInstL: Float
                val rawInstR: Float
                val rawVocalL: Float
                val rawVocalR: Float

                if (isInst) {
                    rawInstL = stemL
                    rawInstR = stemR
                    rawVocalL = inL - stemL
                    rawVocalR = inR - stemR
                } else {
                    rawVocalL = stemL
                    rawVocalR = stemR
                    rawInstL = inL - stemL
                    rawInstR = inR - stemR
                }

                val vocalL: Float
                val vocalR: Float
                val instL: Float
                val instR: Float

                val hasCenter = isPreserveSide && rp >= centerStartFrame && rp < centerEndFrame
                if (hasCenter) {
                    vocalL = centerRing[idx]
                    vocalR = centerRing[idx + 1]
                    instL = inL - vocalL
                    instR = inR - vocalR
                } else {
                    vocalL = rawVocalL
                    vocalR = rawVocalR
                    instL = rawInstL
                    instR = rawInstR
                }

                if (pitchEnabled && formantPreserved) {
                    val safeInstL = if (instL.isNaN() || instL.isInfinite()) inL else instL
                    val safeInstR = if (instR.isNaN() || instR.isInfinite()) inR else instR
                    val safeVocL = if (vocalL.isNaN() || vocalL.isInfinite()) 0.0f else vocalL
                    val safeVocR = if (vocalR.isNaN() || vocalR.isInfinite()) 0.0f else vocalR
                    val safeRawVocL = if (rawVocalL.isNaN() || rawVocalL.isInfinite()) 0.0f else rawVocalL
                    val safeRawVocR = if (rawVocalR.isNaN() || rawVocalR.isInfinite()) 0.0f else rawVocalR
                    // Instrumental-only for pitch path: remove side vocals from inst
                    val pitchInstL = if (hasCenter) (if (rawInstL.isNaN() || rawInstL.isInfinite()) inL else rawInstL) else safeInstL
                    val pitchInstR = if (hasCenter) (if (rawInstR.isNaN() || rawInstR.isInfinite()) inR else rawInstR) else safeInstR
                    val pitchSideL = if (hasCenter) (safeRawVocL - safeVocL) else 0.0f
                    val pitchSideR = if (hasCenter) (safeRawVocR - safeVocR) else 0.0f
                    pitchInstBuf[i * 2] = pitchInstL
                    pitchInstBuf[i * 2 + 1] = pitchInstR
                    pitchVocalBuf[i * 2] = safeVocL
                    pitchVocalBuf[i * 2 + 1] = safeVocR
                    pitchSideBuf[i * 2] = pitchSideL
                    pitchSideBuf[i * 2 + 1] = pitchSideR
                } else {
                    var outL: Float
                    var outR: Float

                    if (!isTwoWay) {
                        if (isInst && !hasCenter) {
                            outL = instL + vocalLevel * (inL - instL)
                            outR = instR + vocalLevel * (inR - instR)
                        } else {
                            val attenuation = 1.0f - vocalLevel
                            outL = inL - (attenuation * vocalL)
                            outR = inR - (attenuation * vocalR)
                        }
                    } else if (vocalLevel <= 0.5f) {
                        val alpha = vocalLevel / 0.5f
                        if (isInst && !hasCenter) {
                            outL = instL + alpha * (inL - instL)
                            outR = instR + alpha * (inR - instR)
                        } else {
                            val attenuation = 1.0f - alpha
                            outL = inL - (attenuation * vocalL)
                            outR = inR - (attenuation * vocalR)
                        }
                    } else {
                        val beta = ((vocalLevel - 0.5f) / 0.5f).coerceIn(0.0f, 1.0f)
                        val acapellaInstGain = 1.0f - beta
                        outL = vocalL + (acapellaInstGain * instL)
                        outR = vocalR + (acapellaInstGain * instR)
                    }

                    targetBlendOut[i * 2] = clampSample(outL, inL)
                    targetBlendOut[i * 2 + 1] = clampSample(outR, inR)
                }
                rp++
            }

            // 2. Graceful underrun protection with smooth ramp
            if (toBlend < framesToOutput) {
                val missing = framesToOutput - toBlend
                val invMissing = 1.0f / missing.toFloat()
                for (i in toBlend until framesToOutput) {
                    val idx = ((rp * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                    val rampToRaw = (i - toBlend) * invMissing
                    val inL = inRing[idx]
                    val inR = inRing[idx + 1]
                    if (pitchEnabled && formantPreserved) {
                        val lastInstL = if (toBlend > 0) pitchInstBuf[(toBlend - 1) * 2] else inL
                        val lastInstR = if (toBlend > 0) pitchInstBuf[(toBlend - 1) * 2 + 1] else inR
                        val lastVocL = if (toBlend > 0) pitchVocalBuf[(toBlend - 1) * 2] else 0.0f
                        val lastVocR = if (toBlend > 0) pitchVocalBuf[(toBlend - 1) * 2 + 1] else 0.0f
                        pitchInstBuf[i * 2] = (1.0f - rampToRaw) * lastInstL + rampToRaw * inL
                        pitchInstBuf[i * 2 + 1] = (1.0f - rampToRaw) * lastInstR + rampToRaw * inR
                        pitchVocalBuf[i * 2] = (1.0f - rampToRaw) * lastVocL
                        pitchVocalBuf[i * 2 + 1] = (1.0f - rampToRaw) * lastVocR
                        val lastSideL = if (toBlend > 0) pitchSideBuf[(toBlend - 1) * 2] else 0.0f
                        val lastSideR = if (toBlend > 0) pitchSideBuf[(toBlend - 1) * 2 + 1] else 0.0f
                        pitchSideBuf[i * 2] = (1.0f - rampToRaw) * lastSideL
                        pitchSideBuf[i * 2 + 1] = (1.0f - rampToRaw) * lastSideR
                    } else {
                        val lastOutL = if (toBlend > 0) targetBlendOut[(toBlend - 1) * 2] else inL
                        val lastOutR = if (toBlend > 0) targetBlendOut[(toBlend - 1) * 2 + 1] else inR
                        targetBlendOut[i * 2] = (1.0f - rampToRaw) * lastOutL + rampToRaw * inL
                        targetBlendOut[i * 2 + 1] = (1.0f - rampToRaw) * lastOutR + rampToRaw * inR
                    }
                    rp++
                }
            }

            vocalReadFrames = rp
            pacingCond.signalAll()
            if (!pitchEnabled) framesToOutput else -1
        }

        if (directReturn >= 0) {
            val bypassedNow = synchronized(pitchLock) {
                if (pitchShiftActive) {
                    pitchShiftActive = false
                    true
                } else false
            }
            // Pitch was just switched off (explicit disable): the pipeline needs a sync reset.
            if (bypassedNow) onPitchBypassCompleted?.invoke()
            return directReturn
        }

        var bypassCompletedNow = false
        val produced = synchronized(pitchLock) {
            pitchShiftActive = true
            val outCount = if (formantPreserved) {
                if (isPreserveSideActive) {
                    pitchShiftEngine.processTriple(
                        instInterleaved = pitchInstBuf,
                        vocalInterleaved = pitchVocalBuf,
                        sideInterleaved = pitchSideBuf,
                        inFrames = framesToOutput,
                        instGain = instGain,
                        vocalGain = vocalGain,
                        sideGain = sideGain,
                        outInterleaved = outSamples,
                        maxOutFrames = frameCount,
                        isFinal = isFinalPitchChunk
                    )
                } else {
                    pitchShiftEngine.processDual(
                        pitchInstBuf,
                        pitchVocalBuf,
                        framesToOutput,
                        instGain,
                        vocalGain,
                        outSamples,
                        frameCount,
                        isFinalPitchChunk
                    )
                }
            } else {
                pitchShiftEngine.processSingle(
                    pitchMixBuf,
                    framesToOutput,
                    outSamples,
                    frameCount,
                    isFinalPitchChunk
                )
            }
            if (!pitchShiftEngine.isActive()) {
                pitchShiftActive = false
                bypassCompletedNow = true
            }
            outCount
        }
        if (bypassCompletedNow) {
            onPitchBypassCompleted?.invoke()
        }
        return produced
    }

    fun reset() {
        // Called on the playback thread by the VocalsAudioProcessor flush/position-reset
        // hooks. Take only the short publication lock and let the worker apply the
        // model reset: waiting on processingLock here blocks the audio thread for the
        // whole in-flight NN call (seconds on a heavy MDX-Net chunk, which is the only
        // case that ever stalls long enough to be heard as noise + a skipping clock).
        lock.withLock {
            seekGeneration.incrementAndGet()
            inWriteFrames = 0L
            inProcessedFrames = 0L
            vocalWriteFrames = 0L
            vocalReadFrames = 0L
            centerStartFrame = 0L
            centerEndFrame = 0L
            endOfStreamSignaled = false
            isBufferingInitialChunk = active
            starveSinceMs = 0L
            pendingPipelineReset = true
            workCond.signalAll()
            pacingCond.signalAll()
        }
        Log.i(TAG, "AI engine reset for new track/seek (generation ${seekGeneration.get()})")
    }

    private fun workerLoop() {
        Log.i(TAG, "AI Stem Separation Worker thread running")
        // Time-domain inference timing, logged every 100 blocks so real-device
        // throughput is always visible in logcat (budget: 92.9 ms / 4096-frame block)
        var tmBlocks = 0L
        var tmTotalMs = 0L
        var tmMinMs = Long.MAX_VALUE
        var tmMaxMs = 0L
        while (running) {
            if (isTimeDomain || isBandScnet) {
                // Time-domain inference (Apple Sing Vi-NNet: 4096-frame blocks with lookahead)
                var blockSize = 0
                var lookaheadSize = 0

                var localBackend: InferenceBackend? = null
                var myGen = 0L
                var startFrame = 0L
                var isFlushingDelay = false

                lock.withLock {
                    // Claim a seek/activation reset before waiting for input, so its
                    // cost overlaps the host's priming burst instead of delaying chunk 0.
                    applyPendingPipelineResetLocked()
                    while (running && (!active || (
                        if (endOfStreamSignaled) vocalWriteFrames >= inWriteFrames
                        else (inWriteFrames - inProcessedFrames) < currentBackend.modelInfo.blockSize
                    ))) {
                        val genBefore = seekGeneration.get()
                        try {
                            workCond.await()
                        } catch (e: InterruptedException) {
                            return
                        }
                        if (seekGeneration.get() != genBefore || (!isTimeDomain && !isBandScnet)) return@withLock
                    }
                    if (!running || !active || (!isTimeDomain && !isBandScnet)) return@withLock

                    localBackend = currentBackend
                    blockSize = currentBackend.modelInfo.blockSize
                    // Band-SCNet's synthesis window lands one history length behind the
                    // block start; do not trust a catalog default for it.
                    lookaheadSize = if (currentBackend.modelInfo.isBandScnet) {
                        BandscnetDsp.LOOKAHEAD
                    } else {
                        currentBackend.modelInfo.lookaheadSize
                    }
                    myGen = seekGeneration.get()
                    startFrame = inProcessedFrames
                    val available = inWriteFrames - startFrame

                    if (available >= blockSize) {
                        for (i in 0 until blockSize * 2) {
                            val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                            timeDomainInPcm[i] = inRing[idx]
                        }
                        inProcessedFrames = startFrame + blockSize
                    } else if (endOfStreamSignaled && available > 0) {
                        val availCount = available.toInt()
                        for (i in 0 until availCount * 2) {
                            val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                            timeDomainInPcm[i] = inRing[idx]
                        }
                        java.util.Arrays.fill(timeDomainInPcm, availCount * 2, blockSize * 2, 0.0f)
                        // Padding still advances the model by a full block. Future
                        // lookahead flushes must retain that block-aligned timeline.
                        inProcessedFrames = startFrame + blockSize
                    } else if (endOfStreamSignaled && vocalWriteFrames < inWriteFrames) {
                        // Flushing remaining lookahead delay frames with zero padding
                        java.util.Arrays.fill(timeDomainInPcm, 0, blockSize * 2, 0.0f)
                        isFlushingDelay = true
                    } else {
                        return@withLock
                    }
                }

                val backend = localBackend ?: continue
                if (!running || !active || myGen != seekGeneration.get()) continue

                processingLock.lock()
                try {
                    if (!running || !active || myGen != seekGeneration.get()) continue
                    val nnT0 = System.nanoTime()
                    if (myGen != seekGeneration.get()) continue
                    if (isBandScnet) {
                        bandscnetDsp.analyze(timeDomainInPcm, bandscnetSpectralIn)
                        backend.runBandscnet(bandscnetSpectralIn, bandscnetSpectralOut)
                        bandscnetDsp.synthesize(bandscnetSpectralOut, timeDomainOutPcm)
                    } else {
                        backend.runTimeDomain(timeDomainInPcm, timeDomainOutPcm, blockSize)
                    }
                    val nnMs = (System.nanoTime() - nnT0) / 1_000_000
                    tmBlocks++
                    tmTotalMs += nnMs
                    if (nnMs < tmMinMs) tmMinMs = nnMs
                    if (nnMs > tmMaxMs) tmMaxMs = nnMs
                    if (tmBlocks % 100 == 0L) {
                        Log.d(TAG, "Time-domain NN: $tmBlocks blocks, avg ${tmTotalMs / tmBlocks} ms, min $tmMinMs ms, max $tmMaxMs ms (budget 92.9 ms/block, ${backend.providerName})")
                    }

                    val makeCenter = isPreserveSideActive
                    if (makeCenter) {
                        for (i in 0 until blockSize) {
                            val framePos = startFrame - lookaheadSize + i
                            val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                            timeDomainVocalPcm[2 * i] = if (isInstrumental && framePos >= 0) inRing[idx] - timeDomainOutPcm[2 * i] else timeDomainOutPcm[2 * i]
                            timeDomainVocalPcm[2 * i + 1] = if (isInstrumental && framePos >= 0) inRing[idx + 1] - timeDomainOutPcm[2 * i + 1] else timeDomainOutPcm[2 * i + 1]
                        }
                        if (pendingGeneration != myGen || pendingStartFrame + blockSize != startFrame - lookaheadSize) {
                            pendingStartFrame = Long.MIN_VALUE
                            hasPreviousVocal = false
                        }
                        if (pendingStartFrame != Long.MIN_VALUE) {
                            // Analyze the pending block with real samples on either side.
                            // Reflect only at the beginning of a stream, never at each block edge.
                            for (i in 0 until 1024) {
                                val src = if (hasPreviousVocal) blockSize - 1024 + i else 1024 - i
                                centerContextPcm[2 * i] = if (hasPreviousVocal) previousVocalPcm[2 * src] else pendingVocalPcm[2 * src]
                                centerContextPcm[2 * i + 1] = if (hasPreviousVocal) previousVocalPcm[2 * src + 1] else pendingVocalPcm[2 * src + 1]
                            }
                            System.arraycopy(pendingVocalPcm, 0, centerContextPcm, 2048, blockSize * 2)
                            System.arraycopy(timeDomainVocalPcm, 0, centerContextPcm, (blockSize + 1024) * 2, 2048)
                            stftEngine.centerCutPcm(centerContextPcm, centerContextOutPcm, blockSize + 2048)
                        }
                    }

                    var isStale = false
                    lock.withLock {
                        if (!running || !active || myGen != seekGeneration.get()) {
                            isStale = true
                        } else {
                            // Model delay is lookaheadSize (16,384 samples)
                            val destFrame = startFrame - lookaheadSize
                            val targetEnd = destFrame + blockSize

                            for (i in 0 until blockSize) {
                                val framePos = destFrame + i
                                if (framePos in 0 until inWriteFrames) {
                                    val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                                    val sL = timeDomainOutPcm[i * 2]
                                    val sR = timeDomainOutPcm[i * 2 + 1]
                                    vocalRing[idx] = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
                                    vocalRing[idx + 1] = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
                                }
                            }

                            if (makeCenter && isPreserveSideActive && pendingStartFrame != Long.MIN_VALUE && pendingStartFrame + blockSize > 0) {
                                val centerStart = maxOf(0L, pendingStartFrame)
                                val centerEnd = minOf(inWriteFrames, pendingStartFrame + blockSize)
                                for (frame in centerStart until centerEnd) {
                                    val idx = ((frame * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                                    val src = (frame - pendingStartFrame).toInt() + 1024
                                    centerRing[idx] = centerContextOutPcm[2 * src]
                                    centerRing[idx + 1] = centerContextOutPcm[2 * src + 1]
                                }
                                if (centerEndFrame != centerStart) centerStartFrame = centerStart
                                centerEndFrame = centerEnd
                            }

                            if (makeCenter && isPreserveSideActive) {
                                if (pendingStartFrame != Long.MIN_VALUE) {
                                    System.arraycopy(pendingVocalPcm, 0, previousVocalPcm, 0, blockSize * 2)
                                    hasPreviousVocal = true
                                }
                                System.arraycopy(timeDomainVocalPcm, 0, pendingVocalPcm, 0, blockSize * 2)
                                pendingStartFrame = destFrame
                                pendingGeneration = myGen
                            }

                            if (targetEnd > 0) {
                                val readyEnd = if (makeCenter && isPreserveSideActive) centerEndFrame else targetEnd
                                vocalWriteFrames = maxOf(vocalWriteFrames, minOf(inWriteFrames, readyEnd))
                            }

                            if (isFlushingDelay) {
                                inProcessedFrames += blockSize
                            }

                            workCond.signalAll()
                        }
                    }
                    if (isStale) continue
                } catch (e: Throwable) {
                    Log.e(TAG, "Time-domain inference error: ${e.message}", e)
                } finally {
                    processingLock.unlock()
                }
                paceWorker(myGen, if (isBandScnet) 96000L else 88200L)

            } else if (isVr3Band) {
                // VR 3-band architecture inference (12_SP-UVR-3B-44100, etc.)
                var localBackend: InferenceBackend? = null
                var myGen = 0L
                var destFrame = 0L
                val chunkSamples = vrDspEngine.chunkSamples
                val validSamples = vrDspEngine.validRoiSamples
                val crossfadeSamples = VR_CROSSFADE_SAMPLES
                val hopSamples = VrChunking.hopSamples(vrDspEngine.windowFrames)
                val offsetSamples = VrDspEngine.OFFSET_FRAMES * 512L
                val minInputNeeded = chunkSamples - offsetSamples

                lock.withLock {
                    applyPendingPipelineResetLocked()
                    while (running && (!active || (
                        if (endOfStreamSignaled) inProcessedFrames >= inWriteFrames
                        else (inWriteFrames - inProcessedFrames) < minInputNeeded
                    ))) {
                        val genBefore = seekGeneration.get()
                        try {
                            workCond.await()
                        } catch (e: InterruptedException) {
                            return
                        }
                        if (seekGeneration.get() != genBefore || !isVr3Band) return@withLock
                    }
                    if (!running || !active || !isVr3Band) return@withLock
                    if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) return@withLock

                    localBackend = currentBackend
                    myGen = seekGeneration.get()
                    destFrame = inProcessedFrames
                    val chunkStartFrame = destFrame - offsetSamples

                    for (i in 0 until chunkSamples * 2) {
                        val sampleOffset = (i / 2).toLong()
                        val ch = i and 1
                        val framePos = chunkStartFrame + sampleOffset
                        val srcSample = if (framePos < 0) {
                            val srcFrame = -framePos
                            if (srcFrame < inWriteFrames) {
                                val idx = (((srcFrame * 2 + ch) and (RING_MASK * 2 + 1).toLong())).toInt()
                                inRing[idx]
                            } else {
                                0.0f
                            }
                        } else if (framePos >= inWriteFrames) {
                            0.0f
                        } else {
                            val idx = (((framePos * 2 + ch) and (RING_MASK * 2 + 1).toLong())).toInt()
                            inRing[idx]
                        }
                        vrChunkInPcm[i] = srcSample
                    }

                    if (endOfStreamSignaled && (inWriteFrames - destFrame) <= validSamples) {
                        inProcessedFrames = inWriteFrames
                    } else {
                        inProcessedFrames = destFrame + hopSamples
                    }
                }

                val backend = localBackend ?: continue
                if (!running || !active || myGen != seekGeneration.get()) continue

                processingLock.lock()
                try {
                    if (!running || !active || myGen != seekGeneration.get()) continue
                    val t0 = System.currentTimeMillis()
                    vrDspEngine.forward(vrChunkInPcm, vrInputTensor)
                    val tDspFwd = System.currentTimeMillis()

                    if (myGen != seekGeneration.get()) continue
                    backend.run(vrInputTensor, vrOutputTensor)
                    val tInf = System.currentTimeMillis()

                    // Extract the stem the model was trained for.
                    vrDspEngine.inverse(vrOutputTensor, vrVocalPcm, isInstrumental = isInstrumental)
                    val makeCenter = isPreserveSideActive
                    if (makeCenter) {
                        stftEngine.centerCutPcm(vrVocalPcm, vrCenterPcm, validSamples)
                    }
                    val t1 = System.currentTimeMillis()
                    Log.d(TAG, "VR 3-band chunk separated in ${t1 - t0} ms [fwd=${tDspFwd - t0}ms, nn=${tInf - tDspFwd}ms, inv=${t1 - tInf}ms] (valid: ${validSamples / 44100.0}s, hop: ${hopSamples / 44100.0}s, provider: ${backend.providerName})")

                    var isStale = false
                    lock.withLock {
                        if (!running || !active || myGen != seekGeneration.get()) {
                            isStale = true
                        } else {
                            writeVrVocalWithOverlapAdd(vrVocalPcm, destFrame, validSamples, crossfadeSamples)
                            if (makeCenter && isPreserveSideActive) {
                                writeVrCenterWithOverlapAdd(vrCenterPcm, destFrame, validSamples, crossfadeSamples)
                            }

                            workCond.signalAll()
                        }
                    }
                    if (isStale) continue
                } catch (e: Throwable) {
                    Log.e(TAG, "VR separation error: ${e.message}", e)
                } finally {
                    processingLock.unlock()
                }
                paceWorker(myGen, 262144L)

            } else {
                // STFT spectrogram inference (UVR-MDX-NET / Kim Inst)
                var localBackend: InferenceBackend? = null
                var myGen = 0L
                var startFrame = 0L

                lock.withLock {
                    applyPendingPipelineResetLocked()
                    while (running && (!active || (
                        if (endOfStreamSignaled) inProcessedFrames >= inWriteFrames
                        else (inWriteFrames - inProcessedFrames) < CHUNK_SAMPLES
                    ))) {
                        val genBefore = seekGeneration.get()
                        try {
                            workCond.await()
                        } catch (e: InterruptedException) {
                            return
                        }
                        if (seekGeneration.get() != genBefore || isTimeDomain || isBandScnet || isVr3Band) return@withLock
                    }
                    if (!running || !active || isTimeDomain || isBandScnet || isVr3Band) return@withLock

                    localBackend = currentBackend
                    myGen = seekGeneration.get()
                    startFrame = inProcessedFrames
                    val available = inWriteFrames - startFrame

                    if (available >= CHUNK_SAMPLES) {
                        for (i in 0 until CHUNK_SAMPLES * 2) {
                            val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                            chunkInPcm[i] = inRing[idx]
                        }
                        inProcessedFrames = startFrame + HOP_SAMPLES
                    } else if (endOfStreamSignaled && available > 0) {
                        val availCount = available.toInt()
                        for (i in 0 until availCount * 2) {
                            val idx = ((startFrame * 2 + i) and (RING_MASK * 2 + 1).toLong()).toInt()
                            chunkInPcm[i] = inRing[idx]
                        }
                        java.util.Arrays.fill(chunkInPcm, availCount * 2, CHUNK_SAMPLES * 2, 0.0f)
                        inProcessedFrames = inWriteFrames
                    } else {
                        return@withLock
                    }
                }

                val backend = localBackend ?: continue
                if (!running || !active || myGen != seekGeneration.get()) continue

                processingLock.lock()
                try {
                    if (!running || !active || myGen != seekGeneration.get()) continue
                    val t0 = System.currentTimeMillis()
                    val currentBins = backend.numBins

                    stftEngine.forward(chunkInPcm, chunkStftTensor, currentBins)
                    val tStft = System.currentTimeMillis()

                    if (myGen != seekGeneration.get()) continue
                    backend.run(chunkStftTensor, chunkVocalTensor)
                    val tInf = System.currentTimeMillis()

                    val makeCenter = isPreserveSideActive
                    if (makeCenter && !isInstrumental) {
                        // The NN already produced a vocal spectrum: reuse its STFT
                        // rather than transforming the vocal PCM a second time.
                        System.arraycopy(chunkVocalTensor, 0, chunkStftTensor, 0, 4 * currentBins * StftEngine.N_FRAMES)
                        stftEngine.centerCutTensor(chunkStftTensor, currentBins)
                        stftEngine.inverse(chunkStftTensor, chunkCenterPcm, currentBins)
                    }
                    stftEngine.inverse(chunkVocalTensor, chunkVocalPcm, currentBins)
                    if (makeCenter && isInstrumental) {
                        for (i in 0 until CHUNK_SAMPLES * 2) {
                            chunkRawVocalPcm[i] = chunkInPcm[i] - chunkVocalPcm[i]
                        }
                        stftEngine.centerCutPcm(chunkRawVocalPcm, chunkCenterPcm, CHUNK_SAMPLES)
                    }
                    val t1 = System.currentTimeMillis()
                    Log.d(TAG, "STFT chunk separated in ${t1 - t0} ms [stft=${tStft - t0}ms, nn=${tInf - tStft}ms, istft=${t1 - tInf}ms] (window: 5.92s, step: 4.92s, gen: $myGen, provider: ${backend.providerName})")

                    var isStale = false
                    lock.withLock {
                        if (!running || !active || myGen != seekGeneration.get()) {
                            isStale = true
                        } else {
                            writeVocalWithOverlapAdd(chunkVocalPcm, startFrame)
                            if (makeCenter && isPreserveSideActive) {
                                writeCenterWithOverlapAdd(chunkCenterPcm, startFrame)
                            }
                            workCond.signalAll()
                        }
                    }
                    if (isStale) {
                        Log.i(TAG, "Discarded chunk from stale seek generation ($myGen vs ${seekGeneration.get()})")
                        continue
                    }

                } catch (e: Throwable) {
                    Log.e(TAG, "AI separation error: ${e.message}", e)
                } finally {
                    processingLock.unlock()
                }
                paceWorker(myGen, ECO_TARGET_CUSHION_FRAMES.toLong())
            }
        }
    }

    private fun paceWorker(generation: Long, target: Long) {
        lock.withLock {
            while (running && active && ecoMode && !endOfStreamSignaled && generation == seekGeneration.get() &&
                vocalWriteFrames - vocalReadFrames > target) {
                try {
                    pacingCond.await(200L, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    private fun writeVrVocalWithOverlapAdd(
        vocalPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else {
            targetEnd
        }

        if (vocalWriteFrames == 0L) {
            for (i in 0 until validSamples) {
                val framePos = chunkDestFrame + i
                val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                val sL = vocalPcm[i * 2]
                val sR = vocalPcm[i * 2 + 1]
                vocalRing[idx] = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
                vocalRing[idx + 1] = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
            }
            vocalWriteFrames = actualEnd
        } else {
            val overlapEnd = minOf(crossfadeSamples, validSamples)
            for (i in 0 until overlapEnd) {
                val framePos = chunkDestFrame + i
                val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()

                val ramp = VrChunking.crossfadeWeight(i, overlapEnd)
                val invRamp = 1.0f - ramp

                val prevL = vocalRing[idx]
                val prevR = vocalRing[idx + 1]
                val currL = vocalPcm[i * 2]
                val currR = vocalPcm[i * 2 + 1]

                val sL = if (currL.isNaN() || currL.isInfinite()) 0.0f else currL
                val sR = if (currR.isNaN() || currR.isInfinite()) 0.0f else currR

                vocalRing[idx] = invRamp * prevL + ramp * sL
                vocalRing[idx + 1] = invRamp * prevR + ramp * sR
            }

            for (i in overlapEnd until validSamples) {
                val framePos = chunkDestFrame + i
                val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                val sL = vocalPcm[i * 2]
                val sR = vocalPcm[i * 2 + 1]
                vocalRing[idx] = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
                vocalRing[idx + 1] = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
            }

            vocalWriteFrames = maxOf(vocalWriteFrames, actualEnd)
        }
    }

    private fun writeVrCenterWithOverlapAdd(
        centerPcm: FloatArray,
        chunkDestFrame: Long,
        validSamples: Int,
        crossfadeSamples: Int
    ) {
        val targetEnd = chunkDestFrame + validSamples
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else {
            targetEnd
        }
        val hasOverlap = centerEndFrame > chunkDestFrame
        val overlap = if (hasOverlap) minOf(crossfadeSamples.toLong(), centerEndFrame - chunkDestFrame).toInt() else 0

        for (i in 0 until validSamples) {
            val framePos = chunkDestFrame + i
            val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i]
            val sR = centerPcm[2 * i + 1]
            val cleanL = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
            val cleanR = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR

            if (i < overlap) {
                val ramp = VrChunking.crossfadeWeight(i, overlap)
                centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * cleanL
                centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * cleanR
            } else {
                centerRing[idx] = cleanL
                centerRing[idx + 1] = cleanR
            }
        }
        if (!hasOverlap) centerStartFrame = chunkDestFrame
        centerEndFrame = maxOf(centerEndFrame, actualEnd)
    }

    private fun writeVocalWithOverlapAdd(vocalPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else {
            targetEnd
        }

        if (vocalWriteFrames == 0L) {
            for (i in 0 until CHUNK_SAMPLES) {
                val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                val sL = vocalPcm[i * 2]
                val sR = vocalPcm[i * 2 + 1]
                vocalRing[idx] = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
                vocalRing[idx + 1] = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
            }
            vocalWriteFrames = actualEnd
        } else {
            val invCrossfade = 1.0f / CROSSFADE_SAMPLES.toFloat()
            for (i in 0 until CROSSFADE_SAMPLES) {
                val framePos = chunkStartFrame + i
                val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()

                val ramp = i * invCrossfade
                val invRamp = 1.0f - ramp

                val prevL = vocalRing[idx]
                val prevR = vocalRing[idx + 1]
                val currL = vocalPcm[i * 2]
                val currR = vocalPcm[i * 2 + 1]
                val cleanL = if (currL.isNaN() || currL.isInfinite()) 0.0f else currL
                val cleanR = if (currR.isNaN() || currR.isInfinite()) 0.0f else currR

                vocalRing[idx] = invRamp * prevL + ramp * cleanL
                vocalRing[idx + 1] = invRamp * prevR + ramp * cleanR
            }

            for (i in CROSSFADE_SAMPLES until CHUNK_SAMPLES) {
                val framePos = chunkStartFrame + i
                val idx = ((framePos * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
                val sL = vocalPcm[i * 2]
                val sR = vocalPcm[i * 2 + 1]
                vocalRing[idx] = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
                vocalRing[idx + 1] = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
            }

            vocalWriteFrames = actualEnd
        }
    }

    private fun writeCenterWithOverlapAdd(centerPcm: FloatArray, chunkStartFrame: Long) {
        val targetEnd = chunkStartFrame + CHUNK_SAMPLES
        val actualEnd = if (endOfStreamSignaled && inProcessedFrames >= inWriteFrames) {
            minOf(inWriteFrames, targetEnd)
        } else targetEnd
        val hasOverlap = centerEndFrame > chunkStartFrame
        val overlap = if (hasOverlap) minOf(CROSSFADE_SAMPLES.toLong(), centerEndFrame - chunkStartFrame).toInt() else 0
        for (i in 0 until CHUNK_SAMPLES) {
            val idx = (((chunkStartFrame + i) * 2) and (RING_MASK * 2 + 1).toLong()).toInt()
            val sL = centerPcm[2 * i]
            val sR = centerPcm[2 * i + 1]
            val cleanL = if (sL.isNaN() || sL.isInfinite()) 0.0f else sL
            val cleanR = if (sR.isNaN() || sR.isInfinite()) 0.0f else sR
            val ramp = if (i < overlap) i.toFloat() / CROSSFADE_SAMPLES else 1.0f
            centerRing[idx] = (1.0f - ramp) * centerRing[idx] + ramp * cleanL
            centerRing[idx + 1] = (1.0f - ramp) * centerRing[idx + 1] + ramp * cleanR
        }
        if (!hasOverlap) centerStartFrame = chunkStartFrame
        centerEndFrame = actualEnd
    }

    fun release() {
        lock.withLock {
            if (!running) return
            running = false
            active = false
            seekGeneration.incrementAndGet()
            workCond.signalAll()
            pacingCond.signalAll()
        }
        // An inference may still be using the native DSP objects. Never free them early.
        var interrupted = false
        val deadlineNs = System.nanoTime() + 10_000_000_000L
        while (workerThread.isAlive) {
            val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) break
            try {
                workerThread.join(remainingMs)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (workerThread.isAlive) {
            // Freeing native DSP objects under a live native call would crash the
            // host. The worker is a daemon thread, so leak the objects in this rare
            // hung-inference case instead.
            Log.w(TAG, "AI worker did not stop within timeout; leaving native DSP resources allocated")
        } else {
            withPipelineState {
                stftEngine.close()
                vrDspEngine.close()
                bandscnetDsp.close()
                synchronized(pitchLock) {
                    pitchShiftEngine.close()
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
