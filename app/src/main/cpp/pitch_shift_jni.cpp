#include <jni.h>
#include "pitch_shift_engine.h"

extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeCreate(
        JNIEnv* /*env*/, jclass /*clazz*/, jint sampleRate, jint channels) {
    try {
        auto* engine = new sing::PitchShiftEngine(sampleRate, channels);
        return reinterpret_cast<jlong>(engine);
    } catch (...) {
        return 0;
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeDestroy(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    try {
        delete reinterpret_cast<sing::PitchShiftEngine*>(handle);
    } catch (...) {
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeConfigure(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle,
        jfloat semitones, jboolean preserveVocalFormants, jboolean ecoMode, jboolean enabled) {
    auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
    if (!engine) return;
    try {
        engine->configure(
            semitones,
            preserveVocalFormants == JNI_TRUE,
            ecoMode == JNI_TRUE,
            enabled == JNI_TRUE
        );
    } catch (...) {
    }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeReset(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
    if (!engine) return;
    try {
        engine->reset();
    } catch (...) {
    }
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeProcessSingle(
        JNIEnv* env, jclass /*clazz*/, jlong handle,
        jfloatArray inInterleaved, jint inFrames,
        jfloatArray outInterleaved, jint maxOutFrames, jboolean isFinal) {
    if (!env) return 0;
    jfloat* inPtr = nullptr;
    jfloat* outPtr = nullptr;
    try {
        auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
        if (!engine || !outInterleaved || inFrames < 0 || maxOutFrames <= 0) return 0;
        if ((jlong)env->GetArrayLength(outInterleaved) < (jlong)maxOutFrames * 2) return 0;

        if (inFrames > 0) {
            if (!inInterleaved ||
                (jlong)env->GetArrayLength(inInterleaved) < (jlong)inFrames * 2) return 0;
            inPtr = env->GetFloatArrayElements(inInterleaved, nullptr);
            if (!inPtr) return 0;
        }

        outPtr = env->GetFloatArrayElements(outInterleaved, nullptr);
        if (!outPtr) {
            if (inPtr) env->ReleaseFloatArrayElements(inInterleaved, inPtr, JNI_ABORT);
            return 0;
        }

        const int produced = engine->processSingle(
            inPtr, inFrames, maxOutFrames, outPtr, isFinal == JNI_TRUE
        );

        if (inPtr) env->ReleaseFloatArrayElements(inInterleaved, inPtr, JNI_ABORT);
        inPtr = nullptr;
        env->ReleaseFloatArrayElements(outInterleaved, outPtr, 0);
        outPtr = nullptr;
        if (env->ExceptionCheck()) return 0;
        return produced;
    } catch (...) {
        if (inPtr) env->ReleaseFloatArrayElements(inInterleaved, inPtr, JNI_ABORT);
        if (outPtr) env->ReleaseFloatArrayElements(outInterleaved, outPtr, JNI_ABORT);
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeProcessDual(
        JNIEnv* env, jclass /*clazz*/, jlong handle,
        jfloatArray instInterleaved, jfloatArray vocalInterleaved, jint inFrames,
        jfloat instGain, jfloat vocalGain,
        jfloatArray outInterleaved, jint maxOutFrames, jboolean isFinal) {
    if (!env) return 0;
    jfloat* instPtr = nullptr;
    jfloat* vocalPtr = nullptr;
    jfloat* outPtr = nullptr;
    try {
        auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
        if (!engine || !outInterleaved || inFrames < 0 || maxOutFrames <= 0) return 0;
        if ((jlong)env->GetArrayLength(outInterleaved) < (jlong)maxOutFrames * 2) return 0;

        if (inFrames > 0) {
            if (!instInterleaved || !vocalInterleaved ||
                (jlong)env->GetArrayLength(instInterleaved) < (jlong)inFrames * 2 ||
                (jlong)env->GetArrayLength(vocalInterleaved) < (jlong)inFrames * 2) {
                return 0;
            }
            instPtr = env->GetFloatArrayElements(instInterleaved, nullptr);
            vocalPtr = env->GetFloatArrayElements(vocalInterleaved, nullptr);
            if (!instPtr || !vocalPtr) {
                if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
                if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
                return 0;
            }
        }

        outPtr = env->GetFloatArrayElements(outInterleaved, nullptr);
        if (!outPtr) {
            if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
            if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
            return 0;
        }

        const int produced = engine->processDual(
            instPtr, vocalPtr, inFrames, instGain, vocalGain, maxOutFrames, outPtr, isFinal == JNI_TRUE
        );

        if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
        instPtr = nullptr;
        if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
        vocalPtr = nullptr;
        env->ReleaseFloatArrayElements(outInterleaved, outPtr, 0);
        outPtr = nullptr;
        if (env->ExceptionCheck()) return 0;
        return produced;
    } catch (...) {
        if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
        if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
        if (outPtr) env->ReleaseFloatArrayElements(outInterleaved, outPtr, JNI_ABORT);
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeProcessTriple(
        JNIEnv* env, jclass /*clazz*/, jlong handle,
        jfloatArray instInterleaved, jfloatArray vocalInterleaved, jfloatArray sideInterleaved, jint inFrames,
        jfloat instGain, jfloat vocalGain, jfloat sideGain,
        jfloatArray outInterleaved, jint maxOutFrames, jboolean isFinal) {
    if (!env) return 0;
    jfloat* instPtr = nullptr;
    jfloat* vocalPtr = nullptr;
    jfloat* sidePtr = nullptr;
    jfloat* outPtr = nullptr;
    try {
        auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
        if (!engine || !outInterleaved || inFrames < 0 || maxOutFrames <= 0) return 0;
        if ((jlong)env->GetArrayLength(outInterleaved) < (jlong)maxOutFrames * 2) return 0;

        if (inFrames > 0) {
            if (!instInterleaved || !vocalInterleaved || !sideInterleaved ||
                (jlong)env->GetArrayLength(instInterleaved) < (jlong)inFrames * 2 ||
                (jlong)env->GetArrayLength(vocalInterleaved) < (jlong)inFrames * 2 ||
                (jlong)env->GetArrayLength(sideInterleaved) < (jlong)inFrames * 2) {
                return 0;
            }
            instPtr = env->GetFloatArrayElements(instInterleaved, nullptr);
            vocalPtr = env->GetFloatArrayElements(vocalInterleaved, nullptr);
            sidePtr = env->GetFloatArrayElements(sideInterleaved, nullptr);
            if (!instPtr || !vocalPtr || !sidePtr) {
                if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
                if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
                if (sidePtr) env->ReleaseFloatArrayElements(sideInterleaved, sidePtr, JNI_ABORT);
                return 0;
            }
        }

        outPtr = env->GetFloatArrayElements(outInterleaved, nullptr);
        if (!outPtr) {
            if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
            if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
            if (sidePtr) env->ReleaseFloatArrayElements(sideInterleaved, sidePtr, JNI_ABORT);
            return 0;
        }

        const int produced = engine->processTriple(
            instPtr, vocalPtr, sidePtr, inFrames, instGain, vocalGain, sideGain, maxOutFrames, outPtr, isFinal == JNI_TRUE
        );

        if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
        instPtr = nullptr;
        if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
        vocalPtr = nullptr;
        if (sidePtr) env->ReleaseFloatArrayElements(sideInterleaved, sidePtr, JNI_ABORT);
        sidePtr = nullptr;
        env->ReleaseFloatArrayElements(outInterleaved, outPtr, 0);
        outPtr = nullptr;
        if (env->ExceptionCheck()) return 0;
        return produced;
    } catch (...) {
        if (instPtr) env->ReleaseFloatArrayElements(instInterleaved, instPtr, JNI_ABORT);
        if (vocalPtr) env->ReleaseFloatArrayElements(vocalInterleaved, vocalPtr, JNI_ABORT);
        if (sidePtr) env->ReleaseFloatArrayElements(sideInterleaved, sidePtr, JNI_ABORT);
        if (outPtr) env->ReleaseFloatArrayElements(outInterleaved, outPtr, JNI_ABORT);
        return 0;
    }
}

JNIEXPORT jint JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativePendingFrames(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
    try {
        return engine ? engine->pendingFrames() : 0;
    } catch (...) {
        return 0;
    }
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeHasPendingOutput(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
    try {
        return (engine && engine->hasPendingOutput()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_PitchShiftEngine_nativeIsActive(
        JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    auto* engine = reinterpret_cast<sing::PitchShiftEngine*>(handle);
    try {
        return (engine && engine->isActive()) ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

} // extern "C"
