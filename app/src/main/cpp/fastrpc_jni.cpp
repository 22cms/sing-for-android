#include <jni.h>
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <limits>
#include <mutex>

namespace {

struct FastRpcDspCapability {
  uint32_t domain;
  uint32_t attribute_ID;
  uint32_t capability;
};

typedef int (*fn_remote_handle_control)(uint32_t req, void* data, uint32_t datalen);
typedef int (*fn_remote_handle64_control)(uint64_t h, uint32_t req, void* data, uint32_t datalen);

std::mutex g_fastrpcMutex;
void* g_fastrpcHandle = nullptr;
fn_remote_handle_control g_remoteControl = nullptr;
fn_remote_handle64_control g_remoteControl64 = nullptr;

template <typename Fn>
Fn loadFastRpcSymbol(void* handle, const char* name) {
  void* sym = dlsym(handle, name);
  Fn fn = nullptr;
  if (sym) std::memcpy(&fn, &sym, sizeof(fn));
  return fn;
}

// Load libcdsprpc.so once and keep it alive for the process so the resolved
// control symbols stay valid across calls/threads. Failed attempts are not
// cached and remain retryable.
bool ensureFastRpcLoaded() {
  std::lock_guard<std::mutex> lock(g_fastrpcMutex);
  if (g_fastrpcHandle) {
    return g_remoteControl != nullptr || g_remoteControl64 != nullptr;
  }

  void* handle = dlopen("libcdsprpc.so", RTLD_NOW);
  if (!handle) {
    handle = dlopen("/vendor/lib64/libcdsprpc.so", RTLD_NOW);
  }
  if (!handle) {
    handle = dlopen("/vendor/lib/libcdsprpc.so", RTLD_NOW);
  }
  if (!handle) {
    return false;
  }

  auto ctrl = loadFastRpcSymbol<fn_remote_handle_control>(handle, "remote_handle_control");
  auto ctrl64 = loadFastRpcSymbol<fn_remote_handle64_control>(handle, "remote_handle64_control");
  if (!ctrl && !ctrl64) {
    dlclose(handle);
    return false;
  }
  g_fastrpcHandle = handle;
  g_remoteControl = ctrl;
  g_remoteControl64 = ctrl64;
  return true;
}

// Queries CDSP_DOMAIN_ID (3) via DSPRPC_GET_DSP_INFO (2). Returns false on failure.
bool queryCdspAttribute(uint32_t attributeId, uint32_t* outCapability) {
  if (!outCapability) return false;
  if (!ensureFastRpcLoaded()) return false;
  fn_remote_handle_control ctrl = nullptr;
  fn_remote_handle64_control ctrl64 = nullptr;
  {
    std::lock_guard<std::mutex> lock(g_fastrpcMutex);
    ctrl = g_remoteControl;
    ctrl64 = g_remoteControl64;
  }
  if (!ctrl && !ctrl64) return false;

  // domain = 3 (CDSP_DOMAIN_ID)
  FastRpcDspCapability cap = { 3, attributeId, 0 };
  // req = 2 (DSPRPC_GET_DSP_INFO)
  int ret = -1;
  if (ctrl) {
    ret = ctrl(2, &cap, sizeof(cap));
  }
  if (ret != 0 && ctrl64) {
    // The 64-bit variant takes an explicit handle. The invalid/default handle
    // selects the default domain, matching remote_handle_control().
    ret = ctrl64(~0ULL, 2, &cap, sizeof(cap));
  }
  if (ret != 0) {
    return false;
  }
  *outCapability = cap.capability;
  return true;
}

}  // namespace

extern "C" {

// Direct FastRPC query to CDSP for HEXAGON_CPU_ARCH.
// Uses the vendor FastRPC client library (libcdsprpc.so) present on all Qualcomm devices.
JNIEXPORT jstring JNICALL
Java_org_francasio_sing_util_NativeEnv_detectHexagonArch(JNIEnv* env, jclass) {
  if (!env) return nullptr;
  // attribute_ID = 6 (ARCH_VER)
  uint32_t cap = 0;
  if (!queryCdspAttribute(6, &cap) || cap == 0) {
    return nullptr;
  }

  uint32_t arch = cap & 0xFF;
  if (arch == 0) return nullptr;

  char buf[16];
  snprintf(buf, sizeof(buf), "V%X", arch);
  return env->NewStringUTF(buf);
}

// Queries HMX_SUPPORT_DEPTH (attribute_ID = 7). Returns -1 if unavailable, 0 if unsupported, >0 if supported.
JNIEXPORT jint JNICALL
Java_org_francasio_sing_util_NativeEnv_detectHexagonHmxSupport(JNIEnv*, jclass) {
  uint32_t cap = 0;
  if (!queryCdspAttribute(7, &cap)) {
    return -1;
  }
  if (cap > static_cast<uint32_t>(std::numeric_limits<jint>::max())) {
    return std::numeric_limits<jint>::max();
  }
  return static_cast<jint>(cap);
}

}  // extern "C"
