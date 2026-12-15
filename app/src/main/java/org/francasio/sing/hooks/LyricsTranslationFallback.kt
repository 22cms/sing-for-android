package org.francasio.sing.hooks

import android.os.Handler
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Field
import java.lang.reflect.Method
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
 */
class LyricsTranslationFallback(
    private val mainHandler: Handler,
    private val registerHook: (Executable, (XposedInterface.Chain) -> Any?) -> Unit,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private data class LoadState(
        val viewModel: WeakReference<Any>,
        val playbackItem: WeakReference<Any>,
        val itemKey: String,
        val originalLocale: String,
        var fallbackAttempted: Boolean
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
    }

    private val stateLock = Any()
    private val invokingFallback = ThreadLocal<Boolean>()
    private var activeLoad: LoadState? = null
    private var localeField: Field? = null
    private var loadLyricsMethod: Method? = null
    @Volatile private var publishGate: PublishGate? = null

    fun install(classLoader: ClassLoader) {
        try {
            val viewModelClass = ReflectionUtils.findClass(
                "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                classLoader
            ) ?: return
            val playbackItemClass = ReflectionUtils.findClass(
                "com.apple.android.music.model.PlaybackItem",
                classLoader
            ) ?: return
            val parserClass = ReflectionUtils.findClass(
                "com.apple.android.music.ttml.javanative.TTMLParser\$TTMLParserNative",
                classLoader
            ) ?: return
            val songInfoPtrClass = ReflectionUtils.findClass(
                "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr",
                classLoader
            ) ?: return

            val loadMethod = ReflectionUtils.findMethodBySignature(
                viewModelClass,
                Void.TYPE,
                playbackItemClass
            ) ?: return
            val parseMethod = ReflectionUtils.findMethodBySignature(
                parserClass,
                songInfoPtrClass,
                String::class.java
            ) ?: return
            loadLyricsMethod = loadMethod

            registerHook(loadMethod) { chain ->
                val viewModel = chain.thisObject
                val playbackItem = chain.getArg(0)
                val isFallback = invokingFallback.get() == true
                val systemLocale = resolveSystemLyricsLocale(classLoader)
                val field = resolveLocaleField(viewModel, systemLocale)

                if (!SingSettings.englishTranslationFallback) {
                    synchronized(stateLock) { activeLoad = null }
                    releaseGate()
                    return@registerHook chain.proceed()
                }

                if (!isFallback) {
                    // A new song replaces the previous load: its held result is stale.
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
                            WeakReference(viewModel),
                            WeakReference(playbackItem),
                            itemKey(playbackItem),
                            locale,
                            fallbackAttempted = false
                        )
                    }
                }
                chain.proceed()
            }

            registerHook(parseMethod) { chain ->
                val songInfoPtr = chain.proceed()
                if (songInfoPtr != null) handleParsedSongInfo(songInfoPtr)
                songInfoPtr
            }

            hookLyricsPublisher(classLoader)

            logInfo("Installed locale-independent English lyrics translation fallback")
        } catch (t: Throwable) {
            logError("Failed to install English lyrics translation fallback", t)
        }
    }

    fun onSettingsChanged() {
        if (SingSettings.englishTranslationFallback) return
        val state = synchronized(stateLock) {
            activeLoad.also { activeLoad = null }
        } ?: return
        publishHeldLyrics("fallback turned off")
        val viewModel = state.viewModel.get() ?: return
        try {
            localeField?.set(viewModel, state.originalLocale)
        } catch (t: Throwable) {
            logError("Failed to cancel English lyrics translation fallback", t)
        }
    }

    /**
     * Another hook short-circuited the host's load (third-party lyrics were pushed directly).
     * Drop the previous track's pending fallback/gate so a late parse cannot act on stale state.
     */
    fun cancelPendingLoad(reason: String) {
        val state = synchronized(stateLock) {
            activeLoad.also { activeLoad = null }
        }
        releaseGate()
        if (state == null) return
        val viewModel = state.viewModel.get() ?: return
        try {
            localeField?.set(viewModel, state.originalLocale)
        } catch (t: Throwable) {
            logError("Failed to restore lyrics locale after external load", t)
        }
        logInfo("Cancelled pending English lyrics fallback ($reason)")
    }

    /**
     * PlayerLyricsViewModel publishes its lyrics result with
     * ExtensionsKt.x(MutableLiveData, value). Hooking it keeps the first, still
     * untranslated result away from the fragment until the English one arrives.
     */
    private fun hookLyricsPublisher(classLoader: ClassLoader) {
        val extensionsClass = ReflectionUtils.findClass(
            "com.apple.android.music.utils.ExtensionsKt",
            classLoader
        )
        val mutableLiveDataClass = ReflectionUtils.findClass(
            "androidx.lifecycle.MutableLiveData",
            classLoader
        )
        val setValueMethod = if (extensionsClass != null && mutableLiveDataClass != null) {
            ReflectionUtils.findMethod(extensionsClass, "x", mutableLiveDataClass, Any::class.java)
        } else {
            null
        }
        if (setValueMethod == null) {
            logInfo("English translation fallback: lyrics publisher not found, the list may refresh twice")
            return
        }
        registerHook(setValueMethod) { chain -> handleLyricsPublish(chain) }
        logInfo("Hooked lyrics result publishing for the English translation fallback")
    }

    private fun handleLyricsPublish(chain: XposedInterface.Chain): Any? {
        val gate = publishGate ?: return chain.proceed()
        return try {
            val liveData = chain.getArg(0)
            if (liveData == null || liveData !== gate.liveData.get()) {
                return chain.proceed()
            }
            val value = chain.getArg(1)
            if (!gate.firstResultHeld) {
                if (firstLyricsPtr(value) !== gate.firstLyrics.get()) return chain.proceed()
                gate.heldValue = value
                gate.firstResultHeld = true
                logInfo("Holding the untranslated lyrics result until the English one is ready")
                null
            } else {
                val held = gate.heldValue
                publishGate = null
                gate.heldValue = null
                if (gate.useHeldOnRelay && held != null) {
                    chain.proceed(arrayOf(liveData, held))
                } else if (firstLyricsPtr(value) == null && held != null) {
                    // The English request failed: keep the lyrics we already parsed.
                    chain.proceed(arrayOf(liveData, held))
                } else {
                    chain.proceed()
                }
            }
        } catch (t: Throwable) {
            logError("Failed to gate the lyrics result", t)
            chain.proceed()
        }
    }

    private fun firstLyricsPtr(value: Any?): Any? = try {
        ReflectionUtils.callMethod(value, "getFirst")
    } catch (_: Throwable) {
        null
    }

    private fun handleParsedSongInfo(songInfoPtr: Any) {
        val state = synchronized(stateLock) { activeLoad } ?: return
        val viewModel = state.viewModel.get() ?: return clearState(state)
        val playbackItem = state.playbackItem.get() ?: return clearState(state)

        if (!SingSettings.englishTranslationFallback) {
            try {
                localeField?.set(viewModel, state.originalLocale)
            } catch (t: Throwable) {
                logError("Failed to restore the original lyrics locale", t)
            }
            releaseGate()
            clearState(state)
            return
        }

        try {
            val songInfo = ReflectionUtils.callMethod(songInfoPtr, "get") ?: return
            val field = localeField ?: resolveLocaleField(viewModel, state.originalLocale) ?: return
            val requestedLocale = field.get(viewModel) as? String ?: state.originalLocale

            if (hasTranslation(songInfo, requestedLocale)) {
                releaseGate()
                clearState(state)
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
                clearState(state)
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
                clearState(state)
                return
            }

            state.fallbackAttempted = true
            installGate(viewModel, songInfoPtr)
            mainHandler.post {
                val currentState = synchronized(stateLock) { activeLoad }
                if (currentState !== state) return@post
                if (!SingSettings.englishTranslationFallback) {
                    field.set(viewModel, state.originalLocale)
                    publishHeldLyrics("fallback turned off")
                    clearState(state)
                    return@post
                }
                try {
                    field.set(viewModel, ENGLISH_REQUEST_LOCALE)
                    invokingFallback.set(true)
                    loadLyricsMethod?.invoke(viewModel, playbackItem)
                    logInfo(
                        "Requested Apple English lyrics translation for ${state.itemKey} " +
                            "after $requestedLocale was unavailable"
                    )
                } catch (t: Throwable) {
                    field.set(viewModel, state.originalLocale)
                    publishHeldLyrics("English request failed")
                    clearState(state)
                    logError("Failed to request English lyrics translation fallback", t)
                } finally {
                    invokingFallback.remove()
                }
            }
        } catch (t: Throwable) {
            clearState(state)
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
        publishGate = gate
        mainHandler.postDelayed({
            publishHeldGate(gate, "English translation did not arrive in time")
        }, PUBLISH_TIMEOUT_MS)
    }

    private fun releaseGate() {
        publishGate = null
    }

    private fun publishHeldLyrics(reason: String) {
        val gate = publishGate ?: return
        publishHeldGate(gate, reason)
    }

    private fun publishHeldGate(gate: PublishGate, reason: String) {
        if (publishGate !== gate) return
        val value = gate.heldValue
        publishGate = null
        gate.heldValue = null
        if (value == null) return
        try {
            ReflectionUtils.callMethod(gate.liveData.get(), "setValue", value)
            logInfo("Published the lyrics parsed before the English fallback ($reason)")
        } catch (t: Throwable) {
            logError("Failed to publish the held lyrics result", t)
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
                !Modifier.isStatic(field.modifiers) && field.type == String::class.java && run {
                    field.isAccessible = true
                    expectedLocale != null && field.get(viewModel) == expectedLocale
                }
            }?.let {
                localeField = it
                return it
            }
            current = current.superclass
        }
        return null
    }

    private fun resolveSystemLyricsLocale(classLoader: ClassLoader): String? = try {
        val localeUtil = ReflectionUtils.findClass(
            "com.apple.android.music.playback.util.LocaleUtil",
            classLoader
        ) ?: return null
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

    private fun itemKey(playbackItem: Any): String = try {
        ReflectionUtils.callMethod(playbackItem, "getId")?.toString()
            ?: "item@${System.identityHashCode(playbackItem)}"
    } catch (_: Throwable) {
        "item@${System.identityHashCode(playbackItem)}"
    }

    private fun clearState(state: LoadState) {
        synchronized(stateLock) {
            if (activeLoad === state) activeLoad = null
        }
    }

    companion object {
        private const val ENGLISH_REQUEST_LOCALE = "en-US"

        /** Upper bound for the English request; after this the first result is shown. */
        private const val PUBLISH_TIMEOUT_MS = 2500L
    }
}
