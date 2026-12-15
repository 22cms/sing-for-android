#include <jni.h>

#include "bandscnet_dsp.h"

#include <exception>
#include <new>
#include <stdexcept>

namespace {

void throwIllegalState(JNIEnv* env, const char* message) {
    if (!env || env->ExceptionCheck()) return;
    jclass cls = env->FindClass("java/lang/IllegalStateException");
    if (cls) {
        env->ThrowNew(cls, message ? message : "Band-SCNet native error");
        env->DeleteLocalRef(cls);
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeCreate(JNIEnv* env, jobject /*thiz*/) {
    try {
        auto* dsp = new (std::nothrow) sing::BandscnetDsp();
        if (!dsp) {
            throwIllegalState(env, "Band-SCNet allocation failed");
            return 0;
        }
        return reinterpret_cast<jlong>(dsp);
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
        return 0;
    } catch (...) {
        throwIllegalState(env, "Band-SCNet init failed");
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeDestroy(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp) return;
    try {
        delete dsp;
    } catch (const std::exception& e) {
        throwIllegalState(env, e.what());
    } catch (...) {
        throwIllegalState(env, "Band-SCNet destroy failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeReset(JNIEnv* env, jobject /*thiz*/, jlong handle) {
    (void)env;
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp) return;
    try {
        dsp->reset();
    } catch (...) {
        // reset only zeroes preallocated buffers; nothing useful to report.
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeAnalyze(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray jpcm, jfloatArray jtensor) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp || !jpcm || !jtensor) return;
    if (env->GetArrayLength(jpcm) < sing::BandscnetDsp::BLOCK * 2 ||
        env->GetArrayLength(jtensor) < sing::BandscnetDsp::INPUT_SIZE) return;

    jfloat* pcm = nullptr;
    jfloat* tensor = nullptr;
    try {
        pcm = env->GetFloatArrayElements(jpcm, nullptr);
        if (!pcm) return;
        tensor = env->GetFloatArrayElements(jtensor, nullptr);
        if (!tensor) {
            env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
            pcm = nullptr;
            return;
        }
        dsp->analyze(pcm, tensor);
        env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
        pcm = nullptr;
        env->ReleaseFloatArrayElements(jtensor, tensor, 0);
        tensor = nullptr;
    } catch (const std::exception& e) {
        if (pcm) env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
        if (tensor) env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (pcm) env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
        if (tensor) env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        throwIllegalState(env, "Band-SCNet analyze failed");
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeSynthesize(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray jtensor,
        jfloatArray jvocals, jfloatArray jaccompaniment) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp || !jtensor || !jvocals) return;
    if (env->GetArrayLength(jtensor) < sing::BandscnetDsp::OUTPUT_SIZE ||
        env->GetArrayLength(jvocals) < sing::BandscnetDsp::BLOCK * 2) return;

    jfloat* tensor = nullptr;
    jfloat* vocals = nullptr;
    jfloat* accomp = nullptr;
    try {
        tensor = env->GetFloatArrayElements(jtensor, nullptr);
        if (!tensor) return;
        vocals = env->GetFloatArrayElements(jvocals, nullptr);
        if (!vocals) {
            env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
            tensor = nullptr;
            return;
        }
        if (jaccompaniment && env->GetArrayLength(jaccompaniment) >= sing::BandscnetDsp::BLOCK * 2) {
            accomp = env->GetFloatArrayElements(jaccompaniment, nullptr);
        }

        dsp->synthesize(tensor, vocals, accomp);

        env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        tensor = nullptr;
        env->ReleaseFloatArrayElements(jvocals, vocals, 0);
        vocals = nullptr;
        if (accomp) {
            env->ReleaseFloatArrayElements(jaccompaniment, accomp, 0);
            accomp = nullptr;
        }
    } catch (const std::exception& e) {
        if (tensor) env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        if (vocals) env->ReleaseFloatArrayElements(jvocals, vocals, JNI_ABORT);
        if (accomp) env->ReleaseFloatArrayElements(jaccompaniment, accomp, JNI_ABORT);
        throwIllegalState(env, e.what());
    } catch (...) {
        if (tensor) env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        if (vocals) env->ReleaseFloatArrayElements(jvocals, vocals, JNI_ABORT);
        if (accomp) env->ReleaseFloatArrayElements(jaccompaniment, accomp, JNI_ABORT);
        throwIllegalState(env, "Band-SCNet synthesize failed");
    }
}

} // extern "C"
