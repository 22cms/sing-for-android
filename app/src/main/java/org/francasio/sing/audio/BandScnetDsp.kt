package org.francasio.sing.audio

/**
 * Native STFT front/back end for the Oppo Band-SCNet model.
 *
 * 48 kHz stereo, real FFT 2048, hop 512, symmetric Hamming window, 1024 bins,
 * 8 frames (4096 samples) per call, 1536-sample analysis history, 11-frame
 * overlap-add synthesis. Spectral tensors use the model graph layout:
 * `index = bin * (frames * planes) + frame * planes + plane`, which is the
 * ONNX/MNN NCHW form of the extracted `[1,8,4,1024]` / `[1,8,16,1024]`
 * TFLite tensors, so both runtimes take the arrays without a transpose.
 */
class BandscnetDsp : AutoCloseable {

    companion object {
        const val SAMPLE_RATE = 48000
        const val N_FFT = 2048
        const val HOP = 512
        const val FRAMES = 8
        const val BINS = 1024
        const val HISTORY = 1536
        const val BLOCK = HOP * FRAMES
        /** Model latency in samples: the first block covers [-1536, 2560). */
        const val LOOKAHEAD = HISTORY
        const val INPUT_SIZE = BINS * FRAMES * 4
        const val OUTPUT_SIZE = BINS * FRAMES * 16

        init {
            StftEngine.ensureNativeLoaded()
        }
    }

    private var handle: Long = nativeCreate()

    /** Interleaved stereo PCM [BLOCK*2] -> model input tensor [INPUT_SIZE]. */
    fun analyze(pcm: FloatArray, tensor: FloatArray) {
        check(handle != 0L) { "BandscnetDsp is closed" }
        require(pcm.size >= BLOCK * 2)
        require(tensor.size >= INPUT_SIZE)
        nativeAnalyze(handle, pcm, tensor)
    }

    /**
     * Model output tensor [OUTPUT_SIZE] -> interleaved stereo PCM [BLOCK*2].
     * Group 0 goes to [vocals]; groups 1+2+3 go to [accompaniment] when given.
     */
    fun synthesize(tensor: FloatArray, vocals: FloatArray, accompaniment: FloatArray? = null) {
        check(handle != 0L) { "BandscnetDsp is closed" }
        require(tensor.size >= OUTPUT_SIZE)
        require(vocals.size >= BLOCK * 2)
        nativeSynthesize(handle, tensor, vocals, accompaniment)
    }

    fun reset() {
        if (handle != 0L) nativeReset(handle)
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeDestroy(h)
    }

    private external fun nativeCreate(): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeReset(handle: Long)
    private external fun nativeAnalyze(handle: Long, pcm: FloatArray, tensor: FloatArray)
    private external fun nativeSynthesize(
        handle: Long,
        tensor: FloatArray,
        vocals: FloatArray,
        accompaniment: FloatArray?
    )
}
