package org.francasio.sing.util

import android.content.Context
import android.util.Log
import org.francasio.sing.R
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipFile

object NativeLibDownloader {
    private const val TAG = "AppleSing_NativeLibDownloader"

    // Keep these in sync with app/build.gradle.kts and ORT_API_VERSION.
    internal const val ONNX_RUNTIME_VERSION = "1.31.0"
    internal const val ORT_API_VERSION = 31
    internal const val QNN_EP_PLUGIN_VERSION = "2.8.0"
    internal const val QNN_RUNTIME_VERSION = "2.52.0"
    private const val MAVEN_BASE = "https://repo1.maven.org/maven2"
    private const val ORT_CACHE_ID_FILE = "ort-runtime-id"
    private const val QNN_CACHE_ID_FILE = "qnn-runtime-id"
    internal const val QNN_PLUGIN_LIB = "libonnxruntime_providers_qnn.so"
    private val QNN_CORE_REQUIRED = listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so")
    private val QNN_VENDOR_REQUIRED = listOf(
        "libc++.so", "ld-android.so", "libbase.so", "libdmabufheap.so", "libcutils.so",
        "libvndksupport.so", "libutils.so", "libhardware.so", "libhidlbase.so", "libvmmem.so",
        "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so"
    )
    private val QNN_DL_LIBS = listOf("libdl_android.so", "libdl_android_stub.so")
    private const val WEBGPU_PLUGIN_LIB = "libonnxruntime_providers_webgpu.so"
    private const val WEBGPU_CACHE_ID_FILE = "webgpu-ep-id"
    private const val WEBGPU_PLUGIN_VERSION = "ort$ONNX_RUNTIME_VERSION-r1"
    private const val HUGGINGFACE_RUNTIMES_BASE_URL =
        "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/runtimes"

    private fun webGpuPluginUrls(context: Context, abiDir: String): List<String> {
        val hfUrl = "$HUGGINGFACE_RUNTIMES_BASE_URL/$abiDir/$WEBGPU_PLUGIN_LIB"
        return if (org.francasio.sing.provider.SingSettings.isDebug(context)) {
            listOf(
                "http://127.0.0.1:18200/runtimes/$abiDir/$WEBGPU_PLUGIN_LIB",
                "http://localhost:18200/runtimes/$abiDir/$WEBGPU_PLUGIN_LIB",
                "http://127.0.0.1:18200/$WEBGPU_PLUGIN_LIB",
                "http://localhost:18200/$WEBGPU_PLUGIN_LIB",
                "http://10.0.2.2:18200/runtimes/$abiDir/$WEBGPU_PLUGIN_LIB",
                hfUrl
            )
        } else {
            listOf(hfUrl)
        }
    }

    @Synchronized
    internal fun ensureWebGpuPlugin(
        context: Context,
        onProgress: (String, Float) -> Unit = { _, _ -> }
    ): File? {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val dirName = if (abi.startsWith("arm64")) "arm64-v8a" else if (abi.startsWith("x86_64")) "x86_64" else abi
        val dir = File(context.cacheDir, "ort_libs_$dirName").apply { mkdirs() }
        val target = File(dir, WEBGPU_PLUGIN_LIB)
        val cachedId = try {
            File(dir, WEBGPU_CACHE_ID_FILE).readText().trim()
        } catch (_: Throwable) {
            ""
        }
        if (target.exists() && cachedId == WEBGPU_PLUGIN_VERSION && hasElfHeader(target)) {
            return target
        }
        if (target.exists() && cachedId == WEBGPU_PLUGIN_VERSION && !hasElfHeader(target)) {
            Log.w(TAG, "Cached WebGPU plugin is not a valid ELF; redownloading")
            target.delete()
            File(dir, WEBGPU_CACHE_ID_FILE).delete()
        }
        val tmp = try {
            AtomicFiles.tempFile(dir, "webgpu-", ".tmp")
        } catch (_: Throwable) {
            Log.w(TAG, "Could not create temp file for WebGPU EP")
            return null
        }
        try {
            for (url in webGpuPluginUrls(context, dirName)) {
                if (tmp.exists()) tmp.delete()
                Log.i(TAG, "Fetching WebGPU plugin EP from $url...")
                if (downloadFile(url, tmp) { p -> onProgress("Downloading WebGPU EP...", p) } &&
                    hasElfHeader(tmp)
                ) {
                    if (AtomicFiles.replace(tmp, target)) {
                        try { target.setExecutable(true, false) } catch (_: Throwable) {}
                        try { File(dir, WEBGPU_CACHE_ID_FILE).writeText(WEBGPU_PLUGIN_VERSION) } catch (_: Throwable) {}
                        Log.i(TAG, "Cached WebGPU plugin EP (${target.length()} bytes): ${target.absolutePath}")
                        return target
                    }
                }
            }
        } finally {
            tmp.delete()
        }
        Log.w(TAG, "WebGPU plugin EP unavailable")
        return null
    }

    internal fun qnnCacheVersionKey(): String =
        "ort${ONNX_RUNTIME_VERSION}_qnnEp${QNN_EP_PLUGIN_VERSION}_qnn${QNN_RUNTIME_VERSION}"

    private fun qnnCacheId(): String = "qnn-$QNN_EP_PLUGIN_VERSION-$QNN_RUNTIME_VERSION"

    internal fun runtimeVariant(context: Context): OnnxRuntimeVariant {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        if (!abi.startsWith("arm64") || !DeviceHelper.isQualcommWithHexagonHtp) {
            return OnnxRuntimeVariant.STANDARD
        }
        if (requiredSkeleton(context) != null) {
            return OnnxRuntimeVariant.QNN
        }
        val mode = org.francasio.sing.provider.SingSettings.getQnnUnmappedSocMode(context)
        return if (mode == org.francasio.sing.provider.SingSettings.QNN_UNMAPPED_ALL_SKELETONS) {
            OnnxRuntimeVariant.QNN
        } else {
            OnnxRuntimeVariant.STANDARD
        }
    }

    private fun runtimeCacheId(): String = "ort-$ONNX_RUNTIME_VERSION"

    private val ONNX_AAR_URL =
        "$MAVEN_BASE/com/microsoft/onnxruntime/onnxruntime-android/$ONNX_RUNTIME_VERSION/onnxruntime-android-$ONNX_RUNTIME_VERSION.aar"
    private val QNN_EP_PLUGIN_AAR_URL =
        "$MAVEN_BASE/com/qualcomm/qti/onnxruntime-android-qnn/$QNN_EP_PLUGIN_VERSION/onnxruntime-android-qnn-$QNN_EP_PLUGIN_VERSION.aar"
    private val QNN_AAR_URL =
        "$MAVEN_BASE/com/qualcomm/qti/qnn-runtime/$QNN_RUNTIME_VERSION/qnn-runtime-$QNN_RUNTIME_VERSION.aar"

    @Volatile
    var currentLabel: String = ""
        private set

    @Volatile
    var currentProgress: Float = 0f
        private set

    fun getLibsDir(context: Context): File {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val dirName = if (abi.startsWith("arm64")) "arm64-v8a" else abi
        val dir = File(context.cacheDir, "ort_libs_$dirName")
        dir.mkdirs()
        return dir
    }

    fun isOnnxRuntimeInstalled(context: Context): Boolean {
        val dir = getLibsDir(context)
        val ort = File(dir, "libonnxruntime.so")
        val jni = File(dir, "libonnxruntime4j_jni.so")
        if (!ort.exists() || !jni.exists() || ort.length() <= 0L || jni.length() <= 0L) return false
        if (!hasElfHeader(ort) || !hasElfHeader(jni)) {
            Log.w(TAG, "Cached ONNX Runtime libraries are not valid ELF files; redownloading")
            return false
        }
        // ABI alone cannot distinguish the standard and QNN builds. Legacy
        // unmarked caches are downloaded once more to establish their identity.
        val cachedId = try {
            File(dir, ORT_CACHE_ID_FILE).readText().trim()
        } catch (_: Throwable) {
            return false
        }
        if (cachedId != runtimeCacheId()) return false
        // Invalidate stale caches (e.g. arm64 libs left on an x86_64 device).
        val wantMachine =
            if ((android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "").startsWith("arm64")) 0x00B7 else 0x003E
        try {
            val buf = ByteArray(20)
            val bytesRead = ort.inputStream().use { it.read(buf) }
            if (bytesRead >= 20) {
                val hdr = buf
                val eMachine = (hdr[19].toInt() and 0xff) shl 8 or (hdr[18].toInt() and 0xff)
                if (eMachine != 0x0000 && eMachine != wantMachine) {
                    dir.listFiles()?.forEach { it.delete() }
                    return false
                }
            }
        } catch (_: Throwable) {
        }
        return true
    }

    /**
     * True only when every shared QNN/vendor library needed by the QNN runtime
     * (plus the QNN EP plugin when [requirePlugin] is true) is present and non-empty.
     */
    internal fun isCompleteQnnLibrarySet(
        dir: File,
        skeleton: String?,
        allSkeletons: Boolean,
        requirePlugin: Boolean = true
    ): Boolean {
        if ((QNN_CORE_REQUIRED + QNN_VENDOR_REQUIRED).any { File(dir, it).length() <= 0L }) {
            return false
        }
        if (QNN_DL_LIBS.none { File(dir, it).length() > 0L }) return false
        if (requirePlugin && File(dir, QNN_PLUGIN_LIB).length() <= 0L) return false
        if (skeleton != null) {
            return File(dir, "libQnnHtp${skeleton}Stub.so").length() > 0L &&
                File(dir, "libQnnHtp${skeleton}Skel.so").length() > 0L
        }
        if (allSkeletons) {
            val files = dir.listFiles() ?: return false
            return files.any { it.name.startsWith("libQnnHtpV") && it.name.endsWith("Stub.so") && it.length() > 0L } &&
                files.any { it.name.startsWith("libQnnHtpV") && it.name.endsWith("Skel.so") && it.length() > 0L }
        }
        return true
    }

    fun isQnnRuntimeInstalled(context: Context): Boolean {
        val dir = getLibsDir(context)
        val skeleton = requiredSkeleton(context)
        val allSkeletons = skeleton == null &&
            org.francasio.sing.provider.SingSettings.getQnnUnmappedSocMode(context) ==
            org.francasio.sing.provider.SingSettings.QNN_UNMAPPED_ALL_SKELETONS
        if (!isCompleteQnnLibrarySet(dir, skeleton, allSkeletons, requirePlugin = true)) {
            return false
        }
        val cachedId = try {
            File(dir, QNN_CACHE_ID_FILE).readText().trim()
        } catch (_: Throwable) {
            return false
        }
        return cachedId == qnnCacheId()
    }

    fun mapSocToSkeleton(soc: String): String? {
        val s = soc.uppercase()
        return when {
            // V68: Snapdragon 888 / 888+, 778G, 780G, 8cx Gen 3, and early Auto/IoT
            s.startsWith("SM8350") || s.startsWith("SM7325") || s.startsWith("SM7350") ||
                    s.startsWith("SM7315") || s.startsWith("SM8295") || s.startsWith("QCM6490") ||
                    s.startsWith("QCS6490") || s.startsWith("SA8540") || s.startsWith("SC8280X") -> "V68"

            // V69: Snapdragon 8 Gen 1, 8+ Gen 1, 7 Gen 1, 7+ Gen 2, XR2 Gen 2
            s.startsWith("SM8450") || s.startsWith("SM8475") || s.startsWith("SM7475") ||
                    s.startsWith("SM7450") || s.startsWith("SM7425") || s.startsWith("SXR2230P") ||
                    s.startsWith("SXR2250P") -> "V69"

            // V73: Snapdragon 8 Gen 2, 8s Gen 3, 8s Gen 4, 7+ Gen 3, 7 Gen 3, 7s Gen 2/3,
            // 6 Gen 1, X Elite (PC), and cut-down V73 variants (SM6650 / QCM6690)
            s.startsWith("SM8550") || s.startsWith("SM8635") || s.startsWith("SM8735") ||
                    s.startsWith("SM7675") || s.startsWith("SM7635") || s.startsWith("SM7550") ||
                    s.startsWith("SM7435") || s.startsWith("SM6450") || s.startsWith("SM6650") ||
                    s.startsWith("QCM6690") || s.startsWith("SC8380XP") ||
                    s.startsWith("SAR2130P") || s.startsWith("SA8255") || s.startsWith("QCS9100") -> "V73"

            // V75: Snapdragon 8 Gen 3 flagship & IoT equivalents
            s.startsWith("SM8650") || s.startsWith("QCS8625") ||
                    s.startsWith("QCS8300") || s.startsWith("QCS8275") -> "V75"

            // V79: Snapdragon 8 Elite / 8 Gen 4
            s.startsWith("SM8750") || s.startsWith("SXR2330P") -> "V79"

            // V81: Snapdragon 8 Elite Gen 5, 8s Elite, Snapdragon X2 Elite, Wear W6
            s.startsWith("SM8850") || s.startsWith("SM8845") || s.startsWith("SC8480XP") ||
                    s.startsWith("SW6100") || s.startsWith("SA8797") || s.startsWith("SAR2230P") -> "V81"

            // V85: Snapdragon 8 Elite Gen 6 / Extreme
            s.startsWith("SM8975") -> "V85"

            else -> null
        }
    }

    val KNOWN_SKELETONS = setOf("V68", "V69", "V73", "V75", "V79", "V81", "V85")

    fun isUnmappedQualcommHtp(context: Context): Boolean {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        if (!abi.startsWith("arm64")) return false
        if (org.francasio.sing.provider.SingSettings.getForceNoQnnSocState(context)) return false
        if (org.francasio.sing.provider.SingSettings.getForceUnknownQcomSocState(context)) return true
        return DeviceHelper.isQualcommWithHexagonHtp && requiredSkeleton(context) == null
    }

    fun requiredSkeleton(context: Context): String? {
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        if (!abi.startsWith("arm64")) return null

        // Debug flag overrides
        if (org.francasio.sing.provider.SingSettings.getForceNoQnnSocState(context)) {
            Log.d(TAG, "FORCE_NO_HTP_SOC_STATE active -> returning null for skeleton")
            return null
        }
        if (org.francasio.sing.provider.SingSettings.getForceUnknownQcomSocState(context)) {
            Log.d(TAG, "FORCE_UNKNOWN_QCOM_SOC_STATE active -> returning null for skeleton")
            return null
        }

        // 1. First priority: Direct FastRPC query to CDSP for HEXAGON_CPU_ARCH
        try {
            val rpcArch = NativeEnv.detectHexagonArch()
            if (!rpcArch.isNullOrBlank()) {
                if (rpcArch in KNOWN_SKELETONS) {
                    Log.i(TAG, "FastRPC detected known Hexagon architecture: $rpcArch")
                    return rpcArch
                } else {
                    Log.w(TAG, "FastRPC returned Hexagon architecture $rpcArch not present in known map")
                    return null // Triggers unknown Qualcomm SoC pop-up
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "FastRPC architecture detection failed: ${t.message}")
        }

        // 2. Fallback: Fixed SoC string mapping table
        for (candidate in DeviceHelper.getSocCandidates()) {
            val skel = mapSocToSkeleton(candidate)
            if (skel != null) {
                Log.i(TAG, "Mapped SoC candidate '$candidate' to skeleton $skel (fallback)")
                return skel
            }
        }

        try {
            java.io.File("/proc/cpuinfo").readText().let { txt ->
                val m = Regex("SM\\d{4}").find(txt)
                if (m != null) {
                    val skel = mapSocToSkeleton(m.value)
                    if (skel != null) {
                        Log.i(TAG, "Mapped /proc/cpuinfo '${m.value}' to skeleton $skel (fallback)")
                        return skel
                    }
                }
            }
        } catch (_: Throwable) {
        }

        return null
    }

    private fun hasElfHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4096L) return false
        return try {
            val header = ByteArray(4)
            file.inputStream().use { input ->
                if (input.read(header) != 4) return false
            }
            header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()
        } catch (_: Throwable) {
            false
        }
    }

    private fun fetchSidecarSha256(url: String): String? {
        // Maven Central publishes per-artifact .sha256 sidecars and the weights repo
        // carries matching sidecars under runtimes/; skip the extra request for local
        // dev-server URLs that do not host them.
        if (!url.startsWith(MAVEN_BASE) && !url.startsWith(HUGGINGFACE_RUNTIMES_BASE_URL)) return null
        return try {
            DownloadHttp.fetchTextFromUrls(
                urls = listOf("$url.sha256"),
                options = DownloadHttp.Options(
                    connectTimeoutMs = 2000,
                    readTimeoutMs = 4000,
                    maxTextBytes = 4096
                )
            )?.let { DownloadIntegrity.normalizeSha256(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun downloadFile(url: String, dest: File, onProgress: (Float) -> Unit): Boolean {
        val expectedSha256 = fetchSidecarSha256(url)
        return try {
            val result = DownloadHttp.downloadFromCandidates(
                urls = listOf(url),
                dest = dest,
                options = DownloadHttp.Options(
                    connectTimeoutMs = 10000,
                    readTimeoutMs = 60000,
                    rejectInsecureRedirects = url.startsWith("https://"),
                    minBytes = 1L,
                    expectedSha256 = expectedSha256,
                    progressIntervalMs = 200L
                ),
                onProgress = { downloaded, total ->
                    onProgress(if (total > 0L) downloaded.toFloat() / total else 0f)
                },
                onAttemptFailed = { failedUrl, t ->
                    Log.w(TAG, "HTTP/download failed for $failedUrl: ${t.message}")
                }
            )
            result.bytes > 0L && dest.exists() && dest.length() > 0L
        } catch (t: Throwable) {
            Log.e(TAG, "Download failed: ${t.message}", t)
            try { dest.delete() } catch (_: Throwable) {}
            false
        }
    }

    private fun extractEntries(
        aarFile: File,
        destDir: File,
        wanted: Set<String>,
        extractAllSkeletons: Boolean = false
    ): Set<String> {
        val extracted = mutableSetOf<String>()
        ZipFile(aarFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (e.isDirectory) continue
                val name = e.name.substringAfterLast('/')
                val isSkelOrStub = extractAllSkeletons &&
                        name.startsWith("libQnnHtpV") &&
                        (name.endsWith("Stub.so") || name.endsWith("Skel.so"))
                if (name !in wanted && !isSkelOrStub) continue
                val abi = e.name.substringAfter("jni/").substringBefore('/')
                val wantAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
                val wantAbiName =
                    if (wantAbi.startsWith("arm64")) "arm64-v8a" else if (wantAbi.startsWith("x86_64")) "x86_64" else wantAbi
                if (abi != wantAbiName) continue
                val outFile = File(destDir, name)
                zip.getInputStream(e).use { input ->
                    FileOutputStream(outFile).use { output -> input.copyTo(output) }
                }
                outFile.setReadable(true, false)
                outFile.setExecutable(true, false)
                Log.i(TAG, "Extracted $name")
                extracted.add(name)
            }
        }
        return extracted
    }

    /**
     * Extracts into a private staging directory first and only moves the files
     * into [destDir] after every required native library is present and non-empty.
     * A failed/corrupt archive therefore cannot leave a partial installation.
     */
    private fun extractAtomically(
        aarFile: File,
        destDir: File,
        wanted: Set<String>,
        required: Set<String>,
        extractAllSkeletons: Boolean = false,
        validate: ((File) -> Boolean)? = null
    ): Boolean {
        val parent = destDir.parentFile ?: destDir
        val stage = try {
            val tmp = File.createTempFile("sing-extract-", ".dir", parent)
            tmp.delete()
            tmp.mkdirs()
            tmp
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create extraction staging dir: ${t.message}", t)
            return false
        }
        try {
            extractEntries(aarFile, stage, wanted, extractAllSkeletons)
            val missing = required.filter { File(stage, it).length() <= 0L }
            if (missing.isNotEmpty()) {
                Log.w(TAG, "Archive ${aarFile.name} is missing required libraries: $missing")
                return false
            }
            if (validate != null && !validate(stage)) {
                Log.w(TAG, "Archive ${aarFile.name} failed post-extraction validation")
                return false
            }
            destDir.mkdirs()
            val files = stage.listFiles()?.filter { it.isFile }.orEmpty()
            for (file in files) {
                val installed = AtomicFiles.replace(file, File(destDir, file.name))
                if (!installed) {
                    Log.w(TAG, "Failed to install ${file.name} from ${aarFile.name}")
                    return false
                }
            }
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed extracting ${aarFile.name}: ${t.message}", t)
            return false
        } finally {
            AtomicFiles.deleteRecursively(stage)
        }
    }

    private fun safeGetString(context: Context, resId: Int, fallback: String): String {
        return try {
            context.getString(resId)
        } catch (_: Throwable) {
            fallback
        }
    }

    @Synchronized
    fun downloadOnnxRuntime(context: Context, onProgress: (String, Float) -> Unit): Boolean {
        val dir = getLibsDir(context)
        val variant = runtimeVariant(context)
        val tmpAar = try {
            AtomicFiles.tempFile(context.cacheDir, "onnxruntime-", ".aar.tmp")
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create ONNX Runtime temp file: ${t.message}", t)
            return false
        }
        var success = false
        try {
            currentLabel = safeGetString(context, R.string.downloading_onnx_runtime, "Downloading ONNX Runtime...")
            val ok = downloadFile(ONNX_AAR_URL, tmpAar) { p ->
                currentProgress = p * 0.7f
                onProgress(currentLabel, currentProgress)
            }
            if (!ok) return false
            currentLabel = safeGetString(context, R.string.extracting_onnx_runtime, "Extracting ONNX Runtime...")
            currentProgress = 0.75f
            onProgress(currentLabel, currentProgress)
            val wanted = setOf("libonnxruntime.so", "libonnxruntime4j_jni.so")
            File(dir, ORT_CACHE_ID_FILE).delete()
            if (!extractAtomically(
                    aarFile = tmpAar,
                    destDir = dir,
                    wanted = wanted,
                    required = wanted,
                    validate = { stage -> wanted.all { hasElfHeader(File(stage, it)) } }
                )
            ) {
                Log.w(TAG, "ONNX Runtime archive did not contain all required native libraries")
                return false
            }
            if (variant == OnnxRuntimeVariant.STANDARD) {
                dir.listFiles { _, name ->
                    name.startsWith("libQnn") || name == QNN_PLUGIN_LIB || name == QNN_CACHE_ID_FILE
                }?.forEach { it.delete() }
            }
            File(dir, ORT_CACHE_ID_FILE).writeText(runtimeCacheId())
            currentProgress = 1f
            onProgress(currentLabel, currentProgress)
            success = true
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed installing ONNX Runtime: ${t.message}", t)
            return false
        } finally {
            tmpAar.delete()
            currentLabel = ""
            if (!success) {
                currentProgress = 0f
                File(dir, ORT_CACHE_ID_FILE).delete()
            }
        }
    }

    @Synchronized
    fun downloadQnnRuntime(context: Context, onProgress: (String, Float) -> Unit): Boolean {
        val skeleton = requiredSkeleton(context)
        val isAllSkeletons = skeleton == null &&
                org.francasio.sing.provider.SingSettings.getQnnUnmappedSocMode(context) ==
                org.francasio.sing.provider.SingSettings.QNN_UNMAPPED_ALL_SKELETONS
        if (skeleton == null && !isAllSkeletons) return false

        val dir = getLibsDir(context)
        val tmpPluginAar = try {
            AtomicFiles.tempFile(context.cacheDir, "qnn-plugin-", ".aar.tmp")
        } catch (t: Throwable) {
            Log.e(TAG, "Could not create QNN plugin temp file: ${t.message}", t)
            return false
        }
        val tmpAar = try {
            AtomicFiles.tempFile(context.cacheDir, "qnn-runtime-", ".aar.tmp")
        } catch (t: Throwable) {
            tmpPluginAar.delete()
            Log.e(TAG, "Could not create QNN runtime temp file: ${t.message}", t)
            return false
        }
        var success = false
        try {
            File(dir, QNN_CACHE_ID_FILE).delete()
            currentLabel = safeGetString(context, R.string.downloading_qnn_accelerator, "Downloading QNN Accelerator...")
            val pluginOk = downloadFile(QNN_EP_PLUGIN_AAR_URL, tmpPluginAar) { p ->
                currentProgress = p * 0.15f
                onProgress(currentLabel, currentProgress)
            }
            if (!pluginOk) return false
            if (!extractAtomically(
                    aarFile = tmpPluginAar,
                    destDir = dir,
                    wanted = setOf(QNN_PLUGIN_LIB),
                    required = setOf(QNN_PLUGIN_LIB),
                    validate = { stage -> hasElfHeader(File(stage, QNN_PLUGIN_LIB)) }
                )
            ) {
                Log.w(TAG, "QNN plugin archive did not contain $QNN_PLUGIN_LIB")
                return false
            }

            val ok = downloadFile(QNN_AAR_URL, tmpAar) { p ->
                currentProgress = 0.15f + p * 0.55f
                onProgress(currentLabel, currentProgress)
            }
            if (!ok) return false
            currentLabel = safeGetString(context, R.string.extracting_qnn_accelerator, "Extracting QNN Accelerator...")
            currentProgress = 0.75f
            onProgress(currentLabel, currentProgress)

            val wanted = mutableSetOf(
                "libc++.so", "ld-android.so", "libdl_android.so", "libdl_android_stub.so", "libbase.so",
                "libdmabufheap.so", "libcutils.so", "libvndksupport.so", "libutils.so",
                "libhardware.so", "libhidlbase.so", "libvmmem.so",
                "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so",
                "libQnnSystem.so", "libQnnHtp.so", "libQnnHtpPrepare.so"
            )
            val required = (QNN_CORE_REQUIRED + QNN_VENDOR_REQUIRED).toMutableSet()
            if (skeleton != null) {
                val stub = "libQnnHtp${skeleton}Stub.so"
                val skel = "libQnnHtp${skeleton}Skel.so"
                wanted.add(stub)
                wanted.add(skel)
                required.add(stub)
                required.add(skel)
            }
            val validated = extractAtomically(
                aarFile = tmpAar,
                destDir = dir,
                wanted = wanted,
                required = required,
                extractAllSkeletons = isAllSkeletons,
                validate = { stage ->
                    isCompleteQnnLibrarySet(stage, skeleton, isAllSkeletons, requirePlugin = false)
                }
            )
            if (!validated) {
                Log.w(TAG, "QNN runtime archive did not contain all required native libraries")
                return false
            }
            // libdl_android.so fallback: if the real one failed to extract, the stub covers it
            if (!File(dir, "libdl_android.so").exists() && File(dir, "libdl_android_stub.so").exists()) {
                try {
                    File(dir, "libdl_android_stub.so").copyTo(File(dir, "libdl_android.so"), overwrite = true)
                } catch (_: Throwable) {}
            }
            File(dir, QNN_CACHE_ID_FILE).writeText(qnnCacheId())
            currentProgress = 1f
            onProgress(currentLabel, currentProgress)
            success = true
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed installing QNN runtime: ${t.message}", t)
            return false
        } finally {
            tmpPluginAar.delete()
            tmpAar.delete()
            currentLabel = ""
            if (!success) {
                currentProgress = 0f
                File(dir, QNN_CACHE_ID_FILE).delete()
            }
        }
    }

    @Synchronized
    fun ensureOnnxRuntime(context: Context, onProgress: (String, Float) -> Unit): Boolean {
        if (!isOnnxRuntimeInstalled(context)) {
            if (!downloadOnnxRuntime(context, onProgress)) return false
        }
        if (runtimeVariant(context) == OnnxRuntimeVariant.QNN && !isQnnRuntimeInstalled(context)) {
            if (!downloadQnnRuntime(context, onProgress)) return false
        }
        return true
    }
}
