package org.francasio.sing.update

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.AssetManager
import android.content.res.Resources
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import org.francasio.sing.R
import org.francasio.sing.provider.ENGINE_DEBUGGABLE
import org.francasio.sing.provider.ENGINE_VERSION
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.ReleaseHighlightsSheet
import org.francasio.sing.ui.ReleaseSheetMode
import org.francasio.sing.ui.theme.AppleMusicSingTheme
import java.io.File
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
    private val moduleApkPath: () -> String?,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) : Application.ActivityLifecycleCallbacks {

    companion object {
        private const val TARGET_PACKAGE = "com.apple.android.music"
        private const val MODULE_PACKAGE = "org.francasio.sing"
    }

    private val installed = AtomicBoolean(false)
    private val checkStarted = AtomicBoolean(false)
    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppleSing_UpdateCheck").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var resumedActivity: WeakReference<Activity>? = null
    private var pendingUpdate: UpdateInfo? = null
    @Volatile
    private var debugMode = false

    private var hostActivity: WeakReference<Activity>? = null
    private var composeView: WeakReference<ComposeView>? = null
    private var injectedOwner: HostLifecycleOwner? = null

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
        if (composeView?.get() != null) return true

        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val moduleResources = loadModuleResources(activity)
        if (moduleResources == null) {
            logError("Could not load module resources; update popup not shown", null)
            return false
        }

        val moduleContext = ModuleResourceContext(activity, moduleResources)
        // Compose's Dialog (used by ModalBottomSheet) derives its window context
        // from LocalView.current.context, so the ComposeView itself must carry
        // module resources, not just the LocalContext below.
        val view = ComposeView(moduleContext)
        // Compose resolves the lifecycle owner from the window's root view, not
        // from the ComposeView we add. Tag the decor too, otherwise composition
        // creation throws "ViewTreeLifecycleOwner not found". Ignore a destroyed
        // fallback owner left behind by an earlier popup.
        val existingOwner = decor.findViewTreeLifecycleOwner()
        if (existingOwner == null || existingOwner.lifecycle.currentState == Lifecycle.State.DESTROYED) {
            HostLifecycleOwner().also {
                injectedOwner = it
                decor.setViewTreeLifecycleOwner(it)
                view.setViewTreeLifecycleOwner(it)
                decor.setViewTreeSavedStateRegistryOwner(it)
                view.setViewTreeSavedStateRegistryOwner(it)
            }
        } else {
            view.setViewTreeLifecycleOwner(existingOwner)
            (existingOwner as? SavedStateRegistryOwner)?.let { view.setViewTreeSavedStateRegistryOwner(it) }
        }

        view.setContent {
            CompositionLocalProvider(LocalContext provides moduleContext) {
                AppleMusicSingTheme(
                    darkTheme = true,
                    dynamicColor = false
                ) {
                    var visible by remember { mutableStateOf(true) }
                    if (visible) {
                        ReleaseHighlightsSheet(
                            mode = ReleaseSheetMode.UpdateAvailable(update),
                            updateHeadingRes = R.string.update_available_heading_sing,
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
        }

        // The card itself is drawn by ModalBottomSheet in its own dialog window.
        // A tiny host view is enough to keep the composition alive without
        // covering or intercepting touches on Apple Music.
        decor.addView(view, ViewGroup.LayoutParams(1, 1))
        composeView = WeakReference(view)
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
        composeView?.get()?.let { view ->
            (view.parent as? ViewGroup)?.removeView(view)
            runCatching { view.disposeComposition() }
        }
        composeView = null
        hostActivity = null
        injectedOwner?.destroy()
        injectedOwner = null
    }

    private fun openRelease(activity: Activity, url: String) {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Throwable) {
            logError("Could not open release page: ${t.message}", t)
        }
    }

    private fun loadModuleResources(context: Context): Resources? {
        val marker = "title_model_selection"

        // Prefer the installed module package: it exposes a fully initialized
        // resource table (compose libraries, material strings, drawables).
        try {
            val resources = context
                .createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
                .resources
            if (isModuleResourceTable(resources, marker)) return resources
            logError("Module package resources are missing app strings; trying APK", null)
        } catch (t: Throwable) {
            logError("Could not create module package context: ${t.message}", t)
        }

        // Fallbacks for environments where the module package is not visible:
        // load the module APK directly. Some hosts resolve the embedded module
        // path to the host APK, so validate the table before using it.
        val candidates = buildList {
            val resolved = moduleApkPath()
            if (!resolved.isNullOrEmpty()) add(resolved)
            runCatching {
                context.packageManager.getApplicationInfo(MODULE_PACKAGE, 0).sourceDir
            }.getOrNull()?.let { if (it !in this) add(it) }
        }

        for (path in candidates) {
            if (!File(path).exists()) continue
            try {
                val assets = AssetManager::class.java.getDeclaredConstructor().newInstance()
                val cookie = assets.javaClass
                    .getMethod("addAssetPath", String::class.java)
                    .invoke(assets, path) as? Int ?: 0
                if (cookie == 0) continue
                val base = context.resources
                val resources = Resources(assets, base.displayMetrics, base.configuration)
                if (isModuleResourceTable(resources, marker)) return resources
                logError("APK $path is not the module resource table; skipping", null)
            } catch (t: Throwable) {
                logError("Could not load module resources from APK: ${t.message}", t)
            }
        }

        return null
    }

    private fun isModuleResourceTable(resources: Resources, marker: String): Boolean =
        runCatching {
            resources.getIdentifier(marker, "string", MODULE_PACKAGE) != 0
        }.getOrDefault(false)

    private class ModuleResourceContext(
        base: Context,
        private val moduleResources: Resources
    ) : ContextWrapper(base) {
        override fun getResources(): Resources = moduleResources
    }

    /** Fallback owner for hosts that do not expose a lifecycle owner on their decor view. */
    private class HostLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val controller = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

        init {
            // performAttach() requires the INITIALIZED state, and performRestore()
            // must run before the owner reaches STARTED.
            controller.performAttach()
            controller.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun destroy() {
            if (registry.currentState != Lifecycle.State.DESTROYED) {
                registry.currentState = Lifecycle.State.DESTROYED
            }
        }
    }
}
