package org.francasio.sing.update

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.view.ViewGroup
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.francasio.sing.R
import org.francasio.sing.provider.ENGINE_DEBUGGABLE
import org.francasio.sing.provider.ENGINE_VERSION
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.HostComposeOverlay
import org.francasio.sing.ui.ReleaseHighlightsSheet
import org.francasio.sing.ui.ReleaseSheetMode
import org.francasio.sing.ui.theme.AppleMusicSingTheme
import org.francasio.sing.util.ModuleResources
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shows the same update sheet used by the Sing app inside Apple Music.
 *
 * The sheet is injected the same way the pitch buttons are: an ordinary view is
 * added programmatically to the host, and the Compose tree is only used to draw
 * the card. The host app is never inspected or modified.
 */
class UpdatePopupInjector(
    private val mainHandler: Handler,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) : Application.ActivityLifecycleCallbacks {

    companion object {
        private const val TARGET_PACKAGE = "com.apple.android.music"
    }

    private val installed = AtomicBoolean(false)
    private val checkStarted = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppleSing_UpdateCheck").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var resumedActivity: WeakReference<Activity>? = null
    @Volatile
    private var pendingUpdate: UpdateInfo? = null
    @Volatile
    private var debugMode = false

    private var hostActivity: WeakReference<Activity>? = null
    private val overlay = HostComposeOverlay()

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        appContext = app
        (app as? Application)?.registerActivityLifecycleCallbacks(this)
        logInfo("Update popup injector installed")
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) = Unit

    override fun onActivityResumed(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        resumedActivity = WeakReference(activity)

        // If the check already found an update while the app was not resumed,
        // show it now.
        pendingUpdate?.let { update ->
            if (show(activity, update)) pendingUpdate = null
            return
        }

        if (!checkStarted.compareAndSet(false, true)) return
        val app = appContext ?: activity.applicationContext ?: return

        worker.execute {
            try {
                // At process start the module provider can still be cold, and the
                // host then falls back to cached settings. Give it a moment so the
                // debug flag is read from the actual module setting.
                var synced = false
                for (attempt in 0 until 10) {
                    synced = runCatching {
                        SingSettings.syncSettingsFromProviderDirect(app)
                    }.getOrDefault(false)
                    if (synced) break
                    if (attempt < 9) Thread.sleep(400L)
                }
                if (!synced) logInfo("Settings provider unreachable; using cached settings")
                val debug = ENGINE_DEBUGGABLE || SingSettings.isDebug(app)
                debugMode = debug
                val update = UpdateChecker.check(app, ENGINE_VERSION, forceDebug = debug)
                if (update == null) {
                    logInfo("Update check finished: no update available")
                    return@execute
                }
                logInfo("Update check finished: ${update.currentVersion} -> ${update.availableVersion} (debug=$debug)")
                mainHandler.post {
                    val current = resumedActivity?.get()
                    if (current != null && !current.isFinishing && !current.isDestroyed &&
                        show(current, update)
                    ) {
                        pendingUpdate = null
                    } else {
                        pendingUpdate = update
                    }
                }
            } catch (t: Throwable) {
                logError("Update check failed", t)
            } finally {
                worker.shutdown()
            }
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        if (hostActivity?.get() === activity) {
            removeInjectedView()
        }
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
        }
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) = Unit

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private fun show(activity: Activity, update: UpdateInfo): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (overlay.isMounted()) return true

        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val moduleResources = ModuleResources.get(activity)
        if (moduleResources == null) {
            logError("Could not load module resources; update popup not shown", null)
            return false
        }

        val headingRes = ModuleResources
            .getIdentifier(moduleResources, "update_available_heading_sing", "string")
            .takeIf { it != 0 }
            ?: R.string.update_available_heading_sing

        overlay.mount(activity, decor, moduleResources) {
            AppleMusicSingTheme(
                darkTheme = true,
                dynamicColor = false
            ) {
                var visible by remember { mutableStateOf(true) }
                if (visible) {
                    ReleaseHighlightsSheet(
                        mode = ReleaseSheetMode.UpdateAvailable(update),
                        updateHeadingRes = headingRes,
                        onDismiss = {
                            visible = false
                            dismiss(defer = true, update = update)
                        },
                        onPrimaryAction = {
                            visible = false
                            dismiss(defer = false, update = update)
                            openRelease(activity, update.releaseUrl)
                        },
                        onSecondaryAction = {
                            visible = false
                            dismiss(defer = true, update = update)
                        }
                    )
                }
            }
        }

        // The card itself is drawn by ModalBottomSheet in its own dialog window.
        // A tiny host view is enough to keep the composition alive without
        // covering or intercepting touches on Apple Music.
        hostActivity = WeakReference(activity)
        logInfo("Showing update popup inside Apple Music")
        return true
    }

    private fun dismiss(defer: Boolean, update: UpdateInfo) {
        if (defer) {
            val app = appContext
            if (app != null) {
                runCatching { UpdateChecker.defer(app, update.tagName, forceDebug = debugMode) }
            }
        }
        mainHandler.post { removeInjectedView() }
    }

    private fun removeInjectedView() {
        overlay.unmount()
        hostActivity = null
    }

    private fun openRelease(activity: Activity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            logError("Could not open release page: ${t.message}", t)
        }
    }

}
