package org.francasio.sing.util

import android.content.Context
import android.content.res.AssetManager
import android.content.res.Resources
import org.francasio.sing.SingXposedEntry

/**
 * The module's own resources, loaded inside Apple Music's process.
 *
 * The module runs in its own APK, so its strings and vectors are not part of the host app.
 * They are read from [SingXposedEntry.resolvedModulePath], the same path the rest of the
 * module uses. Every table is validated with a known module string before use, with the
 * installed module package as a fallback when the resolved path points at the host APK.
 */
object ModuleResources {
    private const val MODULE_PACKAGE = "org.francasio.sing"
    private const val MARKER = "title_model_selection"

    @Volatile
    private var cache: Resources? = null

    @Volatile
    private var cachePath: String? = null

    @Synchronized
    fun get(context: Context): Resources? {
        val path = SingXposedEntry.resolvedModulePath
        val cached = cache
        if (cached != null && cachePath == path) return cached

        if (!path.isNullOrEmpty()) {
            val created = loadFromApk(context, path)
            if (created != null && hasModuleStrings(created)) {
                cache = created
                cachePath = path
                return created
            }
        }

        try {
            val installed = context
                .createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY)
                .resources
            if (hasModuleStrings(installed)) {
                cache = installed
                cachePath = path
                return installed
            }
        } catch (_: Throwable) {
        }

        return null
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
        runCatching {
            resources.getIdentifier(MARKER, "string", MODULE_PACKAGE) != 0
        }.getOrDefault(false)
}
