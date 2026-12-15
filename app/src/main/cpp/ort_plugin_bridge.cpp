#include "ort_include/onnxruntime_c_api.h"
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <map>
#include <mutex>
#include <stdexcept>
#include <string>
#include <vector>

#define PLOG(...) __android_log_print(ANDROID_LOG_INFO, "AppleSing_OrtPlugin", __VA_ARGS__)
#define PERR(...) __android_log_print(ANDROID_LOG_ERROR, "AppleSing_OrtPlugin", __VA_ARGS__)

namespace {

using OrtGetApiBaseFn = const OrtApiBase* (ORT_API_CALL*)();

std::mutex g_regMutex;
// Registration is scoped to the OrtEnv instance that owns the EP library.
std::map<const void*, std::map<std::string, std::string>> g_registeredLibs;

std::mutex g_ortApiMutex;
const OrtApi* g_ortApi = nullptr;
void* g_ortLibHandle = nullptr;  // retained for process lifetime

const OrtApi* resolveOrtApi() {
    std::lock_guard<std::mutex> lock(g_ortApiMutex);
    if (g_ortApi) return g_ortApi;
    void* handle = dlopen("libonnxruntime.so", RTLD_NOLOAD | RTLD_LAZY);
    if (!handle) {
        handle = dlopen("libonnxruntime.so", RTLD_NOW | RTLD_GLOBAL);
    }
    if (!handle) {
        PERR("dlopen(libonnxruntime.so) failed: %s", dlerror());
        return nullptr;
    }
    auto getApiBase = reinterpret_cast<OrtGetApiBaseFn>(dlsym(handle, "OrtGetApiBase"));
    if (!getApiBase) {
        PERR("dlsym(OrtGetApiBase) failed: %s", dlerror());
        dlclose(handle);
        return nullptr;
    }
    const OrtApiBase* base = getApiBase();
    if (!base) {
        PERR("OrtGetApiBase returned null");
        dlclose(handle);
        return nullptr;
    }
    // Keep in sync with NativeLibDownloader.ORT_API_VERSION (ORT 1.31.0).
    const OrtApi* api = base->GetApi(31);
    if (!api) {
        PERR("OrtApiBase::GetApi(31) returned null");
        dlclose(handle);
        return nullptr;
    }
    g_ortLibHandle = handle;
    g_ortApi = api;
    return api;
}

bool checkStatus(const OrtApi* api, OrtStatus* status, const char* context) {
    if (!status) return true;
    const char* msg = api->GetErrorMessage(status);
    PERR("%s failed: %s", context, msg ? msg : "unknown error");
    api->ReleaseStatus(status);
    return false;
}

std::string jstringToUtf8(JNIEnv* env, jstring s) {
    if (!s || env->ExceptionCheck()) return "";
    const char* raw = env->GetStringUTFChars(s, nullptr);
    if (!raw) return "";
    std::string out(raw);
    env->ReleaseStringUTFChars(s, raw);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_francasio_sing_audio_backend_OnnxBackendFactory_nativeAppendPluginEp(
    JNIEnv* env,
    jobject /* thiz */,
    jlong jEnvHandle,
    jlong jSessionOptionsHandle,
    jstring jRegistrationName,
    jstring jEpName,
    jstring jPluginPath,
    jobjectArray jOptionKeys,
    jobjectArray jOptionValues
) {
    try {
    if (!jEnvHandle || !jSessionOptionsHandle || !jRegistrationName || !jEpName || !jPluginPath) {
        return JNI_FALSE;
    }
    const OrtApi* api = resolveOrtApi();
    if (!api) return JNI_FALSE;

    const std::string regName = jstringToUtf8(env, jRegistrationName);
    const std::string targetEpName = jstringToUtf8(env, jEpName);
    const std::string pluginPath = jstringToUtf8(env, jPluginPath);
    if (regName.empty() || targetEpName.empty() || pluginPath.empty()) return JNI_FALSE;

    auto* ortEnv = reinterpret_cast<OrtEnv*>(static_cast<intptr_t>(jEnvHandle));
    auto* opts = reinterpret_cast<OrtSessionOptions*>(static_cast<intptr_t>(jSessionOptionsHandle));

    {
        std::lock_guard<std::mutex> lock(g_regMutex);
        auto& envLibs = g_registeredLibs[ortEnv];
        auto it = envLibs.find(regName);
        if (it == envLibs.end() || it->second != pluginPath) {
            if (targetEpName == "WebGpuExecutionProvider" || targetEpName == "WebGPU") {
                // ORT's Android OrtHardwareDevice discovery only enumerates CPU, so allow
                // the WebGPU plugin factory to advertise itself when no GPU device is listed.
                setenv("ORT_WEBGPU_EP_ALLOW_SOFTWARE_ADAPTER", "1", 0);
            }
            OrtStatus* regStatus = api->RegisterExecutionProviderLibrary(ortEnv, regName.c_str(), pluginPath.c_str());
            if (regStatus) {
                const char* msg = api->GetErrorMessage(regStatus);
                const bool alreadyReg = msg && strstr(msg, "already") != nullptr;
                if (!alreadyReg) {
                    PERR("RegisterExecutionProviderLibrary(%s, %s) failed: %s",
                         regName.c_str(), pluginPath.c_str(), msg ? msg : "unknown");
                    api->ReleaseStatus(regStatus);
                    return JNI_FALSE;
                }
                api->ReleaseStatus(regStatus);
            }
            envLibs[regName] = pluginPath;
            PLOG("Registered plugin EP '%s' from %s", regName.c_str(), pluginPath.c_str());
        }
    }

    const OrtEpDevice* const* devices = nullptr;
    size_t numDevices = 0;
    if (!checkStatus(api, api->GetEpDevices(ortEnv, &devices, &numDevices), "GetEpDevices")) {
        return JNI_FALSE;
    }
    if (!devices && numDevices > 0) {
        PERR("GetEpDevices returned null device array for %zu devices", numDevices);
        return JNI_FALSE;
    }

    std::vector<const OrtEpDevice*> matchedDevices;
    for (size_t i = 0; i < numDevices; i++) {
        if (!devices[i]) continue;
        const char* epName = api->EpDevice_EpName(devices[i]);
        if (epName && targetEpName == epName) {
            matchedDevices.push_back(devices[i]);
        }
    }

    if (matchedDevices.empty()) {
        PERR("No EP device matching '%s' found among %zu EP devices", targetEpName.c_str(), numDevices);
        for (size_t i = 0; i < numDevices; i++) {
            if (!devices[i]) continue;
            const char* epName = api->EpDevice_EpName(devices[i]);
            PLOG("Available EP device[%zu]: %s", i, epName ? epName : "<null>");
        }
        return JNI_FALSE;
    }

    std::vector<std::string> keyStrings;
    std::vector<std::string> valStrings;
    if ((jOptionKeys == nullptr) != (jOptionValues == nullptr)) {
        PERR("Option key/value arrays must both be provided or both be null");
        return JNI_FALSE;
    }
    if (jOptionKeys && jOptionValues) {
        const jsize keyLen = env->GetArrayLength(jOptionKeys);
        const jsize valLen = env->GetArrayLength(jOptionValues);
        if (keyLen != valLen) {
            PERR("Option key/value array length mismatch (%d vs %d)", (int)keyLen, (int)valLen);
            return JNI_FALSE;
        }
        const jsize count = keyLen;
        keyStrings.reserve(count);
        valStrings.reserve(count);
        for (jsize i = 0; i < count; i++) {
            auto jk = static_cast<jstring>(env->GetObjectArrayElement(jOptionKeys, i));
            auto jv = static_cast<jstring>(env->GetObjectArrayElement(jOptionValues, i));
            keyStrings.push_back(jstringToUtf8(env, jk));
            valStrings.push_back(jstringToUtf8(env, jv));
            if (jk) env->DeleteLocalRef(jk);
            if (jv) env->DeleteLocalRef(jv);
            if (env->ExceptionCheck()) return JNI_FALSE;
        }
    }

    std::vector<const char*> keyPtrs;
    std::vector<const char*> valPtrs;
    keyPtrs.reserve(keyStrings.size());
    valPtrs.reserve(valStrings.size());
    for (size_t i = 0; i < keyStrings.size(); i++) {
        keyPtrs.push_back(keyStrings[i].c_str());
        valPtrs.push_back(valStrings[i].c_str());
    }

    if (matchedDevices.size() > 1) {
        PLOG("EP '%s' exposes %zu devices; appending all matching devices",
             targetEpName.c_str(), matchedDevices.size());
    }
    if (!checkStatus(
            api,
            api->SessionOptionsAppendExecutionProvider_V2(
                opts,
                ortEnv,
                matchedDevices.data(),
                matchedDevices.size(),
                keyPtrs.empty() ? nullptr : keyPtrs.data(),
                valPtrs.empty() ? nullptr : valPtrs.data(),
                keyPtrs.size()),
            "SessionOptionsAppendExecutionProvider_V2")) {
        return JNI_FALSE;
    }

    PLOG("Appended plugin EP '%s' (%zu device(s), %zu options) to OrtSessionOptions",
         targetEpName.c_str(), matchedDevices.size(), keyPtrs.size());
    return JNI_TRUE;
    } catch (const std::exception& e) {
        PERR("nativeAppendPluginEp failed: %s", e.what());
        return JNI_FALSE;
    } catch (...) {
        PERR("nativeAppendPluginEp failed: unknown exception");
        return JNI_FALSE;
    }
}

} // extern "C"
