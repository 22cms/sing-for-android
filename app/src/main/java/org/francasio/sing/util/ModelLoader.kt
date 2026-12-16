package org.francasio.sing.util

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipFile
import android.content.pm.ApplicationInfo
import org.francasio.sing.audio.backend.InferenceBackend
import org.francasio.sing.audio.backend.NativeInferenceBackend
import org.francasio.sing.audio.backend.MnnInferenceBackend
import org.francasio.sing.audio.backend.OnnxBackendFactory
import org.francasio.sing.provider.ENGINE_VERSION
import org.francasio.sing.provider.SingSettings
import org.json.JSONObject
import java.util.concurrent.Executors
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

object ModelLoader {
    private const val TAG = "AppleSing_ModelLoader"
    // Legacy engine id from the removed LiteRT/GPU path; stale catalogs may still list it.
    private const val LEGACY_LITERT_ENGINE = "litert"
    internal const val MIN_MODEL_BYTES = 1024L * 1024L
    private const val HUGGINGFACE_MODELS_JSON_URL =
        "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main/models.json"
    private const val HUGGINGFACE_MODELS_BASE_URL =
        "https://huggingface.co/Francasio/sing-android-weights-db/resolve/main"

    /**
     * True if ONNXRuntime is bundled into this build (i.e. ai.onnxruntime classes are present).
     */
    val isOnnxRuntimeAvailable: Boolean by lazy {
        try {
            (ModelLoader::class.java.classLoader ?: Thread.currentThread().contextClassLoader)
                ?.loadClass("ai.onnxruntime.OrtEnvironment") != null
        } catch (_: Throwable) {
            false
        }
    }

    fun getJsonDownloadUrls(context: Context?): List<String> {
        val isDebug = SingSettings.isDebug(context)
        return if (isDebug) {
            listOf(
                "http://127.0.0.1:18200/models.json",     // adb-reverse tunnel (phone localhost -> laptop)
                "http://localhost:18200/models.json",
                "http://192.168.1.31:18200/models.json",  // laptop LAN IP
                "http://192.168.240.1:18200/models.json", // Waydroid host gateway
                "http://10.0.2.2:18200/models.json",      // Standard Android emulator host
                HUGGINGFACE_MODELS_JSON_URL
            )
        } else {
            listOf(HUGGINGFACE_MODELS_JSON_URL)
        }
    }

    fun getModelDownloadUrls(context: Context?, fileName: String, customUrl: String? = null): List<String> {
        val isDebug = SingSettings.isDebug(context)
        val custom = if (!customUrl.isNullOrBlank()) listOf(customUrl) else emptyList()
        return if (isDebug) {
            listOf(
                "http://127.0.0.1:18200/$fileName",
                "http://localhost:18200/$fileName",
                "http://192.168.1.31:18200/$fileName",  // laptop LAN IP
                "http://192.168.240.1:18200/$fileName", // Waydroid host gateway
                "http://10.0.2.2:18200/$fileName"       // Standard Android emulator host
            ) + custom + listOf("$HUGGINGFACE_MODELS_BASE_URL/$fileName")
        } else {
            custom + listOf("$HUGGINGFACE_MODELS_BASE_URL/$fileName")
        }
    }

    data class ModelDefinition(
        val id: String,
        val displayName: String,
        val targetStem: String, // "instrumental" or "vocal"
        val networkType: String, // "time_domain" or "stft"
        val sampleRate: Int = 44100,
        val blockSize: Int = 4096,
        val lookaheadSize: Int = 16384,
        val numBins: Int = 2048,
        val numFrames: Int = 256,
        val fftSize: Int = 6144,
        val compensation: Float = 1.035f,
        val hopSize: Int = 1024,
        val chunkSamples: Int = 261120,
        val crossfadeSamples: Int = 44100,
        val hopSamples: Int = 217020,
        val vocalSdr: Double? = null,
        val instSdr: Double? = null,
        val description: String = "",
        val isDefault: Boolean = false,
        val versions: List<ModelVersion> = emptyList(),
        val minVersion: String? = null,
        val keepsBackingVocals: Boolean = false,
        val family: String = ""
    ) {
        val isInstrumental: Boolean get() = targetStem.equals("instrumental", ignoreCase = true)
        val isTimeDomain: Boolean get() = networkType.equals("time_domain", ignoreCase = true)
        val isBandScnet: Boolean get() = networkType.equals("band_scnet", ignoreCase = true)
        val isVr3Band: Boolean get() = networkType.equals("vr_3band", ignoreCase = true) || networkType.equals("vr", ignoreCase = true)
        val resolvedFamily: String get() = family.ifBlank {
            when {
                isBandScnet -> "Band-SCNet"
                isVr3Band || displayName.contains("VR Arch", ignoreCase = true) -> "VR Arch"
                isTimeDomain || id == "apple_sing" || displayName.contains("Vi-NNet", ignoreCase = true) -> "Vi-NNet"
                displayName.contains("MDX", ignoreCase = true) || id.contains("mdx") || networkType == "stft" -> "MDX-Net"
                else -> "Other"
            }
        }
    }

    data class ModelVersion(
        val id: String,
        val displayName: String,
        val engine: String, // "onnx", "mnn" or "native"
        val precision: String, // "FP16" or "FP32"
        val fileName: String,
        val fileSizeDesc: String,
        val isRecommended: Boolean = false,
        val description: String = "",
        val minVersion: String? = null,
        val downloadUrl: String? = null,
        val keepsBackingVocals: Boolean = false,
        val sha256: String? = null
    )

    data class ModelInfo(
        val id: String,
        val modelId: String,
        val modelDisplayName: String,
        val displayName: String,
        val targetStem: String,
        val networkType: String,
        val sampleRate: Int = 44100,
        val blockSize: Int = 4096,
        val lookaheadSize: Int = 16384,
        val numBins: Int = 2048,
        val numFrames: Int = 256,
        val fftSize: Int = 6144,
        val compensation: Float = 1.035f,
        val hopSize: Int = 1024,
        val chunkSamples: Int = 261120,
        val crossfadeSamples: Int = 44100,
        val hopSamples: Int = 217020,
        val vocalSdr: Double? = null,
        val instSdr: Double? = null,
        val engine: String = SingSettings.ENGINE_ONNX,
        val precision: String = "FP16",
        val fileName: String,
        val fileSizeDesc: String,
        val description: String = "",
        val isRecommended: Boolean = false,
        val isSupported: Boolean = true,
        val minVersion: String? = null,
        val downloadUrl: String? = null,
        val keepsBackingVocals: Boolean = false,
        val family: String = "",
        val sha256: String? = null
    ) {
        val isInstrumental: Boolean get() = targetStem.equals("instrumental", ignoreCase = true)
        val isTimeDomain: Boolean get() = networkType.equals("time_domain", ignoreCase = true)
        /** Oppo Band-SCNet streaming STFT model (48 kHz, 4096-sample blocks, 29 I/O). */
        val isBandScnet: Boolean get() = networkType.equals("band_scnet", ignoreCase = true)
        val isVr3Band: Boolean get() = networkType.equals("vr_3band", ignoreCase = true) || networkType.equals("vr", ignoreCase = true)
        val resolvedFamily: String get() = family.ifBlank {
            when {
                isBandScnet -> "Band-SCNet"
                isVr3Band || modelDisplayName.contains("VR Arch", ignoreCase = true) -> "VR Arch"
                isTimeDomain || modelId == "apple_sing" || modelDisplayName.contains("Vi-NNet", ignoreCase = true) -> "Vi-NNet"
                modelDisplayName.contains("MDX", ignoreCase = true) || modelId.contains("mdx") || networkType == "stft" -> "MDX-Net"
                else -> "Other"
            }
        }
        val isViNNet: Boolean get() = engine.equals(SingSettings.ENGINE_NATIVE, ignoreCase = true) ||
            modelId == "apple_sing" || resolvedFamily.equals("Vi-NNet", ignoreCase = true)
        val isOnnx: Boolean get() = engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true)
        val isMnn: Boolean get() = engine.equals(SingSettings.ENGINE_MNN, ignoreCase = true)

        /** 16-bit integer quantized ONNX graph built for Qualcomm Hexagon HTP. */
        val isQdq16: Boolean
            get() = isOnnx && precision.equals("QDQ16", ignoreCase = true)
        val runtimeBadge: String get() = when {
            engine.equals(SingSettings.ENGINE_NATIVE, ignoreCase = true) -> "Native"
            engine.equals(SingSettings.ENGINE_MNN, ignoreCase = true) -> "MNN"
            else -> "ONNX"
        }
        val precisionBadge: String get() = precision.uppercase()
        val dimensionsBadge: String get() = when {
            isTimeDomain -> "Time-Domain"
            isBandScnet -> "${numBins}×$numFrames STFT"
            else -> "${numBins}×$numFrames"
        }
    }

    @Volatile
    var MODEL_DEFINITIONS: List<ModelDefinition> = emptyList()
        private set

    @Volatile
    var AVAILABLE_MODELS: List<ModelInfo> = emptyList()
        private set

    private val dynamicModels = java.util.concurrent.ConcurrentHashMap<String, ModelInfo>()

    var catalogVersion by mutableIntStateOf(0)
        private set

    @Volatile
    private var lastCatalogStamp: String? = null

    /** Compose snapshot state must only be written on the main thread. */
    private fun bumpCatalogVersion() {
        val mainLooper = Looper.getMainLooper()
        if (mainLooper == null || Looper.myLooper() == mainLooper) {
            catalogVersion++
        } else {
            android.os.Handler(mainLooper).post { catalogVersion++ }
        }
    }

    private const val SELECTED_MODEL_FILE = "selected_model.json"
    private val selectedModelLock = Any()
    @Volatile
    private var selectedCacheValid = false
    @Volatile
    private var selectedCacheStamp: String? = null
    @Volatile
    private var selectedCacheInfo: ModelInfo? = null

    private fun fileStamp(file: File): String? = try {
        "${file.absolutePath}:${file.length()}:${file.lastModified()}"
    } catch (_: Throwable) {
        null
    }

    private fun invalidateSelectedModelCache() {
        selectedCacheValid = false
    }

    fun saveSelectedModel(context: Context, info: ModelInfo) {
        try {
            val json = JSONObject().apply {
                put("id", info.id)
                put("modelId", info.modelId)
                put("modelDisplayName", info.modelDisplayName)
                put("displayName", info.displayName)
                put("targetStem", info.targetStem)
                put("networkType", info.networkType)
                put("sampleRate", info.sampleRate)
                put("blockSize", info.blockSize)
                put("lookaheadSize", info.lookaheadSize)
                put("numBins", info.numBins)
                put("numFrames", info.numFrames)
                put("fftSize", info.fftSize)
                put("compensation", info.compensation.toDouble())
                put("hopSize", info.hopSize)
                put("chunkSamples", info.chunkSamples)
                put("crossfadeSamples", info.crossfadeSamples)
                put("hopSamples", info.hopSamples)
                put("engine", info.engine)
                put("precision", info.precision)
                put("fileName", info.fileName)
                put("fileSizeDesc", info.fileSizeDesc)
                put("description", info.description)
                put("isRecommended", info.isRecommended)
                put("downloadUrl", info.downloadUrl ?: "")
                put("keepsBackingVocals", info.keepsBackingVocals)
                put("family", info.family)
                DownloadIntegrity.normalizeSha256(info.sha256)?.let { put("sha256", it) }
            }
            val file = File(context.filesDir, SELECTED_MODEL_FILE)
            synchronized(selectedModelLock) {
                if (!DownloadFiles.writeTextAtomically(file, json.toString())) {
                    throw IllegalStateException("Could not write selected model file")
                }
                registerDynamicModel(info)
                selectedCacheStamp = fileStamp(file)
                selectedCacheInfo = findCatalogModel(info.id) ?: info
                selectedCacheValid = true
            }
            Log.i(TAG, "Cached selected model ${info.id} to $SELECTED_MODEL_FILE")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed saving selected model JSON: ${t.message}")
        }
    }

    fun loadSelectedModel(context: Context): ModelInfo? {
        val file = File(context.filesDir, SELECTED_MODEL_FILE)
        val stamp = try {
            if (file.exists() && file.length() > 0L) fileStamp(file) else ""
        } catch (_: Throwable) {
            ""
        }
        synchronized(selectedModelLock) {
            if (selectedCacheValid && selectedCacheStamp == stamp) {
                return selectedCacheInfo
            }
            val info = try {
                if (stamp == "") null
                else registerSelectedModelJson(file.readText())
            } catch (t: Throwable) {
                Log.w(TAG, "Failed reading selected model JSON: ${t.message}")
                null
            }
            selectedCacheStamp = stamp
            selectedCacheInfo = info
            selectedCacheValid = true
            return info
        }
    }

    fun registerSelectedModelJson(str: String): ModelInfo? {
        return try {
            val obj = JSONObject(str)
            val id = obj.optString("id", "")
            val selectedSha256 = DownloadIntegrity.parseSha256Json(obj)
            val catalogModel = findCatalogModel(id)
            if (catalogModel != null) {
                return if (catalogModel.sha256 == null && selectedSha256 != null) {
                    catalogModel.copy(sha256 = selectedSha256)
                } else {
                    catalogModel
                }
            }
            val engine = obj.optString("engine", SingSettings.ENGINE_ONNX)
            // Keep the cached selection even if ONNX native libs are not downloaded
            // yet; they will be fetched on demand when the backend is created.

            val precision = obj.optString("precision", "FP16")
            val isRecommended = if (obj.has("isRecommended")) {
                obj.optBoolean("isRecommended", false)
            } else {
                isVersionRecommended(engine, precision)
            }
            val info = ModelInfo(
                id = obj.getString("id"),
                modelId = obj.getString("modelId"),
                modelDisplayName = obj.getString("modelDisplayName"),
                displayName = obj.getString("displayName"),
                targetStem = obj.optString("targetStem", "instrumental"),
                networkType = obj.optString("networkType", "time_domain"),
                sampleRate = obj.optInt("sampleRate", 44100),
                blockSize = obj.optInt("blockSize", 4096),
                lookaheadSize = obj.optInt("lookaheadSize", 16384),
                numBins = obj.optInt("numBins", 2048),
                numFrames = obj.optInt("numFrames", 256),
                fftSize = obj.optInt("fftSize", if (id.contains("kim", ignoreCase = true)) 7680 else 6144),
                compensation = obj.optDouble("compensation", if (id.contains("kim", ignoreCase = true)) 1.02 else 1.035).toFloat(),
                hopSize = obj.optInt("hopSize", 1024),
                chunkSamples = obj.optInt("chunkSamples", 261120),
                crossfadeSamples = obj.optInt("crossfadeSamples", 44100),
                hopSamples = obj.optInt("hopSamples", 217020),
                engine = engine,
                precision = precision,
                fileName = obj.getString("fileName"),
                fileSizeDesc = obj.optString("fileSizeDesc", ""),
                description = obj.optString("description", ""),
                isRecommended = isRecommended,
                isSupported = true,
                downloadUrl = obj.optString("downloadUrl", "").ifBlank { null },
                keepsBackingVocals = obj.optBoolean("keepsBackingVocals", false),
                family = obj.optString("family", ""),
                sha256 = selectedSha256
            )
            if (!org.francasio.sing.provider.SettingsValidation.isModelFileName(info.fileName) ||
                !isEngineCompatible(info) ||
                !isGeometryCompatible(info.networkType, info.blockSize, info.numBins, info.numFrames)
            ) {
                Log.w(TAG, "Ignoring cached selected model with invalid metadata: ${info.id}")
                return null
            }
            registerDynamicModel(info)
            info
        } catch (t: Throwable) {
            Log.w(TAG, "Failed loading selected model JSON: ${t.message}")
            null
        }
    }

    fun clearSelectedModel(context: Context) {
        synchronized(selectedModelLock) {
            try {
                val file = File(context.filesDir, SELECTED_MODEL_FILE)
                if (file.exists()) {
                    file.delete()
                }
            } catch (_: Throwable) {}
            selectedCacheStamp = null
            selectedCacheInfo = null
            selectedCacheValid = false
        }
    }

    private fun dynamicVersionOf(info: ModelInfo): ModelVersion = ModelVersion(
        id = info.id,
        displayName = info.displayName,
        engine = info.engine,
        precision = info.precision,
        fileName = info.fileName,
        fileSizeDesc = info.fileSizeDesc,
        isRecommended = info.isRecommended,
        description = info.description,
        minVersion = info.minVersion,
        downloadUrl = info.downloadUrl,
        keepsBackingVocals = info.keepsBackingVocals,
        sha256 = info.sha256
    )

    private fun dynamicDefinitionOf(info: ModelInfo): ModelDefinition = ModelDefinition(
        id = info.modelId,
        displayName = info.modelDisplayName,
        targetStem = info.targetStem,
        networkType = info.networkType,
        sampleRate = info.sampleRate,
        blockSize = info.blockSize,
        lookaheadSize = info.lookaheadSize,
        numBins = info.numBins,
        numFrames = info.numFrames,
        fftSize = info.fftSize,
        compensation = info.compensation,
        hopSize = info.hopSize,
        chunkSamples = info.chunkSamples,
        crossfadeSamples = info.crossfadeSamples,
        hopSamples = info.hopSamples,
        vocalSdr = info.vocalSdr,
        instSdr = info.instSdr,
        description = info.description,
        isDefault = false,
        versions = listOf(dynamicVersionOf(info)),
        minVersion = info.minVersion,
        keepsBackingVocals = info.keepsBackingVocals,
        family = info.family
    )

    private fun updateModelCatalog(defs: List<ModelDefinition>, infos: List<ModelInfo>) {
        synchronized(catalogLock) {
            val catalogIds = infos.mapTo(HashSet()) { it.id }
            val combined = infos.toMutableList()
            val defsMerged = defs.toMutableList()
            var insertAt = 0
            for (dyn in dynamicModels.values) {
                // Catalog metadata is authoritative; dynamic cache is only for models
                // that are absent from the catalog (e.g. a saved custom selection).
                if (dyn.id in catalogIds) continue
                combined.add(insertAt++, dyn)
                val defIndex = defsMerged.indexOfFirst { it.id == dyn.modelId }
                if (defIndex >= 0) {
                    val def = defsMerged[defIndex]
                    if (def.versions.none { it.id == dyn.id }) {
                        defsMerged[defIndex] = def.copy(versions = def.versions + dynamicVersionOf(dyn))
                    }
                } else {
                    defsMerged.add(dynamicDefinitionOf(dyn))
                }
            }
            val changed = MODEL_DEFINITIONS != defsMerged || AVAILABLE_MODELS != combined
            MODEL_DEFINITIONS = defsMerged
            AVAILABLE_MODELS = combined
            if (changed) {
                invalidateSelectedModelCache()
                bumpCatalogVersion()
            }
        }
    }

    /**
     * Returns the QDQ16 ONNX version of the model family the user is currently
     * running, or null when there is nothing to suggest (already on QDQ16, no
     * QDQ16 sibling, or the selection is not in the catalog yet).
     *
     * Used by the one-time "switch to Hexagon NPU" prompt shown after an app
     * update on devices whose HTP is integer-only.
     */
    fun findQdq16UpgradeFor(selectedModelId: String): ModelInfo? {
        val selected = findCatalogModel(selectedModelId) ?: return null
        if (selected.isQdq16) return null
        val definition = MODEL_DEFINITIONS.firstOrNull { def ->
            def.versions.any { it.id == selected.id }
        } ?: MODEL_DEFINITIONS.firstOrNull { it.id == selected.modelId } ?: return null

        val qdqVersion = definition.versions.firstOrNull {
            it.engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true) &&
                it.precision.equals("QDQ16", ignoreCase = true)
        } ?: return null
        if (qdqVersion.id == selected.id) return null
        return findCatalogModel(qdqVersion.id)
    }

    fun isVersionRecommended(engine: String, precision: String): Boolean {
        // No engine is hard-excluded here: the catalog's own isRecommended flag
        // (parsed above) takes precedence via optBoolean, and this is only the
        // fallback when the catalog omits it. Native Vi-NNet is treated like any
        // other engine instead of being forced to "not recommended".
        return if (DeviceHelper.isQualcommWithHexagonHtp && isOnnxRuntimeAvailable) {
            engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true) && precision.equals("FP16", ignoreCase = true)
        } else {
            engine.equals(SingSettings.ENGINE_MNN, ignoreCase = true) && precision.equals("FP16", ignoreCase = true)
        }
    }

    /**
     * Returns true if [current] semantic version is greater than or equal to [required].
     * e.g. isVersionAtLeast("1.1", "1.1") -> true, isVersionAtLeast("1.0", "1.1") -> false
     */
    fun isVersionAtLeast(current: String, required: String): Boolean =
        VersionUtils.isAtLeast(current, required)

    fun parseModelsJson(jsonStr: String, appVersion: String = ENGINE_VERSION): Pair<List<ModelDefinition>, List<ModelInfo>> {
        val root = JSONObject(jsonStr)
        val modelsArray = root.getJSONArray("models")
        val defs = mutableListOf<ModelDefinition>()
        val infos = mutableListOf<ModelInfo>()

        for (i in 0 until modelsArray.length()) {
            val mObj = modelsArray.getJSONObject(i)
            val mId = mObj.getString("id")
            val modelMinVersion = mObj.optString("minVersion", mObj.optString("minAppVersion", "")).ifBlank { null }
            if (modelMinVersion != null && !isVersionAtLeast(appVersion, modelMinVersion)) {
                Log.d(TAG, "Skipping model $mId: requires version >= $modelMinVersion, current is $appVersion")
                continue
            }

            val mDisplayName = mObj.getString("displayName")
            val targetStem = mObj.optString("targetStem", "vocal")
            val networkType = mObj.optString("networkType", "stft")
            val sampleRate = mObj.optInt("sampleRate", 44100)
            val blockSize = mObj.optInt("blockSize", 4096)
            val lookaheadSize = mObj.optInt("lookaheadSize", 16384)
            val numBins = mObj.optInt("numBins", 2048)
            val numFrames = mObj.optInt("numFrames", 256)
            val defaultFft = if (mId.contains("kim", ignoreCase = true)) 7680 else 6144
            val fftSize = mObj.optInt("fftSize", defaultFft)
            val compensation = mObj.optDouble("compensation", if (mId.contains("kim", ignoreCase = true)) 1.02 else 1.035).toFloat()
            val hopSize = mObj.optInt("hopSize", 1024)
            val chunkSamples = mObj.optInt("chunkSamples", 261120)
            val crossfadeSamples = mObj.optInt("crossfadeSamples", 44100)
            val hopSamples = mObj.optInt("hopSamples", 217020)
            val vocalSdr = if (mObj.has("vocalSdr")) mObj.optDouble("vocalSdr") else null
            val instSdr = if (mObj.has("instSdr")) mObj.optDouble("instSdr") else null
            val description = mObj.optString("description", "")
            val isDefault = mObj.optBoolean("isDefault", false)
            val keepsBackingVocals = mObj.optBoolean("keepsBackingVocals", mObj.optBoolean("isKaraoke", mObj.optBoolean("disablePreserveSide", false)))
            val modelSha256 = DownloadIntegrity.parseSha256Json(mObj)
            val parsedFamily = mObj.optString("family", "").trim()
            val family = parsedFamily.ifBlank {
                when {
                    networkType.equals("band_scnet", ignoreCase = true) -> "Band-SCNet"
                    networkType.equals("vr_3band", ignoreCase = true) || networkType.equals("vr", ignoreCase = true) || mDisplayName.contains("VR Arch", ignoreCase = true) -> "VR Arch"
                    networkType.equals("time_domain", ignoreCase = true) || mId == "apple_sing" || mDisplayName.contains("Vi-NNet", ignoreCase = true) -> "Vi-NNet"
                    mDisplayName.contains("MDX", ignoreCase = true) || mId.contains("mdx") || networkType == "stft" -> "MDX-Net"
                    else -> "Other"
                }
            }

            val versionsList = mutableListOf<ModelVersion>()
            val vArray = mObj.optJSONArray("versions")
            if (vArray != null) {
                for (j in 0 until vArray.length()) {
                    val vObj = vArray.getJSONObject(j)
                    val vId = vObj.getString("id")
                    val vMinVersion = vObj.optString("minVersion", vObj.optString("minAppVersion", "")).ifBlank { null }
                    if (vMinVersion != null && !isVersionAtLeast(appVersion, vMinVersion)) {
                        Log.d(TAG, "Skipping version $vId of model $mId: requires version >= $vMinVersion, current is $appVersion")
                        continue
                    }

                    val vDisplayName = vObj.getString("displayName")
                    val engine = vObj.optString("engine", "onnx")
                    // LiteRT/GPU path was removed: the OpenCL delegate thrashes memory
                    // massively (>1.1 GB OpenCL heap on the measured device) and isn't
                    // faster than the CPU ONNX path. Drop any lingering LiteRT variant
                    // here so stale catalogs also stop surfacing it in the picker.
                    if (engine.equals(LEGACY_LITERT_ENGINE, ignoreCase = true)) continue
                    if (!isEngineCompatible(engine, networkType)) {
                        Log.w(TAG, "Skipping version $vId of model $mId: engine $engine does not support network $networkType")
                        continue
                    }

                    // ONNX models stay visible even when their native libs are not
                    // downloaded yet: selecting one triggers the on-demand download.

                    val precision = vObj.optString("precision", "FP16")
                    val fileName = vObj.getString("fileName")
                    if (!org.francasio.sing.provider.SettingsValidation.isModelFileName(fileName)) {
                        Log.w(TAG, "Skipping version $vId of model $mId: invalid fileName '$fileName'")
                        continue
                    }
                    if (!isGeometryCompatible(networkType, blockSize, numBins, numFrames)) {
                        Log.w(TAG, "Skipping version $vId of model $mId: incompatible geometry " +
                            "(blockSize=$blockSize numBins=$numBins numFrames=$numFrames)")
                        continue
                    }
                    val fileSizeDesc = vObj.optString("fileSizeDesc", "")
                    val isRecommended = if (vObj.has("isRecommended")) {
                        vObj.optBoolean("isRecommended", false)
                    } else {
                        isVersionRecommended(engine, precision)
                    }
                    val vDesc = vObj.optString("description", "")
                    val vDownloadUrl = vObj.optString("downloadUrl", "").ifBlank { null }
                    val vKeepsBackingVocals = vObj.optBoolean("keepsBackingVocals", keepsBackingVocals)
                    val versionSha256 = DownloadIntegrity.parseSha256Json(vObj) ?: modelSha256

                    val version = ModelVersion(
                        id = vId,
                        displayName = vDisplayName,
                        engine = engine,
                        precision = precision,
                        fileName = fileName,
                        fileSizeDesc = fileSizeDesc,
                        isRecommended = isRecommended,
                        description = vDesc,
                        minVersion = vMinVersion ?: modelMinVersion,
                        downloadUrl = vDownloadUrl,
                        keepsBackingVocals = vKeepsBackingVocals,
                        sha256 = versionSha256
                    )
                    versionsList.add(version)

                    infos.add(
                        ModelInfo(
                            id = vId,
                            modelId = mId,
                            modelDisplayName = mDisplayName,
                            displayName = vDisplayName,
                            targetStem = targetStem,
                            networkType = networkType,
                            sampleRate = sampleRate,
                            blockSize = blockSize,
                            lookaheadSize = lookaheadSize,
                            numBins = numBins,
                            numFrames = numFrames,
                            fftSize = fftSize,
                            compensation = compensation,
                            hopSize = hopSize,
                            chunkSamples = chunkSamples,
                            crossfadeSamples = crossfadeSamples,
                            hopSamples = hopSamples,
                            vocalSdr = vocalSdr,
                            instSdr = instSdr,
                            engine = engine,
                            precision = precision,
                            fileName = fileName,
                            fileSizeDesc = fileSizeDesc,
                            description = if (vDesc.isNotEmpty()) vDesc else description,
                            isRecommended = isRecommended,
                            isSupported = true,
                            minVersion = vMinVersion ?: modelMinVersion,
                            downloadUrl = vDownloadUrl,
                            keepsBackingVocals = vKeepsBackingVocals,
                            family = family,
                            sha256 = versionSha256
                        )
                    )
                }
            }

            if (versionsList.isNotEmpty()) {
                defs.add(
                    ModelDefinition(
                        id = mId,
                        displayName = mDisplayName,
                        targetStem = targetStem,
                        networkType = networkType,
                        sampleRate = sampleRate,
                        blockSize = blockSize,
                        lookaheadSize = lookaheadSize,
                        numBins = numBins,
                        numFrames = numFrames,
                        fftSize = fftSize,
                        compensation = compensation,
                        hopSize = hopSize,
                        chunkSamples = chunkSamples,
                        crossfadeSamples = crossfadeSamples,
                        hopSamples = hopSamples,
                        vocalSdr = vocalSdr,
                        instSdr = instSdr,
                        description = description,
                        isDefault = isDefault,
                        versions = versionsList,
                        minVersion = modelMinVersion,
                        keepsBackingVocals = keepsBackingVocals,
                        family = family
                    )
                )
            }
        }
        dropRetiredViNNetVersions(defs, infos)
        return Pair(defs, infos)
    }

    private fun isEngineCompatible(engine: String, networkType: String): Boolean {
        val isTimeDomain = networkType.equals("time_domain", ignoreCase = true)
        return when {
            engine.equals(SingSettings.ENGINE_NATIVE, ignoreCase = true) -> isTimeDomain
            engine.equals(SingSettings.ENGINE_MNN, ignoreCase = true) -> !isTimeDomain
            else -> true
        }
    }

    /**
     * The streaming engine uses fixed-size PCM/tensor buffers for the native,
     * Band-SCNet and VR families. Reject catalog entries that would index past them.
     */
    internal fun isGeometryCompatible(
        networkType: String,
        blockSize: Int,
        numBins: Int,
        numFrames: Int
    ): Boolean {
        val nt = networkType.trim().lowercase()
        val isTimeDomain = nt == "time_domain"
        val isBandScnet = nt == "band_scnet"
        val isVr = nt == "vr_3band" || nt == "vr"
        if (numBins <= 0 || numBins > 4096) return false
        if (numFrames <= 0 || numFrames > 4096) return false
        if (isTimeDomain || isBandScnet) {
            if (blockSize != 4096) return false
        } else if (blockSize !in 1..4096) {
            return false
        }
        if (isVr) {
            if (numBins != 769) return false
            if (numFrames != 256 && numFrames != 512) return false
        }
        return true
    }

    private fun isEngineCompatible(info: ModelInfo): Boolean =
        isEngineCompatible(info.engine, info.networkType)

    private const val NATIVE_VERSION_ID = "apple_sing_native_fp32"
    private const val NATIVE_PLAN_FILE = "vi_nnet_fp32.vinet"

    /**
     * Vi-NNet (apple_sing) is native-only: its ONNX/LiteRT variants were retired.
     * A stale catalog (device cache, hand-pushed models.json) may still list them,
     * so drop those versions before they can ever reach the UI.
     */
    private fun dropRetiredViNNetVersions(
        defs: MutableList<ModelDefinition>,
        infos: MutableList<ModelInfo>
    ) {
        infos.removeAll { it.modelId == "apple_sing" && it.id != NATIVE_VERSION_ID }
        val idx = defs.indexOfFirst { it.id == "apple_sing" }
        if (idx >= 0 && defs[idx].versions.any { it.id != NATIVE_VERSION_ID }) {
            val remaining = defs[idx].versions.filter { it.id == NATIVE_VERSION_ID }
            if (remaining.isEmpty()) defs.removeAt(idx)
            else defs[idx] = defs[idx].copy(versions = remaining)
        }
    }

    private val tunnelCatalogUrls = listOf(
        "http://127.0.0.1:18200/models.json",
        "http://localhost:18200/models.json"
    )

    /**
     * The tunnel catalog is a development convenience. It is fetched at most
     * once per process: [loadModels] is a hot path (settings sync, backend
     * creation, engine init) and used to re-download the catalog on every call,
     * which produced a burst of duplicate requests at launch. [refreshModels]
     * remains the explicit way to re-fetch from the network.
     */
    @Volatile
    private var tunnelCatalogAttempted = false

    /**
     * Catalog straight from the dev server on the laptop, reached through the
     * adb-reverse tunnel (phone 127.0.0.1:18200 -> laptop :18200). Returns null
     * when the tunnel/server is absent (connection refused, ~instant), so the
     * caller falls back to the offline sources. Must be called off the main thread.
     */
    private fun fetchCatalogFromTunnel(context: Context): List<ModelDefinition>? {
        for (urlStr in tunnelCatalogUrls) {
            try {
                val jsonStr = DownloadHttp.fetchTextFromUrls(
                    urls = listOf(urlStr),
                    options = DownloadHttp.Options(
                        connectTimeoutMs = 1500,
                        readTimeoutMs = 5000
                    )
                ) ?: continue
                storeFetchedCatalog(context, jsonStr)
                Log.i(TAG, "Loaded models.json from $urlStr (live, adb tunnel)")
                return MODEL_DEFINITIONS
            } catch (_: Throwable) {}
        }
        return null
    }

    /**
     * Claims the one-time tunnel fetch for this process. Concurrent callers
     * return null immediately and fall through to the local cache instead of
     * issuing their own request.
     */
    private fun fetchTunnelCatalogOnce(context: Context): List<ModelDefinition>? {
        if (tunnelCatalogAttempted) return null
        synchronized(catalogLock) {
            if (tunnelCatalogAttempted) return null
            tunnelCatalogAttempted = true
        }
        return fetchCatalogFromTunnel(context)
    }

    private fun storeFetchedCatalog(
        context: Context,
        jsonStr: String
    ): Pair<List<ModelDefinition>, List<ModelInfo>> {
        val parsed = parseModelsJson(jsonStr)
        updateModelCatalog(parsed.first, parsed.second)
        // Write-through: the offline cache mirrors the last live catalog, it is
        // never a source of truth on its own. Write atomically so concurrent
        // readers cannot observe a half-written file.
        val cached = File(context.filesDir, "models.json")
        if (DownloadFiles.writeTextAtomically(cached, jsonStr)) {
            synchronized(catalogLock) {
                lastCatalogStamp = fileStamp(cached)
            }
        } else {
            synchronized(catalogLock) {
                lastCatalogStamp = null
            }
        }
        return parsed
    }

    private fun loadCatalogFromFile(f: File): Boolean {
        val stamp = fileStamp(f)
        synchronized(catalogLock) {
            if (stamp != null && stamp == lastCatalogStamp && MODEL_DEFINITIONS.isNotEmpty()) {
                return true
            }
            if (!f.exists() || !f.canRead() || f.length() <= 0) return false
            val jsonStr = f.readText()
            val parsed = parseModelsJson(jsonStr)
            updateModelCatalog(parsed.first, parsed.second)
            lastCatalogStamp = stamp
            Log.i(TAG, "Loaded models.json from ${f.absolutePath}")
            return true
        }
    }

    private fun hasExternalModelStorageAccess(context: Context): Boolean = try {
        android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
            context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    private fun externalModelDirs(context: Context): List<File> =
        if (hasExternalModelStorageAccess(context)) {
            listOf(
                File("/sdcard/Download/sing_models"),
                File("/storage/emulated/0/Download/sing_models")
            )
        } else {
            emptyList()
        }

    internal fun getModelDirectories(context: Context): List<File> =
        ModelStoragePaths.modelScanDirs(
            context.filesDir,
            context.cacheDir,
            externalModelDirs(context)
        )

    fun loadModels(context: Context?): List<ModelDefinition> {
        if (context == null) return MODEL_DEFINITIONS
        loadSelectedModel(context)

        // 0. Live catalog from dev server via adb-reverse tunnel (debug only,
        // off main thread). One attempt per process: this method is called from
        // many hot paths and must not re-fetch the catalog every time.
        if (Looper.myLooper() != Looper.getMainLooper() && SingSettings.isDebug(context)) {
            fetchTunnelCatalogOnce(context)?.let { return it }
        }

        // 1. Check shared /sdcard/Download/sing_models/models.json (for unrooted LSPatch)
        if (hasExternalModelStorageAccess(context)) {
            val sdcardJsonCandidates = listOf(
                File("/sdcard/Download/sing_models/models.json"),
                File("/storage/emulated/0/Download/sing_models/models.json")
            )
            for (f in sdcardJsonCandidates) {
                try {
                    if (f.exists() && f.canRead() && f.length() > 0 && loadCatalogFromFile(f)) {
                        return MODEL_DEFINITIONS
                    }
                } catch (_: Throwable) {}
            }
        }

        // 2. Check cached models.json in filesDir
        val cached = File(context.filesDir, "models.json")
        if (cached.exists() && cached.length() > 0) {
            try {
                if (loadCatalogFromFile(cached)) return MODEL_DEFINITIONS
            } catch (t: Throwable) {
                Log.w(TAG, "Failed reading cached models.json: ${t.message}")
            }
        }

        // 3. Check ContentProvider (only for external callers like Apple Music; NEVER from org.francasio.sing itself)
        if (context.packageName != "org.francasio.sing") {
            try {
                val contentUri = Uri.parse("content://org.francasio.sing.provider/models/models.json")
                context.contentResolver.openInputStream(contentUri)?.use { input ->
                    val jsonStr = input.bufferedReader(Charsets.UTF_8).readText()
                    storeFetchedCatalog(context, jsonStr)
                    Log.i(TAG, "Loaded models.json from ContentProvider")
                    return MODEL_DEFINITIONS
                }
            } catch (_: Throwable) {}
        }

        return MODEL_DEFINITIONS
    }

    private val refreshExecutor = Executors.newSingleThreadExecutor()

    fun refreshModels(context: Context, onComplete: ((List<ModelDefinition>) -> Unit)? = null) {
        val appContext = context.applicationContext ?: context
        refreshExecutor.execute {
            val urls = getJsonDownloadUrls(appContext)
            val fetchedJson = DownloadHttp.fetchTextFromUrls(
                urls = urls,
                options = DownloadHttp.Options(
                    connectTimeoutMs = 3000,
                    readTimeoutMs = 5000
                ),
                onAttemptFailed = { urlStr, t ->
                    Log.d(TAG, "Failed fetching models.json from $urlStr: ${t.message}")
                }
            )

            if (!fetchedJson.isNullOrBlank()) {
                try {
                    val parsed = storeFetchedCatalog(appContext, fetchedJson)
                    Log.i(TAG, "Updated models.json with ${parsed.first.size} models and ${parsed.second.size} versions")
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed parsing fetched models.json: ${t.message}")
                }
            }

            onComplete?.invoke(MODEL_DEFINITIONS)
        }
    }

    /**
     * Exact-id catalog lookup with NO fabricated fallback: returns null when the
     * catalog does not contain the id. Callers that publish model information
     * other components rely on must use this - [getModelInfo]'s native fallback
     * once put "vi_nnet_fp32.vinet / native" on broadcast replies for UVR/Kim
     * ids whenever the catalog was not loaded yet, and the module registered
     * that as a dynamic model and then used it for every selection (which made
     * Apple Music run Vi-NNet no matter what was selected).
     */
    fun findCatalogModel(id: String): ModelInfo? {
        if (id.isEmpty()) return null
        val snapshot = AVAILABLE_MODELS
        // Exact id first: the catalog's own versions must render as themselves.
        snapshot.find { it.id == id }?.let { return it }
        val sanitized = SingSettings.sanitizeModelId(id)
        if (sanitized.isNotEmpty()) {
            snapshot.find { it.id == sanitized }?.let { return it }
            snapshot.find { it.modelId == sanitized }?.let { return it }
            dynamicModels[id]?.let { return it }
            dynamicModels.values.find { it.id == sanitized }?.let { return it }
        }
        dynamicModels[id]?.let { return it }
        return null
    }

    @Volatile
    private var currentThreadCount: Int = -1
    @Volatile
    var currentTarget: String = SingSettings.TARGET_NPU
        private set
    @Volatile
    var currentModelId: String = ""
        private set

    private val sessionCloser = Executors.newSingleThreadScheduledExecutor()

    val defaultThreadCount: Int
        get() = minOf(6, maxOf(2, Runtime.getRuntime().availableProcessors() - 2))

    @Volatile
    private var currentBackend: InferenceBackend? = null
    @Volatile
    var currentQnnMode: String = ""
        private set
    @Volatile
    internal var currentRuntimeVariant: OnnxRuntimeVariant? = null
        private set
    @Volatile
    private var currentMnnLowPrecision: Boolean = true

    val isFallbackActive: Boolean
        get() {
            if (currentTarget == SingSettings.TARGET_CPU) return false
            val provider = activeProviderShort.trim().lowercase()
            if (provider.isEmpty() || provider == "unknown") return true
            // "CPU (NPU unavailable)" and similar labels mention the requested
            // accelerator even though they are software fallbacks.
            if (provider.startsWith("cpu") ||
                provider.startsWith("onnx runtime cpu") ||
                provider.startsWith("onnx runtime xnnpack") ||
                provider.startsWith("mnn cpu") ||
                provider.startsWith("native ") ||
                provider.contains("unavailable") ||
                provider.contains("fallback")
            ) {
                return true
            }
            return when (currentTarget) {
                SingSettings.TARGET_NPU ->
                    !(provider.contains("htp") || provider.contains("npu") ||
                        (provider.contains("qnn") && !provider.contains("cpu")))
                SingSettings.TARGET_GPU ->
                    !(provider.contains("gpu") || provider.contains("opencl") ||
                        provider.contains("vulkan") || provider.contains("webgpu"))
                SingSettings.TARGET_NNAPI -> !provider.contains("nnapi")
                else -> false
            }
        }

    private fun threadsMatchCache(hardwareTarget: String, targetThreads: Int): Boolean {
        if (hardwareTarget == SingSettings.TARGET_NPU &&
            currentTarget == SingSettings.TARGET_NPU && !isFallbackActive) {
            return true
        }
        return currentThreadCount == targetThreads
    }

    fun invalidateBackend() {
        synchronized(backendCreationLock) {
            val old = currentBackend
            currentBackend = null
            currentModelId = ""
            currentTarget = ""
            currentThreadCount = 0
            currentQnnMode = ""
            currentRuntimeVariant = null
            if (old != null) {
                sessionCloser.schedule({
                    try {
                        old.close()
                    } catch (_: Throwable) {}
                }, 1, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
    }

    private val backendCreationLock = Any()
    private val catalogLock = Any()
    private val nativeLibsLock = Any()

    fun getOrCreateBackend(
        context: Context,
        moduleApkPath: String,
        threads: Int? = null,
        hardwareTarget: String = SingSettings.hardwareTarget,
        modelId: String = SingSettings.selectedModelId
    ): InferenceBackend? {
        if (modelId.isEmpty()) return null
        loadModels(context)
        val targetThreads = threads ?: if (currentThreadCount > 0) currentThreadCount else defaultThreadCount
        val modelInfo = findCatalogModel(modelId) ?: run {
            Log.w(TAG, "Cannot create backend: model '$modelId' not found in catalog")
            return null
        }
        if (!isEngineCompatible(modelInfo)) {
            Log.w(TAG, "Cannot create backend: engine ${modelInfo.engine} does not support network ${modelInfo.networkType} for ${modelInfo.id}")
            return null
        }
        if (!isGeometryCompatible(modelInfo.networkType, modelInfo.blockSize, modelInfo.numBins, modelInfo.numFrames)) {
            Log.w(TAG, "Cannot create backend: invalid geometry for ${modelInfo.id}")
            return null
        }

        val qnnMode = SingSettings.getQnnUnmappedSocMode(context)
        val runtimeVariant = NativeLibDownloader.runtimeVariant(context)
        val mnnLowPrecision = SingSettings.mnnLowPrecision

        synchronized(backendCreationLock) {
            // A CPU fallback is a completed initialization for this request too.
            // Retrying it on every settings heartbeat repeatedly tears down a ready
            // engine and recompiles QNN. Changed settings or invalidation can retry.
            if (currentBackend != null &&
                threadsMatchCache(hardwareTarget, targetThreads) &&
                currentTarget == hardwareTarget &&
                currentModelId == modelInfo.id &&
                currentQnnMode == qnnMode &&
                currentRuntimeVariant == runtimeVariant &&
                (modelInfo.engine != SingSettings.ENGINE_MNN || currentMnnLowPrecision == mnnLowPrecision)
            ) {
                return currentBackend!!
            }

            val oldBackend = currentBackend

            ensureNativeLibrariesLoaded(context, moduleApkPath)
            val modelFile = ensureModelExtracted(context, moduleApkPath, modelInfo)

            val backend: InferenceBackend = if (modelInfo.engine == SingSettings.ENGINE_NATIVE) {
                Log.i(TAG, "Initializing native Vi-NNet backend for ${modelInfo.id} (${modelFile.name}, threads=$targetThreads)...")
                val native = NativeInferenceBackend(modelFile, targetThreads, modelInfo)
                activeProviderShort = native.shortProviderName
                activeProviderName = native.providerName
                native
            } else if (modelInfo.engine == SingSettings.ENGINE_MNN) {
                Log.i(TAG, "Initializing MNN backend for ${modelInfo.id} (${modelFile.name}, threads=$targetThreads, target=$hardwareTarget)...")
                if (hardwareTarget == SingSettings.TARGET_NPU || hardwareTarget == SingSettings.TARGET_NNAPI) {
                    try {
                        OnnxBackendFactory.ensureVendorNativeLibrariesLoaded(context, moduleApkPath) { label, progress ->
                            Log.i(TAG, "$label: ${(progress * 100).toInt()}%")
                        }
                        Log.i(TAG, "Preloaded vendor/QNN native libraries for MNN")
                    } catch (t: Throwable) {
                        Log.w(TAG, "Could not preload vendor/QNN native libraries for MNN: ${t.message}")
                    }
                }
                val mnn = MnnInferenceBackend(
                    modelFile = modelFile,
                    threads = targetThreads,
                    target = hardwareTarget,
                    modelInfo = modelInfo,
                    lowPrecision = mnnLowPrecision
                )
                activeProviderShort = mnn.shortProviderName
                activeProviderName = mnn.providerName
                mnn
            } else {
                Log.i(TAG, "Initializing ONNX inference backend for ${modelInfo.id} (${modelFile.name}, target=$hardwareTarget)...")
                val onnx = OnnxBackendFactory.createBackend(
                    context,
                    modelFile,
                    targetThreads,
                    hardwareTarget,
                    modelInfo,
                    moduleApkPath
                )
                activeProviderShort = onnx.shortProviderName
                activeProviderName = onnx.providerName
                onnx
            }

            currentBackend = backend
            currentThreadCount = targetThreads
            currentTarget = hardwareTarget
            currentModelId = modelInfo.id
            currentQnnMode = qnnMode
            currentRuntimeVariant = runtimeVariant
            currentMnnLowPrecision = mnnLowPrecision

            if (oldBackend != null && oldBackend !== backend) {
                sessionCloser.schedule({
                    try {
                        oldBackend.close()
                    } catch (_: Throwable) {}
                }, 30, java.util.concurrent.TimeUnit.SECONDS)
            }

            return backend
        }
    }

    fun registerDynamicModel(info: ModelInfo) {
        // Register ONNX models even before their native libs are downloaded;
        // the backend creation path will fetch them on demand.
        synchronized(catalogLock) {
            if (dynamicModels[info.id] == info && AVAILABLE_MODELS.any { it.id == info.id }) return
            dynamicModels[info.id] = info
            val list = AVAILABLE_MODELS.toMutableList()
            list.removeAll { it.id == info.id }
            list.add(0, info)
            val defs = MODEL_DEFINITIONS.toMutableList()
            val defIndex = defs.indexOfFirst { it.id == info.modelId }
            if (defIndex >= 0) {
                val def = defs[defIndex]
                if (def.versions.none { it.id == info.id }) {
                    defs[defIndex] = def.copy(versions = def.versions + dynamicVersionOf(info))
                }
            } else if (defs.none { it.id == info.modelId }) {
                defs.add(dynamicDefinitionOf(info))
            }
            val changed = AVAILABLE_MODELS != list || MODEL_DEFINITIONS != defs
            AVAILABLE_MODELS = list
            MODEL_DEFINITIONS = defs
            if (changed) bumpCatalogVersion()
            Log.i(TAG, "Registered dynamic model: ${info.id} (${info.fileName}, stem=${info.targetStem}, type=${info.networkType}, bins=${info.numBins})")
        }
    }

    fun getCandidateModelFiles(context: Context, fileName: String): List<File> {
        require(org.francasio.sing.provider.SettingsValidation.isModelFileName(fileName)) { "Invalid model filename" }
        return ModelStoragePaths.candidateModelFiles(
            context.filesDir,
            context.cacheDir,
            fileName,
            externalModelDirs(context)
        )
    }

    /**
     * Writes [input] to a private temp file, validates its size (and optional
     * SHA-256), then atomically replaces [targetFile]. The old target stays
     * intact until the new copy is complete.
     */
    private fun installModelStream(
        input: java.io.InputStream,
        targetFile: File,
        fileName: String,
        expectedSize: Long? = null,
        expectedSha256: String? = null
    ): Boolean {
        val dir = targetFile.parentFile ?: File(".")
        val tmp = try {
            AtomicFiles.tempFile(dir, "$fileName-", ".tmp")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not create temp file for model $fileName: ${t.message}")
            return false
        }
        return try {
            input.use { src ->
                FileOutputStream(tmp).use { out ->
                    src.copyTo(out)
                    out.flush()
                    try { out.fd.sync() } catch (_: Throwable) {}
                }
            }
            val length = tmp.length()
            if (length < MIN_MODEL_BYTES) {
                Log.w(TAG, "Model $fileName copy too small ($length bytes)")
                false
            } else if (expectedSize != null && expectedSize > 0L && length != expectedSize) {
                Log.w(TAG, "Model $fileName copy size mismatch: got $length, expected $expectedSize")
                false
            } else if (!DownloadIntegrity.verifySha256(tmp, expectedSha256)) {
                Log.w(TAG, "Model $fileName SHA-256 checksum mismatch")
                false
            } else {
                AtomicFiles.replace(tmp, targetFile).also { installed ->
                    if (!installed) Log.w(TAG, "Failed to replace target model $fileName")
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed installing model $fileName: ${t.message}")
            false
        } finally {
            tmp.delete()
        }
    }

    private fun ensureModelExtracted(context: Context, moduleApkPath: String, modelInfo: ModelInfo): File {
        val fileName = modelInfo.fileName
        require(org.francasio.sing.provider.SettingsValidation.isModelFileName(fileName)) { "Invalid model filename" }
        val targetFile = File(context.cacheDir, fileName)
        val catalogInfo = AVAILABLE_MODELS.firstOrNull { it.id == modelInfo.id && it.fileName == fileName }
            ?: AVAILABLE_MODELS.firstOrNull { it.fileName == fileName }
            ?: dynamicModels[modelInfo.id]
        val expectedSha256 = modelInfo.sha256 ?: catalogInfo?.sha256
        val expectedDownloadUrl = modelInfo.downloadUrl ?: catalogInfo?.downloadUrl

        // 0. Check directly in module downloaded models dir or standard shared paths
        val directCandidates = getCandidateModelFiles(context, fileName)
        for (f in directCandidates) {
            try {
                if (f.exists() && f.canRead() && f.length() > MIN_MODEL_BYTES) {
                    // Skip the cache copy itself so provider/APK freshness checks
                    // can refresh it when the source changed.
                    if (f.absolutePath == targetFile.absolutePath) continue
                    val targetFresh = targetFile.exists() &&
                        targetFile.length() == f.length() &&
                        targetFile.lastModified() >= f.lastModified() &&
                        DownloadIntegrity.verifySha256(targetFile, expectedSha256)
                    if (targetFresh) {
                        return targetFile
                    }
                    Log.i(TAG, "Copying model $fileName directly from ${f.absolutePath} to ${targetFile.absolutePath}...")
                    if (installModelStream(f.inputStream(), targetFile, fileName, f.length(), expectedSha256)) {
                        return targetFile
                    }
                }
            } catch (_: Throwable) {}
        }

        // 1. Check ContentProvider (models downloaded via module app)
        try {
            val contentUri = Uri.parse("content://org.francasio.sing.provider/models/$fileName")
            context.contentResolver.openFileDescriptor(contentUri, "r")?.use { pfd ->
                val statSize = pfd.statSize
                if (statSize > MIN_MODEL_BYTES) {
                    val sourceMtime = try {
                        android.system.Os.fstat(pfd.fileDescriptor).st_mtime * 1000L
                    } catch (_: Throwable) {
                        0L
                    }
                    val targetFresh = targetFile.exists() &&
                        targetFile.length() == statSize &&
                        (sourceMtime <= 0L || targetFile.lastModified() >= sourceMtime) &&
                        DownloadIntegrity.verifySha256(targetFile, expectedSha256)
                    if (targetFresh) {
                        return targetFile
                    }
                    Log.i(TAG, "Streaming downloaded model $fileName (${statSize / 1024 / 1024} MB) from SingSettingsProvider...")
                    if (installModelStream(FileInputStream(pfd.fileDescriptor), targetFile, fileName, statSize, expectedSha256)) {
                        Log.i(TAG, "Successfully extracted model from provider to ${targetFile.absolutePath}")
                        return targetFile
                    }
                }
            }
        } catch (t: Throwable) {
            Log.d(TAG, "Model $fileName not provided by the module app (${t.message}) - checking APK assets next")
        }

        val candidatePaths = mutableListOf<String>()
        if (moduleApkPath.isNotEmpty()) candidatePaths.add(moduleApkPath)
        val resolved = SingSettings.resolvedModulePath
        if (!resolved.isNullOrEmpty() && resolved != moduleApkPath) candidatePaths.add(resolved)
        candidatePaths.add(File(context.cacheDir, "lspatch_embedded_sing.apk").absolutePath)
        val lspatchDir = File(context.cacheDir, "lspatch/org.francasio.sing")
        if (lspatchDir.exists() && lspatchDir.isDirectory) {
            lspatchDir.listFiles { f -> f.extension == "apk" }?.forEach { apk ->
                if (!candidatePaths.contains(apk.absolutePath)) candidatePaths.add(apk.absolutePath)
            }
        }
        try {
            val pmApk = context.packageManager.getApplicationInfo("org.francasio.sing", 0).sourceDir
            if (!pmApk.isNullOrEmpty() && !candidatePaths.contains(pmApk)) candidatePaths.add(pmApk)
        } catch (_: Throwable) {}

        val assetPath = "assets/$fileName"
        for (path in candidatePaths) {
            val apkFile = File(path)
            if (apkFile.exists() && apkFile.canRead()) {
                try {
                    ZipFile(apkFile).use { zip ->
                        val entry = zip.getEntry(assetPath) ?: zip.getEntry(fileName)
                        if (entry != null) {
                            if (targetFile.exists() && targetFile.length() == entry.size &&
                                targetFile.lastModified() >= apkFile.lastModified() &&
                                DownloadIntegrity.verifySha256(targetFile, expectedSha256)) {
                                return targetFile
                            }

                            Log.i(TAG, "Extracting model $fileName (${entry.size} bytes) from: ${apkFile.absolutePath}")
                            if (installModelStream(zip.getInputStream(entry), targetFile, fileName, entry.size, expectedSha256)) {
                                Log.i(TAG, "Extracted model (${targetFile.length() / 1024 / 1024} MB) to ${targetFile.absolutePath}")
                                return targetFile
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed extracting $fileName from ${apkFile.absolutePath}: ${t.message}")
                }
            }
        }

        // Fallback: check assets directly
        val hostApkMtime = try {
            File(context.applicationInfo.sourceDir).lastModified()
        } catch (_: Throwable) {
            0L
        }
        val assetNames = listOf(fileName, "assets/$fileName")
        for (name in assetNames) {
            try {
                if (targetFile.exists() && targetFile.length() > MIN_MODEL_BYTES &&
                    hostApkMtime > 0L && targetFile.lastModified() >= hostApkMtime &&
                    DownloadIntegrity.verifySha256(targetFile, expectedSha256)) {
                    return targetFile
                }
                if (installModelStream(context.assets.open(name), targetFile, fileName, null, expectedSha256)) {
                    Log.i(TAG, "Extracted model from assets/$name (${targetFile.length() / 1024 / 1024} MB)")
                    return targetFile
                }
            } catch (_: Throwable) {}
        }

        if (targetFile.exists() && targetFile.length() > MIN_MODEL_BYTES &&
            DownloadIntegrity.verifySha256(targetFile, expectedSha256)) {
            return targetFile
        }

        // 4. Final Fallback: Download model directly to cacheDir via HTTP if missing
        val candidateUrls = getModelDownloadUrls(context, fileName, expectedDownloadUrl)
        Log.i(TAG, "Model $fileName not yet in cache. Downloading directly to ${targetFile.absolutePath} from: $candidateUrls")
        val tmp = try {
            AtomicFiles.tempFile(context.cacheDir, "$fileName-", ".tmp")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not create temp file for direct model download $fileName: ${t.message}")
            null
        }
        if (tmp != null) {
            try {
                val result = try {
                    DownloadHttp.downloadFromCandidates(
                        urls = candidateUrls,
                        dest = tmp,
                        options = DownloadHttp.Options(
                            connectTimeoutMs = 4000,
                            readTimeoutMs = 20000,
                            rejectInsecureRedirects = !SingSettings.isDebug(context),
                            minBytes = MIN_MODEL_BYTES,
                            expectedSha256 = expectedSha256
                        ),
                        onAttemptFailed = { urlStr, t ->
                            Log.w(TAG, "Direct download attempt failed for $urlStr: ${t.message}")
                        }
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Direct download failed for $fileName: ${t.message}")
                    null
                }
                if (result != null && AtomicFiles.replace(tmp, targetFile)) {
                    Log.i(TAG, "Successfully downloaded model $fileName (${targetFile.length() / 1024 / 1024} MB) to cacheDir")
                    return targetFile
                }
            } finally {
                tmp.delete()
            }
        }

        if (targetFile.exists() && targetFile.length() > MIN_MODEL_BYTES &&
            DownloadIntegrity.verifySha256(targetFile, expectedSha256)) {
            return targetFile
        }

        error("Model $fileName not found in $moduleApkPath, provider, or network")
    }

    val threadCount: Int
        get() = if (currentThreadCount > 0) currentThreadCount else defaultThreadCount

    @Volatile
    var activeProviderName: String = "Unknown"
        private set
    @Volatile
    var activeProviderShort: String = "Unknown"
        private set

    @Volatile
    private var nativeLibsLoaded = false

    fun ensureNativeLibrariesLoaded(context: Context, moduleApkPath: String = "") {
        if (nativeLibsLoaded) return
        synchronized(nativeLibsLock) {
            if (nativeLibsLoaded) return

            // Load local sing_dsp native audio processing library
            try {
                System.loadLibrary("sing_dsp")
                Log.i(TAG, "Successfully loaded libsing_dsp.so")
            } catch (t: Throwable) {
                Log.w(TAG, "Direct load of sing_dsp failed: ${t.message}")
            }

            nativeLibsLoaded = true
        }
    }
}
