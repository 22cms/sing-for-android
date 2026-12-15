#include "bandscnet_dsp.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <stdexcept>

namespace sing {

namespace {
constexpr int kLanes = 2;   // 0 = vocals (group 0), 1 = accompaniment (groups 1..3)
constexpr int kChannels = 2;
constexpr int kOlaFrames = BandscnetDsp::FRAMES + 3;   // 11
} // namespace

BandscnetDsp::BandscnetDsp() {
    fwd_ = kiss_fftr_alloc(N_FFT, 0, nullptr, nullptr);
    inv_ = kiss_fftr_alloc(N_FFT, 1, nullptr, nullptr);
    if (!fwd_ || !inv_) {
        if (fwd_) kiss_fftr_free(fwd_);
        if (inv_) kiss_fftr_free(inv_);
        fwd_ = nullptr;
        inv_ = nullptr;
        throw std::runtime_error("Failed to allocate Band-SCNet FFT plans");
    }

    window_.resize(N_FFT);
    for (int n = 0; n < N_FFT; ++n) {
        // Symmetric Hamming, computed in double then stored as float32 to match
        // numpy.hamming(2048).astype(numpy.float32).
        const double w = 0.54 - 0.46 * std::cos(2.0 * M_PI * n / (N_FFT - 1));
        window_[n] = static_cast<float>(w);
    }

    denom_.assign(OLA_LEN, 0.0f);
    for (int j = 0; j < kOlaFrames; ++j) {
        const int start = j * HOP;
        for (int i = 0; i < N_FFT; ++i) {
            const double w = static_cast<double>(window_[i]);
            denom_[start + i] = static_cast<float>(static_cast<double>(denom_[start + i]) + w * w);
        }
    }

    history_.assign(HISTORY * kChannels, 0.0f);
    prev_frames_.assign(kLanes * 3 * kChannels * N_FFT, 0.0f);
    ola_.assign(static_cast<size_t>(OLA_LEN) * kLanes * kChannels, 0.0);
    scratch_.assign((HISTORY + BLOCK) * kChannels, 0.0f);
    fft_in_.assign(N_FFT, 0.0f);
    fft_cpx_.assign(N_FFT / 2 + 1, kiss_fft_cpx{0.0f, 0.0f});
}

BandscnetDsp::~BandscnetDsp() {
    if (fwd_) kiss_fftr_free(fwd_);
    if (inv_) kiss_fftr_free(inv_);
}

void BandscnetDsp::reset() {
    std::memset(history_.data(), 0, history_.size() * sizeof(float));
    std::memset(prev_frames_.data(), 0, prev_frames_.size() * sizeof(float));
}

void BandscnetDsp::analyze(const float* pcm, float* tensor) {
    std::memcpy(scratch_.data(), history_.data(), history_.size() * sizeof(float));
    std::memcpy(scratch_.data() + HISTORY * kChannels, pcm, BLOCK * kChannels * sizeof(float));

    constexpr int kInStride = FRAMES * PLANES_IN;
    for (int t = 0; t < FRAMES; ++t) {
        const int offset = t * HOP;
        for (int ch = 0; ch < kChannels; ++ch) {
            for (int i = 0; i < N_FFT; ++i) {
                fft_in_[i] = scratch_[static_cast<size_t>(offset + i) * kChannels + ch] * window_[i];
            }
            kiss_fftr(fwd_, fft_in_.data(), fft_cpx_.data());
            const int plane = t * PLANES_IN + ch * 2;
            for (int k = 0; k < BINS; ++k) {
                float* dst = tensor + k * kInStride + plane;
                dst[0] = fft_cpx_[k].r;
                dst[1] = fft_cpx_[k].i;
            }
        }
    }

    std::memcpy(history_.data(),
                scratch_.data() + static_cast<size_t>(HISTORY + BLOCK - HISTORY) * kChannels,
                history_.size() * sizeof(float));
}

void BandscnetDsp::synthesize(const float* tensor, float* vocals, float* accompaniment) {
    constexpr int kOutStride = FRAMES * PLANES_OUT;
    constexpr double kInvN = 1.0 / static_cast<double>(N_FFT);
    std::fill(ola_.begin(), ola_.end(), 0.0);

    // 1. Cached last three frames of the previous block at hops 0, 512, 1024.
    for (int lane = 0; lane < kLanes; ++lane) {
        for (int ch = 0; ch < kChannels; ++ch) {
            for (int j = 0; j < 3; ++j) {
                const float* src = prev_frames_.data() + ((lane * 3 + j) * kChannels + ch) * N_FFT;
                double* dst = ola_.data() + static_cast<size_t>(j * HOP) * kLanes * kChannels
                              + lane * kChannels + ch;
                for (int i = 0; i < N_FFT; ++i) {
                    dst[static_cast<size_t>(i) * kLanes * kChannels] += src[i];
                }
            }
        }
    }

    // 2. Right inverse FFT of the 8 predicted frames, windowed and overlap-added
    //    at hops 1536..5120, then cached for the next block.
    for (int t = 0; t < FRAMES; ++t) {
        for (int ch = 0; ch < kChannels; ++ch) {
            for (int lane = 0; lane < kLanes; ++lane) {
                for (int k = 0; k < BINS; ++k) {
                    int plane = t * PLANES_OUT + lane * 4 + ch * 2;
                    if (lane == 1) {
                        // Accompaniment = group 1 + group 2 + group 3, summed in
                        // the spectral domain (equivalent to summing waveforms).
                        float re = tensor[k * kOutStride + plane];
                        float im = tensor[k * kOutStride + plane + 1];
                        for (int g = 2; g <= 3; ++g) {
                            int p = t * PLANES_OUT + g * 4 + ch * 2;
                            re += tensor[k * kOutStride + p];
                            im += tensor[k * kOutStride + p + 1];
                        }
                        fft_cpx_[k].r = re;
                        fft_cpx_[k].i = im;
                    } else {
                        fft_cpx_[k].r = tensor[k * kOutStride + plane];
                        fft_cpx_[k].i = tensor[k * kOutStride + plane + 1];
                    }
                }
                fft_cpx_[BINS].r = 0.0f;   // zero Nyquist bin, as in the reference
                fft_cpx_[BINS].i = 0.0f;
                kiss_fftri(inv_, fft_cpx_.data(), fft_in_.data());

                const int start = (t + 3) * HOP;
                double* dst = ola_.data() + static_cast<size_t>(start) * kLanes * kChannels
                              + lane * kChannels + ch;
                for (int i = 0; i < N_FFT; ++i) {
                    const float frame = static_cast<float>(static_cast<double>(fft_in_[i]) * kInvN)
                                        * window_[i];
                    dst[static_cast<size_t>(i) * kLanes * kChannels] += frame;
                    if (t >= FRAMES - 3) {
                        prev_frames_[((lane * 3 + (t - (FRAMES - 3))) * kChannels + ch) * N_FFT + i] = frame;
                    }
                }
            }
        }
    }

    // 3. Normalise by the sum of the 11 shifted squared windows and extract
    //    samples [HISTORY, HISTORY + BLOCK) of the OLA buffer.
    for (int lane = 0; lane < kLanes; ++lane) {
        float* out = lane == 0 ? vocals : accompaniment;
        if (!out) continue;
        for (int ch = 0; ch < kChannels; ++ch) {
            const double* src = ola_.data() + lane * kChannels + ch;
            for (int n = HISTORY; n < HISTORY + BLOCK; ++n) {
                const double den = static_cast<double>(denom_[n]);
                const double value = src[static_cast<size_t>(n) * kLanes * kChannels];
                out[static_cast<size_t>(n - HISTORY) * kChannels + ch] =
                        static_cast<float>(den > 1e-12 ? value / den : 0.0);
            }
        }
    }
}

} // namespace sing
