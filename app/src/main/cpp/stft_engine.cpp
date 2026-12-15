#include "stft_engine.h"
#include <cstring>
#include <algorithm>
#include <cmath>
#include <stdexcept>

namespace sing {

constexpr float TWO_PI = 6.28318530717958647692f;

StftEngine::StftEngine() : stop_(false), active_tasks_(0) {
    center_forward_ = kiss_fftr_alloc(2048, 0, nullptr, nullptr);
    center_inverse_ = kiss_fftr_alloc(2048, 1, nullptr, nullptr);
    if (!center_forward_ || !center_inverse_) {
        if (center_forward_) kiss_fftr_free(center_forward_);
        if (center_inverse_) kiss_fftr_free(center_inverse_);
        center_forward_ = nullptr;
        center_inverse_ = nullptr;
        throw std::runtime_error("Failed to allocate center-cut FFT plans");
    }
    cc_fin_.assign(2048, 0.0f);
    cc_fout_.assign(2048, 0.0f);
    cc_window_.resize(2048);
    for (int n = 0; n < 2048; ++n) {
        cc_window_[n] = 0.5f * (1.0f - std::cos(TWO_PI * n / 2048.0f));
    }
    cc_left_.assign(2048 / 2 + 1, kiss_fft_cpx{0.0f, 0.0f});
    cc_right_.assign(2048 / 2 + 1, kiss_fft_cpx{0.0f, 0.0f});
    cc_center_.assign(2048 / 2 + 1, kiss_fft_cpx{0.0f, 0.0f});

    init_tables(n_fft_);

    for (int w = 0; w < NUM_STFT_WORKERS; ++w) {
        cfgs_forward_[w] = kiss_fftr_alloc(n_fft_, 0, nullptr, nullptr);
        cfgs_inverse_[w] = kiss_fftr_alloc(n_fft_, 1, nullptr, nullptr);
        worker_fin_r_[w].resize(n_fft_);
        worker_fout_c_[w].resize(n_fft_ / 2 + 1);
        worker_fin_c_[w].resize(n_fft_ / 2 + 1);
        worker_fout_r_[w].resize(n_fft_);
        worker_padded_out_[w].resize(padded_samples_);
    }

    for (int i = 0; i < NUM_STFT_WORKERS; ++i) {
        workers_.emplace_back([this]() {
            while (true) {
                std::function<void()> task;
                {
                    std::unique_lock<std::mutex> lock(queue_mutex_);
                    cv_task_.wait(lock, [this]() { return stop_ || !tasks_.empty(); });
                    if (stop_ && tasks_.empty()) return;
                    task = std::move(tasks_.front());
                    tasks_.pop();
                }
                task();
                if (--active_tasks_ == 0) {
                    std::unique_lock<std::mutex> lock(queue_mutex_);
                    cv_done_.notify_all();
                }
            }
        });
    }
}

StftEngine::~StftEngine() {
    {
        std::unique_lock<std::mutex> lock(queue_mutex_);
        stop_ = true;
    }
    cv_task_.notify_all();
    for (auto& w : workers_) {
        if (w.joinable()) w.join();
    }
    for (int w = 0; w < NUM_STFT_WORKERS; ++w) {
        if (cfgs_forward_[w]) {
            kiss_fftr_free(cfgs_forward_[w]);
            cfgs_forward_[w] = nullptr;
        }
        if (cfgs_inverse_[w]) {
            kiss_fftr_free(cfgs_inverse_[w]);
            cfgs_inverse_[w] = nullptr;
        }
    }
    kiss_fftr_free(center_forward_);
    kiss_fftr_free(center_inverse_);
}

bool StftEngine::configure(int fft_size, float compensation, bool is_instrumental) {
    static_assert(MIN_FFT_SIZE > 0 && (MIN_FFT_SIZE % 2) == 0, "MIN_FFT_SIZE must be positive even");
    static_assert((MAX_FFT_SIZE % 2) == 0, "MAX_FFT_SIZE must be even");
    static_assert(MAX_FFT_SIZE / 2 <= TOTAL_SAMPLES - 1, "MAX_FFT_SIZE reflection pad must fit input");
    if (fft_size < MIN_FFT_SIZE || fft_size > MAX_FFT_SIZE || (fft_size & 1) != 0) {
        return false;
    }
    if (!std::isfinite(compensation) || compensation <= 0.0f) compensation = DEFAULT_COMPENSATION;

    wait_all();

    compensation_ = compensation;
    is_instrumental_ = is_instrumental;

    if (fft_size == n_fft_) {
        return true;
    }

    n_fft_ = fft_size;
    pad_samples_ = n_fft_ / 2;
    padded_samples_ = TOTAL_SAMPLES + 2 * pad_samples_;

    init_tables(n_fft_);

    for (int w = 0; w < NUM_STFT_WORKERS; ++w) {
        if (cfgs_forward_[w]) kiss_fftr_free(cfgs_forward_[w]);
        if (cfgs_inverse_[w]) kiss_fftr_free(cfgs_inverse_[w]);
        cfgs_forward_[w] = kiss_fftr_alloc(n_fft_, 0, nullptr, nullptr);
        cfgs_inverse_[w] = kiss_fftr_alloc(n_fft_, 1, nullptr, nullptr);
        worker_fin_r_[w].resize(n_fft_);
        worker_fout_c_[w].resize(n_fft_ / 2 + 1);
        worker_fin_c_[w].resize(n_fft_ / 2 + 1);
        worker_fout_r_[w].resize(n_fft_);
        worker_padded_out_[w].resize(padded_samples_);
    }
    return true;
}

bool StftEngine::isValidNumBins(int num_bins) const {
    return num_bins >= 3 && num_bins <= MAX_N_BINS && num_bins <= n_fft_ / 2 + 1;
}

bool StftEngine::isValidCenterBins(int num_bins) const {
    return num_bins >= 1 && num_bins <= MAX_N_BINS && num_bins <= n_fft_ / 2 + 1;
}

// JamesDSP-style center estimate, with a quadrature side copy mixed into the
// residual. A plain L-R residual has zero mono sum; rotating the side by 90
// degrees gives it a mono component without favoring the left or right channel.
// DC/Nyquist cannot be rotated (they must remain real).
static void center_cut_bin(float lr, float li, float rr, float ri,
                           float mono_gain, float& out_r, float& out_i) {
    const float sum_r = lr + rr, sum_i = li + ri;
    const float diff_r = lr - rr, diff_i = li - ri;
    const float sum_sq = sum_r * sum_r + sum_i * sum_i;
    const float diff_sq = diff_r * diff_r + diff_i * diff_i;
    const float ratio = std::sqrt(diff_sq / std::max(sum_sq, 1e-12f));
    const float alpha = 0.5f * (1.0f - std::min(1.0f, ratio));
    // Side = (L-R)/2; i * Side = (-ImSide, ReSide).
    out_r = alpha * sum_r + mono_gain * 0.5f * diff_i;
    out_i = alpha * sum_i - mono_gain * 0.5f * diff_r;
}

void StftEngine::centerCutTensor(float* tensor, int num_bins) {
    if (!isValidCenterBins(num_bins)) return;
    const int plane = num_bins * N_FRAMES;
    const int nyquist = n_fft_ / 2;
    for (int bin = 0; bin < num_bins; ++bin) {
        const float gain = (bin == 0 || bin == nyquist) ? 0.0f : 0.85f;
        for (int frame = 0; frame < N_FRAMES; ++frame) {
            const int i = bin * N_FRAMES + frame;
            float r, im;
            center_cut_bin(tensor[i], tensor[plane + i],
                           tensor[2 * plane + i], tensor[3 * plane + i], gain, r, im);
            tensor[i] = tensor[2 * plane + i] = r;
            tensor[plane + i] = tensor[3 * plane + i] = im;
        }
    }
}

void StftEngine::centerCutPcm(const float* pcm, float* out, int frames) {
    constexpr int fft = 2048, hop = 512, pad = fft / 2;
    if (frames <= 1) return;
    const int padded = frames + 2 * pad;
    for (int ch = 0; ch < 2; ++ch) {
        if (cc_input_[ch].size() < static_cast<size_t>(padded)) cc_input_[ch].resize(padded);
    }
    if (cc_accum_.size() < static_cast<size_t>(padded)) cc_accum_.resize(padded, 0.0f);
    if (cc_norm_.size() < static_cast<size_t>(padded)) cc_norm_.resize(padded, 0.0f);
    float* input0 = cc_input_[0].data();
    float* input1 = cc_input_[1].data();
    float* accum = cc_accum_.data();
    float* norm = cc_norm_.data();
    float* fin = cc_fin_.data();
    float* fout = cc_fout_.data();
    const float* window = cc_window_.data();
    kiss_fft_cpx* left = cc_left_.data();
    kiss_fft_cpx* right = cc_right_.data();
    kiss_fft_cpx* center = cc_center_.data();
    std::fill_n(accum, padded, 0.0f);
    std::fill_n(norm, padded, 0.0f);
    const long long period = 2LL * (frames - 1);
    for (int i = 0; i < padded; ++i) {
        long long pos = (long long)i - pad;
        long long p = pos % period;
        if (p < 0) p += period;
        if (p >= frames) p = period - p;
        const int idx = (int)p;
        input0[i] = pcm[2 * idx];
        input1[i] = pcm[2 * idx + 1];
    }
    for (int start = 0; start + fft <= padded; start += hop) {
        for (int n = 0; n < fft; ++n) {
            fin[n] = input0[start + n] * window[n];
        }
        kiss_fftr(center_forward_, fin, left);
        for (int n = 0; n < fft; ++n) {
            fin[n] = input1[start + n] * window[n];
        }
        kiss_fftr(center_forward_, fin, right);
        for (int bin = 0; bin <= pad; ++bin) {
            const float gain = (bin == 0 || bin == pad) ? 0.0f : 0.85f;
            center_cut_bin(left[bin].r, left[bin].i, right[bin].r, right[bin].i,
                           gain, center[bin].r, center[bin].i);
        }
        kiss_fftri(center_inverse_, center, fout);
        for (int n = 0; n < fft; ++n) {
            accum[start + n] += fout[n] * window[n];
            norm[start + n] += window[n] * window[n];
        }
    }
    for (int i = 0; i < frames; ++i) {
        const int s = pad + i;
        // kiss_fftri is unnormalized; identical mono center in both channels.
        const float v = norm[s] > 1e-8f ? accum[s] / (norm[s] * fft) : 0.0f;
        out[2 * i] = out[2 * i + 1] = std::isfinite(v) ? v : 0.0f;
    }
}

void StftEngine::submit(std::function<void()> task) {
    {
        std::unique_lock<std::mutex> lock(queue_mutex_);
        tasks_.push(std::move(task));
        ++active_tasks_;
    }
    cv_task_.notify_one();
}

void StftEngine::wait_all() {
    std::unique_lock<std::mutex> lock(queue_mutex_);
    cv_done_.wait(lock, [this]() { return active_tasks_ == 0 && tasks_.empty(); });
}

void StftEngine::init_tables(int n_fft) {
    n_fft_ = n_fft;
    pad_samples_ = n_fft_ / 2;
    padded_samples_ = TOTAL_SAMPLES + 2 * pad_samples_;

    // 1. Periodic Hanning window matching torch.hann_window(n_fft, periodic=True)
    window_.resize(n_fft_);
    for (int n = 0; n < n_fft_; ++n) {
        window_[n] = 0.5f * (1.0f - std::cos(TWO_PI * n / static_cast<float>(n_fft_)));
    }

    // 2. Precompute exact overlap-add window sum and inverse normalization table
    std::vector<float> ola_window_sum(padded_samples_, 0.0f);
    for (int t = 0; t < N_FRAMES; ++t) {
        int start_sample = t * HOP_LENGTH;
        for (int n = 0; n < n_fft_; ++n) {
            ola_window_sum[start_sample + n] += window_[n] * window_[n];
        }
    }

    ola_inv_norm_.resize(padded_samples_);
    for (int s = 0; s < padded_samples_; ++s) {
        if (ola_window_sum[s] > 1e-8f) {
            ola_inv_norm_[s] = 1.0f / (ola_window_sum[s] * static_cast<float>(n_fft_));
        } else {
            ola_inv_norm_[s] = 0.0f;
        }
    }

    // 3. Preallocate reflection padding buffers
    padded_input_[0].resize(padded_samples_);
    padded_input_[1].resize(padded_samples_);
}

void StftEngine::forward(const float* stereo_pcm, float* out_tensor, int num_bins) {
    if (!stereo_pcm || !out_tensor || !isValidNumBins(num_bins)) return;

    const int pad = pad_samples_;
    // Apply PyTorch center=True reflect padding for both stereo channels
    for (int ch = 0; ch < 2; ++ch) {
        float* pin = padded_input_[ch].data();
        for (int k = 0; k < pad; ++k) {
            pin[pad - 1 - k] = stereo_pcm[(1 + k) * 2 + ch];
        }
        for (int i = 0; i < TOTAL_SAMPLES; ++i) {
            pin[pad + i] = stereo_pcm[i * 2 + ch];
        }
        for (int k = 0; k < pad; ++k) {
            pin[pad + TOTAL_SAMPLES + k] = stereo_pcm[(TOTAL_SAMPLES - 2 - k) * 2 + ch];
        }
    }

    // Dispatch STFT frames across worker threads (512 total frames / NUM_STFT_WORKERS)
    const int total_tasks = 2 * N_FRAMES; // 512
    const int frames_per_worker = total_tasks / NUM_STFT_WORKERS; // 128
    const int n_fft = n_fft_;
    const bool is_inst = is_instrumental_;

    for (int w = 0; w < NUM_STFT_WORKERS; ++w) {
        submit([this, w, frames_per_worker, num_bins, n_fft, is_inst, out_tensor]() {
            const int start_task = w * frames_per_worker;
            const int end_task = start_task + frames_per_worker;
            float* fin_r = worker_fin_r_[w].data();
            kiss_fft_cpx* fout_c = worker_fout_c_[w].data();
            const float* win = window_.data();

            for (int task = start_task; task < end_task; ++task) {
                const int ch = task / N_FRAMES;
                const int t = task % N_FRAMES;
                const int re_ch = ch * 2;
                const int im_ch = ch * 2 + 1;
                const int start_sample = t * HOP_LENGTH;
                const float* pin = padded_input_[ch].data() + start_sample;

                for (int n = 0; n < n_fft; ++n) {
                    fin_r[n] = pin[n] * win[n];
                }

                kiss_fftr(cfgs_forward_[w], fin_r, fout_c);

                float* out_re = &out_tensor[re_ch * (num_bins * N_FRAMES) + t];
                float* out_im = &out_tensor[im_ch * (num_bins * N_FRAMES) + t];

                int start_bin = 0;
                if (!is_inst) {
                    // UVR MDX-NET zeroes bins 0, 1, 2 only for vocal models
                    const int zero_bins = std::min(3, num_bins);
                    for (int bin = 0; bin < zero_bins; ++bin) {
                        out_re[bin * N_FRAMES] = 0.0f;
                        out_im[bin * N_FRAMES] = 0.0f;
                    }
                    start_bin = zero_bins;
                }

                // Store bins start_bin..num_bins-1 into tensor
                for (int bin = start_bin; bin < num_bins; ++bin) {
                    out_re[bin * N_FRAMES] = fout_c[bin].r;
                    out_im[bin * N_FRAMES] = fout_c[bin].i;
                }
            }
        });
    }

    wait_all();
}

void StftEngine::inverse(const float* in_tensor, float* out_stereo_pcm, int num_bins) {
    if (!in_tensor || !out_stereo_pcm || !isValidNumBins(num_bins)) return;

    const int total_tasks = 2 * N_FRAMES; // 512
    const int frames_per_worker = total_tasks / NUM_STFT_WORKERS; // 128
    const int n_fft = n_fft_;
    const int padded_samples = padded_samples_;
    const int pad = pad_samples_;
    const float comp = compensation_;

    for (int w = 0; w < NUM_STFT_WORKERS; ++w) {
        submit([this, w, frames_per_worker, num_bins, n_fft, padded_samples, in_tensor]() {
            const int start_task = w * frames_per_worker;
            const int end_task = start_task + frames_per_worker;
            float* pout = worker_padded_out_[w].data();
            std::fill(pout, pout + padded_samples, 0.0f);

            kiss_fft_cpx* fin_c = worker_fin_c_[w].data();
            float* fout_r = worker_fout_r_[w].data();
            const float* win = window_.data();
            const int nyquist = n_fft / 2;
            const int copy_bins = std::min(num_bins, nyquist + 1);

            for (int task = start_task; task < end_task; ++task) {
                const int ch = task / N_FRAMES;
                const int t = task % N_FRAMES;
                const int re_ch = ch * 2;
                const int im_ch = ch * 2 + 1;
                const int start_sample = t * HOP_LENGTH;
                const float* in_re = &in_tensor[re_ch * (num_bins * N_FRAMES) + t];
                const float* in_im = &in_tensor[im_ch * (num_bins * N_FRAMES) + t];

                // Bin 0 (DC)
                fin_c[0].r = in_re[0];
                fin_c[0].i = 0.0f;

                // Bins 1..copy_bins-1 (model predictions)
                for (int bin = 1; bin < copy_bins; ++bin) {
                    fin_c[bin].r = in_re[bin * N_FRAMES];
                    fin_c[bin].i = in_im[bin * N_FRAMES];
                }

                // Zero-pad cutoff frequencies: bins copy_bins .. n_fft / 2 (Nyquist)
                for (int bin = copy_bins; bin <= nyquist; ++bin) {
                    fin_c[bin].r = 0.0f;
                    fin_c[bin].i = 0.0f;
                }

                kiss_fftri(cfgs_inverse_[w], fin_c, fout_r);

                // Apply synthesis window and accumulate into worker's padded buffer
                for (int n = 0; n < n_fft; ++n) {
                    pout[start_sample + n] += fout_r[n] * win[n];
                }
            }
        });
    }

    wait_all();

    // Exact Overlap-Add Normalization and extract central TOTAL_SAMPLES:
    // Worker 0 & 1 -> Left Channel, Worker 2 & 3 -> Right Channel
    const float* norm = ola_inv_norm_.data();
    for (int ch = 0; ch < 2; ++ch) {
        const int w0 = ch * 2;
        const int w1 = ch * 2 + 1;
        const float* p0 = worker_padded_out_[w0].data();
        const float* p1 = worker_padded_out_[w1].data();

        for (int i = 0; i < TOTAL_SAMPLES; ++i) {
            const int s = pad + i;
            out_stereo_pcm[i * 2 + ch] = (p0[s] + p1[s]) * norm[s] * comp;
        }
    }
}

} // namespace sing
