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
import org.francasio.sing.lyrics.SpicyCredit
import org.francasio.sing.util.ModuleResources
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * The third-party lyrics source footer, drawn right below Apple Music's own "Written by:"
 * footer.
 *
 * The footer is part of the same TextView, so it takes the same font, size, colour and alpha.
 * Only the "Lyrics from:" label is bold; the source name stays in the normal weight. For
 * Spicy Lyrics, the uploader and maker credit line below it uses the smaller size of Apple's
 * disclaimer line. Names that link to a profile keep the text colour and are underlined only.
 *
 * Apple Music binds the row through a deferred data binding, so the text is set after the
 * bind call returns. A text watcher puts the footer back whenever the host writes the row,
 * also for rows without "Written by:" names.
 */
object LyricsSourceFooter {
    /** What the footer shows: the source label and, for Spicy Lyrics, its uploader credit. */
    data class Footer(
        val source: String,
        val credit: SpicyCredit? = null
    )

    private val states = WeakHashMap<TextView, ViewState>()

    /** All per-row state for one host TextView. Never holds the view strongly. */
    private class ViewState {
        var footer: Footer? = null
        var watcherInstalled = false
        var visibilityWatched = false
        var updating = false
        var rendered: CharSequence? = null
        var original: CharSequence? = null
        var originalDirection: Int? = null
        var originalHighlight: Int? = null
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var preDrawObserver: WeakReference<ViewTreeObserver>? = null
        var preDrawRegistered = false
        var attachListener: View.OnAttachStateChangeListener? = null
    }

    private fun stateOf(view: TextView): ViewState =
        states.getOrPut(view) { ViewState() }

    fun apply(view: TextView, footer: Footer?) {
        val state = stateOf(view)
        state.footer = footer
        if (!state.watcherInstalled) {
            state.watcherInstalled = true
            val viewRef = WeakReference(view)
            view.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val target = viewRef.get() ?: return
                    val currentState = states[target] ?: return
                    if (currentState.updating) return
                    render(target, currentState.footer)
                }
            })
        }
        if (footer != null) watchVisibility(view, state)
        render(view, footer)
    }

    /**
     * Apple's binding first decides that the writers line is empty and hides it. Keep the
     * line visible while a source footer is shown, including after the deferred binding and
     * row reuse.
     */
    private fun watchVisibility(view: TextView, state: ViewState) {
        if (!state.visibilityWatched) {
            state.visibilityWatched = true
            val viewRef = WeakReference(view)
            val preDraw = ViewTreeObserver.OnPreDrawListener {
                val target = viewRef.get()
                if (target != null) {
                    val currentState = states[target]
                    val footer = currentState?.footer
                    if (currentState != null && footer != null) {
                        if (target.visibility != View.VISIBLE) {
                            // The host hid the writers line: its text belongs to an earlier row.
                            currentState.updating = true
                            try {
                                target.text = ""
                            } finally {
                                currentState.updating = false
                            }
                            currentState.original = ""
                            currentState.rendered = null
                            target.visibility = View.VISIBLE
                            render(target, footer)
                        } else {
                            val expected = currentState.rendered
                            if (expected == null || target.text?.toString() != expected.toString()) {
                                render(target, footer)
                            }
                        }
                    }
                }
                true
            }
            state.preDrawListener = preDraw
            val attach = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    val target = v as? TextView ?: return
                    val currentState = states[target] ?: return
                    registerPreDraw(target, currentState)
                }

                override fun onViewDetachedFromWindow(v: View) {
                    val target = v as? TextView ?: return
                    val currentState = states[target] ?: return
                    unregisterPreDraw(target, currentState)
                }
            }
            state.attachListener = attach
            view.addOnAttachStateChangeListener(attach)
        }
        if (view.isAttachedToWindow) registerPreDraw(view, state)
    }

    private fun registerPreDraw(view: TextView, state: ViewState) {
        if (state.preDrawRegistered) return
        val listener = state.preDrawListener ?: return
        try {
            val observer = view.viewTreeObserver
            observer.addOnPreDrawListener(listener)
            state.preDrawObserver = WeakReference(observer)
            state.preDrawRegistered = true
        } catch (_: Throwable) {
        }
    }

    private fun unregisterPreDraw(view: TextView, state: ViewState) {
        val listener = state.preDrawListener
        if (state.preDrawRegistered && listener != null) {
            try {
                val observer = state.preDrawObserver?.get() ?: view.viewTreeObserver
                observer.removeOnPreDrawListener(listener)
            } catch (_: Throwable) {
            }
        }
        state.preDrawObserver = null
        state.preDrawRegistered = false
    }

    private fun render(view: TextView, footer: Footer?) {
        val state = stateOf(view)
        if (state.updating) return
        val current = view.text ?: ""
        val previous = state.rendered
        val showsFooter = previous != null && current.toString() == previous.toString()
        val base = if (showsFooter) state.original ?: current else current

        if (footer == null) {
            if (showsFooter) {
                state.updating = true
                try {
                    view.text = base
                } finally {
                    state.updating = false
                }
            }
            view.movementMethod = null
            state.originalHighlight?.let { color -> view.highlightColor = color }
            state.originalHighlight = null
            state.originalDirection?.let { direction ->
                if (view.textDirection != direction) view.textDirection = direction
            }
            state.originalDirection = null
            state.rendered = null
            state.original = null
            return
        }

        // Apple's layout uses any-RTL direction. One RTL character in a name would flip the
        // whole paragraph and scramble the labels, so force LTR while the footer is shown.
        if (state.originalDirection == null) state.originalDirection = view.textDirection
        if (view.textDirection != View.TEXT_DIRECTION_LTR) {
            view.textDirection = View.TEXT_DIRECTION_LTR
        }

        state.original = base
        val builder = SpannableStringBuilder(base)
        val context = view.context
        // Leave a blank line between Apple's "Written by:" line and the source footer.
        if (base.isNotEmpty()) builder.append("\n\n")

        val footerStart = builder.length
        val template = moduleString(context, "lyrics_source_row", "Lyrics from: %1\$s")
        val placeholder = "%1\$s"
        val placeholderAt = template.indexOf(placeholder)
        val prefix = if (placeholderAt >= 0) {
            template.substring(0, placeholderAt)
        } else {
            "$template "
        }
        val suffix = if (placeholderAt >= 0) {
            template.substring(placeholderAt + placeholder.length)
        } else {
            ""
        }
        builder.append(prefix)
        val labelEnd = footerStart + prefix.trimEnd().length
        builder.append(footer.source)
        builder.append(suffix)

        val credit = footer.credit
        var creditStart = 0
        if (credit != null) {
            builder.append('\n')
            creditStart = builder.length
            builder.append(moduleString(context, "lyrics_source_credit_uploaded_by", "Uploaded by"))
            builder.append(' ')
            appendName(builder, context, credit.uploaderName, credit.uploaderUrl, view.currentTextColor)
            if (credit.makerName != null) {
                builder.append(moduleString(context, "lyrics_source_credit_made_by", ", made by"))
                builder.append(' ')
                appendName(builder, context, credit.makerName, credit.makerUrl, view.currentTextColor)
            }
        }

        builder.setSpan(
            StyleSpan(Typeface.BOLD),
            footerStart,
            labelEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        if (credit != null) {
            val secondaryPx = disclaimerSizePx(view) ?: TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP,
                15f,
                view.resources.displayMetrics
            )
            builder.setSpan(
                AbsoluteSizeSpan(secondaryPx.toInt()),
                creditStart,
                builder.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        state.updating = true
        try {
            view.text = builder
        } finally {
            state.updating = false
        }
        if (view.visibility != View.VISIBLE) view.visibility = View.VISIBLE
        if (state.originalHighlight == null) {
            state.originalHighlight = view.highlightColor
        }
        view.movementMethod = LinkMovementMethod.getInstance()
        view.highlightColor = Color.TRANSPARENT
        state.rendered = builder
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
        val id = org.francasio.sing.util.HostResources.id(view.resources, "disclaimer_text")
        if (id == 0) return null
        val disclaimer = (view.parent as? ViewGroup)?.findViewById<TextView>(id) ?: return null
        return disclaimer.textSize.takeIf { it > 0f }
    }

    private fun moduleString(context: Context, name: String, fallback: String): String {
        val value = runCatching {
            ModuleResources.getString(context, name)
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
