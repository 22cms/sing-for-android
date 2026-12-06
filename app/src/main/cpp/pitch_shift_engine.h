#pragma once

#include <condition_variable>
#include <cstddef>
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
        std::vector<float> fifo; // interleaved L, R
        size_t fifoReadFrame = 0;
        size_t discardRemaining = 0;
        bool finalSent = false;
        bool ended = false;
        bool active = true;

        void init(int sampleRate, int channels, int options, double pitchScale);
        void reset(double pitchScale);
        void prime();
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
    };

    void ensureSlots();
    float advanceRamp(int frames);
    bool prepareRampSteps(int inFrames);
    void updateStretcherPitchScale(double scale);
    void ensureWorkerStarted();
    void ensureWorker2Started();
    void workerLoop();
    void workerLoop2();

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
    const float* workerSideIn_ = nullptr;
    int workerSideFrames_ = 0;
    bool workerSideUseSteps_ = false;
    bool workerSideIsFinal_ = false;
};

} // namespace sing
