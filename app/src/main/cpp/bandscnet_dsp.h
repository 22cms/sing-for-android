#pragma once

#include <vector>
#include "kiss_fft.h"
#include "kiss_fftr.h"

namespace sing {

/**
 * Oppo Band-SCNet streaming STFT front/back end.
 *
 * Contract recovered from the ColorOS native library and implemented by
 * extracted_bandscnet/spectral_wrapper.py:
 *   48 kHz stereo, real FFT 2048, hop 512, symmetric Hamming window
 *   (0.54 - 0.46*cos(2*pi*n/2047)), bins 0..1023 (Nyquist dropped),
 *   8 new frames per call (4096 samples), 1536-sample analysis history.
 *
 * Tensor layout is the ONNX/MNN graph layout for the model file used by the
 * app (band_scnet.onnx / band_scnet.mnn), i.e. the NHWC graph permuted to
 * NCHW: index = bin * (frames * planes) + frame * planes + plane.
 *   4 input planes : L.real, L.imag, R.real, R.imag
 *   16 output planes: 4 groups x (L.real, L.imag, R.real, R.imag)
 *
 * Synthesis uses the last 3 predicted frames of the previous block plus the 8
 * current frames (11 windows), overlap-add at hop 512, and division by the sum
 * of the 11 squared windows. The extracted 4096 samples correspond to the same
 * input block, so the model has 1536 samples (32 ms) of latency.
 */
class BandscnetDsp {
public:
    static constexpr int N_FFT = 2048;
    static constexpr int HOP = 512;
    static constexpr int FRAMES = 8;
    static constexpr int BINS = 1024;
    static constexpr int HISTORY = 1536;
    static constexpr int BLOCK = HOP * FRAMES;              // 4096
    static constexpr int PLANES_IN = 4;
    static constexpr int PLANES_OUT = 16;
    static constexpr int INPUT_SIZE = BINS * FRAMES * PLANES_IN;    // 131072
    static constexpr int OUTPUT_SIZE = BINS * FRAMES * PLANES_OUT;  // 524288
    static constexpr int OLA_LEN = (FRAMES + 3 - 1) * HOP + N_FFT;  // 7168

    BandscnetDsp();
    ~BandscnetDsp();

    BandscnetDsp(const BandscnetDsp&) = delete;
    BandscnetDsp& operator=(const BandscnetDsp&) = delete;

    /** Zero the analysis history and the previous-frame synthesis cache. */
    void reset();

    /** Interleaved stereo PCM [BLOCK*2] -> model input tensor [INPUT_SIZE]. */
    void analyze(const float* pcm, float* tensor);

    /**
     * Model output tensor [OUTPUT_SIZE] -> interleaved stereo PCM [BLOCK*2].
     * `vocals` receives group 0; `accompaniment` (may be null) receives
     * groups 1+2+3 summed in the spectral domain.
     */
    void synthesize(const float* tensor, float* vocals, float* accompaniment);

private:
    kiss_fftr_cfg fwd_ = nullptr;
    kiss_fftr_cfg inv_ = nullptr;

    std::vector<float> window_;      // N_FFT
    std::vector<float> denom_;       // OLA_LEN
    std::vector<float> history_;     // HISTORY * 2
    std::vector<float> prev_frames_; // 2 lanes * 3 frames * 2 channels * N_FFT
    std::vector<double> ola_;        // OLA_LEN * 2 lanes * 2 channels
    std::vector<float> scratch_;     // HISTORY + BLOCK samples, stereo
    std::vector<float> fft_in_;      // N_FFT
    std::vector<kiss_fft_cpx> fft_cpx_;   // N_FFT/2 + 1
};

} // namespace sing
