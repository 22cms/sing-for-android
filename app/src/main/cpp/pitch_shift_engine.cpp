#include "pitch_shift_engine.h"

#include <rubberband/RubberBandStretcher.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <limits>
#include <stdexcept>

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
    return fifoStoredFrames;
}

void PitchShiftEngine::StretcherSlot::clearFifo() {
    fifoStoredFrames = 0;
    fifoHeadFrame = 0;
}

void PitchShiftEngine::StretcherSlot::ensureFifoCapacity(size_t frames) {
    const size_t currentCapacity = fifo.size() / 2;
    if (currentCapacity >= frames) return;
    size_t nextCapacity = std::max<size_t>(currentCapacity ? currentCapacity * 2 : 0, frames);
    nextCapacity = std::max<size_t>(nextCapacity, 1024);
    std::vector<float> next(nextCapacity * 2, 0.0f);
    if (currentCapacity > 0) {
        for (size_t i = 0; i < fifoStoredFrames; ++i) {
            const size_t src = ((fifoHeadFrame + i) % currentCapacity) * 2;
            next[i * 2] = fifo[src];
            next[i * 2 + 1] = fifo[src + 1];
        }
    }
    fifo.swap(next);
    fifoHeadFrame = 0;
}

void PitchShiftEngine::StretcherSlot::appendFifo(const float* left, const float* right, size_t frames) {
    if (frames == 0) return;
    const size_t required = fifoStoredFrames + frames;
    if (required > std::numeric_limits<size_t>::max() / 2) {
        throw std::overflow_error("Pitch shift FIFO overflow");
    }
    ensureFifoCapacity(required);
    const size_t capacity = fifo.size() / 2;
    size_t writeFrame = (fifoHeadFrame + fifoStoredFrames) % capacity;
    for (size_t i = 0; i < frames; ++i) {
        fifo[writeFrame * 2] = left[i];
        fifo[writeFrame * 2 + 1] = right[i];
        if (++writeFrame == capacity) writeFrame = 0;
    }
    fifoStoredFrames = required;
}

void PitchShiftEngine::StretcherSlot::fifoSample(size_t frameOffset, float& left, float& right) const {
    const size_t capacity = fifo.size() / 2;
    if (capacity == 0 || frameOffset >= fifoStoredFrames) {
        left = 0.0f;
        right = 0.0f;
        return;
    }
    const size_t idx = ((fifoHeadFrame + frameOffset) % capacity) * 2;
    left = fifo[idx];
    right = fifo[idx + 1];
}

void PitchShiftEngine::StretcherSlot::consumeFifo(size_t frames) {
    if (frames >= fifoStoredFrames) {
        clearFifo();
        return;
    }
    const size_t capacity = fifo.size() / 2;
    if (capacity == 0) {
        clearFifo();
        return;
    }
    fifoHeadFrame = (fifoHeadFrame + frames) % capacity;
    fifoStoredFrames -= frames;
}

void PitchShiftEngine::StretcherSlot::prepareBuffers() {
    if (inCh0.size() < kMaxProcessFrames) {
        inCh0.resize(kMaxProcessFrames);
        inCh1.resize(kMaxProcessFrames);
    }
    if (outCh0.size() < kMaxProcessFrames) {
        outCh0.resize(kMaxProcessFrames);
        outCh1.resize(kMaxProcessFrames);
    }
    ensureFifoCapacity(kMaxProcessFrames * 2);
}

void PitchShiftEngine::StretcherSlot::init(
    int sampleRate, int channels, int options, double pitchScale, std::int64_t timelineFrame
) {
    stretcher = std::make_unique<RubberBand::RubberBandStretcher>(
        static_cast<size_t>(sampleRate),
        static_cast<size_t>(channels),
        options
    );
    stretcher->setMaxProcessSize(kMaxProcessFrames);
    stretcher->setTimeRatio(1.0);
    stretcher->setPitchScale(pitchScale);
    prepareBuffers();
    prime(timelineFrame);
}

void PitchShiftEngine::StretcherSlot::reset(double pitchScale, std::int64_t timelineFrame) {
    if (!stretcher) return;
    stretcher->reset();
    stretcher->setTimeRatio(1.0);
    stretcher->setPitchScale(pitchScale);
    prime(timelineFrame);
}

void PitchShiftEngine::StretcherSlot::prime(std::int64_t timelineFrame) {
    clearFifo();
    // A primed stretcher produces content for the input it is about to receive,
    // so it is anchored to the engine's current input position. Anchoring at zero
    // would make a stem resumed mid-stream replay audio the others already played.
    fifoStartFrame = timelineFrame;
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
        const float l = interleavedIn[i * 2];
        const float r = interleavedIn[i * 2 + 1];
        inCh0[i] = std::isfinite(l) ? l : 0.0f;
        inCh1[i] = std::isfinite(r) ? r : 0.0f;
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
            appendFifo(outCh0.data() + skip, outCh1.data() + skip, keep);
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
    : sampleRate_(sampleRate), channels_(channels) {
    if (sampleRate <= 0 || channels != 2) {
        throw std::invalid_argument("PitchShiftEngine requires stereo audio and a positive sample rate");
    }
}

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

        bool failed = false;
        try {
            slotB_.processWithSteps(vocalIn, inFrames, rampSteps_, useSteps, isFinal);
        } catch (...) {
            failed = true;
        }

        {
            std::lock_guard<std::mutex> lock(workerMutex_);
            workerFailed_ = failed;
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

        bool failed = false;
        try {
            slotC_.processWithSteps(sideIn, inFrames, rampSteps_, useSteps, isFinal);
        } catch (...) {
            failed = true;
        }

        {
            std::lock_guard<std::mutex> lock(workerMutex2_);
            workerFailed2_ = failed;
            workerHasTask2_ = false;
        }
        workerDoneCv2_.notify_one();
    }
}

bool PitchShiftEngine::waitWorkerB() {
    std::unique_lock<std::mutex> lock(workerMutex_);
    workerDoneCv_.wait(lock, [this] { return !workerHasTask_; });
    const bool failed = workerFailed_;
    workerFailed_ = false;
    workerVocalIn_ = nullptr;
    workerInFrames_ = 0;
    return failed;
}

bool PitchShiftEngine::waitWorkerC() {
    std::unique_lock<std::mutex> lock(workerMutex2_);
    workerDoneCv2_.wait(lock, [this] { return !workerHasTask2_; });
    const bool failed = workerFailed2_;
    workerFailed2_ = false;
    workerSideIn_ = nullptr;
    workerSideFrames_ = 0;
    return failed;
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

    slotA_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, false), pitchScale_, inputFrames_);
    if (preserveVocalFormants_) {
        slotB_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, true), pitchScale_, inputFrames_);
        slotC_.init(sampleRate_, channels_, buildStretcherOptions(ecoMode_, true), pitchScale_, inputFrames_);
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

    // Every slot was just re-primed at inputFrames_, so the mix clock restarts there.
    outCursor_ = inputFrames_;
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
    if (!std::isfinite(semitones)) semitones = 0.0f;
    semitones = std::clamp(semitones, -24.0f, 24.0f);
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
    inputFrames_ = 0;
    outCursor_ = 0;
    pitchScale_ = std::pow(2.0, static_cast<double>(currentSemitones_) / 12.0);
    slotA_.reset(pitchScale_, inputFrames_);
    if (preserveVocalFormants_ && slotB_.stretcher) {
        slotB_.reset(pitchScale_, inputFrames_);
    } else {
        slotB_.clearFifo();
    }
    if (preserveVocalFormants_ && slotC_.stretcher) {
        slotC_.reset(pitchScale_, inputFrames_);
    } else {
        slotC_.clearFifo();
    }
}

std::int64_t PitchShiftEngine::mixReadyEnd() const {
    std::int64_t limit = std::numeric_limits<std::int64_t>::max();
    std::int64_t drainEnd = outCursor_;
    bool any = false;
    bool allEnded = true;

    const StretcherSlot* slots[3] = { &slotA_, &slotB_, &slotC_ };
    for (const StretcherSlot* slot : slots) {
        if (!slot->active) continue;
        if (slot->ended && slot->fifoFrames() == 0) continue;
        const std::int64_t end = slot->fifoStartFrame
            + static_cast<std::int64_t>(slot->fifoFrames());
        if (end < limit) limit = end;
        if (end > drainEnd) drainEnd = end;
        any = true;
        if (!slot->ended) allEnded = false;
    }

    if (!any) return outCursor_;
    const std::int64_t target = allEnded ? drainEnd : limit;
    return target > outCursor_ ? target : outCursor_;
}

int PitchShiftEngine::mixStems(
    float gainA, float gainB, float gainC, int maxOutFrames, float* outInterleaved
) {
    if (maxOutFrames <= 0) return 0;
    if (!std::isfinite(gainA)) gainA = 0.0f;
    if (!std::isfinite(gainB)) gainB = 0.0f;
    if (!std::isfinite(gainC)) gainC = 0.0f;

    // Stems are addressed by absolute frame. A stem whose content starts later than
    // the cursor (one that was parked and has just been re-primed) contributes
    // silence for the gap while the other stems keep playing in time, instead of
    // being paired with frames it does not correspond to.
    const auto sampleAt = [](const StretcherSlot& slot, std::int64_t t, float& l, float& r) {
        l = 0.0f;
        r = 0.0f;
        if (!slot.active || t < slot.fifoStartFrame) return;
        const size_t offset = static_cast<size_t>(t - slot.fifoStartFrame);
        if (offset >= slot.fifoFrames()) return;
        slot.fifoSample(offset, l, r);
    };

    const std::int64_t readyEnd = mixReadyEnd();
    const std::int64_t ready = readyEnd > outCursor_ ? readyEnd - outCursor_ : 0;
    const size_t count = std::min(
        static_cast<size_t>(ready), static_cast<size_t>(maxOutFrames)
    );

    for (size_t i = 0; i < count; ++i) {
        const std::int64_t t = outCursor_ + static_cast<std::int64_t>(i);
        float al = 0.0f, ar = 0.0f, bl = 0.0f, br = 0.0f, cl = 0.0f, cr = 0.0f;
        sampleAt(slotA_, t, al, ar);
        sampleAt(slotB_, t, bl, br);
        sampleAt(slotC_, t, cl, cr);
        outInterleaved[i * 2] = sanitizeAndClamp(
            gainA * al + gainB * bl + gainC * cl
        );
        outInterleaved[i * 2 + 1] = sanitizeAndClamp(
            gainA * ar + gainB * br + gainC * cr
        );
    }

    outCursor_ += static_cast<std::int64_t>(count);

    const auto consumeToCursor = [this](StretcherSlot& slot) {
        if (!slot.active || outCursor_ <= slot.fifoStartFrame) return;
        const std::int64_t available = static_cast<std::int64_t>(slot.fifoFrames());
        const std::int64_t n = std::min(outCursor_ - slot.fifoStartFrame, available);
        if (n <= 0) return;
        slot.consumeFifo(static_cast<size_t>(n));
        slot.fifoStartFrame += n;
    };
    consumeToCursor(slotA_);
    consumeToCursor(slotB_);
    consumeToCursor(slotC_);

    return static_cast<int>(count);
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
    if (inFrames > 0) inputFrames_ += inFrames;

    const size_t avail = slotA_.fifoFrames();
    const size_t toEmit = std::min(avail, static_cast<size_t>(maxOutFrames));
    for (size_t i = 0; i < toEmit; ++i) {
        float l = 0.0f, r = 0.0f;
        slotA_.fifoSample(i, l, r);
        outInterleaved[i * 2] = sanitizeAndClamp(l);
        outInterleaved[i * 2 + 1] = sanitizeAndClamp(r);
    }
    slotA_.consumeFifo(toEmit);
    slotA_.fifoStartFrame += static_cast<std::int64_t>(toEmit);
    outCursor_ += static_cast<std::int64_t>(toEmit);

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
    if (!std::isfinite(instGain)) instGain = 0.0f;
    if (!std::isfinite(vocalGain)) vocalGain = 0.0f;
    ensureSlots();

    // Dual mode never mixes the side stem. A slotC_ left active by a previous triple
    // session must not leak into this mix, so park it explicitly.
    if (slotC_.active) { slotC_.clearFifo(); slotC_.active = false; }

    const bool needA = (instGain > 1e-6f);
    const bool needB = (vocalGain > 1e-6f);

    if (!needA && !needB) {
        if (slotA_.active) { slotA_.clearFifo(); slotA_.active = false; PLOG("Dual: halted inst slotA"); }
        if (slotB_.active) { slotB_.clearFifo(); slotB_.active = false; PLOG("Dual: halted vocal slotB"); }
        if (inFrames > 0) {
            const int count = std::min(inFrames, maxOutFrames);
            std::fill_n(outInterleaved, count * 2, 0.0f);
            // Keep both clocks advancing while every stem is parked, so resuming
            // anchors to the frames the engine is actually receiving.
            inputFrames_ += inFrames;
            outCursor_ += count;
            return count;
        }
        return 0;
    }

    if (needA && !slotA_.active) {
        slotA_.reset(pitchScale_, inputFrames_);
        slotA_.active = true;
        PLOG("Dual: resumed inst slotA (gain=%.3f)", instGain);
    } else if (!needA && slotA_.active) {
        slotA_.clearFifo();
        slotA_.active = false;
        PLOG("Dual: halted inst slotA");
    }

    if (needB && !slotB_.active) {
        slotB_.reset(pitchScale_, inputFrames_);
        slotB_.active = true;
        PLOG("Dual: resumed vocal slotB (gain=%.3f)", vocalGain);
    } else if (!needB && slotB_.active) {
        slotB_.clearFifo();
        slotB_.active = false;
        PLOG("Dual: halted vocal slotB");
    }

    const bool useSteps = prepareRampSteps(inFrames);

    if (inFrames > 0 || isFinal) {
        const bool dispatchedB = slotB_.active;
        if (dispatchedB) {
            // Dispatch vocal stem (slotB_) onto worker thread
            {
                std::lock_guard<std::mutex> lock(workerMutex_);
                workerVocalIn_ = vocalInterleaved;
                workerInFrames_ = inFrames;
                workerUseSteps_ = useSteps;
                workerIsFinal_ = isFinal;
                workerFailed_ = false;
                workerHasTask_ = true;
            }
            workerCv_.notify_one();
        }

        try {
            if (slotA_.active) {
                slotA_.processWithSteps(instInterleaved, inFrames, rampSteps_, useSteps, isFinal);
            }
        } catch (...) {
            // Never release caller buffers while a worker still points at them.
            if (dispatchedB) {
                try { waitWorkerB(); } catch (...) {}
            }
            throw;
        }

        if (dispatchedB) {
            const bool failed = waitWorkerB();
            if (failed) throw std::runtime_error("Pitch shift vocal worker failed");
        }
    }

    if (inFrames > 0) inputFrames_ += inFrames;
    return mixStems(instGain, vocalGain, 0.0f, maxOutFrames, outInterleaved);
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
    if (!std::isfinite(instGain)) instGain = 0.0f;
    if (!std::isfinite(vocalGain)) vocalGain = 0.0f;
    if (!std::isfinite(sideGain)) sideGain = 0.0f;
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
            // Keep both clocks advancing while every stem is parked, so resuming
            // anchors to the frames the engine is actually receiving.
            inputFrames_ += inFrames;
            outCursor_ += count;
            return count;
        }
        return 0;
    }

    if (needA && !slotA_.active) {
        slotA_.reset(pitchScale_, inputFrames_);
        slotA_.active = true;
        PLOG("Triple: resumed inst slotA (gain=%.3f)", instGain);
    } else if (!needA && slotA_.active) {
        slotA_.clearFifo();
        slotA_.active = false;
        PLOG("Triple: halted inst slotA");
    }

    if (needB && !slotB_.active) {
        slotB_.reset(pitchScale_, inputFrames_);
        slotB_.active = true;
        PLOG("Triple: resumed vocal slotB (gain=%.3f)", vocalGain);
    } else if (!needB && slotB_.active) {
        slotB_.clearFifo();
        slotB_.active = false;
        PLOG("Triple: halted vocal slotB");
    }

    if (needC && !slotC_.active) {
        slotC_.reset(pitchScale_, inputFrames_);
        slotC_.active = true;
        PLOG("Triple: resumed side slotC (gain=%.3f)", sideGain);
    } else if (!needC && slotC_.active) {
        slotC_.clearFifo();
        slotC_.active = false;
        PLOG("Triple: halted side slotC");
    }

    const bool useSteps = prepareRampSteps(inFrames);

    if (inFrames > 0 || isFinal) {
        const bool dispatchedB = slotB_.active;
        const bool dispatchedC = slotC_.active;
        if (dispatchedB) {
            {
                std::lock_guard<std::mutex> lock(workerMutex_);
                workerVocalIn_ = vocalInterleaved;
                workerInFrames_ = inFrames;
                workerUseSteps_ = useSteps;
                workerIsFinal_ = isFinal;
                workerFailed_ = false;
                workerHasTask_ = true;
            }
            workerCv_.notify_one();
        }

        if (dispatchedC) {
            {
                std::lock_guard<std::mutex> lock(workerMutex2_);
                workerSideIn_ = sideInterleaved;
                workerSideFrames_ = inFrames;
                workerSideUseSteps_ = useSteps;
                workerSideIsFinal_ = isFinal;
                workerFailed2_ = false;
                workerHasTask2_ = true;
            }
            workerCv2_.notify_one();
        }

        try {
            if (slotA_.active) {
                slotA_.processWithSteps(instInterleaved, inFrames, rampSteps_, useSteps, isFinal);
            }
        } catch (...) {
            // Quiesce both workers before unwinding: they still reference the
            // caller's JNI array pointers until their tasks complete.
            if (dispatchedB) {
                try { waitWorkerB(); } catch (...) {}
            }
            if (dispatchedC) {
                try { waitWorkerC(); } catch (...) {}
            }
            throw;
        }

        bool failedB = false;
        bool failedC = false;
        try {
            if (dispatchedB) failedB = waitWorkerB();
        } catch (...) {
            if (dispatchedC) {
                try { waitWorkerC(); } catch (...) {}
            }
            throw;
        }
        if (dispatchedC) failedC = waitWorkerC();
        if (failedB) throw std::runtime_error("Pitch shift vocal worker failed");
        if (failedC) throw std::runtime_error("Pitch shift side worker failed");
    }

    if (inFrames > 0) inputFrames_ += inFrames;
    // mixStems also drains whatever is left in a stem whose stream ended, so the
    // triple path no longer truncates the tail that processDual used to handle.
    return mixStems(instGain, vocalGain, sideGain, maxOutFrames, outInterleaved);
}

int PitchShiftEngine::pendingFrames() const {
    if (bypass_ || !configuredSlots_) return 0;
    if (preserveVocalFormants_) {
        const std::int64_t end = mixReadyEnd();
        const std::int64_t pending = end > outCursor_ ? end - outCursor_ : 0;
        const std::int64_t capped = std::min<std::int64_t>(
            pending, static_cast<std::int64_t>(std::numeric_limits<int>::max())
        );
        return static_cast<int>(capped);
    }
    return static_cast<int>(slotA_.fifoFrames());
}

bool PitchShiftEngine::hasPendingOutput() const {
    if (bypass_ || !configuredSlots_ || !inputSeen_) return false;
    if (preserveVocalFormants_) {
        const auto pending = [this](const StretcherSlot& slot) {
            return slot.active && (!slot.ended ||
                slot.fifoStartFrame + static_cast<std::int64_t>(slot.fifoFrames()) > outCursor_);
        };
        return pending(slotA_) || pending(slotB_) || pending(slotC_);
    }
    return !slotA_.ended || slotA_.fifoFrames() > 0;
}

} // namespace sing
