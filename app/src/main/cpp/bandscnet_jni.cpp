#include <jni.h>

#include "bandscnet_dsp.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeCreate(JNIEnv* /*env*/, jobject /*thiz*/) {
    auto* dsp = new sing::BandscnetDsp();
    return reinterpret_cast<jlong>(dsp);
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeDestroy(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    delete reinterpret_cast<sing::BandscnetDsp*>(handle);
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeReset(JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (dsp) dsp->reset();
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeAnalyze(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray jpcm, jfloatArray jtensor) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp || !jpcm || !jtensor) return;
    if (env->GetArrayLength(jpcm) < sing::BandscnetDsp::BLOCK * 2 ||
        env->GetArrayLength(jtensor) < sing::BandscnetDsp::INPUT_SIZE) return;

    jfloat* pcm = env->GetFloatArrayElements(jpcm, nullptr);
    if (!pcm) return;
    jfloat* tensor = env->GetFloatArrayElements(jtensor, nullptr);
    if (!tensor) {
        env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
        return;
    }
    dsp->analyze(pcm, tensor);
    env->ReleaseFloatArrayElements(jpcm, pcm, JNI_ABORT);
    env->ReleaseFloatArrayElements(jtensor, tensor, 0);
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_BandscnetDsp_nativeSynthesize(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jfloatArray jtensor,
        jfloatArray jvocals, jfloatArray jaccompaniment) {
    auto* dsp = reinterpret_cast<sing::BandscnetDsp*>(handle);
    if (!dsp || !jtensor || !jvocals) return;
    if (env->GetArrayLength(jtensor) < sing::BandscnetDsp::OUTPUT_SIZE ||
        env->GetArrayLength(jvocals) < sing::BandscnetDsp::BLOCK * 2) return;

    jfloat* tensor = env->GetFloatArrayElements(jtensor, nullptr);
    if (!tensor) return;
    jfloat* vocals = env->GetFloatArrayElements(jvocals, nullptr);
    if (!vocals) {
        env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
        return;
    }
    jfloat* accomp = nullptr;
    if (jaccompaniment && env->GetArrayLength(jaccompaniment) >= sing::BandscnetDsp::BLOCK * 2) {
        accomp = env->GetFloatArrayElements(jaccompaniment, nullptr);
    }

    dsp->synthesize(tensor, vocals, accomp);

    env->ReleaseFloatArrayElements(jtensor, tensor, JNI_ABORT);
    env->ReleaseFloatArrayElements(jvocals, vocals, 0);
    if (accomp) env->ReleaseFloatArrayElements(jaccompaniment, accomp, 0);
}

} // extern "C"
