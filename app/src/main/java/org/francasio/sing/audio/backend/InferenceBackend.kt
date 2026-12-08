package org.francasio.sing.audio.backend

import org.francasio.sing.audio.BandscnetDsp
import org.francasio.sing.util.ModelLoader

interface InferenceBackend : AutoCloseable {
    val providerName: String
    val shortProviderName: String
    val modelInfo: ModelLoader.ModelInfo

    val numBins: Int
        get() = modelInfo.numBins

    fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        throw UnsupportedOperationException("STFT inference not supported by this backend")
    }

    fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        throw UnsupportedOperationException("Time-domain inference not supported by this backend")
    }

    /**
     * One Oppo Band-SCNet block: the main spectral tensor plus the 28 recurrent
     * state tensors. [spectralIn] is [BandscnetDsp.INPUT_SIZE] in model layout and
     * [spectralOut] is [BandscnetDsp.OUTPUT_SIZE]; the state tensors stay inside the
     * backend and are ping-ponged across calls, so [resetStates] clears them.
     */
    fun runBandscnet(spectralIn: FloatArray, spectralOut: FloatArray) {
        throw UnsupportedOperationException("Band-SCNet inference not supported by this backend")
    }

    fun resetStates() {}
}
