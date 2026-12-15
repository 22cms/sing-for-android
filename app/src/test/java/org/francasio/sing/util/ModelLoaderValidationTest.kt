package org.francasio.sing.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelLoaderValidationTest {

    @Test
    fun geometryMatchesTheEnginesFixedBuffers() {
        assertTrue(ModelLoader.isGeometryCompatible("time_domain", 4096, 2048, 256))
        assertFalse(ModelLoader.isGeometryCompatible("time_domain", 2048, 2048, 256))
        assertTrue(ModelLoader.isGeometryCompatible("band_scnet", 4096, 1024, 8))
        assertFalse(ModelLoader.isGeometryCompatible("band_scnet", 8192, 1024, 8))
        assertTrue(ModelLoader.isGeometryCompatible("vr_3band", 4096, 769, 256))
        assertFalse(ModelLoader.isGeometryCompatible("vr_3band", 4096, 2048, 256))
        assertFalse(ModelLoader.isGeometryCompatible("vr_3band", 4096, 769, 1024))
    }
}
