package org.francasio.sing.hooks

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.widget.Toast
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.R
import org.francasio.sing.lyrics.LyricsFetcher
import org.francasio.sing.lyrics.LyricsQuery
import org.francasio.sing.lyrics.LyricsSource
import org.francasio.sing.lyrics.LyricsSourceStore
import org.francasio.sing.lyrics.LyricsTranslator
import org.francasio.sing.lyrics.TtmlBuilder
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.LyricsSourceCard
import org.francasio.sing.util.ModuleResources
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale

/**
 * Lets the player take lyrics from a third-party API.
 *
 * Two host methods carry the whole flow:
 *  - `PlayerLyricsViewModel.loadLyrics(PlaybackItem)` tells us which track is showing and
 *    is called again to make the app reload its lyrics.
 *  - `TTMLParser.TTMLParserNative.songInfoFromTTML(String)` is the single place where the
 *    downloaded text becomes the lyrics model. Replacing its argument swaps the lyrics
 *    without touching the parser or the view.
 *
 * The chosen source belongs to one track. Lyrics fetched from a third-party source are saved
 * per track and shown on every later play of that track, even when Apple hands over its own
 * lyrics, until the user presses the refresh button or picks Apple Music in the card.
 *
 * All providers hand back Apple TTML, either directly or built from their LRC.
 */
class LyricsSourceHub(
    private val mainHandler: Handler,
    /** Path of the module APK, for the module strings and theme of the card. */
    private val moduleApkPath: () -> String?,
    private val registerHook: (Executable, (XposedInterface.Chain) -> Any?) -> Unit,
    /** Rebuilds the lyrics page from a parsed SongInfo; see [respawn]. */
    private val respawnLyricsPage: (Any) -> Unit,
    /** Lets the English fallback drop a pending load skipped by an early return below. */
    private val onExternalLoadReplaced: () -> Unit = {},
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private var viewModelRef: WeakReference<Any>? = null
    private var itemRef: WeakReference<Any>? = null
    private var loadLyricsMethod: Method? = null
    private var parseLyricsMethod: Method? = null

    /** True once the host parsed lyrics after the last load; a missing page needs a respawn. */
    @Volatile
    private var parsedSinceLoad = false

    /** Bumped on every load, so a late respawn does not belong to an older track. */
    @Volatile
    private var loadGeneration = 0

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var currentQuery: LyricsQuery? = null

    /** Track key and TTML the player is showing, so the translation starts from those words. */
    @Volatile
    private var shown: Pair<String, String>? = null

    /** Track key and the language the player's parser read for the shown lyrics. */
    @Volatile
    private var shownLanguage: Pair<String, String?>? = null

    private val card by lazy { LyricsSourceCard(moduleApkPath, logInfo, logError) }

    private val fetchLock = Any()
    private val inFlightFetches =
        HashMap<String, MutableList<(LyricsSourceStore.Failure?) -> Unit>>()
    private val writerBackfillAttempted: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    fun install(classLoader: ClassLoader) {
        try {
            val viewModelClass = ReflectionUtils.findClass(
                "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                classLoader
            ) ?: return logError("Lyrics source: PlayerLyricsViewModel not found", null)
            val playbackItemClass = ReflectionUtils.findClass(
                "com.apple.android.music.model.PlaybackItem",
                classLoader
            ) ?: return logError("Lyrics source: PlaybackItem not found", null)
            val parserClass = ReflectionUtils.findClass(
                "com.apple.android.music.ttml.javanative.TTMLParser\$TTMLParserNative",
                classLoader
            ) ?: return logError("Lyrics source: TTMLParserNative not found", null)
            val songInfoPtrClass = ReflectionUtils.findClass(
                "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr",
                classLoader
            ) ?: ReflectionUtils.findClass(
                "com.apple.android.music.ttml.SongInfo\$SongInfoPtr",
                classLoader
            ) ?: ReflectionUtils.findReferencedType(
                parserClass,
                "SongInfo\$SongInfoPtr"
            ) ?: return logError("Lyrics source: SongInfo\$SongInfoPtr not found", null)

            // Both methods are found by signature, so a rename in the next build cannot break
            // them: loadLyrics is the view model's only void(PlaybackItem) method, and the
            // parser's only method that turns a String into SongInfoPtr.
            val loadMethod = ReflectionUtils.findMethodBySignature(
                viewModelClass,
                Void.TYPE,
                playbackItemClass
            ) ?: return logError("Lyrics source: loadLyrics(PlaybackItem) not found", null)
            val parseMethod = ReflectionUtils.findMethodBySignature(
                parserClass,
                songInfoPtrClass,
                String::class.java
            ) ?: return logError("Lyrics source: songInfoFromTTML(String) not found", null)

            loadLyricsMethod = loadMethod
            parseLyricsMethod = parseMethod

            registerHook(loadMethod) { chain ->
                val viewModel = chain.thisObject
                val item = chain.getArg(0)
                viewModelRef = WeakReference(viewModel)
                if (item != null) {
                    itemRef = WeakReference(item)
                    currentQuery = LyricsQuery.from(item)
                    val context = resolveAppContext(viewModel)
                    if (context != null) appContext = context
                    LyricsSourceStore.load(appContext)
                }
                parsedSinceLoad = false
                // Apple marks some tracks as without lyrics and returns before it parses
                // anything, so the parse hook below never runs for them. The saved lyrics go
                // straight into the player's lyrics result instead.
                val missingAtApple = item != null && currentQuery != null &&
                    !appleHasLyrics(item) && SingSettings.isThirdPartyLyricsEnabled(appContext)
                if (missingAtApple) {
                    val query = currentQuery!!
                    val saved = LyricsSourceStore.saved(query.key)
                    if (saved != null) shown = query.key to saved.ttml
                    if (saved != null && pushLyricsResult(viewModel, saved)) {
                        onExternalLoadReplaced()
                        logInfo(
                            "Lyrics source ${labelWithDetail(saved.source, saved.detail)}: shown " +
                                "for a track Apple has no lyrics for (${query.title})"
                        )
                        backfillSpicyWriters(query)
                        return@registerHook null
                    }
                }
                val result = chain.proceed()
                currentQuery?.let {
                    scheduleRespawn(it)
                    backfillSpicyWriters(it)
                }
                result
            }

            registerHook(parseMethod) { chain ->
                val query = currentQuery
                // The words about to be parsed are the ones on screen, Apple's own or saved.
                val incoming = chain.getArg(0) as? String
                if (query != null && incoming != null) shown = query.key to incoming
                // The settings toggle rules the feature: off means Apple's own lyrics. Lyrics
                // the user translated are kept even then, so the translation is not lost.
                val saved = if (query != null) LyricsSourceStore.saved(query.key) else null
                if (query != null && saved != null &&
                    (SingSettings.isThirdPartyLyricsEnabled(appContext) || saved.translated)
                ) {
                    // Lyrics saved on an earlier play win over Apple's own.
                    shown = query.key to saved.ttml
                    logInfo("Lyrics source ${saved.source.label}: saved TTML for ${query.title}")
                    parsedSinceLoad = true
                    val result = chain.proceed(arrayOf<Any?>(saved.ttml))
                    rememberLanguage(query, result)
                    return@registerHook result
                }
                val result = chain.proceed()
                rememberLanguage(query, result)
                result
            }

            logInfo("Installed third-party lyrics source support")
        } catch (t: Throwable) {
            logError("Failed to install third-party lyrics source support", t)
        }
    }

    /**
     * True when the player should offer our own translate button in place of Apple's:
     * the translation setting is on, the device is online, the words on screen are timed,
     * and they carry no translation in the system language yet.
     */
    fun canOfferTranslation(): Boolean {
        if (!SingSettings.isLyricsTranslationEnabled(appContext)) return false
        val query = currentQuery ?: return false
        val (key, ttml) = shown ?: return false
        if (key != query.key) return false
        if (!isOnline(appContext)) return false
        if (!LyricsTranslator.hasSync(ttml)) return false
        val language = targetLanguage()
        // A song already sung in the system language needs no translation. Apple hides its own
        // button for exactly this case, using the language its parser reads from the document.
        if (isLanguage(shownLanguage?.takeIf { it.first == key }?.second, language)) return false
        if (isLanguage(LyricsTranslator.lyricsLanguage(ttml), language)) return false
        return !LyricsTranslator.hasTranslation(ttml, language)
    }

    /** True when [value] is [language] or one of its regional variants. */
    private fun isLanguage(value: String?, language: String): Boolean {
        val code = value?.trim()?.replace('_', '-')?.substringBefore('-')?.lowercase()
        return !code.isNullOrEmpty() && code != "und" && code == language
    }

    /** Reads the lyrics language Apple's parser found, and keeps it with the shown track key. */
    private fun rememberLanguage(query: LyricsQuery?, songInfoPtr: Any?) {
        if (query == null) {
            shownLanguage = null
            return
        }
        val language = try {
            val native = ReflectionUtils.callMethod(songInfoPtr, "get")
            ReflectionUtils.callMethod(native, "getLanguage") as? String
        } catch (_: Throwable) {
            null
        }
        shownLanguage = query.key to language
    }

    /** Translates the words on screen; [onResult] gets true when a translated copy is saved. */
    fun translateShown(onResult: (Boolean) -> Unit) {
        val query = currentQuery
        if (query == null) {
            onResult(false)
            return
        }
        translateLyrics(query, onResult)
    }

    /** Name shown in the player menu, with the LyricsPlus community source in parentheses. */
    fun currentSourceLabel(): String {
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return LyricsSource.APPLE_MUSIC.label
        val query = currentQuery ?: return LyricsSource.APPLE_MUSIC.label
        val saved = LyricsSourceStore.saved(query.key) ?: return LyricsSource.APPLE_MUSIC.label
        return labelWithDetail(saved.source, saved.detail)
    }

    /**
     * Uploader and maker of the Spicy Lyrics community sync now on screen, for its footer.
     * Null for every other source and when third-party lyrics are off.
     */
    fun currentSpicyCredit(): org.francasio.sing.lyrics.SpicyCredit? {
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return null
        val query = currentQuery ?: return null
        val saved = LyricsSourceStore.saved(query.key) ?: return null
        return if (saved.source == LyricsSource.SPICY_LYRICS) saved.credit else null
    }

    fun openCard(activity: Activity) {
        val query = currentQuery
        val active = query?.let { LyricsSourceStore.activeSource(it.key) } ?: LyricsSource.APPLE_MUSIC
        val failures = if (query != null) {
            LyricsSourceStore.failuresFor(query.key)
        } else {
            emptyMap()
        }
        val translated = query != null && LyricsSourceStore.isTranslated(query.key)
        card.show(
            activity = activity,
            selected = active,
            failures = failures,
            translated = translated,
            // Undo must stay available offline/for already translated lyrics; fresh
            // translation uses the same eligibility rules as the in-player button.
            canTranslate = translated || canOfferTranslation(),
            onTranslate = { done ->
                // The sheet flips the button itself, so ask the store, not the value from open.
                when {
                    query == null -> done(false)
                    LyricsSourceStore.isTranslated(query.key) -> undoTranslation(query, done)
                    else -> translateLyrics(query, done)
                }
            },
            onSelect = { source, done ->
                if (query == null) {
                    done(LyricsSourceStore.Failure.NOT_FOUND)
                } else {
                    selectSource(source, query, done)
                }
            },
            onRefresh = { done ->
                if (query == null) done(false) else refresh(query, done)
            }
        )
    }

    /** [onResult] gets null on success, or the reason the source gave no lyrics. */
    private fun selectSource(
        source: LyricsSource,
        query: LyricsQuery,
        onResult: (LyricsSourceStore.Failure?) -> Unit
    ) {
        if (source == LyricsSource.APPLE_MUSIC) {
            // Drop the saved copy, so Apple's own lyrics are used from now on.
            LyricsSourceStore.clearTrack(query.key)
            logInfo("Lyrics source Apple Music: saved lyrics of ${query.title} dropped")
            reloadLyricsIfCurrent(query)
            onResult(null)
            return
        }
        val saved = LyricsSourceStore.saved(query.key)
        if (saved != null && saved.source == source) {
            reloadLyricsIfCurrent(query)
            onResult(null)
            return
        }
        fetchInto(source, query, force = false, onResult = onResult)
    }

    /** Forgets the saved lyrics of this track, then fetches them again from the chosen source. */
    private fun refresh(query: LyricsQuery, onResult: (Boolean) -> Unit) {
        val source = LyricsSourceStore.activeSource(query.key)
        LyricsSourceStore.clearTrack(query.key)
        if (!source.isRemote) {
            reloadLyricsIfCurrent(query)
            onResult(true)
            return
        }
        fetchInto(source, query, force = true) { failure -> onResult(failure == null) }
    }

    /**
     * Old saved Spicy lyrics have no stored SongWriters and may carry a wrong one. Ask Spicy
     * once for the real writers, save them, and reload the lyrics page.
     */
    private fun backfillSpicyWriters(query: LyricsQuery) {
        val saved = LyricsSourceStore.saved(query.key) ?: return
        if (saved.source != LyricsSource.SPICY_LYRICS || saved.writers.isNotEmpty()) return
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return
        val key = SingSettings.getSpicyLyricsKey(appContext)
        if (key.isBlank()) return
        if (!writerBackfillAttempted.add(token(LyricsSource.SPICY_LYRICS, query))) return
        Thread {
            val fetched = runCatching {
                LyricsFetcher.fetch(LyricsSource.SPICY_LYRICS, query, key)
            }.getOrNull()
            if (fetched == null || fetched.appleFallback || fetched.writers.isEmpty()) return@Thread
            mainHandler.post {
                val current = LyricsSourceStore.saved(query.key) ?: return@post
                if (current.source != LyricsSource.SPICY_LYRICS) return@post
                LyricsSourceStore.put(
                    trackKey = query.key,
                    source = current.source,
                    ttml = TtmlBuilder.setSongwriters(current.ttml, fetched.writers),
                    detail = current.detail ?: fetched.detail,
                    translated = current.translated,
                    originalTtml = current.originalTtml?.let {
                        TtmlBuilder.setSongwriters(it, fetched.writers)
                    },
                    credit = current.credit,
                    writers = fetched.writers
                )
                if (currentQuery?.key == query.key) reloadLyrics()
                logInfo("Lyrics source Spicy Lyrics: writers restored for ${query.title}")
            }
        }.start()
    }

    private fun fetchInto(
        source: LyricsSource,
        query: LyricsQuery,
        force: Boolean,
        onResult: (LyricsSourceStore.Failure?) -> Unit
    ) {
        if (!force) {
            val saved = LyricsSourceStore.saved(query.key)
            if (saved != null && saved.source == source) {
                onResult(null)
                return
            }
        }
        val spicyKey = SingSettings.getSpicyLyricsKey(appContext)
        if (source == LyricsSource.SPICY_LYRICS && spicyKey.isBlank()) {
            // A missing key is not an unavailable track: do not cache it, so adding the key
            // later makes this track work without a refresh.
            logInfo("Lyrics source ${source.label}: no API key for ${query.title}")
            onResult(LyricsSourceStore.Failure.KEY_NEEDED)
            return
        }
        val token = token(source, query)
        synchronized(fetchLock) {
            val pending = inFlightFetches[token]
            if (pending != null) {
                // Coalesce a second UI request for the same source/track into the
                // running fetch instead of reporting a spurious NOT_FOUND.
                pending.add(onResult)
                return
            }
            inFlightFetches[token] = mutableListOf(onResult)
        }
        Thread {
            val fetched = runCatching { LyricsFetcher.fetch(source, query, spicyKey) }.getOrNull()
            mainHandler.post {
                val callbacks = synchronized(fetchLock) {
                    inFlightFetches.remove(token)?.toList() ?: emptyList()
                }
                fun finish(failure: LyricsSourceStore.Failure?) {
                    for (callback in callbacks) {
                        try {
                            callback(failure)
                        } catch (t: Throwable) {
                            logError("Lyrics source callback failed", t)
                        }
                    }
                }
                when {
                    fetched == null -> {
                        LyricsSourceStore.markUnavailable(query.key, source)
                        logInfo("Lyrics source ${source.label}: no lyrics for ${query.title}")
                        finish(LyricsSourceStore.Failure.NOT_FOUND)
                    }
                    fetched.appleFallback -> {
                        val failure = LyricsSourceStore.Failure.APPLE_FALLBACK
                        LyricsSourceStore.markUnavailable(query.key, source, failure)
                        logInfo(
                            "Lyrics source ${source.label}: fell back to Apple for ${query.title}"
                        )
                        finish(failure)
                    }
                    else -> {
                        LyricsSourceStore.put(
                            trackKey = query.key,
                            source = source,
                            ttml = fetched.ttml,
                            detail = fetched.detail,
                            credit = fetched.credit,
                            writers = fetched.writers
                        )
                        reloadLyricsIfCurrent(query)
                        logInfo(
                            "Lyrics source ${labelWithDetail(source, fetched.detail)}: " +
                                "lyrics for ${query.title} saved"
                        )
                        finish(null)
                    }
                }
            }
        }.start()
    }

    /**
     * Translates the words on screen and saves the result in place of them, for this track.
     * [onResult] gets true when a translated copy is now saved.
     */
    private fun translateLyrics(query: LyricsQuery, onResult: (Boolean) -> Unit) {
        val ttml = shown?.takeIf { it.first == query.key }?.second
        if (ttml == null) {
            logInfo("Lyrics translation: no lyrics on screen for ${query.title}")
            onResult(false)
            return
        }
        val geminiKey = SingSettings.getGeminiApiKey(appContext)
        val useGemini = SingSettings.isGeminiTranslationEnabled(appContext)
        val model = SingSettings.getGeminiModel(appContext)
        val language = targetLanguage()
        val savedBeforeTranslation = LyricsSourceStore.saved(query.key)
        Thread {
            val outcome = runCatching {
                LyricsTranslator.translateWithResult(
                    ttml = ttml,
                    targetLanguage = language,
                    geminiKey = geminiKey,
                    model = model,
                    useGemini = useGemini,
                    // The artist tells Gemini who sings, so gendered words stay right.
                    title = query.title,
                    artist = query.artist
                )
            }.getOrElse {
                LyricsTranslator.TranslationResult(
                    geminiFailure = when {
                        useGemini && geminiKey.isBlank() -> LyricsTranslator.GeminiFailure.MISSING_KEY
                        useGemini -> LyricsTranslator.GeminiFailure.REQUEST_FAILED
                        else -> null
                    }
                )
            }
            val translated = outcome.ttml
            mainHandler.post {
                if (currentQuery?.key == query.key) {
                    showTranslationToast(outcome, useGemini)
                }
                if (translated == null) {
                    logInfo(
                        "Lyrics translation: no answer for ${query.title}" +
                            (outcome.geminiFailure?.let { " ($it)" } ?: "")
                    )
                    onResult(false)
                    return@post
                }
                val stillCurrent = currentQuery?.key == query.key
                val sameShown = stillCurrent && shown?.let { it.first == query.key && it.second == ttml } == true
                val savedNow = LyricsSourceStore.saved(query.key)
                if (savedNow != savedBeforeTranslation || (stillCurrent && !sameShown)) {
                    logInfo("Lyrics translation: lyrics changed while translating ${query.title}; result discarded")
                    onResult(false)
                    return@post
                }
                // Keep the words from before the first translation, so undo can return them.
                val original = when {
                    savedNow == null -> ttml
                    savedNow.translated -> savedNow.originalTtml
                    else -> savedNow.ttml
                }
                LyricsSourceStore.put(
                    trackKey = query.key,
                    source = savedNow?.source ?: LyricsSource.APPLE_MUSIC,
                    ttml = translated,
                    detail = savedNow?.detail,
                    translated = true,
                    originalTtml = original,
                    credit = savedNow?.credit,
                    writers = savedNow?.writers.orEmpty()
                )
                if (stillCurrent && sameShown) {
                    shown = query.key to translated
                    reloadLyrics()
                    onResult(true)
                    logInfo("Lyrics translation ($language): saved for ${query.title}")
                } else {
                    // Track switched while the request was in flight: keep the saved
                    // translation for the previous track, but do not touch the current player.
                    logInfo("Lyrics translation ($language): saved for previous track ${query.title}")
                    onResult(false)
                }
            }
        }.start()
    }

    /** Tells the user when Gemini was wanted but Google Translate was used instead. */
    private fun showTranslationToast(
        outcome: LyricsTranslator.TranslationResult,
        geminiRequested: Boolean
    ) {
        val keyMissing = outcome.geminiFailure == LyricsTranslator.GeminiFailure.MISSING_KEY
        val (resId, fallback) = when {
            outcome.ttml != null && geminiRequested && outcome.fallbackUsed -> {
                if (keyMissing) {
                    R.string.msg_gemini_key_missing_fallback to
                        "No Gemini API key set. Using Google Translate instead."
                } else {
                    R.string.msg_gemini_failed_fallback to
                        "Gemini translation failed. Using Google Translate instead."
                }
            }
            outcome.ttml == null -> when {
                geminiRequested && keyMissing -> {
                    R.string.msg_gemini_key_missing_translation to
                        "No Gemini API key set, and Google Translate failed."
                }
                geminiRequested && outcome.geminiFailure == LyricsTranslator.GeminiFailure.REQUEST_FAILED -> {
                    R.string.msg_gemini_failed_translation to
                        "Gemini translation failed, and Google Translate fallback also failed."
                }
                else -> {
                    R.string.msg_translation_failed to
                        "Could not translate lyrics. Check your connection and try again."
                }
            }
            else -> return
        }
        val context = appContext ?: return
        try {
            val text = runCatching {
                ModuleResources.get(context)?.getString(resId)
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallback
            Toast.makeText(
                context.applicationContext ?: context,
                text,
                Toast.LENGTH_LONG
            ).show()
        } catch (t: Throwable) {
            logError("Failed to show translation toast", t)
        }
    }

    /**
     * Puts the words from before the translation back. Apple's own lyrics are not saved, so
     * dropping the translated copy is enough to show them again.
     */
    private fun undoTranslation(query: LyricsQuery, onResult: (Boolean) -> Unit) {
        val saved = LyricsSourceStore.saved(query.key)
        if (saved == null || !saved.translated) {
            onResult(false)
            return
        }
        val original = saved.originalTtml
        if (saved.source == LyricsSource.APPLE_MUSIC || original == null) {
            LyricsSourceStore.clearTrack(query.key)
        } else {
            LyricsSourceStore.put(
                trackKey = query.key,
                source = saved.source,
                ttml = original,
                detail = saved.detail,
                credit = saved.credit,
                writers = saved.writers
            )
        }
        reloadLyricsIfCurrent(query)
        onResult(false)
        logInfo("Lyrics translation: undone for ${query.title}")
    }

    private fun reloadLyricsIfCurrent(query: LyricsQuery) {
        if (currentQuery?.key == query.key) reloadLyrics()
    }

    /** Asks the host to load the current track's lyrics again; our parse hook then wins. */
    private fun reloadLyrics() {
        val viewModel = viewModelRef?.get() ?: return
        val item = itemRef?.get() ?: return
        val method = loadLyricsMethod ?: return
        mainHandler.post {
            try {
                method.invoke(viewModel, item)
                logInfo("Reloading lyrics for the chosen source")
            } catch (t: Throwable) {
                logError("Failed to reload lyrics", t)
            }
        }
    }

    /**
     * Apple Music never parses lyrics for a track it marks as without lyrics, so the parse hook
     * above cannot help there: the player keeps its "no lyrics" page. A moment after the load,
     * when nothing was parsed, the saved TTML is parsed here and handed to the lyrics page.
     */
    private fun scheduleRespawn(query: LyricsQuery) {
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return
        if (LyricsSourceStore.saved(query.key) == null) return
        val generation = ++loadGeneration
        mainHandler.postDelayed({
            if (generation != loadGeneration || parsedSinceLoad) return@postDelayed
            respawn(query)
        }, RESPAWN_DELAY_MS)
    }

    private fun respawn(query: LyricsQuery) {
        val method = parseLyricsMethod ?: return
        val saved = LyricsSourceStore.saved(query.key) ?: return
        shown = query.key to saved.ttml
        // The view model path is the one the player itself uses, so it wins when it works.
        val viewModel = viewModelRef?.get()
        if (viewModel != null && pushLyricsResult(viewModel, saved)) {
            logInfo("Lyrics source ${saved.source.label}: lyrics page rebuilt for ${query.title}")
            return
        }
        try {
            val target = if (Modifier.isStatic(method.modifiers)) null else parserInstance(method)
            if (target == null && !Modifier.isStatic(method.modifiers)) {
                logInfo("Lyrics source: no parser instance, lyrics page not rebuilt")
                return
            }
            val songInfoPtr = method.invoke(target, saved.ttml)
            if (songInfoPtr == null) {
                logInfo("Lyrics source: parser returned nothing for ${query.title}")
                return
            }
            respawnLyricsPage(songInfoPtr)
            logInfo("Lyrics source ${saved.source.label}: lyrics page rebuilt for ${query.title}")
        } catch (t: Throwable) {
            logError("Failed to rebuild the lyrics page", t)
        }
    }

    /** True when the player itself has lyrics for this track, its own or the user's own file. */
    private fun appleHasLyrics(item: Any): Boolean {
        fun flag(name: String): Boolean = try {
            ReflectionUtils.callMethod(item, name) as? Boolean == true
        } catch (_: Throwable) {
            false
        }
        return flag("hasLyrics") || flag("hasCustomLyrics")
    }

    /**
     * Hands parsed lyrics to the player's lyrics view model, the same value its own loader
     * posts: the parsed lyrics and a null error. The value is a kotlin.Pair of the host's own
     * class loader, so it is built from the class of the value that is already there.
     */
    private fun pushLyricsResult(viewModel: Any, saved: LyricsSourceStore.SavedLyrics): Boolean {
        val method = parseLyricsMethod ?: return false
        val songInfoPtr = try {
            val target = if (Modifier.isStatic(method.modifiers)) null else parserInstance(method)
            if (target == null && !Modifier.isStatic(method.modifiers)) return false
            method.invoke(target, saved.ttml)
        } catch (t: Throwable) {
            logError("Failed to parse the saved lyrics", t)
            return false
        } ?: return false

        return try {
            // Ask the public getter first; the field name is the only part of this path that
            // could change in a later build.
            val liveData = try {
                ReflectionUtils.callMethod(viewModel, "getLyricsResult")
            } catch (_: Throwable) {
                null
            } ?: ReflectionUtils.getObjectField(viewModel, "mLyricsResult") ?: return false
            val current = try {
                ReflectionUtils.callMethod(liveData, "getValue")
            } catch (_: Throwable) {
                null
            }
            val pairClass = current?.javaClass ?: Class.forName(
                "kotlin.Pair",
                false,
                viewModel.javaClass.classLoader
            )
            val value = pairClass
                .getConstructor(Any::class.java, Any::class.java)
                .apply { isAccessible = true }
                .newInstance(songInfoPtr, null)
            // The player sets the lyrics language on every load; without it it shows no words.
            try {
                val native = ReflectionUtils.callMethod(songInfoPtr, "get")
                val language = ReflectionUtils.callMethod(
                    viewModel,
                    "getCurrentSystemLyricsLanguage"
                ) as? String
                if (native != null && language != null) {
                    ReflectionUtils.callMethod(native, "setScript", language)
                }
            } catch (_: Throwable) {
            }
            ReflectionUtils.callMethod(liveData, "setValue", value)
            rebuildTimeRangeMap(viewModel, songInfoPtr)
            true
        } catch (t: Throwable) {
            logError("Failed to hand the saved lyrics to the player", t)
            false
        }
    }

    /** Its private `buildTimeRangeToLyricsMap`, which every lyrics load fills in. */
    private fun rebuildTimeRangeMap(viewModel: Any, songInfoPtr: Any) {
        try {
            var cls: Class<*>? = viewModel.javaClass
            while (cls != null && cls != Any::class.java) {
                for (method in cls.declaredMethods) {
                    if (method.returnType != Void.TYPE || method.parameterTypes.size != 1) continue
                    if (method.parameterTypes[0] != songInfoPtr.javaClass) continue
                    if (Modifier.isStatic(method.modifiers)) continue
                    if (method.name.startsWith("access$")) continue
                    method.isAccessible = true
                    method.invoke(viewModel, songInfoPtr)
                    return
                }
                cls = cls.superclass
            }
        } catch (_: Throwable) {
        }
    }

    /** Instance for a non-static parser; the host normally exposes it as a static method. */
    private var parserObject: Any? = null

    private fun parserInstance(method: Method): Any? {
        parserObject?.let { return it }
        return try {
            method.declaringClass.getDeclaredConstructor().apply { isAccessible = true }
                .newInstance()
                .also { parserObject = it }
        } catch (t: Throwable) {
            null
        }
    }

    private fun labelWithDetail(source: LyricsSource, detail: String?): String =
        if (detail.isNullOrBlank()) source.label else "${source.label} ($detail)"

    private fun resolveAppContext(viewModel: Any): Context? = try {
        ReflectionUtils.callMethod(viewModel, "getApplication") as? Context
    } catch (_: Throwable) {
        null
    }

    /** The language our translations use, the same one the card's translate button picks. */
    private fun targetLanguage(): String = Locale.getDefault().language.ifEmpty { "en" }

    /** Connected to the internet, the same way Apple Music itself checks before a request. */
    private fun isOnline(context: Context?): Boolean {
        val manager = try {
            context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: Throwable) {
            null
        } ?: return true
        return try {
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            // Never hide the button because a permission or a vendor ROM broke the check.
            true
        }
    }

    private fun token(source: LyricsSource, query: LyricsQuery): String =
        source.key + "@" + query.key

    private companion object {
        /** The host needs a moment to empty its lyrics page before ours is pushed in. */
        const val RESPAWN_DELAY_MS = 900L
    }
}
