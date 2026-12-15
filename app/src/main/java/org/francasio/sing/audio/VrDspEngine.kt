package org.francasio.sing.audio

class VrDspEngine(windowFrames: Int = VrChunking.WINDOW_FRAMES) : AutoCloseable {

    companion object {
        const val VR_N_FFT = 768
        const val VR_TOTAL_BINS = 769
        const val OFFSET_FRAMES = VrChunking.CONTEXT_FRAMES
        const val MAX_WINDOW_FRAMES = 4096

        init {
            try {
                System.loadLibrary("sing_dsp")
            } catch (e: UnsatisfiedLinkError) {
                // sing_dsp already loaded or will be loaded via StftEngine fallback
            }
        }

        @JvmStatic
        private external fun nativeInit(windowFrames: Int): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeSetWindowFrames(handle: Long, windowFrames: Int)

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeForward(handle: Long, stereoPcm: FloatArray, outTensor: FloatArray)

        @JvmStatic
        private external fun nativeInverse(handle: Long, inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean)
    }

    init {
        require(windowFrames > 2 * OFFSET_FRAMES && windowFrames <= MAX_WINDOW_FRAMES) {
            "VrDspEngine requires windowFrames in ${2 * OFFSET_FRAMES + 1}..$MAX_WINDOW_FRAMES, got $windowFrames"
        }
        require(VrChunking.hopSamples(windowFrames) > 0) {
            "VrDspEngine windowFrames=$windowFrames is too small for the chunk crossfade"
        }
    }

    private var nativeHandle: Long = nativeInit(windowFrames)
    var windowFrames: Int = windowFrames
        private set

    val roiFrames: Int
        get() = windowFrames - 2 * OFFSET_FRAMES

    val chunkSamples: Int
        get() = (windowFrames - 1) * 512

    val roiSamples: Int
        get() = roiFrames * 512

    val validRoiSamples: Int
        get() = VrChunking.validSamples(windowFrames)

    val inputTensorSize: Int
        get() = 2 * VR_TOTAL_BINS * windowFrames

    val outputTensorSize: Int
        get() = 2 * VR_TOTAL_BINS * roiFrames

    fun setWindowSize(frames: Int) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        require(frames > 2 * OFFSET_FRAMES && frames <= MAX_WINDOW_FRAMES) {
            "VrDspEngine requires windowFrames in ${2 * OFFSET_FRAMES + 1}..$MAX_WINDOW_FRAMES, got $frames"
        }
        require(VrChunking.hopSamples(frames) > 0) {
            "VrDspEngine windowFrames=$frames is too small for the chunk crossfade"
        }
        nativeSetWindowFrames(nativeHandle, frames)
        windowFrames = frames
    }

    fun forward(stereoPcm: FloatArray, outTensor: FloatArray) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        require(stereoPcm.size >= chunkSamples * 2)
        require(outTensor.size >= inputTensorSize)
        nativeForward(nativeHandle, stereoPcm, outTensor)
    }

    fun inverse(inMaskTensor: FloatArray, outStereoPcm: FloatArray, isInstrumental: Boolean = false) {
        check(nativeHandle != 0L) { "VrDspEngine is closed" }
        require(inMaskTensor.size >= outputTensorSize)
        require(outStereoPcm.size >= roiSamples * 2)
        nativeInverse(nativeHandle, inMaskTensor, outStereoPcm, isInstrumental)
    }

    fun reset() {
        if (nativeHandle != 0L) {
            nativeReset(nativeHandle)
        }
    }

    override fun close() {
        if (nativeHandle != 0L) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }
}
