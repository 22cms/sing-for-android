package org.francasio.sing.hooks

import android.content.Context
import android.os.Handler
import io.github.libxposed.api.XposedInterface
import org.francasio.sing.lyrics.LyricsQuery
import org.francasio.sing.lyrics.LyricsSourceStore
import org.francasio.sing.provider.SingSettings
import org.francasio.sing.util.ReflectionUtils
import java.lang.ref.WeakReference
import java.lang.reflect.Executable
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * The single owner of the three host lyric methods:
 *  - `PlayerLyricsViewModel.loadLyrics(PlaybackItem)`
 *  - `TTMLParserNative.songInfoFromTTML(String)`
 *  - `ExtensionsKt.x(MutableLiveData, value)`, the host lyrics publisher
 *
 * Third-party source selection and the English locale fallback used to install
 * independent hooks on the same methods. They now share one load/generation
 * sequence, one parse hook, and one publish gate, so a short-circuited load or a
 * source swap can never leave the other half acting on stale state.
 */
internal class LyricsHostPipeline(
    private val mainHandler: Handler,
    private val registerHook: (Executable, (XposedInterface.Chain) -> Any?) -> Unit,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit
) {
    /** Details owned by the lyrics source hub, called from the shared hooks. */
    interface Source {
        /** The host load proceeded; backfill any missing community metadata. */
        fun onLoadProceeded(query: LyricsQuery)

        /** A missing-at-Apple load was answered directly from saved third-party lyrics. */
        fun onMissingAtAppleReplaced(query: LyricsQuery, saved: LyricsSourceStore.SavedLyrics)

        /** Rebuilds the lyrics page from a parsed SongInfo pointer. */
        fun respawnLyricsPage(songInfo: Any)
    }

    data class ShownLyrics(
        val key: String,
        val ttml: String,
        val generation: Long,
        val revision: Long,
        val language: String? = null
    )

    @Volatile private var source: Source? = null

    private val installLock = Any()
    @Volatile private var installed = false
    @Volatile private var hostClassLoader: ClassLoader? = null

    private var loadLyricsMethod: Method? = null
    private var parseLyricsMethod: Method? = null

    private var viewModelRef: WeakReference<Any>? = null
    private var itemRef: WeakReference<Any>? = null
    private var parserObject: Any? = null

    /** Shared load/query state. */
    @Volatile var loadGeneration: Long = 0L
        private set
    @Volatile var currentQuery: LyricsQuery? = null
        private set
    @Volatile private var appContext: Context? = null
    @Volatile private var parsedSinceLoad = false

    private val shownLock = Any()
    @Volatile private var shown: ShownLyrics? = null
    private var shownRevisionCounter = 0L

    /** Guards our own parser re-entry (push/respawn) from the parse hook. */
    private val internalParse = ThreadLocal<Boolean>()

    private val fallback = LyricsTranslationFallback(
        mainHandler = mainHandler,
        logInfo = logInfo,
        logError = logError,
        invokeLoadLyrics = { viewModel, playbackItem ->
            val method = loadLyricsMethod
                ?: throw IllegalStateException("loadLyrics method is not available")
            method.invoke(viewModel, playbackItem)
        }
    )

    fun attachSource(source: Source) {
        this.source = source
    }

    fun appContext(): Context? = appContext

    fun install(classLoader: ClassLoader) {
        synchronized(installLock) {
            if (installed) return
            try {
                val vmClass = ReflectionUtils.findClass(
                    "com.apple.android.music.player.viewmodel.PlayerLyricsViewModel",
                    classLoader
                ) ?: return logError("Lyrics pipeline: PlayerLyricsViewModel not found", null)
                val itemClass = ReflectionUtils.findClass(
                    "com.apple.android.music.model.PlaybackItem",
                    classLoader
                ) ?: return logError("Lyrics pipeline: PlaybackItem not found", null)
                val parser = ReflectionUtils.findClass(
                    "com.apple.android.music.ttml.javanative.TTMLParser\$TTMLParserNative",
                    classLoader
                ) ?: return logError("Lyrics pipeline: TTMLParserNative not found", null)
                val ptrClass = ReflectionUtils.findClass(
                    "com.apple.android.music.ttml.javanative.model.SongInfo\$SongInfoPtr",
                    classLoader
                ) ?: ReflectionUtils.findClass(
                    "com.apple.android.music.ttml.SongInfo\$SongInfoPtr",
                    classLoader
                ) ?: ReflectionUtils.findReferencedType(
                    parser,
                    "SongInfo\$SongInfoPtr"
                ) ?: return logError("Lyrics pipeline: SongInfo\$SongInfoPtr not found", null)

                // Both methods are found by signature, so a rename in the next build cannot
                // break them: loadLyrics is the view model's only void(PlaybackItem) method,
                // and the parser's only method that turns a String into SongInfoPtr.
                val loadMethod = ReflectionUtils.findMethodBySignature(
                    vmClass,
                    Void.TYPE,
                    itemClass
                ) ?: return logError("Lyrics pipeline: loadLyrics(PlaybackItem) not found", null)
                val parseMethod = ReflectionUtils.findMethodBySignature(
                    parser,
                    ptrClass,
                    String::class.java
                ) ?: return logError("Lyrics pipeline: songInfoFromTTML(String) not found", null)

                hostClassLoader = classLoader
                loadLyricsMethod = loadMethod
                parseLyricsMethod = parseMethod

                registerHook(loadMethod) { chain -> handleLoadHook(chain) }
                registerHook(parseMethod) { chain -> handleParseHook(chain) }
                hookLyricsPublisher(classLoader)

                installed = true
                logInfo("Installed unified lyrics pipeline (third-party source + English translation fallback)")
            } catch (t: Throwable) {
                logError("Failed to install unified lyrics pipeline", t)
            }
        }
    }

    private fun handleLoadHook(chain: XposedInterface.Chain): Any? {
        val viewModel = chain.thisObject
        val item = chain.getArg(0)
        val isFallback = fallback.isFallbackInvocation()

        var loadGen = loadGeneration
        if (!isFallback) {
            try {
                viewModelRef = WeakReference(viewModel)
                if (item != null) {
                    itemRef = WeakReference(item)
                    currentQuery = LyricsQuery.from(item)
                    val context = resolveAppContext(viewModel)
                    if (context != null) appContext = context
                    LyricsSourceStore.load(appContext)
                }
                loadGen = ++loadGeneration
                parsedSinceLoad = false
                fallback.onLoadStart(
                    viewModel = viewModel,
                    playbackItem = item,
                    itemKey = currentQuery?.key ?: "item@${System.identityHashCode(viewModel)}",
                    generation = loadGen,
                    classLoader = hostClassLoader
                )
            } catch (t: Throwable) {
                logError("Failed to prepare lyrics load", t)
            }
        }

        try {
            val query = currentQuery
            if (query != null && item != null && !isFallback) {
                if (SingSettings.isThirdPartyLyricsEnabled(appContext) &&
                    !appleHasLyrics(item)
                ) {
                    val saved = LyricsSourceStore.saved(query.key)
                    if (saved != null) {
                        setShown(query.key, saved.ttml, loadGeneration)
                        if (pushLyricsResult(viewModel, saved)) {
                            fallback.cancelPendingLoad(
                                "third-party lyrics pushed directly",
                                restoreLocale = true
                            )
                            parsedSinceLoad = true
                            val source = source
                            if (source != null) {
                                try {
                                    source.onMissingAtAppleReplaced(query, saved)
                                } catch (t: Throwable) {
                                    logError("Lyrics source missing-at-Apple callback failed", t)
                                }
                            } else {
                                logInfo(
                                    "Lyrics source ${saved.source.label}: shown for a track " +
                                        "Apple has no lyrics for (${query.title})"
                                )
                            }
                            return null
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            logError("Failed to check saved lyrics for a missing-at-Apple track", t)
        }

        val result = chain.proceed()

        try {
            val query = currentQuery
            if (!isFallback) {
                if (query != null) scheduleRespawn(query, loadGen)
            }
            if (query != null) {
                try {
                    source?.onLoadProceeded(query)
                } catch (t: Throwable) {
                    logError("Lyrics source load callback failed", t)
                }
            }
        } catch (t: Throwable) {
            logError("Failed to schedule the lyrics fallback load", t)
        }
        return result
    }

    private fun handleParseHook(chain: XposedInterface.Chain): Any? {
        if (internalParse.get() == true) return chain.proceed()

        val incoming = chain.getArg(0) as? String
        val query = currentQuery
        var saved: LyricsSourceStore.SavedLyrics? = null
        var savedApplied = false
        var shownRevision: Long? = null

        try {
            val candidate = if (query != null) LyricsSourceStore.saved(query.key) else null
            if (query != null && candidate != null &&
                (SingSettings.isThirdPartyLyricsEnabled(appContext) || candidate.translated)
            ) {
                // Lyrics saved on an earlier play win over Apple's own.
                saved = candidate
                savedApplied = true
                fallback.cancelPendingLoad("third-party lyrics selected", restoreLocale = true)
                shownRevision = setShown(query.key, candidate.ttml, loadGeneration).revision
                logInfo("Lyrics source ${candidate.source.label}: saved TTML for ${query.title}")
            } else if (query != null && incoming != null) {
                shownRevision = setShown(query.key, incoming, loadGeneration).revision
            }
        } catch (t: Throwable) {
            logError("Failed to select lyrics to parse", t)
            saved = null
            savedApplied = false
            shownRevision = null
        }

        val savedTtml = if (savedApplied) saved?.ttml else null
        val result = if (savedTtml != null) {
            chain.proceed(arrayOf<Any?>(savedTtml))
        } else {
            chain.proceed()
        }

        try {
            if (result != null) {
                val revision = shownRevision
                if (query != null && revision != null) {
                    rememberLanguage(query, result, revision)
                }
                if (query != null) parsedSinceLoad = true
                if (!savedApplied) {
                    fallback.onParsedSongInfo(result, loadGeneration)
                }
            }
        } catch (t: Throwable) {
            logError("Failed to handle parsed lyrics", t)
        }
        return result
    }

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
            logInfo("Lyrics pipeline: lyrics publisher not found, the list may refresh twice")
            return
        }
        registerHook(setValueMethod) { chain ->
            val liveData = chain.getArg(0)
            val value = chain.getArg(1)
            when (val decision = fallback.onPublish(liveData, value)) {
                LyricsTranslationFallback.PublishDecision.Hold -> null
                LyricsTranslationFallback.PublishDecision.ProceedOriginal -> chain.proceed()
                is LyricsTranslationFallback.PublishDecision.ProceedWith -> {
                    chain.proceed(arrayOf<Any?>(liveData, decision.value))
                }
            }
        }
        logInfo("Hooked lyrics result publishing for the lyrics pipeline")
    }

    private fun resolveAppContext(viewModel: Any): Context? = try {
        ReflectionUtils.callMethod(viewModel, "getApplication") as? Context
    } catch (_: Throwable) {
        null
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
     * Snapshot of the lyrics currently on screen for the current load/query. Null while a
     * new load has not parsed yet, or when the shown lyrics belong to another track.
     */
    fun currentShown(): ShownLyrics? {
        val query = currentQuery ?: return null
        val snapshot = shown ?: return null
        if (snapshot.key != query.key || snapshot.generation != loadGeneration) return null
        return snapshot
    }

    /**
     * Replaces the shown TTML (for example after translating) only if it is still the exact
     * snapshot the caller began from.
     */
    fun replaceShownTtml(
        queryKey: String,
        expectedGeneration: Long,
        expectedRevision: Long,
        ttml: String
    ): Boolean = synchronized(shownLock) {
        val query = currentQuery ?: return false
        val snapshot = shown ?: return false
        if (query.key != queryKey || loadGeneration != expectedGeneration) return false
        if (snapshot.key != queryKey || snapshot.generation != expectedGeneration ||
            snapshot.revision != expectedRevision
        ) {
            return false
        }
        val revision = ++shownRevisionCounter
        shown = snapshot.copy(ttml = ttml, revision = revision)
        true
    }

    private fun setShown(key: String, ttml: String, generation: Long): ShownLyrics =
        synchronized(shownLock) {
            val revision = ++shownRevisionCounter
            val next = ShownLyrics(
                key = key,
                ttml = ttml,
                generation = generation,
                revision = revision
            )
            shown = next
            next
        }

    private fun updateShownLanguage(query: LyricsQuery, revision: Long, language: String?) {
        synchronized(shownLock) {
            val snapshot = shown ?: return
            if (snapshot.key != query.key || snapshot.revision != revision) return
            shown = snapshot.copy(language = language)
        }
    }

    /** Reads the lyrics language Apple's parser found, and keeps it with the shown track key. */
    private fun rememberLanguage(query: LyricsQuery?, songInfoPtr: Any?, revision: Long) {
        if (query == null) return
        val language = try {
            val native = ReflectionUtils.callMethod(songInfoPtr, "get")
            ReflectionUtils.callMethod(native, "getLanguage") as? String
        } catch (_: Throwable) {
            null
        }
        updateShownLanguage(query, revision, language)
    }

    fun onSettingsChanged() {
        fallback.onSettingsChanged()
    }

    /** Other hooks can still ask the unified pipeline to drop a pending English fallback. */
    fun cancelPendingLoad(reason: String) {
        fallback.cancelPendingLoad(reason)
    }

    fun reloadLyricsIfCurrent(query: LyricsQuery) {
        if (currentQuery?.key == query.key) reloadLyrics(query)
    }

    /** Asks the host to load the current track's lyrics again; our parse hook then wins. */
    fun reloadLyrics(expectedQuery: LyricsQuery? = currentQuery) {
        val viewModel = viewModelRef?.get() ?: return
        val item = itemRef?.get() ?: return
        val method = loadLyricsMethod ?: return
        mainHandler.post {
            val expected = expectedQuery
            if (expected != null && currentQuery?.key != expected.key) return@post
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
    private fun scheduleRespawn(query: LyricsQuery, generation: Long) {
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return
        if (LyricsSourceStore.saved(query.key) == null) return
        mainHandler.postDelayed({
            if (generation != loadGeneration || parsedSinceLoad) return@postDelayed
            if (currentQuery?.key != query.key) return@postDelayed
            respawn(query, generation)
        }, RESPAWN_DELAY_MS)
    }

    private fun respawn(query: LyricsQuery, generation: Long) {
        val method = parseLyricsMethod ?: return
        if (generation != loadGeneration || parsedSinceLoad) return
        if (currentQuery?.key != query.key) return
        if (!SingSettings.isThirdPartyLyricsEnabled(appContext)) return
        val saved = LyricsSourceStore.saved(query.key) ?: return
        fallback.cancelPendingLoad("lyrics page respawned", restoreLocale = true)
        setShown(query.key, saved.ttml, generation)
        // The view model path is the one the player itself uses, so it wins when it works.
        val viewModel = viewModelRef?.get()
        if (viewModel != null && pushLyricsResult(viewModel, saved)) {
            parsedSinceLoad = true
            logInfo("Lyrics source ${saved.source.label}: lyrics page rebuilt for ${query.title}")
            return
        }
        try {
            val target = if (Modifier.isStatic(method.modifiers)) null else parserInstance(method)
            if (target == null && !Modifier.isStatic(method.modifiers)) {
                logInfo("Lyrics source: no parser instance, lyrics page not rebuilt")
                return
            }
            val songInfoPtr = invokeParseInternal(target, saved.ttml)
            if (songInfoPtr == null) {
                logInfo("Lyrics source: parser returned nothing for ${query.title}")
                return
            }
            parsedSinceLoad = true
            val source = source
            if (source != null) {
                source.respawnLyricsPage(songInfoPtr)
            }
            logInfo("Lyrics source ${saved.source.label}: lyrics page rebuilt for ${query.title}")
        } catch (t: Throwable) {
            logError("Failed to rebuild the lyrics page", t)
        }
    }

    private fun invokeParseInternal(target: Any?, ttml: String): Any? {
        val method = parseLyricsMethod ?: return null
        val previous = internalParse.get()
        internalParse.set(true)
        try {
            return method.invoke(target, ttml)
        } finally {
            if (previous == true) internalParse.set(true) else internalParse.remove()
        }
    }

    /**
     * Hands parsed lyrics to the player's lyrics view model, the same value its own loader
     * posts: the parsed lyrics and a null error. The value is a kotlin.Pair of the host's own
     * class loader, so it is built from the class of the value that is already there.
     */
    private fun pushLyricsResult(
        viewModel: Any,
        saved: LyricsSourceStore.SavedLyrics
    ): Boolean {
        val method = parseLyricsMethod ?: return false
        val songInfoPtr = try {
            val target = if (Modifier.isStatic(method.modifiers)) null else parserInstance(method)
            if (target == null && !Modifier.isStatic(method.modifiers)) return false
            invokeParseInternal(target, saved.ttml)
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

    companion object {
        /** The host needs a moment to empty its lyrics page before ours is pushed in. */
        private const val RESPAWN_DELAY_MS = 900L

        @Volatile private var shared: LyricsHostPipeline? = null

        fun shared(
            mainHandler: Handler,
            registerHook: (Executable, (XposedInterface.Chain) -> Any?) -> Unit,
            logInfo: (String) -> Unit,
            logError: (String, Throwable?) -> Unit
        ): LyricsHostPipeline {
            shared?.let { return it }
            return synchronized(this) {
                shared ?: LyricsHostPipeline(mainHandler, registerHook, logInfo, logError)
                    .also { shared = it }
            }
        }

        internal fun resetForTests() {
            synchronized(this) { shared = null }
        }
    }
}
