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
    private val vendorLibs = listOf(
        "libc++.so", "ld-android.so", "libbase.so", "libdmabufheap.so", "libcutils.so",
        "libvndksupport.so", "libutils.so", "libhardware.so", "libhidlbase.so", "libvmmem.so",
        "vendor.qti.hardware.dsp@1.0.so", "libcdsprpc.so"
    )

    private fun createBaseSet(dir: File, plugin: Boolean = true, includeDl: Boolean = true) {
        (coreLibs + vendorLibs).forEach { File(dir, it).writeBytes(byteArrayOf(1)) }
        if (includeDl) File(dir, "libdl_android.so").writeBytes(byteArrayOf(1))
        if (plugin) File(dir, NativeLibDownloader.QNN_PLUGIN_LIB).writeBytes(byteArrayOf(1))
    }

    @Test
    fun requiresAllCoreVendorDlAndPluginLibs() {
        val dir = tempFolder.newFolder("qnn")
        createBaseSet(dir)
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = false))

        val prepare = File(dir, "libQnnHtpPrepare.so")
        val prepareBytes = prepare.readBytes()
        prepare.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        prepare.writeBytes(prepareBytes)
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))

        val cdsprpc = File(dir, "libcdsprpc.so")
        val cdsprpcBytes = cdsprpc.readBytes()
        cdsprpc.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        cdsprpc.writeBytes(cdsprpcBytes)

        val plugin = File(dir, NativeLibDownloader.QNN_PLUGIN_LIB)
        plugin.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = false))
        plugin.writeBytes(byteArrayOf(1))

        val dl = File(dir, "libdl_android.so")
        dl.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
        File(dir, "libdl_android_stub.so").writeBytes(byteArrayOf(1))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, false, requirePlugin = true))
    }

    @Test
    fun validatesSkeletonAndAllSkeletonsModes() {
        val dir = tempFolder.newFolder("qnn-skel")
        createBaseSet(dir)
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))
        File(dir, "libQnnHtpV73Stub.so").writeBytes(byteArrayOf(1))
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))
        File(dir, "libQnnHtpV73Skel.so").writeBytes(byteArrayOf(1))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, "V73", false, requirePlugin = true))

        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
        val stub = File(dir, "libQnnHtpV73Stub.so")
        val skel = File(dir, "libQnnHtpV73Skel.so")
        stub.delete()
        skel.delete()
        assertFalse(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
        File(dir, "libQnnHtpV68Stub.so").writeBytes(byteArrayOf(1))
        File(dir, "libQnnHtpV68Skel.so").writeBytes(byteArrayOf(1))
        assertTrue(NativeLibDownloader.isCompleteQnnLibrarySet(dir, null, allSkeletons = true, requirePlugin = true))
    }
}
