package org.francasio.sing.util

import android.os.Handler
import org.json.JSONObject
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.WildcardType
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
     * null. The translate button stays hidden until the metadata is resolved.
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
        val repository = findRepository(holderClass) ?: return null
        val mediaApi = ReflectionUtils.findMethod(repository.javaClass, "getMediaApi")
            ?.invoke(repository)
            ?: return null
        val continuationClass = ReflectionUtils.findClass(CONTINUATION_CLASS, classLoader) ?: return null

        val auth = findMediaApiAuth(mediaApi, continuationClass) ?: return null
        val storefront = auth.storefront
            ?: Locale.getDefault().country.trim().lowercase(Locale.ROOT)
                .takeIf { STOREFRONT_REGEX.matches(it) }
            ?: "us"
        val body = httpGet(
            url = "$CATALOG_BASE/v1/catalog/$storefront/songs/$songId",
            token = auth.token,
            userAgent = DEFAULT_USER_AGENT
        )
        return parseAudioLocale(body)
    }

    /**
     * Finds the host's authenticated MediaApi repository without depending on its obfuscated
     * implementation class or field names.
     */
    private fun findRepository(holderClass: Class<*>): Any? {
        for (field in holderClass.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (field.type.name != REPOSITORY_CLASS) continue
            try {
                field.isAccessible = true
                field.get(null)?.let { return it }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private data class MediaApiAuth(val token: String, val storefront: String?)

    /**
     * Reads the bearer token and storefront from the host MediaApi implementation by method
     * signature/result instead of R8-renamed method names. On this app version the two
     * single-argument suspend methods that return `String` are the token and storefront lookups.
     */
    private fun findMediaApiAuth(mediaApi: Any, continuationClass: Class<*>): MediaApiAuth? {
        var token: String? = null
        var storefront: String? = null
        for (method in mediaApi.javaClass.declaredMethods) {
            if (!isContinuationStringMethod(method, continuationClass)) continue
            val value = invokeSuspendString(mediaApi, method, continuationClass)?.trim() ?: continue
            if (token == null && value.startsWith("Bearer ")) {
                token = value
            } else if (storefront == null) {
                val normalized = value.lowercase(Locale.ROOT)
                if (STOREFRONT_REGEX.matches(normalized)) storefront = normalized
            }
            if (token != null && storefront != null) break
        }
        val resolvedToken = token ?: return null
        return MediaApiAuth(resolvedToken, storefront)
    }

    private fun invokeSuspendString(
        target: Any,
        method: Method,
        continuationClass: Class<*>
    ): String? {
        method.isAccessible = true
        val result = HostContinuationResult()
        val proxyLoader = continuationClass.classLoader ?: target.javaClass.classLoader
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

    private fun httpGet(url: String, token: String, userAgent: String): String? {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "GET"
        connection.connectTimeout = HTTP_TIMEOUT_MS
        connection.readTimeout = HTTP_TIMEOUT_MS
        connection.setRequestProperty("Authorization", token)
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", userAgent)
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
        private const val REPOSITORY_CLASS =
            "com.apple.android.music.mediaapi.repository.MediaApiRepository"
        private const val CONTINUATION_CLASS = "kotlin.coroutines.Continuation"
        private const val CATALOG_BASE = "https://amp-api.music.apple.com"
        private const val DEFAULT_USER_AGENT = "AppleMusic Android"
        private const val CACHE_LIMIT = 128
        private const val NEGATIVE_CACHE_TTL_MS = 60_000L
        private const val HTTP_TIMEOUT_MS = 5_000
        private const val HOST_CALL_TIMEOUT_MS = 5_000L
        private val STOREFRONT_REGEX = Regex("^[a-z]{2}(?:[-_][a-z]{2})?$")

        /**
         * True for a Kotlin suspend method returning `String`: its only parameter is
         * `Continuation<? super String>` and its JVM return type is `Object`. Kotlin compiles
         * `in String` to a `? super String` wildcard whose bound is the lower bound, not the
         * upper bound.
         */
        internal fun isContinuationStringMethod(
            method: Method,
            continuationClass: Class<*> = Class.forName(CONTINUATION_CLASS)
        ): Boolean {
            if (Modifier.isStatic(method.modifiers)) return false
            if (method.parameterCount != 1) return false
            if (method.parameterTypes[0].name != continuationClass.name) return false
            if (method.returnType != Any::class.java) return false
            return try {
                val parameter = method.genericParameterTypes.firstOrNull() as? ParameterizedType
                    ?: return false
                val argument = parameter.actualTypeArguments.firstOrNull() ?: return false
                when (argument) {
                    is WildcardType ->
                        argument.lowerBounds.any { it == String::class.java } ||
                            argument.upperBounds.any { it == String::class.java }
                    else -> argument == String::class.java
                }
            } catch (_: Throwable) {
                false
            }
        }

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
         * Decides whether the player should offer translation. The button stays hidden until
         * catalog metadata confirms the track is in a different language from the target.
         */
        internal fun shouldOfferTranslation(
            trackLanguage: String?,
            targetLanguage: String,
            hasTranslation: Boolean
        ): Boolean {
            if (hasTranslation) return false
            val target = normalizeLanguage(targetLanguage) ?: return false
            val track = normalizeLanguage(trackLanguage) ?: return false
            return track != target
        }
    }
}
