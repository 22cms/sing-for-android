package org.francasio.sing.util

import android.graphics.RenderEffect
import android.graphics.Shader
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import org.francasio.sing.LyricsBlurCascade
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.roundToInt

object BlurRenderer {
    /** Spicy Lyrics fades a line's blur over this long, 200 ms. */
    private const val TRANSITION_MS = 200L

    /** ...with cubic-bezier(0.61, 1, 0.88, 1). */
    private val transitionInterpolator = android.view.animation.PathInterpolator(0.61f, 1f, 0.88f, 1f)

    private val currentBlurRadii: MutableMap<View, Float> =
        Collections.synchronizedMap(WeakHashMap<View, Float>())
    private val targetBlurRadii: MutableMap<View, Float> =
        Collections.synchronizedMap(WeakHashMap<View, Float>())
    private val blurAnimators: MutableMap<View, android.animation.ValueAnimator> =
        Collections.synchronizedMap(WeakHashMap<View, android.animation.ValueAnimator>())
    private val blurEffects = android.util.LruCache<Int, RenderEffect>(64)

    @Synchronized
    private fun renderBlur(view: View, radius: Float) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        // Quarter-pixel steps: RenderEffect is bilinear, so finer steps only cost GPU work.
        val step = (radius * 4f).roundToInt().coerceAtLeast(0)
        val effectiveRadius = step / 4f
        val current = currentBlurRadii[view]
        if (current == effectiveRadius) return
        if (step == 0) {
            currentBlurRadii[view] = 0f
            if (current != null && current > 0f) view.setRenderEffect(null)
        } else {
            currentBlurRadii[view] = effectiveRadius
            val effect = blurEffects[step] ?: RenderEffect.createBlurEffect(
                effectiveRadius, effectiveRadius, Shader.TileMode.CLAMP
            ).also { blurEffects.put(step, it) }
            view.setRenderEffect(effect)
        }
    }

    @Synchronized
    fun setBlur(view: View, targetRadius: Float) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return
        if (targetBlurRadii[view] == targetRadius) return
        targetBlurRadii[view] = targetRadius
        val previous = currentBlurRadii[view]
        blurAnimators.remove(view)?.cancel()
        // A row that appears already blurred shows its blur at once, like the reference.
        if (previous == null) {
            renderBlur(view, targetRadius)
            return
        }
        if (previous == targetRadius) return
        val animator = android.animation.ValueAnimator.ofFloat(previous, targetRadius).apply {
            duration = TRANSITION_MS
            interpolator = transitionInterpolator
            addUpdateListener { renderBlur(view, it.animatedValue as Float) }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    onBlurAnimationEnd(view, animation, targetRadius)
                }
            })
        }
        blurAnimators[view] = animator
        animator.start()
    }

    @Synchronized
    private fun onBlurAnimationEnd(
        view: View,
        animation: android.animation.Animator,
        targetRadius: Float
    ) {
        if (blurAnimators[view] !== animation) return
        blurAnimators.remove(view)
        renderBlur(view, targetRadius)
    }

    /** Drops the blur (the reference does this while the user scrolls). */
    @Synchronized
    fun zeroBlur(view: View) {
        blurAnimators.remove(view)?.cancel()
        targetBlurRadii[view] = 0f
        val hadCurrent = currentBlurRadii.remove(view) != null
        if (hadCurrent) currentBlurRadii[view] = 0f
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) view.setRenderEffect(null)
    }

    @Synchronized
    fun resetViewBlur(view: View) {
        blurAnimators.remove(view)?.cancel()
        targetBlurRadii.remove(view)
        if ((currentBlurRadii.remove(view) ?: 0f) > 0f &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S
        ) {
            view.setRenderEffect(null)
        }
    }
}

class LyricsResourceIds {
    var karaokeFlexId: Int = 0
    var karaokeBgFlexId: Int = 0
    var karaokeTranslationId: Int = 0
    var karaokeBgTranslationId: Int = 0
    var songLyricsLineId: Int = 0
    var lyricsLineTextSizeId: Int = 0
    var songLyricsLineContainerId: Int = 0
    var writersCreditsLineId: Int = 0
    var instrumentalRootId: Int = 0
    var creditsBtnContainerId: Int = 0
    var lyricsMainContentId: Int = 0
    var staticLyricsLineId: Int = 0
}

object LyricsRowClassifier {
    private data class IdsSnapshot(
        val karaokeFlexId: Int,
        val karaokeBgFlexId: Int,
        val karaokeTranslationId: Int,
        val karaokeBgTranslationId: Int,
        val songLyricsLineId: Int,
        val lyricsLineTextSizeId: Int,
        val songLyricsLineContainerId: Int,
        val writersCreditsLineId: Int,
        val instrumentalRootId: Int,
        val creditsBtnContainerId: Int,
        val lyricsMainContentId: Int,
        val staticLyricsLineId: Int
    )

    private class RowCache(
        val ids: IdsSnapshot,
        var staticRow: Boolean? = null,
        var instrumental: Boolean? = null,
        var eligible: Boolean? = null
    )

    // Weak keys avoid retaining host item views; values only contain ids/flags, not the view.
    private val rowCache: MutableMap<View, RowCache> =
        Collections.synchronizedMap(WeakHashMap<View, RowCache>())

    private fun snapshot(ids: LyricsResourceIds) = IdsSnapshot(
        ids.karaokeFlexId,
        ids.karaokeBgFlexId,
        ids.karaokeTranslationId,
        ids.karaokeBgTranslationId,
        ids.songLyricsLineId,
        ids.lyricsLineTextSizeId,
        ids.songLyricsLineContainerId,
        ids.writersCreditsLineId,
        ids.instrumentalRootId,
        ids.creditsBtnContainerId,
        ids.lyricsMainContentId,
        ids.staticLyricsLineId
    )

    private fun cacheFor(view: View, ids: LyricsResourceIds): RowCache {
        val snap = snapshot(ids)
        val existing = rowCache[view]
        if (existing != null && existing.ids == snap) return existing
        return RowCache(snap).also { rowCache[view] = it }
    }

    fun resolveKaraokeResourceIds(ids: LyricsResourceIds, res: android.content.res.Resources) {
        if (ids.karaokeFlexId == 0) ids.karaokeFlexId = res.getIdentifier("karaoke_line_flexbox", "id", "com.apple.android.music")
        if (ids.karaokeBgFlexId == 0) ids.karaokeBgFlexId = res.getIdentifier("bg_line_flexbox", "id", "com.apple.android.music")
        if (ids.karaokeTranslationId == 0) ids.karaokeTranslationId = res.getIdentifier("lyrics_translation_line", "id", "com.apple.android.music")
        if (ids.karaokeBgTranslationId == 0) ids.karaokeBgTranslationId = res.getIdentifier("lyrics_bg_translation_line", "id", "com.apple.android.music")
        if (ids.songLyricsLineId == 0) ids.songLyricsLineId = res.getIdentifier("song_lyrics_line", "id", "com.apple.android.music")
        if (ids.lyricsLineTextSizeId == 0) ids.lyricsLineTextSizeId = res.getIdentifier("lyrics_line_text_size", "dimen", "com.apple.android.music")
        if (ids.songLyricsLineContainerId == 0) ids.songLyricsLineContainerId = res.getIdentifier("song_lyrics_line_container", "id", "com.apple.android.music")
        if (ids.writersCreditsLineId == 0) ids.writersCreditsLineId = res.getIdentifier("writers_credits_line", "id", "com.apple.android.music")
        if (ids.instrumentalRootId == 0) ids.instrumentalRootId = res.getIdentifier("lyrics_instrumental_root", "id", "com.apple.android.music")
        if (ids.creditsBtnContainerId == 0) ids.creditsBtnContainerId = res.getIdentifier("credits_lyrics_button_container", "id", "com.apple.android.music")
        if (ids.lyricsMainContentId == 0) ids.lyricsMainContentId = res.getIdentifier("lyrics_main_content", "id", "com.apple.android.music")
        if (ids.staticLyricsLineId == 0) ids.staticLyricsLineId = res.getIdentifier("static_lyrics_line", "id", "com.apple.android.music")
    }

    fun isStaticLyrics(ids: LyricsResourceIds, rv: ViewGroup): Boolean {
        try { resolveKaraokeResourceIds(ids, rv.resources) } catch (_: Throwable) {}
        val rvTag = rv.tag?.toString() ?: ""
        if (rvTag.contains("static", ignoreCase = true)) return true
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val tag = child.tag?.toString() ?: ""
            if (tag.contains("static", ignoreCase = true)) return true
            if (isStaticRow(ids, child)) return true
        }
        return false
    }

    fun isStaticRow(ids: LyricsResourceIds, view: View): Boolean = synchronized(rowCache) {
        val entry = cacheFor(view, ids)
        entry.staticRow?.let { return it }
        val result = computeStaticRow(ids, view)
        entry.staticRow = result
        result
    }

    private fun computeStaticRow(ids: LyricsResourceIds, view: View): Boolean {
        val tag = view.tag?.toString()
        if (view is TextView && view.id == ids.songLyricsLineId && view.text?.contains('\n') == true) return true
        if (tag?.contains("lyrics_line_static", ignoreCase = true) == true ||
            tag?.contains("lyrics_body", ignoreCase = true) == true ||
            (ids.staticLyricsLineId != 0 && view.id == ids.staticLyricsLineId)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i) ?: continue
                if (isStaticRow(ids, child)) return true
            }
        }
        return false
    }

    fun isInstrumentalRow(ids: LyricsResourceIds, view: View): Boolean {
        try { resolveKaraokeResourceIds(ids, view.resources) } catch (_: Throwable) {}
        return synchronized(rowCache) {
            val entry = cacheFor(view, ids)
            entry.instrumental?.let { return it }
            val result = computeInstrumentalRow(ids, view)
            entry.instrumental = result
            result
        }
    }

    private fun computeInstrumentalRow(ids: LyricsResourceIds, view: View): Boolean {
        val tagStr = view.tag?.toString() ?: ""
        if (tagStr.contains("instrumental", ignoreCase = true)) return true
        if (ids.instrumentalRootId != 0 && (view.id == ids.instrumentalRootId || view.findViewById<View>(ids.instrumentalRootId) != null)) return true
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val c = view.getChildAt(i) ?: continue
                val cName = try { view.resources.getResourceEntryName(c.id) } catch (_: Throwable) { "" }
                if (cName.startsWith("dot")) return true
            }
        }
        return false
    }

    fun isEligibleLyricsRow(ids: LyricsResourceIds, view: View): Boolean {
        if (isInstrumentalRow(ids, view)) return false
        try { resolveKaraokeResourceIds(ids, view.resources) } catch (_: Throwable) {}
        return synchronized(rowCache) {
            val entry = cacheFor(view, ids)
            entry.eligible?.let { return it }
            val result = computeEligibleLyricsRow(ids, view)
            entry.eligible = result
            result
        }
    }

    private fun computeEligibleLyricsRow(ids: LyricsResourceIds, view: View): Boolean {
        val tagStr = view.tag?.toString() ?: ""
        if (isStaticRow(ids, view) || tagStr.contains("static", ignoreCase = true) ||
            tagStr.contains("credit", ignoreCase = true) ||
            tagStr.contains("writer", ignoreCase = true)) return false
        if (ids.staticLyricsLineId != 0 && (view.id == ids.staticLyricsLineId || view.findViewById<View>(ids.staticLyricsLineId) != null)) return false
        if (ids.writersCreditsLineId != 0 && (view.id == ids.writersCreditsLineId || view.findViewById<View>(ids.writersCreditsLineId) != null)) return false
        if (ids.creditsBtnContainerId != 0 && (view.id == ids.creditsBtnContainerId || view.findViewById<View>(ids.creditsBtnContainerId) != null)) return false
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val c = view.getChildAt(i) ?: continue
                val cName = try { view.resources.getResourceEntryName(c.id) } catch (_: Throwable) { "" }
                if (cName.contains("credit") || cName.contains("writer")) return false
            }
        }
        if (ids.songLyricsLineContainerId != 0 && view.id == ids.songLyricsLineContainerId) return true
        if (ids.songLyricsLineId != 0 && view.findViewById<View>(ids.songLyricsLineId) != null) return true
        if (ids.karaokeFlexId != 0 && view.findViewById<View>(ids.karaokeFlexId) != null) return true
        if (tagStr.contains("lyrics_line", ignoreCase = true)) return true
        return false
    }
}

object LyricsRowPosition {
    private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method>()

    fun rowPosition(rv: ViewGroup, child: View): Int = try {
        val method = cache.getOrPut(rv.javaClass) {
            try { rv.javaClass.getMethod("getChildAdapterPosition", View::class.java) }
            catch (_: NoSuchMethodException) { rv.javaClass.getMethod("M", View::class.java) }
        }
        (method.invoke(if (java.lang.reflect.Modifier.isStatic(method.modifiers)) null else rv, child) as? Number)?.toInt() ?: -1
    } catch (_: Throwable) { -1 }
}

data class AdapterFields(
    val ttml: java.lang.reflect.Field?,
    val songInfo: java.lang.reflect.Field?,
    val sparseArray: java.lang.reflect.Field?
)

object LyricsAdapterFields {
    private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, AdapterFields>()

    fun resolve(adapterClass: Class<*>): AdapterFields = cache.getOrPut(adapterClass) {
        var ttml: java.lang.reflect.Field? = null
        var songInfo: java.lang.reflect.Field? = null
        var sparseArray: java.lang.reflect.Field? = null
        var cur: Class<*>? = adapterClass
        while (cur != null && cur != Any::class.java) {
            for (f in cur.declaredFields) {
                val typeName = f.type.name
                if (sparseArray == null && android.util.SparseArray::class.java.isAssignableFrom(f.type)) {
                    sparseArray = f.apply { isAccessible = true }
                } else if (songInfo == null && typeName.contains("SongInfoPtr")) {
                    songInfo = f.apply { isAccessible = true }
                } else if (ttml == null && typeName.contains("com.apple.android.music.ttml")) {
                    ttml = f.apply { isAccessible = true }
                }
            }
            cur = cur.superclass
        }
        AdapterFields(ttml, songInfo, sparseArray)
    }
}

object ActivePositionsResolver {
    private val cache = java.util.concurrent.ConcurrentHashMap<Class<*>, java.lang.reflect.Method>()

    fun getActivePositions(adapter: Any?): Set<Int>? {
        if (adapter == null) return null
        try {
            val adapterClass = adapter.javaClass
            var method = cache[adapterClass]
            if (method == null) {
                var cur: Class<*>? = adapterClass
                while (cur != null && cur != Any::class.java) {
                    for (m in cur.declaredMethods) {
                        if (m.parameterTypes.isEmpty() && java.util.Set::class.java.isAssignableFrom(m.returnType)) {
                            m.isAccessible = true
                            cache[adapterClass] = m
                            method = m
                            break
                        }
                    }
                    if (method != null) break
                    cur = cur.superclass
                }
            }
            val set = method?.invoke(adapter) as? Set<*>
            if (set != null) {
                val result = mutableSetOf<Int>()
                for (item in set) {
                    if (item is Number) result.add(item.toInt())
                }
                return result
            }
        } catch (_: Throwable) {}
        return null
    }
}

class LyricsBlurState {
    var adapter: Any? = null
    var song: Any? = null
    var manual = false
    var lastFocused: Int? = null
    var tapped: Int? = null
    var downX = 0f
    var downY = 0f
    var moved = false
    var updateScheduled = false
}

object LyricsBlurHelper {
    fun clearAllChildrenBlur(rv: ViewGroup, keepZeroState: Boolean = false) {
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            if (keepZeroState) BlurRenderer.zeroBlur(child) else BlurRenderer.resetViewBlur(child)
        }
    }
}

class LyricsBlurController(val ids: LyricsResourceIds) {
    private val states: MutableMap<ViewGroup, LyricsBlurState> =
        Collections.synchronizedMap(WeakHashMap<ViewGroup, LyricsBlurState>())

    fun blurState(rv: ViewGroup): LyricsBlurState = synchronized(states) {
        states.getOrPut(rv) { LyricsBlurState() }
    }

    fun scheduleBlurUpdate(rv: ViewGroup) {
        val state = blurState(rv)
        if (state.updateScheduled) return
        state.updateScheduled = true
        rv.postOnAnimation {
            state.updateScheduled = false
            if (rv.isAttachedToWindow) updateLyricsBlur(rv)
        }
    }

    fun updateLyricsBlur(rv: ViewGroup) {
        val blurEnabled = org.francasio.sing.provider.SingSettings.blurUnfocusedLyrics
        val state = blurState(rv)
        val adapter = try { ReflectionUtils.callMethod(rv, "getAdapter") } catch (_: Throwable) { null }
        val staticAdapter = adapter?.javaClass?.name == "com.apple.android.music.player.I"
        if (!blurEnabled || staticAdapter || LyricsRowClassifier.isStaticLyrics(ids, rv)) {
            LyricsBlurHelper.clearAllChildrenBlur(rv)
            return
        }
        if (state.manual) {
            LyricsBlurHelper.clearAllChildrenBlur(rv, keepZeroState = true)
            return
        }
        if (adapter == null) return
        if (state.adapter !== adapter) {
            state.adapter = adapter
            state.song = null
            state.lastFocused = null
            state.tapped = null
        }
        val song = try { LyricsAdapterFields.resolve(adapter.javaClass).songInfo?.get(adapter) } catch (_: Throwable) { null }
        if (song != null && state.song !== song) {
            state.song = song
            state.lastFocused = null
            state.tapped = null
        }
        val activePositions = ActivePositionsResolver.getActivePositions(adapter) ?: emptySet()
        val rows = mutableListOf<Int>()
        val attached = mutableListOf<Pair<View, Int>>()
        var dots: Int? = null
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i) ?: continue
            val pos = LyricsRowPosition.rowPosition(rv, child)
            if (pos < 0) continue
            attached.add(child to pos)
            if (LyricsRowClassifier.isInstrumentalRow(ids, child)) dots = pos
            if (LyricsRowClassifier.isEligibleLyricsRow(ids, child)) rows.add(pos)
        }
        if (rows.isEmpty()) {
            LyricsBlurHelper.clearAllChildrenBlur(rv)
            return
        }
        // The adapter counts dots and credits rows too, so shift the sung ids past them.
        val focusedLyrics = rows.filterTo(mutableSetOf()) { pos ->
            val lineId = if (dots != null && pos > dots) pos - 1 else pos
            lineId in activePositions
        }
        if (state.tapped != null && state.tapped in focusedLyrics) state.tapped = null
        if (focusedLyrics.isNotEmpty()) state.lastFocused = focusedLyrics.maxOrNull()
        val reference = state.tapped ?: state.lastFocused
        val looks = LyricsBlurCascade.looks(rows, focusedLyrics, reference)
        val textSizePx = if (ids.lyricsLineTextSizeId != 0) {
            try { rv.resources.getDimension(ids.lyricsLineTextSizeId) }
            catch (_: Throwable) { 32f }
        } else 32f
        val blurScale = LyricsBlurCascade.scaleForTextSize(textSizePx)
        for ((child, pos) in attached) {
            val look = looks[pos]
            if (look != null) {
                BlurRenderer.setBlur(child, look.blur * blurScale)
            } else {
                BlurRenderer.resetViewBlur(child)
            }
        }
    }
}
