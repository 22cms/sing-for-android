package org.francasio.sing.util

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Pure music key parser/transposer + Apple Music AudioAnalysis key resolver.
 */
object MusicKeyHelper {
    private const val TAG = "AppleSing_Key"

    // Common key spellings for a sharp preference: C#/F# sharps, the usual flat spellings elsewhere.
    private val SHARP_PC = arrayOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
    private val FLAT_PC = arrayOf("C", "Db", "D", "Eb", "E", "F", "Gb", "G", "Ab", "A", "Bb", "B")
    private val LATIN_LETTERS = mapOf(
        'C' to "Do",
        'D' to "Re",
        'E' to "Mi",
        'F' to "Fa",
        'G' to "Sol",
        'A' to "La",
        'B' to "Si"
    )

    private val TONIC_TO_PC = mapOf(
        "C" to 0, "B#" to 0,
        "C#" to 1, "DB" to 1,
        "D" to 2,
        "D#" to 3, "EB" to 3,
        "E" to 4, "FB" to 4,
        "F" to 5, "E#" to 5,
        "F#" to 6, "GB" to 6,
        "G" to 7,
        "G#" to 8, "AB" to 8,
        "A" to 9,
        "A#" to 10, "BB" to 10,
        "B" to 11, "CB" to 11
    )

    private val MAIN_KEY_REGEX = Regex(
        """"key"\s*:\s*\{[^}]*"main"\s*:\s*\{([^}]*)\}""",
        RegexOption.DOT_MATCHES_ALL
    )
    private val TONIC_REGEX = Regex(""""tonic"\s*:\s*"([^"]+)"""")
    private val MODE_REGEX = Regex(""""mode"\s*:\s*"([^"]+)"""")

    data class MusicalKey(
        val pitchClass: Int,
        val isMinor: Boolean,
        val preferFlats: Boolean,
        val originalCompact: String
    ) {
        fun format(semitoneShift: Int, useLatinNotation: Boolean = false): String {
            val anglo = if (semitoneShift == 0) {
                originalCompact
            } else {
                val targetPc = ((pitchClass + semitoneShift) % 12 + 12) % 12
                val table = if (preferFlats) FLAT_PC else SHARP_PC
                val root = table[targetPc]
                if (isMinor) "${root}m" else root
            }
            if (!useLatinNotation) return anglo
            val latinRoot = LATIN_LETTERS[anglo.firstOrNull()] ?: return anglo
            return latinRoot + anglo.substring(1)
        }
    }

    fun parseBaseKey(tonic: String?, mode: String?): MusicalKey? {
        val rawTonic = tonic?.trim()
            ?.replace('♯', '#')
            ?.replace('♭', 'b')
            ?: return null
        if (rawTonic.isEmpty()) return null

        val pc = TONIC_TO_PC[rawTonic.uppercase()] ?: return null
        val normalizedMode = mode?.trim()?.lowercase()
        val isMinor = normalizedMode == "minor" || normalizedMode == "min" || normalizedMode == "m"
        val preferFlats = rawTonic.endsWith("b", ignoreCase = false)
        val displayRoot = buildString {
            append(rawTonic[0].uppercaseChar())
            if (rawTonic.length > 1) append(rawTonic.substring(1).lowercase())
        }
        val compact = if (isMinor) "${displayRoot}m" else displayRoot
        return MusicalKey(pc, isMinor, preferFlats, compact)
    }

    fun parseKeyFromAudioAnalysisJson(json: String?): MusicalKey? {
        if (json.isNullOrEmpty()) return null
        try {
            val root = JSONObject(json)
            val main = root.optJSONObject("attributes")
                ?.optJSONObject("key")
                ?.optJSONObject("main")
                ?: root.optJSONObject("key")?.optJSONObject("main")
            if (main != null) {
                val tonic = if (main.has("tonic") && !main.isNull("tonic")) main.optString("tonic") else null
                val mode = if (main.has("mode") && !main.isNull("mode")) main.optString("mode") else null
                return parseBaseKey(tonic, mode)
            }
        } catch (_: Throwable) {
            // Fall through to the regex fallback for malformed or unexpected payloads.
        }
        val mainBlock = MAIN_KEY_REGEX.find(json)?.groupValues?.getOrNull(1) ?: return null
        val tonic = TONIC_REGEX.find(mainBlock)?.groupValues?.getOrNull(1)
        val mode = MODE_REGEX.find(mainBlock)?.groupValues?.getOrNull(1)
        return parseBaseKey(tonic, mode)
    }

    fun formatSingBadgeText(
        key: MusicalKey?,
        semitones: Int,
        singFallback: String,
        useLatinNotation: Boolean = false
    ): String {
        val keyPart = key?.format(semitones, useLatinNotation) ?: singFallback
        if (semitones == 0) return keyPart
        val shiftPart = if (semitones > 0) "+$semitones" else "$semitones"
        return "$keyPart \u00B7 $shiftPart"
    }

    private val bgExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AppleSing_Key").apply { isDaemon = true }
        }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val memCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, MusicalKey?>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MusicalKey?>?): Boolean = size > 128
        }
    )
    private const val NEGATIVE_CACHE_TTL_MS = 60_000L
    private val stateLock = Any()
    private val negativeCache = object : LinkedHashMap<String, Long>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean = size > 128
    }

    private class InFlightRequest {
        val callbacks = ArrayList<(String, MusicalKey?) -> Unit>()
        val pendingRunnables = ArrayList<Runnable>()
        var initialMissDelivered = false
    }

    private val inFlight = HashMap<String, InFlightRequest>()

    private fun isNegativeCachedLocked(songId: String): Boolean {
        val expiresAt = negativeCache[songId] ?: return false
        if (expiresAt <= System.currentTimeMillis()) {
            negativeCache.remove(songId)
            return false
        }
        return true
    }

    private fun markNegativeCachedLocked(songId: String) {
        negativeCache[songId] = System.currentTimeMillis() + NEGATIVE_CACHE_TTL_MS
    }

    private fun postCallbacks(callbacks: List<(String, MusicalKey?) -> Unit>, songId: String, key: MusicalKey?) {
        for (callback in callbacks) {
            mainHandler.post { callback(songId, key) }
        }
    }

    private fun completeRequest(songId: String, request: InFlightRequest, key: MusicalKey) {
        val callbacks: List<(String, MusicalKey?) -> Unit>
        val pending: List<Runnable>
        synchronized(stateLock) {
            if (inFlight[songId] !== request) return
            memCache[songId] = key
            negativeCache.remove(songId)
            inFlight.remove(songId)
            callbacks = request.callbacks.toList()
            request.callbacks.clear()
            pending = request.pendingRunnables.toList()
            request.pendingRunnables.clear()
        }
        pending.forEach { mainHandler.removeCallbacks(it) }
        postCallbacks(callbacks, songId, key)
    }

    private fun deliverInitialMiss(songId: String, request: InFlightRequest) {
        val callbacks: List<(String, MusicalKey?) -> Unit>
        synchronized(stateLock) {
            if (inFlight[songId] !== request || request.initialMissDelivered) return
            request.initialMissDelivered = true
            callbacks = request.callbacks.toList()
        }
        postCallbacks(callbacks, songId, null)
    }

    private fun finishWithoutKey(songId: String, request: InFlightRequest) {
        val pending: List<Runnable>
        synchronized(stateLock) {
            if (inFlight[songId] !== request) return
            inFlight.remove(songId)
            markNegativeCachedLocked(songId)
            request.callbacks.clear()
            pending = request.pendingRunnables.toList()
            request.pendingRunnables.clear()
        }
        pending.forEach { mainHandler.removeCallbacks(it) }
    }

    /** Unobfuscated model class; its name is the anchor for the structural holder lookup. */
    private const val ANALYSIS_CLASS = "com.apple.android.music.mediaapi.models.AudioAnalysis"

    @Volatile private var analysisHolderClass: Class<*>? = null
    @Volatile private var fetchMethod: java.lang.reflect.Method? = null
    @Volatile private var sourceEnumPlayback: Any? = null
    @Volatile private var holderLookupDone = false

    fun getCachedKey(songId: String?): MusicalKey? {
        if (songId.isNullOrBlank()) return null
        return memCache[songId]
    }

    /**
     * Resolves [songId]'s key asynchronously from Apple Music's SQLite `AudioAnalysisDB` / Room cache
     * (`n9.d.e`) and triggers a MediaAPI `AudioAnalysis` fetch on cache miss. Invokes [onResolved] on
     * the main thread.
     */
    fun resolveKeyAsync(
        context: Context?,
        classLoader: ClassLoader,
        songId: String?,
        onResolved: (songId: String, key: MusicalKey?) -> Unit
    ) {
        if (songId.isNullOrBlank()) return
        var startRequest: InFlightRequest? = null
        var cachedKey: MusicalKey? = null
        var cacheHit = false
        var negativeHit = false
        synchronized(stateLock) {
            val cached = memCache[songId]
            if (cached != null) {
                cacheHit = true
                cachedKey = cached
            } else if (isNegativeCachedLocked(songId)) {
                negativeHit = true
            } else {
                val existing = inFlight[songId]
                if (existing != null) {
                    existing.callbacks.add(onResolved)
                    if (existing.initialMissDelivered) {
                        mainHandler.post { onResolved(songId, null) }
                    }
                } else {
                    val request = InFlightRequest()
                    request.callbacks.add(onResolved)
                    inFlight[songId] = request
                    startRequest = request
                }
            }
        }
        if (cacheHit) {
            val hit = cachedKey
            mainHandler.post { onResolved(songId, hit) }
            return
        }
        if (negativeHit) {
            mainHandler.post { onResolved(songId, null) }
            return
        }
        val request = startRequest ?: return

        val appCtx = context?.applicationContext ?: context
        bgExecutor.execute {
            try {
                val cachedKeyDirect = readKeyDirect(appCtx, classLoader, songId)
                if (cachedKeyDirect != null) {
                    Log.i(TAG, "Resolved cached key for $songId -> ${cachedKeyDirect.originalCompact}")
                    completeRequest(songId, request, cachedKeyDirect)
                    return@execute
                }

                // Cache miss: ask Apple Music's AudioAnalysisHolder to fetch from MediaAPI
                ensureHolderMetadata(classLoader)
                val holderCls = analysisHolderClass
                val fMethod = fetchMethod
                val playbackEnum = sourceEnumPlayback
                var fetchRequested = false
                if (holderCls != null && fMethod != null && playbackEnum != null) {
                    val holderInstance = getOrCreateHolder(holderCls)
                    if (holderInstance != null) {
                        Log.i(TAG, "Cache miss for $songId; requesting AudioAnalysis fetch via ${holderCls.name}")
                        fMethod.invoke(holderInstance, listOf(songId), playbackEnum)
                        fetchRequested = true
                    }
                }
                if (!fetchRequested) {
                    Log.w(TAG, "Cache miss for $songId and AudioAnalysis fetch method unavailable")
                }
                deliverInitialMiss(songId, request)
                if (!fetchRequested) {
                    finishWithoutKey(songId, request)
                    return@execute
                }

                val delays = longArrayOf(600L, 1500L, 3000L)
                delays.forEachIndexed { index, delayMs ->
                    val isLast = index == delays.lastIndex
                    val runnable = Runnable {
                        bgExecutor.execute {
                            val stillActive = synchronized(stateLock) { inFlight[songId] === request }
                            if (!stillActive) return@execute
                            val delayed = try {
                                readKeyDirect(appCtx, classLoader, songId)
                            } catch (t: Throwable) {
                                Log.w(TAG, "Delayed key lookup failed for $songId: ${t.message}")
                                null
                            }
                            if (delayed != null) {
                                Log.i(TAG, "Fetched key for $songId -> ${delayed.originalCompact}")
                                completeRequest(songId, request, delayed)
                            } else if (isLast) {
                                finishWithoutKey(songId, request)
                            }
                        }
                    }
                    synchronized(stateLock) {
                        if (inFlight[songId] !== request) return@execute
                        request.pendingRunnables.add(runnable)
                        mainHandler.postDelayed(runnable, delayMs)
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed resolving key for $songId: ${t.message}")
                deliverInitialMiss(songId, request)
                finishWithoutKey(songId, request)
            }
        }
    }

    private fun readKeyDirect(context: Context?, classLoader: ClassLoader, songId: String): MusicalKey? {
        readKeyFromSqlite(context, songId)?.let { return it }
        ensureHolderMetadata(classLoader)
        analysisHolderClass?.let { cls ->
            readKeyFromHolderCache(cls, songId)?.let { return it }
        }
        return null
    }

    private fun readKeyFromSqlite(context: Context?, songId: String): MusicalKey? {
        if (context == null) return null
        return try {
            val dbFile = context.getDatabasePath("AudioAnalysisDB")
            if (!dbFile.exists()) return null
            SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            ).use { db ->
                db.rawQuery(
                    "SELECT json_value FROM CachedAudioAnalysis WHERE id = ? LIMIT 1",
                    arrayOf(songId)
                ).use { cursor ->
                    if (cursor.moveToFirst()) {
                        parseKeyFromAudioAnalysisJson(cursor.getString(0))
                    } else {
                        null
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "SQLite read skipped for $songId: ${t.message}")
            null
        }
    }

    /**
     * Last-resort lookup for the analysis holder after a re-obfuscating update: scans the host's
     * dex class list for the class declaring a static `(String) -> AudioAnalysis` method. Runs
     * only when the known name no longer resolves, on the calling background thread.
     */
    private fun findHolderByStructure(classLoader: ClassLoader): Class<*>? {
        val analysisCls = ReflectionUtils.findClass(ANALYSIS_CLASS, classLoader) ?: return null
        val skippedPrefixes = arrayOf(
            "android.", "androidx.", "kotlin", "java.", "javax.", "dalvik.", "libcore.", "com.google."
        )
        for (name in ReflectionUtils.enumerateClassNames(classLoader)) {
            if (skippedPrefixes.any(name::startsWith)) continue
            val candidate = try {
                Class.forName(name, false, classLoader)
            } catch (_: Throwable) {
                continue
            }
            val hasCacheLookup = try {
                candidate.declaredMethods.any { m ->
                    java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                        m.returnType == analysisCls &&
                        m.parameterTypes.contentEquals(arrayOf(String::class.java))
                }
            } catch (_: Throwable) {
                false
            }
            if (hasCacheLookup) return candidate
        }
        return null
    }

    private fun ensureHolderMetadata(classLoader: ClassLoader) {
        if (holderLookupDone) return
        synchronized(this) {
            if (holderLookupDone) return
            try {
                // "n9.d" is the 7.0.x name of AudioAnalysisHolder. If an Apple Music update
                // re-obfuscates it, fall back to finding it by structure: the only host class
                // with a static `(String) -> AudioAnalysis` method (the analysis cache lookup).
                val holderCls = analysisHolderClass ?: run {
                    val resolved = ReflectionUtils.findClass("n9.d", classLoader)
                        ?: findHolderByStructure(classLoader)
                        ?: run {
                            Log.w(TAG, "AudioAnalysisHolder class not found by name or structure")
                            return
                        }
                    if (resolved.name != "n9.d") {
                        Log.i(TAG, "AudioAnalysisHolder resolved by structure: ${resolved.name}")
                    }
                    analysisHolderClass = resolved
                    resolved
                }

                // Inspect declared method `(List, <SourceEnum>) -> void` instead of hardcoding o9.f vs o9.g
                val method = holderCls.declaredMethods.firstOrNull { m ->
                    val params = m.parameterTypes
                    params.size == 2 &&
                        List::class.java.isAssignableFrom(params[0]) &&
                        params[1].isEnum &&
                        m.returnType == Void.TYPE
                }
                if (method == null) {
                    Log.w(TAG, "No (List, Enum) fetch method found on ${holderCls.name}")
                    return
                }
                method.isAccessible = true
                val enumCls = method.parameterTypes[1]
                val constants = enumCls.enumConstants
                val playback = constants?.firstOrNull { (it as? Enum<*>)?.name == "PLAYBACK" }
                    ?: constants?.firstOrNull()
                if (playback == null) {
                    Log.w(TAG, "No playback constant found in ${enumCls.name}")
                    return
                }
                fetchMethod = method
                sourceEnumPlayback = playback
                holderLookupDone = true
                Log.i(TAG, "Resolved AudioAnalysisHolder=${holderCls.name}, fetch=${method.name}(${enumCls.name}), enum=$playback")
            } catch (t: Throwable) {
                Log.w(TAG, "AudioAnalysis holder metadata lookup failed: ${t.message}")
            }
        }
    }

    private fun getOrCreateHolder(holderCls: Class<*>): Any? {
        return try {
            // Singleton field: by name in 7.0.x, otherwise the only static field of the holder's own type.
            val named = ReflectionUtils.findField(holderCls, "d")
                ?.takeIf { java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == holderCls }
                ?.apply { isAccessible = true }
            val singletonField = named ?: holderCls.declaredFields.firstOrNull {
                java.lang.reflect.Modifier.isStatic(it.modifiers) && it.type == holderCls
            }?.apply { isAccessible = true }
            var inst = singletonField?.get(null)
            if (inst == null) {
                synchronized(this) {
                    inst = singletonField?.get(null)
                    if (inst == null) {
                        inst = holderCls.getDeclaredConstructor().newInstance()
                        singletonField?.set(null, inst)
                    }
                }
            }
            inst
        } catch (t: Throwable) {
            Log.w(TAG, "Could not obtain AudioAnalysisHolder: ${t.message}")
            null
        }
    }

    private fun readKeyFromHolderCache(holderCls: Class<*>, songId: String): MusicalKey? {
        return try {
            // Cache lookup: `e(String)` in 7.0.x, otherwise the static `(String) -> AudioAnalysis` method.
            val analysisCls = ReflectionUtils.findClass(ANALYSIS_CLASS, holderCls.classLoader ?: return null) ?: return null
            val eMethod = ReflectionUtils.findMethod(holderCls, "e", String::class.java)
                ?.takeIf { it.returnType == analysisCls }
                ?: holderCls.declaredMethods.firstOrNull {
                    java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                        it.returnType == analysisCls &&
                        it.parameterTypes.contentEquals(arrayOf(String::class.java))
                }?.apply { isAccessible = true }
                ?: return null
            val analysis = if (java.lang.reflect.Modifier.isStatic(eMethod.modifiers)) {
                eMethod.invoke(null, songId)
            } else {
                val holder = getOrCreateHolder(holderCls) ?: return null
                eMethod.invoke(holder, songId)
            } ?: return null
            val keyObj = ReflectionUtils.callMethod(analysis, "getKey") ?: return null
            val mainKey = ReflectionUtils.callMethod(keyObj, "getMain") ?: return null
            val tonic = ReflectionUtils.callMethod(mainKey, "getTonic") as? String
            val mode = ReflectionUtils.callMethod(mainKey, "getMode") as? String
            parseBaseKey(tonic, mode)
        } catch (_: Throwable) {
            null
        }
    }
}
