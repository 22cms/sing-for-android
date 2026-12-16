package org.francasio.sing.update

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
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
import org.francasio.sing.provider.WhatsNewStore
import org.francasio.sing.ui.HostComposeOverlay
import org.francasio.sing.ui.ReleaseHighlightsSheet
import org.francasio.sing.ui.ReleaseSheetMode
import org.francasio.sing.ui.theme.AppleMusicSingTheme
import org.francasio.sing.util.ModuleResources
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Shows the same update and "What's new" sheets used by the Sing app inside Apple Music.
 *
 * The sheets are injected the same way the pitch buttons are: an ordinary view is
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
        private const val MODULE_PACKAGE = "org.francasio.sing"
        private const val PROVIDER_URI = "content://org.francasio.sing.provider"
    }

    private enum class PopupKind {
        WHATS_NEW,
        UPDATE
    }

    private val installed = AtomicBoolean(false)
    private val checkStarted = AtomicBoolean(false)
    private val stateErrorLogged = AtomicBoolean(false)
    // Provider calls stay on their own short-lived queue so a slow update
    // check can never delay saving a dismissal.
    private val stateWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppleSing_PopupState").apply { isDaemon = true }
    }
    private val updateWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppleSing_UpdateCheck").apply { isDaemon = true }
    }

    private var appContext: Context? = null
    private var resumedActivity: WeakReference<Activity>? = null
    private var startedActivityCount = 0
    @Volatile
    private var pendingUpdate: UpdateInfo? = null
    @Volatile
    private var debugMode = false
    @Volatile
    private var whatsNewDismissedLocally = false
    private var activePopup: PopupKind? = null

    private var hostActivity: WeakReference<Activity>? = null
    private val overlay = HostComposeOverlay()

    private val whatsNewDismissedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != WhatsNewStore.ACTION_WHATS_NEW_DISMISSED) return
            mainHandler.post {
                whatsNewDismissedLocally = true
                if (activePopup == PopupKind.WHATS_NEW) {
                    removeInjectedView()
                    activePopup = null
                    maybeShowPendingUpdate()
                }
            }
        }
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val app = context.applicationContext ?: context
        appContext = app
        (app as? Application)?.registerActivityLifecycleCallbacks(this)
        registerWhatsNewReceiver(app)
        logInfo("Release popup injector installed")
    }

    private fun registerWhatsNewReceiver(app: Context) {
        try {
            val filter = IntentFilter(WhatsNewStore.ACTION_WHATS_NEW_DISMISSED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(
                    whatsNewDismissedReceiver,
                    filter,
                    Context.RECEIVER_EXPORTED
                )
            } else {
                app.registerReceiver(whatsNewDismissedReceiver, filter)
            }
        } catch (t: Throwable) {
            logError("Failed to register what's new receiver", t)
        }
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit

    override fun onActivityStarted(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        startedActivityCount++
        if (startedActivityCount == 1) {
            // A fresh foreground launch can show the sheet again when the debug
            // force flag is on, while internal activity changes stay silent.
            whatsNewDismissedLocally = false
        }
    }

    override fun onActivityResumed(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        resumedActivity = WeakReference(activity)
        val app = appContext ?: activity.applicationContext ?: return

        stateWorker.execute {
            val whatsNewDue = queryWhatsNewDue(app)
            mainHandler.post {
                val current = resumedActivity?.get()
                if (whatsNewDue && !whatsNewDismissedLocally) {
                    if (activePopup == null && current != null &&
                        !current.isFinishing && !current.isDestroyed
                    ) {
                        showWhatsNew(current)
                    }
                } else if (activePopup == PopupKind.WHATS_NEW) {
                    // Dismissed in the Sing app while Apple Music was in the background.
                    whatsNewDismissedLocally = true
                    removeInjectedView()
                    activePopup = null
                    maybeShowPendingUpdate()
                } else if (activePopup == null) {
                    maybeShowPendingUpdate()
                }
                startUpdateCheckIfNeeded(app)
            }
        }
    }

    private fun startUpdateCheckIfNeeded(app: Context) {
        if (!checkStarted.compareAndSet(false, true)) return
        updateWorker.execute {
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
                    if (activePopup == null && current != null &&
                        !current.isFinishing && !current.isDestroyed &&
                        showUpdate(current, update)
                    ) {
                        pendingUpdate = null
                    } else {
                        pendingUpdate = update
                    }
                }
            } catch (t: Throwable) {
                logError("Update check failed", t)
            } finally {
                updateWorker.shutdown()
            }
        }
    }

    private fun queryWhatsNewDue(app: Context): Boolean {
        if (whatsNewDismissedLocally) return false
        // Package visibility can hide the module provider from the host app, so
        // fall back to an ordered broadcast handled by the module app.
        return queryWhatsNewViaProvider(app) ?: queryWhatsNewViaBroadcast(app)
    }

    private fun queryWhatsNewViaProvider(app: Context): Boolean? = try {
        val bundle = app.contentResolver.call(
            Uri.parse(PROVIDER_URI),
            SingSettings.METHOD_GET_WHATS_NEW,
            null,
            null
        )
        bundle?.getBoolean(SingSettings.KEY_WHATS_NEW_SHOULD_SHOW, false)
    } catch (_: Throwable) {
        null
    }

    private fun queryWhatsNewViaBroadcast(app: Context): Boolean {
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val responseReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                try {
                    val extras = getResultExtras(true)
                    result.set(extras.getBoolean(SingSettings.KEY_WHATS_NEW_SHOULD_SHOW, false))
                } finally {
                    latch.countDown()
                }
            }
        }
        return try {
            app.sendOrderedBroadcast(
                Intent(WhatsNewStore.ACTION_QUERY_WHATS_NEW).apply {
                    setPackage(MODULE_PACKAGE)
                    addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                },
                null,
                responseReceiver,
                mainHandler,
                Activity.RESULT_CANCELED,
                null,
                null
            )
            if (latch.await(5, TimeUnit.SECONDS)) {
                result.get()
            } else {
                if (stateErrorLogged.compareAndSet(false, true)) {
                    logInfo("Timed out reading what's new state from module app")
                }
                false
            }
        } catch (t: Throwable) {
            if (stateErrorLogged.compareAndSet(false, true)) {
                logError("Could not read what's new state from module app", t)
            }
            false
        }
    }

    override fun onActivityDestroyed(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        if (hostActivity?.get() === activity) {
            removeInjectedView()
            activePopup = null
        }
        if (resumedActivity?.get() === activity) {
            resumedActivity = null
        }
    }

    override fun onActivityPaused(activity: Activity) = Unit

    override fun onActivityStopped(activity: Activity) {
        if (activity.packageName != TARGET_PACKAGE) return
        if (startedActivityCount > 0) startedActivityCount--
    }

    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit

    private fun showWhatsNew(activity: Activity): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (overlay.isMounted()) return activePopup != null

        val decor = activity.window?.decorView as? ViewGroup ?: return false
        val moduleResources = ModuleResources.get(activity)
        if (moduleResources == null) {
            logError("Could not load module resources; what's new popup not shown", null)
            return false
        }

        overlay.mount(activity, decor, moduleResources) {
            AppleMusicSingTheme(
                darkTheme = true,
                dynamicColor = false
            ) {
                var visible by remember { mutableStateOf(true) }
                if (visible) {
                    ReleaseHighlightsSheet(
                        mode = ReleaseSheetMode.WhatsNew,
                        whatsNewVersion = ENGINE_VERSION,
                        onDismiss = {
                            visible = false
                            dismissWhatsNew()
                        },
                        onPrimaryAction = {
                            visible = false
                            dismissWhatsNew()
                        }
                    )
                }
            }
        }

        hostActivity = WeakReference(activity)
        activePopup = PopupKind.WHATS_NEW
        logInfo("Showing what's new popup inside Apple Music")
        return true
    }

    private fun dismissWhatsNew() {
        whatsNewDismissedLocally = true
        val app = appContext
        if (app != null) {
            try {
                app.sendBroadcast(
                    Intent(WhatsNewStore.ACTION_WHATS_NEW_SEEN).apply {
                        setPackage(MODULE_PACKAGE)
                        addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    }
                )
            } catch (t: Throwable) {
                logError("Could not mark what's new as seen", t)
            }
        }
        mainHandler.post {
            if (activePopup == PopupKind.WHATS_NEW) {
                removeInjectedView()
                activePopup = null
                maybeShowPendingUpdate()
            }
        }
    }

    private fun showUpdate(activity: Activity, update: UpdateInfo): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        if (overlay.isMounted()) return activePopup != null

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
                            dismissUpdate(defer = true, update = update)
                        },
                        onPrimaryAction = {
                            visible = false
                            dismissUpdate(defer = false, update = update)
                            openRelease(activity, update.releaseUrl)
                        },
                        onSecondaryAction = {
                            visible = false
                            dismissUpdate(defer = true, update = update)
                        }
                    )
                }
            }
        }

        // The card itself is drawn by ModalBottomSheet in its own dialog window.
        // A tiny host view is enough to keep the composition alive without
        // covering or intercepting touches on Apple Music.
        hostActivity = WeakReference(activity)
        activePopup = PopupKind.UPDATE
        logInfo("Showing update popup inside Apple Music")
        return true
    }

    private fun maybeShowPendingUpdate() {
        if (activePopup != null) return
        val update = pendingUpdate ?: return
        val current = resumedActivity?.get() ?: return
        if (current.isFinishing || current.isDestroyed) return
        if (showUpdate(current, update)) pendingUpdate = null
    }

    private fun dismissUpdate(defer: Boolean, update: UpdateInfo) {
        if (defer) {
            val app = appContext
            if (app != null) {
                runCatching { UpdateChecker.defer(app, update.tagName, forceDebug = debugMode) }
            }
        }
        mainHandler.post {
            if (activePopup == PopupKind.UPDATE) {
                removeInjectedView()
                activePopup = null
            }
        }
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
