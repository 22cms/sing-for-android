package org.francasio.sing.util

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap

object FlexboxCentering {
    private data class OriginalLayout(
        val justifyContent: Int?,
        val horizontalBias: Float?,
        val pivotX: Float
    )

    private val originalLayouts: MutableMap<View, OriginalLayout> =
        Collections.synchronizedMap(WeakHashMap<View, OriginalLayout>())
    private val pendingPivot: MutableMap<View, Boolean> =
        Collections.synchronizedMap(WeakHashMap<View, Boolean>())

    @Synchronized
    private fun applyPivot(view: View) {
        if (originalLayouts.containsKey(view) && view.width > 0) {
            view.pivotX = view.width * 0.5f
        }
    }

    @Synchronized
    fun center(view: View) {
        if (!originalLayouts.containsKey(view)) {
            originalLayouts[view] = OriginalLayout(
                justifyContent = try {
                    (ReflectionUtils.callMethod(view, "getJustifyContent") as? Number)?.toInt()
                } catch (_: Throwable) { null },
                horizontalBias = readHorizontalBias(view),
                pivotX = view.pivotX
            )
        }
        try {
            ReflectionUtils.callMethod(view, "setJustifyContent", 2)
        } catch (_: Throwable) {}

        applyPivot(view)
        // Layout/pivot can settle after the bind call. Schedule at most one deferred
        // correction per view instead of posting twice on every rebind.
        if (!pendingPivot.containsKey(view)) {
            pendingPivot[view] = true
            view.post {
                pendingPivot.remove(view)
                applyPivot(view)
            }
            android.view.Choreographer.getInstance().postFrameCallback { _ ->
                pendingPivot.remove(view)
                applyPivot(view)
            }
        }

        val lp = view.layoutParams
        if (lp != null) {
            try {
                val biasField = ReflectionUtils.findField(lp.javaClass, "horizontalBias")
                    ?: ReflectionUtils.findField(lp.javaClass, "E")
                    ?: lp.javaClass.fields.firstOrNull { it.name == "horizontalBias" || (it.type == java.lang.Float.TYPE && it.modifiers and java.lang.reflect.Modifier.STATIC == 0) }
                biasField?.set(lp, 0.5f)
                view.layoutParams = lp
                view.requestLayout()
            } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun restore(view: View) {
        pendingPivot.remove(view)
        val original = originalLayouts.remove(view) ?: return
        original.justifyContent?.let {
            try { ReflectionUtils.callMethod(view, "setJustifyContent", it) } catch (_: Throwable) {}
        }
        val lp = view.layoutParams
        if (lp != null && original.horizontalBias != null) {
            try {
                findHorizontalBiasField(lp)?.set(lp, original.horizontalBias)
                view.layoutParams = lp
                view.requestLayout()
            } catch (_: Throwable) {}
        }
        view.pivotX = original.pivotX
    }

    private fun readHorizontalBias(view: View): Float? {
        val lp = view.layoutParams ?: return null
        return try { findHorizontalBiasField(lp)?.getFloat(lp) } catch (_: Throwable) { null }
    }

    private fun findHorizontalBiasField(layoutParams: Any): java.lang.reflect.Field? =
        ReflectionUtils.findField(layoutParams.javaClass, "horizontalBias")
            ?: ReflectionUtils.findField(layoutParams.javaClass, "E")
            ?: layoutParams.javaClass.fields.firstOrNull {
                it.name == "horizontalBias" ||
                    (it.type == java.lang.Float.TYPE && it.modifiers and java.lang.reflect.Modifier.STATIC == 0)
            }

    fun find(viewGroup: ViewGroup, out: MutableList<View>) {
        for (i in 0 until viewGroup.childCount) {
            val child = viewGroup.getChildAt(i) ?: continue
            if (child.javaClass.name.contains("FlexboxLayout")) {
                out.add(child)
            } else if (child is ViewGroup) {
                find(child, out)
            }
        }
    }
}

class KaraokeCentering {
    private class RowState(
        val preDraw: ViewTreeObserver.OnPreDrawListener,
        val attach: View.OnAttachStateChangeListener,
        val originalPivotX: Float
    ) {
        // Weak references keep the map value from retaining the row through its children.
        var translationView: WeakReference<TextView>? = null
        var bgTranslationView: WeakReference<TextView>? = null
    }

    private val centeredRows: MutableMap<View, RowState> =
        Collections.synchronizedMap(WeakHashMap<View, RowState>())
    private val originalGravities: MutableMap<TextView, Int> =
        Collections.synchronizedMap(WeakHashMap<TextView, Int>())

    @Synchronized
    private fun centerText(text: TextView?) {
        if (text == null) return
        if (!originalGravities.containsKey(text)) {
            originalGravities[text] = text.gravity
        }
        val gravity = (text.gravity and android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK.inv()) or
            android.view.Gravity.CENTER_HORIZONTAL
        if (text.gravity != gravity) text.gravity = gravity
    }

    @Synchronized
    private fun restoreText(text: TextView?) {
        if (text == null) return
        originalGravities.remove(text)?.let { text.gravity = it }
    }

    @Synchronized
    fun centerKaraokeRow(row: ViewGroup, translationId: Int, bgTranslationId: Int) {
        var state = centeredRows[row]
        if (state == null) {
            val rowRef = WeakReference(row)
            val listener = ViewTreeObserver.OnPreDrawListener {
                val view = rowRef.get() ?: return@OnPreDrawListener true
                val rowState = centeredRows[view] ?: return@OnPreDrawListener true
                if (view.width > 0) {
                    val center = view.width * 0.5f
                    if (view.pivotX != center) view.pivotX = center
                }
                centerText(rowState.translationView?.get())
                centerText(rowState.bgTranslationView?.get())
                true
            }
            val attach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(view: View) {
                    view.viewTreeObserver.addOnPreDrawListener(listener)
                }
                override fun onViewDetachedFromWindow(view: View) {
                    view.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(listener)
                }
            }
            state = RowState(listener, attach, row.pivotX)
            centeredRows[row] = state
            row.addOnAttachStateChangeListener(attach)
            if (row.isAttachedToWindow) row.viewTreeObserver.addOnPreDrawListener(listener)
        }
        state.translationView = if (translationId != 0) {
            row.findViewById<TextView>(translationId)?.let { WeakReference(it) }
        } else null
        state.bgTranslationView = if (bgTranslationId != 0) {
            row.findViewById<TextView>(bgTranslationId)?.let { WeakReference(it) }
        } else null
        if (row.width > 0) row.pivotX = row.width * 0.5f
        centerText(state.translationView?.get())
        centerText(state.bgTranslationView?.get())
    }

    @Synchronized
    fun stopCenteringKaraokeRow(row: View, translationId: Int, bgTranslationId: Int) {
        val state = centeredRows.remove(row)
        if (state != null) {
            row.viewTreeObserver.takeIf { it.isAlive }?.removeOnPreDrawListener(state.preDraw)
            row.removeOnAttachStateChangeListener(state.attach)
            row.pivotX = state.originalPivotX
            restoreText(state.translationView?.get())
            restoreText(state.bgTranslationView?.get())
        }
        if (row is ViewGroup) {
            for (id in intArrayOf(translationId, bgTranslationId)) {
                if (id == 0) continue
                restoreText(row.findViewById<TextView>(id))
            }
        }
    }

    @Synchronized
    fun centerKaraokeTranslations(row: ViewGroup, translationId: Int, bgTranslationId: Int) {
        centerText(if (translationId != 0) row.findViewById<TextView>(translationId) else null)
        centerText(if (bgTranslationId != 0) row.findViewById<TextView>(bgTranslationId) else null)
    }
}
