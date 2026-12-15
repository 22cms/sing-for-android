#include <jni.h>
#include <string>
#include <vector>
#include "stft_engine.h"
#include "stereo_resampler.h"
#include <exception>
#include <stdexcept>
#include "vr_dsp_engine.h"
#include <climits>

namespace {

void throwIllegalArgument(JNIEnv* env, const char* message) {
    if (!env || env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalArgumentException");
    if (cls) {
        env->ThrowNew(cls, message ? message : "Illegal argument");
        env->DeleteLocalRef(cls);
    }
}

void throwIllegalState(JNIEnv* env, const char* message) {
    if (!env || env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) {
        env->ThrowNew(cls, message ? message : "Illegal state");
        env->DeleteLocalRef(cls);
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeInit(JNIEnv* env, jobject /*thiz*/) {
    try {
        auto* engine = new sing::StftEngine();
        return reinterpret_cast<jlong>(engine);
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
        return 0;
    } catch (...) {
        throwIllegalState(env, "STFT engine init failed");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeDestroy(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine) return;
    try {
        delete engine;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "STFT engine destroy failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeConfigure(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jint fft_size, jfloat compensation, jboolean is_instrumental) {
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine) return;
    try {
        if (!engine->configure(fft_size, compensation, is_instrumental == JNI_TRUE)) {
            throwIllegalArgument(env, "Unsupported STFT FFT size");
            return;
        }
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "STFT configure failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeForward(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray stereo_pcm, jfloatArray out_tensor, jint num_bins) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine || !stereo_pcm || !out_tensor) {
        throwIllegalArgument(env, "STFT forward received a null engine or array");
        return;
    }
    jfloat* pcm_ptr = nullptr;
    jfloat* tensor_ptr = nullptr;
    try {
        if (!engine->isValidNumBins(num_bins)) {
            throwIllegalArgument(env, "num_bins is invalid for the configured FFT size");
            return;
        }
        if ((jlong)env->GetArrayLength(stereo_pcm) < (jlong)2 * sing::TOTAL_SAMPLES ||
            (jlong)env->GetArrayLength(out_tensor) < (jlong)4 * num_bins * sing::N_FRAMES) {
            throwIllegalArgument(env, "STFT forward array is smaller than the required size");
            return;
        }

        pcm_ptr = env->GetFloatArrayElements(stereo_pcm, nullptr);
        if (!pcm_ptr) return;
        tensor_ptr = env->GetFloatArrayElements(out_tensor, nullptr);
        if (!tensor_ptr) {
            env->ReleaseFloatArrayElements(stereo_pcm, pcm_ptr, JNI_ABORT);
            pcm_ptr = nullptr;
            return;
        }

        engine->forward(pcm_ptr, tensor_ptr, num_bins);

        env->ReleaseFloatArrayElements(stereo_pcm, pcm_ptr, JNI_ABORT);
        pcm_ptr = nullptr;
        env->ReleaseFloatArrayElements(out_tensor, tensor_ptr, 0);
        tensor_ptr = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (pcm_ptr) env->ReleaseFloatArrayElements(stereo_pcm, pcm_ptr, JNI_ABORT);
        if (tensor_ptr) env->ReleaseFloatArrayElements(out_tensor, tensor_ptr, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (pcm_ptr) env->ReleaseFloatArrayElements(stereo_pcm, pcm_ptr, JNI_ABORT);
        if (tensor_ptr) env->ReleaseFloatArrayElements(out_tensor, tensor_ptr, JNI_ABORT);
        throwIllegalState(env, "STFT forward failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeInverse(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray in_tensor, jfloatArray out_stereo_pcm, jint num_bins) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine || !in_tensor || !out_stereo_pcm) {
        throwIllegalArgument(env, "STFT inverse received a null engine or array");
        return;
    }
    jfloat* tensor_ptr = nullptr;
    jfloat* pcm_ptr = nullptr;
    try {
        if (!engine->isValidNumBins(num_bins)) {
            throwIllegalArgument(env, "num_bins is invalid for the configured FFT size");
            return;
        }
        if ((jlong)env->GetArrayLength(in_tensor) < (jlong)4 * num_bins * sing::N_FRAMES ||
            (jlong)env->GetArrayLength(out_stereo_pcm) < (jlong)2 * sing::TOTAL_SAMPLES) {
            throwIllegalArgument(env, "STFT inverse array is smaller than the required size");
            return;
        }

        tensor_ptr = env->GetFloatArrayElements(in_tensor, nullptr);
        if (!tensor_ptr) return;
        pcm_ptr = env->GetFloatArrayElements(out_stereo_pcm, nullptr);
        if (!pcm_ptr) {
            env->ReleaseFloatArrayElements(in_tensor, tensor_ptr, JNI_ABORT);
            tensor_ptr = nullptr;
            return;
        }

        engine->inverse(tensor_ptr, pcm_ptr, num_bins);

        env->ReleaseFloatArrayElements(in_tensor, tensor_ptr, JNI_ABORT);
        tensor_ptr = nullptr;
        env->ReleaseFloatArrayElements(out_stereo_pcm, pcm_ptr, 0);
        pcm_ptr = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (tensor_ptr) env->ReleaseFloatArrayElements(in_tensor, tensor_ptr, JNI_ABORT);
        if (pcm_ptr) env->ReleaseFloatArrayElements(out_stereo_pcm, pcm_ptr, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (tensor_ptr) env->ReleaseFloatArrayElements(in_tensor, tensor_ptr, JNI_ABORT);
        if (pcm_ptr) env->ReleaseFloatArrayElements(out_stereo_pcm, pcm_ptr, JNI_ABORT);
        throwIllegalState(env, "STFT inverse failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeCenterCutTensor(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray tensor, jint num_bins) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine || !tensor) {
        throwIllegalArgument(env, "STFT center cut received a null engine or array");
        return;
    }
    if (!engine->isValidCenterBins(num_bins) ||
        (jlong)env->GetArrayLength(tensor) < (jlong)4 * num_bins * sing::N_FRAMES) {
        throwIllegalArgument(env, "num_bins or tensor size is invalid for center cut");
        return;
    }
    jfloat* data = nullptr;
    try {
        data = env->GetFloatArrayElements(tensor, nullptr);
        if (!data) return;
        engine->centerCutTensor(data, num_bins);
        env->ReleaseFloatArrayElements(tensor, data, 0);
        data = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (data) env->ReleaseFloatArrayElements(tensor, data, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (data) env->ReleaseFloatArrayElements(tensor, data, JNI_ABORT);
        throwIllegalState(env, "STFT center cut tensor failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeCenterCutPcm(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray pcm,
        jfloatArray out, jint frames) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::StftEngine*>(handle);
    if (!engine || !pcm || !out || frames <= 1) {
        throwIllegalArgument(env, "STFT center cut PCM received invalid arguments");
        return;
    }
    if ((jlong)env->GetArrayLength(pcm) < (jlong)frames * 2 ||
        (jlong)env->GetArrayLength(out) < (jlong)frames * 2) {
        throwIllegalArgument(env, "STFT center cut PCM arrays are too small");
        return;
    }
    jfloat* input = nullptr;
    jfloat* output = nullptr;
    try {
        input = env->GetFloatArrayElements(pcm, nullptr);
        if (!input) return;
        output = env->GetFloatArrayElements(out, nullptr);
        if (!output) {
            env->ReleaseFloatArrayElements(pcm, input, JNI_ABORT);
            input = nullptr;
            return;
        }
        engine->centerCutPcm(input, output, frames);
        env->ReleaseFloatArrayElements(pcm, input, JNI_ABORT);
        input = nullptr;
        env->ReleaseFloatArrayElements(out, output, 0);
        output = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (input) env->ReleaseFloatArrayElements(pcm, input, JNI_ABORT);
        if (output) env->ReleaseFloatArrayElements(out, output, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (input) env->ReleaseFloatArrayElements(pcm, input, JNI_ABORT);
        if (output) env->ReleaseFloatArrayElements(out, output, JNI_ABORT);
        throwIllegalState(env, "STFT center cut PCM failed");
    }
}

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeResamplerCreate(
        JNIEnv* env, jclass /*clazz*/, jint fromRate, jint toRate) {
    try {
        return reinterpret_cast<jlong>(new sing::StereoResampler(fromRate, toRate));
    } catch (const std::exception& e) {
        throwIllegalArgument(env, e.what());
        return 0;
    } catch (...) {
        throwIllegalArgument(env, "Resampler init failed");
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeResamplerProcess(
        JNIEnv* env, jclass /*clazz*/, jlong handle, jfloatArray inPcm, jint inFrames, jfloatArray outPcm) {
    if (!env) return 0;
    auto* resampler = reinterpret_cast<sing::StereoResampler*>(handle);
    if (!resampler || !inPcm || !outPcm) return 0;
    const int capacity = env->GetArrayLength(outPcm) / 2;
    try {
        if (inFrames < 0 || inFrames > env->GetArrayLength(inPcm) / 2 ||
            capacity < resampler->maxOutputFrames(inFrames))
            throw std::invalid_argument("Invalid resampler buffer size");
    } catch (const std::exception& e) {
        throwIllegalArgument(env, e.what());
        return 0;
    } catch (...) {
        throwIllegalArgument(env, "Invalid resampler buffer size");
        return 0;
    }

    jfloat* in_ptr = env->GetFloatArrayElements(inPcm, nullptr);
    if (!in_ptr) return 0;
    jfloat* out_ptr = env->GetFloatArrayElements(outPcm, nullptr);
    if (!out_ptr) {
        env->ReleaseFloatArrayElements(inPcm, in_ptr, JNI_ABORT);
        return 0;
    }

    int out_frames = 0;
    bool failed = false;
    std::string errorMessage;
    try {
        out_frames = resampler->resample(in_ptr, inFrames, out_ptr, capacity);
    } catch (const std::exception& e) {
        errorMessage = e.what();
        failed = true;
        out_frames = 0;
    } catch (...) {
        errorMessage = "Resampler process failed";
        failed = true;
        out_frames = 0;
    }

    env->ReleaseFloatArrayElements(inPcm, in_ptr, JNI_ABORT);
    env->ReleaseFloatArrayElements(outPcm, out_ptr, 0);

    if (failed) {
        throwIllegalState(env, errorMessage.c_str());
        return 0;
    }
    if (env->ExceptionCheck()) return 0;
    return out_frames;
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeResamplerFinish(
        JNIEnv* env, jclass, jlong handle, jfloatArray outPcm) {
    if (!env) return 0;
    auto* resampler = reinterpret_cast<sing::StereoResampler*>(handle);
    if (!resampler || !outPcm) return 0;
    jfloat* output = env->GetFloatArrayElements(outPcm, nullptr);
    if (!output) return 0;
    int written = 0;
    bool failed = false;
    std::string errorMessage;
    try {
        written = resampler->finish(output, env->GetArrayLength(outPcm) / 2);
    } catch (const std::exception& e) {
        errorMessage = e.what();
        failed = true;
        written = 0;
    } catch (...) {
        errorMessage = "Resampler finish failed";
        failed = true;
        written = 0;
    }
    env->ReleaseFloatArrayElements(outPcm, output, 0);
    if (failed) {
        throwIllegalState(env, errorMessage.c_str());
        return 0;
    }
    if (env->ExceptionCheck()) return 0;
    return written;
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeResamplerReset(
        JNIEnv* env, jclass /*clazz*/, jlong handle) {
    auto* resampler = reinterpret_cast<sing::StereoResampler*>(handle);
    if (!resampler) return;
    try {
        resampler->reset();
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "Resampler reset failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_StftEngine_nativeResamplerDestroy(
        JNIEnv* env, jclass /*clazz*/, jlong handle) {
    auto* resampler = reinterpret_cast<sing::StereoResampler*>(handle);
    if (!resampler) return;
    try {
        delete resampler;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "Resampler destroy failed");
    }
}

// VrDspEngine JNI Bindings

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeInit(JNIEnv* env, jobject /*thiz*/, jint windowFrames) {
    try {
        auto* engine = new sing::VrDspEngine(windowFrames);
        return reinterpret_cast<jlong>(engine);
    } catch (const std::invalid_argument& e) {
        throwIllegalArgument(env, e.what());
        return 0;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
        return 0;
    } catch (...) {
        throwIllegalState(env, "VR DSP init failed");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeDestroy(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::VrDspEngine*>(handle);
    if (!engine) return;
    try {
        delete engine;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "VR DSP destroy failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeReset(
        JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::VrDspEngine*>(handle);
    if (!engine) return;
    try {
        engine->reset();
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "VR DSP reset failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeSetWindowFrames(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jint windowFrames) {
    auto* engine = reinterpret_cast<sing::VrDspEngine*>(handle);
    if (!engine) return;
    try {
        if (!engine->setWindowFrames(windowFrames)) {
            throwIllegalArgument(env, "Invalid VR DSP window frames");
            return;
        }
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "VR DSP setWindowFrames failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeForward(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray stereoPcm, jfloatArray outTensor) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::VrDspEngine*>(handle);
    if (!engine || !stereoPcm || !outTensor) return;
    jfloat* pcm_ptr = nullptr;
    jfloat* tensor_ptr = nullptr;
    try {
        if (env->GetArrayLength(stereoPcm) < (jlong)2 * engine->getChunkSamples() ||
            env->GetArrayLength(outTensor) < (jlong)2 * sing::VR_TOTAL_BINS * engine->getWindowFrames()) return;

        pcm_ptr = env->GetFloatArrayElements(stereoPcm, nullptr);
        if (!pcm_ptr) return;
        tensor_ptr = env->GetFloatArrayElements(outTensor, nullptr);
        if (!tensor_ptr) {
            env->ReleaseFloatArrayElements(stereoPcm, pcm_ptr, JNI_ABORT);
            pcm_ptr = nullptr;
            return;
        }

        engine->forward(pcm_ptr, tensor_ptr);

        env->ReleaseFloatArrayElements(stereoPcm, pcm_ptr, JNI_ABORT);
        pcm_ptr = nullptr;
        env->ReleaseFloatArrayElements(outTensor, tensor_ptr, 0);
        tensor_ptr = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (pcm_ptr) env->ReleaseFloatArrayElements(stereoPcm, pcm_ptr, JNI_ABORT);
        if (tensor_ptr) env->ReleaseFloatArrayElements(outTensor, tensor_ptr, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (pcm_ptr) env->ReleaseFloatArrayElements(stereoPcm, pcm_ptr, JNI_ABORT);
        if (tensor_ptr) env->ReleaseFloatArrayElements(outTensor, tensor_ptr, JNI_ABORT);
        throwIllegalState(env, "VR DSP forward failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_VrDspEngine_nativeInverse(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray inMaskTensor, jfloatArray outStereoPcm, jboolean isInstrumental) {
    if (!env) return;
    auto* engine = reinterpret_cast<sing::VrDspEngine*>(handle);
    if (!engine || !inMaskTensor || !outStereoPcm) return;
    jfloat* tensor_ptr = nullptr;
    jfloat* pcm_ptr = nullptr;
    try {
        if (env->GetArrayLength(inMaskTensor) < (jlong)2 * sing::VR_TOTAL_BINS * engine->getRoiFrames() ||
            env->GetArrayLength(outStereoPcm) < (jlong)2 * engine->getRoiSamples()) return;

        tensor_ptr = env->GetFloatArrayElements(inMaskTensor, nullptr);
        if (!tensor_ptr) return;
        pcm_ptr = env->GetFloatArrayElements(outStereoPcm, nullptr);
        if (!pcm_ptr) {
            env->ReleaseFloatArrayElements(inMaskTensor, tensor_ptr, JNI_ABORT);
            tensor_ptr = nullptr;
            return;
        }

        engine->inverse(tensor_ptr, pcm_ptr, isInstrumental == JNI_TRUE);

        env->ReleaseFloatArrayElements(inMaskTensor, tensor_ptr, JNI_ABORT);
        tensor_ptr = nullptr;
        env->ReleaseFloatArrayElements(outStereoPcm, pcm_ptr, 0);
        pcm_ptr = nullptr;
        if (env->ExceptionCheck()) return;
    } catch (const std::exception& e) {
        if (tensor_ptr) env->ReleaseFloatArrayElements(inMaskTensor, tensor_ptr, JNI_ABORT);
        if (pcm_ptr) env->ReleaseFloatArrayElements(outStereoPcm, pcm_ptr, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (tensor_ptr) env->ReleaseFloatArrayElements(inMaskTensor, tensor_ptr, JNI_ABORT);
        if (pcm_ptr) env->ReleaseFloatArrayElements(outStereoPcm, pcm_ptr, JNI_ABORT);
        throwIllegalState(env, "VR DSP inverse failed");
    }
}

} // extern "C"
