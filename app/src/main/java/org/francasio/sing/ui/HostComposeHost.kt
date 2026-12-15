package org.francasio.sing.ui

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import org.francasio.sing.util.ModuleResourceContext
import org.francasio.sing.util.ModuleResources
import java.lang.ref.WeakReference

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
    private var viewRef: WeakReference<ComposeView>? = null
    private var owner: HostLifecycleOwner? = null

    fun isShowing(): Boolean = viewRef?.get() != null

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
        val moduleContext = ModuleResourceContext(activity, moduleResources)

        return try {
            val view = ComposeView(moduleContext)
            attachLifecycleOwner(decor, view)
            view.setContent {
                CompositionLocalProvider(LocalContext provides moduleContext) {
                    content()
                }
            }
            decor.addView(view, ViewGroup.LayoutParams(1, 1))
            viewRef = WeakReference(view)
            logInfo("Card mounted in the host window")
            true
        } catch (t: Throwable) {
            logError("Could not mount the card in the host window: ${t.message}", t)
            dismiss()
            false
        }
    }

    fun dismiss() {
        val view = viewRef?.get()
        viewRef = null
        if (view != null) {
            try {
                (view.parent as? ViewGroup)?.removeView(view)
            } catch (_: Throwable) {
            }
            try {
                view.disposeComposition()
            } catch (_: Throwable) {
            }
        }
        owner?.destroy()
        owner = null
    }

    /**
     * Compose reads the lifecycle owner from the window root, not from the view we add, so the
     * decor view needs one. Reuse the host's own owner when it has a live one.
     */
    private fun attachLifecycleOwner(decor: View, view: ComposeView) {
        val existing = decor.findViewTreeLifecycleOwner()
        if (existing != null && existing.lifecycle.currentState != Lifecycle.State.DESTROYED) {
            view.setViewTreeLifecycleOwner(existing)
            (existing as? SavedStateRegistryOwner)?.let { view.setViewTreeSavedStateRegistryOwner(it) }
            return
        }
        val fresh = owner ?: HostLifecycleOwner().also { owner = it }
        decor.setViewTreeLifecycleOwner(fresh)
        decor.setViewTreeSavedStateRegistryOwner(fresh)
        view.setViewTreeLifecycleOwner(fresh)
        view.setViewTreeSavedStateRegistryOwner(fresh)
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
