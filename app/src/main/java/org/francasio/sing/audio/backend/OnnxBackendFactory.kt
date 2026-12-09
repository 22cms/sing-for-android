package org.francasio.sing.audio.backend

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtLoggingLevel
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.francasio.sing.audio.StftEngine
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.DeviceHelper
import org.francasio.sing.util.ModelLoader
import org.francasio.sing.util.NativeLibDownloader
import org.francasio.sing.util.NativeEnv

object OnnxBackendFactory {
    private const val TAG = "AppleSing_OnnxFactory"

    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null
    @Volatile
    private var onnxNativeLibsLoaded = false
    @Volatile
    private var vendorNativeLibsLoaded = false

    /**
     * Diagnostic level (set via the benchmark intent extra "qnn_debug"): 0 off,
     * 1 = QNN detailed profiling, 2 = + move process working directory into the
     * cache dir (so profiler output is writable), 3 = + rpc_control_latency.
     * Never non-zero in normal operation.
     */
    @Volatile
    var qnnDebug = 0

    /**
     * Benchmark-only switch (intent extra "bypass_xnnpack"): keep the default ORT
     * CPU execution provider instead of adding XNNPACK for FP32 models. Needed to
     * measure the plain CPU EP against the XNNPACK EP on the same graph.
     */
    @Volatile
    var bypassXnnpack = false

    @JvmStatic
    @Synchronized
    fun createBackend(
        context: Context,
        modelFile: File,
        threads: Int,
        target: String,
        modelInfo: ModelLoader.ModelInfo,
        moduleApkPath: String
    ): InferenceBackend {
        val requireQnn = target != SingSettings.TARGET_CPU && target != SingSettings.TARGET_GPU
        ensureOnnxNativeLibrariesLoaded(context, moduleApkPath, requireQnn = requireQnn)

        // Make the extracted cache dir visible to the classloader's native library
        // search path so ONNX Runtime's static initializer (which calls
        // System.loadLibrary) can resolve the cached .so files.
        val cacheDir = File(context.cacheDir, "ort_libs_${if ((android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a").startsWith("arm64")) "arm64-v8a" else (android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a")}")
        addNativeLibraryPath(context, cacheDir)
        try {
            val existing = System.getenv("LD_LIBRARY_PATH") ?: ""
            NativeEnv.setenv("LD_LIBRARY_PATH", cacheDir.absolutePath + (if (existing.isNotEmpty()) ":$existing" else ""))
        } catch (_: Throwable) {}

        // Bypass OnnxRuntime's Android static initializer (which calls
        // System.loadLibrary and cannot see our cache dir) by pre-loading the
        // native libs and initialising the API handle via reflection.
        try {
            val moduleCl = org.francasio.sing.util.ModelLoader::class.java.classLoader
            val cls = Class.forName("ai.onnxruntime.OnnxRuntime", false, moduleCl)
            val initMethod = cls.getDeclaredMethod("initialiseAPIBase", Int::class.javaPrimitiveType)
            initMethod.isAccessible = true
            val handle = initMethod.invoke(null, 23) as Long
            val handleField = cls.getDeclaredField("ortApiHandle")
            handleField.isAccessible = true
            handleField.setLong(null, handle)
            val loadedField = cls.getDeclaredField("loaded")
            loadedField.isAccessible = true
            loadedField.setBoolean(null, true)
            Log.i(TAG, "Pre-initialized OnnxRuntime API handle: $handle")
        } catch (t: Throwable) {
            Log.w(TAG, "Reflection init failed: ${t.message}")
        }
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        val session = createSessionWithBestProvider(
            context, env, modelFile.absolutePath, threads, target, modelInfo, moduleApkPath
        )
        ortSession = session

        return OnnxInferenceBackend(env, session, activeProviderName, activeProviderShort, modelInfo)
    }

    var activeProviderName: String = "Unknown"
        private set
    var activeProviderShort: String = "Unknown"
        private set

    fun ensureVendorNativeLibrariesLoaded(context: Context, moduleApkPath: String = "", onProgress: (String, Float) -> Unit = { _, _ -> }) {
        if (vendorNativeLibsLoaded) return
        synchronized(this) {
            if (vendorNativeLibsLoaded) return
            try { System.loadLibrary("sing_dsp") } catch (_: Throwable) {}
            val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val abiDirName = if (primaryAbi.startsWith("arm64")) "arm64" else primaryAbi
            setupFastRpcSearchPaths(context, moduleApkPath, primaryAbi)
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            if (File(nativeDir, "libQnnHtp.so").exists()) {
                Log.i(TAG, "Vendor/QNN libs already present in nativeLibraryDir")
                vendorNativeLibsLoaded = true
                return
            }
            if (moduleApkPath.isNotEmpty() && File(File(moduleApkPath).parentFile, "lib/$abiDirName/libQnnHtp.so").exists()) {
                Log.i(TAG, "Vendor/QNN libs already present in module lib dir")
                vendorNativeLibsLoaded = true
                return
            }
            val targetDir = File(context.cacheDir, "ort_libs_$primaryAbi")
            targetDir.mkdirs()
            if (NativeLibDownloader.runtimeVariant(context) == org.francasio.sing.util.OnnxRuntimeVariant.QNN && !NativeLibDownloader.isQnnRuntimeInstalled(context)) {
                Log.i(TAG, "QNN runtime native libs missing - attempting download")
                NativeLibDownloader.downloadQnnRuntime(context, onProgress)
            }
            // If a specific skeleton is known, explicitly preload its matching stub.
            // When all skeletons are extracted for an unmapped SoC, we do NOT load arbitrary
            // stubs to prevent symbol collision; libQnnHtp.so will dlopen the correct stub via $ORIGIN.
            val skel = NativeLibDownloader.requiredSkeleton(context)
            if (skel != null) {
                val stubFile = File(targetDir, "libQnnHtp${skel}Stub.so")
                if (stubFile.exists()) {
                    try {
                        System.load(stubFile.absolutePath)
                        Log.i(TAG, "Successfully loaded vendor stub library: ${stubFile.name}")
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed loading ${stubFile.name}: ${t.message}")
                    }
                }
            }
            val vendorLibs = listOf(
                "libc++.so", "ld-android.so", "libdl_android.so", "libbase.so",
                "libdmabufheap.so", "libcutils.so", "libvndksupport.so", "libutils.so",
                "libhardware.so", "libhidlbase.so", "libvmmem.so",
                "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so",
                "libQnnSystem.so", "libQnnHtp.so"
            )
            for (libName in vendorLibs) {
                val candidates = if (libName == "libdl_android.so")
                    listOf("libdl_android.so", "libdl_android_stub.so") else listOf(libName)
                var loaded = false
                for (candidate in candidates) {
                    val libFile = File(targetDir, candidate)
                    if (!libFile.exists()) continue
                    try {
                        System.load(libFile.absolutePath)
                        Log.i(TAG, "Successfully loaded vendor native library: ${libFile.name}")
                        loaded = true
                        break
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed loading ${libFile.name}: ${t.message}")
                    }
                }
                if (!loaded && (libName == "libcdsprpc.so" || libName == "vendor.qti.hardware.dsp@1.0.so")) {
                    try {
                        val bareName = libName.removePrefix("lib").removeSuffix(".so")
                        System.loadLibrary(bareName)
                        Log.i(TAG, "Successfully loaded system $libName via loadLibrary")
                    } catch (t: Throwable) {
                        Log.w(TAG, "System.loadLibrary($libName) failed: ${t.message}")
                    }
                }
            }
            vendorNativeLibsLoaded = true
        }
    }

    fun ensureOnnxNativeLibrariesLoaded(
        context: Context,
        moduleApkPath: String = "",
        requireQnn: Boolean = true,
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ) {
        if (onnxNativeLibsLoaded) return
        synchronized(this) {
            if (onnxNativeLibsLoaded) return

            try {
                System.loadLibrary("sing_dsp")
            } catch (_: Throwable) {}
            try {
                System.loadLibrary("onnxruntime")
                System.loadLibrary("onnxruntime4j_jni")
                Log.i(TAG, "ONNX Native libraries loaded directly via System.loadLibrary")
            } catch (t: Throwable) {
                Log.i(TAG, "Direct System.loadLibrary for ONNX failed: ${t.message}, attempting extraction")
            }

            val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            val abiDirName = if (primaryAbi.startsWith("arm64")) "arm64" else primaryAbi

            // Must happen before the FastRPC transport library is loaded below:
            // covers every path (extraction, nativeLibraryDir, module lib dir).
            setupFastRpcSearchPaths(context, moduleApkPath, primaryAbi)

            // Check if already extracted by Package Manager
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            if (File(nativeDir, "libQnnHtp.so").exists()) {
                Log.i(TAG, "Native QNN libraries already present in nativeLibraryDir: ${nativeDir.absolutePath}")
                onnxNativeLibsLoaded = true
                return
            }
            if (moduleApkPath.isNotEmpty() && File(File(moduleApkPath).parentFile, "lib/$abiDirName/libQnnHtp.so").exists()) {
                Log.i(TAG, "Native QNN libraries already present in module lib dir")
                onnxNativeLibsLoaded = true
                return
            }

            val targetDir = File(context.cacheDir, "ort_libs_$primaryAbi")
            targetDir.mkdirs()

            // If the native libs are not already present (e.g. downloadable build),
            // fetch them from Maven Central before attempting APK extraction.
            if (!NativeLibDownloader.isOnnxRuntimeInstalled(context)) {
                Log.i(TAG, "ONNX Runtime native libs missing - attempting download")
                NativeLibDownloader.downloadOnnxRuntime(context, onProgress)
            }
            if (requireQnn && NativeLibDownloader.runtimeVariant(context) == org.francasio.sing.util.OnnxRuntimeVariant.QNN && !NativeLibDownloader.isQnnRuntimeInstalled(context)) {
                Log.i(TAG, "QNN runtime native libs missing - attempting download")
                NativeLibDownloader.downloadQnnRuntime(context, onProgress)
            }

            // ONNX Runtime + QNN accelerator are downloaded from Maven by
            // NativeLibDownloader (see above); they are NOT shipped in the APK, so
            // there is nothing to extract from it here. The previous extraction
            // loop only polluted the cache dir with libsing_dsp.so and friends.
            Log.i(TAG, "ONNX/QNN native libraries expected in ${targetDir.absolutePath} (downloaded on demand)")

            // If a specific skeleton is known and targeted, explicitly preload its matching stub.
            // When all skeletons are kept (e.g. forced QNN mode via unmapped SoC popup),
            // bypass manual stub preloading entirely: libQnnHtp.so queries the DSP and dlopens
            // the matching stub dynamically on its own.
            val isAllSkeletonsMode = SingSettings.getQnnUnmappedSocMode(context) == SingSettings.QNN_UNMAPPED_ALL_SKELETONS
            val skel = if (isAllSkeletonsMode) null else NativeLibDownloader.requiredSkeleton(context)
            if (skel != null) {
                val stubFile = File(targetDir, "libQnnHtp${skel}Stub.so")
                if (stubFile.exists()) {
                    try {
                        System.load(stubFile.absolutePath)
                        Log.i(TAG, "Successfully loaded stub library: ${stubFile.name}")
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed loading stub ${stubFile.name}: ${t.message}")
                    }
                }
            } else if (isAllSkeletonsMode) {
                Log.i(TAG, "All skeletons mode active: bypassing manual stub preloader to let libQnnHtp.so choose dynamically")
            }

            val libsToLoad = listOf(
                "libc++.so",
                "ld-android.so",
                "libdl_android.so",
                "libbase.so",
                "libdmabufheap.so",
                "libcutils.so",
                "libvndksupport.so",
                "libutils.so",
                "libhardware.so",
                "libhidlbase.so",
                "libvmmem.so",
                "vendor.qti.hardware.dsp@1.0.so",
                "libcdsprpc.so",
                "libQnnSystem.so",
                "libQnnHtp.so",
                "libonnxruntime.so",
                "libonnxruntime4j_jni.so"
            )
            for (libName in libsToLoad) {
                val candidates = if (libName == "libdl_android.so")
                    listOf("libdl_android.so", "libdl_android_stub.so") else listOf(libName)
                var loaded = false
                for (candidate in candidates) {
                    val libFile = File(targetDir, candidate)
                    if (!libFile.exists()) continue
                    try {
                        System.load(libFile.absolutePath)
                        Log.i(TAG, "Successfully loaded ONNX/QNN native library: ${libFile.name}")
                        loaded = true
                        break
                    } catch (t: Throwable) {
                        Log.w(TAG, "Failed loading ${libFile.name}: ${t.message}")
                    }
                }
                if (!loaded && (libName == "libcdsprpc.so" || libName == "vendor.qti.hardware.dsp@1.0.so")) {
                    try {
                        val bareName = libName.removePrefix("lib").removeSuffix(".so")
                        System.loadLibrary(bareName)
                        Log.i(TAG, "Successfully loaded system $libName via loadLibrary")
                    } catch (t: Throwable) {
                        Log.w(TAG, "System.loadLibrary($libName) failed: ${t.message}")
                    }
                }
            }
            onnxNativeLibsLoaded = true
        }
    }

    /**
     * FastRPC (used by the QNN HTP stack) resolves DSP-side library requests on
     * the host filesystem using search paths taken from the process environment
     * (ADSP_LIBRARY_PATH, ";"-separated). Java has no setenv(), so this goes
     * through the JNI bridge in libsing_dsp.so. Must run before the FastRPC
     * transport library loads so the first FastRPC use sees the paths.
     */
    private fun setupFastRpcSearchPaths(context: Context, moduleApkPath: String, primaryAbi: String) {
        try {
            val dirs = mutableListOf<String>()
            val cacheLibs = File(context.cacheDir, "ort_libs_$primaryAbi")
            cacheLibs.mkdirs()
            dirs.add(cacheLibs.absolutePath)
            try {
                context.applicationInfo?.nativeLibraryDir?.let { dir ->
                    if (File(dir).exists()) dirs.add(dir)
                }
            } catch (_: Throwable) {}
            if (moduleApkPath.isNotEmpty()) {
                val abiDirName = if (primaryAbi.startsWith("arm64")) "arm64" else primaryAbi
                val moduleLibs = File(File(moduleApkPath).parentFile, "lib/$abiDirName")
                if (moduleLibs.exists()) dirs.add(moduleLibs.absolutePath)
            }
            for (envName in listOf("ADSP_LIBRARY_PATH", "DSP_LIBRARY_PATH")) {
                val existing = System.getenv(envName)
                val value = buildString {
                    dirs.forEach { append(it).append(';') }
                    if (!existing.isNullOrEmpty()) append(existing)
                }.trimEnd(';')
                val ok = NativeEnv.setenv(envName, value)
                Log.i(TAG, "FastRPC search path $envName set=$ok -> $value")
            }
            if ((qnnDebug and 2) != 0) {
                val chdirOk = try { NativeEnv.chdir(cacheLibs.absolutePath) } catch (t: Throwable) {
                    Log.w(TAG, "Debug chdir failed: ${t.message}"); false
                }
                Log.i(TAG, "Debug: process working directory moved to ${cacheLibs.absolutePath} ok=$chdirOk")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not set FastRPC search paths (${t.message}); QNN will not find its Skel libraries")
        }
    }

    /**
     * Debug helper: copy diagnostic files (QNN profiler output etc.) that were
     * written into the cache dir to the app external files dir, where adb can
     * pull them, and log what was found.
     */
    fun exportDebugArtifacts(context: Context) {
        try {
            val dest = context.getExternalFilesDir(null) ?: context.filesDir
            dest.mkdirs()
            val base = context.cacheDir
            val allFiles = base.walkTopDown().filter { it.isFile }.toList()
            // Log everything found so a missing artifact is distinguishable from a
            // filter mismatch (recursive: the QNN profile CSV lands in the
            // ort_libs_* subdirectory, not directly in cacheDir).
            for (f in allFiles.take(60)) {
                Log.i(TAG, "Debug cache file: ${f.relativeTo(base)} (${f.length()} bytes)")
            }
            val interesting = allFiles.filter { f ->
                !f.name.endsWith(".so") && (
                    f.name.contains("rofiling", ignoreCase = true) ||
                        f.name.contains("Qnn", ignoreCase = true) ||
                        f.name.endsWith(".csv") || f.name.endsWith(".json") ||
                        f.name.endsWith(".txt") || f.name.endsWith(".log")
                    )
            }
            if (interesting.isEmpty()) {
                Log.i(TAG, "Debug export: no profiling artifacts found in ${base.absolutePath}")
            }
            for (f in interesting) {
                val out = File(dest, f.name.substringAfterLast('/'))
                f.copyTo(out, overwrite = true)
                Log.i(TAG, "Debug exported: ${f.name} (${f.length()} bytes) -> ${out.absolutePath}")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Debug export failed: ${t.message}")
        }
    }

    /**
     * This device's per-process log quota regularly drops our log lines during the
     * burst of native QNN/FastRPC initialization logs (observed: "LOGS OVER PROC
     * QUOTA" right when the QNN error line would have been written), which made
     * silent CPU fallbacks impossible to diagnose from logcat alone. Record the
     * full exception chain to a file instead; in debug runs a copy also goes to
     * the external files dir, where adb can pull it.
     */
    private fun writeQnnErrorReport(context: Context, modelId: String, e: Throwable) {
        try {
            val sb = StringBuilder()
            sb.append("model: $modelId\n")
            sb.append("time: ${java.util.Date()}\n")
            var t: Throwable? = e
            var depth = 0
            while (t != null && depth < 6) {
                sb.append("\n=== [$depth] ${t.javaClass.name}: ${t.message}\n")
                sb.append(t.stackTraceToString())
                t = t.cause
                depth++
            }
            val f = File(context.cacheDir, "QnnErrorReport.txt")
            f.writeText(sb.toString())
            val dest = context.getExternalFilesDir(null) ?: context.filesDir
            dest.mkdirs()
            File(dest, "QnnErrorReport.txt").writeText(sb.toString())
        } catch (_: Throwable) {}
    }

    private fun findQnnLibrary(context: Context, moduleApkPath: String, libName: String): String? {
        if (!SingSettings.isArm64) return null
        ensureOnnxNativeLibrariesLoaded(context, moduleApkPath, requireQnn = true)
        ensureVendorNativeLibrariesLoaded(context, moduleApkPath)

        val primaryAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val abiDirName = if (primaryAbi.startsWith("arm64")) "arm64" else primaryAbi

        // 1. Direct check in applicationInfo.nativeLibraryDir
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val directLib = File(nativeDir, libName)
        if (directLib.exists() && directLib.canRead()) {
            Log.i(TAG, "Found $libName in nativeLibraryDir: ${directLib.absolutePath}")
            return directLib.absolutePath
        }

        // 2. Direct check in module APK's sibling lib directory (for Xposed / LSPatch)
        val candidatePaths = listOf(moduleApkPath, SingSettings.resolvedModulePath ?: "")
        for (apkPath in candidatePaths) {
            if (apkPath.isNotEmpty()) {
                val moduleLibDir = File(File(apkPath).parentFile, "lib/$abiDirName")
                val moduleLib = File(moduleLibDir, libName)
                if (moduleLib.exists() && moduleLib.canRead()) {
                    Log.i(TAG, "Found $libName in module lib dir: ${moduleLib.absolutePath}")
                    return moduleLib.absolutePath
                }
            }
        }

        // 3. Fallback to cacheDir/ort_libs_$primaryAbi
        val qnnDir = File(context.cacheDir, "ort_libs_$primaryAbi")
        val cachedLib = File(qnnDir, libName)
        if (cachedLib.exists() && cachedLib.length() > 0) {
            Log.i(TAG, "Found $libName in cacheDir: ${cachedLib.absolutePath}")
            return cachedLib.absolutePath
        }

        Log.w(TAG, "$libName not found")
        return null
    }

    private fun createSessionWithBestProvider(
        context: Context,
        env: OrtEnvironment,
        modelPath: String,
        threads: Int,
        target: String = org.francasio.sing.provider.SingSettings.TARGET_NPU,
        modelInfo: ModelLoader.ModelInfo,
        moduleApkPath: String = ""
    ): OrtSession {
        if (target == org.francasio.sing.provider.SingSettings.TARGET_CPU) {
            Log.i(TAG, "Target CPU selected. Configuring multi-threaded CPU inference for ${modelInfo.id}.")
            return createCpuSession(env, modelPath, threads, modelInfo)
        }

        if (target == org.francasio.sing.provider.SingSettings.TARGET_GPU) {
            val webgpuSession = tryWebGpuPluginSession(context, env, modelPath, modelInfo)
            if (webgpuSession != null) return webgpuSession
        }

        if (target == org.francasio.sing.provider.SingSettings.TARGET_NNAPI || target == org.francasio.sing.provider.SingSettings.TARGET_GPU) {
            try {
                Log.i(TAG, "Trying NNAPI Execution Provider for ${modelInfo.id} (target=$target)...")
                val opts = OrtSession.SessionOptions().apply {
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
                    setLoggerId("AppleSing_ORT")
                    addNnapi()
                }
                val session = try {
                    env.createSession(modelPath, opts)
                } finally {
                    opts.close()
                }
                activeProviderShort = if (target == org.francasio.sing.provider.SingSettings.TARGET_GPU) "ONNX NNAPI (GPU)" else "ONNX NNAPI"
                activeProviderName = "${modelInfo.precision} via ONNX NNAPI"
                Log.i(TAG, "ONNX NNAPI session created successfully for ${modelInfo.id}")
                return session
            } catch (e: Throwable) {
                Log.w(TAG, "ONNX NNAPI unavailable for ${modelInfo.id} (${e.javaClass.simpleName}: ${e.message}) - falling back to CPU")
            }
            if (target == org.francasio.sing.provider.SingSettings.TARGET_GPU) {
                return createCpuSession(env, modelPath, threads, modelInfo)
            }
        }

        // 1. Try Qualcomm QNN Plugin EP (NPU/HTP hardware acceleration)
        val isExplicitStandardOrt = SingSettings.getQnnUnmappedSocMode(context) == SingSettings.QNN_UNMAPPED_STANDARD_ORT
        val qnnBackendPath = if (isExplicitStandardOrt) null else findQnnLibrary(context, moduleApkPath, "libQnnHtp.so")
        val qnnPluginPath = if (qnnBackendPath != null) findQnnLibrary(context, moduleApkPath, "libonnxruntime_providers_qnn.so") else null
        if (qnnBackendPath != null && qnnPluginPath != null) {
            val debugQdqMixed = modelInfo.precision.equals("QDQ16", ignoreCase = true) &&
                org.francasio.sing.provider.ENGINE_DEBUGGABLE
            // Bit 256 is a diagnostic strict-QNN override, useful to verify that
            // a QDQ graph is fully placed rather than merely partitioned.
            val forceStrictQnn = (qnnDebug and 256) != 0
            val preferPartitionedFirst = !forceStrictQnn && (debugQdqMixed || (qnnDebug and 16) != 0)
            val attemptModes = when {
                forceStrictQnn -> listOf(false)
                preferPartitionedFirst -> listOf(true)
                else -> listOf(false, true)
            }
            for (allowCpuFallback in attemptModes) {
                val session = tryQnnSession(
                    env = env,
                    modelPath = modelPath,
                    context = context,
                    modelInfo = modelInfo,
                    qnnBackendPath = qnnBackendPath,
                    qnnPluginPath = qnnPluginPath,
                    qnnDebug = qnnDebug,
                    allowCpuFallback = allowCpuFallback,
                    verifyPlacement = allowCpuFallback,
                    isFallbackAttempt = allowCpuFallback && !preferPartitionedFirst
                )
                if (session != null) return session
            }
        } else {
            Log.i(TAG, "QNN plugin/backend library not found - NPU not available for ${modelInfo.id}")
        }

        // 2. Fallback to CPU with multi-threading
        return createCpuSession(env, modelPath, threads, modelInfo)
    }

    private external fun nativeAppendPluginEp(
        envHandle: Long,
        sessionOptionsHandle: Long,
        registrationName: String,
        epName: String,
        pluginPath: String,
        optionKeys: Array<String>,
        optionValues: Array<String>
    ): Boolean

    private fun appendPluginEp(
        env: OrtEnvironment,
        opts: OrtSession.SessionOptions,
        registrationName: String,
        epName: String,
        pluginPath: String,
        options: Map<String, String> = emptyMap()
    ): Boolean {
        try { System.loadLibrary("sing_dsp") } catch (_: Throwable) {}
        val envHandleField = OrtEnvironment::class.java.getDeclaredField("nativeHandle").apply { isAccessible = true }
        val optsHandleField = OrtSession.SessionOptions::class.java.getDeclaredField("nativeHandle").apply { isAccessible = true }
        val envHandle = envHandleField.getLong(env)
        val optsHandle = optsHandleField.getLong(opts)
        val keys = options.keys.toTypedArray()
        val vals = keys.map { options.getValue(it) }.toTypedArray()
        return nativeAppendPluginEp(envHandle, optsHandle, registrationName, epName, pluginPath, keys, vals)
    }

    private fun tryWebGpuPluginSession(
        context: Context,
        env: OrtEnvironment,
        modelPath: String,
        modelInfo: ModelLoader.ModelInfo
    ): OrtSession? {
        val pluginFile = NativeLibDownloader.ensureWebGpuPlugin(context) ?: return null
        return try {
            Log.i(TAG, "Trying WebGPU plugin EP for ${modelInfo.id} (${pluginFile.absolutePath})...")
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
                setLoggerId("AppleSing_ORT")
            }
            val session = try {
                if (!appendPluginEp(
                        env = env,
                        opts = opts,
                        registrationName = "webgpu_ep",
                        epName = "WebGpuExecutionProvider",
                        pluginPath = pluginFile.absolutePath
                    )
                ) {
                    Log.w(TAG, "WebGPU plugin EP registration/append failed for ${modelInfo.id}")
                    return null
                }
                env.createSession(modelPath, opts)
            } finally {
                opts.close()
            }
            activeProviderShort = "ONNX WebGPU (Vulkan)"
            activeProviderName = "${modelInfo.precision} via ONNX WebGPU (Vulkan)"
            Log.i(TAG, "ONNX WebGPU plugin session created successfully for ${modelInfo.id}")
            session
        } catch (t: Throwable) {
            Log.w(TAG, "ONNX WebGPU plugin unavailable for ${modelInfo.id} (${t.javaClass.simpleName}: ${t.message})")
            null
        }
    }

    private fun tryQnnSession(
        env: OrtEnvironment,
        modelPath: String,
        context: Context,
        modelInfo: ModelLoader.ModelInfo,
        qnnBackendPath: String,
        qnnPluginPath: String,
        qnnDebug: Int,
        allowCpuFallback: Boolean,
        verifyPlacement: Boolean,
        isFallbackAttempt: Boolean
    ): OrtSession? {
        val timeFrames = if (modelInfo.isVr3Band && modelInfo.numFrames <= 256) 512L else modelInfo.numFrames.toLong()
        val cacheFiles = if (qnnDebug == 0) {
            buildQnnContextCacheFiles(
                cacheRoot = context.cacheDir,
                modelPath = modelPath,
                modelId = modelInfo.id,
                qnnBackendPath = qnnBackendPath,
                allowCpuFallback = allowCpuFallback,
                timeFrames = timeFrames,
                runtimeVersionKey = NativeLibDownloader.qnnCacheVersionKey(),
                buildFingerprint = android.os.Build.FINGERPRINT ?: ""
            )
        } else {
            null
        }

        if (cacheFiles != null && cacheFiles.ctxFile.exists() && cacheFiles.ctxFile.length() > 0L) {
            try {
                Log.i(TAG, "Trying cached QNN EP context for ${modelInfo.id} (${cacheFiles.ctxFile.name})...")
                val cachedOpts = buildQnnSessionOptions(
                    env = env,
                    qnnBackendPath = qnnBackendPath,
                    qnnPluginPath = qnnPluginPath,
                    qnnDebug = qnnDebug,
                    allowCpuFallback = allowCpuFallback,
                    timeFrames = timeFrames,
                    placementPrefix = null,
                    contextOutputPath = null
                )
                val cachedSession = try {
                    env.createSession(cacheFiles.ctxFile.absolutePath, cachedOpts)
                } finally {
                    cachedOpts.close()
                }
                val cachedPlacement = if (allowCpuFallback) {
                    readCachedPlacement(cacheFiles.placementFile)
                } else {
                    null
                }
                applyQnnSessionOutcome(
                    context = context,
                    modelInfo = modelInfo,
                    allowCpuFallback = allowCpuFallback,
                    placement = cachedPlacement,
                    isFallbackAttempt = isFallbackAttempt,
                    fromCache = true
                )
                return cachedSession
            } catch (e: Throwable) {
                Log.w(
                    TAG,
                    "Cached QNN EP context failed for ${modelInfo.id} (${e.javaClass.simpleName}: ${e.message}) - deleting stale cache and recompiling"
                )
                cacheFiles.ctxFile.delete()
                cacheFiles.placementFile.delete()
            }
        }

        val placementPrefix = if (verifyPlacement) {
            File.createTempFile("qnn-placement-", "", context.cacheDir).also { it.delete() }
        } else null
        try {
            if (isFallbackAttempt) {
                Log.i(TAG, "Retrying Qualcomm QNN EP with partitioned HTP+CPU fallback for ${modelInfo.id}...")
            } else {
                Log.i(TAG, "Trying Qualcomm QNN EP (Hexagon HTP) for ${modelInfo.id} (backend: $qnnBackendPath)...")
            }
            val contextOutputPath = cacheFiles?.let { files ->
                files.ctxFile.parentFile?.mkdirs()
                files.tmpCtxFile.delete()
                files.tmpCtxFile.absolutePath
            }
            val opts = buildQnnSessionOptions(
                env = env,
                qnnBackendPath = qnnBackendPath,
                qnnPluginPath = qnnPluginPath,
                qnnDebug = qnnDebug,
                allowCpuFallback = allowCpuFallback,
                timeFrames = timeFrames,
                placementPrefix = placementPrefix,
                contextOutputPath = contextOutputPath
            )
            val session = try {
                env.createSession(modelPath, opts)
            } finally {
                opts.close()
            }
            val placement = if (allowCpuFallback) {
                val resolved = if (placementPrefix != null) {
                    try {
                        verifyQnnPlacement(env, session, File(modelPath))
                    } catch (e: Throwable) {
                        session.close()
                        throw e
                    }
                } else QnnPlacement.Kind.UNVERIFIED
                if (resolved == QnnPlacement.Kind.CPU_ONLY) {
                    Log.w(TAG, "QNN placed 0 kernels on HTP for ${modelInfo.id} (CPU_ONLY) - falling back to CPU EP")
                    if (modelInfo.precision.equals("FP16", ignoreCase = true)) {
                        SingSettings.setHtpFp16RuntimeSupported(context, false)
                    }
                    cacheFiles?.tmpCtxFile?.delete()
                    session.close()
                    return null
                }
                resolved
            } else {
                null
            }
            if (cacheFiles != null) {
                if (commitQnnContextCache(cacheFiles, placement)) {
                    Log.i(TAG, "Saved QNN EP context cache (${cacheFiles.ctxFile.length()} bytes): ${cacheFiles.ctxFile.name}")
                } else {
                    Log.w(TAG, "Failed to persist QNN EP context cache for ${modelInfo.id}")
                }
            }
            applyQnnSessionOutcome(
                context = context,
                modelInfo = modelInfo,
                allowCpuFallback = allowCpuFallback,
                placement = placement,
                isFallbackAttempt = isFallbackAttempt,
                fromCache = false
            )
            return session
        } catch (e: Throwable) {
            Log.w(TAG, "QNN attempt (allowCpuFallback=$allowCpuFallback) unavailable for ${modelInfo.id} (${e.javaClass.simpleName}: ${e.message})")
            if (!allowCpuFallback && modelInfo.precision.equals("FP16", ignoreCase = true)) {
                SingSettings.setHtpFp16RuntimeSupported(context, false)
            }
            writeQnnErrorReport(context, modelInfo.id, e)
            return null
        } finally {
            cacheFiles?.tmpCtxFile?.delete()
            placementPrefix?.let { prefix ->
                prefix.parentFile?.listFiles()?.filter { it.name.startsWith(prefix.name) }?.forEach { it.delete() }
            }
        }
    }

    private fun buildQnnSessionOptions(
        env: OrtEnvironment,
        qnnBackendPath: String,
        qnnPluginPath: String,
        qnnDebug: Int,
        allowCpuFallback: Boolean,
        timeFrames: Long,
        placementPrefix: File?,
        contextOutputPath: String?
    ): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setSessionLogLevel(
                if ((qnnDebug and 128) != 0) OrtLoggingLevel.ORT_LOGGING_LEVEL_VERBOSE
                else OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING
            )
            setLoggerId("AppleSing_ORT")
            placementPrefix?.let { enableProfiling(it.absolutePath) }
            if (!allowCpuFallback) {
                addConfigEntry("session.disable_cpu_ep_fallback", "1")
            }
            if (contextOutputPath != null) {
                addConfigEntry("ep.context_enable", "1")
                addConfigEntry("ep.context_embed_mode", "1")
                addConfigEntry("ep.context_file_path", contextOutputPath)
            }
            try {
                setSymbolicDimensionValue("batch_size", 1L)
                setSymbolicDimensionValue("batch", 1L)
                setSymbolicDimensionValue("time", timeFrames)
                Log.i(TAG, "Pinned dynamic dimensions (batch_size=1, batch=1, time=$timeFrames) for QNN (static shapes for HTP)")
            } catch (t: Throwable) {
                Log.w(TAG, "Could not pin symbolic dimensions for QNN: ${t.message}")
            }
            val qnnOptions = mutableMapOf(
                "backend_path" to qnnBackendPath,
                "htp_performance_mode" to "burst",
                "enable_htp_fp16_precision" to "1"
            )
            if ((qnnDebug and 1) != 0) {
                qnnOptions["profiling_level"] = "detailed"
                qnnOptions["profiling_file_path"] =
                    File(File(qnnBackendPath).parentFile, "QnnProfile.csv").absolutePath
            }
            if ((qnnDebug and 4) != 0) qnnOptions["rpc_control_latency"] = "100"
            if ((qnnDebug and 8) != 0) qnnOptions["htp_graph_finalization_optimization_mode"] = "3"
            if ((qnnDebug and 32) != 0) qnnOptions["vtcm_mb"] = "8"
            if ((qnnDebug and 64) != 0) qnnOptions["htp_performance_mode"] = "sustained_high_performance"
            if (!appendPluginEp(
                    env = env,
                    opts = this,
                    registrationName = "QNNExecutionProvider",
                    epName = "QNNExecutionProvider",
                    pluginPath = qnnPluginPath,
                    options = qnnOptions
                )
            ) {
                close()
                throw IllegalStateException("Failed to append QNN plugin EP from $qnnPluginPath")
            }
        }
    }

    private fun applyQnnSessionOutcome(
        context: Context,
        modelInfo: ModelLoader.ModelInfo,
        allowCpuFallback: Boolean,
        placement: QnnPlacement.Kind?,
        isFallbackAttempt: Boolean,
        fromCache: Boolean
    ) {
        val cacheSuffix = if (fromCache) " [cached]" else ""
        if (allowCpuFallback) {
            val resolved = placement ?: QnnPlacement.Kind.UNVERIFIED
            activeProviderShort = when (resolved) {
                QnnPlacement.Kind.QNN_ONLY -> "QNN (Hexagon HTP NPU)"
                QnnPlacement.Kind.CPU_IO -> "QNN (HTP, CPU I/O conversion)"
                QnnPlacement.Kind.MIXED -> "QNN HTP+CPU (mixed compute)"
                QnnPlacement.Kind.CPU_ONLY -> "ONNX Runtime CPU (QNN fallback)"
                QnnPlacement.Kind.UNVERIFIED -> "QNN requested (placement unverified)"
            }
            activeProviderName = "${modelInfo.precision} via $activeProviderShort"
            Log.i(
                TAG,
                "QNN session created for ${modelInfo.id}$cacheSuffix: placement=$resolved, fallback=$isFallbackAttempt, provider=$activeProviderShort"
            )
            if (modelInfo.precision.equals("FP16", ignoreCase = true) && resolved == QnnPlacement.Kind.QNN_ONLY) {
                SingSettings.setHtpFp16RuntimeSupported(context, true)
            }
        } else {
            activeProviderShort = "QNN (Hexagon HTP NPU)"
            activeProviderName = "${modelInfo.precision} via QNN (Hexagon HTP NPU)"
            Log.i(TAG, "QNN accepted the full ${modelInfo.id} graph (no CPU fallback)$cacheSuffix - running on Hexagon HTP")
            if (modelInfo.precision.equals("FP16", ignoreCase = true)) {
                SingSettings.setHtpFp16RuntimeSupported(context, true)
            }
        }
    }

    internal data class QnnContextCacheFiles(
        val cacheDir: File,
        val stalePrefix: String,
        val ctxFile: File,
        val tmpCtxFile: File,
        val placementFile: File
    )

    internal fun buildQnnContextCacheFiles(
        cacheRoot: File,
        modelPath: String,
        modelId: String,
        qnnBackendPath: String,
        allowCpuFallback: Boolean,
        timeFrames: Long,
        runtimeVersionKey: String,
        buildFingerprint: String
    ): QnnContextCacheFiles {
        val cacheDir = File(cacheRoot, "qnn_ep_cache")
        val safeModelId = modelId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val modeTag = if (allowCpuFallback) "fallback" else "strict"
        val modelFile = File(modelPath)
        val backendFile = File(qnnBackendPath)
        val keyInput = listOf(
            modelId,
            modelFile.length().toString(),
            modelFile.lastModified().toString(),
            backendFile.length().toString(),
            backendFile.lastModified().toString(),
            runtimeVersionKey,
            buildFingerprint,
            modeTag,
            timeFrames.toString()
        ).joinToString("|")
        val hash = sha256Hex(keyInput).take(16)
        val stalePrefix = "qnn_ctx_${safeModelId}_${modeTag}_"
        val baseName = "${stalePrefix}${hash}"
        return QnnContextCacheFiles(
            cacheDir = cacheDir,
            stalePrefix = stalePrefix,
            ctxFile = File(cacheDir, "$baseName.onnx"),
            tmpCtxFile = File(cacheDir, "$baseName.tmp.${System.nanoTime()}.onnx"),
            placementFile = File(cacheDir, "$baseName.placement")
        )
    }

    internal fun commitQnnContextCache(
        cacheFiles: QnnContextCacheFiles,
        placement: QnnPlacement.Kind?
    ): Boolean {
        val tmp = cacheFiles.tmpCtxFile
        if (!tmp.exists() || tmp.length() == 0L) return false
        return try {
            cacheFiles.cacheDir.mkdirs()
            cacheFiles.cacheDir.listFiles()?.forEach { existing ->
                if (existing.name.startsWith(cacheFiles.stalePrefix) &&
                    existing.name != tmp.name &&
                    existing.name != cacheFiles.ctxFile.name &&
                    existing.name != cacheFiles.placementFile.name
                ) {
                    existing.delete()
                }
            }
            if (cacheFiles.ctxFile.exists()) {
                cacheFiles.ctxFile.delete()
            }
            if (!tmp.renameTo(cacheFiles.ctxFile)) {
                tmp.copyTo(cacheFiles.ctxFile, overwrite = true)
                tmp.delete()
            }
            if (placement != null) {
                cacheFiles.placementFile.writeText(placement.name)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    internal fun readCachedPlacement(placementFile: File): QnnPlacement.Kind {
        if (!placementFile.exists()) return QnnPlacement.Kind.UNVERIFIED
        return try {
            QnnPlacement.Kind.valueOf(placementFile.readText().trim())
        } catch (_: Throwable) {
            QnnPlacement.Kind.UNVERIFIED
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun verifyQnnPlacement(env: OrtEnvironment, session: OrtSession, modelFile: File): QnnPlacement.Kind {
        // One synthetic warm-up run is used to read per-node placement, so every
        // graph input must be a statically-shaped FP32 tensor that can be fed
        // zeroes. Band-SCNet has 29 of them (STFT input + 28 recurrent states);
        // anything with another dtype or a symbolic non-batch dimension stays
        // explicitly unverified rather than being fed invented data.
        val shapes = LinkedHashMap<String, LongArray>()
        var totalElements = 0L
        for ((name, nodeInfo) in session.inputInfo) {
            val info = nodeInfo.info as? ai.onnxruntime.TensorInfo
            val shape = info?.shape?.clone()
            if (info?.type != ai.onnxruntime.OnnxJavaType.FLOAT || shape == null || shape.isEmpty()) {
                return endPlacementProfiling(session, QnnPlacement.Kind.UNVERIFIED)
            }
            for (i in shape.indices) {
                val dim = shape[i]
                if (i == 0 && dim <= 0) {
                    // Batch (or leading) dimension may be dynamic.
                    shape[i] = 1
                } else if (dim <= 0 || dim > Int.MAX_VALUE) {
                    return endPlacementProfiling(session, QnnPlacement.Kind.UNVERIFIED)
                }
            }
            totalElements += shape.fold(1L) { size, dim -> size * dim }
            if (totalElements > 16_777_216L) {
                return endPlacementProfiling(session, QnnPlacement.Kind.UNVERIFIED)
            }
            shapes[name] = shape
        }
        if (shapes.isEmpty()) {
            return endPlacementProfiling(session, QnnPlacement.Kind.UNVERIFIED)
        }
        val tensors = mutableListOf<ai.onnxruntime.OnnxTensor>()
        try {
            val feed = LinkedHashMap<String, ai.onnxruntime.OnnxTensor>(shapes.size)
            for ((name, shape) in shapes) {
                val count = shape.fold(1L) { size, dim -> size * dim }.toInt()
                val tensor = ai.onnxruntime.OnnxTensor.createTensor(env, java.nio.FloatBuffer.allocate(count), shape)
                tensors.add(tensor)
                feed[name] = tensor
            }
            session.run(feed).use { /* warm-up only */ }
        } catch (e: Throwable) {
            Log.w(TAG, "QNN placement warm-up failed for ${modelFile.name}: ${e.javaClass.simpleName}: ${e.message}")
            return endPlacementProfiling(session, QnnPlacement.Kind.UNVERIFIED)
        } finally {
            tensors.forEach { tensor -> runCatching { tensor.close() } }
        }
        val profile = File(session.endProfiling())
        return try {
            val boundaries = QnnPlacement.readBoundaries(modelFile)
            val kernels = QnnPlacement.readProfile(profile)
            val placement = QnnPlacement.classify(kernels, boundaries)
            val cpu = kernels.filter { it.provider == "CPUExecutionProvider" }
            Log.i(TAG, "ORT placement: $placement; QNN kernels=${kernels.count { it.provider == "QNNExecutionProvider" }}; CPU kernels=${cpu.map { "${it.name}:${it.op}" }.distinct()}")
            placement
        } catch (e: Exception) {
            Log.w(TAG, "Could not verify QNN placement; not claiming HTP compute: ${e.message}")
            QnnPlacement.Kind.UNVERIFIED
        } finally {
            profile.delete()
        }
    }

    /**
     * Stops the profiling session enabled for placement verification, discards
     * its (partial) profile, and returns [placement]. Used on every early exit so
     * a rejected input contract cannot leave profiling enabled.
     */
    private fun endPlacementProfiling(session: OrtSession, placement: QnnPlacement.Kind): QnnPlacement.Kind {
        try {
            File(session.endProfiling()).delete()
        } catch (_: Throwable) {
        }
        return placement
    }

    private fun createCpuSession(
        env: OrtEnvironment,
        modelPath: String,
        threads: Int,
        modelInfo: ModelLoader.ModelInfo
    ): OrtSession {
        val isFp16 = modelInfo.precision.equals("FP16", ignoreCase = true)
        // XNNPACK does not support float16 operators and corrupts audio on FP16 models.
        // Use XNNPACK for FP32 models only; FP16 models compute cleanly via ORT default CPU EP.
        // Band-SCNet is an exception: its 29-input recurrent graph measures ~3.1x faster
        // on the default CPU EP than with the XNNPACK partition (15.9 ms vs 7.9 ms per
        // 4096-sample block on SM8650, and the host shows the same ordering), so it skips
        // XNNPACK. `bypass_xnnpack` still forces the default EP for every model.
        if (!isFp16 && !bypassXnnpack && !modelInfo.isBandScnet) {
            try {
                val opts = OrtSession.SessionOptions()
                val session = try {
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.EXTENDED_OPT)
                    opts.setIntraOpNumThreads(threads)
                    opts.setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
                    opts.setLoggerId("AppleSing_ORT")
                    opts.addXnnpack(mapOf("num_threads" to threads.toString()))
                    Log.i(TAG, "Configured XNNPACK Execution Provider for ${modelInfo.id} ($threads threads)")
                    env.createSession(modelPath, opts)
                } finally {
                    opts.close()
                }
                activeProviderShort = "ONNX Runtime XNNPACK, $threads threads"
                activeProviderName = "${modelInfo.precision} via ONNX Runtime XNNPACK (CPU, $threads threads)"
                return session
            } catch (e: Throwable) {
                Log.w(TAG, "Failed XNNPACK session: ${e.message}, falling back to Default CPU")
            }
        }

        val defaultOpts = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setSessionLogLevel(OrtLoggingLevel.ORT_LOGGING_LEVEL_WARNING)
            setLoggerId("AppleSing_ORT")
        }
        val session = try {
            env.createSession(modelPath, defaultOpts)
        } finally {
            defaultOpts.close()
        }
        activeProviderShort = "ONNX Runtime CPU, $threads threads"
        activeProviderName = "${modelInfo.precision} via ONNX Runtime CPU ($threads threads)"
        return session
    }

    private fun addNativeLibraryPath(context: Context, dir: File) {
        if (!dir.exists()) return
        try {
            val cl = context.classLoader
            val pathListField = cl.javaClass.superclass?.getDeclaredField("pathList")
                ?: cl.javaClass.getDeclaredField("pathList")
            pathListField.isAccessible = true
            val pathList = pathListField.get(cl)
            // Newer Android: nativeLibraryDirectories (List<File>)
            try {
                val field = pathList.javaClass.getDeclaredField("nativeLibraryDirectories")
                field.isAccessible = true
                val dirs = field.get(pathList) as? MutableList<File>
                if (dirs != null && dir !in dirs) dirs.add(dir)
                Log.i(TAG, "nativeLibraryDirectories now: $dirs")
            } catch (t: Throwable) { Log.w(TAG, "nativeLibraryDirectories update failed: ${t.message}") }
            // Older: nativeLibraryPath (String)
            try {
                val field = pathList.javaClass.getDeclaredField("nativeLibraryPath")
                field.isAccessible = true
                val old = field.get(pathList) as? String
                if (old != null && !old.contains(dir.absolutePath)) {
                    field.set(pathList, old + java.io.File.pathSeparator + dir.absolutePath)
                }
            } catch (_: Throwable) {}
        } catch (t: Throwable) {
            Log.w(TAG, "Could not add native library path: ${t.message}")
        }
    }
}
