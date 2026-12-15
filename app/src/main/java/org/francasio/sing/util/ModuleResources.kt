package org.francasio.sing.util

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.content.res.Resources
import android.graphics.drawable.Drawable
import androidx.core.content.res.ResourcesCompat
import org.francasio.sing.SingXposedEntry
import java.io.File

/**
 * The module's own resources, loaded inside Apple Music's process.
 *
 * The module runs in its own APK, so its strings and vectors are not part of the host app.
 * They are read from [SingXposedEntry.resolvedModulePath], the same path the rest of the
 * module uses. Every table is validated with a known module string before use, with the
 * installed module package as a fallback when the resolved path points at the host APK.
 *
 * Callers that do not need a compiled `R.*` id should look resources up by name; that keeps
 * working even when the loaded module APK's resource table differs from the embedded ids.
 */
object ModuleResources {
    const val MODULE_PACKAGE = "org.francasio.sing"
    private const val MARKER = "title_model_selection"

    private data class Cached(
        val key: String,
        val resources: Resources
    )

    @Volatile
    private var cached: Cached? = null

    @Synchronized
    fun get(context: Context, preferredApkPath: String? = null): Resources? {
        val explicitPaths = mutableListOf<String>()
        addCanonicalPath(explicitPaths, preferredApkPath)
        addCanonicalPath(explicitPaths, SingXposedEntry.resolvedModulePath)

        val cacheKey = buildString {
            for (path in explicitPaths) {
                appendSourceKey(path)
            }
            append("pkg:")
            append(MODULE_PACKAGE)
        }
        val entry = cached
        if (entry != null && entry.key == cacheKey) {
            if (hasModuleStrings(entry.resources)) return entry.resources
            cached = null
        }

        for (path in explicitPaths) {
            val resources = loadFromApk(context, path) ?: continue
            if (hasModuleStrings(resources)) {
                cached = Cached(cacheKey, resources)
                return resources
            }
        }

        try {
            val installed = context
                .createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
                .resources
            if (hasModuleStrings(installed)) {
                cached = Cached(cacheKey, installed)
                return installed
            }
        } catch (_: Throwable) {
        }

        val installedCanonical = runCatching {
            context.packageManager.getApplicationInfo(MODULE_PACKAGE, 0).sourceDir
        }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?.let { canonicalPath(it) }
        if (installedCanonical != null && installedCanonical !in explicitPaths) {
            val resources = loadFromApk(context, installedCanonical)
            if (resources != null && hasModuleStrings(resources)) {
                cached = Cached(cacheKey, resources)
                return resources
            }
        }

        return null
    }

    /** Resolves a module string by name, ignoring compiled `R.string` ids. */
    fun getString(context: Context, name: String, fallback: String? = null): String? {
        val resources = get(context) ?: return fallback
        return getString(resources, name) ?: fallback
    }

    fun getString(resources: Resources, name: String): String? = runCatching {
        val id = getIdentifier(resources, name, "string")
        if (id == 0) null else resources.getString(id)
    }.getOrNull()

    fun getDrawable(context: Context, name: String, theme: Resources.Theme? = context.theme): Drawable? {
        val resources = get(context) ?: return null
        val id = getIdentifier(resources, name, "drawable")
        if (id == 0) return null
        return runCatching { ResourcesCompat.getDrawable(resources, id, theme) }.getOrNull()
    }

    fun getIdentifier(context: Context, name: String, type: String): Int {
        val resources = get(context) ?: return 0
        return getIdentifier(resources, name, type)
    }

    fun getIdentifier(resources: Resources, name: String, type: String): Int =
        runCatching { resources.getIdentifier(name, type, MODULE_PACKAGE) }.getOrDefault(0)

    private fun addCanonicalPath(out: MutableList<String>, path: String?) {
        if (path.isNullOrEmpty()) return
        val canonical = canonicalPath(path) ?: return
        if (canonical !in out) out.add(canonical)
    }

    private fun canonicalPath(path: String): String? = runCatching {
        val file = File(path)
        if (!file.isFile) return@runCatching null
        file.canonicalPath
    }.getOrNull()

    private fun StringBuilder.appendSourceKey(path: String) {
        val file = File(path)
        append("apk:")
        append(path)
        append(':')
        append(file.lastModified())
        append(':')
        append(file.length())
        append('\n')
    }

    private fun loadFromApk(context: Context, path: String): Resources? = try {
        val assets = AssetManager::class.java.getDeclaredConstructor()
            .newInstance() as AssetManager
        val addAssetPath = assets.javaClass.getMethod("addAssetPath", String::class.java)
        val cookie = addAssetPath.invoke(assets, path) as? Int ?: 0
        if (cookie == 0) {
            null
        } else {
            Resources(
                assets,
                context.resources.displayMetrics,
                context.resources.configuration
            )
        }
    } catch (_: Throwable) {
        null
    }

    private fun hasModuleStrings(resources: Resources): Boolean =
        getIdentifier(resources, MARKER, "string") != 0
}

/** Context wrapper that serves the module's resources while keeping the host base context. */
internal class ModuleResourceContext(
    base: Context,
    private val moduleResources: Resources
) : ContextWrapper(base) {
    override fun getResources(): Resources = moduleResources
}
