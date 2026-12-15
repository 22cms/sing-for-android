package org.francasio.sing.hooks

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.audio.SingAudioProcessor
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ModuleResources
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference
import java.lang.reflect.Executable

/** Shared host-state probes for the VocalAttenuationControl slider. */
internal object VocalControlState {
    fun isSingOn(vocalCtrl: View?, processor: SingAudioProcessor?): Boolean =
        processor?.isEnabled == true || (vocalCtrl != null && (try {
            val binding = ReflectionUtils.getObjectField(vocalCtrl, "e")
            (ReflectionUtils.getObjectField(binding, "c0") as? View)?.isActivated == true
        } catch (_: Throwable) { false } || try {
            ReflectionUtils.getBooleanField(vocalCtrl, "l")
        } catch (_: Throwable) { false }))

    fun readSliderFraction(vocalCtrl: View, fallback: Float): Float {
        try {
            (ReflectionUtils.callMethod(vocalCtrl, "getSliderValue") as? Number)?.let { return it.toFloat() }
        } catch (_: Throwable) {}
        try {
            return ReflectionUtils.getFloatField(vocalCtrl, "H")
        } catch (_: Throwable) {}
        try {
            return ReflectionUtils.getFloatField(vocalCtrl, "sliderFraction")
        } catch (_: Throwable) {}
        return fallback
    }
}

/** Hooks user interaction behavior belonging specifically to VocalAttenuationControl. */
class VocalControlHooks(
    private val mainHandler: Handler,
    private val audioProcessor: () -> SingAudioProcessor?,
    private val onVocalControlSeen: (View) -> Unit,
    private val currentVocalControl: () -> View?,
    private val attachScrollWheelHandler: (View) -> Unit,
    private val getSliderFraction: (View) -> Float,
    private val setSliderFraction: (View, Float) -> Unit,
    private val updateSliderIcon: (View, Float?) -> Unit,
    private val defaultVocalFloor: () -> Float?,
    private val onSingModeChanged: (Boolean) -> Unit,
    private val onSeekOrSkip: () -> Unit = {},
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private var lastShortcutLaunchTime = 0L
    private var currentPlayerController: WeakReference<Any>? = null
    private val syncResetRunnable = Runnable {
        try {
            val processor = audioProcessor() ?: return@Runnable
            if (!processor.isEnabled) return@Runnable
            val controller = currentPlayerController?.get() ?: return@Runnable
            val pos = (ReflectionUtils.callMethod(controller, "getCurrentPosition") as? Number)?.toLong()
                ?: -1L
            if (pos >= 0L) {
                ReflectionUtils.callMethod(controller, "seekToPosition", pos)
                logInfo("Triggered controller.seekToPosition($pos ms) to reset sync after pitch update")
            }
        } catch (t: Throwable) {
            logError("Failed to trigger pitch sync reset", t)
        }
    }

    fun requestSyncReset(delayMs: Long = 200L) {
        mainHandler.removeCallbacks(syncResetRunnable)
        if (delayMs <= 0L) {
            mainHandler.post(syncResetRunnable)
        } else {
            mainHandler.postDelayed(syncResetRunnable, delayMs)
        }
    }

    fun installPlaybackController(
        classLoader: ClassLoader,
        hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit
    ) {
        try {
            val controllerClass = ReflectionUtils.findClass(
                "com.apple.android.music.playback.controller.LocalMediaPlayerController",
                classLoader
            ) ?: return

            controllerClass.declaredConstructors.forEach { constructor ->
                constructor.isAccessible = true
                hookMethod(constructor) { chain ->
                    val result = chain.proceed()
                    currentPlayerController = WeakReference(chain.thisObject)
                    logInfo("Captured LocalMediaPlayerController instance from constructor")
                    result
                }
            }

            ReflectionUtils.findMethod(
                controllerClass,
                "setVocalAttenuationLevel",
                java.lang.Float.TYPE
            )?.let { method ->
                hookMethod(method) { chain ->
                    currentPlayerController = WeakReference(chain.thisObject)
                    val rawLevel = (chain.getArg(0) as? Number)?.toFloat() ?: 0f
                    val floor = defaultVocalFloor()
                    val level = if (rawLevel.isNaN() || rawLevel.isInfinite()) {
                        0.0f
                    } else if (SingSettings.allowZeroFloor) {
                        when {
                            rawLevel <= 0.005f || (floor != null && rawLevel <= floor + 0.002f) -> 0.0f
                            rawLevel >= 0.995f -> 1.0f
                            else -> rawLevel.coerceIn(0.0f, 1.0f)
                        }
                    } else rawLevel.coerceIn(0.0f, 1.0f)
                    audioProcessor()?.vocalLevel = level
                    currentVocalControl()?.let { updateSliderIcon(it, level) }
                    logInfo("Vocal level changed to: $level (raw: $rawLevel, allowZeroFloor=${SingSettings.allowZeroFloor})")
                    chain.proceed(arrayOf(level))
                }
            }

            ReflectionUtils.findMethod(
                controllerClass,
                "setVocalAttenuationMode",
                java.lang.Integer.TYPE
            )?.let { method ->
                hookMethod(method) { chain ->
                    val controller = chain.thisObject
                    currentPlayerController = WeakReference(controller)
                    val mode = chain.getArg(0) as Int
                    val enabled = mode == 1
                    val processor = audioProcessor()
                    val wasSingActive = processor?.isEnabled == true
                    val currentPosition = if (wasSingActive && !enabled) {
                        try {
                            ReflectionUtils.callMethod(controller, "getCurrentPosition") as? Long ?: -1L
                        } catch (_: Throwable) { -1L }
                    } else -1L
                    val cushionMs = if (wasSingActive && !enabled) processor?.bufferedCushionMs ?: 0L else 0L

                    processor?.isEnabled = enabled
                    onSingModeChanged(enabled)
                    logInfo("LocalMediaPlayerController.setVocalAttenuationMode: mode=$mode (enabled=$enabled, wasSingActive=$wasSingActive, pos=$currentPosition ms, cushion=$cushionMs ms)")
                    val result = chain.proceed()
                    currentVocalControl()?.let { ctrl ->
                        mainHandler.post { updateSliderIcon(ctrl, null) }
                        if (!enabled) {
                            mainHandler.postDelayed({ updateSliderIcon(ctrl, null) }, 150L)
                        }
                    }

                    if (wasSingActive && !enabled && currentPosition >= 0L && cushionMs > 240L) {
                        val delayMs = cushionMs - 240L
                        mainHandler.postDelayed({
                            try {
                                val activeController = currentPlayerController?.get() ?: controller
                                val nowPosition = try {
                                    ReflectionUtils.callMethod(activeController, "getCurrentPosition") as? Long
                                        ?: currentPosition
                                } catch (_: Throwable) { currentPosition }
                                val targetMs = if (nowPosition >= currentPosition + delayMs / 2) {
                                    maxOf(0L, nowPosition - delayMs)
                                } else {
                                    maxOf(0L, currentPosition - 300L)
                                }
                                logInfo("Sing disabled: nowPos=$nowPosition ms, currentPos=$currentPosition ms, delayMs=$delayMs ms -> targetMs=$targetMs ms")
                                org.francasio.sing.SingXposedEntry.internalSeekInProgress = true
                                ReflectionUtils.callMethod(activeController, "seekToPosition", targetMs)
                                org.francasio.sing.SingXposedEntry.internalSeekInProgress = false
                                logInfo("Triggered controller.seekToPosition($targetMs ms) to restore sync on Sing disable")
                            } catch (t: Throwable) {
                                org.francasio.sing.SingXposedEntry.internalSeekInProgress = false
                                logError("Failed to invoke seekToPosition after Sing disable", t)
                            }
                        }, 120L)
                    }
                    result
                }
            }

            // Seek / skip detection. The local controller is what the media session calls for
            // every user-initiated seek or track change (see MediaPlaybackManager.seekTo /
            // skipToNext), so these hooks cover the seek bar, queue taps and up-next skips.
            ReflectionUtils.findMethod(controllerClass, "seekToPosition", java.lang.Long.TYPE)?.let { method ->
                hookMethod(method) { chain ->
                    val result = chain.proceed()
                    if (!org.francasio.sing.SingXposedEntry.internalSeekInProgress) onSeekOrSkip()
                    mainHandler.post { currentVocalControl()?.let { updateSliderIcon(it, null) } }
                    result
                }
            }
            listOf("skipToNextItem", "skipToPreviousItem").forEach { name ->
                ReflectionUtils.findMethod(controllerClass, name)?.let { method ->
                    hookMethod(method) { chain ->
                        val result = chain.proceed()
                        onSeekOrSkip()
                        mainHandler.post { currentVocalControl()?.let { updateSliderIcon(it, null) } }
                        result
                    }
                }
            }
            ReflectionUtils.findMethod(controllerClass, "skipToQueueItemWithId", java.lang.Long.TYPE)?.let { method ->
                hookMethod(method) { chain ->
                    val result = chain.proceed()
                    onSeekOrSkip()
                    mainHandler.post { currentVocalControl()?.let { updateSliderIcon(it, null) } }
                    result
                }
            }
            logInfo("Hooked LocalMediaPlayerController slider listeners")
        } catch (t: Throwable) {
            logError("Failed to hook LocalMediaPlayerController", t)
        }
    }

    fun syncPlayerVocalLevel(fraction: Float) {
        val safeFraction = if (fraction.isNaN() || fraction.isInfinite()) 0.0f else fraction.coerceIn(0.0f, 1.0f)
        try {
            currentPlayerController?.get()?.let {
                ReflectionUtils.callMethod(it, "setVocalAttenuationLevel", safeFraction)
            }
        } catch (_: Throwable) {}
    }

    fun install(
        vocalControlClass: Class<*>,
        classLoader: ClassLoader,
        hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit
    ) {
        try {
            installVocalTouchListenerHook(vocalControlClass, classLoader, hookMethod)

            (ReflectionUtils.findMethod(vocalControlClass, "q", java.lang.Boolean.TYPE)
                ?: vocalControlClass.declaredMethods.firstOrNull { m -> m.parameterTypes.size == 1 && (m.parameterTypes[0] == Boolean::class.javaPrimitiveType || m.parameterTypes[0] == java.lang.Boolean::class.java) })?.let { method ->
                hookMethod(method) { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? View)?.let {
                        onVocalControlSeen(it)
                        updateSliderIcon(it, null)
                    }
                    result
                }
            }

            ReflectionUtils.findMethod(vocalControlClass, "r", java.lang.Boolean.TYPE)?.let { method ->
                hookMethod(method) { chain ->
                    if (SystemClock.uptimeMillis() - lastShortcutLaunchTime < 1000L) {
                        logInfo("Suppressed VocalAttenuationControl.r after shortcut launch")
                        null
                    } else {
                        val result = chain.proceed()
                        (chain.thisObject as? View)?.let {
                            onVocalControlSeen(it)
                            updateSliderIcon(it, null)
                        }
                        result
                    }
                }
            }

            logInfo("Hooked VocalAttenuationControl long-press / right-click settings launcher")
        } catch (t: Throwable) {
            logError("Failed to hook VocalAttenuationControl interactions", t)
        }
    }

    /**
     * Finds the concrete View.OnTouchListener used by VocalAttenuationControl and hooks its
     * onTouch(View, MotionEvent). The listener is an R8-obfuscated inner class (e.g. $g in
     * 7.1.0), so it is discovered at runtime instead of being hardcoded.
     *
     * If no listener class can be found, falls back to wrapping the listener passed to
     * View.setOnTouchListener.
     */
    private fun installVocalTouchListenerHook(
        vocalControlClass: Class<*>,
        classLoader: ClassLoader,
        hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit
    ) {
        val candidates = linkedSetOf<Class<*>>()
        try {
            candidates.addAll(vocalControlClass.declaredClasses)
        } catch (_: Throwable) {}
        for (letter in 'a'..'z') {
            try {
                candidates.add(Class.forName("${vocalControlClass.name}\$$letter", false, classLoader))
            } catch (_: Throwable) {}
        }

        val listenerClasses = candidates.filter { clazz ->
            clazz.declaredMethods.any { m ->
                m.name == "onTouch" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0].name == View::class.java.name &&
                    m.parameterTypes[1].name == MotionEvent::class.java.name
            }
        }
        logInfo("VocalAttenuationControl touch listener classes: ${listenerClasses.map { it.name }}")

        if (listenerClasses.isEmpty()) {
            logInfo("No VocalAttenuationControl touch-listener inner class found; using setOnTouchListener fallback")
            installSetTouchListenerHook(vocalControlClass, hookMethod)
            return
        }

        listenerClasses.forEach { clazz ->
            val onTouch = clazz.declaredMethods.first { m ->
                m.name == "onTouch" &&
                    m.parameterTypes.size == 2 &&
                    m.parameterTypes[0].name == View::class.java.name &&
                    m.parameterTypes[1].name == MotionEvent::class.java.name
            }
            installTouchHook(onTouch, vocalControlClass, hookMethod)
        }
    }

    /** Last-resort fallback: wrap whatever listener the app installs on the control. */
    private fun installSetTouchListenerHook(
        vocalControlClass: Class<*>,
        hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit
    ) {
        val setter = try {
            View::class.java.getDeclaredMethod("setOnTouchListener", View.OnTouchListener::class.java)
        } catch (_: Throwable) {
            null
        }
        if (setter == null) {
            logError("Could not find View.setOnTouchListener or a VocalAttenuationControl touch listener", null)
            return
        }
        hookMethod(setter) { chain ->
            val view = chain.thisObject as? View
            if (view == null || !vocalControlClass.isInstance(view)) {
                return@hookMethod chain.proceed()
            }
            val original = try { chain.getArg(0) as? View.OnTouchListener } catch (_: Throwable) { null }
            if (original is VocalTouchWrapper) return@hookMethod chain.proceed()
            logInfo("Wrapping touch listener on ${view.javaClass.simpleName} (original=${original?.javaClass?.simpleName})")
            onVocalControlSeen(view)
            attachScrollWheelHandler(view)
            chain.proceed(arrayOf(VocalTouchWrapper(original)))
        }
    }

    /** Wraps the app's own listener and delegates normal taps/drags back to it. */
    private inner class VocalTouchWrapper(
        private val original: View.OnTouchListener?
    ) : View.OnTouchListener {
        override fun onTouch(v: View, event: MotionEvent): Boolean =
            handleVocalTouch(v, event) { original?.onTouch(v, event) ?: false }
    }

    private fun installTouchHook(
        onTouch: Executable,
        vocalControlClass: Class<*>,
        hookMethod: (Executable, (XposedInterface.Chain) -> Any?) -> Unit
    ) {
        hookMethod(onTouch) { chain ->
            val vocalCtrl = try { chain.getArg(0) as? View } catch (_: Throwable) { null }
            if (vocalCtrl == null || !vocalControlClass.isInstance(vocalCtrl)) {
                return@hookMethod chain.proceed()
            }
            val event = try { chain.getArg(1) as? MotionEvent } catch (_: Throwable) { null }
                ?: return@hookMethod chain.proceed()
            return@hookMethod handleVocalTouch(vocalCtrl, event) { chain.proceed() }
        }
    }

    private var isLongPressed = false
    private var isRightClickActive = false
    private var isMoved = false
    private var downX = 0f
    private var downY = 0f
    private var longPressRunnable: Runnable? = null
    private var midpointSnapArmed = true

    private fun handleVocalTouch(
        vocalCtrl: View,
        event: MotionEvent,
        proceed: () -> Any?
    ): Boolean {
        onVocalControlSeen(vocalCtrl)
        attachScrollWheelHandler(vocalCtrl)

        if (isRightClick(event)) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_BUTTON_PRESS -> {
                    isRightClickActive = true
                    longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                    longPressRunnable = null
                    isLongPressed = false
                    resetScale(vocalCtrl)
                    vocalCtrl.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                    logInfo("Right click detected on VocalAttenuationControl -> launching Sing settings")
                    launchSettings(vocalCtrl.context, "mouse right click")
                    return true
                }
            }
        }

        if (isRightClickActive) {
            when (event.actionMasked) {
                MotionEvent.ACTION_MOVE -> return true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_BUTTON_RELEASE, MotionEvent.ACTION_CANCEL -> {
                    isRightClickActive = false
                    return true
                }
            }
        }

        if (VocalControlState.isSingOn(vocalCtrl, audioProcessor())) {
            longPressRunnable?.let { mainHandler.removeCallbacks(it) }
            longPressRunnable = null
            isLongPressed = false
            // No resetScale here: the host drives the slider's elastic stretch through
            // scaleX/scaleY on the control for every MOVE, and any animator of ours fights it.

            if (SingSettings.allowZeroFloor &&
                (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
            ) {
                val isDragging = try {
                    ReflectionUtils.getBooleanField(vocalCtrl, "l")
                } catch (_: Throwable) { false }

                if (isDragging && getSliderFraction(vocalCtrl) >= 0.99f) {
                    setSliderFraction(vocalCtrl, 0.999f)
                    val result = proceed()
                    setSliderFraction(vocalCtrl, 1.0f)
                    audioProcessor()?.vocalLevel = 1.0f
                    try {
                        ReflectionUtils.getObjectField(vocalCtrl, "L")?.let {
                            ReflectionUtils.callMethod(it, "invoke", 1.0f)
                        }
                    } catch (_: Throwable) {}
                    updateSliderIcon(vocalCtrl, 1.0f)
                    logInfo("Guarded Sing mode at 100% vocal level, collapsing slider while remaining ON")
                    return result == true
                }
            }

            val result = proceed() == true
            if (SingSettings.twoWaySlider &&
                (event.actionMasked == MotionEvent.ACTION_DOWN || event.actionMasked == MotionEvent.ACTION_MOVE)
            ) {
                val fraction = getSliderFraction(vocalCtrl)
                if (fraction in 0.45f..0.55f) {
                    setSliderFraction(vocalCtrl, 0.5f)
                    vocalCtrl.invalidate()
                    audioProcessor()?.vocalLevel = 0.5f
                    try {
                        ReflectionUtils.getObjectField(vocalCtrl, "L")?.let {
                            ReflectionUtils.callMethod(it, "invoke", 0.5f)
                        }
                    } catch (_: Throwable) {}
                    updateSliderIcon(vocalCtrl, 0.5f)
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        midpointSnapArmed = false
                    } else if (midpointSnapArmed) {
                        midpointSnapArmed = false
                        vocalCtrl.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    }
                } else {
                    midpointSnapArmed = true
                }
            }
            return result
        }

        // Sing is OFF:
        val isReady = audioProcessor()?.isEngineReady == true
        val hasModels = SingSettings.hasDownloadedModels || isReady

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isLongPressed = false
                isMoved = false
                downX = event.x
                downY = event.y
                longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                resetScale(vocalCtrl)
                val runnable = Runnable {
                    val stillSingOff = audioProcessor()?.isEnabled != true && !try {
                        ReflectionUtils.getBooleanField(vocalCtrl, "l")
                    } catch (_: Throwable) { false }
                    if (stillSingOff) {
                        isLongPressed = true
                        vocalCtrl.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        launchSettings(vocalCtrl.context, "long press")
                    }
                }
                longPressRunnable = runnable
                mainHandler.postDelayed(runnable, ViewConfiguration.getLongPressTimeout().toLong())
                return proceed() == true
            }
            MotionEvent.ACTION_MOVE -> {
                val slop = ViewConfiguration.get(vocalCtrl.context).scaledTouchSlop
                if (kotlin.math.abs(event.x - downX) > slop || kotlin.math.abs(event.y - downY) > slop) {
                    isMoved = true
                    longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                    longPressRunnable = null
                }
                if (isLongPressed) return true
                if (!hasModels || !isReady) return true
            }
            MotionEvent.ACTION_UP -> {
                longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                longPressRunnable = null
                if (isLongPressed) {
                    isLongPressed = false
                    return true
                }
                if (isMoved) {
                    isMoved = false
                    resetScale(vocalCtrl)
                    if (!hasModels || !isReady) return true
                    return proceed() == true
                }
                if (!hasModels) {
                    logInfo("Tap on VocalAttenuationControl with no models downloaded -> toasting & redirecting")
                    showToast(
                        vocalCtrl.context,
                        "msg_download_first_toast",
                        fallbackEn = "Please download a neural model first"
                    )
                    launchSettings(vocalCtrl.context, "no models downloaded", screen = "model_selection")
                    resetScale(vocalCtrl)
                    return true
                }
                if (!isReady) {
                    logInfo("Tap on VocalAttenuationControl while model is loading -> toasting")
                    showToast(
                        vocalCtrl.context,
                        "msg_model_loading_toast",
                        fallbackEn = "Neural model is loading…"
                    )
                    resetScale(vocalCtrl)
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                longPressRunnable?.let { mainHandler.removeCallbacks(it) }
                longPressRunnable = null
                isLongPressed = false
                isMoved = false
                resetScale(vocalCtrl)
                if (!hasModels || !isReady) return true
            }
        }
        return proceed() == true
    }

    private fun isRightClick(event: MotionEvent): Boolean =
        (event.buttonState and MotionEvent.BUTTON_SECONDARY) != 0 ||
            (event.actionMasked == MotionEvent.ACTION_BUTTON_PRESS &&
                event.actionButton == MotionEvent.BUTTON_SECONDARY)

    private fun resetScale(view: View) {
        try {
            view.animate().scaleX(1.0f).scaleY(1.0f).setDuration(150L).start()
        } catch (_: Throwable) {
            if (view.scaleX != 1.0f) view.scaleX = 1.0f
            if (view.scaleY != 1.0f) view.scaleY = 1.0f
        }
    }

    private var lastToastTime = 0L

    private fun showToast(context: Context, resIdName: String, fallbackEn: String) {
        val now = SystemClock.uptimeMillis()
        if (now - lastToastTime < 2000L) return
        lastToastTime = now
        mainHandler.post {
            try {
                val text = try {
                    val resources = ModuleResources.get(context)
                    val id = resources?.getIdentifier(resIdName, "string", "org.francasio.sing") ?: 0
                    if (resources != null && id != 0) resources.getString(id) else fallbackEn
                } catch (_: Throwable) {
                    fallbackEn
                }
                android.widget.Toast.makeText(context.applicationContext ?: context, text, android.widget.Toast.LENGTH_SHORT).show()
            } catch (t: Throwable) {
                logError("Failed to show toast", t)
            }
        }
    }

    private fun launchSettings(context: Context, reason: String, screen: String? = null) {
        val now = SystemClock.uptimeMillis()
        if (now - lastShortcutLaunchTime < 500L) {
            logInfo("Suppressed duplicate settings launch ($reason, debounce)")
            return
        }
        lastShortcutLaunchTime = now
        try {
            context.startActivity(Intent().apply {
                component = ComponentName("org.francasio.sing", "org.francasio.sing.ui.MainActivity")
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("from_apple_music", true)
                if (screen != null) {
                    putExtra("open_screen", screen)
                }
            })
            logInfo("Launched Sing settings ($reason, screen=$screen)")
        } catch (t: Throwable) {
            logError("Failed to launch Sing settings: ${t.message}", t)
        }
    }
}
