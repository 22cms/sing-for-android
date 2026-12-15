package org.francasio.sing.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.francasio.sing.provider.SingSettings

object ModelDownloader {
    private const val TAG = "AppleSing_Downloader"

    sealed class DownloadState {
        object Idle : DownloadState()
        data class Downloading(val progress: Float, val downloadedBytes: Long, val totalBytes: Long) : DownloadState()
        object Completed : DownloadState()
        data class Error(val message: String) : DownloadState()
    }

    val downloadStates = mutableStateMapOf<String, DownloadState>()

    private val executor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadLock = Any()
    private val activeJobs = ConcurrentHashMap<String, AtomicBoolean>()
    private val jobGenerations = ConcurrentHashMap<String, Long>()
    private val nextJobGeneration = AtomicLong(0L)
    private val probeScheduled = ConcurrentHashMap.newKeySet<String>()

    /**
     * Compose snapshot state must only be written from the main thread. State
     * transitions also carry the job generation so cancelled/deleted workers
     * cannot overwrite a newer state.
     */
    private fun publishState(modelId: String, state: DownloadState, expectedGeneration: Long? = null) {
        val apply = Runnable {
            if (expectedGeneration != null && jobGenerations[modelId] != expectedGeneration) {
                return@Runnable
            }
            downloadStates[modelId] = state
        }
        val mainLooper = Looper.getMainLooper()
        if (Looper.myLooper() == mainLooper) apply.run() else mainHandler.post(apply)
    }

    fun getModelsDir(context: Context): File {
        val dir = File(context.filesDir, "models")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getDownloadedModelFile(context: Context, fileName: String): File? {
        // Only copies this process can actually READ count as "downloaded".
        val candidates = ModelLoader.getCandidateModelFiles(context, fileName)
        for (candidate in candidates) {
            if (candidate.exists() && candidate.canRead() && candidate.length() > ModelLoader.MIN_MODEL_BYTES) {
                return candidate
            }
        }
        return null
    }

    fun hasAnyModelDownloaded(context: Context): Boolean {
        val appContext = context.applicationContext ?: context
        try {
            for (m in ModelLoader.AVAILABLE_MODELS) {
                if (isModelDownloaded(appContext, m)) {
                    return true
                }
            }
        } catch (_: Throwable) {}

        getModelsDir(appContext)
        for (dir in ModelLoader.getModelDirectories(appContext)) {
            try {
                if (dir.exists() && dir.isDirectory) {
                    val files = dir.listFiles()
                    if (files != null) {
                        for (f in files) {
                            if (ModelStoragePaths.isSupportedModelArtifact(f, ModelLoader.MIN_MODEL_BYTES)) {
                                return true
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return false
    }

    fun isModelDownloaded(context: Context, model: ModelLoader.ModelInfo): Boolean {
        if (getDownloadedModelFile(context, model.fileName) != null) {
            return true
        }
        // Only check assets for native Vi-NNet models
        if (model.engine.equals(SingSettings.ENGINE_NATIVE, ignoreCase = true) || model.id.startsWith("apple_sing")) {
            return try {
                context.assets.open(model.fileName).use { true }
            } catch (_: Throwable) {
                false
            }
        }
        return false
    }

    fun getDownloadState(context: Context, model: ModelLoader.ModelInfo): DownloadState {
        val state = downloadStates[model.id]
        if (state != null) return state
        // Do not touch snapshot state or perform file I/O during composition.
        // Probe once in the background; prewarmDownloadStates normally fills it first.
        if (probeScheduled.add(model.id)) {
            val appContext = context.applicationContext ?: context
            executor.execute {
                val isDown = runCatching { isModelDownloaded(appContext, model) }.getOrDefault(false)
                mainHandler.post {
                    probeScheduled.remove(model.id)
                    if (!downloadStates.containsKey(model.id)) {
                        downloadStates[model.id] = if (isDown) DownloadState.Completed else DownloadState.Idle
                    }
                }
            }
        }
        return DownloadState.Idle
    }

    fun prewarmDownloadStates(context: Context, models: List<ModelLoader.ModelInfo>) {
        val appContext = context.applicationContext ?: context
        val pending = models.filter { probeScheduled.add(it.id) }
        if (pending.isEmpty()) return
        executor.execute {
            try {
                for (m in pending) {
                    val isDown = runCatching { isModelDownloaded(appContext, m) }.getOrDefault(false)
                    mainHandler.post {
                        probeScheduled.remove(m.id)
                        if (!downloadStates.containsKey(m.id)) {
                            downloadStates[m.id] = if (isDown) DownloadState.Completed else DownloadState.Idle
                        }
                    }
                }
            } catch (_: Throwable) {
                pending.forEach { probeScheduled.remove(it.id) }
            }
        }
    }

    fun deleteModel(context: Context, model: ModelLoader.ModelInfo): Boolean {
        val deleteGeneration: Long
        synchronized(downloadLock) {
            activeJobs.remove(model.id)?.set(true)
            // A newer generation invalidates any queued state posts from the
            // cancelled worker so they cannot resurrect the deleted model.
            deleteGeneration = nextJobGeneration.incrementAndGet()
            jobGenerations[model.id] = deleteGeneration
        }
        val modelsDir = getModelsDir(context)
        val candidates = ModelLoader.getCandidateModelFiles(context, model.fileName).toMutableList()
        for (dir in listOf(modelsDir, context.cacheDir)) {
            try {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile &&
                        (f.name.startsWith("${model.fileName}-") || f.name == "${model.fileName}.tmp") &&
                        f.name.endsWith(".tmp")
                    ) {
                        candidates.add(f)
                    }
                }
            } catch (_: Throwable) {}
        }
        var deletedAny = false
        for (f in candidates.distinctBy { it.absolutePath }) {
            if (!f.exists()) continue
            val ok = try { f.delete() } catch (_: Throwable) { false }
            if (ok) deletedAny = true
            Log.i(TAG, "Delete ${f.absolutePath}: $ok")
        }
        if (SingSettings.selectedModelId == model.id) {
            ModelLoader.clearSelectedModel(context)
            ModelLoader.invalidateBackend()
        }
        // If a copy is still readable somewhere, keep reporting it as installed
        // instead of lying until the next process restart.
        val stillAvailable = getDownloadedModelFile(context, model.fileName) != null
        publishState(
            model.id,
            if (stillAvailable) DownloadState.Completed else DownloadState.Idle,
            deleteGeneration
        )
        Log.i(TAG, "Deleted model ${model.fileName}: deleted=$deletedAny, stillAvailable=$stillAvailable")
        SingSettings.invalidateDownloadedModelsCache()
        SingSettings.broadcastSettings(context)
        return !stillAvailable
    }

    fun startDownload(
        context: Context,
        model: ModelLoader.ModelInfo,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val cancel = AtomicBoolean(false)
        val generation: Long
        synchronized(downloadLock) {
            if (activeJobs.containsKey(model.id)) {
                Log.w(TAG, "Download already in progress for ${model.id}")
                return
            }
            generation = nextJobGeneration.incrementAndGet()
            jobGenerations[model.id] = generation
            activeJobs[model.id] = cancel
        }
        publishState(model.id, DownloadState.Downloading(0f, 0L, 0L), generation)

        val latestCatalogInfo = ModelLoader.findCatalogModel(model.id)
        val latestChecksum = latestCatalogInfo
            ?.takeIf { it.fileName == model.fileName }
            ?.sha256
        val expectedSha256 = latestChecksum ?: model.sha256
        val candidateUrls = ModelLoader.getModelDownloadUrls(appContext, model.fileName, model.downloadUrl)
        Log.i(TAG, "Starting download for ${model.id}, candidate URLs: $candidateUrls")

        fun isCurrentJob(): Boolean = jobGenerations[model.id] == generation

        fun postState(state: DownloadState) {
            publishState(model.id, state, generation)
        }

        executor.execute {
            try {
                if (cancel.get()) throw CancellationException("Download cancelled")
                // If this is an ONNX model, make sure the ONNX Runtime (and, on
                // supported Snapdragon SoCs, the QNN accelerator) native libraries
                // are present first. They are downloaded on demand from Maven Central.
                if (model.engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true)) {
                    postState(DownloadState.Downloading(0f, 0L, 0L))
                    val ok = NativeLibDownloader.ensureOnnxRuntime(appContext) { _, p ->
                        mainHandler.post {
                            if (isCurrentJob() && activeJobs[model.id] === cancel) {
                                downloadStates[model.id] = DownloadState.Downloading(
                                    (p * 0.3f).coerceIn(0f, 0.3f), 0L, 0L
                                )
                            }
                        }
                    }
                    if (!ok) {
                        postState(DownloadState.Error("Failed to download ONNX/QNN runtime libraries"))
                        return@execute
                    }
                    if (cancel.get()) throw CancellationException("Download cancelled")
                }

                val modelsDir = getModelsDir(appContext)
                val finalFile = File(modelsDir, model.fileName)
                val tmpFile = try {
                    AtomicFiles.tempFile(modelsDir, "${model.fileName}-", ".tmp")
                } catch (t: Throwable) {
                    Log.e(TAG, "Could not create download temp file for ${model.id}: ${t.message}", t)
                    postState(DownloadState.Error(t.message ?: "Download failed"))
                    return@execute
                }

                try {
                    if (cancel.get()) throw CancellationException("Download cancelled")
                    DownloadHttp.downloadFromCandidates(
                        urls = candidateUrls,
                        dest = tmpFile,
                        options = DownloadHttp.Options(
                            connectTimeoutMs = 4000,
                            readTimeoutMs = 30000,
                            maxRedirects = 6,
                            rejectInsecureRedirects = !SingSettings.isDebug(appContext),
                            minBytes = ModelLoader.MIN_MODEL_BYTES,
                            expectedSha256 = expectedSha256,
                            progressIntervalMs = 100L
                        ),
                        isCancelled = { cancel.get() },
                        onProgress = { downloadedBytes, totalBytes ->
                            val baseProgress = if (totalBytes > 0L) {
                                downloadedBytes.toFloat() / totalBytes
                            } else {
                                0f
                            }
                            val progress = if (model.engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true)) {
                                0.3f + baseProgress * 0.7f
                            } else {
                                baseProgress
                            }
                            mainHandler.post {
                                if (isCurrentJob() && activeJobs[model.id] === cancel) {
                                    downloadStates[model.id] = DownloadState.Downloading(
                                        progress, downloadedBytes, totalBytes
                                    )
                                }
                            }
                        },
                        onAttemptFailed = { initialUrl, t ->
                            Log.w(TAG, "Failed download attempt from $initialUrl for ${model.id}: ${t.message}")
                        }
                    )
                    if (cancel.get()) throw CancellationException("Download cancelled")
                    // Re-check cancellation and install under the lock so deleteModel
                    // cannot observe a half-cancelled/newer job race on finalFile.
                    synchronized(downloadLock) {
                        if (cancel.get()) throw CancellationException("Download cancelled")
                        if (!AtomicFiles.replace(tmpFile, finalFile)) {
                            throw IllegalStateException("Failed to move temporary file to final destination")
                        }
                    }

                    try {
                        appContext.filesDir.setReadable(true, false)
                        appContext.filesDir.setExecutable(true, false)
                        modelsDir.setReadable(true, false)
                        modelsDir.setExecutable(true, false)
                        finalFile.setReadable(true, false)
                    } catch (_: Throwable) {}
                    Log.i(TAG, "Download completed successfully: ${finalFile.absolutePath} (${finalFile.length()} bytes)")

                    mainHandler.post {
                        if (isCurrentJob()) {
                            downloadStates[model.id] = DownloadState.Completed
                            SingSettings.invalidateDownloadedModelsCache()
                            SingSettings.broadcastSettings(appContext)
                            onComplete?.invoke()
                        }
                    }

                } catch (t: Throwable) {
                    if (t is CancellationException || cancel.get()) {
                        Log.i(TAG, "Download cancelled for ${model.id}")
                        postState(DownloadState.Idle)
                    } else {
                        Log.e(TAG, "Download failed for ${model.id}: ${t.message}", t)
                        postState(DownloadState.Error(t.message ?: "Download failed"))
                    }
                } finally {
                    tmpFile.delete()
                }
            } finally {
                activeJobs.remove(model.id, cancel)
            }
        }
    }
}
