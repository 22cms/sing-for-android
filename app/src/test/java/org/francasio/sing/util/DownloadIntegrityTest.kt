package org.francasio.sing.util

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DownloadIntegrityTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val abcSha256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test
    fun normalizesSupportedSha256Formats() {
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256(abcSha256))
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256(abcSha256.uppercase()))
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256("sha256:$abcSha256"))
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256("SHA256=$abcSha256"))
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256("sha256-$abcSha256"))
        assertEquals(abcSha256, DownloadIntegrity.normalizeSha256("\"$abcSha256\""))
        assertNull(DownloadIntegrity.normalizeSha256(null))
        assertNull(DownloadIntegrity.normalizeSha256(""))
        assertNull(DownloadIntegrity.normalizeSha256("md5:1234"))
        assertNull(DownloadIntegrity.normalizeSha256(abcSha256.dropLast(1)))
        assertNull(DownloadIntegrity.normalizeSha256(abcSha256 + "0"))
        assertNull(DownloadIntegrity.normalizeSha256("z".repeat(64)))
    }

    @Test
    fun parsesChecksumJsonFieldsWithPriority() {
        val obj = JSONObject()
            .put("checksum", "md5:not-sha256")
            .put("file_sha256", abcSha256)
        assertEquals(abcSha256, DownloadIntegrity.parseSha256Json(obj))

        val prefixed = JSONObject().put("checksum", "sha256:${abcSha256.uppercase()}")
        assertEquals(abcSha256, DownloadIntegrity.parseSha256Json(prefixed))

        val invalid = JSONObject()
            .put("sha256", "not-a-checksum")
            .put("checksum", "")
        assertNull(DownloadIntegrity.parseSha256Json(invalid))
        assertNull(DownloadIntegrity.parseSha256Json(null))
    }

    @Test
    fun verifiesFileSha256() {
        val file = File(tempFolder.root, "abc.bin").apply { writeText("abc") }
        assertTrue(DownloadIntegrity.verifySha256(file, abcSha256))
        assertTrue(DownloadIntegrity.verifySha256(file, null))
        assertTrue(DownloadIntegrity.verifySha256(file, "not-a-valid-checksum"))
        assertFalse(DownloadIntegrity.verifySha256(file, "0".repeat(64)))
        assertFalse(DownloadIntegrity.verifySha256(File(tempFolder.root, "missing.bin"), abcSha256))
    }

    @Test
    fun writesTextAtomically() {
        val target = File(tempFolder.root, "models.json").apply { writeText("old") }
        assertTrue(DownloadFiles.writeTextAtomically(target, "new-content"))
        assertEquals("new-content", target.readText())
        assertFalse(tempFolder.root.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
    }
}
