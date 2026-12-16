package org.francasio.sing.util

import android.os.Handler
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Reads a track's real audio language from Apple Music's own catalog metadata (`audioLocale`).
 *
 * Apple's TTML lyrics language can disagree with the language sung in the audio (for example
 * an Italian song whose lyrics document is tagged `en`), so the player's translation button
 * must be decided from the catalog metadata. The metadata is fetched through the host app's
 * authenticated MediaApi token/storefront, never from bundled credentials.
 */
internal class TrackLanguageResolver(
    private val mainHandler: Handler,
    private val logInfo: (String) -> Unit,
    private val logError: (String, Throwable?) -> Unit,
    /** Invoked on the main thread when a track's metadata language becomes available. */
    private val onResolved: (String, String) -> Unit = { _, _ -> }
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AppleSing_TrackLang").apply { isDaemon = true }
    }
    private val lock = Any()

    private val cache = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > CACHE_LIMIT
    }
    private val negativeCache = object : LinkedHashMap<String, Long>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > CACHE_LIMIT
    }
    private val inFlight = HashSet<String>()

    /**
     * Returns the cached language for [songId], or starts one background lookup and returns
     * null. Callers fall back to the lyrics language until the lookup completes.
     */
    fun cachedOrRequest(classLoader: ClassLoader?, songId: String?): String? {
        val id = songId?.trim().orEmpty()
        if (id.isEmpty()) return null
        val loader: ClassLoader = classLoader
            ?: return synchronized(lock) { cache[id] }
        synchronized(lock) {
            cache[id]?.let { return it }
            val retryAt = negativeCache[id]
            if (retryAt != null) {
                if (retryAt > System.currentTimeMillis()) return null
                negativeCache.remove(id)
            }
            if (!inFlight.add(id)) return null
        }
        try {
            executor.execute {
                val resolved = try {
                    fetchFromAppleCatalog(loader, id)
                } catch (t: Throwable) {
                    logError("Track language lookup failed for $id", t)
                    null
                }
                synchronized(lock) {
                    inFlight.remove(id)
                    if (resolved != null) {
                        cache[id] = resolved
                        negativeCache.remove(id)
                    } else {
                        negativeCache[id] = System.currentTimeMillis() + NEGATIVE_CACHE_TTL_MS
                    }
                }
                if (resolved != null) {
                    logInfo("Track language for $id: $resolved")
                    mainHandler.post { onResolved(id, resolved) }
                }
            }
        } catch (t: Throwable) {
            synchronized(lock) { inFlight.remove(id) }
            logError("Could not schedule track language lookup for $id", t)
        }
        return null
    }

    private fun fetchFromAppleCatalog(classLoader: ClassLoader, songId: String): String? {
        val holderClass = ReflectionUtils.findClass(HOLDER_CLASS, classLoader) ?: return null
        val repository = ReflectionUtils.findField(holderClass, "instance")?.get(null) ?: return null
        val mediaApi = ReflectionUtils.findField(repository.javaClass, "mediaApi")?.get(repository)
            ?: return null
        val continuationClass = ReflectionUtils.findClass(CONTINUATION_CLASS, classLoader) ?: return null
        val apiClass = mediaApi.javaClass

        val token = invokeSuspendString(mediaApi, apiClass, "w0", continuationClass)
            ?.trim()
            ?.takeIf { it.startsWith("Bearer ") }
            ?: return null
        val storefront = invokeSuspendString(mediaApi, apiClass, "e0", continuationClass)
            ?.trim()
            ?.lowercase(Locale.ROOT)
            ?.takeIf { STOREFRONT_REGEX.matches(it) }
            ?: Locale.getDefault().country.trim().lowercase(Locale.ROOT)
                .takeIf { STOREFRONT_REGEX.matches(it) }
            ?: "us"
        val userAgent = invokeNoArg(mediaApi, apiClass, "E0") as? String
        val dsid = invokeNoArg(mediaApi, apiClass, "v0")
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() && it != "0" }

        val body = httpGet(
            url = "$CATALOG_BASE/v1/catalog/$storefront/songs/$songId",
            token = token,
            userAgent = userAgent,
            dsid = dsid
        )
        return parseAudioLocale(body)
    }

    private fun invokeSuspendString(
        target: Any,
        targetClass: Class<*>,
        methodName: String,
        continuationClass: Class<*>
    ): String? {
        val method = ReflectionUtils.findMethod(targetClass, methodName, continuationClass)
            ?: return null
        if (Modifier.isStatic(method.modifiers)) return null

        val result = HostContinuationResult()
        val proxyLoader = continuationClass.classLoader ?: targetClass.classLoader
            ?: javaClass.classLoader
        val continuation = Proxy.newProxyInstance(
            proxyLoader,
            arrayOf(continuationClass),
            InvocationHandler { proxy, called, args ->
                when (called.name) {
                    "getContext" -> null
                    "resumeWith" -> {
                        result.resume(args?.firstOrNull())
                        null
                    }
                    "toString" -> "SingTrackLanguageContinuation"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> null
                }
            }
        )
        val returned = method.invoke(target, continuation)
        val value = when {
            returned is String -> returned
            returned == null -> return null
            else -> result.await(HOST_CALL_TIMEOUT_MS)
        }
        return value as? String
    }

    private fun invokeNoArg(target: Any, targetClass: Class<*>, methodName: String): Any? =
        try {
            ReflectionUtils.findMethod(targetClass, methodName)?.invoke(target)
        } catch (_: Throwable) {
            null
        }

    private fun httpGet(url: String, token: String, userAgent: String?, dsid: String?): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = HTTP_TIMEOUT_MS
        connection.readTimeout = HTTP_TIMEOUT_MS
        connection.setRequestProperty("Authorization", token)
        connection.setRequestProperty("Accept", "application/json")
        if (!userAgent.isNullOrBlank()) connection.setRequestProperty("User-Agent", userAgent)
        if (!dsid.isNullOrBlank()) connection.setRequestProperty("X-Dsid", dsid)
        return try {
            val status = connection.responseCode
            if (status !in 200..299) {
                logInfo("Track language catalog request returned HTTP $status")
                null
            } else {
                connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        } finally {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }
    }

    private class HostContinuationResult {
        private val latch = CountDownLatch(1)
        @Volatile private var value: Any? = null

        fun resume(result: Any?) {
            value = result
            latch.countDown()
        }

        fun await(timeoutMs: Long): Any? =
            if (latch.await(timeoutMs, TimeUnit.MILLISECONDS)) value else null
    }

    internal companion object {
        private const val HOLDER_CLASS =
            "com.apple.android.music.mediaapi.repository.MediaApiRepositoryHolder"
        private const val CONTINUATION_CLASS = "kotlin.coroutines.Continuation"
        private const val CATALOG_BASE = "https://amp-api.music.apple.com"
        private const val CACHE_LIMIT = 128
        private const val NEGATIVE_CACHE_TTL_MS = 60_000L
        private const val HTTP_TIMEOUT_MS = 5_000
        private const val HOST_CALL_TIMEOUT_MS = 5_000L
        private val STOREFRONT_REGEX = Regex("^[a-z]{2}(?:[-_][a-z]{2})?$")

        /** Normalizes `it-IT` / `en_US` / `und` to a base language code, or null. */
        internal fun normalizeLanguage(value: String?): String? {
            val base = value?.trim()
                ?.replace('_', '-')
                ?.substringBefore('-')
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?: return null
            if (base.length !in 2..3) return null
            if (base == "und" || base == "null" || base.any { it !in 'a'..'z' }) return null
            return base
        }

        /** Parses Apple's catalog `audioLocale` attribute from a songs response. */
        internal fun parseAudioLocale(json: String?): String? {
            if (json.isNullOrBlank()) return null
            return try {
                val data = JSONObject(json).optJSONArray("data") ?: return null
                for (index in 0 until data.length()) {
                    val attributes = data.optJSONObject(index)?.optJSONObject("attributes")
                        ?: continue
                    if (attributes.isNull("audioLocale")) continue
                    normalizeLanguage(attributes.optString("audioLocale"))?.let { return it }
                }
                null
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * Decides whether the player should offer translation. Catalog metadata is
         * authoritative when present; the parser/TTML language is only the fallback.
         */
        internal fun shouldOfferTranslation(
            trackLanguage: String?,
            parserLanguage: String?,
            ttmlLanguage: String?,
            targetLanguage: String,
            hasTranslation: Boolean
        ): Boolean {
            if (hasTranslation) return false
            val target = normalizeLanguage(targetLanguage) ?: return false
            val track = normalizeLanguage(trackLanguage)
            if (track != null) return track != target
            return normalizeLanguage(parserLanguage) != target &&
                normalizeLanguage(ttmlLanguage) != target
        }
    }
}
