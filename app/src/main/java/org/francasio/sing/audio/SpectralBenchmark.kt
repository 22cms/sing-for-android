package org.francasio.sing.audio

import org.francasio.sing.audio.backend.InferenceBackend
import kotlin.math.sin

/** Benchmarks the same model-specific DSP and overlap-adjusted step used by playback. */
internal object SpectralBenchmark {
    /**
     * A benchmark timing is only meaningful if the provider produced real audio.
     * Logs vocals/accompaniment level plus the reconstruction error of
     * vocals+accompaniment against the mixture, so a silent, NaN or misaligned
     * result is visible per backend. The synthesis block lands 1536 samples behind
     * the input block, which the comparison accounts for.
     */
    private fun logOutputSanity(
        vocals: FloatArray,
        accompaniment: FloatArray,
        mixture: FloatArray
    ) {
        fun level(pcm: FloatArray): Pair<Float, Float> {
            var sumSq = 0.0
            var peak = 0.0f
            for (v in pcm) {
                val a = kotlin.math.abs(v)
                if (a > peak) peak = a
                sumSq += v.toDouble() * v.toDouble()
            }
            return kotlin.math.sqrt(sumSq / pcm.size.coerceAtLeast(1)).toFloat() to peak
        }

        var signal = 0.0
        var error = 0.0
        var finite = true
        for (n in BandscnetDsp.HISTORY until BandscnetDsp.BLOCK) {
            for (ch in 0..1) {
                val outIdx = n * 2 + ch
                val inIdx = (n - BandscnetDsp.HISTORY) * 2 + ch
                val reconstructed = vocals[outIdx] + accompaniment[outIdx]
                if (!reconstructed.isFinite() || !mixture[inIdx].isFinite()) finite = false
                val m = mixture[inIdx].toDouble()
                signal += m * m
                val e = m - reconstructed.toDouble()
                error += e * e
            }
        }
        val snr = if (error > 1e-20) 10.0 * kotlin.math.log10(signal / error) else 99.0
        val (vRms, vPeak) = level(vocals)
        val (aRms, aPeak) = level(accompaniment)
        android.util.Log.i(
            "AppleSing_Bench",
            "Band-SCNet output: vocals rms=" + "%.5f".format(java.util.Locale.US, vRms) +
                " acom rms=" + "%.5f".format(java.util.Locale.US, aRms) +
                " peak=" + "%.3f".format(java.util.Locale.US, maxOf(vPeak, aPeak)) +
                " reconSnr=" + "%.1f".format(java.util.Locale.US, snr) + "dB" +
                " finite=" + finite
        )
    }

    data class Result(
        val totalMs: Double, val forwardMs: Double, val inferenceMs: Double, val inverseMs: Double,
        val rtf: Double, val audioFrames: Int
    )

    fun run(backend: InferenceBackend): Result {
        val model = backend.modelInfo
        if (model.isBandScnet) return runBandScnet(backend)

        val stft = StftEngine()
        var vr: VrDspEngine? = null
        try {
            if (model.isVr3Band) vr = VrDspEngine()
            else stft.configure(model.fftSize, model.compensation, model.isInstrumental)
            val frames = vr?.chunkSamples ?: StftEngine.TOTAL_SAMPLES
            val input = FloatArray(frames * 2) { i ->
                (0.5 * sin(2.0 * Math.PI * 440.0 * (i / 2) / 44100.0)).toFloat()
            }
            val bins = backend.numBins
            val tensor = FloatArray(vr?.inputTensorSize ?: (4 * bins * StftEngine.N_FRAMES))
            val prediction = FloatArray(vr?.outputTensorSize ?: tensor.size)
            val output = FloatArray((vr?.roiSamples ?: frames) * 2)
            fun forward() {
                if (vr != null) vr.forward(input, tensor) else stft.forward(input, tensor, bins)
            }
            fun inverse() {
                if (vr != null) vr.inverse(prediction, output, isInstrumental = model.isInstrumental)
                else stft.inverse(prediction, output, bins)
            }
            forward()
            backend.run(tensor, prediction)
            inverse()
            var forwardNs = 0L
            var inferenceNs = 0L
            var inverseNs = 0L
            val iterations = 3
            repeat(iterations) {
                val start = System.nanoTime()
                forward()
                val afterForward = System.nanoTime()
                backend.run(tensor, prediction)
                val afterInference = System.nanoTime()
                inverse()
                val end = System.nanoTime()
                forwardNs += afterForward - start
                inferenceNs += afterInference - afterForward
                inverseNs += end - afterInference
            }
            val averageNs = (forwardNs + inferenceNs + inverseNs).toDouble() / iterations
            val hop = vr?.let { VrChunking.hopSamples(it.windowFrames) }
                ?: AiStemSeparationEngine.HOP_SAMPLES
            return Result(
                averageNs / 1_000_000.0, forwardNs / iterations / 1_000_000.0,
                inferenceNs / iterations / 1_000_000.0, inverseNs / iterations / 1_000_000.0,
                (hop / 44100.0) / (averageNs.coerceAtLeast(1.0) / 1_000_000_000.0), hop
            )
        } finally {
            vr?.close()
            stft.close()
        }
    }

    /**
     * Band-SCNet step used by playback: one 4096-sample block at 48 kHz,
     * analysis (8 x 2048 rFFT) -> 29-tensor inference -> 11-frame OLA synthesis.
     */
    private fun runBandScnet(backend: InferenceBackend): Result {
        val dsp = BandscnetDsp()
        try {
            val frames = BandscnetDsp.BLOCK
            val rate = BandscnetDsp.SAMPLE_RATE.toDouble()
            val input = FloatArray(frames * 2) { i ->
                (0.5 * sin(2.0 * Math.PI * 440.0 * (i / 2) / rate)).toFloat()
            }
            val tensor = FloatArray(BandscnetDsp.INPUT_SIZE)
            val prediction = FloatArray(BandscnetDsp.OUTPUT_SIZE)
            val output = FloatArray(frames * 2)
            val accompaniment = FloatArray(frames * 2)
            fun forward() = dsp.analyze(input, tensor)
            fun inverse() = dsp.synthesize(prediction, output, accompaniment)

            forward()
            backend.runBandscnet(tensor, prediction)
            inverse()

            var forwardNs = 0L
            var inferenceNs = 0L
            var inverseNs = 0L
            // One Band-SCNet block is only 85 ms of audio and the first timed calls
            // can still pay lazy runtime setup, so average over more iterations.
            val iterations = 10
            repeat(iterations) {
                val start = System.nanoTime()
                forward()
                val afterForward = System.nanoTime()
                backend.runBandscnet(tensor, prediction)
                val afterInference = System.nanoTime()
                inverse()
                val end = System.nanoTime()
                forwardNs += afterForward - start
                inferenceNs += afterInference - afterForward
                inverseNs += end - afterInference
            }
            val averageNs = (forwardNs + inferenceNs + inverseNs).toDouble() / iterations
            logOutputSanity(output, accompaniment, input)
            return Result(
                averageNs / 1_000_000.0, forwardNs / iterations / 1_000_000.0,
                inferenceNs / iterations / 1_000_000.0, inverseNs / iterations / 1_000_000.0,
                (frames / rate) / (averageNs.coerceAtLeast(1.0) / 1_000_000_000.0), frames
            )
        } finally {
            dsp.close()
        }
    }
}
