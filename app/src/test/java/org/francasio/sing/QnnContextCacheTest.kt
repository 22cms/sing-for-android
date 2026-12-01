package org.francasio.sing

import org.francasio.sing.audio.backend.MnnCachePaths
import org.francasio.sing.audio.backend.OnnxBackendFactory
import org.francasio.sing.audio.backend.QnnPlacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class QnnContextCacheTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun cacheKeyChangesWhenInputsChange() {
        val cacheRoot = tempFolder.newFolder("cache")
        val model = tempFolder.newFile("mdx.onnx").apply { writeBytes(ByteArray(16)) }
        val backend = tempFolder.newFile("libQnnHtp.so").apply { writeBytes(ByteArray(8)) }

        val base = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx/fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = false,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp1"
        )
        val same = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx/fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = false,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp1"
        )
        assertEquals(base.ctxFile, same.ctxFile)
        assertFalse(base.ctxFile.name.contains("/"))

        val differentRuntime = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx/fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = false,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.30.0_qnn2.52.0",
            buildFingerprint = "fp1"
        )
        val differentFingerprint = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx/fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = false,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp2"
        )
        val differentMode = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx/fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = true,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp1"
        )
        assertNotEquals(base.ctxFile, differentRuntime.ctxFile)
        assertNotEquals(base.ctxFile, differentFingerprint.ctxFile)
        assertNotEquals(base.ctxFile, differentMode.ctxFile)
    }

    @Test
    fun commitPersistsContextAndCleansStaleEntries() {
        val cacheRoot = tempFolder.newFolder("cache")
        val model = tempFolder.newFile("mdx.onnx").apply { writeBytes(ByteArray(16)) }
        val backend = tempFolder.newFile("libQnnHtp.so").apply { writeBytes(ByteArray(8)) }

        val oldFiles = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx_fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = true,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.28.0_qnn2.50.0",
            buildFingerprint = "fp1"
        )
        oldFiles.cacheDir.mkdirs()
        oldFiles.ctxFile.writeBytes(byteArrayOf(1, 2, 3))
        oldFiles.placementFile.writeText("QNN_ONLY")

        val newFiles = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx_fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = true,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp1"
        )
        newFiles.tmpCtxFile.writeBytes(byteArrayOf(4, 5, 6, 7))

        assertTrue(OnnxBackendFactory.commitQnnContextCache(newFiles, QnnPlacement.Kind.CPU_IO))
        assertTrue(newFiles.ctxFile.exists())
        assertFalse(newFiles.tmpCtxFile.exists())
        assertFalse(oldFiles.ctxFile.exists())
        assertFalse(oldFiles.placementFile.exists())
        assertEquals(QnnPlacement.Kind.CPU_IO, OnnxBackendFactory.readCachedPlacement(newFiles.placementFile))
    }

    @Test
    fun commitRejectsMissingOrEmptyTempFileAndReadPlacementHandlesInvalid() {
        val cacheRoot = tempFolder.newFolder("cache")
        val model = tempFolder.newFile("mdx.onnx").apply { writeBytes(ByteArray(16)) }
        val backend = tempFolder.newFile("libQnnHtp.so").apply { writeBytes(ByteArray(8)) }
        val files = OnnxBackendFactory.buildQnnContextCacheFiles(
            cacheRoot = cacheRoot,
            modelPath = model.absolutePath,
            modelId = "mdx_fp16",
            qnnBackendPath = backend.absolutePath,
            allowCpuFallback = false,
            timeFrames = 256L,
            runtimeVersionKey = "ort1.29.0_qnn2.51.0",
            buildFingerprint = "fp1"
        )

        assertFalse(OnnxBackendFactory.commitQnnContextCache(files, null))
        files.cacheDir.mkdirs()
        files.tmpCtxFile.writeBytes(ByteArray(0))
        assertFalse(OnnxBackendFactory.commitQnnContextCache(files, null))

        val badPlacement = File(cacheRoot, "bad.placement").apply { writeText("NOT_A_KIND") }
        assertEquals(QnnPlacement.Kind.UNVERIFIED, OnnxBackendFactory.readCachedPlacement(badPlacement))
        assertEquals(QnnPlacement.Kind.UNVERIFIED, OnnxBackendFactory.readCachedPlacement(File(cacheRoot, "missing.placement")))
    }

    @Test
    fun mnnCachePrefixInvalidatesAndCleansStaleEntries() {
        val cacheDir = tempFolder.newFolder("models")
        val model = File(cacheDir, "mdx.mnn").apply { writeBytes(ByteArray(32)) }

        val prefix1 = MnnCachePaths.buildPrefix(
            modelFile = model,
            modelId = "mdx_mnn",
            lowPrecision = true,
            buildFingerprint = "fp1"
        )
        val staleFile = File("${prefix1}_opencl.mnnc").apply { writeBytes(byteArrayOf(1, 2, 3)) }

        val prefix2 = MnnCachePaths.buildPrefix(
            modelFile = model,
            modelId = "mdx_mnn",
            lowPrecision = false,
            buildFingerprint = "fp1"
        )
        assertNotEquals(prefix1, prefix2)
        assertFalse(staleFile.exists())
        assertTrue(File(cacheDir, "mnn_cache").isDirectory)
    }
}
