package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AtomicFilesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun replaceReplacesExistingTarget() {
        val dir = tempFolder.newFolder("dir")
        val target = File(dir, "model.bin").apply { writeText("old") }
        val source = File(dir, "model.bin.new").apply { writeText("new-content") }

        assertTrue(AtomicFiles.replace(source, target))
        assertEquals("new-content", target.readText())
        assertFalse(source.exists())
    }

    @Test
    fun tempFilesAreUniqueAndReplaceFailsForMissingSource() {
        val dir = tempFolder.newFolder("dir")
        val first = AtomicFiles.tempFile(dir, "test-")
        val second = AtomicFiles.tempFile(dir, "test-")
        assertNotEquals(first, second)
        first.delete()
        second.delete()

        val target = File(dir, "missing-target")
        assertFalse(AtomicFiles.replace(File(dir, "missing-source"), target))
        assertFalse(target.exists())
    }
}
