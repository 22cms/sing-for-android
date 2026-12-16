package org.francasio.sing.ui

import android.app.Activity
import android.content.res.Resources
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import org.francasio.sing.util.ModuleResourceContext
import java.lang.ref.WeakReference

/**
 * Mounts a one-pixel [ComposeView] into a host decor view using module resources and a
 * usable lifecycle owner, and tears it down again. Shared by the settings host and the
 * update popup injector.
 */
internal class HostComposeOverlay {
    private var viewRef: WeakReference<ComposeView>? = null
    private var owner: HostLifecycleOwner? = null

    fun isMounted(): Boolean = viewRef?.get() != null

    fun mount(
        activity: Activity,
        decor: ViewGroup,
        moduleResources: Resources,
        content: @Composable () -> Unit
    ): ComposeView {
        val moduleContext = ModuleResourceContext(activity, moduleResources)
        val view = ComposeView(moduleContext)
        attachLifecycleOwner(decor, view)
        view.setContent {
            CompositionLocalProvider(LocalContext provides moduleContext) {
                content()
            }
        }
        decor.addView(view, ViewGroup.LayoutParams(1, 1))
        viewRef = WeakReference(view)
        return view
    }

    fun unmount() {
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
