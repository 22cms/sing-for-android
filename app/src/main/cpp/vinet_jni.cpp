// JNI bridge for the Vi-NNet native engine (libsing_dsp).
// Exposes create/process/reset/destroy to NativeInferenceBackend.kt.
//
// The engine itself lives in vinet.cpp (compiled plan interpreter); we include
// it directly with VINET_NO_MAIN so the CLI entry point is skipped.
#define VINET_NO_MAIN
#include "vinet.cpp"

#include <jni.h>
#include <android/log.h>
#include <new>
#include <exception>
#include <cstdlib>
#include <fstream>
#include <sstream>
#include <algorithm>
#include <unistd.h>

namespace {

struct VinetHandle {
  Vinet v;
  // 64-byte aligned planar buffers for NEON/AVX-friendly loads and no false
  // sharing between the conversion and inference kernels.
  alignas(64) float planar_in[8192];   // [2, blockSize] planar, L then R
  alignas(64) float planar_out[8192];
};

}  // namespace

#define VLOG(...) __android_log_print(ANDROID_LOG_INFO,  "AppleSing_Vinet", __VA_ARGS__)
#define VERR(...) __android_log_print(ANDROID_LOG_ERROR, "AppleSing_Vinet", __VA_ARGS__)


namespace {
std::vector<int> detect_performance_cores(int want) {
  std::vector<std::pair<int,int>> found;
  for (int i=0;i<128;i++) {
    std::ostringstream p;
    p << "/sys/devices/system/cpu/cpu" << i << "/cpufreq/cpuinfo_max_freq";
    std::ifstream f(p.str());
    int k=0;
    if (f >> k) found.emplace_back(k,i);
  }
  if (found.empty()) return {};
  std::sort(found.begin(), found.end(), std::greater<std::pair<int,int>>());
  std::vector<int> res;
  int top = found.front().first;
  for (auto &pr : found) {
    if ((int)res.size() >= want) break;
    // keep performance-ish cores, dropping obvious efficiency tails when recognizable
    if (res.empty() || pr.first >= (int)(top*0.75)) res.push_back(pr.second);
  }
  if ((int)res.size() < want && !found.empty()) {
    while ((int)res.size()<want) {
      int cand = found[res.size()%found.size()].second;
      if (std::find(res.begin(),res.end(),cand)==res.end()) res.push_back(cand);
      else break;
    }
  }
  return res;
}
}
extern "C" {

JNIEXPORT jlong JNICALL
Java_org_francasio_sing_audio_backend_NativeInferenceBackend_nativeCreate(
    JNIEnv* env, jobject thiz, jstring jpath, jint threads) {
  (void)thiz;
  if (env == nullptr || jpath == nullptr) return 0;
  const char* path = env->GetStringUTFChars(jpath, nullptr);
  if (path == nullptr) return 0;

  VinetHandle* h = nullptr;
  jlong result = 0;
  try {
    h = new (std::nothrow) VinetHandle();
    if (h == nullptr) {
      env->ReleaseStringUTFChars(jpath, path);
      return 0;
    }

    const bool ok = h->v.load(path);
    if (!ok) {
      VERR("failed to load plan: %s", path);
    } else if (h->v.block_frames != Vinet::EXPECTED_FRAMES ||
               h->v.audio_slot < 0 || h->v.out_slot < 0 ||
               h->v.slot_size[h->v.audio_slot] != Vinet::EXPECTED_SLOT_SIZE ||
               h->v.slot_size[h->v.out_slot] != Vinet::EXPECTED_SLOT_SIZE) {
      VERR("unsupported plan layout: block=%d audio=%u out=%u", h->v.block_frames,
           h->v.audio_slot >= 0 ? h->v.slot_size[h->v.audio_slot] : 0u,
           h->v.out_slot >= 0 ? h->v.slot_size[h->v.out_slot] : 0u);
    } else {
      int n = (int)threads;
      if (n < 1) n = 1;
      auto perf = detect_performance_cores(8);
      if (perf.empty()) {
        for (int i = 0; i < n && i < 8; i++) perf.push_back(i);
      }
      if ((int)perf.size() < n) n = (int)perf.size();
      if (n < 1) n = 1;
      if (n > 8) n = 8;
      if ((int)perf.size() > n) perf.resize(n);
      h->v.init_threads(n - 1, perf);
      memset(h->planar_in, 0, sizeof(h->planar_in));
      memset(h->planar_out, 0, sizeof(h->planar_out));
      h->v.reset_states();
      VLOG("engine created: %d threads, %d slots, %d ops", n, (int)h->v.slot.size(),
           (int)h->v.ops.size());
      result = (jlong)(intptr_t)h;
      h = nullptr;  // ownership transferred to the Java handle
    }
  } catch (const std::exception& e) {
    VERR("nativeCreate failed: %s", e.what());
  } catch (...) {
    VERR("nativeCreate failed: unknown exception");
  }
  env->ReleaseStringUTFChars(jpath, path);
  if (h != nullptr) delete h;
  return result;
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_NativeInferenceBackend_nativeProcess(
    JNIEnv* env, jobject thiz, jlong handle, jfloatArray jin, jfloatArray jout,
    jint frameCount, jint blockSize) {
  (void)thiz;
  if (env == nullptr) return;
  auto* h = (VinetHandle*)(intptr_t)handle;
  if (h == nullptr || jin == nullptr || jout == nullptr) return;

  try {
    // The native plan is a fixed 4096-frame stereo-planar contract; reject any
    // other block size instead of misindexing the planar buffers.
    constexpr int kBlockFrames = Vinet::EXPECTED_FRAMES;
    if (blockSize != kBlockFrames) return;
    if (h->v.block_frames != kBlockFrames) return;
    if (h->v.audio_slot < 0 || h->v.out_slot < 0) return;

    // frameCount < blockSize is supported: the remainder of the block is
    // zero-padded and only the requested frameCount frames are copied out.
    int n = (int)frameCount;
    if (n < 0 || n > kBlockFrames) return;

    if (env->GetArrayLength(jin) < 2 * n || env->GetArrayLength(jout) < 2 * n) return;

    // interleaved stereo input -> planar [L(4096), R(4096)]
    jfloat* src = env->GetFloatArrayElements(jin, nullptr);
    if (src == nullptr) return;
    float* pl = h->planar_in;
    float* pr = pl + kBlockFrames;
    for (int i = 0; i < n; i++) {
      pl[i] = src[2 * i];
      pr[i] = src[2 * i + 1];
    }
    for (int i = n; i < kBlockFrames; i++) {
      pl[i] = 0.f;
      pr[i] = 0.f;
    }
    env->ReleaseFloatArrayElements(jin, src, JNI_ABORT);
    if (env->ExceptionCheck()) return;

    h->v.run_block(h->planar_in, h->planar_out);

    // planar output -> interleaved stereo
    jfloat* dst = env->GetFloatArrayElements(jout, nullptr);
    if (dst == nullptr) return;
    const float* ol = h->planar_out;
    const float* orr = ol + kBlockFrames;
    for (int i = 0; i < n; i++) {
      dst[2 * i] = ol[i];
      dst[2 * i + 1] = orr[i];
    }
    env->ReleaseFloatArrayElements(jout, dst, 0);
    (void)env->ExceptionCheck();
  } catch (const std::exception& e) {
    VERR("nativeProcess failed: %s", e.what());
  } catch (...) {
    VERR("nativeProcess failed: unknown exception");
  }
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_NativeInferenceBackend_nativeReset(
    JNIEnv* env, jobject thiz, jlong handle) {
  (void)thiz;
  auto* h = (VinetHandle*)(intptr_t)handle;
  if (h == nullptr) return;
  try {
    h->v.reset_states();
  } catch (const std::exception& e) {
    VERR("nativeReset failed: %s", e.what());
  } catch (...) {
    VERR("nativeReset failed: unknown exception");
  }
  if (env != nullptr) (void)env->ExceptionCheck();
}

JNIEXPORT void JNICALL
Java_org_francasio_sing_audio_backend_NativeInferenceBackend_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong handle) {
  (void)thiz;
  auto* h = (VinetHandle*)(intptr_t)handle;
  if (h == nullptr) return;
  try {
    VLOG("engine destroyed");
    delete h;   // Vinet destructor joins the worker pool
  } catch (const std::exception& e) {
    VERR("nativeDestroy failed: %s", e.what());
  } catch (...) {
    VERR("nativeDestroy failed: unknown exception");
  }
  if (env != nullptr) (void)env->ExceptionCheck();
}

// Java has no setenv(); the QNN/FastRPC stack reads its search paths from the
// process environment (ADSP_LIBRARY_PATH etc.), so expose it here.
JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_util_NativeEnv_setenv(
    JNIEnv* env, jclass, jstring name, jstring value) {
  if (env == nullptr || name == nullptr || value == nullptr) return JNI_FALSE;
  const char* n = env->GetStringUTFChars(name, nullptr);
  if (n == nullptr) return JNI_FALSE;
  const char* v = env->GetStringUTFChars(value, nullptr);
  jboolean ok = JNI_FALSE;
  if (v != nullptr && setenv(n, v, 1) == 0) ok = JNI_TRUE;
  if (n != nullptr) env->ReleaseStringUTFChars(name, n);
  if (v != nullptr) env->ReleaseStringUTFChars(value, v);
  if (env->ExceptionCheck()) return JNI_FALSE;
  return ok;
}

// Java has no chdir(); used only in debug mode so that libraries which write
// diagnostics relative to the process working directory (e.g. the QNN profiler)
// land inside the app cache dir.
JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_util_NativeEnv_chdir(
    JNIEnv* env, jclass, jstring path) {
  if (env == nullptr || path == nullptr) return JNI_FALSE;
  const char* p = env->GetStringUTFChars(path, nullptr);
  jboolean ok = JNI_FALSE;
  if (p != nullptr && chdir(p) == 0) ok = JNI_TRUE;
  if (p != nullptr) env->ReleaseStringUTFChars(path, p);
  if (env->ExceptionCheck()) return JNI_FALSE;
  return ok;
}

}  // extern "C"
