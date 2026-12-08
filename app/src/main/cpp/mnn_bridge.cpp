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

#define MLOG(...) __android_log_print(ANDROID_LOG_INFO, "AppleSing_MNN", __VA_ARGS__)

static bool testSession(MNN::Interpreter* interp, MNN::Session* sess) {
    if (!interp || !sess) return false;
    try {
        auto* in = interp->getSessionInput(sess, nullptr);
        if (in) {
            auto dims = in->shape();
            bool hasDynamic = false;
            for (int d : dims) if (d <= 0) hasDynamic = true;
            if (hasDynamic && dims.size() == 4) {
                int b = dims[0] > 0 ? dims[0] : 1;
                int c = dims[1] > 0 ? dims[1] : 2;
                int f = dims[2] > 0 ? dims[2] : 769;
                dims = {b, c, f, 512};
                interp->resizeTensor(in, dims);
                interp->resizeSession(sess);
            }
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
};

static halide_type_t float32Type() {
    halide_type_t ht; ht.code = halide_type_float; ht.bits = 32; ht.lanes = 1;
    return ht;
}

// Bind the Band-SCNet tensors by name. I/O position, not alphabetical order, pairs
// state input i with state output i (input_2 <-> Identity_1, and so on).
static bool setupBandScnet(MnnHandle* h) {
    if (!h || !h->interp || !h->sess) return false;
    auto inputs = h->interp->getSessionInputAll(h->sess);
    auto outputs = h->interp->getSessionOutputAll(h->sess);
    if (inputs.size() != 29 || outputs.size() != 29) return false;
    auto mainIn = inputs.find("input_1");
    auto mainOut = outputs.find("Identity");
    if (mainIn == inputs.end() || mainOut == outputs.end()) return false;

    h->input = mainIn->second;
    h->output = mainOut->second;
    h->scIn.clear();
    h->scOut.clear();
    h->scCounts.clear();
    for (int s = 0; s < 28; ++s) {
        auto in = inputs.find("input_" + std::to_string(s + 2));
        auto out = outputs.find("Identity_" + std::to_string(s + 1));
        if (in == inputs.end() || out == outputs.end()) {
            MLOG("Band-SCNet state %d missing (input_%d / Identity_%d)", s, s + 2, s + 1);
            return false;
        }
        h->scIn.push_back(in->second);
        h->scOut.push_back(out->second);
        int count = 1;
        for (int d : in->second->shape()) count *= (d > 0 ? d : 1);
        h->scCounts.push_back(count);
    }

    const halide_type_t ht = float32Type();
    int mainCount = 1;
    for (int d : h->input->shape()) mainCount *= (d > 0 ? d : 1);
    int outCount = 1;
    for (int d : h->output->shape()) outCount *= (d > 0 ? d : 1);
    h->scMainInBuf.assign(mainCount, 0.0f);
    h->scMainOutBuf.assign(outCount, 0.0f);
    h->scMainHost = MNN::Tensor::create(h->input->shape(), ht, h->scMainInBuf.data(),
                                        (MNN::Tensor::DimensionType)h->input->getDimensionType());
    h->scMainOutHost = MNN::Tensor::create(h->output->shape(), ht, h->scMainOutBuf.data(),
                                           (MNN::Tensor::DimensionType)h->output->getDimensionType());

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
    }

    h->bandScnet = true;
    int stateBytes = 0;
    for (int c : h->scCounts) stateBytes += c * 4;
    MLOG("MNN Band-SCNet bound: main in %d floats, main out %d floats, 28 states %d bytes",
         mainCount, outCount, stateBytes);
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
                interp->releaseSession(sess);
                sess = nullptr;
            }
        } catch (...) {
            if (sess) {
                interp->releaseSession(sess);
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
    const char* path = env->GetStringUTFChars(jpath, nullptr);
    std::string modelPath = path ? path : "";
    env->ReleaseStringUTFChars(jpath, path);

    std::string cachePrefix;
    if (jcachePrefix) {
        const char* cp = env->GetStringUTFChars(jcachePrefix, nullptr);
        if (cp) cachePrefix = cp;
        env->ReleaseStringUTFChars(jcachePrefix, cp);
    }

    auto* h = new (std::nothrow) MnnHandle();
    if (!h) return 0;
    h->interp = MNN::Interpreter::createFromFile(modelPath.c_str());
    if (!h->interp) { delete h; return 0; }
    h->threads = threads > 0 ? threads : 4;
    MNN::BackendConfig::PrecisionMode targetPrecision = lowPrecision ?
        MNN::BackendConfig::Precision_Low : MNN::BackendConfig::Precision_Normal;

    // Ensure ADSP_LIBRARY_PATH is populated for Qualcomm DSP / Hexagon HTP
    const char* activeQnnDir = nullptr;
    const char* adsp = getenv("ADSP_LIBRARY_PATH");
    const char* candidatePaths[] = {
        // The module app itself also extracts the vendor/QNN libs into its cache
        // when it runs a standalone benchmark or the settings UI.
        "/data/data/org.francasio.sing/cache/ort_libs_arm64-v8a",
        "/data/user/0/org.francasio.sing/cache/ort_libs_arm64-v8a",
        "/data/data/com.apple.android.music/cache/ort_libs_arm64-v8a",
        "/data/user/0/com.apple.android.music/cache/ort_libs_arm64-v8a",
        "/data/data/com.apple.android.music/cache/ort_libs_arm64",
        "/data/user/0/com.apple.android.music/cache/ort_libs_arm64",
        "/data/data/com.apple.android.music/cache/qnn_libs_arm64",
        "/data/user/0/com.apple.android.music/cache/qnn_libs_arm64",
        nullptr
    };
    for (int i = 0; candidatePaths[i]; i++) {
        if (access(candidatePaths[i], R_OK) == 0) {
            activeQnnDir = candidatePaths[i];
            if (!adsp || strlen(adsp) == 0) {
                setenv("ADSP_LIBRARY_PATH", candidatePaths[i], 1);
                setenv("DSP_LIBRARY_PATH", candidatePaths[i], 1);
                MLOG("Set ADSP_LIBRARY_PATH to %s", candidatePaths[i]);
            }
            break;
        }
    }

    // Preload libQnnHtp.so if available
    void* qnnHtpHandle = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_GLOBAL);
    if (!qnnHtpHandle) {
        const char* qnnHtpPaths[] = {
            "/data/data/org.francasio.sing/cache/ort_libs_arm64-v8a/libQnnHtp.so",
            "/data/user/0/org.francasio.sing/cache/ort_libs_arm64-v8a/libQnnHtp.so",
            "/data/data/com.apple.android.music/cache/ort_libs_arm64-v8a/libQnnHtp.so",
            "/data/user/0/com.apple.android.music/cache/ort_libs_arm64-v8a/libQnnHtp.so",
            nullptr
        };
        for (int i = 0; qnnHtpPaths[i]; i++) {
            if (access(qnnHtpPaths[i], R_OK) == 0) {
                qnnHtpHandle = dlopen(qnnHtpPaths[i], RTLD_NOW | RTLD_GLOBAL);
                if (qnnHtpHandle) {
                    MLOG("Preloaded %s for MNN QNN backend", qnnHtpPaths[i]);
                    break;
                }
            }
        }
    }

    // Preload OpenCL if available
    const char* openclPaths[] = {
        "libOpenCL.so",
        "/vendor/lib64/libOpenCL.so",
        "/system/vendor/lib64/libOpenCL.so",
        "/system/lib64/libOpenCL.so",
        nullptr
    };
    for (int i = 0; openclPaths[i]; i++) {
        if (access(openclPaths[i], R_OK) == 0 || i == 0) {
            void* clHandle = dlopen(openclPaths[i], RTLD_NOW | RTLD_GLOBAL);
            if (clHandle) {
                MLOG("Preloaded OpenCL from %s", openclPaths[i]);
                break;
            }
        }
    }

    bool allowQnn = (backendPref == 0 || backendPref == 1);
    bool allowOpenCL = (backendPref == 0 || backendPref == 2);
    bool allowVulkan = (backendPref == 0 || backendPref == 2);
    bool allowNnapi = (backendPref == 0 || backendPref == 1 || backendPref == 3);
    bool cacheConfigured = false;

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
        if (activeQnnDir) {
            qnnOpt.runtimeLibraryDirectory = activeQnnDir;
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
        delete h->interp;
        h->interp = MNN::Interpreter::createFromFile(modelPath.c_str());
        if (!h->interp) { delete h; return 0; }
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
            h->sess = nullptr;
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

    if (!h->sess) { delete h->interp; delete h; return 0; }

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

    if (setupBandScnet(h)) {
        MLOG("MNN engine created (Band-SCNet): backend=%s threads=%d", h->backendTag.c_str(), h->threads);
        return (jlong)(intptr_t)h;
    }

    h->input = h->interp->getSessionInput(h->sess, nullptr);
    h->output = h->interp->getSessionOutput(h->sess, nullptr);
    h->inDims = h->input->shape();

    bool hasDynamic = false;
    for (int d : h->inDims) {
        if (d <= 0) { hasDynamic = true; break; }
    }
    if (hasDynamic && h->inDims.size() == 4) {
        int b = h->inDims[0] > 0 ? h->inDims[0] : 1;
        int c = h->inDims[1] > 0 ? h->inDims[1] : 2;
        int f = h->inDims[2] > 0 ? h->inDims[2] : 769;
        std::vector<int> targetDims = {b, c, f, 512};
        h->inDims = targetDims;
        h->interp->resizeTensor(h->input, targetDims);
        h->interp->resizeSession(h->sess);
        MLOG("MNN resized dynamic input to {%d, %d, %d, 512}", b, c, f);
    }
    h->outDims = h->output->shape();

    MLOG("MNN engine created: backend=%s threads=%d in=%zu out=%zu", h->backendTag.c_str(), h->threads, h->inDims.size(), h->outDims.size());
    return (jlong)(intptr_t)h;
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeRun(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray jin, jfloatArray jout) {
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h || !h->input || !h->output) return JNI_FALSE;

    jsize inLen = env->GetArrayLength(jin);
    jsize outLen = env->GetArrayLength(jout);
    bool hasDynamic = false;
    for (int d : h->inDims) {
        if (d <= 0) { hasDynamic = true; break; }
    }
    if (hasDynamic && h->inDims.size() == 4) {
        int b = h->inDims[0] > 0 ? h->inDims[0] : 1;
        int c = h->inDims[1] > 0 ? h->inDims[1] : 2;
        int f = h->inDims[2] > 0 ? h->inDims[2] : 769;
        int t = inLen / (b * c * f);
        if (t <= 0) t = 512;
        std::vector<int> targetDims = {b, c, f, t};
        if (h->inDims != targetDims) {
            h->inDims = targetDims;
            h->interp->resizeTensor(h->input, targetDims);
            h->interp->resizeSession(h->sess);
            h->outDims = h->output->shape();
        }
    }

    size_t inN = 1; for (int d : h->inDims) inN *= d;
    size_t outN = 1; for (int d : h->outDims) outN *= d;
    if ((size_t)inLen < inN || (size_t)outLen < outN) {
        MLOG("MNN nativeRun buffer size mismatch: inLen=%d (expected %zu), outLen=%d (expected %zu)",
             (int)inLen, inN, (int)outLen, outN);
        return JNI_FALSE;
    }
    jfloat* src = env->GetFloatArrayElements(jin, nullptr);
    if (!src) return JNI_FALSE;
    halide_type_t ht; ht.code = halide_type_float; ht.bits = 32; ht.lanes = 1;
    MNN::Tensor* hostIn = MNN::Tensor::create(h->inDims, ht, src, MNN::Tensor::CAFFE);
    h->input->copyFromHostTensor(hostIn);
    delete hostIn;
    env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
    int rc = h->interp->runSession(h->sess);
    if (rc != 0) return JNI_FALSE;
    jfloat* dst = env->GetFloatArrayElements(jout, nullptr);
    if (!dst) return JNI_FALSE;
    MNN::Tensor* hostOut = MNN::Tensor::create(h->outDims, ht, dst, MNN::Tensor::CAFFE);
    h->output->copyToHostTensor(hostOut);
    delete hostOut;
    env->ReleaseFloatArrayElements(jout, dst, 0);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBandscnetRun(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray jin, jfloatArray jout) {
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h || !h->bandScnet || !h->input || !h->output) return JNI_FALSE;
    const jsize inLen = (jsize)h->scMainInBuf.size();
    const jsize outLen = (jsize)h->scMainOutBuf.size();
    if (env->GetArrayLength(jin) < inLen || env->GetArrayLength(jout) < outLen) {
        MLOG("MNN Band-SCNet buffer size mismatch: in %d/%d, out %d/%d",
             (int)env->GetArrayLength(jin), (int)inLen, (int)env->GetArrayLength(jout), (int)outLen);
        return JNI_FALSE;
    }

    env->GetFloatArrayRegion(jin, 0, inLen, h->scMainInBuf.data());
    h->input->copyFromHostTensor(h->scMainHost);

    if (!h->scDeviceStates) {
        auto& inState = (h->scPing == 0) ? h->scStateTensorsA : h->scStateTensorsB;
        for (size_t s = 0; s < h->scIn.size(); ++s) h->scIn[s]->copyFromHostTensor(inState[s]);
    }

    if (h->interp->runSession(h->sess) != 0) {
        MLOG("MNN Band-SCNet runSession failed");
        return JNI_FALSE;
    }

    h->output->copyToHostTensor(h->scMainOutHost);
    env->SetFloatArrayRegion(jout, 0, outLen, h->scMainOutBuf.data());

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
        deviceStates = h->scIn[s]->copyFromDeviceTensor(h->scOut[s]);
    }
#endif
    if (!deviceStates) {
        auto& outState = (h->scPing == 0) ? h->scStateTensorsB : h->scStateTensorsA;
        for (size_t s = 0; s < h->scOut.size(); ++s) h->scOut[s]->copyToHostTensor(outState[s]);
        h->scPing = 1 - h->scPing;
    }
    h->scDeviceStates = deviceStates;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBandscnetReset(
    JNIEnv* env, jobject thiz, jlong handle) {
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h || !h->bandScnet) return;
    for (auto& buf : h->scStateA) std::fill(buf.begin(), buf.end(), 0.0f);
    for (auto& buf : h->scStateB) std::fill(buf.begin(), buf.end(), 0.0f);
    h->scPing = 0;
    // Force the next run to upload the zeroed host states, because the device
    // tensors still hold the previous recording's values.
    h->scDeviceStates = false;
    MLOG("MNN Band-SCNet states reset");
}

JNIEXPORT jstring JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeBackendName(
    JNIEnv* env, jobject thiz, jlong handle) {
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h) return env->NewStringUTF("CPU");
    return env->NewStringUTF(h->backendTag.c_str());
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_MnnInferenceBackend_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong handle) {
    auto* h = (MnnHandle*)(intptr_t)handle;
    if (!h) return;
    delete h->scMainHost;
    delete h->scMainOutHost;
    for (auto* t : h->scStateTensorsA) delete t;
    for (auto* t : h->scStateTensorsB) delete t;
    if (h->interp) {
        if (h->sess) h->interp->releaseSession(h->sess);
        delete h->interp;
    }
    delete h;
}

} // extern C

