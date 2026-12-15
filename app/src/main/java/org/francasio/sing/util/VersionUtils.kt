package org.francasio.sing.util

/** Shared strict stable-version comparison for model requirements and app updates. */
internal object VersionUtils {
    private val stablePattern = Regex("^v?(\\d+(?:\\.\\d+)*)$", RegexOption.IGNORE_CASE)

    fun normalizeStable(value: String): String? =
        stablePattern.matchEntire(value.trim())?.groupValues?.get(1)

    fun parseStable(value: String): List<Long>? =
        normalizeStable(value)?.split('.')?.map { it.toLongOrNull() ?: return null }

    fun compareParts(a: List<Long>, b: List<Long>): Int {
        val length = maxOf(a.size, b.size)
        for (index in 0 until length) {
            val comparison = a.getOrElse(index) { 0L }.compareTo(b.getOrElse(index) { 0L })
            if (comparison != 0) return comparison
        }
        return 0
    }

    fun compareVersions(left: String, right: String): Int =
        compareParts(parseStable(left) ?: emptyList(), parseStable(right) ?: emptyList())

    fun isAtLeast(current: String, required: String): Boolean {
        if (required.isBlank()) return true
        val req = parseStable(required) ?: return false
        val cur = parseStable(current) ?: return false
        return compareParts(cur, req) >= 0
    }
}
