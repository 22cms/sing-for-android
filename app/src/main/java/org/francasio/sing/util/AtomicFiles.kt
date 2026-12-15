package org.francasio.sing.util

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Small helpers for download/extraction files that must not be observed half-written. */
internal object AtomicFiles {
    fun tempFile(directory: File, prefix: String, suffix: String = ".tmp"): File {
        directory.mkdirs()
        return File.createTempFile(prefix, suffix, directory)
    }

    /**
     * Moves [source] over [target] atomically when the filesystem supports it,
     * falling back to a non-atomic replace on older/odd storage. Any stale target
     * is replaced, never left truncated, and [source] is removed on success.
     */
    fun replace(source: File, target: File): Boolean {
        if (!source.exists()) return false
        val parent = target.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        return try {
            try {
                Files.move(
                    source.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Throwable) {
            // Last-resort fallback for storage providers that reject java.nio moves.
            try {
                if (target.exists()) target.delete()
                source.renameTo(target)
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun deleteRecursively(file: File) {
        try {
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursively(it) }
            }
            file.delete()
        } catch (_: Throwable) {
        }
    }
}
