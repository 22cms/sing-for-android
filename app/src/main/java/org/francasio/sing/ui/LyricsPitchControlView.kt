package org.francasio.sing.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import org.francasio.sing.R
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Apple Music styled Pitch Shift control for [PlayerLyricsViewFragment].
 * Collapsed: single 36dp squircle matching Apple Music's `translations_button` (`ic_tuningfork`,
 * switching to the `ic_tuningfork_excited` glyph while pitch shifting is actively applied).
 * Expanded: morphs smoothly upward/rightward into a 2x2 grid:
 *   Top-Left:  ic_vocals_checkmark (toggle vocal formant preservation)
 *   Top-Right: ic_tuningfork (toggle pitch shifting off & reset)
 *   Bot-Left:  ic_musical_notation_flat (lower pitch -1 st)
 *   Bot-Right: ic_musical_notation_sharp (raise pitch +1 st)
 */
class LyricsPitchControlView(context: Context) : FrameLayout(context) {

    var onPitchToggleRequested: ((expandedNow: Boolean) -> Unit)? = null
    var onFormantToggleRequested: (() -> Unit)? = null
    var onStepSemitonesRequested: ((delta: Int) -> Unit)? = null
    /** Fired when the translate button is tapped while the slot shows it. */
    var onTranslateRequested: (() -> Unit)? = null
    /** Fired on touch-down anywhere inside the control (including child buttons). */
    var onTouchInteractionStart: (() -> Unit)? = null
    /** Fired on touch-up/cancel anywhere inside the control. */
    var onTouchInteractionEnd: (() -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val cellPx = (36f * density).toInt()
    private val gapPx = (8f * density).toInt()
    private val expandedGridSpan = cellPx * 2 + gapPx
    private val expandedRowWidth = cellPx * 4 + gapPx * 3

    private var tintColor: Int = SquircleButtonDrawable.DEFAULT_TRANSLATE_TINT
    private var currentSemitones: Int = 0
    private var isFormantPreserved: Boolean = false
    private var isPitchActive: Boolean = false
    private var isSingleRow: Boolean = false
    var isExpanded: Boolean = false
        private set

    private var morphProgress: Float = 0f
    private var morphAnimator: ValueAnimator? = null
    private var fillAnimator: ValueAnimator? = null
    private var animatedFlatTarget: Float = 0f
    private var animatedSharpTarget: Float = 0f
    private val interpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)

    private val tuningForkBtn: ImageView
    private val formantBtn: ImageView
    private val flatBtn: ImageView
    private val sharpBtn: ImageView
    private val translateBtn: ImageView

    private val tuningForkDrawable: SquircleButtonDrawable
    private val formantDrawable: SquircleButtonDrawable
    private val flatDrawable: SquircleButtonDrawable
    private val sharpDrawable: SquircleButtonDrawable
    private val translateDrawable: SquircleButtonDrawable

    /** True while the slot shows the translate button instead of the pitch button. */
    private var translateMode = false
    private var translateLoading = false
    private var translateBlink: ValueAnimator? = null

    init {
        clipChildren = false
        clipToPadding = false
        // Match Apple Music's f1.k(View...) hardware ADD blending over blurred album art
        val addLayerPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        }
        setLayerType(View.LAYER_TYPE_HARDWARE, addLayerPaint)

        tuningForkDrawable = SquircleButtonDrawable(cellPx, parseVectorGlyphs(context, R.drawable.ic_tuningfork), parseVectorGlyphs(context, R.drawable.ic_tuningfork_excited))
        formantDrawable = SquircleButtonDrawable(cellPx, parseVectorGlyphs(context, R.drawable.ic_vocals_checkmark))
        flatDrawable = SquircleButtonDrawable(cellPx, parseVectorGlyphs(context, R.drawable.ic_musical_notation_flat)).apply { fillFromTop = true }
        sharpDrawable = SquircleButtonDrawable(cellPx, parseVectorGlyphs(context, R.drawable.ic_musical_notation_sharp)).apply { fillFromTop = false }
        translateDrawable = SquircleButtonDrawable(cellPx, parseVectorGlyphs(context, R.drawable.ic_translate_add_badge))

        tuningForkBtn = makeCellButton(tuningForkDrawable, "Toggle pitch shifting") {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            val nextExpanded = !isExpanded
            setExpandedAnimated(nextExpanded)
            onPitchToggleRequested?.invoke(nextExpanded)
        }
        formantBtn = makeCellButton(formantDrawable, "Preserve vocal formants") {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onFormantToggleRequested?.invoke()
        }
        flatBtn = makeCellButton(flatDrawable, "Lower pitch 1 semitone") {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            pulseButton(it)
            onStepSemitonesRequested?.invoke(-1)
        }
        sharpBtn = makeCellButton(sharpDrawable, "Raise pitch 1 semitone") {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            pulseButton(it)
            onStepSemitonesRequested?.invoke(+1)
        }
        translateBtn = makeCellButton(translateDrawable, "Translate lyrics") {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onTranslateRequested?.invoke()
        }

        // Fixed grid coordinates inside expandedSpan x expandedSpan:
        //   Top-Left:  formantBtn   | Top-Right: tuningForkBtn
        //   Bot-Left:  flatBtn      | Bot-Right: sharpBtn
        addView(formantBtn, LayoutParams(cellPx, cellPx).apply {
            leftMargin = 0
            topMargin = 0
        })
        addView(flatBtn, LayoutParams(cellPx, cellPx).apply {
            leftMargin = 0
            topMargin = cellPx + gapPx
        })
        addView(sharpBtn, LayoutParams(cellPx, cellPx).apply {
            leftMargin = cellPx + gapPx
            topMargin = cellPx + gapPx
        })
        // Add tuningForkBtn last so it draws on top during diagonal morph
        addView(tuningForkBtn, LayoutParams(cellPx, cellPx).apply {
            leftMargin = cellPx + gapPx
            topMargin = 0
        })
        // The translate button shares the collapsed slot with the tuningfork button.
        addView(translateBtn, LayoutParams(cellPx, cellPx).apply {
            leftMargin = 0
            topMargin = 0
        })

        applyVisualState()
        applyMorphProgress(0f)
        setCollapsedLayoutBounds()
    }

    /**
     * Apple Music keeps the playback controls alive by resetting an internal hide timer whenever
     * one of its own buttons is touched. Our injected view doesn't get that for free, so surface
     * the interaction phases to the controller, which mirrors the app's O1()/a2() pattern.
     */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onTouchInteractionStart?.invoke()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onTouchInteractionEnd?.invoke()
        }
        return super.dispatchTouchEvent(event)
    }

    fun copyPlacementAndTintFrom(translationsButton: View) {
        setPaddingRelative(
            translationsButton.paddingStart,
            translationsButton.paddingTop,
            translationsButton.paddingEnd,
            translationsButton.paddingBottom
        )
        (translationsButton as? ImageView)?.imageTintList?.let { setButtonTint(it) }
    }

    fun setButtonTint(tint: ColorStateList?) {
        val resolved = tint?.getColorForState(
            intArrayOf(android.R.attr.state_enabled),
            SquircleButtonDrawable.DEFAULT_TRANSLATE_TINT
        ) ?: SquircleButtonDrawable.DEFAULT_TRANSLATE_TINT
        if (tintColor != resolved) {
            tintColor = resolved
            applyVisualState()
        }
    }

    /** Swaps the collapsed slot between the pitch button and the translate button. */
    fun setTranslateMode(enabled: Boolean) {
        if (translateMode == enabled) return
        translateMode = enabled
        if (enabled) {
            morphAnimator?.cancel()
            morphAnimator = null
            isExpanded = false
            morphProgress = 0f
            setCollapsedLayoutBounds()
            applyMorphProgress(0f)
        } else {
            setTranslateLoading(false)
        }
        applyVisualState()
    }

    /** Blinks the translate icon while the translation request runs. */
    fun setTranslateLoading(loading: Boolean) {
        if (translateLoading == loading) return
        translateLoading = loading
        translateBlink?.cancel()
        translateBlink = null
        if (loading) {
            translateBtn.isClickable = false
            translateBlink = ValueAnimator.ofFloat(0.15f, 0.40f).apply {
                duration = 900L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener { anim -> translateBtn.alpha = anim.animatedValue as Float }
                start()
            }
        } else {
            translateBtn.alpha = 1f
            translateBtn.isClickable = translateMode
        }
    }

    fun updateState(
        semitones: Int,
        preserveFormants: Boolean,
        expanded: Boolean,
        pitchActive: Boolean = isPitchActive,
        singleRow: Boolean = isSingleRow,
        animate: Boolean = false
    ) {
        val layoutModeChanged = isSingleRow != singleRow
        currentSemitones = semitones.coerceIn(-12, 12)
        isFormantPreserved = preserveFormants
        isPitchActive = pitchActive
        isSingleRow = singleRow

        if (translateMode) {
            // The translate button owns the slot: the pitch grid stays collapsed and hidden.
            isExpanded = false
            morphProgress = 0f
            setCollapsedLayoutBounds()
            applyVisualState()
            return
        }

        if (animate && expanded != isExpanded) {
            setExpandedAnimated(expanded)
        } else if (expanded != isExpanded || layoutModeChanged) {
            morphAnimator?.cancel()
            morphAnimator = null
            isExpanded = expanded
            morphProgress = if (expanded) 1f else 0f
            if (expanded) setExpandedLayoutBounds() else setCollapsedLayoutBounds()
            applyMorphProgress(morphProgress)
        }
        applyVisualState()
        updateFillProgress()
    }

    private fun setExpandedAnimated(expand: Boolean) {
        if (isExpanded == expand && morphAnimator == null) return
        morphAnimator?.cancel()
        isExpanded = expand
        applyVisualState()

        if (expand) {
            setExpandedLayoutBounds()
        }

        val start = morphProgress
        val end = if (expand) 1f else 0f
        morphAnimator = ValueAnimator.ofFloat(start, end).apply {
            duration = if (expand) 240L else 200L
            interpolator = this@LyricsPitchControlView.interpolator
            addUpdateListener { anim ->
                applyMorphProgress(anim.animatedValue as Float)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    morphAnimator = null
                    applyMorphProgress(end)
                    if (!isExpanded) {
                        setCollapsedLayoutBounds()
                    }
                }
            })
            start()
        }
    }

    private fun applyMorphProgress(p: Float) {
        morphProgress = p
        val step = (cellPx + gapPx).toFloat()

        val boxIsExpanded = (layoutParams?.width ?: 0) > cellPx + paddingStart + paddingEnd || isExpanded || morphAnimator != null
        val tLp = tuningForkBtn.layoutParams as? LayoutParams
        if (isSingleRow) {
            if (tLp != null && (tLp.leftMargin != 0 || tLp.topMargin != 0)) {
                tLp.leftMargin = 0
                tLp.topMargin = 0
                tuningForkBtn.layoutParams = tLp
            }
            tuningForkBtn.translationX = 0f
            tuningForkBtn.translationY = 0f
        } else if (boxIsExpanded) {
            // While 2x2 box is expanded, tuningForkBtn layout sits at Top-Right (step, 0).
            // Collapsed resting spot is Bottom-Left (0, step), so offset by (-step, +step) * (1 - p).
            if (tLp != null && (tLp.leftMargin != step.toInt() || tLp.topMargin != 0)) {
                tLp.leftMargin = step.toInt()
                tLp.topMargin = 0
                tuningForkBtn.layoutParams = tLp
            }
            tuningForkBtn.translationX = -step * (1f - p)
            tuningForkBtn.translationY = step * (1f - p)
        } else {
            if (tLp != null && (tLp.leftMargin != 0 || tLp.topMargin != 0)) {
                tLp.leftMargin = 0
                tLp.topMargin = 0
                tuningForkBtn.layoutParams = tLp
            }
            tuningForkBtn.translationX = 0f
            tuningForkBtn.translationY = 0f
        }

        val subAlpha = ((p - 0.12f) / 0.88f).coerceIn(0f, 1f)
        val subScale = 0.65f + 0.35f * p
        val secondaryVisible = if (p > 0.01f) View.VISIBLE else View.GONE

        formantBtn.visibility = secondaryVisible
        formantBtn.alpha = subAlpha
        formantBtn.scaleX = subScale
        formantBtn.scaleY = subScale
        formantBtn.translationX = if (isSingleRow) -step * 0.45f * (1f - p) else 0f
        formantBtn.translationY = if (isSingleRow) 0f else step * 0.45f * (1f - p)

        flatBtn.visibility = secondaryVisible
        flatBtn.alpha = subAlpha * (if (currentSemitones > -12) 1f else LIMIT_REACHED_ALPHA)
        flatBtn.scaleX = subScale
        flatBtn.scaleY = subScale
        flatBtn.translationX = if (isSingleRow) -step * 0.9f * (1f - p) else 0f
        flatBtn.translationY = 0f

        sharpBtn.visibility = secondaryVisible
        sharpBtn.alpha = subAlpha * (if (currentSemitones < 12) 1f else LIMIT_REACHED_ALPHA)
        sharpBtn.scaleX = subScale
        sharpBtn.scaleY = subScale
        sharpBtn.translationX = if (isSingleRow) -step * 1.35f * (1f - p) else -step * 0.45f * (1f - p)
        sharpBtn.translationY = 0f

        formantBtn.isClickable = isExpanded
        flatBtn.isClickable = isExpanded && currentSemitones > -12
        sharpBtn.isClickable = isExpanded && currentSemitones < 12
    }

    private fun setCollapsedLayoutBounds() {
        val lp = layoutParams ?: return
        val targetW = cellPx + paddingStart + paddingEnd
        val targetH = cellPx + paddingTop + paddingBottom
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            layoutParams = lp
        }
        setCellMargins(tuningForkBtn, 0, 0)
        tuningForkBtn.translationX = 0f
        tuningForkBtn.translationY = 0f
    }

    private fun setExpandedLayoutBounds() {
        val lp = layoutParams ?: return
        val targetW = (if (isSingleRow) expandedRowWidth else expandedGridSpan) + paddingStart + paddingEnd
        val targetH = (if (isSingleRow) cellPx else expandedGridSpan) + paddingTop + paddingBottom
        if (lp.width != targetW || lp.height != targetH) {
            lp.width = targetW
            lp.height = targetH
            layoutParams = lp
        }
        val stepPx = cellPx + gapPx
        if (isSingleRow) {
            setCellMargins(tuningForkBtn, 0, 0)
            setCellMargins(formantBtn, stepPx, 0)
            setCellMargins(flatBtn, stepPx * 2, 0)
            setCellMargins(sharpBtn, stepPx * 3, 0)
        } else {
            setCellMargins(formantBtn, 0, 0)
            setCellMargins(flatBtn, 0, stepPx)
            setCellMargins(sharpBtn, stepPx, stepPx)
            setCellMargins(tuningForkBtn, stepPx, 0)
        }
    }

    private fun setCellMargins(view: View, left: Int, top: Int) {
        val vLp = view.layoutParams as? LayoutParams ?: return
        if (vLp.leftMargin != left || vLp.topMargin != top) {
            vLp.leftMargin = left
            vLp.topMargin = top
            view.layoutParams = vLp
        }
    }

    private fun updateFillProgress() {
        val targetFlat = ((-currentSemitones).coerceAtLeast(0)) / 12f
        val targetSharp = (currentSemitones.coerceAtLeast(0)) / 12f

        if (!isExpanded || morphProgress <= 0.01f) {
            fillAnimator?.cancel()
            fillAnimator = null
            animatedFlatTarget = targetFlat
            animatedSharpTarget = targetSharp
            flatDrawable.fillFraction = targetFlat
            sharpDrawable.fillFraction = targetSharp
            flatBtn.invalidate()
            sharpBtn.invalidate()
            return
        }

        if (animatedFlatTarget == targetFlat && animatedSharpTarget == targetSharp && fillAnimator != null) {
            return
        }
        fillAnimator?.cancel()
        animatedFlatTarget = targetFlat
        animatedSharpTarget = targetSharp

        val startFlat = flatDrawable.fillFraction
        val startSharp = sharpDrawable.fillFraction
        if (startFlat == targetFlat && startSharp == targetSharp) return

        fillAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 140L
            interpolator = this@LyricsPitchControlView.interpolator
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                flatDrawable.fillFraction = startFlat + (targetFlat - startFlat) * t
                sharpDrawable.fillFraction = startSharp + (targetSharp - startSharp) * t
                flatBtn.invalidate()
                sharpBtn.invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    fillAnimator = null
                }
            })
            start()
        }
    }

    private fun applyVisualState() {
        translateDrawable.tintColor = tintColor
        translateBtn.visibility = if (translateMode) View.VISIBLE else View.GONE
        translateBtn.isClickable = translateMode && !translateLoading
        tuningForkBtn.visibility = if (translateMode) View.GONE else View.VISIBLE

        tuningForkDrawable.isActiveIcon = isPitchActive
        tuningForkDrawable.tintColor = tintColor
        // Solid "enabled" badge style while the grid is expanded, and also while collapsed with
        // pitch shifting still applied, so the collapsed button reads as engaged.
        tuningForkDrawable.selectedStyle = isExpanded || isPitchActive
        tuningForkBtn.invalidate()

        formantDrawable.tintColor = tintColor
        formantDrawable.selectedStyle = isFormantPreserved
        formantBtn.invalidate()

        flatDrawable.tintColor = tintColor
        flatDrawable.selectedStyle = false
        flatBtn.alpha = if (morphProgress > 0.01f) {
            val base = ((morphProgress - 0.12f) / 0.88f).coerceIn(0f, 1f)
            base * (if (currentSemitones > -12) 1f else LIMIT_REACHED_ALPHA)
        } else 0f
        flatBtn.isClickable = isExpanded && currentSemitones > -12
        flatBtn.invalidate()

        sharpDrawable.tintColor = tintColor
        sharpDrawable.selectedStyle = false
        sharpBtn.alpha = if (morphProgress > 0.01f) {
            val base = ((morphProgress - 0.12f) / 0.88f).coerceIn(0f, 1f)
            base * (if (currentSemitones < 12) 1f else LIMIT_REACHED_ALPHA)
        } else 0f
        sharpBtn.isClickable = isExpanded && currentSemitones < 12
        sharpBtn.invalidate()
    }

    private fun makeCellButton(drawable: Drawable, desc: String, onClick: (View) -> Unit): ImageView =
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_XY
            setImageDrawable(drawable)
            contentDescription = desc
            isClickable = true
            isFocusable = true
            setOnClickListener(onClick)
        }

    private fun pulseButton(v: View) {
        v.animate().cancel()
        v.scaleX = 0.88f
        v.scaleY = 0.88f
        v.animate().scaleX(1f).scaleY(1f).setDuration(140L).start()
    }

    companion object {
        private const val LIMIT_REACHED_ALPHA = 0.52f
    }
}
