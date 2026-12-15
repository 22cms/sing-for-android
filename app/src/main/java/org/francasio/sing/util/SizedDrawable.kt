package org.francasio.sing.util

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Rect
import android.graphics.drawable.Drawable

/** Wraps a drawable with a fixed intrinsic size while forwarding drawing and tinting. */
class SizedDrawable(
    private val delegate: Drawable,
    private val intrinsicW: Int,
    private val intrinsicH: Int
) : Drawable() {
    override fun getIntrinsicWidth(): Int = intrinsicW
    override fun getIntrinsicHeight(): Int = intrinsicH
    override fun draw(canvas: Canvas) {
        delegate.bounds = bounds
        delegate.draw(canvas)
    }
    override fun setAlpha(alpha: Int) { delegate.alpha = alpha }
    override fun setColorFilter(colorFilter: ColorFilter?) { delegate.colorFilter = colorFilter }
    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.UNKNOWN", "android.graphics.PixelFormat"))
    @Suppress("DEPRECATION")
    override fun getOpacity(): Int = delegate.opacity
    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        delegate.bounds = bounds
    }
}
