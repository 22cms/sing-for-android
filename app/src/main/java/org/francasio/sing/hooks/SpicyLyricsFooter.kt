package org.francasio.sing.hooks

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextPaint
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.AbsoluteSizeSpan
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.TextView
import org.francasio.sing.R
import org.francasio.sing.lyrics.SpicyCredit
import org.francasio.sing.util.ModuleResources
import java.util.WeakHashMap

/**
 * The Spicy Lyrics credit, drawn right below Apple Music's own "Written by:" footer.
 *
 * The footer is part of the same TextView, so it takes the same font, size, colour and alpha.
 * The credit line below it uses the smaller size of Apple's disclaimer line. Names that link
 * to a profile keep the text colour and are underlined only.
 *
 * Apple Music binds the row through a deferred data binding, so the text is set after the
 * bind call returns. A text watcher puts the footer back whenever the host writes the row,
 * also for rows without "Written by:" names.
 */
object SpicyLyricsFooter {
    private val credits = WeakHashMap<TextView, SpicyCredit?>()
    private val watched = WeakHashMap<TextView, Boolean>()
    private val visibilityWatched = WeakHashMap<TextView, Boolean>()
    private val updating = WeakHashMap<TextView, Boolean>()
    private val rendered = WeakHashMap<TextView, CharSequence>()
    private val originals = WeakHashMap<TextView, CharSequence>()
    private val originalDirections = WeakHashMap<TextView, Int>()
    private val originalHighlights = WeakHashMap<TextView, Int>()

    fun apply(view: TextView, credit: SpicyCredit?) {
        credits[view] = credit
        if (watched[view] != true) {
            watched[view] = true
            view.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (updating[view] == true) return
                    render(view, credits[view])
                }
            })
        }
        if (credit != null) watchVisibility(view)
        render(view, credit)
    }

    /**
     * Apple's binding first decides that the writers line is empty and hides it. Keep the
     * line visible while a Spicy credit is shown, including after the deferred binding and
     * row reuse.
     */
    private fun watchVisibility(view: TextView) {
        if (visibilityWatched[view] == true) return
        visibilityWatched[view] = true
        val preDraw = ViewTreeObserver.OnPreDrawListener {
            val credit = credits[view]
            if (credit != null) {
                if (view.visibility != View.VISIBLE) {
                    // The host hid the writers line: its text belongs to an earlier row.
                    updating[view] = true
                    try {
                        view.text = ""
                    } finally {
                        updating[view] = false
                    }
                    originals[view] = ""
                    rendered.remove(view)
                    view.visibility = View.VISIBLE
                    render(view, credit)
                } else {
                    val expected = rendered[view]
                    if (expected == null || view.text?.toString() != expected.toString()) {
                        render(view, credit)
                    }
                }
            }
            true
        }
        val attach = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                try {
                    v.viewTreeObserver.addOnPreDrawListener(preDraw)
                } catch (_: Throwable) {
                }
            }

            override fun onViewDetachedFromWindow(v: View) {
                try {
                    v.viewTreeObserver.removeOnPreDrawListener(preDraw)
                } catch (_: Throwable) {
                }
            }
        }
        view.addOnAttachStateChangeListener(attach)
        if (view.isAttachedToWindow) {
            try {
                view.viewTreeObserver.addOnPreDrawListener(preDraw)
            } catch (_: Throwable) {
            }
        }
    }

    private fun render(view: TextView, credit: SpicyCredit?) {
        if (updating[view] == true) return
        val current = view.text ?: ""
        val previous = rendered[view]
        val showsFooter = previous != null && current.toString() == previous.toString()
        val base = if (showsFooter) originals[view] ?: current else current

        if (credit == null) {
            if (showsFooter) {
                updating[view] = true
                try {
                    view.text = base
                } finally {
                    updating[view] = false
                }
            }
            view.movementMethod = null
            originalHighlights.remove(view)?.let { color -> view.highlightColor = color }
            originalDirections.remove(view)?.let { direction ->
                if (view.textDirection != direction) view.textDirection = direction
            }
            rendered.remove(view)
            originals.remove(view)
            return
        }

        // Apple's layout uses any-RTL direction. One RTL character in a name would flip the
        // whole paragraph and scramble the labels, so force LTR while the footer is shown.
        if (originalDirections[view] == null) originalDirections[view] = view.textDirection
        if (view.textDirection != View.TEXT_DIRECTION_LTR) {
            view.textDirection = View.TEXT_DIRECTION_LTR
        }

        originals[view] = base
        val builder = SpannableStringBuilder(base)
        val context = view.context
        builder.append('\n')
        val footerStart = builder.length
        builder.append(moduleString(context, R.string.lyrics_source_spicy_footer, "Lyrics from Spicy Lyrics"))
        val footerEnd = builder.length
        builder.append('\n')
        val creditStart = builder.length
        builder.append(moduleString(context, R.string.lyrics_source_credit_uploaded_by, "Uploaded by"))
        builder.append(' ')
        appendName(builder, context, credit.uploaderName, credit.uploaderUrl, view.currentTextColor)
        if (credit.makerName != null) {
            builder.append(moduleString(context, R.string.lyrics_source_credit_made_by, ", made by"))
            builder.append(' ')
            appendName(builder, context, credit.makerName, credit.makerUrl, view.currentTextColor)
        }
        val secondaryPx = disclaimerSizePx(view) ?: TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            15f,
            view.resources.displayMetrics
        )
        builder.setSpan(
            StyleSpan(Typeface.BOLD),
            footerStart,
            footerEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        builder.setSpan(
            AbsoluteSizeSpan(secondaryPx.toInt()),
            creditStart,
            builder.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        updating[view] = true
        try {
            view.text = builder
        } finally {
            updating[view] = false
        }
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        if (!originalHighlights.containsKey(view)) {
            originalHighlights[view] = view.highlightColor
        }
        view.movementMethod = LinkMovementMethod.getInstance()
        view.highlightColor = Color.TRANSPARENT
        rendered[view] = builder
    }

    private fun appendName(
        builder: SpannableStringBuilder,
        context: Context,
        name: String,
        url: String?,
        color: Int
    ) {
        val start = builder.length
        // Keep an RTL name from reordering the label, spaces or following text around it.
        builder.append('\u2068')
        builder.append(name)
        builder.append('\u2069')
        if (url == null) return
        builder.setSpan(
            object : ClickableSpan() {
                override fun onClick(widget: View) {
                    openUrl(widget.context, url)
                }

                override fun updateDrawState(ds: TextPaint) {
                    // No blue or theme link colour: keep the footer colour, underline only.
                    ds.color = color
                    ds.isUnderlineText = true
                }
            },
            start + 1,
            start + 1 + name.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    private fun disclaimerSizePx(view: TextView): Float? {
        val id = view.resources.getIdentifier("disclaimer_text", "id", "com.apple.android.music")
        if (id == 0) return null
        val disclaimer = (view.parent as? ViewGroup)?.findViewById<TextView>(id) ?: return null
        return disclaimer.textSize.takeIf { it > 0f }
    }

    private fun moduleString(context: Context, id: Int, fallback: String): String {
        val value = runCatching {
            ModuleResources.get(context)?.getString(id)
        }.getOrNull()
        return if (value.isNullOrEmpty()) fallback else value
    }

    private fun openUrl(context: Context, url: String) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (_: Throwable) {
        }
    }
}
