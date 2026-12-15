package org.francasio.sing.audio.backend

import android.os.Build
import android.util.Log
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ModelLoader
import java.io.File
import java.security.MessageDigest

internal object MnnCachePaths {
    fun buildPrefix(
        modelFile: File,
        modelId: String,
        lowPrecision: Boolean,
        buildFingerprint: String = Build.FINGERPRINT ?: ""
    ): String {
        val parent = modelFile.parentFile ?: modelFile.absoluteFile.parentFile ?: return ""
        val cacheDir = File(parent, "mnn_cache").apply { mkdirs() }
        val safeModelId = modelId.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val keyInput = listOf(
            modelId,
            modelFile.length().toString(),
            modelFile.lastModified().toString(),
            lowPrecision.toString(),
            buildFingerprint
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(keyInput.toByteArray(Charsets.UTF_8))
        val hash = digest.joinToString("") { "%02x".format(it) }.take(16)
        val prefixName = "mnn_${safeModelId}_"
        val currentPrefix = "${prefixName}${hash}"
        cacheDir.listFiles()?.forEach { existing ->
            if (existing.name.startsWith(prefixName) && !existing.name.startsWith(currentPrefix)) {
                existing.delete()
            }
        }
        return File(cacheDir, currentPrefix).absolutePath
    }
}

class MnnInferenceBackend(
    modelFile: File,
    threads: Int,
    val target: String,
    override val modelInfo: ModelLoader.ModelInfo,
    backendPreference: Int = BACKEND_AUTO,
    lowPrecision: Boolean = SingSettings.mnnLowPrecision
) : InferenceBackend {

    companion object {
        private const val TAG = "AppleSing_MNN"
        const val BACKEND_AUTO = 0
        const val BACKEND_NPU = 1
        const val BACKEND_GPU = 2
        const val BACKEND_NNAPI = 3
        const val BACKEND_CPU = 4

        @Volatile
        var currentBackendPreference: Int = BACKEND_AUTO

        fun targetToPreference(target: String): Int = when (target) {
            SingSettings.TARGET_NPU -> BACKEND_NPU
            SingSettings.TARGET_GPU -> BACKEND_GPU
            SingSettings.TARGET_NNAPI -> BACKEND_NNAPI
            SingSettings.TARGET_CPU -> BACKEND_CPU
            else -> BACKEND_AUTO
        }

        @Volatile
        private var nativeLibraryLoaded = false

        init {
            try {
                System.loadLibrary("MNN")
                nativeLibraryLoaded = true
                Log.i(TAG, "Loaded libMNN.so")
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load libMNN.so: ${t.message}")
            }
        }
    }

    override val providerName: String
    override val shortProviderName: String
    private var handle: Long = 0L

    init {
        val pref = when {
            backendPreference != BACKEND_AUTO -> backendPreference
            currentBackendPreference != BACKEND_AUTO -> currentBackendPreference
            else -> targetToPreference(target)
        }
        if (!nativeLibraryLoaded) {
            throw IllegalStateException("MNN native library libMNN.so is unavailable")
        }
        val cachePrefix = MnnCachePaths.buildPrefix(modelFile, modelInfo.id, lowPrecision)
        // Dynamic MNN graphs need the actual catalog geometry instead of hardcoded defaults.
        val expectedChannels = if (modelInfo.isVr3Band) 2 else 4
        val expectedBins = if (modelInfo.isVr3Band && modelInfo.numBins <= 0) 769 else modelInfo.numBins
        val expectedFrames = if (modelInfo.isVr3Band) maxOf(modelInfo.numFrames, 512) else 256
        Log.i(TAG, "Initializing MNN backend (${modelFile.name}, threads=$threads, target=$target, pref=$pref, lowPrecision=$lowPrecision)...")
        val createdHandle = nativeCreate(
            modelFile.absolutePath,
            cachePrefix,
            threads,
            pref,
            lowPrecision,
            expectedChannels,
            expectedBins,
            expectedFrames
        )
        if (createdHandle == 0L) throw IllegalStateException("MNN failed to load ${modelFile.absolutePath}")
        val backend = try {
            nativeBackendName(createdHandle)
        } catch (t: Throwable) {
            try {
                nativeDestroy(createdHandle)
            } catch (_: Throwable) {}
            throw t
        }
        handle = createdHandle
        val isHardware = backend != "CPU" && !backend.startsWith("CPU")
        providerName = if (isHardware) {
            "${modelInfo.precision} via MNN $backend"
        } else {
            "${modelInfo.precision} via MNN $backend ($threads threads)"
        }
        shortProviderName = if (isHardware) {
            "MNN $backend"
        } else {
            "MNN $backend, $threads threads"
        }
        Log.i(TAG, "MNN backend ready: $shortProviderName")
    }

    @Synchronized
    override fun run(stftInput: FloatArray, vocalOutput: FloatArray) {
        val h = handle
        if (h == 0L) throw IllegalStateException("MNN engine closed")
        if (!nativeRun(h, stftInput, vocalOutput))
            throw IllegalStateException("MNN run failed")
    }

    @Synchronized
    override fun runTimeDomain(inPcm: FloatArray, outPcm: FloatArray, frameCount: Int) {
        throw UnsupportedOperationException("MNN time-domain not implemented")
    }

    @Synchronized
    override fun runBandscnet(spectralIn: FloatArray, spectralOut: FloatArray) {
        val h = handle
        if (h == 0L) throw IllegalStateException("MNN engine closed")
        if (!nativeBandscnetRun(h, spectralIn, spectralOut))
            throw IllegalStateException("MNN Band-SCNet run failed")
    }

    @Synchronized
    override fun resetStates() {
        val h = handle
        if (h != 0L && modelInfo.isBandScnet) nativeBandscnetReset(h)
    }

    @Synchronized
    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) {
            try {
                nativeDestroy(h)
            } catch (t: Throwable) {
                Log.w(TAG, "Error destroying MNN engine: ${t.message}")
            }
        }
    }

    private external fun nativeCreate(
        path: String,
        cachePrefix: String,
        threads: Int,
        backendPref: Int,
        lowPrecision: Boolean,
        expectedChannels: Int,
        expectedBins: Int,
        expectedFrames: Int
    ): Long
    private external fun nativeBackendName(handle: Long): String
    private external fun nativeRun(handle: Long, input: FloatArray, output: FloatArray): Boolean
    private external fun nativeDestroy(handle: Long)
    private external fun nativeBandscnetRun(handle: Long, input: FloatArray, output: FloatArray): Boolean
    private external fun nativeBandscnetReset(handle: Long)
}

