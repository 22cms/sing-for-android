package org.francasio.sing.lyrics

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Base64
import java.util.zip.InflaterInputStream

/** TTML from one provider, with an optional note about where the provider got it. */
data class FetchedLyrics(
    val ttml: String,
    /** For LyricsPlus: the community source that answered, e.g. `QQ`. */
    val detail: String? = null,
    /**
     * The provider had only Apple's own sync. The player already shows those words, so the
     * result carries no TTML and must not replace them.
     */
    val appleFallback: Boolean = false,
    /** Uploader and maker of a Spicy Lyrics community sync, for its footer. */
    val credit: SpicyCredit? = null,
    /** Actual songwriters reported by the provider, for Apple's "Written by:" line. */
    val writers: List<String> = emptyList()
)

/**
 * The people a Spicy Lyrics community sync credits: the one who uploaded it and the one who
 * made it. Each has a profile [url], which the footer links to.
 */
data class SpicyCredit(
    val uploaderName: String,
    val uploaderUrl: String? = null,
    val makerName: String? = null,
    val makerUrl: String? = null
)

/**
 * Fetches Apple TTML for one track from a third-party lyrics API.
 *
 * Every method is blocking: call it from a background thread. A null result means the
 * provider has no usable lyrics for this track. All returned TTML goes through
 * [TtmlBuilder.normalizeTimes], because some providers send raw seconds as time values. Only
 * lrc.red's TTML goes through [TtmlBuilder.repairShortEnds], which mends a last word that ends
 * at once; the other providers keep the timing they send.
 */
object LyricsFetcher {
    private const val UA = "SingXposed/1.0 (Android)"

    /** Time a provider has to answer, in milliseconds. */
    private const val DEFAULT_TIMEOUT_MS = 12_000

    /** Contact address some providers want in the client string that goes with a request. */
    private const val CLIENT_CONTACT = "richardpuson42@gmail.com"

    private const val BETTER_LYRICS_BASE = "https://api.betterlyrics.org"
    private const val UNISON_BASE = "https://unison.betterlyrics.org"
    private const val LRC_RED_BASE = "https://lrc.red"

    /** Contact address lrc.red asks for in the client string of every request. */
    private const val LRC_RED_CONTACT = "ciccioinc@gmail.com"

    /** lrc.red asks every client to name itself, with a link and an address to reach it. */
    private const val LRC_RED_CLIENT = "SingXposed/1.0 " +
        "(+https://github.com/22cms/sing-for-android; " + LRC_RED_CONTACT + ")"

    /**
     * LyricsPlus servers, in the order the official client lists them. The server that answered
     * last is asked first, so a working mirror keeps answering.
     */
    private val LYRICS_PLUS_HOSTS = listOf(
        "https://lyricsplus.prjktla.my.id",
        "https://lyricsplus.binimum.org",
        "https://lyricsplus.prjktla.workers.dev"
    )

    /** The mirror that answered last, if any. */
    @Volatile
    private var lyricsPlusHost: String? = null

    /** LyricsPlus races every source at once, so a slow answer is normal. */
    private const val LYRICS_PLUS_TIMEOUT_MS = 20_000
    private const val LRCLIB_BASE = "https://lrclib.net"
    private const val AMLL_BASE = "https://raw.githubusercontent.com/amll-dev/amll-ttml-db" +
        "/refs/heads/main/am-lyrics"
    private const val LRC_MUX_BASE = "https://api.lrcmux.dev"
    private const val SPICY_BASE = "https://api.spicylyrics.org"
    private const val KUWO_SEARCH_BASE = "https://search.kuwo.cn/r.s"
    private const val KUWO_LYRIC_BASE = "https://newlyric.kuwo.cn/newlyric.lrc"

    /**
     * NetEase answers on both hosts with the same API. Some networks reach only one of them, so
     * both are tried before a song is called missing.
     */
    private val NETEASE_HOSTS = listOf(
        "https://music.163.com",
        "https://interface.music.163.com"
    )

    /** Most NetEase search hits asked for lyrics of, best match first. */
    private const val NETEASE_MAX_CANDIDATES = 3

    /** Most Kuwo search hits asked for lyrics of, best match first. */
    private const val KUWO_MAX_CANDIDATES = 3

    /** Kuwo's own version markers: backing track, excerpt, live, cover, ringtone, DJ edit, preview. */
    private val KUWO_CUT = Regex("伴奏|片段|现场|翻唱|铃声|DJ版|试听")

    /** Kuwo's translation notice, which is not a sung line. */
    private val KUWO_NOTE = Regex("歌词翻译由.{0,24}提供")

    /** Kuwo's word factor line: `[kuwo:022]`, read as an octal number. */
    private val kuwoFactor = Regex("""\[kuwo:(\d+)]""")

    /** One Kuwo line: a `mm:ss.mmm` stamp, then its words. */
    private val kuwoLine = Regex("""^\[(\d+):(\d+(?:\.\d+)?)](.*)$""")

    /** One Kuwo word: `<offset,length>` then the word itself. */
    private val kuwoWord = Regex("""<(-?\d+),(-?\d+)>([^<]*)""")

    /** NetEase writes this instead of lyrics for an instrumental or an empty entry. */
    private val noWordsNote = Regex("暂无歌词|纯音乐")

    /** The key Kuwo XORs its lyric requests and answers with. */
    private const val KUWO_KEY = "yeelion"

    /** One Kuwo search hit: the id its lyric file is asked for by. */
    private data class KuwoSong(val rid: String)

    /** Largest gap, in seconds, between the playing track and a search hit. */
    private const val MAX_DURATION_DELTA_SECONDS = 5.0

    /**
     * Difference in seconds between a search hit's length and the playing track, or null when the
     * hit has no usable length while the track's is known, or is outside the allowed window.
     * Without a known track duration any hit is allowed and compares as an exact match.
     */
    private fun durationDeltaSeconds(hitSeconds: Double, query: LyricsQuery): Double? {
        if (query.durationSeconds <= 0) return 0.0
        if (!hitSeconds.isFinite() || hitSeconds <= 0.0) return null
        val delta = kotlin.math.abs(hitSeconds - query.durationSeconds)
        return delta.takeIf { it <= MAX_DURATION_DELTA_SECONDS }
    }

    /** Most search hits tried for a Spicy Lyrics community sync. */
    private const val SPICY_MAX_CANDIDATES = 6

    /**
     * LRCMux asks every client to name itself and give a way to reach it. Requests without
     * that may be refused.
     */
    private const val LRC_MUX_CLIENT = "Sing-for-Android/1.0 (+" +
        "https://github.com/22cms/sing-for-android; " + CLIENT_CONTACT + ")"

    /**
     * LyricsPlus community sources, in preference order. Apple is left out on purpose:
     * the player already asks Apple for lyrics, so an Apple hit here adds nothing. lrc.red is
     * left out too: an answer that came from it is refused, see [lyricsPlusRequest]. This list
     * is the second try only: the first request lets the server rank its sources, which is
     * what YouLy+ does and what finds the word-by-word versions.
     */
    private const val LYRICS_PLUS_SOURCES = "lyricsplus,qaple,qq,spotify,musixmatch,deezer"

    fun fetch(
        source: LyricsSource,
        query: LyricsQuery,
        /** Spicy Lyrics key from Settings; empty when the user has not set one. */
        spicyKey: String = ""
    ): FetchedLyrics? {
        val fetched = when (source) {
            LyricsSource.APPLE_MUSIC -> null
            LyricsSource.AMLL_TTML -> amllTtml(query)
            LyricsSource.LRC_MUX -> lrcMux(query)
            LyricsSource.NETEASE -> netEase(query)
            LyricsSource.KUWO -> kuwo(query)
            LyricsSource.SPICY_LYRICS -> spicyLyrics(query, spicyKey)
            LyricsSource.UNISON -> unison(query)
            LyricsSource.LRC_RED -> lrcRed(query)
            LyricsSource.BETTER_LYRICS -> betterLyrics(query)
            LyricsSource.LYRICS_PLUS -> lyricsPlus(query)
            LyricsSource.LRCLIB -> lrcLib(query)
        } ?: return null
        // Apple's own sync has nothing to repair and nothing to add.
        if (fetched.appleFallback) return fetched
        val normalized = TtmlBuilder.normalizeTimes(TtmlBuilder.adoptAppleNamespace(fetched.ttml))
        // lrc.red is the only provider whose last word ends at once.
        val repaired = if (source == LyricsSource.LRC_RED) {
            TtmlBuilder.repairShortEnds(normalized)
        } else {
            normalized
        }
        val ttml = TtmlBuilder.normalizeAgents(repaired)
        return FetchedLyrics(ttml, fetched.detail, credit = fetched.credit, writers = fetched.writers)
    }

    /**
     * BetterLyrics serves only songs that are already in its cache unless the caller has an
     * API key, and keys are not issued at the moment. It hits the cache more often when the
     * album and the duration are part of the request.
     */
    private fun betterLyrics(query: LyricsQuery): FetchedLyrics? {
        val params = buildString {
            append("s=").append(enc(query.title))
            append("&a=").append(enc(query.artist))
            query.album?.let { append("&al=").append(enc(it)) }
            if (query.durationSeconds > 0) append("&d=").append(query.durationSeconds)
        }
        getJson("$BETTER_LYRICS_BASE/getLyrics?$params")?.let { body ->
            val ttml = body.optString("ttml", "")
            if (TtmlBuilder.looksLikeTtml(ttml)) return FetchedLyrics(ttml)
        }
        val fallback = getJson("$BETTER_LYRICS_BASE/ttml/getLyrics?$params") ?: return null
        val lyrics = fallback.optString("lyrics", "")
        return lyrics.takeIf { TtmlBuilder.looksLikeTtml(it) }?.let { FetchedLyrics(it) }
    }

    /** Unison needs no key. It answers with TTML, LRC or plain text. */
    private fun unison(query: LyricsQuery): FetchedLyrics? {
        val params = buildString {
            append("song=").append(enc(query.title))
            append("&artist=").append(enc(query.artist))
            query.album?.let { append("&album=").append(enc(it)) }
            if (query.durationSeconds > 0) append("&duration=").append(query.durationSeconds)
        }
        val body = getJson("$UNISON_BASE/lyrics?$params") ?: return null
        if (!body.optBoolean("success", false)) return null
        val data = body.optJSONObject("data") ?: return null
        val text = data.optString("lyrics", "")
        if (text.isBlank()) return null
        return when (data.optString("format", "").trim().lowercase()) {
            "ttml" -> text.takeIf { TtmlBuilder.looksLikeTtml(it) }?.let { FetchedLyrics(it) }
            "lrc" -> TtmlBuilder.fromLrc(text, query.durationMs)?.let { FetchedLyrics(it) }
            // Plain text has no timing, and the player needs timing to show lyrics.
            else -> null
        }
    }

    /**
     * lrc.red is a free lyrics service with its own word timing, and it needs no key. Its
     * search lists every recording that matches a title and an artist; the closest length
     * wins, and the TTML of that recording is read by its ISRC.
     *
     * The TTML carries lrc.red's own namespace, which [fetch] turns into Apple's names.
     */
    private fun lrcRed(query: LyricsQuery): FetchedLyrics? {
        val term = (query.title + " " + query.artist).trim()
        val body = getJson(LRC_RED_CLIENT, "$LRC_RED_BASE/search.json?q=" + enc(term))
            ?: return null
        val isrc = pickLrcRedIsrc(body, query) ?: return null
        val ttml = getText("$LRC_RED_BASE/s/$isrc.ttml", LRC_RED_CLIENT) ?: return null
        if (!TtmlBuilder.looksLikeTtml(ttml)) return null
        return FetchedLyrics(ttml)
    }

    /** ISRC of the closest lrc.red recording of this track, or null when none agrees. */
    internal fun pickLrcRedIsrc(body: JSONObject, query: LyricsQuery): String? {
        val hits = body.optJSONArray("hits") ?: return null
        var best: String? = null
        var bestDelta = Double.MAX_VALUE
        for (index in 0 until hits.length()) {
            val hit = hits.optJSONObject(index) ?: continue
            val isrc = hit.optString("isrc", "").trim()
            if (isrc.isEmpty()) continue
            if (!sameTitle(hit.optString("title", ""), query.title)) continue
            if (!sameArtist(listOf(hit.optString("artist", "")), query.artist)) continue
            val duration = hit.optDouble("duration", 0.0)
            val delta = durationDeltaSeconds(duration, query) ?: continue
            if (delta < bestDelta) {
                bestDelta = delta
                best = isrc
            }
        }
        return best
    }

    /**
     * The AMLL TTML DB is a GitHub repository of hand-made word-timed TTML, one file per
     * Apple song id. A file exists only for songs someone made by hand, so a miss is normal.
     */
    private fun amllTtml(query: LyricsQuery): FetchedLyrics? {
        val id = query.appleId?.takeIf { candidate ->
            candidate.isNotEmpty() && candidate.all { it.isDigit() }
        } ?: return null
        val ttml = getText("$AMLL_BASE/$id.ttml") ?: return null
        if (!TtmlBuilder.looksLikeTtml(ttml)) return null
        return FetchedLyrics(ttml)
    }

    /**
     * LRCMux asks Deezer, KuGou and YouTube Music and returns the best hit as JSON, with a
     * time for every word. The winning provider is kept as the detail of the result.
     */
    private fun lrcMux(query: LyricsQuery): FetchedLyrics? {
        val params = buildString {
            append("title=").append(enc(query.title))
            append("&artist=").append(enc(query.artist))
            if (query.durationSeconds > 0) append("&duration=").append(query.durationSeconds)
            append("&format=json&level=word")
        }
        val body = getJson(LRC_MUX_CLIENT, "$LRC_MUX_BASE/get?$params") ?: return null
        return lrcMuxAnswer(body)
    }

    /**
     * Turns an LRCMux word-timed answer into TTML. Its sources write spaces differently:
     * KuGou leaves a trailing space on Latin words, but splits CJK into single characters
     * with no spaces between them and uses a whitespace-only word where a real space belongs.
     * Only the spaces the provider sent are kept, so CJK characters do not gain spaces.
     */
    internal fun lrcMuxAnswer(body: JSONObject): FetchedLyrics? {
        val lines = body.optJSONArray("lines") ?: return null
        val parsed = ArrayList<TtmlBuilder.TimedLine>(lines.length())
        for (index in 0 until lines.length()) {
            val line = lines.optJSONObject(index) ?: continue
            val text = line.optString("text", "")
            if (text.isBlank()) continue
            val start = line.optLong("start", -1L)
            val end = line.optLong("end", -1L)
            if (start < 0L || end <= start) continue
            val words = line.optJSONArray("words")
            val parsedWords = ArrayList<TtmlBuilder.TimedWord>()
            var spaceAfterPrevious = false
            if (words != null) {
                for (wordIndex in 0 until words.length()) {
                    val word = words.optJSONObject(wordIndex) ?: continue
                    val rawWordText = word.optString("text", "")
                    val wordText = rawWordText.trim()
                    if (wordText.isEmpty()) {
                        // A whitespace-only token marks a real space between CJK characters.
                        if (rawWordText.isNotEmpty()) spaceAfterPrevious = true
                        continue
                    }
                    val wordStart = word.optLong("start", -1L)
                    val wordEnd = word.optLong("end", -1L)
                    if (wordStart < 0L || wordEnd <= wordStart) continue
                    val spaceBefore = parsedWords.isNotEmpty() &&
                        (spaceAfterPrevious || rawWordText.firstOrNull()?.isWhitespace() == true)
                    parsedWords.add(
                        TtmlBuilder.TimedWord(wordText, wordStart, wordEnd, spaceBefore)
                    )
                    spaceAfterPrevious = rawWordText.lastOrNull()?.isWhitespace() == true
                }
            }
            parsed.add(TtmlBuilder.TimedLine(text, start, end, parsedWords))
        }
        val ttml = TtmlBuilder.fromTimedLines(parsed) ?: return null
        val provider = body.optJSONObject("meta")
            ?.optJSONObject("source")
            ?.optString("name", "")
            .orEmpty()
        return FetchedLyrics(ttml, provider.takeIf { it.isNotBlank() })
    }

    /**
     * NetEase needs no key. Search by artist and title, keep the hits whose title and artist
     * agree, and read the word timing (`yrc`) of up to three of them, closest length first.
     *
     * The song is not judged by its length alone. NetEase holds many copies of a track (album,
     * single, compilation, live), their lengths differ from Apple's, and the first hit often has
     * no lyrics while a sibling copy does. The plain `lrc` of a copy is read when its `yrc` is
     * missing, with the credit lines at the top dropped.
     */
    private fun netEase(query: LyricsQuery): FetchedLyrics? {
        for (id in netEaseSongIds(query)) {
            val lyric = netEaseLyric(id) ?: continue
            val yrc = lyric.optJSONObject("yrc")?.optString("lyric", "").orEmpty()
            if (!noWordsNote.containsMatchIn(yrc)) {
                TtmlBuilder.fromYrc(yrc, query.durationMs)?.let { return FetchedLyrics(it) }
            }
            val lrc = lyric.optJSONObject("lrc")?.optString("lyric", "").orEmpty()
            if (lrc.isBlank() || noWordsNote.containsMatchIn(lrc)) continue
            TtmlBuilder.fromLrc(TtmlBuilder.withoutCredits(lrc), query.durationMs)
                ?.let { return FetchedLyrics(it) }
        }
        return null
    }

    /** Ids of the NetEase copies of this track, the closest length first. */
    private fun netEaseSongIds(query: LyricsQuery): List<String> {
        val strict = netEaseSearch((query.artist + " " + query.title).trim(), query, true)
        if (strict.isNotEmpty()) return strict
        // Apple and NetEase often write a guest artist, a band or a collaboration differently,
        // and then nothing matches on both names. A title alone is enough with the same length.
        return netEaseSearch(query.title, query, false).take(1)
    }

    private fun netEaseSearch(term: String, query: LyricsQuery, requireArtist: Boolean): List<String> {
        val encoded = enc(term)
        var songs: org.json.JSONArray? = null
        for (host in NETEASE_HOSTS) {
            val body = getJson("$host/api/cloudsearch/pc?s=$encoded&type=1&limit=20") ?: continue
            songs = body.optJSONObject("result")?.optJSONArray("songs")
            if (songs != null && songs.length() > 0) break
        }
        val found = songs ?: return emptyList()

        val hits = ArrayList<Pair<String, Long>>()
        for (index in 0 until found.length()) {
            val song = found.optJSONObject(index) ?: continue
            val id = song.optString("id", "")
            if (id.isEmpty()) continue
            if (!sameTitle(song.optString("name", ""), query.title)) continue
            val artists = ArrayList<String>()
            val list = song.optJSONArray("ar")
            if (list != null) {
                for (artistIndex in 0 until list.length()) {
                    list.optJSONObject(artistIndex)?.optString("name", "")?.let { artists.add(it) }
                }
            }
            if (requireArtist && !sameArtist(artists, query.artist)) continue
            val duration = song.optLong("dt", 0L)
            val known = duration > 0L && query.durationMs > 0L
            val delta = if (known) kotlin.math.abs(duration - query.durationMs) else 0L
            // Without the artist name, only a copy of the same length is close enough.
            if (!requireArtist && known && delta > 3_000L) continue
            hits.add(id to delta)
        }
        return hits.sortedBy { it.second }.map { it.first }.take(NETEASE_MAX_CANDIDATES)
    }

    private fun netEaseLyric(id: String): JSONObject? {
        for (host in NETEASE_HOSTS) {
            getJson("$host/api/song/lyric?os=pc&id=$id&lv=-1&kv=-1&tv=-1&yv=-1")
                ?.let { return it }
        }
        return null
    }

    /**
     * Kuwo needs no key. Search by artist and title, then read the lyrics of up to three hits,
     * closest length first. Kuwo's LRCX carries a start and a length for every word, so most
     * tracks come back word-synced. A file without LRCX is read as its plain LRC.
     */
    private fun kuwo(query: LyricsQuery): FetchedLyrics? {
        for (song in kuwoSongs(query)) {
            val text = kuwoLyric(song.rid) ?: continue
            kuwoTtml(text, query.durationMs)?.let { return FetchedLyrics(it) }
            val plain = kuwoPlain(text)
            TtmlBuilder.fromLrc(plain, query.durationMs)?.let { return FetchedLyrics(it) }
        }
        return null
    }

    /** Kuwo's search hits whose title and artist agree, the closest length first. */
    private fun kuwoSongs(query: LyricsQuery): List<KuwoSong> {
        val url = buildString {
            append(KUWO_SEARCH_BASE)
            append("?all=").append(enc((query.artist + " " + query.title).trim()))
            append("&ft=music&client=kt&cluster=0&pn=0&rn=10&rformat=json&encoding=utf8")
            // Without these, the search leaves out licensed originals and returns covers.
            append("&vipver=1&strategy=2012&mobi=1&issubtitle=1&show_copyright_off=1")
        }
        val body = getJson(UA, url, mapOf("Referer" to "https://www.kuwo.cn/")) ?: return emptyList()
        val list = body.optJSONArray("abslist") ?: return emptyList()

        val hits = ArrayList<Pair<KuwoSong, Long>>()
        for (index in 0 until list.length()) {
            val record = list.optJSONObject(index) ?: continue
            val title = kuwoText(record, "SONGNAME").ifEmpty { kuwoText(record, "NAME") }
            val artist = kuwoText(record, "ARTIST")
            if (!sameTitle(title, query.title) || !sameArtist(listOf(artist), query.artist)) continue
            // A backing track or a live cut is a different recording, unless that is what plays.
            if (KUWO_CUT.containsMatchIn(title) && !KUWO_CUT.containsMatchIn(query.title)) continue
            val rid = kuwoText(record, "MUSICRID").ifEmpty { kuwoText(record, "DC_TARGETID") }
            if (rid.isEmpty()) continue
            val duration = kuwoText(record, "DURATION").toLongOrNull() ?: 0L
            val delta = if (duration > 0L && query.durationMs > 0L) {
                kotlin.math.abs(duration * 1000L - query.durationMs)
            } else {
                0L
            }
            hits.add(KuwoSong(if (rid.startsWith("MUSIC_")) rid else "MUSIC_$rid") to delta)
        }
        return hits.sortedBy { it.second }.map { it.first }.take(KUWO_MAX_CANDIDATES)
    }

    /**
     * One song's lyric file, decoded. The answer is `tp=content`, then a deflated body that is
     * either LRCX text or base64 of the text XORed with Kuwo's key, always in GB18030.
     */
    private fun kuwoLyric(rid: String): String? {
        val request = "user=12345,web,web,web&requester=localhost&req=1&rid=$rid&lrcx=1"
        val encoded = Base64.getEncoder().encodeToString(kuwoXor(request.toByteArray()))
        val raw = getBytes("$KUWO_LYRIC_BASE?$encoded", mapOf("Referer" to "https://www.kuwo.cn/"))
            ?: return null
        val split = indexOfSequence(raw, "\r\n\r\n".toByteArray())
        if (split < 0) return null
        if (!raw.copyOfRange(0, split).toString(Charsets.US_ASCII).startsWith("tp=content")) return null
        val inflated = try {
            InflaterInputStream(ByteArrayInputStream(raw, split + 4, raw.size - split - 4))
                .use { stream -> stream.readBytes() }
        } catch (_: Throwable) {
            return null
        }
        val plain = if (inflated.dropWhile { it.toInt().toChar().isWhitespace() }
                .firstOrNull() == '['.code.toByte()) {
            inflated
        } else {
            try {
                kuwoXor(Base64.getDecoder().decode(String(inflated, Charsets.US_ASCII).trim()))
            } catch (_: Throwable) {
                return null
            }
        }
        return String(plain, charset("GB18030")).removePrefix("\uFEFF")
    }

    /**
     * Kuwo's LRCX as TTML, or null when the file has no word timing. Each word is written as
     * `<offset,length>` against the line, and the `[kuwo:k]` line holds the two divisors that
     * turn those numbers into milliseconds: a word starts `|a+b| / 2(k / 10)` ms into its line
     * and lasts `|a−b| / 2(k % 10)` ms. Lines whose words are all `<0,0>` are translations.
     */
    internal fun kuwoTtml(text: String, fallbackDurationMs: Long): String? {
        val factor = kuwoFactor.find(text)?.groupValues?.get(1)?.toIntOrNull(8) ?: return null
        val startDivisor = factor / 10
        val lengthDivisor = factor % 10
        if (startDivisor == 0 || lengthDivisor == 0) return null

        val parsed = ArrayList<Triple<Long, String, List<TtmlBuilder.TimedWord>>>()
        for (raw in text.lineSequence()) {
            val line = raw.trimEnd('\r')
            if (KUWO_NOTE.containsMatchIn(line)) continue
            val match = kuwoLine.find(line) ?: continue
            val stamp = match.groupValues[1].toLongOrNull()?.times(60_000L) ?: continue
            val seconds = match.groupValues[2].toDoubleOrNull() ?: continue
            val at = stamp + Math.round(seconds * 1000.0)
            val body = match.groupValues[3]
            val tokens = kuwoWord.findAll(body).toList()
            if (tokens.isEmpty()) {
                val plain = body.trim()
                if (plain.isNotEmpty()) parsed.add(Triple(at, plain, emptyList()))
                continue
            }
            if (tokens.all { it.groupValues[1] == "0" && it.groupValues[2] == "0" }) continue
            val words = ArrayList<TtmlBuilder.TimedWord>(tokens.size)
            var spaceAfterPrevious = false
            for (token in tokens) {
                val a = token.groupValues[1].toLongOrNull() ?: continue
                val b = token.groupValues[2].toLongOrNull() ?: continue
                val piece = token.groupValues[3]
                val word = piece.trim()
                if (word.isEmpty()) {
                    spaceAfterPrevious = spaceAfterPrevious || piece.isNotEmpty()
                    continue
                }
                val offset = kotlin.math.abs(a + b) / (2L * startDivisor)
                val length = kotlin.math.abs(a - b) / (2L * lengthDivisor)
                val start = at + offset
                // Kuwo writes the space after a word, not before the next one, so the space
                // belongs to the word that follows the white space.
                val spaceBefore = words.isNotEmpty() &&
                    (spaceAfterPrevious || piece.firstOrNull()?.isWhitespace() == true)
                words.add(TtmlBuilder.TimedWord(word, start, start + maxOf(length, 10L), spaceBefore))
                spaceAfterPrevious = piece.lastOrNull()?.isWhitespace() == true
            }
            if (words.isEmpty()) continue
            val joined = words.joinToString("") { word ->
                (if (word.spaceBefore) " " else "") + word.text
            }.trim()
            if (joined.isEmpty()) continue
            parsed.add(Triple(words.first().startMs, joined, words))
        }
        if (parsed.isEmpty()) return null

        val sorted = parsed.sortedBy { it.first }
        val lines = sorted.mapIndexed { index, entry ->
            val end = sorted.getOrNull(index + 1)?.first
                ?: fallbackDurationMs.takeIf { it > entry.first }
                ?: (entry.first + 4_000L)
            TtmlBuilder.TimedLine(entry.second, entry.first, maxOf(end, entry.first + 1L), entry.third)
        }
        return TtmlBuilder.fromTimedLines(lines)
    }

    /** Kuwo's file as plain LRC: its own tag lines and translation notices dropped. */
    private fun kuwoPlain(text: String): String = text.lineSequence()
        .map { it.trimEnd('\r') }
        .filterNot {
            it.startsWith("[kuwo:") || it.startsWith("[ml:") || KUWO_NOTE.containsMatchIn(it)
        }
        .joinToString("\n")

    private fun kuwoText(record: JSONObject, name: String): String = record.optString(name, "")
        .replace("&nbsp;", " ").replace("&amp;", "&").trim()

    private fun kuwoXor(raw: ByteArray): ByteArray {
        val key = KUWO_KEY.toByteArray(Charsets.UTF_8)
        return ByteArray(raw.size) { index -> (raw[index].toInt() xor key[index % key.size].toInt()).toByte() }
    }

    private fun indexOfSequence(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (index in 0..haystack.size - needle.size) {
            for (offset in needle.indices) {
                if (haystack[index + offset] != needle[offset]) continue@outer
            }
            return index
        }
        return -1
    }

    /**
     * Version suffixes a title can carry: `(Album Version)`, `[Remastered]`, ` - Live`, including
     * several trailing suffixes such as `(Album Version) [Remastered]` or `(Remastered) - Live`.
     */
    private val trailingBracketSuffix = Regex("""\s*(?:\(.*?\)|\[.*?])\s*$""")
    private val trailingDashSuffix = Regex("""\s+[-–—]\s+.*$""")

    /**
     * True when both names say the same thing. Services write the same title and artist with
     * different punctuation, extra credits and version suffixes, so only letters and digits are
     * compared, after a version suffix is dropped from each side.
     */
    internal fun sameTitle(candidate: String, wanted: String): Boolean {
        val a = flatText(stripTitleSuffix(candidate))
        val b = flatText(stripTitleSuffix(wanted))
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        // One name can still hold the other, e.g. "Song (feat. X)" against "Song".
        val short = minOf(a.length, b.length)
        val held = if (a.length > b.length) a.contains(b) else b.contains(a)
        return held && short.toDouble() / maxOf(a.length, b.length) >= 0.75
    }

    private fun stripTitleSuffix(value: String): String {
        var result = value.trim()
        while (true) {
            var next = trailingBracketSuffix.replace(result, "").trim()
            if (next == result) {
                next = trailingDashSuffix.replace(result, "").trim()
            }
            if (next == result || next.isEmpty()) break
            result = next
        }
        return result
    }

    internal fun sameArtist(candidates: List<String>, wanted: String): Boolean {
        if (wanted.isBlank()) return true
        val wantedParts = artistParts(wanted)
        for (candidate in candidates) {
            val parts = artistParts(candidate)
            for (part in parts) {
                if (wantedParts.any { it == part }) return true
                if (wantedParts.any { sameTitle(part, it) }) return true
            }
        }
        return false
    }

    /** The separators services put between the names of a track's artists. */
    private val artistSeparator = Regex(
        """\s*[,;/&×]\s*|\s+(?:featuring|feat\.?|ft\.?|and)\s+""",
        RegexOption.IGNORE_CASE
    )

    private fun artistParts(value: String): List<String> = value
        .split(artistSeparator)
        .map { flatText(it) }
        .filter { it.isNotEmpty() }

    private fun flatText(value: String): String =
        value.lowercase().filter { it.isLetterOrDigit() }

    /**
     * Spicy Lyrics answers one request with the best sync it has, community syncs first, then
     * Apple Music, then Spotify. The source list is the server's choice: the API has no
     * parameter to ask for one source or to leave one out.
     *
     * So a reply from Apple Music is dropped here. Those are the words the player already
     * shows, and taking them would only relabel Apple's lyrics as this source.
     *
     * Spicy looks a track up by its Spotify id, and an Apple song id reaches one release of
     * the recording only. A community sync often hangs on a different release, so when the
     * Apple id brings Apple's own sync back, the track is searched by name and its close
     * hits are tried until one has a community sync.
     *
     * It needs a key, which the user adds in Settings.
     */
    private fun spicyLyrics(query: LyricsQuery, key: String): FetchedLyrics? {
        // Spicy Lyrics has no open endpoint: the user brings their own key from Settings.
        if (key.isBlank()) return null

        var appleOnly = false
        val appleId = query.appleId?.takeIf { it.isNotBlank() }
        if (appleId != null) {
            val body = spicyBody(appleId, key)
            if (body != null) {
                val direct = spicyResult(body)
                if (direct != null) return direct
                if (isSpicyAppleSource(body)) appleOnly = true
            }
        }

        val searched = spicyCandidateIds(query, key)
        for (candidate in searched) {
            if (candidate == appleId) continue
            val body = spicyBody(candidate, key) ?: continue
            val result = spicyResult(body)
            if (result != null) return result
            // Apple's own sync under another id is still Apple's own sync.
            if (isSpicyAppleSource(body)) appleOnly = true
        }

        // Nothing better than Apple's own sync: say so, so the card can explain it.
        return if (appleOnly) FetchedLyrics("", appleFallback = true) else null
    }

    private fun spicyBody(id: String, key: String): JSONObject? = getJson(
        UA,
        "$SPICY_BASE/v1/lyrics/$id",
        mapOf("Authorization" to "Bearer $key")
    )

    /** True when the Spicy response itself identifies Apple Music as its source. */
    internal fun isSpicyAppleSource(body: JSONObject): Boolean =
        body.optJSONObject("Body")?.optString("source", "").orEmpty()
            .trim().equals("apple_music", ignoreCase = true)

    /** The usable answer, or null when Spicy gave Apple's own sync or no timing. */
    private fun spicyResult(body: JSONObject): FetchedLyrics? {
        val source = body.optJSONObject("Body")?.optString("source", "").orEmpty()
        if (isSpicyAppleSource(body)) return null
        val ttml = spicyTtml(body) ?: return null
        return FetchedLyrics(
            ttml,
            spicySourceLabel(source),
            credit = spicyCredit(body),
            writers = spicyWriters(body)
        )
    }

    /** The real songwriters Spicy lists apart from the uploader and maker credit. */
    private fun spicyWriters(body: JSONObject): List<String> {
        val payload = body.optJSONObject("Body") ?: return emptyList()
        val array = payload.optJSONArray("SongWriters") ?: return emptyList()
        val names = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val name = array.optString(index, "").trim()
            if (name.isNotEmpty() && name !in names) names.add(name)
        }
        return names
    }

    /**
     * The uploader and maker of a Spicy Lyrics community sync. Apple Music and Spotify answers
     * carry no `UploadAttribution`, so they have no footer.
     */
    private fun spicyCredit(body: JSONObject): SpicyCredit? {
        val payload = body.optJSONObject("Body") ?: return null
        if (payload.optString("source", "").trim().lowercase() != "spicy_lyrics") return null
        val attribution = payload.optJSONObject("UploadAttribution") ?: return null
        val uploader = attribution.optJSONObject("Uploader") ?: return null
        val uploaderName = uploader.optString("username", "").trim()
        if (uploaderName.isEmpty()) return null
        val maker = attribution.optJSONObject("Maker")
        return SpicyCredit(
            uploaderName = uploaderName,
            uploaderUrl = profileUrl(uploader.optString("url", "")),
            makerName = maker?.optString("username", "")?.trim()?.takeIf { it.isNotEmpty() },
            makerUrl = maker?.optString("url", "")?.let { profileUrl(it) }
        )
    }

    /** Only http(s) profile links are opened. */
    private fun profileUrl(raw: String): String? {
        val url = raw.trim()
        return url.takeIf {
            it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true)
        }
    }

    /**
     * Spotify ids for the track, best match first. Spicy marks a hit `exact` when the title,
     * the artist and the length all agree, so other tiers and other artists are left out.
     */
    private fun spicyCandidateIds(query: LyricsQuery, key: String): List<String> {
        val url = "$SPICY_BASE/v1/tracks/search?title=" + enc(query.title) +
            "&artist=" + enc(query.artist)
        val body = getJson(UA, url, mapOf("Authorization" to "Bearer $key")) ?: return emptyList()
        return spicyCandidateIdsFrom(body, query)
    }

    internal fun spicyCandidateIdsFrom(body: JSONObject, query: LyricsQuery): List<String> {
        val results = body.optJSONObject("Body")?.optJSONArray("results") ?: return emptyList()
        val checkArtist = query.artist.isNotBlank()

        val hits = ArrayList<Pair<String, Double>>()
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            if (item.optString("tier", "").trim().lowercase() != "exact") continue
            val id = item.optString("id", "").ifBlank {
                item.optJSONObject("ids")?.optString("spotify", "").orEmpty()
            }.trim()
            if (id.isEmpty()) continue
            val artists = item.optJSONArray("artists")
            if (artists != null && checkArtist) {
                val names = ArrayList<String>(artists.length())
                for (artistIndex in 0 until artists.length()) {
                    val raw = artists.opt(artistIndex)
                    val name = when (raw) {
                        is String -> raw
                        is JSONObject -> raw.optString("name", "")
                        else -> artists.optString(artistIndex, "")
                    }
                    if (name.isNotBlank()) names.add(name.trim())
                }
                if (!sameArtist(names, query.artist)) continue
            }
            val duration = item.optDouble("duration", 0.0)
            val delta = if (query.durationSeconds > 0) {
                if (!duration.isFinite()) Double.MAX_VALUE
                else kotlin.math.abs(duration - query.durationSeconds)
            } else {
                0.0
            }
            // A different song with a similar name is worse than Apple's own lyrics.
            if (query.durationSeconds > 0 && delta > MAX_DURATION_DELTA_SECONDS) continue
            hits.add(id to delta)
            // A community upload often hangs on a different release of the same recording
            // (single, album, compilation), which the search lists as a variant.
            val variants = item.optJSONArray("variants")
            if (variants != null) {
                for (variantIndex in 0 until variants.length()) {
                    val variantId = variants.optJSONObject(variantIndex)
                        ?.optString("id", "").orEmpty().trim()
                    if (variantId.isNotEmpty() && variantId != id) {
                        hits.add(variantId to delta + 0.001)
                    }
                }
            }
        }
        return hits.sortedBy { it.second }.map { it.first }.take(SPICY_MAX_CANDIDATES)
    }

    /**
     * Turns a Spicy Lyrics answer into TTML. Kept apart from the network call so a test can
     * feed it a saved answer.
     *
     * A line can carry backing vocals in a `Background` array. Apple draws one background
     * vocal inside its lead line, so the first group becomes a `ttm:role="x-bg"` span of the
     * same paragraph. Spicy also allows more background lines than a lead can hold, or a
     * group of them with no lead at all. Apple has no standalone background line, so those
     * become bracketed main lines for another agent.
     */
    internal fun spicyTtml(body: JSONObject): String? {
        val payload = body.optJSONObject("Body") ?: return null
        val content = payload.optJSONArray("Content") ?: return null

        val lines = ArrayList<TtmlBuilder.TimedLine>(content.length())
        for (index in 0 until content.length()) {
            val entry = content.optJSONObject(index) ?: continue
            val leadGroup = entry.optJSONObject("Lead")
            if (leadGroup == null) {
                // Line timing: the line carries its text and its own times.
                val text = entry.optString("Text", "")
                val start = millisOfSeconds(entry.optDouble("StartTime", -1.0))
                val end = millisOfSeconds(entry.optDouble("EndTime", -1.0))
                if (text.isBlank() || start < 0L || end <= start) continue
                lines.add(TtmlBuilder.TimedLine(text, start, end))
                continue
            }

            val lead = spicyVocal(leadGroup)
            val groups = ArrayList<TtmlBuilder.TimedLine>()
            val backgroundArray = entry.optJSONArray("Background")
            if (backgroundArray != null) {
                for (groupIndex in 0 until backgroundArray.length()) {
                    val group = backgroundArray.optJSONObject(groupIndex) ?: continue
                    spicyVocal(group)?.let { groups.add(it) }
                }
            }

            if (lead == null) {
                // A background line with no lead of its own.
                groups.forEach { lines.add(it.copy(standaloneBackground = true)) }
                continue
            }

            val background = groups.firstOrNull()?.let { listOf(it) }.orEmpty()
            val standalone = groups.drop(background.size)
                .map { it.copy(standaloneBackground = true) }

            // Spicy's paragraph end often stretches to the last backing vocal. Once those
            // groups are moved out (or held by the paragraph), the lead ends at its own words.
            val lastWordEnd = lead.words.lastOrNull()?.endMs ?: lead.endMs
            val lastBackgroundEnd = groups.maxOfOrNull { it.endMs }
            val trimmedLead = if (lead.endMs > lastWordEnd &&
                lastBackgroundEnd != null && lastBackgroundEnd >= lead.endMs
            ) {
                lead.copy(endMs = lastWordEnd)
            } else {
                lead
            }
            val withBackground = trimmedLead.copy(background = background)

            standalone.filter { it.startMs < withBackground.startMs }.forEach { lines.add(it) }
            lines.add(withBackground)
            standalone.filter { it.startMs >= withBackground.startMs }.forEach { lines.add(it) }
        }

        // Spicy sometimes repeats a line on both sides (OppositeAligned true and false).
        return TtmlBuilder.fromTimedLines(lines.distinct(), songwriters = spicyWriters(body))
    }

    /**
     * One sung part of a Spicy line: the lead vocals or one group of backing vocals. They
     * share the same shape, a list of timed syllables.
     */
    private fun spicyVocal(group: JSONObject): TtmlBuilder.TimedLine? {
        val syllables = group.optJSONArray("Syllables") ?: return null
        val words = ArrayList<TtmlBuilder.TimedWord>(syllables.length())
        var previousJoins = false
        var hasPrevious = false
        for (wordIndex in 0 until syllables.length()) {
            val syllable = syllables.optJSONObject(wordIndex) ?: continue
            val text = syllable.optString("Text", "")
            if (text.isBlank()) continue
            val start = millisOfSeconds(syllable.optDouble("StartTime", -1.0))
            val end = millisOfSeconds(syllable.optDouble("EndTime", -1.0))
            if (start < 0L || end <= start) continue
            // Spicy Lyrics puts IsPartOfWord on the FIRST piece of a split word, not on the
            // later pieces: "my" stays false, "cons" is true, "cience" is false. So the
            // space goes before a piece only when the piece before it is false.
            val hyphenBefore = words.lastOrNull()?.text?.trimEnd()?.endsWith("-") == true
            val spaceBefore = hasPrevious && !previousJoins && !hyphenBefore
            words.add(TtmlBuilder.TimedWord(text, start, end, spaceBefore))
            previousJoins = syllable.optBoolean("IsPartOfWord", false)
            hasPrevious = true
        }
        if (words.isEmpty()) return null

        val start = words.first().startMs
        val end = millisOfSeconds(group.optDouble("EndTime", -1.0))
            .takeIf { it > start } ?: words.last().endMs
        if (end <= start) return null
        val text = words.joinToString("") { word ->
            (if (word.spaceBefore) " " else "") + word.text
        }.trim()
        return TtmlBuilder.TimedLine(text, start, end, words)
    }

    private fun millisOfSeconds(value: Double): Long =
        if (!value.isFinite() || value < 0.0) -1L else Math.round(value * 1000.0)

    private fun spicySourceLabel(raw: String): String? = when (raw.trim().lowercase()) {
        "spicy_lyrics" -> "Community"
        "apple_music" -> "Apple"
        "spotify" -> "Spotify"
        else -> null
    }

    private fun lrcLib(query: LyricsQuery): FetchedLyrics? {
        val params = buildString {
            append("artist_name=").append(enc(query.artist))
            append("&track_name=").append(enc(query.title))
            query.album?.let { append("&album_name=").append(enc(it)) }
            if (query.durationSeconds > 0) append("&duration=").append(query.durationSeconds)
        }
        getJson("$LRCLIB_BASE/api/get?$params")?.let { body ->
            val synced = body.optString("syncedLyrics", "")
            if (synced.isNotBlank()) {
                TtmlBuilder.fromLrc(synced, query.durationMs)
                    ?.let { return FetchedLyrics(it) }
            }
        }
        // Fall back to the search endpoint and take the closest duration match.
        val search = getJson(
            "$LRCLIB_BASE/api/search?track_name=${enc(query.title)}&artist_name=${enc(query.artist)}"
        ) ?: return null
        val synced = pickLrcLibLyrics(search, query) ?: return null
        return TtmlBuilder.fromLrc(synced, query.durationMs)
            ?.let { FetchedLyrics(it) }
    }

    /** The synced lyrics of the search hit closest to the playing track's length. */
    internal fun pickLrcLibLyrics(search: JSONObject, query: LyricsQuery): String? {
        val results = search.optJSONArray("results") ?: return null
        var best: String? = null
        var bestDelta = Double.MAX_VALUE
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val synced = item.optString("syncedLyrics", "")
            if (synced.isBlank()) continue
            val duration = item.optDouble("duration", 0.0)
            val delta = durationDeltaSeconds(duration, query) ?: continue
            if (delta < bestDelta) {
                bestDelta = delta
                best = synced
            }
        }
        return best
    }

    /**
     * LyricsPlus picks the best source itself. The first request carries no `source` list, so
     * the server runs its own ranking over every source and returns the richest sync it finds;
     * YouLy+ works the same way, and this is what gets the word-by-word lyrics.
     *
     * Apple's own sync must not come back from this source, since the player already has it.
     * When Apple wins, the request is asked again with the community sources only. An answer
     * that came from lrc.red is refused the same way, because the app takes lrc.red through
     * its own official API instead of through this server.
     *
     * The album is never sent. The server treats it as a matching hint, and Apple's album name
     * often differs from the one a community source knows ("Riot!" against "RIOT! (Deluxe)"),
     * which turns a hit into a miss. The second try drops the duration as well, for tracks
     * whose length is off by a second or more. The first hit wins.
     */
    private fun lyricsPlus(query: LyricsQuery): FetchedLyrics? =
        lyricsPlusRequest(query, sources = null)
            ?: lyricsPlusRequest(query, sources = LYRICS_PLUS_SOURCES)

    private fun lyricsPlusRequest(query: LyricsQuery, sources: String?): FetchedLyrics? {
        // Without a known duration the two requests would be the same URL; don't ask twice.
        val durationModes = if (query.durationSeconds > 0) listOf(true, false) else listOf(false)
        for (withDuration in durationModes) {
            for (host in lyricsPlusHosts()) {
                val body = requestLyricsPlus(host, query, withDuration, sources) ?: continue
                if (body.has("error")) continue
                val ttml = body.optString("ttml", "")
                if (!TtmlBuilder.looksLikeTtml(ttml)) continue
                // Never take Apple's own catalog lyrics from this source; the player has them.
                if (isAppleCatalogAnswer(body)) continue
                // lrc.red has its own official API, so it is not taken from here.
                if (lyricsPlusAnswerSource(body).equals("lrc.red", ignoreCase = true)) continue
                lyricsPlusHost = host
                return FetchedLyrics(ttml, lyricsPlusSourceLabel(lyricsPlusAnswerSource(body)))
            }
        }
        return null
    }

    /** The working mirror first, then the rest. */
    private fun lyricsPlusHosts(): List<String> {
        val good = lyricsPlusHost ?: return LYRICS_PLUS_HOSTS
        return listOf(good) + LYRICS_PLUS_HOSTS.filter { it != good }
    }

    private fun requestLyricsPlus(
        host: String,
        query: LyricsQuery,
        withDuration: Boolean,
        sources: String?
    ): JSONObject? {
        val params = buildString {
            append("title=").append(encSpace(query.title))
            append("&artist=").append(encSpace(query.artist))
            if (withDuration && query.durationSeconds > 0) {
                append("&duration=").append(query.durationSeconds)
            }
            // The list holds commas, so it goes in unencoded.
            if (sources != null) append("&source=").append(sources)
        }
        val url = "$host/v1/ttml/get?$params"
        val headers = mapOf("Accept" to "application/json")
        val first = fetchText(url, UA, headers, LYRICS_PLUS_TIMEOUT_MS)
        first.body?.let { return parseJson(it) }
        // Only a busy or temporarily failing server is worth one short pause and a retry;
        // a 404 or another permanent refusal will not change.
        if (!isRetryableLyricsPlusStatus(first.status)) return null
        try {
            Thread.sleep(700)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        val second = fetchText(url, UA, headers, LYRICS_PLUS_TIMEOUT_MS)
        return second.body?.let { parseJson(it) }
    }

    internal fun isRetryableLyricsPlusStatus(status: Int?): Boolean =
        status == null || status == 408 || status == 425 || status == 429 || status in 500..599

    /**
     * The source that answered, as the server names it. The winner is often `apple`, which only
     * says that the Apple pipeline won the race: when community data won inside it, the name is
     * in `selectedSongMetadata.source` (for one, `lrc.red`).
     */
    internal fun lyricsPlusAnswerSource(body: JSONObject): String {
        val timing = body.optJSONObject("processingTime") ?: return ""
        val selected = timing.optJSONObject("selectedSongMetadata")
        val fromSelected = selected?.optString("source", "").orEmpty().trim()
        return fromSelected.ifEmpty { timing.optString("winnerSource", "").trim() }
    }

    /** True when the answer is Apple Music's own catalog lyrics and nothing else. */
    internal fun isAppleCatalogAnswer(body: JSONObject): Boolean {
        val timing = body.optJSONObject("processingTime") ?: return false
        val selected = timing.optJSONObject("selectedSongMetadata")
        val source = selected?.optString("source", "").orEmpty().trim()
        if (source.isNotEmpty()) return isAppleSourceName(source)
        return timing.optString("winnerSource", "").trim().startsWith("apple", ignoreCase = true)
    }

    private fun isAppleSourceName(raw: String): Boolean {
        val normalized = raw.filter { it.isLetterOrDigit() }.lowercase()
        return normalized == "apple" || normalized == "applemusic"
    }

    /** Turns a LyricsPlus source id into the name shown in the menu row. */
    private fun lyricsPlusSourceLabel(raw: String?): String? {
        val id = raw?.trim()?.lowercase()
        if (id.isNullOrEmpty()) return null
        return when (id) {
            "qq" -> "QQ"
            "qaple" -> "Qaple"
            "spotify" -> "Spotify"
            "musixmatch" -> "Musixmatch"
            "deezer" -> "Deezer"
            "lrc.red" -> "lrc.red"
            "lyricsplus" -> "LyricsPlus"
            else -> raw?.trim()?.replaceFirstChar { it.uppercase() }
        }
    }

    private fun getJson(url: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): JSONObject? =
        getJson(UA, url, emptyMap(), timeoutMs)

    private fun getJson(
        userAgent: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): JSONObject? {
        val requestHeaders = if (headers.keys.any { it.equals("Accept", ignoreCase = true) }) {
            headers
        } else {
            headers + ("Accept" to "application/json")
        }
        val text = fetchText(url, userAgent, requestHeaders, timeoutMs).body ?: return null
        return parseJson(text)
    }

    private fun parseJson(text: String): JSONObject? = try {
        JSONObject(text.trim().removePrefix("\uFEFF").trim())
    } catch (_: Throwable) {
        null
    }

    /** Raw bytes of a URL, for a provider that answers with a compressed or binary file. */
    internal fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): ByteArray? = requestBytes(url, UA, headers, timeoutMs).body

    private data class HttpBytes(val body: ByteArray?, val status: Int?)

    /**
     * One GET request with the same timeouts for connecting and reading. The body is closed on
     * every path; error responses are drained so their connection is fully consumed.
     */
    private fun requestBytes(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        timeoutMs: Int
    ): HttpBytes {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
                headers.forEach { (name, value) -> setRequestProperty(name, value) }
            }
            val status = connection.responseCode
            val body = if (status in 200..299) {
                connection.inputStream.use { it.readBytes() }
            } else {
                try {
                    connection.errorStream?.use { stream ->
                        val buffer = ByteArray(4096)
                        while (stream.read(buffer) != -1) {
                            // Drain the error body so the connection is fully consumed.
                        }
                    }
                } catch (_: Throwable) {
                }
                null
            }
            HttpBytes(body, status)
        } catch (_: Throwable) {
            HttpBytes(null, null)
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private data class HttpText(val body: String?, val status: Int?)

    internal fun getText(
        url: String,
        userAgent: String = UA,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS
    ): String? = fetchText(url, userAgent, headers, timeoutMs).body

    private fun fetchText(
        url: String,
        userAgent: String,
        headers: Map<String, String>,
        timeoutMs: Int
    ): HttpText {
        val response = requestBytes(url, userAgent, headers, timeoutMs)
        return HttpText(response.body?.let { String(it, Charsets.UTF_8) }, response.status)
    }

    /**
     * A space is `%20`, never `+`, which some servers read as a plus sign. Kept internal so the
     * encoding rule can be covered by unit tests.
     */
    internal fun encodeQueryValue(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

    private fun enc(value: String): String = encodeQueryValue(value)

    private fun encSpace(value: String): String = enc(value)
}
