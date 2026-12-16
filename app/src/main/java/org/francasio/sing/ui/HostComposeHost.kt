package org.francasio.sing.ui

import android.app.Activity
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import org.francasio.sing.util.ModuleResources

/**
 * Draws a Compose card inside the host app.
 *
 * The card is a `ComposeView` of one pixel, added to the host window. Compose dialogs
 * (`ModalBottomSheet`) open their own window above it, so the host layout is never covered
 * and touches go through everywhere else. The view carries the module resources, so the
 * module strings and theme colors are used, not the host ones.
 */
class HostComposeHost(
    private val moduleApkPath: () -> String?,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private val overlay = HostComposeOverlay()

    fun isShowing(): Boolean = overlay.isMounted()

    fun show(activity: Activity, content: @Composable () -> Unit): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        dismiss()

        val decor = activity.window?.decorView as? ViewGroup ?: run {
            logError("Host window has no decor view; card not shown", null)
            return false
        }
        val preferredPath = runCatching { moduleApkPath() }.getOrNull()
        val moduleResources = ModuleResources.get(activity, preferredPath) ?: run {
            logError("Module resources not found; card not shown", null)
            return false
        }

        return try {
            overlay.mount(activity, decor, moduleResources, content)
            logInfo("Card mounted in the host window")
            true
        } catch (t: Throwable) {
            logError("Could not mount the card in the host window: ${t.message}", t)
            dismiss()
            false
        }
    }

    fun dismiss() {
        overlay.unmount()
    }
}

/** Owner for hosts that expose no live lifecycle owner on the decor view. */
internal class HostLifecycleOwner : LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val controller = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = controller.savedStateRegistry

    init {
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
