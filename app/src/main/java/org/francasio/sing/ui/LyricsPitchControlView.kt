package org.francasio.sing.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.util.Xml
import android.util.Log
import android.view.View
import org.francasio.sing.R
import org.xmlpull.v1.XmlPullParser
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.core.graphics.PathParser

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

    private val tuningForkDrawable: SquircleButtonDrawable
    private val formantDrawable: SquircleButtonDrawable
    private val flatDrawable: SquircleButtonDrawable
    private val sharpDrawable: SquircleButtonDrawable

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

    private data class GlyphPathSpec(
        val pathData: String,
        val strokeWidth96: Float = 0f,
        val roundJoin: Boolean = false,
        val roundCap: Boolean = false,
        val translateX96: Float = 0f,
        val translateY96: Float = 0f,
        /**
         * Optional 6-float affine matrix (Android Matrix values layout) pre-applied in the 96px
         * glyph space. Used to flatten VectorDrawable group transforms (rotation/scale/translate).
         * When set, [translateX96]/[translateY96] are ignored (the matrix already includes them).
         */
        val preMatrix: FloatArray? = null,
        /** True for open paths that must render as stroke only (no fill). */
        val strokeOnly: Boolean = false,
        /** Extra alpha multiplier (VectorDrawable strokeAlpha/fillAlpha), 0..1. */
        val glyphAlpha: Float = 1f
    )

    private class CompiledGlyph(spec: GlyphPathSpec) {
        val basePath: Path = PathParser.createPathFromPathData(spec.pathData).apply {
            val pre = spec.preMatrix
            if (pre != null && pre.size >= 6) {
                val m = Matrix().apply {
                    setValues(
                        floatArrayOf(
                            pre[0], pre[1], pre[2],
                            pre[3], pre[4], pre[5],
                            0f, 0f, 1f
                        )
                    )
                }
                transform(m, this)
            } else if (spec.translateX96 != 0f || spec.translateY96 != 0f) {
                offset(spec.translateX96, spec.translateY96)
            }
        }
        val scaledPath = Path()
        val strokeWidth96 = spec.strokeWidth96
        val roundJoin = spec.roundJoin
        val roundCap = spec.roundCap
        val strokeOnly = spec.strokeOnly
        val glyphAlpha = spec.glyphAlpha
    }

    /**
     * Renders Apple Music's exact 36dp squircle badge, with either translucent 0.18 background +
     * tinted vector glyph (unselected) or solid background with DST_OUT punched-out glyph (selected).
     */
    private class SquircleButtonDrawable(
        private val sizePx: Int,
        glyphSpecs: List<GlyphPathSpec>,
        activeGlyphSpecs: List<GlyphPathSpec>? = null
    ) : Drawable() {

        var selectedStyle: Boolean = false
        /** When true, draws the alternate (excited) glyph set instead of the default one. */
        var isActiveIcon: Boolean = false
        var fillFraction: Float = 0f
        var fillFromTop: Boolean = false
        var tintColor: Int = DEFAULT_TRANSLATE_TINT
        private var drawableAlpha: Int = 255
        private val clipRect = RectF()

        private val baseSquirclePath: Path = PathParser.createPathFromPathData(APPLE_SQUIRCLE_PATH_DATA)
        private val scaledSquirclePath = Path()
        private val compiledGlyphs = glyphSpecs.map(::CompiledGlyph)
        private val compiledActiveGlyphs = activeGlyphSpecs?.map(::CompiledGlyph)
        private val scaleMatrix = Matrix()
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
        }
        private val boundsF = RectF()
        private var glyphScale = 1f

        override fun getIntrinsicWidth(): Int = sizePx
        override fun getIntrinsicHeight(): Int = sizePx

        override fun onBoundsChange(bounds: Rect) {
            super.onBoundsChange(bounds)
            boundsF.set(bounds)
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w > 0f && h > 0f) {
                scaleMatrix.reset()
                scaleMatrix.setScale(w / 36f, h / 36f)
                scaleMatrix.postTranslate(bounds.left.toFloat(), bounds.top.toFloat())
                baseSquirclePath.transform(scaleMatrix, scaledSquirclePath)

                val insetX = w * 0.14f
                val insetY = h * 0.14f
                val drawW = w - 2f * insetX
                val drawH = h - 2f * insetY
                glyphScale = minOf(drawW, drawH) / 96f
                scaleMatrix.reset()
                scaleMatrix.setScale(glyphScale, glyphScale)
                scaleMatrix.postTranslate(bounds.left + insetX, bounds.top + insetY)
                for (glyph in compiledGlyphs) {
                    glyph.basePath.transform(scaleMatrix, glyph.scaledPath)
                }
                for (glyph in compiledActiveGlyphs ?: emptyList()) {
                    glyph.basePath.transform(scaleMatrix, glyph.scaledPath)
                }
            }
        }

        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val effectiveFill = if (selectedStyle) 1f else fillFraction.coerceIn(0f, 1f)
            val h = boundsF.height()

            if (effectiveFill <= 0.001f) {
                drawUnselected(canvas)
                return
            }
            if (effectiveFill >= 0.999f) {
                drawSelected(canvas)
                return
            }

            // Partial fill: split into disjoint unfilled and filled clips so DST_OUT glyph punch
            // stays transparent rather than showing the underlying unselected glyph.
            val splitY = if (fillFromTop) boundsF.top + h * effectiveFill else boundsF.bottom - h * effectiveFill

            if (fillFromTop) {
                clipRect.set(boundsF.left, splitY, boundsF.right, boundsF.bottom)
            } else {
                clipRect.set(boundsF.left, boundsF.top, boundsF.right, splitY)
            }
            val unfilledSave = canvas.save()
            canvas.clipRect(clipRect)
            drawUnselected(canvas)
            canvas.restoreToCount(unfilledSave)

            if (fillFromTop) {
                clipRect.set(boundsF.left, boundsF.top, boundsF.right, splitY)
            } else {
                clipRect.set(boundsF.left, splitY, boundsF.right, boundsF.bottom)
            }
            val filledSave = canvas.save()
            canvas.clipRect(clipRect)
            drawSelected(canvas)
            canvas.restoreToCount(filledSave)
        }

        private fun drawSelected(canvas: Canvas) {
            val outer = canvas.saveLayer(boundsF, null)
            bgPaint.color = modulateColor(tintColor, 1f)
            canvas.drawPath(scaledSquirclePath, bgPaint)

            for (glyph in activeGlyphs()) {
                configureStrokeAndFill(clearPaint, glyph)
                clearPaint.color = applyGlyphAlpha(Color.WHITE, glyph)
                canvas.drawPath(glyph.scaledPath, clearPaint)
            }
            canvas.restoreToCount(outer)
        }

        private fun drawUnselected(canvas: Canvas) {
            bgPaint.color = modulateColor(tintColor, 0.18f)
            canvas.drawPath(scaledSquirclePath, bgPaint)

            val fgColor = modulateColor(tintColor, 1f)
            for (glyph in activeGlyphs()) {
                configureStrokeAndFill(glyphPaint, glyph)
                glyphPaint.color = applyGlyphAlpha(fgColor, glyph)
                canvas.drawPath(glyph.scaledPath, glyphPaint)
            }
        }

        private fun activeGlyphs(): List<CompiledGlyph> =
            if (isActiveIcon && compiledActiveGlyphs != null) compiledActiveGlyphs!! else compiledGlyphs

        private fun applyGlyphAlpha(base: Int, glyph: CompiledGlyph): Int =
            if (glyph.glyphAlpha >= 1f) base
            else ((Color.alpha(base) * glyph.glyphAlpha).toInt().coerceIn(0, 255) shl 24) or (base and 0x00FFFFFF)

        private fun configureStrokeAndFill(paint: Paint, glyph: CompiledGlyph) {
            if (glyph.strokeWidth96 > 0f) {
                paint.style = if (glyph.strokeOnly) Paint.Style.STROKE else Paint.Style.FILL_AND_STROKE
                paint.strokeWidth = glyph.strokeWidth96 * glyphScale
                paint.strokeJoin = if (glyph.roundJoin) Paint.Join.ROUND else Paint.Join.MITER
                paint.strokeCap = if (glyph.roundCap) Paint.Cap.ROUND else Paint.Cap.BUTT
            } else {
                paint.style = Paint.Style.FILL
            }
        }

        private fun modulateColor(baseArgb: Int, factor: Float): Int {
            val a = (Color.alpha(baseArgb) * (drawableAlpha / 255f) * factor).toInt().coerceIn(0, 255)
            return (baseArgb and 0x00FFFFFF) or (a shl 24)
        }

        override fun setAlpha(alpha: Int) {
            drawableAlpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bgPaint.colorFilter = colorFilter
            glyphPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object {
            // Apple Music @color/white_alpha_45 (@color/player_vibrant_secondary)
            const val DEFAULT_TRANSLATE_TINT = 0x73FFFFFF
            private const val APPLE_SQUIRCLE_PATH_DATA =
                "M12.819,-0L23.181,0C27.638,-0 29.255,0.464 30.884,1.336C32.514,2.207 33.793,3.486 34.664,5.116C35.536,6.745 36,8.362 36,12.819L36,23.181C36,27.638 35.536,29.255 34.664,30.884C33.793,32.514 32.514,33.793 30.884,34.664C29.255,35.536 27.638,36 23.181,36L12.819,36C8.362,36 6.745,35.536 5.116,34.664C3.486,33.793 2.207,32.514 1.336,30.884C0.464,29.255 0,27.638 -0,23.181L0,12.819C-0,8.362 0.464,6.745 1.336,5.116C2.207,3.486 3.486,2.207 5.116,1.336C6.745,0.464 8.362,0 12.819,-0Z"
        }
    }

    companion object {
        private const val LIMIT_REACHED_ALPHA = 0.52f

        private fun parseVectorGlyphs(context: android.content.Context, resId: Int): List<GlyphPathSpec> {
            val result = mutableListOf<GlyphPathSpec>()
            val moduleRes = try {
                val path = org.francasio.sing.SingXposedEntry.resolvedModulePath
                if (path.isNullOrEmpty()) throw IllegalStateException("resolvedModulePath is empty")
                val assetManager = android.content.res.AssetManager::class.java.getDeclaredConstructor().newInstance() as android.content.res.AssetManager
                val addAssetPath = assetManager.javaClass.getMethod("addAssetPath", String::class.java)
                val cookie = addAssetPath.invoke(assetManager, path) as? Int ?: 0
                if (cookie == 0) throw IllegalStateException("addAssetPath failed for $path")
                android.content.res.Resources(assetManager, context.resources.displayMetrics, context.resources.configuration)
            } catch (t: Throwable) {
                Log.e("LyricsPitch", "moduleRes load failed", t)
                null
            }
            val res = moduleRes ?: return emptyList()
            Log.d("LyricsPitch", "moduleRes=${moduleRes != null} res=$resId")
            val parser = res.getXml(resId)
            fun attr(name: String): String? {
                for (i in 0 until parser.attributeCount) {
                    if (parser.getAttributeName(i) == name) return parser.getAttributeValue(i)
                }
                return null
            }
            val matrixStack = mutableListOf(Matrix())
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name) {
                            "group" -> {
                                val sx = attr( "scaleX")?.toFloatOrNull() ?: 1f
                                val sy = attr( "scaleY")?.toFloatOrNull() ?: 1f
                                val rot = attr( "rotation")?.toFloatOrNull() ?: 0f
                                val tx = attr( "translateX")?.toFloatOrNull() ?: 0f
                                val ty = attr( "translateY")?.toFloatOrNull() ?: 0f
                                val px = attr( "pivotX")?.toFloatOrNull() ?: 0f
                                val py = attr( "pivotY")?.toFloatOrNull() ?: 0f
                                val m = Matrix()
                                m.postTranslate(-px, -py)
                                m.postScale(sx, sy)
                                m.postRotate(rot)
                                m.postTranslate(px, py)
                                m.postTranslate(tx, ty)
                                val parent = matrixStack.last()
                                val combined = Matrix(parent)
                                combined.preConcat(m)
                                matrixStack.add(combined)
                            }
                            "path" -> {
                                val pathData = attr("pathData")
                                if (pathData == null) { eventType = parser.next(); continue }
                                val strokeWidth = attr( "strokeWidth")?.toFloatOrNull() ?: 0f
                                val strokeAlpha = attr( "strokeAlpha")?.toFloatOrNull() ?: 1f
                                val fillAlpha = attr( "fillAlpha")?.toFloatOrNull() ?: 1f
                                val strokeLineCap = attr( "strokeLineCap")
                                val strokeLineJoin = attr( "strokeLineJoin")
                                val fillColor = attr( "fillColor")
                                val strokeOnly = fillColor == null || fillColor == "#00000000" || fillColor == "none" || fillAlpha == 0f
                                val m = matrixStack.lastOrNull() ?: Matrix()
                                val vals = FloatArray(9)
                                m.getValues(vals)
                                val pre = floatArrayOf(vals[0], vals[1], vals[2], vals[3], vals[4], vals[5])
                                result.add(
                                    GlyphPathSpec(
                                        pathData = pathData,
                                        strokeWidth96 = strokeWidth,
                                        roundJoin = strokeLineJoin == "round",
                                        roundCap = strokeLineCap == "round",
                                        preMatrix = pre,
                                        strokeOnly = strokeOnly,
                                        glyphAlpha = if (strokeOnly) strokeAlpha else fillAlpha
                                    )
                                )
                            }
                            else -> { }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "group" && matrixStack.size > 1) matrixStack.removeAt(matrixStack.lastIndex)
                    }
                    else -> { }
                }
                eventType = parser.next()
            }
            parser.close()
            Log.d("LyricsPitch", "parseVectorGlyphs res=$resId count=${result.size}")
            return result
        }
    }
}
