package org.francasio.sing.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.francasio.sing.provider.SingSettings
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** Owns creation and startup wiring for the audio processor inside Apple Music. */
class AudioProcessorBridge(
    private val resolveModuleApkPath: (Context) -> String?,
    private val resolveManagerInfo: () -> String?,
    private val onManagerInfoResolved: (String?) -> Unit,
    private val onEngineReady: () -> Unit,
    private val onEngineFailed: () -> Unit = {},
    private val onSettingsChanged: () -> Unit,
    private val onPitchSyncRequired: (Long) -> Unit = {},
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    @Volatile
    var processor: SingAudioProcessor? = null
        private set

    @Volatile
    private var closed = false
    private val lifecycleLock = Any()

    private val initExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            runnable.run()
        }, "AppleSing_XposedInit").apply { isDaemon = true }
    }

    fun initializeWhenIdle(context: Context, mainHandler: Handler) {
        if (closed) return
        val appContext = context.applicationContext ?: context
        loadCachedUiSettings(appContext)

        val initAction = Runnable {
            if (closed) return@Runnable
            try {
                initExecutor.execute { initialize(appContext) }
            } catch (_: RejectedExecutionException) {
            }
        }
        var executed = false
        val safeRunner = Runnable {
            if (closed) return@Runnable
            if (!executed) {
                executed = true
                initAction.run()
            }
        }
        try {
            Looper.getMainLooper().queue.addIdleHandler {
                safeRunner.run()
                false
            }
            mainHandler.postDelayed(safeRunner, 1500L)
        } catch (_: Throwable) {
            safeRunner.run()
        }
    }

    /**
     * Stops the initialization executor and releases the processor. Safe to call
     * multiple times; intended for the module/host lifecycle teardown in SingXposedEntry.
     */
    fun shutdown() {
        val toRelease: SingAudioProcessor?
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
            initExecutor.shutdownNow()
            toRelease = processor
            processor = null
            toRelease?.onEngineReadyListener = null
            toRelease?.onEngineFailedListener = null
        }
        try {
            toRelease?.release()
        } catch (_: Throwable) {
        }
    }

    private fun initialize(appContext: Context) {
        if (closed) return
        try {
            val path = resolveModuleApkPath(appContext)
            val manager = resolveManagerInfo()
            onManagerInfoResolved(manager)
            SingSettings.sendHeartbeat(appContext, manager)

            if (path == null) {
                logError("Failed to resolve module APK path", null)
                if (!closed) onEngineFailed()
                return
            }

            SingSettings.resolvedModulePath = path
            try {
                appContext.getSharedPreferences("apple_sing_cache", Context.MODE_PRIVATE)
                    .edit()
                    .putString("resolved_module_apk_path", path)
                    .apply()
            } catch (_: Throwable) {}

            val newProcessor = SingAudioProcessor(
                context = appContext,
                moduleApkPath = path,
                managerInfo = manager,
                onSettingsChanged = onSettingsChanged,
                onPitchSyncRequired = onPitchSyncRequired
            )
            // Publish before wiring callbacks so a fast background readiness/
            // failure notification always sees the live processor.
            val rejected = synchronized(lifecycleLock) {
                if (closed) {
                    true
                } else {
                    processor = newProcessor
                    newProcessor.onEngineReadyListener = onEngineReady
                    newProcessor.onEngineFailedListener = onEngineFailed
                    false
                }
            }
            if (rejected) {
                newProcessor.release()
                return
            }
            if (!closed) {
                if (newProcessor.isEngineReady) onEngineReady()
                else if (newProcessor.isEngineFailed) onEngineFailed()
            }
            logInfo("SingAudioProcessor initialized in background from $path (manager=$manager)")
        } catch (t: Throwable) {
            logError("Failed to initialize SingAudioProcessor", t)
            if (!closed) onEngineFailed()
        }
    }

    private fun loadCachedUiSettings(context: Context) {
        try {
            SingSettings.loadCached(context)
        } catch (_: Throwable) {}
    }
}
