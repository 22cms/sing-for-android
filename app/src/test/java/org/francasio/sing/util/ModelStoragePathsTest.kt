package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelStoragePathsTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun candidateFilesKeepExpectedOrderAndDeduplicateExternalDirectories() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val external = tempFolder.newFolder("sdcard")
        val duplicateExternal = File(filesDir, "models")

        val candidates = ModelStoragePaths.candidateModelFiles(
            filesDir,
            cacheDir,
            "test.onnx",
            listOf(external, duplicateExternal)
        )

        val expected = listOf(
            File(File(filesDir, "models"), "test.onnx").absolutePath,
            File("/data/user/0/org.francasio.sing/files/models", "test.onnx").absolutePath,
            File("/data/data/org.francasio.sing/files/models", "test.onnx").absolutePath,
            File(cacheDir, "test.onnx").absolutePath,
            File(external, "test.onnx").absolutePath
        )
        assertEquals(expected, candidates.map { it.absolutePath })
    }

    @Test
    fun scanDirectoriesIncludeCacheAndExternalDirs() {
        val filesDir = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val external = tempFolder.newFolder("sdcard")
        val dirs = ModelStoragePaths.modelScanDirs(filesDir, cacheDir, listOf(external, cacheDir))
        val paths = dirs.map { it.absolutePath }
        assertTrue(File(filesDir, "models").absolutePath in paths)
        assertTrue(cacheDir.absolutePath in paths)
        assertTrue(external.absolutePath in paths)
        assertEquals(paths.size, paths.toSet().size)
    }

    @Test
    fun modelArtifactChecksExtensionReadabilityAndMinimumSize() {
        val dir = tempFolder.newFolder("models")
        val valid = File(dir, "model.ONNX").apply { writeBytes(ByteArray(8)) }
        val text = File(dir, "notes.txt").apply { writeBytes(ByteArray(8)) }
        val small = File(dir, "small.vinet").apply { writeBytes(ByteArray(3)) }
        assertTrue(ModelStoragePaths.isSupportedModelArtifact(valid, minBytes = 4L))
        assertFalse(ModelStoragePaths.isSupportedModelArtifact(text, minBytes = 4L))
        assertFalse(ModelStoragePaths.isSupportedModelArtifact(small, minBytes = 4L))
        assertFalse(ModelStoragePaths.isSupportedModelArtifact(File(dir, "missing.onnx"), minBytes = 4L))
    }
}
