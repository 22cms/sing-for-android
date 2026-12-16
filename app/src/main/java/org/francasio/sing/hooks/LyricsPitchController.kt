package org.francasio.sing.hooks

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.content.Context
import android.os.Handler
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.TextView
import org.francasio.sing.audio.SingAudioProcessor
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.LyricsPitchControlView
import org.francasio.sing.util.MusicKeyHelper
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference

/**
 * Coordinates the in-player Pitch Shift button/2x2 grid in `PlayerLyricsViewFragment` and keeps the
 * Sing status badge unfaded with key/shift notation while pitch shifting is active.
 */
class LyricsPitchController(
    private val mainHandler: Handler,
    private val audioProcessorProvider: () -> SingAudioProcessor?,
    private val logInfo: (String) -> Unit,
    /** True when the words on screen can be translated into the system language. */
    private val canOfferTranslation: () -> Boolean = { false },
    /** Starts the translation of the words on screen. */
    private val onGenerateTranslation: () -> Unit = {}
) {
    companion object {
        private const val TARGET_PACKAGE = "com.apple.android.music"
        private const val MODULE_PACKAGE = "org.francasio.sing"
        private const val PITCH_VIEW_TAG = "apple_sing_pitch_ctrl"

        // PlayerLyricsViewFragment's controls auto-hide: a Handler message + 3 s timeout.
        // The message is an app resource; look it up by name so resource renumbering can't break it.
        private const val CONTROLS_HIDE_TIMER_MESSAGE_NAME = "message_start_player_controls_fade_timer"
        private const val CONTROLS_HIDE_TIMER_MESSAGE_FALLBACK = 2131363707 // 7.0.x value
        private const val CONTROLS_HIDE_TIMEOUT_MS = 3000L
    }

    private var classLoader: ClassLoader? = null
    private var fragmentRef: WeakReference<Any>? = null
    private var translationsButtonRef: WeakReference<View>? = null
    private var isTranslating = false
    private var pitchControlViewRef: WeakReference<LyricsPitchControlView>? = null
    private var karaokeBadgeRef: WeakReference<View>? = null
    private var karaokeBadgeTextRef: WeakReference<TextView>? = null

    private var controlsVisibility: Int = View.VISIBLE
    private var isSingEnabled: Boolean = false
    private var isPitchUiExpanded: Boolean = false

    private var cachedHideTimerMessage: Int = 0
    private var currentSongId: String? = null
    private var currentKey: MusicKeyHelper.MusicalKey? = null
    private var keyLookupAttemptedSongId: String? = null
    private var badgeFadeOutAnimator: ObjectAnimator? = null

    fun onCreateLyricsView(fragment: Any, rootView: View, cl: ClassLoader) {
        classLoader = cl
        fragmentRef = WeakReference(fragment)

        val res = rootView.resources
        val translationsId = res.getIdentifier("translations_button", "id", TARGET_PACKAGE)
        val translationsBtn = if (translationsId != 0) rootView.findViewById<View>(translationsId) else null
        translationsButtonRef = translationsBtn?.let(::WeakReference)

        val badgeId = res.getIdentifier("karaoke_badge", "id", TARGET_PACKAGE)
        val badgeView = if (badgeId != 0) rootView.findViewById<View>(badgeId) else null
        karaokeBadgeRef = badgeView?.let(::WeakReference)

        val badgeTextId = res.getIdentifier("karaoke_badge_text", "id", TARGET_PACKAGE)
        val badgeTextView = if (badgeTextId != 0) rootView.findViewById<TextView>(badgeTextId) else null
        karaokeBadgeTextRef = badgeTextView?.let(::WeakReference)

        val vocalId = res.getIdentifier("vocal_ctrl", "id", TARGET_PACKAGE)
        val vocalCtrl = if (vocalId != 0) rootView.findViewById<View>(vocalId) else null
        if (vocalCtrl != null) {
            controlsVisibility = if (vocalCtrl.visibility == View.INVISIBLE) View.INVISIBLE else View.VISIBLE
        }

        if (translationsBtn != null) {
            logInfo("translations_button tint=${(translationsBtn as? ImageView)?.imageTintList}")
            attachPitchControlView(fragment, translationsBtn)
        }

        isSingEnabled = audioProcessorProvider()?.isEnabled == true
        if (!isSingEnabled) {
            resetPitchSessionState()
        }

        ensureSongKeyResolved(fragment)
        syncVisibilityAndBadge(animateBadgeRestore = false)
    }

    private fun cloneConstraintLayoutParams(srcLp: ViewGroup.LayoutParams): ViewGroup.LayoutParams {
        return try {
            val lpClass = srcLp.javaClass
            val ctor = lpClass.getConstructor(ViewGroup.LayoutParams::class.java)
            val cloned = ctor.newInstance(srcLp) as ViewGroup.LayoutParams
            // Copy all primitive & String fields (all constraints/margins/biases), skipping object
            // references such as ConstraintWidget so sibling views don't share layout widgets.
            var cls: Class<*>? = lpClass
            while (cls != null && cls != ViewGroup.LayoutParams::class.java) {
                for (field in cls.declaredFields) {
                    val mods = field.modifiers
                    if (java.lang.reflect.Modifier.isStatic(mods) ||
                        java.lang.reflect.Modifier.isFinal(mods)
                    ) {
                        continue
                    }
                    if (!field.type.isPrimitive && field.type != String::class.java) {
                        continue
                    }
                    try {
                        field.isAccessible = true
                        field.set(cloned, field.get(srcLp))
                    } catch (_: Throwable) {}
                }
                cls = cls.superclass
            }
            cloned.width = ViewGroup.LayoutParams.WRAP_CONTENT
            cloned.height = ViewGroup.LayoutParams.WRAP_CONTENT
            cloned
        } catch (t: Throwable) {
            logInfo("Failed cloning ConstraintLayout LP (${srcLp.javaClass.name}): ${t.message}")
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun attachPitchControlView(fragment: Any, translationsBtn: View) {
        val parent = translationsBtn.parent as? ViewGroup ?: return
        for (i in parent.childCount - 1 downTo 0) {
            val child = parent.getChildAt(i)
            if (child?.tag == PITCH_VIEW_TAG) {
                parent.removeViewAt(i)
            }
        }

        val pitchView = LyricsPitchControlView(translationsBtn.context).apply {
            tag = PITCH_VIEW_TAG
            elevation = translationsBtn.elevation
            copyPlacementAndTintFrom(translationsBtn)
            alpha = 1f
        }

        val newLp = cloneConstraintLayoutParams(translationsBtn.layoutParams)
        logInfo("Attached LyricsPitchControlView (lpClass=${newLp.javaClass.name}, srcClass=${translationsBtn.layoutParams?.javaClass?.name})")

        // Keep the playback controls alive while the user plays with the pitch controls, the same
        // way Apple's own controls reset the auto-hide timer on touch.
        pitchView.onTouchInteractionStart = { cancelControlsAutoHide() }
        pitchView.onTouchInteractionEnd = { rearmControlsAutoHide() }
        pitchView.onTranslateRequested = {
            if (!isTranslating) {
                isTranslating = true
                // Blink at once; the result comes back through refreshTranslationButton().
                pitchView.setTranslateLoading(true)
                onGenerateTranslation()
            }
        }

        pitchView.onPitchToggleRequested = { _ ->
            if (isPitchUiExpanded) {
                // Tuningfork pressed while the panel is expanded: pitch shifting goes OFF.
                isPitchUiExpanded = false
                SingSettings.pitchShiftEngaged = false
                if (SingSettings.pitchSemitones != 0) {
                    SingSettings.pitchSemitones = 0
                }
                SingSettings.notifyInProcessChange()
                restoreAndFadeOutKaraokeBadge()
            } else {
                // Collapsed tap: engage (if not already) and expand. Pitch stays engaged even at
                // 0 semitones so stepping never causes an enable/disable stutter.
                isPitchUiExpanded = true
                if (!SingSettings.pitchShiftEngaged) {
                    SingSettings.pitchShiftEngaged = true
                    SingSettings.notifyInProcessChange()
                }
                ensureSongKeyResolved(fragment)
                showAndUnfadeKaraokeBadge()
            }
            pitchView.updateState(
                semitones = SingSettings.pitchSemitones,
                preserveFormants = SingSettings.preserveVocalFormants,
                expanded = isPitchUiExpanded,
                pitchActive = SingSettings.pitchShiftEngaged,
                singleRow = SingSettings.pitchSingleRowMode,
                animate = false
            )
        }

        pitchView.onFormantToggleRequested = {
            val next = !SingSettings.preserveVocalFormants
            SingSettings.saveRemoteBooleanSetting(
                pitchView.context,
                SingSettings.KEY_PRESERVE_VOCAL_FORMANTS,
                next
            )
            pitchView.updateState(
                semitones = SingSettings.pitchSemitones,
                preserveFormants = next,
                expanded = isPitchUiExpanded,
                pitchActive = SingSettings.pitchShiftEngaged,
                singleRow = SingSettings.pitchSingleRowMode,
                animate = false
            )
        }

        pitchView.onStepSemitonesRequested = { delta ->
            val next = (SingSettings.pitchSemitones + delta).coerceIn(-12, 12)
            if (next != SingSettings.pitchSemitones) {
                SingSettings.pitchSemitones = next
                SingSettings.notifyInProcessChange()
            }
            pitchView.updateState(
                semitones = next,
                preserveFormants = SingSettings.preserveVocalFormants,
                expanded = isPitchUiExpanded,
                pitchActive = SingSettings.pitchShiftEngaged,
                singleRow = SingSettings.pitchSingleRowMode,
                animate = false
            )
            if (shouldShowPitchBadge()) {
                showAndUnfadeKaraokeBadge()
            }
        }

        val insertIndex = parent.indexOfChild(translationsBtn).let { if (it >= 0) it + 1 else -1 }
        parent.addView(pitchView, insertIndex, newLp)
        pitchControlViewRef = WeakReference(pitchView)
        pitchView.updateState(
            semitones = SingSettings.pitchSemitones,
            preserveFormants = SingSettings.preserveVocalFormants,
            expanded = isPitchUiExpanded,
            pitchActive = SingSettings.pitchShiftEngaged,
            singleRow = SingSettings.pitchSingleRowMode,
            animate = false
        )
    }

    fun onSongUpdated(fragment: Any) {
        fragmentRef = WeakReference(fragment)
        ensureSongKeyResolved(fragment)
        // New words on screen: the slot may now show the translate button, or stop showing it.
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
    }

    /** Re-checks the slot after a translation attempt finished. */
    fun refreshTranslateButton() {
        isTranslating = false
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
    }

    /** Re-checks the slot after track language metadata arrives, without touching loading state. */
    fun refreshTranslateButtonVisibility() {
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
    }

    /**
     * A seek/skip makes the host repaint the player controls and can restart the karaoke badge's
     * own fade animation. Re-assert the key/shift label immediately and once more after the
     * host's delayed animations have been started, so the badge stays visible while pitch
     * shifting is engaged.
     */
    fun onPlaybackSeekOrSkip() {
        fragmentRef?.get()?.let { ensureSongKeyResolved(it) }
        if (!shouldShowPitchBadge()) return
        showAndUnfadeKaraokeBadge()
        mainHandler.postDelayed({
            if (shouldShowPitchBadge()) showAndUnfadeKaraokeBadge()
        }, 300L)
        mainHandler.postDelayed({
            if (shouldShowPitchBadge()) showAndUnfadeKaraokeBadge()
        }, 1300L)
    }

    fun onTranslationsVisibilityUpdated(visibleByApp: Boolean) {
        translationsButtonRef?.get()?.let { btn ->
            pitchControlViewRef?.get()?.setButtonTint((btn as? ImageView)?.imageTintList)
        }
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = true)
    }

    /** Called by Z1(0) right before Q1(0) starts the reveal alpha animation. */
    fun onControlsFadeInStart() {
        controlsVisibility = View.VISIBLE
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = true)
    }

    /**
     * Called when the playback controls start hiding. Collapses the pitch grid back into a single
     * button WITHOUT resetting the shift amount; it stays collapsed until the user manually taps
     * the tuningfork button again.
     */
    fun onControlsHideStart() {
        if (!isPitchUiExpanded) return
        isPitchUiExpanded = false
        pitchControlViewRef?.get()?.updateState(
            semitones = SingSettings.pitchSemitones,
            preserveFormants = SingSettings.preserveVocalFormants,
            expanded = false,
            pitchActive = SingSettings.pitchShiftEngaged,
            singleRow = SingSettings.pitchSingleRowMode,
            animate = true
        )
    }

    /** Called by Y1(i, z) when the hide animation completes (i != 0 && !cancelled). */
    fun onControlsFadeOutEnd(visibility: Int) {
        controlsVisibility = visibility
        onControlsHideStart()
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = true)
    }

    fun buildFadeAnimatorWithPitch(origAnimator: Animator?, targetVisibility: Int): Animator? {
        if (targetVisibility != View.VISIBLE) {
            // Playback controls are about to hide: collapse the grid into a single button.
            onControlsHideStart()
        } else {
            // The controls are coming back. Mark them visible before the sync below, so the
            // slot (pitch or translate button) is restored even if the fade-start hook is lost.
            controlsVisibility = View.VISIBLE
        }
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = true)
        val view = pitchControlViewRef?.get()?.takeIf { it.visibility == View.VISIBLE }
            ?: return origAnimator
        // View.VISIBLE is 0: a reveal fades in, a hide fades out.
        val fade = ObjectAnimator.ofFloat(
            view,
            View.ALPHA,
            if (targetVisibility == 0) 1.0f else 0.0f
        )
        return AnimatorSet().apply {
            if (origAnimator != null) playTogether(origAnimator, fade) else play(fade)
        }
    }

    fun onKaraokeBadgeUpdated(dVarName: String) {
        val enabled = dVarName == "ON"
        isSingEnabled = enabled
        if (!enabled) {
            resetPitchSessionState()
            syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
            return
        }
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
        if (shouldShowPitchBadge()) {
            mainHandler.post { showAndUnfadeKaraokeBadge() }
        }
    }

    fun onSingModeStateChanged(enabled: Boolean) {
        isSingEnabled = enabled
        if (!enabled) {
            resetPitchSessionState()
        }
        syncVisibilityAndBadge(animateBadgeRestore = false)
    }

    fun onSettingsChanged() {
        if (!SingSettings.enablePitchShifting) {
            val hadPitchState = isPitchUiExpanded ||
                SingSettings.pitchShiftEngaged ||
                SingSettings.pitchSemitones != 0
            resetPitchSessionState()
            syncVisibilityAndBadge(animateBadgeRestore = hadPitchState)
            return
        }
        syncVisibilityAndBadge(animateBadgeRestore = false)
    }

    private fun resetPitchSessionState() {
        isPitchUiExpanded = false
        val wasEngaged = SingSettings.pitchShiftEngaged
        SingSettings.pitchShiftEngaged = false
        if (wasEngaged || SingSettings.pitchSemitones != 0) {
            SingSettings.pitchSemitones = 0
            SingSettings.notifyInProcessChange()
        }
    }

    /** The key/shift badge stays unfaded only while pitch shifting is engaged in the player. */
    private fun shouldShowPitchBadge(): Boolean =
        shouldShowPitchControl() && SingSettings.pitchShiftEngaged

    /**
     * Apple Music keeps the playback controls alive with a Handler message posted on the lyrics
     * fragment (re-armed 3 s after every interaction with one of its own controls). Touching our
     * injected view doesn't re-arm it, so mirror it here.
     *
     * Nothing depends on an obfuscated name: the Handler is the fragment's only Handler-typed
     * field, and the message id is resolved from its resource name. The numeric constant is only
     * used if that lookup fails.
     */
    private fun controlsHideHandler(fragment: Any): Handler? {
        try {
            return ReflectionUtils.findFieldByType(fragment.javaClass, Handler::class.java)
                ?.get(fragment) as? Handler
        } catch (t: Throwable) {
            logInfo("Controls auto-hide: handler lookup failed: ${t.message}")
            return null
        }
    }

    private fun controlsHideTimerMessage(context: Context?): Int {
        if (cachedHideTimerMessage == 0) {
            val resolved = context?.resources?.getIdentifier(
                CONTROLS_HIDE_TIMER_MESSAGE_NAME, "id", TARGET_PACKAGE
            ) ?: 0
            cachedHideTimerMessage = if (resolved != 0) resolved else CONTROLS_HIDE_TIMER_MESSAGE_FALLBACK
            if (resolved == 0) {
                logInfo("Controls auto-hide: resource '${CONTROLS_HIDE_TIMER_MESSAGE_NAME}' not found, using fallback id")
            }
        }
        return cachedHideTimerMessage
    }

    /** Cancels the pending auto-hide so the controls stay while the user is touching them. */
    private fun cancelControlsAutoHide() {
        val fragment = fragmentRef?.get() ?: return
        try {
            val handler = controlsHideHandler(fragment) ?: return
            handler.removeMessages(controlsHideTimerMessage(pitchControlViewRef?.get()?.context))
        } catch (t: Throwable) {
            logInfo("Failed to cancel controls auto-hide: ${t.message}")
        }
    }

    /** Re-arms the auto-hide timer (only while the controls are visible and playback is active). */
    private fun rearmControlsAutoHide() {
        val fragment = fragmentRef?.get() ?: return
        try {
            val handler = controlsHideHandler(fragment) ?: return
            val pitchView = pitchControlViewRef?.get() ?: return
            if (pitchView.visibility != View.VISIBLE) return
            val playing = ReflectionUtils.callMethod(
                ReflectionUtils.callMethod(fragment, "getMediaBrowser"),
                "isPlaying"
            ) as? Boolean ?: true
            if (!playing) return
            val message = controlsHideTimerMessage(pitchView.context)
            handler.removeMessages(message)
            handler.sendMessageDelayed(handler.obtainMessage(message), CONTROLS_HIDE_TIMEOUT_MS)
        } catch (t: Throwable) {
            logInfo("Failed to re-arm controls auto-hide: ${t.message}")
        }
    }

    private fun shouldShowPitchControl(): Boolean =
        isSingEnabled && SingSettings.enablePitchShifting

    private fun syncVisibilityAndBadge(animateBadgeRestore: Boolean) {
        syncPitchControlAndTranslationsVisibility(preserveAlphaForFade = false)
        pitchControlViewRef?.get()?.updateState(
            semitones = SingSettings.pitchSemitones,
            preserveFormants = SingSettings.preserveVocalFormants,
            expanded = isPitchUiExpanded,
            pitchActive = SingSettings.pitchShiftEngaged,
            singleRow = SingSettings.pitchSingleRowMode,
            animate = false
        )
        if (shouldShowPitchBadge()) {
            showAndUnfadeKaraokeBadge()
        } else if (animateBadgeRestore && isSingEnabled) {
            restoreAndFadeOutKaraokeBadge()
        }
    }

    private fun syncPitchControlAndTranslationsVisibility(preserveAlphaForFade: Boolean) {
        val view = pitchControlViewRef?.get()
        val host = translationsButtonRef?.get()
        val showPitch = shouldShowPitchControl()
        // Always check translation eligibility: it starts the catalog metadata lookup even while
        // the pitch button owns the slot, so the sheet and a later toggle have the answer ready.
        val canTranslate = shouldOfferTranslation()
        val showTranslate = !showPitch && canTranslate
        if (showTranslate) isPitchUiExpanded = false
        if (view != null) {
            view.setTranslateMode(showTranslate)
            view.setTranslateLoading(
                showTranslate && isTranslating && controlsVisibility == View.VISIBLE
            )
        }
        if (!showTranslate) isTranslating = false
        if (showPitch || showTranslate) {
            // Visually and clickably hide translations_button without mutating its visibility flag,
            // so Apple Music's F2/Y1/Z1 state remains intact when the slot turns off.
            host?.let { btn ->
                btn.scaleX = 0f
                btn.scaleY = 0f
                btn.alpha = 0f
                btn.isClickable = false
                btn.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                view?.setButtonTint((btn as? ImageView)?.imageTintList)
            }
            view?.let { pv ->
                val targetVis = if (controlsVisibility == View.VISIBLE) View.VISIBLE else View.INVISIBLE
                pv.visibility = targetVis
                if (!preserveAlphaForFade) {
                    pv.alpha = if (targetVis == View.VISIBLE) 1f else 0f
                }
            }
        } else {
            view?.visibility = View.GONE
            host?.let { btn ->
                btn.scaleX = 1f
                btn.scaleY = 1f
                if (!preserveAlphaForFade) {
                    btn.alpha = if (controlsVisibility == View.VISIBLE) 1f else 0f
                }
                btn.isClickable = true
                btn.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            }
        }
    }

    /** Apple's own button showing means its lyrics already have a translation. */
    private fun shouldOfferTranslation(): Boolean {
        val host = translationsButtonRef?.get()
        if (host != null && host.visibility == View.VISIBLE) return false
        return try {
            canOfferTranslation()
        } catch (t: Throwable) {
            logInfo("Translate button state check failed: ${t.message}")
            false
        }
    }

    private fun ensureSongKeyResolved(fragment: Any) {
        val songId = extractSongId(fragment) ?: return
        if (songId == currentSongId && (currentKey != null || keyLookupAttemptedSongId == songId)) return
        if (songId != currentSongId) {
            currentSongId = songId
            currentKey = MusicKeyHelper.getCachedKey(songId)
            keyLookupAttemptedSongId = null
            if (shouldShowPitchBadge()) {
                showAndUnfadeKaraokeBadge()
            }
        }
        val cl = classLoader ?: fragment.javaClass.classLoader ?: return
        if (keyLookupAttemptedSongId == songId) return
        keyLookupAttemptedSongId = songId
        val ctx = karaokeBadgeRef?.get()?.context ?: translationsButtonRef?.get()?.context ?: pitchControlViewRef?.get()?.context
        MusicKeyHelper.resolveKeyAsync(ctx, cl, songId) { resolvedId, key ->
            if (resolvedId == currentSongId) {
                currentKey = key
                if (shouldShowPitchBadge()) {
                    showAndUnfadeKaraokeBadge()
                }
            }
        }
    }

    private fun extractSongId(fragment: Any): String? {
        val cl = classLoader ?: fragment.javaClass.classLoader

        // 1. Prefer SongInfoPtr.get().getAdamId() — always the numeric catalog ID for AudioAnalysisDB
        if (cl != null) {
            try {
                val ptrCls = ReflectionUtils.findClass(
                    "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr",
                    cl
                ) ?: ReflectionUtils.findClass(
                    "com.apple.android.music.ttml.SongInfo\$SongInfoPtr",
                    cl
                ) ?: ReflectionUtils.findReferencedType(fragment.javaClass, "SongInfo\$SongInfoPtr")
                val ptr = ptrCls?.let { ReflectionUtils.findFieldByType(fragment.javaClass, it)?.get(fragment) }
                val info = if (ptr != null) ReflectionUtils.callMethod(ptr, "get") else null
                val adamId = if (info != null) {
                    (ReflectionUtils.callMethod(info, "getAdamId") as? Number)?.toLong() ?: -1L
                } else -1L
                if (adamId > 0L) {
                    val s = adamId.toString()
                    logInfo("extractSongId -> $s (from SongInfoPtr)")
                    return s
                }
            } catch (_: Throwable) {}

            // 2. PlayerLyricsViewModel.getCurrentLyricsAdamId()
            try {
                val vmCls = ReflectionUtils.findClass(
                    "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                    cl
                )
                val vm = vmCls?.let { ReflectionUtils.findFieldByType(fragment.javaClass, it)?.get(fragment) }
                val adamId = if (vm != null) ReflectionUtils.callMethod(vm, "getCurrentLyricsAdamId") as? String else null
                if (!adamId.isNullOrBlank() && adamId.all { it.isDigit() }) {
                    logInfo("extractSongId -> $adamId (from PlayerLyricsViewModel)")
                    return adamId
                }
            } catch (_: Throwable) {}

            // 3. BaseContentItem field (covers both 7.0.0 `.b`/`.c` and 7.0.3 `.c`)
            try {
                val itemCls = ReflectionUtils.findClass("com.apple.android.music.model.BaseContentItem", cl)
                val contentItem = itemCls?.let { ReflectionUtils.findFieldByType(fragment.javaClass, it)?.get(fragment) }
                if (contentItem != null) {
                    val id = ReflectionUtils.callMethod(contentItem, "getId") as? String
                    if (!id.isNullOrBlank()) {
                        logInfo("extractSongId -> $id (from BaseContentItem)")
                        return id
                    }
                }
            } catch (_: Throwable) {}
        }

        return null
    }

    private fun showAndUnfadeKaraokeBadge() {
        val badge = karaokeBadgeRef?.get() ?: return
        val badgeText = karaokeBadgeTextRef?.get()
        badgeFadeOutAnimator?.cancel()
        badgeFadeOutAnimator = null

        // Auto-cancel Apple Music's h2 alpha animators (entry fade-in + chained fade-out)
        ObjectAnimator.ofFloat(badge, View.ALPHA, 1.0f).apply {
            setAutoCancel(true)
            duration = 0L
            start()
        }

        val ctx = badge.context
        val singFallback = resolveSingLabel(ctx)
        badgeText?.text = MusicKeyHelper.formatSingBadgeText(
            key = currentKey,
            semitones = SingSettings.pitchSemitones,
            singFallback = singFallback,
            useLatinNotation = SingSettings.useLatinNotation
        )
        badge.visibility = View.VISIBLE
        badge.alpha = 1.0f
        mainHandler.post {
            if (shouldShowPitchBadge()) {
                badge.visibility = View.VISIBLE
                badge.alpha = 1.0f
            }
        }
    }

    private fun restoreAndFadeOutKaraokeBadge() {
        val badge = karaokeBadgeRef?.get() ?: return
        val badgeText = karaokeBadgeTextRef?.get()
        badgeText?.text = resolveSingLabel(badge.context)
        badge.visibility = View.VISIBLE
        badge.alpha = 1.0f

        badgeFadeOutAnimator?.cancel()
        badgeFadeOutAnimator = ObjectAnimator.ofFloat(badge, View.ALPHA, 0.0f).apply {
            startDelay = 1000L
            duration = 850L
            interpolator = PathInterpolator(0.22f, 1.0f, 0.36f, 1.0f)
            setAutoCancel(true)
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!shouldShowPitchBadge()) {
                        badge.visibility = View.GONE
                    }
                    badgeFadeOutAnimator = null
                }
            })
            start()
        }
    }

    private fun resolveSingLabel(context: Context): String {
        return try {
            val id = context.resources.getIdentifier("karaoke_badge_on", "string", TARGET_PACKAGE)
            if (id != 0) context.resources.getString(id) else "Sing"
        } catch (_: Throwable) {
            "Sing"
        }
    }
}

