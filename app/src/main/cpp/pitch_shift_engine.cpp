#include "pitch_shift_engine.h"

#include <rubberband/RubberBandStretcher.h>

#include <algorithm>
#include <cmath>
#include <cstring>

#ifdef __ANDROID__
#include <android/log.h>
#include <pthread.h>
#define PLOG(...) __android_log_print(ANDROID_LOG_INFO, "AppleSing_Pitch", __VA_ARGS__)
#else
#define PLOG(...) ((void)0)
#endif

namespace sing {

namespace {

constexpr size_t kMaxProcessFrames = 32768;
constexpr size_t kPrimeChunkFrames = 2048;
constexpr int kRampSubBlockFrames = 256;

inline float sanitizeAndClamp(float v) {
    if (!std::isfinite(v)) return 0.0f;
    if (v > 1.0f) return 1.0f;
    if (v < -1.0f) return -1.0f;
    return v;
}

int buildStretcherOptions(bool ecoMode, bool preserveFormants) {
    using RB = RubberBand::RubberBandStretcher;
    return RB::OptionProcessRealTime
        | RB::OptionThreadingNever
        | RB::OptionChannelsTogether
        | RB::OptionPitchHighConsistency
        | RB::OptionWindowStandard
        | (ecoMode ? RB::OptionEngineFaster : RB::OptionEngineFiner)
        | (preserveFormants ? RB::OptionFormantPreserved : RB::OptionFormantShifted);
}

} // namespace

size_t PitchShiftEngine::StretcherSlot::fifoFrames() const {
    return (fifo.size() / 2) - fifoReadFrame;
}

void PitchShiftEngine::StretcherSlot::clearFifo() {
    fifo.clear();
    fifoReadFrame = 0;
}

void PitchShiftEngine::StretcherSlot::consumeFifo(size_t frames) {
    fifoReadFrame += frames;
    const size_t totalFrames = fifo.size() / 2;
    if (fifoReadFrame >= totalFrames) {
        fifo.clear();
        fifoReadFrame = 0;
    } else if (fifoReadFrame >= 4096) {
        fifo.erase(fifo.begin(), fifo.begin() + static_cast<std::ptrdiff_t>(fifoReadFrame * 2));
        fifoReadFrame = 0;
    }
}

void PitchShiftEngine::StretcherSlot::init(
    int sampleRate, int channels, int options, double pitchScale
) {
    stretcher = std::make_unique<RubberBand::RubberBandStretcher>(
        static_cast<size_t>(sampleRate),
        static_cast<size_t>(channels),
        options
    );
    stretcher->setMaxProcessSize(kMaxProcessFrames);
    stretcher->setTimeRatio(1.0);
    stretcher->setPitchScale(pitchScale);
    prime();
}

void PitchShiftEngine::StretcherSlot::reset(double pitchScale) {
    if (!stretcher) return;
    stretcher->reset();
    stretcher->setTimeRatio(1.0);
    stretcher->setPitchScale(pitchScale);
    prime();
}

void PitchShiftEngine::StretcherSlot::prime() {
    clearFifo();
    finalSent = false;
    ended = false;
    if (!stretcher) {
        discardRemaining = 0;
        return;
    }

    size_t padRemaining = stretcher->getPreferredStartPad();
    discardRemaining = stretcher->getStartDelay();

    if (inCh0.size() < kPrimeChunkFrames) {
        inCh0.assign(kPrimeChunkFrames, 0.0f);
        inCh1.assign(kPrimeChunkFrames, 0.0f);
    } else {
        std::fill_n(inCh0.data(), std::min(padRemaining, kPrimeChunkFrames), 0.0f);
        std::fill_n(inCh1.data(), std::min(padRemaining, kPrimeChunkFrames), 0.0f);
    }

    const float* zeroPtrs[2] = { inCh0.data(), inCh1.data() };
    while (padRemaining > 0) {
        const size_t chunk = std::min(padRemaining, kPrimeChunkFrames);
        stretcher->process(zeroPtrs, chunk, false);
        padRemaining -= chunk;
        drainStretcher();
    }
}

void PitchShiftEngine::StretcherSlot::deinterleave(const float* interleavedIn, int inFrames) {
    const size_t frames = static_cast<size_t>(std::max(0, inFrames));
    if (frames > inCh0.size()) {
        inCh0.resize(frames);
        inCh1.resize(frames);
    }
    for (size_t i = 0; i < frames; ++i) {
        inCh0[i] = interleavedIn[i * 2];
        inCh1[i] = interleavedIn[i * 2 + 1];
    }
}

void PitchShiftEngine::StretcherSlot::processChunk(int offsetFrames, int chunkFrames, bool isFinal) {
    if (!stretcher || ended) return;
    const bool sendFinal = isFinal && !finalSent;
    if (chunkFrames <= 0) {
        if (sendFinal) {
            const float* inPtrs[2] = { inCh0.data(), inCh1.data() };
            stretcher->process(inPtrs, 0, true);
            finalSent = true;
        }
        return;
    }

    size_t localOffset = 0;
    const size_t total = static_cast<size_t>(chunkFrames);
    while (localOffset < total) {
        const size_t chunk = std::min(kMaxProcessFrames, total - localOffset);
        const bool lastChunk = (localOffset + chunk == total);
        const float* ptrs[2] = {
            inCh0.data() + offsetFrames + localOffset,
            inCh1.data() + offsetFrames + localOffset
        };
        stretcher->process(ptrs, chunk, sendFinal && lastChunk);
        localOffset += chunk;
    }
    if (sendFinal) finalSent = true;
}

void PitchShiftEngine::StretcherSlot::drainStretcher() {
    if (!stretcher || ended) return;
    while (true) {
        const int avail = stretcher->available();
        if (avail < 0) {
            ended = true;
            break;
        }
        if (avail == 0) break;

        const size_t chunk = static_cast<size_t>(avail);
        if (outCh0.size() < chunk) {
            outCh0.resize(chunk);
            outCh1.resize(chunk);
        }
        float* outPtrs[2] = { outCh0.data(), outCh1.data() };
        const size_t got = stretcher->retrieve(outPtrs, chunk);
        if (got == 0) break;

        const size_t skip = std::min(discardRemaining, got);
        discardRemaining -= skip;
        if (got > skip) {
            const size_t keep = got - skip;
            const size_t prevSize = fifo.size();
            fifo.resize(prevSize + keep * 2);
            float* dst = fifo.data() + prevSize;
            for (size_t i = 0; i < keep; ++i) {
                dst[i * 2] = outCh0[skip + i];
                dst[i * 2 + 1] = outCh1[skip + i];
            }
        }
    }
}

void PitchShiftEngine::StretcherSlot::processWithSteps(
    const float* interleavedIn,
    int inFrames,
    const std::vector<RampStep>& steps,
    bool useSteps,
    bool isFinal
) {
    if (!stretcher || ended) return;

    if (inFrames > 0) {
        deinterleave(interleavedIn, inFrames);
        if (!useSteps || steps.empty()) {
            processChunk(0, inFrames, isFinal);
            drainStretcher();
        } else {
            const size_t count = steps.size();
            for (size_t i = 0; i < count; ++i) {
                const RampStep& step = steps[i];
                stretcher->setPitchScale(step.scale);
                const bool last = (i + 1 == count);
                processChunk(step.offset, step.frames, isFinal && last);
                drainStretcher();
            }
        }
    } else if (isFinal) {
        processChunk(0, 0, true);
        drainStretcher();
    }
}

PitchShiftEngine::PitchShiftEngine(int sampleRate, int channels)
    : sampleRate_(sampleRate), channels_(channels) {}

PitchShiftEngine::~PitchShiftEngine() {
    {
        std::lock_guard<std::mutex> lock(workerMutex_);
        if (workerStarted_) workerStop_ = true;
    }
    workerCv_.notify_all();
    if (workerThread_.joinable()) workerThread_.join();

    {
        std::lock_guard<std::mutex> lock(workerMutex2_);
        if (workerStarted2_) workerStop2_ = true;
    }
    workerCv2_.notify_all();
    if (workerThread2_.joinable()) workerThread2_.join();
}

void PitchShiftEngine::ensureWorkerStarted() {
    if (workerStarted_) return;
    workerStarted_ = true;
    workerThread_ = std::thread(&PitchShiftEngine::workerLoop, this);
}

void PitchShiftEngine::ensureWorker2Started() {
    if (workerStarted2_) return;
    workerStarted2_ = true;
    workerThread2_ = std::thread(&PitchShiftEngine::workerLoop2, this);
}

void PitchShiftEngine::workerLoop() {
#ifdef __ANDROID__
    pthread_setname_np(pthread_self(), "AppleSing_Pitch");
#endif
    while (true) {
        const float* vocalIn = nullptr;
        int inFrames = 0;
        bool useSteps = false;
        bool isFinal = false;

        {
            std::unique_lock<std::mutex> lock(workerMutex_);
            workerCv_.wait(lock, [this] { return workerStop_ || workerHasTask_; });
            if (workerStop_) return;
            vocalIn = workerVocalIn_;
            inFrames = workerInFrames_;
            useSteps = workerUseSteps_;
            isFinal = workerIsFinal_;
        }

        slotB_.processWithSteps(vocalIn, inFrames, rampSteps_, useSteps, isFinal);

        {
            std::lock_guard<std::mutex> lock(workerMutex_);
            workerHasTask_ = false;
        }
        workerDoneCv_.notify_one();
    }
}

void PitchShiftEngine::workerLoop2() {
#ifdef __ANDROID__
    pthread_setname_np(pthread_self(), "AppleSing_PitchSide");
#endif
    while (true) {
        const float* sideIn = nullptr;
        int inFrames = 0;
        bool useSteps = false;
        bool isFinal = false;

        {
            std::unique_lock<std::mutex> lock(workerMutex2_);
            workerCv2_.wait(lock, [this] { return workerStop2_ || workerHasTask2_; });
            if (workerStop2_) return;
            sideIn = workerSideIn_;
            inFrames = workerSideFrames_;
            useSteps = workerSideUseSteps_;
            isFinal = workerSideIsFinal_;
        }

        slotC_.processWithSteps(sideIn, inFrames, rampSteps_, useSteps, isFinal);

        {
            std::lock_guard<std::mutex> lock(workerMutex2_);
            workerHasTask2_ = false;
        }
        workerDoneCv2_.notify_one();
    }
}

void PitchShiftEngine::updateStretcherPitchScale(double scale) {
    pitchScale_ = scale;
    if (slotA_.stretcher) slotA_.stretcher->setPitchScale(scale);
    if (preserveVocalFormants_ && slotB_.stretcher) slotB_.stretcher->setPitchScale(scale);
    if (preserveVocalFormants_ && slotC_.stretcher) slotC_.stretcher->setPitchScale(scale);
}

void PitchShiftEngine::ensureSlots() {
    const bool needRebuild = !configuredSlots_
        || (slotEcoMode_ != ecoMode_)
        || (slotPreserveFormants_ != preserveVocalFormants_);

    if (!needRebuild) {
        updateStretcherPitchScale(pitchScale_);
        return;
    }

    slotA_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, false), pitchScale_);
    if (preserveVocalFormants_) {
        slotB_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, true), pitchScale_);
        slotC_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, true), pitchScale_);
        ensureWorkerStarted();
        ensureWorker2Started();
    } else {
        slotB_.stretcher.reset();
        slotB_.clearFifo();
        slotB_.ended = true;
        slotC_.stretcher.reset();
        slotC_.clearFifo();
        slotC_.ended = true;
    }

    configuredSlots_ = true;
    slotEcoMode_ = ecoMode_;
    slotPreserveFormants_ = preserveVocalFormants_;
}

float PitchShiftEngine::advanceRamp(int frames) {
    if (frames <= 0 || currentSemitones_ == targetSemitones_) {
        return currentSemitones_;
    }
    const float next = currentSemitones_ + rampStepPerFrame_ * static_cast<float>(frames);
    if ((rampStepPerFrame_ >= 0.0f && next >= targetSemitones_) ||
        (rampStepPerFrame_ < 0.0f && next <= targetSemitones_)) {
        currentSemitones_ = targetSemitones_;
        rampStepPerFrame_ = 0.0f;
    } else {
        currentSemitones_ = next;
    }
    return currentSemitones_;
}

bool PitchShiftEngine::prepareRampSteps(int inFrames) {
    if (inFrames <= 0) return false;
    inputSeen_ = true;
    if (currentSemitones_ == targetSemitones_) return false;

    rampSteps_.clear();
    int offset = 0;
    while (offset < inFrames) {
        const int chunk = std::min(kRampSubBlockFrames, inFrames - offset);
        const float s = advanceRamp(chunk);
        const double scale = std::pow(2.0, static_cast<double>(s) / 12.0);
        rampSteps_.push_back(RampStep{offset, chunk, scale});
        offset += chunk;
    }
    pitchScale_ = rampSteps_.back().scale;
    return true;
}

bool PitchShiftEngine::configure(
    float semitones, bool preserveVocalFormants, bool ecoMode, bool enabled
) {
    preserveVocalFormants_ = preserveVocalFormants;
    ecoMode_ = ecoMode;

    if (!enabled) {
        if (!bypass_) {
            bypass_ = true;
            reset();
        }
        pitchScale_ = 1.0;
        return false;
    }

    if (bypass_) {
        // Engaging from bypass: start from scale 1.0 and ramp toward the target (if any).
        // At 0 semitones the engine stays engaged (scale 1.0) so it is already warm when the
        // user starts stepping, avoiding enable/disable stutter.
        bypass_ = false;
        currentSemitones_ = 0.0f;
        targetSemitones_ = semitones;
        if (semitones != 0.0f) {
            const float rampFrames = static_cast<float>(std::max(1, sampleRate_));
            rampStepPerFrame_ = (targetSemitones_ - currentSemitones_) / rampFrames;
        } else {
            rampStepPerFrame_ = 0.0f;
        }
        pitchScale_ = 1.0;
        ensureSlots();
        return true;
    }

    if (semitones != targetSemitones_) {
        targetSemitones_ = semitones;
        const float rampFrames = static_cast<float>(std::max(1, sampleRate_));
        rampStepPerFrame_ = (targetSemitones_ - currentSemitones_) / rampFrames;
    }

    pitchScale_ = std::pow(2.0, static_cast<double>(currentSemitones_) / 12.0);
    ensureSlots();
    return true;
}

void PitchShiftEngine::reset() {
    inputSeen_ = false;
    pitchScale_ = std::pow(2.0, static_cast<double>(currentSemitones_) / 12.0);
    slotA_.reset(pitchScale_);
    if (preserveVocalFormants_ && slotB_.stretcher) {
        slotB_.reset(pitchScale_);
    } else {
        slotB_.clearFifo();
    }
    if (preserveVocalFormants_ && slotC_.stretcher) {
        slotC_.reset(pitchScale_);
    } else {
        slotC_.clearFifo();
    }
}

int PitchShiftEngine::processSingle(
    const float* inInterleaved,
    int inFrames,
    int maxOutFrames,
    float* outInterleaved,
    bool isFinal
) {
    if (bypass_ || maxOutFrames <= 0) return 0;
    ensureSlots();

    const bool useSteps = prepareRampSteps(inFrames);
    slotA_.processWithSteps(inInterleaved, inFrames, rampSteps_, useSteps, isFinal);

    const size_t avail = slotA_.fifoFrames();
    const size_t toEmit = std::min(avail, static_cast<size_t>(maxOutFrames));
    const float* src = slotA_.fifo.data() + slotA_.fifoReadFrame * 2;
    for (size_t i = 0; i < toEmit * 2; ++i) {
        outInterleaved[i] = sanitizeAndClamp(src[i]);
    }
    slotA_.consumeFifo(toEmit);

    return static_cast<int>(toEmit);
}

int PitchShiftEngine::processDual(
    const float* instInterleaved,
    const float* vocalInterleaved,
    int inFrames,
    float instGain,
    float vocalGain,
    int maxOutFrames,
    float* outInterleaved,
    bool isFinal
) {
    if (bypass_ || maxOutFrames <= 0 || !preserveVocalFormants_) return 0;
    ensureSlots();

    const bool needA = (instGain > 1e-6f);
    const bool needB = (vocalGain > 1e-6f);

    if (!needA && !needB) {
        if (slotA_.active) { slotA_.clearFifo(); slotA_.active = false; PLOG("Dual: halted inst slotA"); }
        if (slotB_.active) { slotB_.clearFifo(); slotB_.active = false; PLOG("Dual: halted vocal slotB"); }
        if (inFrames > 0) {
            const int count = std::min(inFrames, maxOutFrames);
            std::fill_n(outInterleaved, count * 2, 0.0f);
            return count;
        }
        return 0;
    }

    if (needA && !slotA_.active) {
        slotA_.reset(pitchScale_);
        slotA_.active = true;
        PLOG("Dual: resumed inst slotA (gain=%.3f)", instGain);
    } else if (!needA && slotA_.active) {
        slotA_.clearFifo();
        slotA_.active = false;
        PLOG("Dual: halted inst slotA");
    }

    if (needB && !slotB_.active) {
        slotB_.reset(pitchScale_);
        slotB_.active = true;
        PLOG("Dual: resumed vocal slotB (gain=%.3f)", vocalGain);
    } else if (!needB && slotB_.active) {
        slotB_.clearFifo();
        slotB_.active = false;
        PLOG("Dual: halted vocal slotB");
    }

    const bool useSteps = prepareRampSteps(inFrames);

    if (inFrames > 0 || isFinal) {
        if (slotB_.active) {
            // Dispatch vocal stem (slotB_) onto worker thread
            {
                std::lock_guard<std::mutex> lock(workerMutex_);
                workerVocalIn_ = vocalInterleaved;
                workerInFrames_ = inFrames;
                workerUseSteps_ = useSteps;
                workerIsFinal_ = isFinal;
                workerHasTask_ = true;
            }
            workerCv_.notify_one();
        }

        if (slotA_.active) {
            slotA_.processWithSteps(instInterleaved, inFrames, rampSteps_, useSteps, isFinal);
        }

        if (slotB_.active) {
            std::unique_lock<std::mutex> lock(workerMutex_);
            workerDoneCv_.wait(lock, [this] { return !workerHasTask_; });
        }
    }

    size_t common = SIZE_MAX;
    if (slotA_.active) common = std::min(common, slotA_.fifoFrames());
    if (slotB_.active) common = std::min(common, slotB_.fifoFrames());
    if (common == SIZE_MAX) common = 0;

    size_t emitted = 0;

    if (common > 0) {
        const size_t count = std::min(common, static_cast<size_t>(maxOutFrames));
        const float* srcA = slotA_.active ? (slotA_.fifo.data() + slotA_.fifoReadFrame * 2) : nullptr;
        const float* srcB = slotB_.active ? (slotB_.fifo.data() + slotB_.fifoReadFrame * 2) : nullptr;
        for (size_t i = 0; i < count; ++i) {
            const float l = (srcA ? instGain * srcA[i * 2] : 0.0f) + (srcB ? vocalGain * srcB[i * 2] : 0.0f);
            const float r = (srcA ? instGain * srcA[i * 2 + 1] : 0.0f) + (srcB ? vocalGain * srcB[i * 2 + 1] : 0.0f);
            outInterleaved[i * 2] = sanitizeAndClamp(l);
            outInterleaved[i * 2 + 1] = sanitizeAndClamp(r);
        }
        if (slotA_.active) slotA_.consumeFifo(count);
        if (slotB_.active) slotB_.consumeFifo(count);
        emitted += count;
    }

    const bool endedA = !slotA_.active || slotA_.ended;
    const bool endedB = !slotB_.active || slotB_.ended;
    if (endedA && endedB && emitted < static_cast<size_t>(maxOutFrames)) {
        const size_t remA = slotA_.active ? slotA_.fifoFrames() : 0;
        const size_t remB = slotB_.active ? slotB_.fifoFrames() : 0;
        const size_t maxLeft = static_cast<size_t>(maxOutFrames) - emitted;
        if (remA > 0) {
            const size_t count = std::min(remA, maxLeft);
            const float* srcA = slotA_.fifo.data() + slotA_.fifoReadFrame * 2;
            for (size_t i = 0; i < count; ++i) {
                outInterleaved[(emitted + i) * 2] = sanitizeAndClamp(instGain * srcA[i * 2]);
                outInterleaved[(emitted + i) * 2 + 1] = sanitizeAndClamp(instGain * srcA[i * 2 + 1]);
            }
            slotA_.consumeFifo(count);
            emitted += count;
        } else if (remB > 0) {
            const size_t count = std::min(remB, maxLeft);
            const float* srcB = slotB_.fifo.data() + slotB_.fifoReadFrame * 2;
            for (size_t i = 0; i < count; ++i) {
                outInterleaved[(emitted + i) * 2] = sanitizeAndClamp(vocalGain * srcB[i * 2]);
                outInterleaved[(emitted + i) * 2 + 1] = sanitizeAndClamp(vocalGain * srcB[i * 2 + 1]);
            }
            slotB_.consumeFifo(count);
            emitted += count;
        }
    }

    return static_cast<int>(emitted);
}

int PitchShiftEngine::processTriple(
    const float* instInterleaved,
    const float* vocalInterleaved,
    const float* sideInterleaved,
    int inFrames,
    float instGain,
    float vocalGain,
    float sideGain,
    int maxOutFrames,
    float* outInterleaved,
    bool isFinal
) {
    if (bypass_ || maxOutFrames <= 0 || !preserveVocalFormants_) return 0;
    ensureSlots();

    const bool needA = (instGain > 1e-6f);
    const bool needB = (vocalGain > 1e-6f);
    const bool needC = (sideGain > 1e-6f);

    if (!needA && !needB && !needC) {
        if (slotA_.active) { slotA_.clearFifo(); slotA_.active = false; PLOG("Triple: halted inst slotA"); }
        if (slotB_.active) { slotB_.clearFifo(); slotB_.active = false; PLOG("Triple: halted vocal slotB"); }
        if (slotC_.active) { slotC_.clearFifo(); slotC_.active = false; PLOG("Triple: halted side slotC"); }
        if (inFrames > 0) {
            const int count = std::min(inFrames, maxOutFrames);
            std::fill_n(outInterleaved, count * 2, 0.0f);
            return count;
        }
        return 0;
    }

    if (needA && !slotA_.active) {
        slotA_.reset(pitchScale_);
        slotA_.active = true;
        PLOG("Triple: resumed inst slotA (gain=%.3f)", instGain);
    } else if (!needA && slotA_.active) {
        slotA_.clearFifo();
        slotA_.active = false;
        PLOG("Triple: halted inst slotA");
    }

    if (needB && !slotB_.active) {
        slotB_.reset(pitchScale_);
        slotB_.active = true;
        PLOG("Triple: resumed vocal slotB (gain=%.3f)", vocalGain);
    } else if (!needB && slotB_.active) {
        slotB_.clearFifo();
        slotB_.active = false;
        PLOG("Triple: halted vocal slotB");
    }

    if (needC && !slotC_.active) {
        slotC_.reset(pitchScale_);
        slotC_.active = true;
        PLOG("Triple: resumed side slotC (gain=%.3f)", sideGain);
    } else if (!needC && slotC_.active) {
        slotC_.clearFifo();
        slotC_.active = false;
        PLOG("Triple: halted side slotC");
    }

    const bool useSteps = prepareRampSteps(inFrames);

    if (inFrames > 0 || isFinal) {
        if (slotB_.active) {
            {
                std::lock_guard<std::mutex> lock(workerMutex_);
                workerVocalIn_ = vocalInterleaved;
                workerInFrames_ = inFrames;
                workerUseSteps_ = useSteps;
                workerIsFinal_ = isFinal;
                workerHasTask_ = true;
            }
            workerCv_.notify_one();
        }

        if (slotC_.active) {
            {
                std::lock_guard<std::mutex> lock(workerMutex2_);
                workerSideIn_ = sideInterleaved;
                workerSideFrames_ = inFrames;
                workerSideUseSteps_ = useSteps;
                workerSideIsFinal_ = isFinal;
                workerHasTask2_ = true;
            }
            workerCv2_.notify_one();
        }

        if (slotA_.active) {
            slotA_.processWithSteps(instInterleaved, inFrames, rampSteps_, useSteps, isFinal);
        }

        if (slotB_.active) {
            std::unique_lock<std::mutex> lock(workerMutex_);
            workerDoneCv_.wait(lock, [this] { return !workerHasTask_; });
        }
        if (slotC_.active) {
            std::unique_lock<std::mutex> lock(workerMutex2_);
            workerDoneCv2_.wait(lock, [this] { return !workerHasTask2_; });
        }
    }

    size_t common = SIZE_MAX;
    if (slotA_.active) common = std::min(common, slotA_.fifoFrames());
    if (slotB_.active) common = std::min(common, slotB_.fifoFrames());
    if (slotC_.active) common = std::min(common, slotC_.fifoFrames());
    if (common == SIZE_MAX) common = 0;

    size_t emitted = 0;

    if (common > 0) {
        const size_t count = std::min(common, static_cast<size_t>(maxOutFrames));
        const float* srcA = slotA_.active ? (slotA_.fifo.data() + slotA_.fifoReadFrame * 2) : nullptr;
        const float* srcB = slotB_.active ? (slotB_.fifo.data() + slotB_.fifoReadFrame * 2) : nullptr;
        const float* srcC = slotC_.active ? (slotC_.fifo.data() + slotC_.fifoReadFrame * 2) : nullptr;
        for (size_t i = 0; i < count; ++i) {
            const float l = (srcA ? instGain * srcA[i * 2] : 0.0f)
                          + (srcB ? vocalGain * srcB[i * 2] : 0.0f)
                          + (srcC ? sideGain * srcC[i * 2] : 0.0f);
            const float r = (srcA ? instGain * srcA[i * 2 + 1] : 0.0f)
                          + (srcB ? vocalGain * srcB[i * 2 + 1] : 0.0f)
                          + (srcC ? sideGain * srcC[i * 2 + 1] : 0.0f);
            outInterleaved[i * 2] = sanitizeAndClamp(l);
            outInterleaved[i * 2 + 1] = sanitizeAndClamp(r);
        }
        if (slotA_.active) slotA_.consumeFifo(count);
        if (slotB_.active) slotB_.consumeFifo(count);
        if (slotC_.active) slotC_.consumeFifo(count);
        emitted += count;
    }

    // trailing handling omitted for brevity: if one stream ends, drain others
    return static_cast<int>(emitted);
}

int PitchShiftEngine::pendingFrames() const {
    if (bypass_ || !configuredSlots_) return 0;
    if (preserveVocalFormants_) {
        size_t minFifo = SIZE_MAX;
        size_t maxFifo = 0;
        bool allEnded = true;
        if (slotA_.active) {
            minFifo = std::min(minFifo, slotA_.fifoFrames());
            maxFifo = std::max(maxFifo, slotA_.fifoFrames());
            allEnded = allEnded && slotA_.ended;
        }
        if (slotB_.active) {
            minFifo = std::min(minFifo, slotB_.fifoFrames());
            maxFifo = std::max(maxFifo, slotB_.fifoFrames());
            allEnded = allEnded && slotB_.ended;
        }
        if (slotC_.active) {
            minFifo = std::min(minFifo, slotC_.fifoFrames());
            maxFifo = std::max(maxFifo, slotC_.fifoFrames());
            allEnded = allEnded && slotC_.ended;
        }
        if (minFifo == SIZE_MAX) return 0;
        return static_cast<int>(allEnded ? maxFifo : minFifo);
    }
    return static_cast<int>(slotA_.fifoFrames());
}

bool PitchShiftEngine::hasPendingOutput() const {
    if (bypass_ || !configuredSlots_ || !inputSeen_) return false;
    if (preserveVocalFormants_) {
        const bool pendingA = slotA_.active && (!slotA_.ended || slotA_.fifoFrames() > 0);
        const bool pendingB = slotB_.active && (!slotB_.ended || slotB_.fifoFrames() > 0);
        const bool pendingC = slotC_.active && (!slotC_.ended || slotC_.fifoFrames() > 0);
        return pendingA || pendingB || pendingC;
    }
    return !slotA_.ended || slotA_.fifoFrames() > 0;
}

} // namespace sing
