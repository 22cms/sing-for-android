package org.francasio.sing.ui

import android.content.Context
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
import android.util.Log
import android.util.Xml
import androidx.core.graphics.PathParser
import org.francasio.sing.util.ModuleResources
import org.xmlpull.v1.XmlPullParser

/**
 * Apple Music's squircle badge, shared by every in-player control the module adds.
 *
 * The pitch buttons draw it with a translucent background plus a tinted vector glyph, or a
 * solid background with the glyph punched out when the control is engaged. The icon of each
 * badge comes from the module's own vector drawables, flattened into paths so the glow and the
 * fill can be drawn in Apple's exact 36dp shape.
 */
internal data class GlyphPathSpec(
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

internal class CompiledGlyph(spec: GlyphPathSpec) {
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
internal class SquircleButtonDrawable(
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

/**
 * Reads a module vector drawable as flat paths, in the 96px space of the vectors, so it can be
 * drawn inside a squircle at any size.
 */
internal fun parseVectorGlyphs(context: Context, name: String): List<GlyphPathSpec> {
    val result = mutableListOf<GlyphPathSpec>()
    val res = ModuleResources.get(context) ?: return emptyList()
    val resId = ModuleResources.getIdentifier(res, name, "drawable")
    if (resId == 0) return emptyList()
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
                        val sx = attr("scaleX")?.toFloatOrNull() ?: 1f
                        val sy = attr("scaleY")?.toFloatOrNull() ?: 1f
                        val rot = attr("rotation")?.toFloatOrNull() ?: 0f
                        val tx = attr("translateX")?.toFloatOrNull() ?: 0f
                        val ty = attr("translateY")?.toFloatOrNull() ?: 0f
                        val px = attr("pivotX")?.toFloatOrNull() ?: 0f
                        val py = attr("pivotY")?.toFloatOrNull() ?: 0f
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
                        if (pathData == null) {
                            eventType = parser.next()
                            continue
                        }
                        val strokeWidth = attr("strokeWidth")?.toFloatOrNull() ?: 0f
                        val strokeAlpha = attr("strokeAlpha")?.toFloatOrNull() ?: 1f
                        val fillAlpha = attr("fillAlpha")?.toFloatOrNull() ?: 1f
                        val strokeLineCap = attr("strokeLineCap")
                        val strokeLineJoin = attr("strokeLineJoin")
                        val fillColor = attr("fillColor")
                        val strokeOnly = fillColor == null || fillColor == "#00000000" ||
                            fillColor == "none" || fillAlpha == 0f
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
                    else -> Unit
                }
            }
            XmlPullParser.END_TAG -> {
                if (parser.name == "group" && matrixStack.size > 1) matrixStack.removeAt(matrixStack.lastIndex)
            }
            else -> Unit
        }
        eventType = parser.next()
    }
    parser.close()
    Log.d("LyricsPitch", "parseVectorGlyphs res=$resId count=${result.size}")
    return result
}