#include <jni.h>
#include <dlfcn.h>
#include <cstdint>
#include <cstdio>

namespace {

struct FastRpcDspCapability {
  uint32_t domain;
  uint32_t attribute_ID;
  uint32_t capability;
};

typedef int (*fn_remote_handle_control)(uint32_t req, void* data, uint32_t datalen);

// Queries CDSP_DOMAIN_ID (3) via DSPRPC_GET_DSP_INFO (2). Returns -1 on failure.
int32_t queryCdspAttribute(uint32_t attributeId) {
  void* handle = dlopen("libcdsprpc.so", RTLD_NOW);
  if (!handle) {
    handle = dlopen("/vendor/lib64/libcdsprpc.so", RTLD_NOW);
  }
  if (!handle) {
    return -1;
  }

  auto ctrl = (fn_remote_handle_control)dlsym(handle, "remote_handle_control");
  if (!ctrl) {
    ctrl = (fn_remote_handle_control)dlsym(handle, "remote_handle64_control");
  }
  if (!ctrl) {
    dlclose(handle);
    return -1;
  }

  // domain = 3 (CDSP_DOMAIN_ID)
  FastRpcDspCapability cap = { 3, attributeId, 0 };
  // req = 2 (DSPRPC_GET_DSP_INFO)
  int ret = ctrl(2, &cap, sizeof(cap));
  dlclose(handle);

  if (ret != 0) {
    return -1;
  }
  return static_cast<int32_t>(cap.capability);
}

}  // namespace

extern "C" {

// Direct FastRPC query to CDSP for HEXAGON_CPU_ARCH.
// Uses the vendor FastRPC client library (libcdsprpc.so) present on all Qualcomm devices.
JNIEXPORT jstring JNICALL
Java_org_francasio_sing_util_NativeEnv_detectHexagonArch(JNIEnv* env, jclass) {
  // attribute_ID = 6 (ARCH_VER)
  int32_t cap = queryCdspAttribute(6);
  if (cap <= 0) {
    return nullptr;
  }

  uint32_t arch = static_cast<uint32_t>(cap) & 0xFF;
  if (arch == 0) return nullptr;

  char buf[16];
  snprintf(buf, sizeof(buf), "V%X", arch);
  return env->NewStringUTF(buf);
}

// Queries HMX_SUPPORT_DEPTH (attribute_ID = 7). Returns -1 if unavailable, 0 if unsupported, >0 if supported.
JNIEXPORT jint JNICALL
Java_org_francasio_sing_util_NativeEnv_detectHexagonHmxSupport(JNIEnv*, jclass) {
  return queryCdspAttribute(7);
}

}  // extern "C"
