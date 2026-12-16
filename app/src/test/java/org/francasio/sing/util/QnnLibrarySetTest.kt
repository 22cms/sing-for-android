package org.francasio.sing.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class QnnLibrarySetTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val coreLibs = listOf("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpPrepare.so")

    private fun writeFakeElf(file: File) {
        val header = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
        file.writeBytes(header + ByteArray(4096))
    }

    private fun createBaseSet(dir: File, plugin: Boolean = true) {
        coreLibs.forEach { writeFakeElf(File(dir, it)) }
        if (plugin) writeFakeElf(File(dir, NativeLibDownloader.QNN_PLUGIN_LIB))
    }

    @Test
    fun requiresCoreAndPluginLibsButNotPlatformVendorLibs() {
        val dir = tempFolder.newFolder("qnn")
        createBaseSet(dir)
        // Vendor DSP libs come from the platform/APK, not the QNN AAR cache.
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = false))

        val prepare = File(dir, "libQnnHtpPrepare.so")
        val prepareBytes = prepare.readBytes()
        prepare.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        prepare.writeBytes(prepareBytes)
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))

        val cdsprpc = File(dir, "libcdsprpc.so")
        writeFakeElf(cdsprpc)
        cdsprpc.delete()
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))

        val plugin = File(dir, NativeLibDownloader.QNN_PLUGIN_LIB)
        plugin.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = false))
        writeFakeElf(plugin)
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
    }

    @Test
    fun rejectsNonElfCachedLibraries() {
        val dir = tempFolder.newFolder("qnn-invalid")
        createBaseSet(dir)
        File(dir, "libQnnHtp.so").writeBytes(ByteArray(8192))
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        writeFakeElf(File(dir, "libQnnHtp.so"))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
    }

    @Test
    fun validatesSkeletonAndAllSkeletonsModes() {
        val dir = tempFolder.newFolder("qnn-skel")
        createBaseSet(dir)
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))
        writeFakeElf(File(dir, "libQnnHtpV73Stub.so"))
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))
        writeFakeElf(File(dir, "libQnnHtpV73Skel.so"))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))

        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
        val stub = File(dir, "libQnnHtpV73Stub.so")
        val skel = File(dir, "libQnnHtpV73Skel.so")
        stub.delete()
        skel.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
        writeFakeElf(File(dir, "libQnnHtpV68Stub.so"))
        writeFakeElf(File(dir, "libQnnHtpV68Skel.so"))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
    }
}
