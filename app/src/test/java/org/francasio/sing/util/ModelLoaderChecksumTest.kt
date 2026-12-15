package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ModelLoaderChecksumTest {
    @Test
    fun parsesVersionAndModelLevelChecksumsWithoutBreakingMissingMetadata() {
        val ownSha = "a".repeat(64)
        val modelSha = "b".repeat(64)
        val checksumFieldSha = "d".repeat(64)
        val json = """
            {
              "models": [
                {
                  "id": "test_model",
                  "displayName": "Test Model",
                  "targetStem": "instrumental",
                  "networkType": "stft",
                  "sha256": "$modelSha",
                  "versions": [
                    {
                      "id": "test_onnx_fp16",
                      "displayName": "ONNX FP16",
                      "engine": "onnx",
                      "precision": "FP16",
                      "fileName": "test_model_fp16.onnx",
                      "isRecommended": true,
                      "sha256": "SHA256:${ownSha.uppercase()}"
                    },
                    {
                      "id": "test_onnx_fp32",
                      "displayName": "ONNX FP32",
                      "engine": "onnx",
                      "precision": "FP32",
                      "fileName": "test_model_fp32.onnx",
                      "isRecommended": true
                    },
                    {
                      "id": "test_checksum_field",
                      "displayName": "Checksum Field",
                      "engine": "onnx",
                      "precision": "FP16",
                      "fileName": "test_checksum.onnx",
                      "isRecommended": true,
                      "checksum": "sha256-$checksumFieldSha"
                    }
                  ]
                },
                {
                  "id": "plain_model",
                  "displayName": "Plain Model",
                  "targetStem": "vocal",
                  "networkType": "stft",
                  "versions": [
                    {
                      "id": "plain_onnx",
                      "displayName": "Plain ONNX",
                      "engine": "onnx",
                      "precision": "FP16",
                      "fileName": "plain_onnx.onnx",
                      "isRecommended": true
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val (defs, infos) = ModelLoader.parseModelsJson(json, "1.3")
        val byId = infos.associateBy { it.id }

        assertEquals(2, defs.size)
        assertEquals(4, infos.size)
        assertEquals(ownSha, byId.getValue("test_onnx_fp16").sha256)
        assertEquals(modelSha, byId.getValue("test_onnx_fp32").sha256)
        assertEquals(checksumFieldSha, byId.getValue("test_checksum_field").sha256)
        assertNull(byId.getValue("plain_onnx").sha256)

        val testDef = defs.first { it.id == "test_model" }
        assertEquals(ownSha, testDef.versions.first { it.id == "test_onnx_fp16" }.sha256)
        assertEquals(modelSha, testDef.versions.first { it.id == "test_onnx_fp32" }.sha256)
        assertEquals(checksumFieldSha, testDef.versions.first { it.id == "test_checksum_field" }.sha256)
    }

    @Test
    fun ignoresMalformedChecksumFields() {
        val json = """
            {
              "models": [
                {
                  "id": "bad_checksum_model",
                  "displayName": "Bad Checksum",
                  "targetStem": "vocal",
                  "networkType": "stft",
                  "sha256": "not-hex",
                  "checksum": "md5:1234",
                  "versions": [
                    {
                      "id": "bad_onnx",
                      "displayName": "Bad ONNX",
                      "engine": "onnx",
                      "precision": "FP16",
                      "fileName": "bad_onnx.onnx",
                      "isRecommended": true,
                      "fileSha256": "zzzz"
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val (_, infos) = ModelLoader.parseModelsJson(json, "1.3")
        assertNull(infos.single().sha256)
    }
}
