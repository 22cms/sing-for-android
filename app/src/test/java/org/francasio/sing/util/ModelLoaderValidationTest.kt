package org.francasio.sing.util

import org.junit.Assert.assertEquals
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

    @Test
    fun dropsStaleLiteRtVersionsFromCatalogs() {
        val json = """
            {
              "models": [
                {
                  "id": "mixed_model",
                  "displayName": "Mixed Model",
                  "targetStem": "instrumental",
                  "networkType": "stft",
                  "versions": [
                    {
                      "id": "mixed_litert_fp32",
                      "displayName": "LiteRT",
                      "engine": "LiteRT",
                      "precision": "FP32",
                      "fileName": "mixed_litert.onnx",
                      "isRecommended": true
                    },
                    {
                      "id": "mixed_onnx_fp16",
                      "displayName": "ONNX",
                      "engine": "onnx",
                      "precision": "FP16",
                      "fileName": "mixed_onnx.onnx",
                      "isRecommended": true
                    }
                  ]
                },
                {
                  "id": "litert_only_model",
                  "displayName": "LiteRT Only",
                  "targetStem": "vocal",
                  "networkType": "stft",
                  "versions": [
                    {
                      "id": "only_litert",
                      "displayName": "LiteRT",
                      "engine": "litert",
                      "precision": "FP32",
                      "fileName": "only_litert.onnx",
                      "isRecommended": true
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val (defs, infos) = ModelLoader.parseModelsJson(json, "1.3")

        assertEquals(listOf("mixed_onnx_fp16"), infos.map { it.id })
        assertEquals(1, defs.size)
        assertEquals("mixed_model", defs.single().id)
        assertEquals(listOf("mixed_onnx_fp16"), defs.single().versions.map { it.id })
    }
}
