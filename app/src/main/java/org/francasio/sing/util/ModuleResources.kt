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
 * module uses. The result is kept: one AssetManager serves every lookup.
 */
object ModuleResources {
    @Volatile
    private var cache: Resources? = null

    fun get(context: Context): Resources? {
        val cached = cache
        if (cached != null) return cached
        val path = SingXposedEntry.resolvedModulePath
        if (path.isNullOrEmpty()) return null
        val created = try {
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
        cache = created
        return created
    }
}
