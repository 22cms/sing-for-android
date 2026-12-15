package org.francasio.sing.util

import java.io.File

/**
 * Single source of truth for model lookup directories/files so ModelLoader,
 * ModelDownloader and the provider scan the same paths in the same order.
 */
internal object ModelStoragePaths {
    private val MODEL_EXTENSIONS = listOf(".onnx", ".mnn", ".bin", ".vinet")

    private fun privateModelDirs(filesDir: File, cacheDir: File): List<File> = listOf(
        File(filesDir, "models"),
        File("/data/user/0/org.francasio.sing/files/models"),
        File("/data/data/org.francasio.sing/files/models"),
        cacheDir
    ).distinctBy { it.absolutePath }

    fun candidateModelFiles(
        filesDir: File,
        cacheDir: File,
        fileName: String,
        externalDirs: List<File> = emptyList()
    ): List<File> {
        val candidates = mutableListOf(
            File(File(filesDir, "models"), fileName),
            File("/data/user/0/org.francasio.sing/files/models", fileName),
            File("/data/data/org.francasio.sing/files/models", fileName),
            File(cacheDir, fileName)
        )
        externalDirs.forEach { candidates.add(File(it, fileName)) }
        return candidates.distinctBy { it.absolutePath }
    }

    fun modelScanDirs(
        filesDir: File,
        cacheDir: File,
        externalDirs: List<File> = emptyList()
    ): List<File> = (privateModelDirs(filesDir, cacheDir) + externalDirs)
        .distinctBy { it.absolutePath }

    fun isSupportedModelArtifact(file: File, minBytes: Long = 1024L * 1024L): Boolean {
        if (!file.isFile || !file.canRead()) return false
        if (file.length() < minBytes) return false
        val name = file.name.lowercase()
        return MODEL_EXTENSIONS.any { name.endsWith(it) }
    }
}
