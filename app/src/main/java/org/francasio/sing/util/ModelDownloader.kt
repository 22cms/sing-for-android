package org.francasio.sing.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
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
    private const val MIN_MODEL_BYTES = 1024L * 1024L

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
            if (candidate.exists() && candidate.canRead() && candidate.length() > 1024 * 1024) {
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

        val modelsDir = getModelsDir(appContext)
        val dirs = mutableListOf(
            modelsDir,
            File(appContext.filesDir, "models"),
            File("/data/user/0/org.francasio.sing/files/models"),
            File("/data/data/org.francasio.sing/files/models")
        )
        val hasStoragePerm = try {
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                appContext.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }
        if (hasStoragePerm) {
            dirs.add(File("/sdcard/Download/sing_models"))
            dirs.add(File("/storage/emulated/0/Download/sing_models"))
        }

        for (dir in dirs) {
            try {
                if (dir.exists() && dir.isDirectory) {
                    val files = dir.listFiles()
                    if (files != null) {
                        for (f in files) {
                            if (f.isFile && f.canRead() && f.length() > 1024 * 1024) {
                                val name = f.name.lowercase()
                                if (name.endsWith(".onnx") || name.endsWith(".mnn") || name.endsWith(".bin") || name.endsWith(".vinet")) {
                                    return true
                                }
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
        val isDown = isModelDownloaded(context, model)
        val computed = if (isDown) DownloadState.Completed else DownloadState.Idle
        downloadStates[model.id] = computed
        return computed
    }

    fun prewarmDownloadStates(context: Context, models: List<ModelLoader.ModelInfo>) {
        val appContext = context.applicationContext ?: context
        executor.execute {
            for (m in models) {
                val isDown = isModelDownloaded(appContext, m)
                mainHandler.post {
                    if (!downloadStates.containsKey(m.id)) {
                        downloadStates[m.id] = if (isDown) DownloadState.Completed else DownloadState.Idle
                    }
                }
            }
        }
    }

    fun deleteModel(context: Context, model: ModelLoader.ModelInfo): Boolean {
        val modelsDir = getModelsDir(context)
        val candidates = mutableListOf(
            File(modelsDir, model.fileName),
            File(modelsDir, "${model.fileName}.tmp"),
            File(context.cacheDir, model.fileName),
            File(context.cacheDir, "${model.fileName}.tmp")
        )
        val hasStoragePerm = try {
            android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R ||
                context.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) { false }
        if (hasStoragePerm) {
            candidates.add(File("/sdcard/Download/sing_models", model.fileName))
            candidates.add(File("/storage/emulated/0/Download/sing_models", model.fileName))
        }
        var deletedAny = false
        for (f in candidates) {
            if (!f.exists()) continue
            val ok = f.delete()
            if (ok) deletedAny = true
            Log.i(TAG, "Delete ${f.absolutePath}: $ok")
        }
        // If a copy is still readable somewhere, keep reporting it as installed
        // instead of lying until the next process restart.
        val stillAvailable = getDownloadedModelFile(context, model.fileName) != null
        downloadStates[model.id] = if (stillAvailable) DownloadState.Completed else DownloadState.Idle
        Log.i(TAG, "Deleted model ${model.fileName}: deleted=$deletedAny, stillAvailable=$stillAvailable")
        SingSettings.broadcastSettings(context)
        return !stillAvailable
    }

    fun startDownload(
        context: Context,
        model: ModelLoader.ModelInfo,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        synchronized(downloadLock) {
            if (downloadStates[model.id] is DownloadState.Downloading) {
                Log.w(TAG, "Download already in progress for ${model.id}")
                return
            }
            downloadStates[model.id] = DownloadState.Downloading(0f, 0L, 0L)
        }
        val candidateUrls = ModelLoader.getModelDownloadUrls(appContext, model.fileName, model.downloadUrl)
        Log.i(TAG, "Starting download for ${model.id}, candidate URLs: $candidateUrls")

        executor.execute {
            // If this is an ONNX model, make sure the ONNX Runtime (and, on
            // supported Snapdragon SoCs, the QNN accelerator) native libraries
            // are present first. They are downloaded on demand from Maven Central.
            if (model.engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true)) {
                mainHandler.post {
                    downloadStates[model.id] = DownloadState.Downloading(0f, 0L, 0L)
                }
                val ok = NativeLibDownloader.ensureOnnxRuntime(appContext) { label, p ->
                    mainHandler.post {
                        downloadStates[model.id] = DownloadState.Downloading((p * 0.3f).coerceIn(0f, 0.3f), 0L, 0L)
                    }
                }
                if (!ok) {
                    mainHandler.post {
                        downloadStates[model.id] = DownloadState.Error("Failed to download ONNX/QNN runtime libraries")
                    }
                    return@execute
                }
            }

            val modelsDir = getModelsDir(appContext)
            val finalFile = File(modelsDir, model.fileName)
            val tmpFile = try {
                AtomicFiles.tempFile(modelsDir, "${model.fileName}-", ".tmp")
            } catch (t: Throwable) {
                Log.e(TAG, "Could not create download temp file for ${model.id}: ${t.message}", t)
                mainHandler.post {
                    downloadStates[model.id] = DownloadState.Error(t.message ?: "Download failed")
                }
                return@execute
            }

            var connection: HttpURLConnection? = null
            var lastError: Throwable? = null

            for (initialUrl in candidateUrls) {
                var currentUrl = initialUrl
                var redirects = 0
                val maxRedirects = 6
                try {
                    while (redirects < maxRedirects) {
                        val url = URL(currentUrl)
                        val conn = (url.openConnection() as HttpURLConnection).apply {
                            connectTimeout = 4000
                            readTimeout = 30000
                            instanceFollowRedirects = true
                            setRequestProperty("User-Agent", "AppleMusicSing-Android")
                        }

                        val code = conn.responseCode
                        if (code in 300..399) {
                            val newLocation = conn.getHeaderField("Location")
                                ?: throw IllegalStateException("Redirected with no Location header")
                            currentUrl = if (newLocation.startsWith("http://") || newLocation.startsWith("https://")) {
                                newLocation
                            } else {
                                URL(URL(currentUrl), newLocation).toString()
                            }
                            conn.disconnect()
                            redirects++
                            Log.i(TAG, "Following redirect ($code) -> $currentUrl")
                        } else if (code in 200..299) {
                            connection = conn
                            break
                        } else {
                            conn.disconnect()
                            throw IllegalStateException("HTTP error $code: ${conn.responseMessage}")
                        }
                    }
                    if (connection != null) {
                        Log.i(TAG, "Successfully connected to $currentUrl for ${model.id}")
                        break
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Failed connection to $initialUrl for ${model.id}: ${t.message}")
                    lastError = t
                    connection?.disconnect()
                    connection = null
                }
            }

            try {
                val conn = connection ?: throw IllegalStateException(lastError?.message ?: "Could not connect to any download server")
                val totalBytes = conn.contentLengthLong
                var downloadedBytes = 0L

                if (tmpFile.exists()) tmpFile.delete()
                conn.inputStream.use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var bytesRead: Int
                        var lastProgressUpdate = 0L

                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead

                            val now = System.currentTimeMillis()
                            if (now - lastProgressUpdate > 100 || (totalBytes > 0 && downloadedBytes == totalBytes)) {
                                lastProgressUpdate = now
                                val baseProgress = if (totalBytes > 0) downloadedBytes.toFloat() / totalBytes else 0f
                                val progress = if (model.engine.equals(SingSettings.ENGINE_ONNX, ignoreCase = true)) {
                                    0.3f + baseProgress * 0.7f
                                } else {
                                    baseProgress
                                }
                                mainHandler.post {
                                    downloadStates[model.id] = DownloadState.Downloading(progress, downloadedBytes, totalBytes)
                                }
                            }
                        }
                        output.flush()
                        try { output.fd.sync() } catch (_: Throwable) {}
                    }
                }

                if (totalBytes > 0 && downloadedBytes != totalBytes) {
                    throw IllegalStateException("Incomplete download: $downloadedBytes of $totalBytes bytes")
                }
                if (downloadedBytes < MIN_MODEL_BYTES) {
                    throw IllegalStateException("Downloaded model is too small ($downloadedBytes bytes)")
                }
                if (!AtomicFiles.replace(tmpFile, finalFile)) {
                    throw IllegalStateException("Failed to move temporary file to final destination")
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
                    downloadStates[model.id] = DownloadState.Completed
                    SingSettings.broadcastSettings(appContext)
                    onComplete?.invoke()
                }

            } catch (t: Throwable) {
                Log.e(TAG, "Download failed for ${model.id}: ${t.message}", t)
                mainHandler.post {
                    downloadStates[model.id] = DownloadState.Error(t.message ?: "Download failed")
                }
            } finally {
                connection?.disconnect()
                tmpFile.delete()
            }
        }
    }
}

