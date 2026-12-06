package org.francasio.sing.util

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.Collections
import java.util.concurrent.Executors

/**
 * Pure music key parser/transposer + Apple Music AudioAnalysis key resolver.
 */
object MusicKeyHelper {
    private const val TAG = "AppleSing_Key"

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
        if (memCache.containsKey(songId)) {
            val hit = memCache[songId]
            if (hit != null) {
                mainHandler.post { onResolved(songId, hit) }
                return
            }
        }

        val appCtx = context?.applicationContext ?: context
        bgExecutor.execute {
            try {
                val cachedKey = readKeyDirect(appCtx, classLoader, songId)
                if (cachedKey != null) {
                    Log.i(TAG, "Resolved cached key for $songId -> ${cachedKey.originalCompact}")
                    memCache[songId] = cachedKey
                    mainHandler.post { onResolved(songId, cachedKey) }
                    return@execute
                }

                // Cache miss: ask Apple Music's AudioAnalysisHolder to fetch from MediaAPI
                ensureHolderMetadata(classLoader)
                val holderCls = analysisHolderClass
                val fMethod = fetchMethod
                val playbackEnum = sourceEnumPlayback
                if (holderCls != null && fMethod != null && playbackEnum != null) {
                    val holderInstance = getOrCreateHolder(holderCls)
                    if (holderInstance != null) {
                        Log.i(TAG, "Cache miss for $songId; requesting AudioAnalysis fetch via ${holderCls.name}")
                        fMethod.invoke(holderInstance, listOf(songId), playbackEnum)
                        for (delayMs in longArrayOf(600L, 1500L, 3000L)) {
                            mainHandler.postDelayed({
                                bgExecutor.execute {
                                    val delayed = readKeyDirect(appCtx, classLoader, songId)
                                    if (delayed != null) {
                                        Log.i(TAG, "Fetched key for $songId -> ${delayed.originalCompact}")
                                        memCache[songId] = delayed
                                        mainHandler.post { onResolved(songId, delayed) }
                                    }
                                }
                            }, delayMs)
                        }
                    }
                } else {
                    Log.w(TAG, "Cache miss for $songId and AudioAnalysis fetch method unavailable")
                }
                mainHandler.post { onResolved(songId, null) }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed resolving key for $songId: ${t.message}")
                mainHandler.post { onResolved(songId, null) }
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
            holderLookupDone = true
            try {
                // "n9.d" is the 7.0.x name of AudioAnalysisHolder. If an Apple Music update
                // re-obfuscates it, fall back to finding it by structure: the only host class
                // with a static `(String) -> AudioAnalysis` method (the analysis cache lookup).
                val holderCls = ReflectionUtils.findClass("n9.d", classLoader)
                    ?: findHolderByStructure(classLoader)
                    ?: run {
                        Log.w(TAG, "AudioAnalysisHolder class not found by name or structure")
                        return
                    }
                if (holderCls.name != "n9.d") {
                    Log.i(TAG, "AudioAnalysisHolder resolved by structure: ${holderCls.name}")
                }
                analysisHolderClass = holderCls

                // Inspect declared method `(List, <SourceEnum>) -> void` instead of hardcoding o9.f vs o9.g
                val method = holderCls.declaredMethods.firstOrNull { m ->
                    val params = m.parameterTypes
                    params.size == 2 &&
                        List::class.java.isAssignableFrom(params[0]) &&
                        params[1].isEnum &&
                        m.returnType == Void.TYPE
                }
                if (method != null) {
                    method.isAccessible = true
                    fetchMethod = method
                    val enumCls = method.parameterTypes[1]
                    val constants = enumCls.enumConstants
                    sourceEnumPlayback = constants?.firstOrNull { (it as? Enum<*>)?.name == "PLAYBACK" }
                        ?: constants?.firstOrNull()
                    Log.i(TAG, "Resolved AudioAnalysisHolder=${holderCls.name}, fetch=${method.name}(${enumCls.name}), enum=$sourceEnumPlayback")
                } else {
                    Log.w(TAG, "No (List, Enum) fetch method found on ${holderCls.name}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AudioAnalysis holder metadata lookup failed: ${t.message}")
            }
        }
    }

    private fun getOrCreateHolder(holderCls: Class<*>): Any? {
        return try {
            // Singleton field: by name in 7.0.x, otherwise the only static field of the holder's own type.
            val singletonField = ReflectionUtils.findField(holderCls, "d")
                ?: holderCls.declaredFields.firstOrNull {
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
            val eMethod = ReflectionUtils.findMethod(holderCls, "e", String::class.java)
                ?: run {
                    val analysisCls = ReflectionUtils.findClass(ANALYSIS_CLASS, holderCls.classLoader ?: return null) ?: return null
                    holderCls.declaredMethods.firstOrNull {
                        java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                            it.returnType == analysisCls &&
                            it.parameterTypes.contentEquals(arrayOf(String::class.java))
                    }?.apply { isAccessible = true }
                } ?: return null
            val analysis = eMethod.invoke(null, songId) ?: return null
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
