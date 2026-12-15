#pragma once

#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace RubberBand {
class RubberBandStretcher;
}

namespace sing {

/**
 * Real-time stereo pitch shifter powered by Rubber Band Library (R2/R3).
 *
 * Features:
 * - 1-second smooth semitone ramp on pitch changes
 * - Parallel dual-stem execution (instrumental on caller thread, vocals on a
 *   persistent worker thread) when vocal formant preservation is enabled
 */
class PitchShiftEngine {
public:
    PitchShiftEngine(int sampleRate = 44100, int channels = 2);
    ~PitchShiftEngine();
    PitchShiftEngine(const PitchShiftEngine&) = delete;
    PitchShiftEngine& operator=(const PitchShiftEngine&) = delete;

    bool configure(float semitones, bool preserveVocalFormants, bool ecoMode, bool enabled);
    void reset();

    int processSingle(
        const float* inInterleaved,
        int inFrames,
        int maxOutFrames,
        float* outInterleaved,
        bool isFinal
    );

    int processDual(
        const float* instInterleaved,
        const float* vocalInterleaved,
        int inFrames,
        float instGain,
        float vocalGain,
        int maxOutFrames,
        float* outInterleaved,
        bool isFinal
    );

    int processTriple(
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
    );

    int pendingFrames() const;
    bool hasPendingOutput() const;
    bool isActive() const { return !bypass_; }

private:
    struct RampStep {
        int offset;
        int frames;
        double scale;
    };

    struct StretcherSlot {
        std::unique_ptr<RubberBand::RubberBandStretcher> stretcher;
        std::vector<float> inCh0;
        std::vector<float> inCh1;
        std::vector<float> outCh0;
        std::vector<float> outCh1;
        std::vector<float> fifo; // ring buffer of interleaved L, R
        size_t fifoHeadFrame = 0;
        size_t fifoStoredFrames = 0;
        // Engine-clock frame index of the first frame in `fifo`. A slot re-primed
        // mid-stream anchors here, which is what lets the mixer put it back at the
        // right instant instead of pairing it front-to-front with the running stems.
        std::int64_t fifoStartFrame = 0;
        size_t discardRemaining = 0;
        bool finalSent = false;
        bool ended = false;
        bool active = true;

        void init(
            int sampleRate, int channels, int options, double pitchScale, std::int64_t timelineFrame
        );
        void reset(double pitchScale, std::int64_t timelineFrame);
        void prime(std::int64_t timelineFrame);
        void deinterleave(const float* interleavedIn, int inFrames);
        void processChunk(int offsetFrames, int chunkFrames, bool isFinal);
        void drainStretcher();
        void processWithSteps(
            const float* interleavedIn,
            int inFrames,
            const std::vector<RampStep>& steps,
            bool useSteps,
            bool isFinal
        );
        size_t fifoFrames() const;
        void consumeFifo(size_t frames);
        void clearFifo();
        void ensureFifoCapacity(size_t frames);
        void appendFifo(const float* left, const float* right, size_t frames);
        void fifoSample(size_t frameOffset, float& left, float& right) const;
        void prepareBuffers();
    };

    void ensureSlots();
    std::int64_t mixReadyEnd() const;
    int mixStems(float gainA, float gainB, float gainC, int maxOutFrames, float* outInterleaved);
    float advanceRamp(int frames);
    bool prepareRampSteps(int inFrames);
    void updateStretcherPitchScale(double scale);
    void ensureWorkerStarted();
    void ensureWorker2Started();
    void workerLoop();
    void workerLoop2();
    bool waitWorkerB();
    bool waitWorkerC();

    int sampleRate_;
    int channels_;
    float currentSemitones_ = 0.0f;
    float targetSemitones_ = 0.0f;
    float rampStepPerFrame_ = 0.0f;
    double pitchScale_ = 1.0;
    bool bypass_ = true;
    bool preserveVocalFormants_ = false;
    bool ecoMode_ = false;
    bool configuredSlots_ = false;
    bool slotPreserveFormants_ = false;
    bool slotEcoMode_ = false;
    bool inputSeen_ = false;

    // Shared timeline. `inputFrames_` counts frames fed since the last full reset;
    // every (re)primed slot declares its content starts there. `outCursor_` is the
    // next mix frame, so stems are addressed by absolute frame and can be parked,
    // resumed or re-primed without ever desynchronising from each other.
    std::int64_t inputFrames_ = 0;
    std::int64_t outCursor_ = 0;

    std::vector<RampStep> rampSteps_;

    StretcherSlot slotA_; // blended mix (single mode) or instrumental (dual mode)
    StretcherSlot slotB_; // vocals (dual mode only)
    StretcherSlot slotC_; // side vocals (triple mode only)

    // Persistent worker thread for parallel slotB_ execution in dual mode
    std::thread workerThread_;
    std::mutex workerMutex_;
    std::condition_variable workerCv_;
    std::condition_variable workerDoneCv_;
    bool workerStarted_ = false;
    bool workerStop_ = false;
    bool workerHasTask_ = false;
    bool workerFailed_ = false;
    const float* workerVocalIn_ = nullptr;
    int workerInFrames_ = 0;
    bool workerUseSteps_ = false;
    bool workerIsFinal_ = false;

    // Persistent worker thread for parallel slotC_ execution in triple mode
    std::thread workerThread2_;
    std::mutex workerMutex2_;
    std::condition_variable workerCv2_;
    std::condition_variable workerDoneCv2_;
    bool workerStarted2_ = false;
    bool workerStop2_ = false;
    bool workerHasTask2_ = false;
    bool workerFailed2_ = false;
    const float* workerSideIn_ = nullptr;
    int workerSideFrames_ = 0;
    bool workerSideUseSteps_ = false;
    bool workerSideIsFinal_ = false;
};

} // namespace sing
