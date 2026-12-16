package org.francasio.sing.util

import android.content.res.Resources

/**
 * Cached lookups of Apple Music resource identifiers by name.
 *
 * Resource ids can change between host versions, so they must be resolved by name at runtime;
 * the resolved numeric id is stable for the lifetime of the process. Caching it here avoids
 * repeated `getIdentifier` calls from multiple hook owners on every song/layout update.
 */
object HostResources {
    private val idCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun id(resources: Resources, name: String, type: String = "id"): Int {
        val key = "$type/$name"
        idCache[key]?.let { return it }
        val resolved = try {
            resources.getIdentifier(name, type, HostReflection.HOST_PACKAGE)
        } catch (_: Throwable) {
            0
        }
        if (resolved != 0) idCache[key] = resolved
        return resolved
    }

    fun clearForTests() {
        idCache.clear()
    }
}
