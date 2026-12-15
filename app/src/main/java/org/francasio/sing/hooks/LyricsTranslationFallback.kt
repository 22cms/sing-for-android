package org.francasio.sing.hooks

import android.os.Handler
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * Falls back to Apple's English lyrics localization without depending on the
 * obfuscated Media API implementation classes.
 *
 * Apple Music requests the locale stored by PlayerLyricsViewModel when
 * loadLyrics() starts. Once its stable native TTML parser returns SongInfo, we
 * can tell whether that locale was delivered. If not, loadLyrics() is repeated
 * once with en-US; the exact English locale returned by the server is then used.
 *
 * The repeated load must not reach the lyrics list twice: PlayerLyricsViewFragment
 * rebuilds every row for each new SongInfo, which cancels the intro (three dots)
 * animation and re-scrolls the sheet. The first, still untranslated result is
 * therefore held back in [PublishGate] until the English one is ready.
 *
 * The host hooks are owned by [LyricsHostPipeline]; this class only holds the
 * fallback state machine so the third-party source selection and the English
 * fallback share one load/generation and one publish gate.
 */
internal class LyricsTranslationFallback(
    private val mainHandler: Handler,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit,
    /** Re-invokes the host load with the locale already set to en-US. */
    private val invokeLoadLyrics: (Any, Any?) -> Unit
) {
    private data class LoadState(
        val viewModel: WeakReference<Any>,
        val playbackItem: WeakReference<Any>?,
        val itemKey: String,
        val originalLocale: String,
        val generation: Long,
        @Volatile var fallbackAttempted: Boolean = false,
        /** The fallback decision for this load is finished; pending retries are stale. */
        @Volatile var done: Boolean = false
    )

    /**
     * Keeps the lyrics LiveData value that belongs to [firstLyrics] away from the
     * lyrics fragment while the English translation is fetched, then lets exactly
     * one result through.
     */
    private class PublishGate(
        val liveData: WeakReference<Any>,
        val firstLyrics: WeakReference<Any>
    ) {
        /** First result, seen but not published yet. */
        @Volatile var heldValue: Any? = null
        /** True once [heldValue] was captured, so later results are relays. */
        @Volatile var firstResultHeld = false
        /**
         * Set when the English request brought no translation: the retry result is
         * equivalent to the held one, so the held result is published in its place
         * instead of rebuilding the list a second time.
         */
        @Volatile var useHeldOnRelay = false
        /** The retry result was published first; swallow the stale first result if it arrives. */
        @Volatile var suppressFirst = false
    }

    /** What the publisher hook should do with one host lyrics result. */
    sealed interface PublishDecision {
        data object ProceedOriginal : PublishDecision
        data object Hold : PublishDecision
        data class ProceedWith(val value: Any?) : PublishDecision
    }

    private val stateLock = Any()
    private val invokingFallback = ThreadLocal<Boolean>()
    private var activeLoad: LoadState? = null
    private var localeField: Field? = null
    @Volatile private var publishGate: PublishGate? = null

    /** True while the load hook is running the English retry it requested itself. */
    fun isFallbackInvocation(): Boolean = invokingFallback.get() == true

    /**
     * A new host load for [viewModel]. Releases the previous load's gate and state,
     * and applies the system locale before the host reads it.
     */
    fun onLoadStart(
        viewModel: Any,
        playbackItem: Any?,
        itemKey: String,
        generation: Long,
        classLoader: ClassLoader?
    ) {
        val systemLocale = resolveSystemLyricsLocale(classLoader)
        val field = resolveLocaleField(viewModel, systemLocale)
        val previous = synchronized(stateLock) {
            activeLoad.also { activeLoad = null }
        }
        previous?.done = true
        if (!SingSettings.englishTranslationFallback) {
            releaseGate()
            if (previous != null) {
                val previousVm = previous.viewModel.get()
                if (previousVm != null) {
                    restoreLocale(previousVm, localeField ?: field, previous.originalLocale)
                    if (previousVm !== viewModel && systemLocale != null) restoreLocale(viewModel, field, systemLocale)
                }
            }
            return
        }
        // A new song replaces the previous load: its held result is stale.
        val oldVm = previous?.viewModel?.get()
        if (previous != null && oldVm != null) {
            // Restore any English locale we applied, then request the system locale below.
            restoreLocale(oldVm, localeField ?: field, previous.originalLocale)
            if (oldVm !== viewModel && systemLocale != null) restoreLocale(viewModel, field, systemLocale)
        }
        releaseGate()
        val locale = try {
            if (field != null && systemLocale != null) field.set(viewModel, systemLocale)
            systemLocale ?: field?.get(viewModel) as? String ?: "en-US"
        } catch (t: Throwable) {
            logError("Failed to apply system lyrics locale", t)
            systemLocale ?: "en-US"
        }
        synchronized(stateLock) {
            activeLoad = LoadState(
                viewModel = WeakReference(viewModel),
                playbackItem = playbackItem?.let { WeakReference(it) },
                itemKey = itemKey,
                originalLocale = locale,
                generation = generation
            )
        }
    }

    fun onSettingsChanged() {
        if (SingSettings.englishTranslationFallback) return
        val state = synchronized(stateLock) {
            activeLoad.also { activeLoad = null }
        }
        state?.done = true
        publishHeldLyrics("fallback turned off")
        if (state == null) return
        val viewModel = state.viewModel.get() ?: return
        restoreLocale(viewModel, localeField, state.originalLocale)
    }

    /**
     * Another hook short-circuited the host's load (third-party lyrics were pushed directly).
     * Drop the previous track's pending fallback/gate so a late parse cannot act on stale state.
     */
    fun cancelPendingLoad(reason: String, restoreLocale: Boolean = true) {
        val state = synchronized(stateLock) {
            activeLoad.also { activeLoad = null }
        }
        state?.done = true
        releaseGate()
        if (state == null) return
        if (restoreLocale) {
            val viewModel = state.viewModel.get()
            if (viewModel != null) {
                restoreLocale(viewModel, localeField, state.originalLocale)
            }
        }
        logInfo("Cancelled pending English lyrics fallback ($reason)")
    }

    /**
     * PlayerLyricsViewModel publishes its lyrics result with
     * ExtensionsKt.x(MutableLiveData, value). The pipeline calls this to keep the first,
     * still untranslated result away from the fragment until the English one arrives.
     */
    fun onPublish(liveData: Any?, value: Any?): PublishDecision {
        val gate = publishGate ?: return PublishDecision.ProceedOriginal
        return try {
            if (liveData == null || liveData !== gate.liveData.get()) {
                return PublishDecision.ProceedOriginal
            }
            synchronized(stateLock) {
                if (publishGate !== gate) return PublishDecision.ProceedOriginal
                val firstPtr = firstLyricsPtr(value)
                if (gate.suppressFirst) {
                    publishGate = null
                    gate.heldValue = null
                    gate.suppressFirst = false
                    if (firstPtr === gate.firstLyrics.get()) {
                        // The retry result was already published; drop the racing first result.
                        return PublishDecision.Hold
                    }
                    return PublishDecision.ProceedOriginal
                }
                if (!gate.firstResultHeld) {
                    if (firstPtr == null) return PublishDecision.ProceedOriginal
                    if (firstPtr !== gate.firstLyrics.get()) {
                        // The retry result arrived before the first result: publish it once
                        // and remember to swallow the first result when it shows up.
                        gate.suppressFirst = true
                        return PublishDecision.ProceedWith(value)
                    }
                    gate.heldValue = value
                    gate.firstResultHeld = true
                    logInfo("Holding the untranslated lyrics result until the English one is ready")
                    PublishDecision.Hold
                } else {
                    val held = gate.heldValue
                    publishGate = null
                    gate.heldValue = null
                    if ((gate.useHeldOnRelay || firstPtr == null) && held != null) {
                        PublishDecision.ProceedWith(held)
                    } else {
                        PublishDecision.ProceedOriginal
                    }
                }
            }
        } catch (t: Throwable) {
            logError("Failed to gate the lyrics result", t)
            PublishDecision.ProceedOriginal
        }
    }

    private fun firstLyricsPtr(value: Any?): Any? = try {
        ReflectionUtils.callMethod(value, "getFirst")
    } catch (_: Throwable) {
        null
    }

    /**
     * Inspects the parsed SongInfo after the host parser returned. [generation] is the
     * pipeline's current load generation, so a parse belonging to an older load is ignored.
     */
    fun onParsedSongInfo(songInfoPtr: Any, generation: Long) {
        val state = synchronized(stateLock) { activeLoad } ?: return
        if (state.done || state.generation != generation) return
        val viewModel = state.viewModel.get() ?: return markDone(state)
        val playbackItem = state.playbackItem?.get() ?: return markDone(state)

        try {
            if (!SingSettings.englishTranslationFallback) {
                restoreLocale(viewModel, localeField, state.originalLocale)
                releaseGate()
                markDone(state)
                return
            }

            val songInfo = ReflectionUtils.callMethod(songInfoPtr, "get") ?: return
            val field = localeField ?: resolveLocaleField(viewModel, state.originalLocale) ?: return
            val requestedLocale = field.get(viewModel) as? String ?: state.originalLocale

            if (hasTranslation(songInfo, requestedLocale)) {
                releaseGate()
                markDone(state)
                return
            }

            val availableEnglish = findEnglishTranslation(songInfo)
            if (availableEnglish != null) {
                field.set(viewModel, availableEnglish)
                logInfo(
                    "Using Apple lyrics translation fallback $availableEnglish " +
                        "for ${state.itemKey} (requested $requestedLocale)"
                )
                // The pending publish already carries this translation: let it through.
                releaseGate()
                markDone(state)
                return
            }

            if (state.fallbackAttempted) {
                field.set(viewModel, state.originalLocale)
                logInfo("No Apple English lyrics translation available for ${state.itemKey}")
                val gate = publishGate
                if (gate != null) {
                    gate.useHeldOnRelay = true
                } else {
                    publishHeldLyrics("no English translation available")
                }
                markDone(state)
                return
            }

            state.fallbackAttempted = true
            installGate(viewModel, songInfoPtr)
            mainHandler.post {
                val currentState = synchronized(stateLock) { activeLoad }
                if (currentState !== state || state.done) return@post
                if (!SingSettings.englishTranslationFallback) {
                    try {
                        restoreLocale(viewModel, field, state.originalLocale)
                    } catch (t: Throwable) {
                        logError("Failed to restore the original lyrics locale", t)
                    }
                    publishHeldLyrics("fallback turned off")
                    markDone(state)
                    return@post
                }
                try {
                    field.set(viewModel, ENGLISH_REQUEST_LOCALE)
                    invokingFallback.set(true)
                    invokeLoadLyrics(viewModel, playbackItem)
                    logInfo(
                        "Requested Apple English lyrics translation for ${state.itemKey} " +
                            "after $requestedLocale was unavailable"
                    )
                } catch (t: Throwable) {
                    runCatching { restoreLocale(viewModel, field, state.originalLocale) }
                    publishHeldLyrics("English request failed")
                    markDone(state)
                    logError("Failed to request English lyrics translation fallback", t)
                } finally {
                    invokingFallback.remove()
                }
            }
        } catch (t: Throwable) {
            runCatching { restoreLocale(viewModel, localeField, state.originalLocale) }
            releaseGate()
            markDone(state)
            logError("Failed to inspect lyrics translations", t)
        }
    }

    /**
     * Starts holding the lyrics result of the first parse. The retry that arrives
     * later is the only result the lyrics list will rebuild for.
     */
    private fun installGate(viewModel: Any, firstLyrics: Any) {
        val liveData = try {
            ReflectionUtils.callMethod(viewModel, "getLyricsResult")
                ?: ReflectionUtils.getObjectField(viewModel, "mLyricsResult")
        } catch (_: Throwable) {
            ReflectionUtils.getObjectField(viewModel, "mLyricsResult")
        }
        if (liveData == null) {
            logInfo("English translation fallback: lyrics result not reachable, the list may refresh twice")
            return
        }
        val gate = PublishGate(WeakReference(liveData), WeakReference(firstLyrics))
        synchronized(stateLock) { publishGate = gate }
        mainHandler.postDelayed({
            publishHeldGate(gate, "English translation did not arrive in time")
        }, PUBLISH_TIMEOUT_MS)
    }

    private fun releaseGate() {
        val gate = synchronized(stateLock) {
            publishGate.also { publishGate = null }
        }
        gate?.heldValue = null
    }

    private fun publishHeldLyrics(reason: String) {
        val gate = publishGate ?: return
        publishHeldGate(gate, reason)
    }

    private fun publishHeldGate(gate: PublishGate, reason: String) {
        val value = synchronized(stateLock) {
            if (publishGate !== gate) return
            val held = gate.heldValue
            publishGate = null
            gate.heldValue = null
            held
        } ?: return
        try {
            ReflectionUtils.callMethod(gate.liveData.get(), "setValue", value)
            logInfo("Published the lyrics parsed before the English fallback ($reason)")
        } catch (t: Throwable) {
            logError("Failed to publish the held lyrics result", t)
        }
    }

    private fun markDone(state: LoadState) {
        // Keep the finished state in activeLoad so a later load or setting change can still
        // restore the original locale (we may have switched the view model to English).
        synchronized(stateLock) {
            state.done = true
        }
    }

    private fun restoreLocale(viewModel: Any, field: Field?, locale: String) {
        if (field == null) return
        try {
            field.set(viewModel, locale)
        } catch (t: Throwable) {
            logError("Failed to restore the lyrics locale", t)
        }
    }

    private fun hasTranslation(songInfo: Any, locale: String): Boolean =
        try {
            ReflectionUtils.callMethod(songInfo, "hasTranslation", locale) as? Boolean == true
        } catch (_: Throwable) {
            false
        }

    private fun findEnglishTranslation(songInfo: Any): String? {
        val languages = try {
            ReflectionUtils.callMethod(songInfo, "getTranslationLanguages")
        } catch (_: Throwable) {
            null
        } ?: return null
        val values: Sequence<Any?> = when (languages) {
            is Iterable<*> -> languages.asSequence()
            is Array<*> -> languages.asSequence()
            else -> {
                val size = try {
                    (ReflectionUtils.callMethod(languages, "size") as? Number)?.toInt() ?: 0
                } catch (_: Throwable) {
                    0
                }
                (0 until size).asSequence().map { index ->
                    try {
                        ReflectionUtils.callMethod(languages, "get", index)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
        }
        for (item in values) {
            val locale = item as? String ?: continue
            val language = locale.substringBefore('-').substringBefore('_')
            if (language.equals("en", ignoreCase = true)) return locale
        }
        return null
    }

    private fun resolveLocaleField(viewModel: Any, expectedLocale: String?): Field? {
        localeField?.let { return it }
        ReflectionUtils.findField(viewModel.javaClass, "currentSystemLyricsLanguage")?.let {
            localeField = it
            return it
        }
        var current: Class<*>? = viewModel.javaClass
        while (current != null && current != Any::class.java) {
            current.declaredFields.firstOrNull { field ->
                !Modifier.isStatic(field.modifiers) && field.type == String::class.java && try {
                    field.isAccessible = true
                    expectedLocale != null && field.get(viewModel) == expectedLocale
                } catch (_: Throwable) {
                    false
                }
            }?.let {
                localeField = it
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun resolveSystemLyricsLocale(classLoader: ClassLoader?): String? = try {
        val localeUtil = classLoader?.let {
            ReflectionUtils.findClass(
                "com.apple.android.music.playback.util.LocaleUtil",
                it
            )
        } ?: return null
        val method = localeUtil.declaredMethods.firstOrNull {
            Modifier.isStatic(it.modifiers) &&
                it.returnType == String::class.java &&
                it.parameterTypes.isEmpty() &&
                it.name == "getSystemLyricsLanguage"
        } ?: return null
        method.isAccessible = true
        method.invoke(null) as? String
    } catch (_: Throwable) {
        null
    }

    companion object {
        private const val ENGLISH_REQUEST_LOCALE = "en-US"

        /** Upper bound for the English request; after this the first result is shown. */
        private const val PUBLISH_TIMEOUT_MS = 2500L
    }
}
