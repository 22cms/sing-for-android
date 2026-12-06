package org.francasio.sing.audio

class PitchShiftEngine(sampleRate: Int = 44100, channels: Int = 2) : AutoCloseable {

    companion object {
        init {
            StftEngine.ensureNativeLoaded()
        }

        @JvmStatic
        private external fun nativeCreate(sampleRate: Int, channels: Int): Long

        @JvmStatic
        private external fun nativeDestroy(handle: Long)

        @JvmStatic
        private external fun nativeConfigure(
            handle: Long,
            semitones: Float,
            preserveVocalFormants: Boolean,
            ecoMode: Boolean,
            enabled: Boolean
        )

        @JvmStatic
        private external fun nativeReset(handle: Long)

        @JvmStatic
        private external fun nativeProcessSingle(
            handle: Long,
            inInterleaved: FloatArray?,
            inFrames: Int,
            outInterleaved: FloatArray,
            maxOutFrames: Int,
            isFinal: Boolean
        ): Int

        @JvmStatic
        private external fun nativeProcessDual(
            handle: Long,
            instInterleaved: FloatArray?,
            vocalInterleaved: FloatArray?,
            inFrames: Int,
            instGain: Float,
            vocalGain: Float,
            outInterleaved: FloatArray,
            maxOutFrames: Int,
            isFinal: Boolean
        ): Int

        @JvmStatic
        private external fun nativeProcessTriple(
            handle: Long,
            instInterleaved: FloatArray?,
            vocalInterleaved: FloatArray?,
            sideInterleaved: FloatArray?,
            inFrames: Int,
            instGain: Float,
            vocalGain: Float,
            sideGain: Float,
            outInterleaved: FloatArray,
            maxOutFrames: Int,
            isFinal: Boolean
        ): Int

        @JvmStatic
        private external fun nativePendingFrames(handle: Long): Int

        @JvmStatic
        private external fun nativeHasPendingOutput(handle: Long): Boolean

        @JvmStatic
        private external fun nativeIsActive(handle: Long): Boolean
    }

    private var handle: Long = nativeCreate(sampleRate, channels)

    fun configure(semitones: Float, preserveVocalFormants: Boolean, ecoMode: Boolean, enabled: Boolean): Boolean {
        if (handle == 0L) return false
        nativeConfigure(handle, semitones, preserveVocalFormants, ecoMode, enabled)
        return nativeIsActive(handle)
    }

    fun isActive(): Boolean = handle != 0L && nativeIsActive(handle)

    fun reset() {
        if (handle != 0L) {
            nativeReset(handle)
        }
    }

    fun processSingle(
        inInterleaved: FloatArray?,
        inFrames: Int,
        outInterleaved: FloatArray,
        maxOutFrames: Int,
        isFinal: Boolean
    ): Int {
        if (handle == 0L) return 0
        return nativeProcessSingle(handle, inInterleaved, inFrames, outInterleaved, maxOutFrames, isFinal)
    }

    fun processDual(
        instInterleaved: FloatArray?,
        vocalInterleaved: FloatArray?,
        inFrames: Int,
        instGain: Float,
        vocalGain: Float,
        outInterleaved: FloatArray,
        maxOutFrames: Int,
        isFinal: Boolean
    ): Int {
        if (handle == 0L) return 0
        return nativeProcessDual(
            handle,
            instInterleaved,
            vocalInterleaved,
            inFrames,
            instGain,
            vocalGain,
            outInterleaved,
            maxOutFrames,
            isFinal
        )
    }

    fun processTriple(
        instInterleaved: FloatArray?,
        vocalInterleaved: FloatArray?,
        sideInterleaved: FloatArray?,
        inFrames: Int,
        instGain: Float,
        vocalGain: Float,
        sideGain: Float,
        outInterleaved: FloatArray,
        maxOutFrames: Int,
        isFinal: Boolean
    ): Int {
        if (handle == 0L) return 0
        return nativeProcessTriple(
            handle,
            instInterleaved,
            vocalInterleaved,
            sideInterleaved,
            inFrames,
            instGain,
            vocalGain,
            sideGain,
            outInterleaved,
            maxOutFrames,
            isFinal
        )
    }

    fun pendingFrames(): Int = if (handle != 0L) nativePendingFrames(handle) else 0

    fun hasPendingOutput(): Boolean = handle != 0L && nativeHasPendingOutput(handle)

    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }
}
