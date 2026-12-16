package org.francasio.sing.util

import java.lang.reflect.Method
import java.util.WeakHashMap

/**
 * Central registry for Apple Music host types and methods.
 *
 * All hook owners resolve the host classes they share through this object instead of searching
 * their own copies. Lookups are cached per host class loader (classes) or per host class
 * (methods), so repeated song updates, lyric loads and reinstall checks do not repeat reflection.
 *
 * Where a stable class name or signature exists it is preferred; the short name candidates are
 * retained only as a last resort for unchanged host builds whose class/method layout differs.
 */
object HostReflection {
    const val HOST_PACKAGE = "com.apple.android.music"

    private val NO_VALUE = Any()
    private val classCache = WeakHashMap<ClassLoader, MutableMap<String, Any>>()
    private val methodCache = WeakHashMap<Class<*>, MutableMap<String, Any>>()

    fun findClass(name: String, classLoader: ClassLoader): Class<*>? {
        synchronized(classCache) {
            val byName = classCache.getOrPut(classLoader) { HashMap() }
            if (byName.containsKey(name)) {
                val cached = byName[name]
                return if (cached === NO_VALUE) null else cached as? Class<*>
            }
            val resolved = ReflectionUtils.findClass(name, classLoader)
            byName[name] = resolved ?: NO_VALUE
            return resolved
        }
    }

    private fun cachedValue(owner: Class<*>, key: String, resolve: () -> Any?): Any? {
        synchronized(methodCache) {
            val byKey = methodCache.getOrPut(owner) { HashMap() }
            if (byKey.containsKey(key)) {
                val cached = byKey[key]
                return if (cached === NO_VALUE) null else cached
            }
            val resolved = resolve()
            byKey[key] = resolved ?: NO_VALUE
            return resolved
        }
    }

    private fun findMethodByParameterTypes(clazz: Class<*>, vararg paramTypes: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.parameterTypes.contentEquals(paramTypes)) {
                    method.isAccessible = true
                    return method
                }
            }
            current = current.superclass
        }
        return null
    }

    // --- Shared host classes -------------------------------------------------------------

    fun playerLyricsViewModel(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.player.viewmodel.PlayerLyricsViewModel", classLoader)

    fun playbackItem(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.model.PlaybackItem", classLoader)

    fun ttmlParserNative(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.ttml.javanative.TTMLParser\$TTMLParserNative", classLoader)

    fun songInfoPtr(classLoader: ClassLoader, anchor: Class<*>? = null): Class<*>? {
        return findClass("$HOST_PACKAGE.ttml.javanative.model.SongInfo\$SongInfoPtr", classLoader)
            ?: findClass("$HOST_PACKAGE.ttml.SongInfo\$SongInfoPtr", classLoader)
            ?: anchor?.let { ReflectionUtils.findReferencedType(it, "SongInfo\$SongInfoPtr") }
    }

    fun playerLyricsFragment(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.player.fragment.PlayerLyricsViewFragment", classLoader)

    fun vocalAttenuationControl(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.common.views.VocalAttenuationControl", classLoader)

    fun vocalAttenuationControlState(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.common.views.VocalAttenuationControl\$d", classLoader)

    fun baseContentItem(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.model.BaseContentItem", classLoader)

    fun localeUtil(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.playback.util.LocaleUtil", classLoader)

    fun extensionsKt(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.utils.ExtensionsKt", classLoader)

    fun mutableLiveData(classLoader: ClassLoader): Class<*>? =
        findClass("androidx.lifecycle.MutableLiveData", classLoader)

    fun appleMusicApplication(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.AppleMusicApplication", classLoader)

    fun actionSheetDialogFragment(classLoader: ClassLoader): Class<*>? =
        findClass("$HOST_PACKAGE.common.actionsheet.ActionSheetDialogFragment", classLoader)

    // --- Shared host methods -------------------------------------------------------------

    fun lyricsLoadMethod(viewModelClass: Class<*>, playbackItemClass: Class<*>): Method? =
        cachedValue(viewModelClass, "lyricsLoad:${playbackItemClass.name}") {
            ReflectionUtils.findMethodBySignature(viewModelClass, Void.TYPE, playbackItemClass)
        } as? Method

    fun lyricsParseMethod(parserClass: Class<*>, songInfoPtrClass: Class<*>): Method? =
        cachedValue(parserClass, "lyricsParse:${songInfoPtrClass.name}") {
            ReflectionUtils.findMethodBySignature(parserClass, songInfoPtrClass, String::class.java)
        } as? Method

    fun lyricsPublisherMethod(extensionsClass: Class<*>, liveDataClass: Class<*>): Method? =
        cachedValue(extensionsClass, "lyricsPublisher:${liveDataClass.name}") {
            ReflectionUtils.findMethodBySignature(
                extensionsClass,
                Void.TYPE,
                liveDataClass,
                Any::class.java
            ) ?: findMethodByParameterTypes(extensionsClass, liveDataClass, Any::class.java)
                ?: ReflectionUtils.findMethod(extensionsClass, "x", liveDataClass, Any::class.java)
        } as? Method

    /**
     * The fragment's `void(boolean)` song-eligibility updater (reveals/hides the Sing controls).
     * The fragment has many `void(boolean)` methods, so keep the known callbacks first and only
     * fall back to a signature scan when neither is present.
     */
    fun lyricsFragmentEligibilityMethod(fragmentClass: Class<*>): Method? =
        cachedValue(fragmentClass, "lyricsEligibility") {
            ReflectionUtils.findMethod(fragmentClass, "E2", java.lang.Boolean.TYPE)
                ?: ReflectionUtils.findMethod(fragmentClass, "D2", java.lang.Boolean.TYPE)
                ?: ReflectionUtils.findMethodBySignature(
                    fragmentClass,
                    Void.TYPE,
                    java.lang.Boolean.TYPE
                )
        } as? Method

    fun invokeLyricsFragmentEligibility(fragment: Any, eligible: Boolean): Method? {
        val method = lyricsFragmentEligibilityMethod(fragment.javaClass) ?: return null
        method.invoke(fragment, eligible)
        return method
    }

    /**
     * Every song-refresh method on the lyrics fragment (`void(SongInfoPtr)`), regardless of
     * obfuscated names. Used both to refresh the pitch/translate controls and to rebuild the
     * lyrics page after a third-party parse.
     */
    fun songInfoRefreshMethods(fragmentClass: Class<*>, songInfoPtrClass: Class<*>): List<Method> {
        val cached = cachedValue(fragmentClass, "songInfoRefresh:${songInfoPtrClass.name}") {
            ReflectionUtils.findMethodsBySignature(fragmentClass, Void.TYPE, songInfoPtrClass)
        }
        @Suppress("UNCHECKED_CAST")
        val methods = (cached as? List<Method>) ?: emptyList()
        return methods
    }

    fun systemLyricsLanguageMethod(localeUtilClass: Class<*>): Method? =
        cachedValue(localeUtilClass, "systemLyricsLanguage") {
            localeUtilClass.declaredMethods.firstOrNull {
                java.lang.reflect.Modifier.isStatic(it.modifiers) &&
                    it.returnType == String::class.java &&
                    it.parameterTypes.isEmpty() &&
                    it.name == "getSystemLyricsLanguage"
            }?.apply { isAccessible = true }
        } as? Method

    /** The player view model's lyrics LiveData, preferring its public getter. */
    fun lyricsResultLiveData(viewModel: Any): Any? = try {
        ReflectionUtils.callMethod(viewModel, "getLyricsResult")
            ?: ReflectionUtils.getObjectField(viewModel, "mLyricsResult")
    } catch (_: Throwable) {
        try {
            ReflectionUtils.getObjectField(viewModel, "mLyricsResult")
        } catch (_: Throwable) {
            null
        }
    }
}
