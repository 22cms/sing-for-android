#define MNN_NO_MAIN
#include "MNN/Interpreter.hpp"
#include "MNN/Tensor.hpp"
#include "MNN/MNNQnnBackend.h"
#include <jni.h>
#include <android/log.h>
#include <algorithm>
#include <vector>
#include <string>
#include <cstring>
#include <cstdlib>
#include <unistd.h>
#include <dlfcn.h>
#include <new>
#include <exception>
#include <stdexcept>
#include <utility>
#include <climits>
#include <cstdint>

#define MLOG(...) __android_log_print(ANDROID_LOG_INFO, "AppleSing_MNN", __VA_ARGS__)

static constexpr int kBandScnetMainInFloats = 1024 * 8 * 4;   // BandscnetDsp::INPUT_SIZE
static constexpr int kBandScnetMainOutFloats = 1024 * 8 * 16; // BandscnetDsp::OUTPUT_SIZE

static bool hasDynamicDims(const std::vector<int>& dims) {
    for (int d : dims) if (d <= 0) return true;
    return false;
}

static bool positiveShapeCount(const std::vector<int>& dims, int expected, int* outCount) {
    if (dims.empty()) return false;
    int64_t count = 1;
    for (int d : dims) {
        if (d <= 0) return false;
        if (count > (int64_t)INT_MAX / d) return false;
        count *= (int64_t)d;
        if (expected > 0 && count > expected) return false;
    }
    if (expected > 0 && count != expected) return false;
    if (outCount) *outCount = (int)count;
    return true;
}

static bool testSession(MNN::Interpreter* interp, MNN::Session* sess) {
    if (!interp || !sess) return false;
    try {
        auto* in = interp->getSessionInput(sess, nullptr);
        if (!in) return false;
        auto dims = in->shape();
        auto allInputs = interp->getSessionInputAll(sess);
        if (hasDynamicDims(dims) && dims.size() == 4 && allInputs.size() == 1) {
            int b = dims[0] > 0 ? dims[0] : 1;
            int c = dims[1] > 0 ? dims[1] : 2;
            int f = dims[2] > 0 ? dims[2] : 769;
            int t = dims[3] > 0 ? dims[3] : 512;
            dims = {b, c, f, t};
            interp->resizeTensor(in, dims);
            interp->resizeSession(sess);
        }
        auto* inAfter = interp->getSessionInput(sess, nullptr);
        auto* outAfter = interp->getSessionOutput(sess, nullptr);
        if (!inAfter || !outAfter) return false;
        if (!positiveShapeCount(inAfter->shape(), 0, nullptr) ||
            !positiveShapeCount(outAfter->shape(), 0, nullptr)) {
            MLOG("MNN session test run rejected dynamic/unsupported tensor shape");
            return false;
        }
        int rc = interp->runSession(sess);
        if (rc != 0) {
            MLOG("MNN test run failed with rc=%d", rc);
            return false;
        }
        return true;
    } catch (...) {
        MLOG("MNN test run threw exception");
        return false;
    }
}

struct MnnHandle {
    MNN::Interpreter* interp = nullptr;
    MNN::Session* sess = nullptr;
    MNN::Tensor* input = nullptr;
    MNN::Tensor* output = nullptr;
    std::vector<int> inDims;
    std::vector<int> outDims;
    int threads = 4;
    std::string backendTag = "CPU";
    int backendType = MNN_FORWARD_CPU;

    // Band-SCNet: 29 inputs / 29 outputs, 28 recurrent states.
    bool bandScnet = false;
    std::vector<MNN::Tensor*> scIn;    // state inputs  (input_2 .. input_29)
    std::vector<MNN::Tensor*> scOut;   // state outputs (Identity_1 .. Identity_28)
    std::vector<int> scCounts;         // element counts per state
    std::vector<float> scMainInBuf;
    std::vector<float> scMainOutBuf;
    MNN::Tensor* scMainHost = nullptr;
    MNN::Tensor* scMainOutHost = nullptr;
    std::vector<std::vector<float>> scStateA;
    std::vector<std::vector<float>> scStateB;
    std::vector<MNN::Tensor*> scStateTensorsA;
    std::vector<MNN::Tensor*> scStateTensorsB;
    int scPing = 0;
    // True when the recurrent states were carried device-to-device after the last
    // run. On GPU/NPU backends each host<->device state transfer costs more than the
    // inference itself (28 states per direction per block), so the host copies are
    // skipped while the device copy succeeds.
    bool scDeviceStates = false;

    // Keep preloaded shared-library handles alive for as long as the session that
    // needs them and release the dlopen references when the engine is destroyed.
    void* qnnPreload = nullptr;
    void* openclPreload = nullptr;

    ~MnnHandle() {
        if (qnnPreload) {
            dlclose(qnnPreload);
            qnnPreload = nullptr;
        }
        if (openclPreload) {
            dlclose(openclPreload);
            openclPreload = nullptr;
        }
    }
};

static void destroyMnnHandle(MnnHandle* h) {
    if (!h) return;
    delete h->scMainHost;
    h->scMainHost = nullptr;
    delete h->scMainOutHost;
    h->scMainOutHost = nullptr;
    for (auto* t : h->scStateTensorsA) delete t;
    for (auto* t : h->scStateTensorsB) delete t;
    h->scStateTensorsA.clear();
    h->scStateTensorsB.clear();
    if (h->interp) {
        if (h->sess) {
            try { h->interp->releaseSession(h->sess); } catch (...) {}
            h->sess = nullptr;
        }
        try { delete h->interp; } catch (...) {}
        h->interp = nullptr;
    }
    delete h;
}

static halide_type_t float32Type() {
    halide_type_t ht; ht.code = halide_type_float; ht.bits = 32; ht.lanes = 1;
    return ht;
}

// Bind the Band-SCNet tensors by name. I/O position, not alphabetical order, pairs
// state input i with state output i (input_2 <-> Identity_1, and so on).
static bool setupBandScnet(MnnHandle* h, bool* detected) {
    if (detected) *detected = false;
    if (!h || !h->interp || !h->sess) return false;
    auto inputs = h->interp->getSessionInputAll(h->sess);
    auto outputs = h->interp->getSessionOutputAll(h->sess);
    bool matchesBandScnetSchema = inputs.size() == 29 && outputs.size() == 29;
    if (matchesBandScnetSchema) {
        if (inputs.find("input_1") == inputs.end() ||
            outputs.find("Identity") == outputs.end()) {
            matchesBandScnetSchema = false;
        }
        for (int s = 0; s < 28 && matchesBandScnetSchema; ++s) {
            if (inputs.find("input_" + std::to_string(s + 2)) == inputs.end() ||
                outputs.find("Identity_" + std::to_string(s + 1)) == outputs.end()) {
                matchesBandScnetSchema = false;
            }
        }
    }
    if (detected) *detected = matchesBandScnetSchema;
    if (!matchesBandScnetSchema) {
        if (inputs.size() == 29 || outputs.size() == 29) {
            MLOG("MNN model has 29 tensors but no Band-SCNet schema; using single-input path");
        }
        return false;
    }
    auto mainIn = inputs.find("input_1");
    auto mainOut = outputs.find("Identity");

    int mainInCount = 0;
    int mainOutCount = 0;
    if (!positiveShapeCount(mainIn->second->shape(), kBandScnetMainInFloats, &mainInCount)) {
        MLOG("Band-SCNet main input has unsupported dynamic/wrong shape");
        return false;
    }
    if (!positiveShapeCount(mainOut->second->shape(), kBandScnetMainOutFloats, &mainOutCount)) {
        MLOG("Band-SCNet main output has unsupported dynamic/wrong shape");
        return false;
    }

    std::vector<MNN::Tensor*> scIn;
    std::vector<MNN::Tensor*> scOut;
    std::vector<int> scCounts;
    scIn.reserve(28);
    scOut.reserve(28);
    scCounts.reserve(28);
    for (int s = 0; s < 28; ++s) {
        auto in = inputs.find("input_" + std::to_string(s + 2));
        auto out = outputs.find("Identity_" + std::to_string(s + 1));
        if (in == inputs.end() || out == outputs.end()) {
            MLOG("Band-SCNet state %d missing (input_%d / Identity_%d)", s, s + 2, s + 1);
            return false;
        }
        const auto inShape = in->second->shape();
        const auto outShape = out->second->shape();
        int inCount = 0;
        int outCount = 0;
        if (!positiveShapeCount(inShape, 0, &inCount) ||
            !positiveShapeCount(outShape, 0, &outCount) ||
            inCount != outCount || inShape != outShape) {
            MLOG("Band-SCNet state %d has unsupported dynamic/mismatched shape", s);
            return false;
        }
        scIn.push_back(in->second);
        scOut.push_back(out->second);
        scCounts.push_back(inCount);
    }

    h->input = mainIn->second;
    h->output = mainOut->second;
    h->scIn = std::move(scIn);
    h->scOut = std::move(scOut);
    h->scCounts = std::move(scCounts);
    h->scMainInBuf.assign(mainInCount, 0.0f);
    h->scMainOutBuf.assign(mainOutCount, 0.0f);

    const halide_type_t ht = float32Type();
    h->scMainHost = MNN::Tensor::create(h->input->shape(), ht, h->scMainInBuf.data(),
                                        (MNN::Tensor::DimensionType)h->input->getDimensionType());
    h->scMainOutHost = MNN::Tensor::create(h->output->shape(), ht, h->scMainOutBuf.data(),
                                           (MNN::Tensor::DimensionType)h->output->getDimensionType());
    if (!h->scMainHost || !h->scMainOutHost) {
        MLOG("Band-SCNet main host tensor creation failed");
        return false;
    }

    h->scStateA.assign(28, {});
    h->scStateB.assign(28, {});
    h->scStateTensorsA.assign(28, nullptr);
    h->scStateTensorsB.assign(28, nullptr);
    for (int s = 0; s < 28; ++s) {
        h->scStateA[s].assign(h->scCounts[s], 0.0f);
        h->scStateB[s].assign(h->scCounts[s], 0.0f);
        auto dims = h->scIn[s]->shape();
        auto dimType = (MNN::Tensor::DimensionType)h->scIn[s]->getDimensionType();
        h->scStateTensorsA[s] = MNN::Tensor::create(dims, ht, h->scStateA[s].data(), dimType);
        h->scStateTensorsB[s] = MNN::Tensor::create(dims, ht, h->scStateB[s].data(), dimType);
        if (!h->scStateTensorsA[s] || !h->scStateTensorsB[s]) {
            MLOG("Band-SCNet state %d host tensor creation failed", s);
            return false;
        }
    }

    h->bandScnet = true;
    int stateBytes = 0;
    for (int c : h->scCounts) stateBytes += c * 4;
    MLOG("MNN Band-SCNet bound: main in %d floats, main out %d floats, 28 states %d bytes",
         mainInCount, mainOutCount, stateBytes);
    return true;
}

static MNN::Session* tryCreateAndVerifyBackend(
    MNN::Interpreter* interp,
    const MNN::ScheduleConfig& cfg,
    int expectedBackend,
    const char* label,
    const std::string& cachePrefix,
    const char* cacheSuffix,
    bool* outCacheConfigured
) {
    if (!interp) return nullptr;
    std::string cacheFile;
    if (!cachePrefix.empty() && cacheSuffix) {
        cacheFile = cachePrefix + "_" + cacheSuffix + ".mnnc";
    }
    const int maxAttempts = (!cacheFile.empty() && access(cacheFile.c_str(), F_OK) == 0) ? 2 : 1;
    for (int attempt = 0; attempt < maxAttempts; attempt++) {
        if (!cacheFile.empty()) {
            interp->setCacheFile(cacheFile.c_str());
            if (outCacheConfigured) *outCacheConfigured = true;
        }
        MNN::Session* sess = nullptr;
        try {
            sess = interp->createSession(cfg);
            if (sess) {
                int backends[8] = {-1, -1, -1, -1, -1, -1, -1, -1};
                if (interp->getSessionInfo(sess, MNN::Interpreter::BACKENDS, backends) && backends[0] == expectedBackend) {
                    if (testSession(interp, sess)) {
                        if (!cacheFile.empty()) {
                            auto rc = interp->updateCacheFile(sess);
                            MLOG("MNN %s verified (cache=%s, updateRc=%d)", label, cacheFile.c_str(), (int)rc);
                        } else {
                            MLOG("MNN session verified with %s backend", label);
                        }
                        return sess;
                    }
                    MLOG("MNN %s session test run failed; rejecting", label);
                } else {
                    MLOG("MNN %s session creation did not resolve to %s (got backend=%d); rejecting", label, label, backends[0]);
                }
                try { interp->releaseSession(sess); } catch (...) {}
                sess = nullptr;
            }
        } catch (...) {
            if (sess) {
                try { interp->releaseSession(sess); } catch (...) {}
                sess = nullptr;
            }
        }
        if (attempt == 0 && maxAttempts == 2 && !cacheFile.empty()) {
            MLOG("MNN %s failed with existing cache (%s); deleting stale cache and retrying", label, cacheFile.c_str());
            unlink(cacheFile.c_str());
        }
    }
    return nullptr;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeCreate(
    JNIEnv* env, jobject thiz, jstring jpath, jstring jcachePrefix, jint threads, jint backendPref, jboolean lowPrecision) {
    (void)thiz;
    MnnHandle* h = nullptr;
    try {
        if (!env || !jpath) return 0;
        const char* pathChars = env->GetStringUTFChars(jpath, nullptr);
        if (!pathChars) return 0;
        std::string modelPath;
        try {
            modelPath = pathChars;
        } catch (...) {
            env->ReleaseStringUTFChars(jpath, pathChars);
            throw;
        }
        env->ReleaseStringUTFChars(jpath, pathChars);
        if (env->ExceptionCheck()) return 0;
        if (modelPath.empty()) return 0;

        std::string cachePrefix;
        if (jcachePrefix) {
            const char* cp = env->GetStringUTFChars(jcachePrefix, nullptr);
            if (!cp) return 0;
            try {
                cachePrefix = cp;
            } catch (...) {
                env->ReleaseStringUTFChars(jcachePrefix, cp);
                throw;
            }
            env->ReleaseStringUTFChars(jcachePrefix, cp);
            if (env->ExceptionCheck()) return 0;
        }

        h = new (std::nothrow) MnnHandle();
        if (!h) return 0;
        h->interp = MNN::Interpreter::createFromFile(modelPath.c_str());
        if (!h->interp) { delete h; h = nullptr; return 0; }
        h->threads = threads > 0 ? threads : 4;
        MNN::BackendConfig::PrecisionMode targetPrecision = lowPrecision ?
            MNN::BackendConfig::Precision_Low : MNN::BackendConfig::Precision_Normal;

        bool allowQnn = (backendPref == 0 || backendPref == 1);
        bool allowOpenCL = (backendPref == 0 || backendPref == 2);
        bool allowVulkan = (backendPref == 0 || backendPref == 2);
        bool allowNnapi = (backendPref == 0 || backendPref == 1 || backendPref == 3);
        bool cacheConfigured = false;

        // Ensure ADSP_LIBRARY_PATH is populated for Qualcomm DSP / Hexagon HTP.
        // Only select a directory that actually contains libQnnHtp.so.
        std::string activeQnnDir;
        const int userId = (int)(getuid() / 100000);
        std::vector<std::string> candidatePaths;
        {
            // The module app itself also extracts the vendor/QNN libs into its cache
            // when it runs a standalone benchmark or the settings UI.
            const char* packages[] = {"org.francasio.sing", "com.apple.android.music"};
            const char* suffixes[] = {
                "cache/ort_libs_arm64-v8a",
                "cache/ort_libs_arm64",
                "cache/qnn_libs_arm64"
            };
            for (const char* pkg : packages) {
                for (const char* suffix : suffixes) {
                    candidatePaths.push_back(std::string("/data/data/") + pkg + "/" + suffix);
                    candidatePaths.push_back(std::string("/data/user/0/") + pkg + "/" + suffix);
                    if (userId > 0) {
                        candidatePaths.push_back(std::string("/data/user/") + std::to_string(userId) +
                                                 "/" + pkg + "/" + suffix);
                    }
                }
            }
        }
        if (allowQnn) {
            for (const auto& dir : candidatePaths) {
                const std::string libPath = dir + "/libQnnHtp.so";
                if (access(libPath.c_str(), R_OK) != 0) continue;
                activeQnnDir = dir;
                break;
            }
        }
        if (!activeQnnDir.empty()) {
            auto addEnvDir = [](const char* name, const std::string& dir) {
                const char* current = getenv(name);
                if (current && *current) {
                    const std::string existing(current);
                    size_t start = 0;
                    while (start <= existing.size()) {
                        const size_t end = existing.find(';', start);
                        const std::string token = existing.substr(
                            start, end == std::string::npos ? std::string::npos : end - start);
                        if (token == dir) return;
                        if (end == std::string::npos) break;
                        start = end + 1;
                    }
                    setenv(name, (dir + ";" + existing).c_str(), 1);
                } else {
                    setenv(name, dir.c_str(), 1);
                }
            };
            addEnvDir("ADSP_LIBRARY_PATH", activeQnnDir);
            addEnvDir("DSP_LIBRARY_PATH", activeQnnDir);
            MLOG("Added %s to ADSP/DSP_LIBRARY_PATH", activeQnnDir.c_str());
        }

        // Preload libQnnHtp.so only when the requested backend can use it.
        if (allowQnn) {
            void* qnnHtpHandle = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_GLOBAL);
            if (!qnnHtpHandle) {
                for (const auto& dir : candidatePaths) {
                    const std::string libPath = dir + "/libQnnHtp.so";
                    if (access(libPath.c_str(), R_OK) != 0) continue;
                    qnnHtpHandle = dlopen(libPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
                    if (qnnHtpHandle) {
                        MLOG("Preloaded %s for MNN QNN backend", libPath.c_str());
                        break;
                    }
                }
            }
            h->qnnPreload = qnnHtpHandle;
        }

        // Preload OpenCL only for GPU/NPU/auto backends.
        if (allowOpenCL) {
            const char* openclPaths[] = {
                "libOpenCL.so",
                "/vendor/lib64/libOpenCL.so",
                "/system/vendor/lib64/libOpenCL.so",
                "/system/lib64/libOpenCL.so",
                "/vendor/lib/libOpenCL.so",
                nullptr
            };
            for (int i = 0; openclPaths[i]; i++) {
                if (access(openclPaths[i], R_OK) == 0 || i == 0) {
                    void* clHandle = dlopen(openclPaths[i], RTLD_NOW | RTLD_GLOBAL);
                    if (clHandle) {
                        MLOG("Preloaded OpenCL from %s", openclPaths[i]);
                        h->openclPreload = clHandle;
                        break;
                    }
                }
            }
        }

        if (allowQnn && !h->sess) {
            // 1. Try Qualcomm QNN (Hexagon HTP NPU)
            MNN::ScheduleConfig qcfg;
            qcfg.type = MNN_FORWARD_QNN;
            qcfg.numThread = h->threads;
            qcfg.backupType = MNN_FORWARD_CPU;
            MNN::BackendConfig bcfg;
            bcfg.precision = MNN::BackendConfig::Precision_Low;
            bcfg.power = MNN::BackendConfig::Power_High;

            MNNQnnBackendConfigV1 qnnOpt;
            memset(&qnnOpt, 0, sizeof(qnnOpt));
            qnnOpt.structSize = sizeof(MNNQnnBackendConfigV1);
            qnnOpt.version = MNN_QNN_CONFIG_VERSION;
            qnnOpt.runtime = MNN_QNN_RUNTIME_HTP;
            if (!activeQnnDir.empty()) {
                qnnOpt.runtimeLibraryDirectory = activeQnnDir.c_str();
            }
            bcfg.sharedContext = &qnnOpt;
            qcfg.backendConfig = &bcfg;

            // Upstream MNN 3.6.x QnnRuntime::onSetCache/onGetCache are stubbed out with
            // "TODO: Fix bug and complete" (returning false/nullptr), so skip caching for QNN.
            h->sess = tryCreateAndVerifyBackend(
                h->interp, qcfg, MNN_FORWARD_QNN, "QNN", "", nullptr, nullptr);
            if (h->sess) {
                h->backendTag = "QNN (Hexagon HTP NPU)";
            }
        }

        // 2. Try OpenCL GPU (Qualcomm Adreno / ARM Mali)
        if (allowOpenCL && !h->sess) {
            MNN::ScheduleConfig clcfg;
            clcfg.type = MNN_FORWARD_OPENCL;
            clcfg.mode = MNN_GPU_MEMORY_IMAGE | MNN_GPU_TUNING_FAST;
            clcfg.backupType = MNN_FORWARD_CPU;
            MNN::BackendConfig bcfg;
            bcfg.precision = targetPrecision;
            bcfg.power = MNN::BackendConfig::Power_High;
            clcfg.backendConfig = &bcfg;
            h->sess = tryCreateAndVerifyBackend(
                h->interp, clcfg, MNN_FORWARD_OPENCL, "OpenCL GPU", cachePrefix, "opencl", &cacheConfigured);
            if (h->sess) {
                h->backendTag = "OpenCL GPU";
            }
        }

        // 3. Try Vulkan GPU
        if (allowVulkan && !h->sess) {
            MNN::ScheduleConfig vkcfg;
            vkcfg.type = MNN_FORWARD_VULKAN;
            vkcfg.mode = MNN_GPU_TUNING_WIDE | MNN_GPU_RECORD_BATCH;
            vkcfg.backupType = MNN_FORWARD_CPU;
            MNN::BackendConfig bcfg;
            bcfg.precision = targetPrecision;
            bcfg.power = MNN::BackendConfig::Power_High;
            vkcfg.backendConfig = &bcfg;
            h->sess = tryCreateAndVerifyBackend(
                h->interp, vkcfg, MNN_FORWARD_VULKAN, "Vulkan GPU", cachePrefix, "vulkan", &cacheConfigured);
            if (h->sess) {
                h->backendTag = "Vulkan GPU";
            }
        }

        // Reset interpreter if a GPU/NPU cache path was configured and all failed before NNAPI/CPU.
        if (!h->sess && cacheConfigured) {
            MNN::Interpreter* oldInterp = h->interp;
            h->interp = nullptr;
            delete oldInterp;
            h->interp = MNN::Interpreter::createFromFile(modelPath.c_str());
            if (!h->interp) { delete h; h = nullptr; return 0; }
        }

        // 4. Try Android NNAPI
        if (allowNnapi && !h->sess) {
            try {
                MNN::ScheduleConfig nncfg;
                nncfg.type = MNN_FORWARD_NN;
                nncfg.numThread = h->threads;
                nncfg.backupType = MNN_FORWARD_CPU;
                MNN::BackendConfig bcfg;
                bcfg.precision = targetPrecision;
                bcfg.power = MNN::BackendConfig::Power_High;
                nncfg.backendConfig = &bcfg;
                h->sess = h->interp->createSession(nncfg);
                if (h->sess) {
                    int backends[8] = {-1, -1, -1, -1, -1, -1, -1, -1};
                    if (h->interp->getSessionInfo(h->sess, MNN::Interpreter::BACKENDS, backends) && backends[0] == MNN_FORWARD_NN) {
                        if (testSession(h->interp, h->sess)) {
                            h->backendTag = "NNAPI";
                            MLOG("MNN session verified with NNAPI backend");
                        } else {
                            MLOG("MNN NNAPI session test run failed; rejecting and falling back");
                            h->interp->releaseSession(h->sess);
                            h->sess = nullptr;
                        }
                    } else {
                        MLOG("MNN NNAPI session creation did not resolve to NNAPI (got backend=%d); rejecting", backends[0]);
                        h->interp->releaseSession(h->sess);
                        h->sess = nullptr;
                    }
                }
            } catch (...) {
                if (h->sess) {
                    try { h->interp->releaseSession(h->sess); } catch (...) {}
                    h->sess = nullptr;
                }
            }
        }

        // 5. Fallback to CPU
        if (!h->sess) {
            try {
                MNN::ScheduleConfig ccfg;
                ccfg.type = MNN_FORWARD_CPU;
                ccfg.numThread = h->threads;
                MNN::BackendConfig bcfg;
                bcfg.precision = targetPrecision;
                bcfg.power = MNN::BackendConfig::Power_High;
                ccfg.backendConfig = &bcfg;
                h->sess = h->interp->createSession(ccfg);
                if (h->sess) {
                    if (backendPref == 1) {
                        h->backendTag = "CPU (NPU unavailable)";
                    } else if (backendPref == 2) {
                        h->backendTag = "CPU (GPU unavailable)";
                    } else if (backendPref == 3) {
                        h->backendTag = "CPU (NNAPI unavailable)";
                    } else {
                        h->backendTag = "CPU";
                    }
                    MLOG("MNN session created with %s backend (%d threads)", h->backendTag.c_str(), h->threads);
                }
            } catch (...) {
                h->sess = nullptr;
            }
        }

        if (!h->sess) {
            MNN::Interpreter* oldInterp = h->interp;
            h->interp = nullptr;
            delete oldInterp;
            delete h;
            h = nullptr;
            return 0;
        }

        // Check actual backend runtime info if available
        int backends[8] = {-1, -1, -1, -1, -1, -1, -1, -1};
        if (h->interp->getSessionInfo(h->sess, MNN::Interpreter::BACKENDS, backends)) {
            int actualBackend = backends[0];
            h->backendType = actualBackend;
            MLOG("MNN getSessionInfo BACKENDS: primary=%d secondary=%d", backends[0], backends[1]);
            switch (actualBackend) {
                case MNN_FORWARD_QNN:
                    h->backendTag = "QNN (Hexagon HTP NPU)";
                    break;
                case MNN_FORWARD_OPENCL:
                    h->backendTag = "OpenCL GPU";
                    break;
                case MNN_FORWARD_VULKAN:
                    h->backendTag = "Vulkan GPU";
                    break;
                case MNN_FORWARD_NN:
                    h->backendTag = "NNAPI";
                    break;
                case MNN_FORWARD_CPU:
                    if (backendPref == 1) {
                        h->backendTag = "CPU (NPU unavailable)";
                    } else if (backendPref == 2) {
                        h->backendTag = "CPU (GPU unavailable)";
                    } else if (backendPref == 3) {
                        h->backendTag = "CPU (NNAPI unavailable)";
                    } else {
                        h->backendTag = "CPU";
                    }
                    break;
                default:
                    break;
            }
        }

        bool bandScnetDetected = false;
        if (setupBandScnet(h, &bandScnetDetected)) {
            MLOG("MNN engine created (Band-SCNet): backend=%s threads=%d", h->backendTag.c_str(), h->threads);
            jlong result = (jlong)(intptr_t)h;
            h = nullptr;
            return result;
        }
        if (bandScnetDetected) {
            MLOG("MNN Band-SCNet setup rejected unsupported tensor shapes");
            destroyMnnHandle(h);
            h = nullptr;
            return 0;
        }

        h->input = h->interp->getSessionInput(h->sess, nullptr);
        h->output = h->interp->getSessionOutput(h->sess, nullptr);
        if (!h->input || !h->output) {
            MLOG("MNN session input/output tensor missing");
            destroyMnnHandle(h);
            h = nullptr;
            return 0;
        }
        h->inDims = h->input->shape();

        if (hasDynamicDims(h->inDims)) {
            if (h->inDims.size() != 4) {
                MLOG("MNN unsupported dynamic input rank=%zu", h->inDims.size());
                destroyMnnHandle(h);
                h = nullptr;
                return 0;
            }
            int b = h->inDims[0] > 0 ? h->inDims[0] : 1;
            int c = h->inDims[1] > 0 ? h->inDims[1] : 2;
            int f = h->inDims[2] > 0 ? h->inDims[2] : 769;
            int t = h->inDims[3] > 0 ? h->inDims[3] : 512;
            std::vector<int> targetDims = {b, c, f, t};
            h->interp->resizeTensor(h->input, targetDims);
            h->interp->resizeSession(h->sess);
            h->input = h->interp->getSessionInput(h->sess, nullptr);
            h->output = h->interp->getSessionOutput(h->sess, nullptr);
            if (!h->input || !h->output) {
                MLOG("MNN session tensors missing after dynamic resize");
                destroyMnnHandle(h);
                h = nullptr;
                return 0;
            }
            h->inDims = h->input->shape();
            MLOG("MNN resized dynamic input to {%d, %d, %d, %d}", b, c, f, t);
        }
        h->outDims = h->output->shape();

        int inCount = 0;
        int outCount = 0;
        if (!positiveShapeCount(h->inDims, 0, &inCount) ||
            !positiveShapeCount(h->outDims, 0, &outCount)) {
            MLOG("MNN unsupported dynamic/wrong input or output shape after resize");
            destroyMnnHandle(h);
            h = nullptr;
            return 0;
        }

        MLOG("MNN engine created: backend=%s threads=%d in=%zu out=%zu", h->backendTag.c_str(), h->threads, h->inDims.size(), h->outDims.size());
        jlong result = (jlong)(intptr_t)h;
        h = nullptr;
        return result;
    } catch (const std::exception& e) {
        MLOG("MNN nativeCreate exception: %s", e.what());
        if (h) destroyMnnHandle(h);
        return 0;
    } catch (...) {
        MLOG("MNN nativeCreate exception: unknown");
        if (h) destroyMnnHandle(h);
        return 0;
    }
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeRun(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray jin, jfloatArray jout) {
    (void)thiz;
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!env || !h || !h->interp || !h->sess || !h->input || !h->output ||
        !jin || !jout) return JNI_FALSE;
    jfloat* src = nullptr;
    jfloat* dst = nullptr;
    MNN::Tensor* hostIn = nullptr;
    MNN::Tensor* hostOut = nullptr;
    try {
        int inCount = 0;
        int outCount = 0;
        if (!positiveShapeCount(h->inDims, 0, &inCount) ||
            !positiveShapeCount(h->outDims, 0, &outCount)) {
            MLOG("MNN nativeRun rejected unsupported dynamic tensor shape");
            return JNI_FALSE;
        }
        const jsize inLen = env->GetArrayLength(jin);
        const jsize outLen = env->GetArrayLength(jout);
        if ((size_t)inLen < (size_t)inCount || (size_t)outLen < (size_t)outCount) {
            MLOG("MNN nativeRun buffer size mismatch: inLen=%d (expected %d), outLen=%d (expected %d)",
                 (int)inLen, inCount, (int)outLen, outCount);
            return JNI_FALSE;
        }

        src = env->GetFloatArrayElements(jin, nullptr);
        if (!src) return JNI_FALSE;
        if (env->ExceptionCheck()) {
            env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
            src = nullptr;
            return JNI_FALSE;
        }
        halide_type_t ht; ht.code = halide_type_float; ht.bits = 32; ht.lanes = 1;
        const auto inDimType = (MNN::Tensor::DimensionType)h->input->getDimensionType();
        const auto outDimType = (MNN::Tensor::DimensionType)h->output->getDimensionType();
        hostIn = MNN::Tensor::create(h->inDims, ht, src, inDimType);
        if (!hostIn) {
            env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
            src = nullptr;
            MLOG("MNN nativeRun input host tensor creation failed");
            return JNI_FALSE;
        }
        if (!h->input->copyFromHostTensor(hostIn)) {
            delete hostIn;
            hostIn = nullptr;
            env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
            src = nullptr;
            MLOG("MNN nativeRun copyFromHostTensor failed");
            return JNI_FALSE;
        }
        delete hostIn;
        hostIn = nullptr;
        env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
        src = nullptr;
        if (env->ExceptionCheck()) return JNI_FALSE;

        int rc = h->interp->runSession(h->sess);
        if (rc != 0) return JNI_FALSE;

        dst = env->GetFloatArrayElements(jout, nullptr);
        if (!dst) return JNI_FALSE;
        if (env->ExceptionCheck()) {
            env->ReleaseFloatArrayElements(jout, dst, JNI_ABORT);
            dst = nullptr;
            return JNI_FALSE;
        }
        hostOut = MNN::Tensor::create(h->outDims, ht, dst, outDimType);
        if (!hostOut) {
            env->ReleaseFloatArrayElements(jout, dst, JNI_ABORT);
            dst = nullptr;
            MLOG("MNN nativeRun output host tensor creation failed");
            return JNI_FALSE;
        }
        if (!h->output->copyToHostTensor(hostOut)) {
            delete hostOut;
            hostOut = nullptr;
            env->ReleaseFloatArrayElements(jout, dst, JNI_ABORT);
            dst = nullptr;
            MLOG("MNN nativeRun copyToHostTensor failed");
            return JNI_FALSE;
        }
        delete hostOut;
        hostOut = nullptr;
        env->ReleaseFloatArrayElements(jout, dst, 0);
        dst = nullptr;
        if (env->ExceptionCheck()) return JNI_FALSE;
        return JNI_TRUE;
    } catch (const std::exception& e) {
        if (hostIn) { delete hostIn; hostIn = nullptr; }
        if (hostOut) { delete hostOut; hostOut = nullptr; }
        if (src) { env->ReleaseFloatArrayElements(jin, src, JNI_ABORT); src = nullptr; }
        if (dst) { env->ReleaseFloatArrayElements(jout, dst, JNI_ABORT); dst = nullptr; }
        MLOG("MNN nativeRun exception: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        if (hostIn) { delete hostIn; hostIn = nullptr; }
        if (hostOut) { delete hostOut; hostOut = nullptr; }
        if (src) { env->ReleaseFloatArrayElements(jin, src, JNI_ABORT); src = nullptr; }
        if (dst) { env->ReleaseFloatArrayElements(jout, dst, JNI_ABORT); dst = nullptr; }
        MLOG("MNN nativeRun exception: unknown");
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBandscnetRun(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray jin, jfloatArray jout) {
    (void)thiz;
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!env || !h || !h->bandScnet || !h->interp || !h->sess || !h->input || !h->output ||
        !h->scMainHost || !h->scMainOutHost || !jin || !jout) return JNI_FALSE;
    try {
        if (h->scIn.size() != 28 || h->scOut.size() != 28 ||
            h->scStateTensorsA.size() != 28 || h->scStateTensorsB.size() != 28) {
            MLOG("MNN Band-SCNet internal tensor tables are inconsistent");
            return JNI_FALSE;
        }
        const jsize inLen = (jsize)h->scMainInBuf.size();
        const jsize outLen = (jsize)h->scMainOutBuf.size();
        if (env->GetArrayLength(jin) < inLen || env->GetArrayLength(jout) < outLen) {
            MLOG("MNN Band-SCNet buffer size mismatch: in %d/%d, out %d/%d",
                 (int)env->GetArrayLength(jin), (int)inLen, (int)env->GetArrayLength(jout), (int)outLen);
            return JNI_FALSE;
        }

        env->GetFloatArrayRegion(jin, 0, inLen, h->scMainInBuf.data());
        if (env->ExceptionCheck()) return JNI_FALSE;
        if (!h->input->copyFromHostTensor(h->scMainHost)) {
            MLOG("MNN Band-SCNet main input copy failed");
            return JNI_FALSE;
        }

        if (!h->scDeviceStates) {
            auto& inState = (h->scPing == 0) ? h->scStateTensorsA : h->scStateTensorsB;
            for (size_t s = 0; s < h->scIn.size(); ++s) {
                if (!h->scIn[s]->copyFromHostTensor(inState[s])) {
                    MLOG("MNN Band-SCNet state input copy failed at %zu", s);
                    return JNI_FALSE;
                }
            }
        }

        if (h->interp->runSession(h->sess) != 0) {
            MLOG("MNN Band-SCNet runSession failed");
            return JNI_FALSE;
        }

        if (!h->output->copyToHostTensor(h->scMainOutHost)) {
            MLOG("MNN Band-SCNet main output copy failed");
            return JNI_FALSE;
        }
        env->SetFloatArrayRegion(jout, 0, outLen, h->scMainOutBuf.data());
        if (env->ExceptionCheck()) return JNI_FALSE;

        // Feed each state output straight back into the matching state input on the
        // device. Falls back to the host ping-pong buffers when the backend refuses the
        // device copy (different backends) or when the tensors are host tensors (CPU).
        // The arm64 libMNN.so exports Tensor::copyFromDeviceTensor; the 32-bit build
        // shipped for armeabi-v7a predates it, so that ABI keeps the host copies.
        bool deviceStates = false;
        // Only on device backends: MNN keeps their session inputs allocated (see the
        // Pipeline patch), so the feedback copy cannot overwrite another state. The CPU
        // backend still recycles input memory and keeps the host ping-pong path.
#if defined(__aarch64__)
        deviceStates = (h->backendType != MNN_FORWARD_CPU && h->backendType != MNN_FORWARD_CPU_EXTENSION);
        for (size_t s = 0; s < h->scOut.size() && deviceStates; ++s) {
            if (!h->scIn[s]->copyFromDeviceTensor(h->scOut[s])) {
                deviceStates = false;
                break;
            }
        }
#endif
        if (!deviceStates) {
            auto& outState = (h->scPing == 0) ? h->scStateTensorsB : h->scStateTensorsA;
            for (size_t s = 0; s < h->scOut.size(); ++s) {
                if (!h->scOut[s]->copyToHostTensor(outState[s])) {
                    MLOG("MNN Band-SCNet state output copy failed at %zu", s);
                    h->scDeviceStates = false;
                    return JNI_FALSE;
                }
            }
            h->scPing = 1 - h->scPing;
        }
        h->scDeviceStates = deviceStates;
        return JNI_TRUE;
    } catch (const std::exception& e) {
        MLOG("MNN Band-SCNet run exception: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        MLOG("MNN Band-SCNet run exception: unknown");
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBandscnetReset(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h || !h->bandScnet) return;
    try {
        for (auto& buf : h->scStateA) std::fill(buf.begin(), buf.end(), 0.0f);
        for (auto& buf : h->scStateB) std::fill(buf.begin(), buf.end(), 0.0f);
        h->scPing = 0;
        // Force the next run to upload the zeroed host states, because the device
        // tensors still hold the previous recording's values.
        h->scDeviceStates = false;
        MLOG("MNN Band-SCNet states reset");
    } catch (...) {
        MLOG("MNN Band-SCNet reset exception");
    }
}

JNIEXPORT jstring JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBackendName(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)thiz;
    if (!env) return nullptr;
    try {
        auto* h = (MnnHandle*)(intptr_t)handle;
        if (!h) return env->NewStringUTF("CPU");
        return env->NewStringUTF(h->backendTag.c_str());
    } catch (...) {
        MLOG("MNN nativeBackendName exception");
        if (env->ExceptionCheck()) return nullptr;
        return env->NewStringUTF("CPU");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong handle) {
    (void)env;
    (void)thiz;
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h) return;
    try {
        destroyMnnHandle(h);
    } catch (...) {
        MLOG("MNN nativeDestroy exception");
    }
}

} // extern C

