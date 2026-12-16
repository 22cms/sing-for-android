package org.francasio.sing.hooks

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.widget.Toast
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.lyrics.LyricsFetcher
import org.francasio.sing.lyrics.LyricsQuery
import org.francasio.sing.lyrics.LyricsSource
import org.francasio.sing.lyrics.LyricsSourceStore
import org.francasio.sing.lyrics.LyricsTranslator
import org.francasio.sing.lyrics.TtmlBuilder
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.ui.LyricsSourceCard
import org.francasio.sing.util.ModuleResources
import org.francasio.sing.util.TrackLanguageResolver
import java.lang.reflect.Executable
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
 * Both methods, and the lyrics publisher hook, are owned by [LyricsHostPipeline]. This class
 * keeps the source choice, the network fetch/cache, translation and the source card, while
 * the shared pipeline coordinates third-party lyrics with the English translation fallback.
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
    /** Rebuilds the lyrics page from a parsed SongInfo; see [LyricsHostPipeline]. */
    private val respawnLyricsPage: (Any) -> Unit,
    /** Kept for callers that clear their own load state when saved lyrics are pushed. */
    private val onExternalLoadReplaced: () -> Unit = {},
    /** Re-checks the in-player translate button after track language metadata arrives. */
    private val onTrackLanguageResolved: () -> Unit = {},
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    private val pipeline = LyricsHostPipeline.shared(
        mainHandler,
        registerHook,
        logInfo,
        logError
    )

    private val card by lazy { LyricsSourceCard(moduleApkPath, logInfo, logError) }

    @Volatile
    private var hostClassLoader: ClassLoader? = null

    private val trackLanguageResolver by lazy {
        TrackLanguageResolver(
            mainHandler = mainHandler,
            logInfo = logInfo,
            logError = logError,
            onResolved = { songId, _ ->
                val current = pipeline.currentQuery
                if (current != null && current.appleId == songId) {
                    onTrackLanguageResolved()
                    val translated = LyricsSourceStore.isTranslated(current.key)
                    card.updateCanTranslate(translated || canOfferTranslation())
                }
            }
        )
    }

    private class InFlightFetch(
        val id: Long,
        val callbacks: MutableList<(LyricsSourceStore.Failure?) -> Unit>
    )

    private val fetchLock = Any()
    private val inFlightFetches = HashMap<String, InFlightFetch>()
    private var fetchIdCounter = 0L

    private val epochLock = Any()
    private var epochCounter = 0L
    private val trackEpochs = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > TRACK_EPOCH_LIMIT
    }

    private val writerBackfillLock = Any()
    private val writerBackfillAttempted = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > WRITER_BACKFILL_LIMIT
    }

    init {
        pipeline.attachSource(object : LyricsHostPipeline.Source {
            override fun onLoadProceeded(query: LyricsQuery) {
                backfillSpicyWriters(query)
            }

            override fun onMissingAtAppleReplaced(
                query: LyricsQuery,
                saved: LyricsSourceStore.SavedLyrics
            ) {
                try {
                    onExternalLoadReplaced()
                } catch (t: Throwable) {
                    logError("Lyrics source replaced-load callback failed", t)
                }
                logInfo(
                    "Lyrics source ${labelWithDetail(saved.source, saved.detail)}: shown " +
                        "for a track Apple has no lyrics for (${query.title})"
                )
                backfillSpicyWriters(query)
            }

            override fun respawnLyricsPage(songInfo: Any) {
                this@LyricsSourceHub.respawnLyricsPage.invoke(songInfo)
            }
        })
    }

    fun install(classLoader: ClassLoader) {
        hostClassLoader = classLoader
        pipeline.install(classLoader)
        logInfo("Installed third-party lyrics source support")
    }

    /**
     * True when the player should offer our own translate button in place of Apple's:
     * the translation setting is on, the device is online, the words on screen are timed,
     * and they carry no translation in the system language yet.
     */
    fun canOfferTranslation(): Boolean {
        val context = pipeline.appContext()
        if (!SingSettings.isLyricsTranslationEnabled(context)) return false
        val query = pipeline.currentQuery ?: return false
        val shown = pipeline.currentShown() ?: return false
        if (shown.key != query.key) return false
        if (!isOnline(context)) return false
        if (!LyricsTranslator.hasSync(shown.ttml)) return false
        val language = targetLanguage()
        val trackLanguage = trackLanguageResolver.cachedOrRequest(
            hostClassLoader ?: context?.classLoader,
            query.appleId
        )
        // A song already sung in the system language needs no translation. Keep the button
        // hidden until Apple's catalog `audioLocale` confirms the track needs one.
        return TrackLanguageResolver.shouldOfferTranslation(
            trackLanguage = trackLanguage,
            targetLanguage = language,
            hasTranslation = LyricsTranslator.hasTranslation(shown.ttml, language)
        )
    }

    /** Translates the words on screen; [onResult] gets true when a translated copy is saved. */
    fun translateShown(onResult: (Boolean) -> Unit) {
        val query = pipeline.currentQuery
        if (query == null) {
            onResult(false)
            return
        }
        translateLyrics(query, onResult)
    }

    /** Name shown in the player menu, with the LyricsPlus community source in parentheses. */
    fun currentSourceLabel(): String {
        val context = pipeline.appContext()
        if (!SingSettings.isThirdPartyLyricsEnabled(context)) return LyricsSource.APPLE_MUSIC.label
        val query = pipeline.currentQuery ?: return LyricsSource.APPLE_MUSIC.label
        val saved = LyricsSourceStore.saved(query.key) ?: return LyricsSource.APPLE_MUSIC.label
        return labelWithDetail(saved.source, saved.detail)
    }

    /**
     * Source label (and Spicy Lyrics uploader credit, when there is one) for the footer shown
     * under the lyrics. Null for Apple's own lyrics and when third-party lyrics are off.
     */
    fun currentLyricsSourceFooter(): LyricsSourceFooter.Footer? {
        val context = pipeline.appContext()
        if (!SingSettings.isThirdPartyLyricsEnabled(context)) return null
        val query = pipeline.currentQuery ?: return null
        val saved = LyricsSourceStore.saved(query.key) ?: return null
        if (saved.source == LyricsSource.APPLE_MUSIC) return null
        return LyricsSourceFooter.Footer(
            source = labelWithDetail(saved.source, saved.detail),
            credit = if (saved.source == LyricsSource.SPICY_LYRICS) saved.credit else null
        )
    }

    fun openCard(activity: Activity) {
        val query = pipeline.currentQuery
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
            bumpTrackEpoch(query.key)
            LyricsSourceStore.clearTrack(query.key)
            logInfo("Lyrics source Apple Music: saved lyrics of ${query.title} dropped")
            pipeline.reloadLyricsIfCurrent(query)
            onResult(null)
            return
        }
        val saved = LyricsSourceStore.saved(query.key)
        if (saved != null && saved.source == source) {
            pipeline.reloadLyricsIfCurrent(query)
            onResult(null)
            return
        }
        bumpTrackEpoch(query.key)
        fetchInto(source, query, force = false, onResult = onResult)
    }

    /** Forgets the saved lyrics of this track, then fetches them again from the chosen source. */
    private fun refresh(query: LyricsQuery, onResult: (Boolean) -> Unit) {
        val source = LyricsSourceStore.activeSource(query.key)
        bumpTrackEpoch(query.key)
        LyricsSourceStore.clearTrack(query.key)
        if (!source.isRemote) {
            pipeline.reloadLyricsIfCurrent(query)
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
        val context = pipeline.appContext()
        if (!SingSettings.isThirdPartyLyricsEnabled(context)) return
        val key = SingSettings.getSpicyLyricsKey(context)
        if (key.isBlank()) return
        val token = token(LyricsSource.SPICY_LYRICS, query)
        if (!markWriterBackfillAttempted(token)) return
        Thread {
            val fetched = runCatching {
                LyricsFetcher.fetch(LyricsSource.SPICY_LYRICS, query, key)
            }.getOrNull()
            if (fetched == null) {
                // Network failure: allow a later load to try again.
                forgetWriterBackfillAttempted(token)
                return@Thread
            }
            if (fetched.appleFallback || fetched.writers.isEmpty()) return@Thread
            mainHandler.post {
                val current = LyricsSourceStore.saved(query.key)
                if (current == null) {
                    forgetWriterBackfillAttempted(token)
                    return@post
                }
                if (current.source != LyricsSource.SPICY_LYRICS || current.writers.isNotEmpty()) {
                    forgetWriterBackfillAttempted(token)
                    return@post
                }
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
                forgetWriterBackfillAttempted(token)
                pipeline.reloadLyricsIfCurrent(query)
                logInfo("Lyrics source Spicy Lyrics: writers restored for ${query.title}")
            }
        }.start()
    }

    private fun markWriterBackfillAttempted(token: String): Boolean =
        synchronized(writerBackfillLock) {
            if (writerBackfillAttempted.containsKey(token)) {
                false
            } else {
                writerBackfillAttempted[token] = true
                true
            }
        }

    private fun forgetWriterBackfillAttempted(token: String) {
        synchronized(writerBackfillLock) {
            writerBackfillAttempted.remove(token)
        }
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
        val spicyKey = SingSettings.getSpicyLyricsKey(pipeline.appContext())
        if (source == LyricsSource.SPICY_LYRICS && spicyKey.isBlank()) {
            // A missing key is not an unavailable track: do not cache it, so adding the key
            // later makes this track work without a refresh.
            logInfo("Lyrics source ${source.label}: no API key for ${query.title}")
            onResult(LyricsSourceStore.Failure.KEY_NEEDED)
            return
        }
        val epoch = trackEpoch(query.key)
        val storeRevision = LyricsSourceStore.revision(query.key)
        val token = token(source, query)
        val entry = synchronized(fetchLock) {
            val existing = inFlightFetches[token]
            if (existing != null && !force) {
                // Coalesce a second UI request for the same source/track into the
                // running fetch instead of reporting a spurious NOT_FOUND.
                existing.callbacks.add(onResult)
                return
            }
            val callbacks = mutableListOf<(LyricsSourceStore.Failure?) -> Unit>()
            if (existing != null) {
                // A forced refresh supersedes the running request, but its waiters belong
                // to this fresh fetch.
                callbacks.addAll(existing.callbacks)
            }
            callbacks.add(onResult)
            val next = InFlightFetch(++fetchIdCounter, callbacks)
            inFlightFetches[token] = next
            next
        }
        Thread {
            val fetched = runCatching { LyricsFetcher.fetch(source, query, spicyKey) }.getOrNull()
            mainHandler.post {
                val currentEntry = synchronized(fetchLock) { inFlightFetches[token] }
                if (currentEntry !== entry) return@post
                val callbacks = synchronized(fetchLock) {
                    val removed = inFlightFetches.remove(token)
                    if (removed === entry) removed.callbacks.toList() else null
                } ?: return@post
                fun finish(failure: LyricsSourceStore.Failure?) {
                    for (callback in callbacks) {
                        try {
                            callback(failure)
                        } catch (t: Throwable) {
                            logError("Lyrics source callback failed", t)
                        }
                    }
                }
                val superseded = trackEpoch(query.key) != epoch ||
                    LyricsSourceStore.revision(query.key) != storeRevision
                if (superseded) {
                    logInfo(
                        "Lyrics source ${source.label}: discarded a superseded fetch " +
                            "for ${query.title}"
                    )
                    finish(LyricsSourceStore.Failure.NOT_FOUND)
                    return@post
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
                        pipeline.reloadLyricsIfCurrent(query)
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
        if (pipeline.currentQuery?.key != query.key) {
            logInfo("Lyrics translation: track changed for ${query.title}")
            onResult(false)
            return
        }
        val shown = pipeline.currentShown()
        if (shown == null || shown.key != query.key) {
            logInfo("Lyrics translation: no lyrics on screen for ${query.title}")
            onResult(false)
            return
        }
        val ttml = shown.ttml
        val generation = shown.generation
        val revision = shown.revision
        val storeRevision = LyricsSourceStore.revision(query.key)
        val savedBeforeTranslation = LyricsSourceStore.saved(query.key)
        val context = pipeline.appContext()
        val geminiKey = SingSettings.getGeminiApiKey(context)
        val useGemini = SingSettings.isGeminiTranslationEnabled(context)
        val model = SingSettings.getGeminiModel(context)
        val language = targetLanguage()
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
                val stillCurrent = pipeline.currentQuery?.key == query.key
                val currentShown = pipeline.currentShown()
                val stillSameShown = stillCurrent &&
                    currentShown != null &&
                    currentShown.key == query.key &&
                    currentShown.generation == generation &&
                    currentShown.revision == revision &&
                    currentShown.ttml == ttml
                val savedNow = LyricsSourceStore.saved(query.key)
                val changedWhileTranslating =
                    LyricsSourceStore.revision(query.key) != storeRevision ||
                        savedNow != savedBeforeTranslation ||
                        (stillCurrent && !stillSameShown)
                if (translated == null) {
                    if (stillCurrent) showTranslationToast(outcome, useGemini)
                    logInfo(
                        "Lyrics translation: no answer for ${query.title}" +
                            (outcome.geminiFailure?.let { " ($it)" } ?: "")
                    )
                    onResult(false)
                    return@post
                }
                if (changedWhileTranslating) {
                    logInfo(
                        "Lyrics translation: lyrics changed while translating " +
                            "${query.title}; result discarded"
                    )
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
                if (stillSameShown) {
                    val replaced = pipeline.replaceShownTtml(
                        queryKey = query.key,
                        expectedGeneration = generation,
                        expectedRevision = revision,
                        ttml = translated
                    )
                    if (replaced) {
                        showTranslationToast(outcome, useGemini)
                        pipeline.reloadLyrics(query)
                        onResult(true)
                        logInfo("Lyrics translation ($language): saved for ${query.title}")
                    } else {
                        logInfo(
                            "Lyrics translation: lyrics changed while saving ${query.title}; " +
                                "result saved but not shown"
                        )
                        onResult(false)
                    }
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
        val (name, fallback) = when {
            outcome.ttml != null && geminiRequested && outcome.fallbackUsed -> {
                if (keyMissing) {
                    "msg_gemini_key_missing_fallback" to
                        "No Gemini API key set. Using Google Translate instead."
                } else {
                    "msg_gemini_failed_fallback" to
                        "Gemini translation failed. Using Google Translate instead."
                }
            }
            outcome.ttml == null -> when {
                geminiRequested && keyMissing -> {
                    "msg_gemini_key_missing_translation" to
                        "No Gemini API key set, and Google Translate failed."
                }
                geminiRequested && outcome.geminiFailure == LyricsTranslator.GeminiFailure.REQUEST_FAILED -> {
                    "msg_gemini_failed_translation" to
                        "Gemini translation failed, and Google Translate fallback also failed."
                }
                else -> {
                    "msg_translation_failed" to
                        "Could not translate lyrics. Check your connection and try again."
                }
            }
            else -> return
        }
        val context = pipeline.appContext() ?: return
        try {
            val text = runCatching {
                ModuleResources.getString(context, name)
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
        pipeline.reloadLyricsIfCurrent(query)
        onResult(false)
        logInfo("Lyrics translation: undone for ${query.title}")
    }

    private fun bumpTrackEpoch(key: String): Long = synchronized(epochLock) {
        val next = ++epochCounter
        trackEpochs[key] = next
        next
    }

    private fun trackEpoch(key: String): Long = synchronized(epochLock) {
        trackEpochs[key] ?: 0L
    }

    private fun labelWithDetail(source: LyricsSource, detail: String?): String =
        if (detail.isNullOrBlank()) source.label else "${source.label} ($detail)"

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
        const val TRACK_EPOCH_LIMIT = 256
        const val WRITER_BACKFILL_LIMIT = 256
    }
}
