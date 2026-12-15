package org.francasio.sing.lyrics

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keeps the TTML that was fetched for each track.
 *
 * The chosen source belongs to one track only: a track with saved lyrics shows them on every
 * later play, and every other track keeps Apple's own lyrics until the user picks a source for
 * it. Nothing is saved for Apple Music, unless the user translated those lyrics: the translated
 * copy is saved like a fetched one, so the translation comes back on the next play.
 *
 * The data lives in the host app's own preferences, so it survives a restart.
 *
 * Availability is cached per track: a provider that returned nothing for a track is not asked
 * again for that track.
 */
object LyricsSourceStore {
    private const val PREFS = "sing_lyrics_source"
    private const val TRACK_PREFIX = "track:"

    /** TTML per track, written once and read many times. The prefs file holds the same data. */
    private const val TRACK_CACHE_LIMIT = 64
    private const val FAILURE_TRACK_LIMIT = 256
    private const val REVISION_LIMIT = 256

    private val lock = Any()

    private var prefs: SharedPreferences? = null
    private var loaded = false

    private val trackCache = object : LinkedHashMap<String, SavedLyrics>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SavedLyrics>?): Boolean =
            size > TRACK_CACHE_LIMIT
    }
    private val failures = object : LinkedHashMap<String, MutableMap<LyricsSource, Failure>>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MutableMap<LyricsSource, Failure>>?
        ): Boolean = size > FAILURE_TRACK_LIMIT
    }

    /** Per-track change counter: any put/clear invalidates async work started before it. */
    private val revisions = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > REVISION_LIMIT
    }
    private var revisionCounter = 0L

    /** Why a source gave no lyrics for a track. */
    enum class Failure {
        /** The provider has no lyrics for this track. */
        NOT_FOUND,
        /** The provider needs a key the user has not set yet. */
        KEY_NEEDED,
        /** The provider had only Apple's own sync, so the player keeps Apple's lyrics. */
        APPLE_FALLBACK
    }

    /** The TTML saved for one track, with the source it came from. */
    data class SavedLyrics(
        val source: LyricsSource,
        val ttml: String,
        /** Extra note from the source, e.g. the LyricsPlus community source. */
        val detail: String? = null,
        /** The lyrics carry a translation this app added. */
        val translated: Boolean = false,
        /** The lyrics before the translation, so undo can put the same words back. */
        val originalTtml: String? = null,
        /** Uploader and maker of a Spicy Lyrics community sync, for its footer. */
        val credit: SpicyCredit? = null,
        /** Real songwriters from Spicy, for Apple's "Written by:" line. */
        val writers: List<String> = emptyList()
    )

    fun load(context: Context?) {
        if (context == null) return
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            try {
                prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                loaded = true
            } catch (_: Throwable) {
            }
        }
    }

    /** The source in use for this track. Apple Music when nothing was saved for it. */
    fun activeSource(trackKey: String): LyricsSource =
        saved(trackKey)?.source ?: LyricsSource.APPLE_MUSIC

    /** True when the lyrics saved for this track carry a translation. */
    fun isTranslated(trackKey: String): Boolean = saved(trackKey)?.translated == true

    /** Current revision of a track's saved lyrics; changes on every put or clear. */
    fun revision(trackKey: String): Long = synchronized(lock) {
        revisions[trackKey] ?: 0L
    }

    /** Lyrics saved for this track on an earlier play, from any third-party source. */
    fun saved(trackKey: String): SavedLyrics? = synchronized(lock) {
        trackCache[trackKey]?.let { return it }
        val store = prefs ?: return null
        val raw = try {
            store.getString(TRACK_PREFIX + trackKey, null)
        } catch (_: Throwable) {
            null
        } ?: return null
        val saved = try {
            val json = JSONObject(raw)
            val rawTtml = json.optString("ttml", "")
            // A source that no longer exists (removed provider) gives the entry back to Apple.
            val source = LyricsSource.known(json.optString("source"))
            val detail = json.optString("detail", "").takeIf { it.isNotEmpty() }
            val translated = json.optBoolean("translated", false)
            val original = json.optString("original", "").takeIf { it.isNotEmpty() }
            val credit = json.optJSONObject("credit")?.let { readCredit(it) }
            val writers = readWriters(json.optJSONArray("writers"))
            // Older builds saved Apple's own sync as a community hit; drop those copies.
            val staleApple = (source == LyricsSource.LYRICS_PLUS ||
                source == LyricsSource.SPICY_LYRICS) && detail.equals("Apple", ignoreCase = true)
            if (rawTtml.isEmpty() || source == null || staleApple) {
                null
            } else {
                val ttml = if (source == LyricsSource.SPICY_LYRICS) {
                    TtmlBuilder.setSongwriters(rawTtml, writers)
                } else {
                    rawTtml
                }
                SavedLyrics(
                    source = source,
                    ttml = ttml,
                    detail = detail,
                    translated = translated,
                    originalTtml = original,
                    credit = credit,
                    writers = writers
                )
            }
        } catch (_: Throwable) {
            null
        }
        if (saved == null) {
            try {
                store.edit().remove(TRACK_PREFIX + trackKey).apply()
            } catch (_: Throwable) {
            }
            return null
        }
        trackCache[trackKey] = saved
        saved
    }

    fun put(
        trackKey: String,
        source: LyricsSource,
        ttml: String,
        detail: String? = null,
        translated: Boolean = false,
        originalTtml: String? = null,
        credit: SpicyCredit? = null,
        writers: List<String> = emptyList()
    ) {
        val savedWriters = writers.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val savedTtml = if (source == LyricsSource.SPICY_LYRICS) {
            TtmlBuilder.setSongwriters(ttml, savedWriters)
        } else {
            ttml
        }
        synchronized(lock) {
            trackCache[trackKey] = SavedLyrics(
                source,
                savedTtml,
                detail,
                translated,
                originalTtml,
                credit,
                savedWriters
            )
            failures.remove(trackKey)
            bumpRevisionLocked(trackKey)
            val store = prefs ?: return
            try {
                val json = JSONObject().put("source", source.key).put("ttml", savedTtml)
                if (!detail.isNullOrEmpty()) json.put("detail", detail)
                if (translated) json.put("translated", true)
                if (!originalTtml.isNullOrEmpty()) json.put("original", originalTtml)
                if (credit != null) json.put("credit", writeCredit(credit))
                if (savedWriters.isNotEmpty()) json.put("writers", JSONArray(savedWriters))
                store.edit().putString(TRACK_PREFIX + trackKey, json.toString()).apply()
            } catch (_: Throwable) {
            }
        }
    }

    private fun bumpRevisionLocked(trackKey: String) {
        revisions[trackKey] = ++revisionCounter
    }

    private fun writeCredit(credit: SpicyCredit): JSONObject = JSONObject()
        .put("uploader", credit.uploaderName)
        .apply {
            credit.uploaderUrl?.let { put("uploaderUrl", it) }
            credit.makerName?.let { put("maker", it) }
            credit.makerUrl?.let { put("makerUrl", it) }
        }

    private fun readCredit(json: JSONObject): SpicyCredit? {
        val uploader = json.optString("uploader", "").takeIf { it.isNotEmpty() } ?: return null
        return SpicyCredit(
            uploaderName = uploader,
            uploaderUrl = json.optString("uploaderUrl", "").takeIf { it.isNotEmpty() },
            makerName = json.optString("maker", "").takeIf { it.isNotEmpty() },
            makerUrl = json.optString("makerUrl", "").takeIf { it.isNotEmpty() }
        )
    }

    private fun readWriters(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val writers = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val name = array.optString(index, "").trim()
            if (name.isNotEmpty() && name !in writers) writers.add(name)
        }
        return writers
    }

    /** Forgets the lyrics of one track, so the next load uses Apple's own again. */
    fun clearTrack(trackKey: String) {
        synchronized(lock) {
            trackCache.remove(trackKey)
            failures.remove(trackKey)
            bumpRevisionLocked(trackKey)
            val store = prefs ?: return
            try {
                store.edit().remove(TRACK_PREFIX + trackKey).apply()
            } catch (_: Throwable) {
            }
        }
    }

    fun markUnavailable(
        trackKey: String,
        source: LyricsSource,
        failure: Failure = Failure.NOT_FOUND
    ) {
        synchronized(lock) {
            val bySource = failures[trackKey] ?: mutableMapOf<LyricsSource, Failure>().also {
                failures[trackKey] = it
            }
            bySource[source] = failure
        }
    }

    /** Sources that gave nothing for this track, with the reason. */
    fun failuresFor(trackKey: String): Map<LyricsSource, Failure> = synchronized(lock) {
        failures[trackKey]?.toMap() ?: emptyMap()
    }

    /** Clears in-memory state; callers in tests use it to isolate runs. */
    internal fun resetForTests() {
        synchronized(lock) {
            prefs = null
            loaded = false
            trackCache.clear()
            failures.clear()
            revisions.clear()
            revisionCounter = 0L
        }
    }
}
