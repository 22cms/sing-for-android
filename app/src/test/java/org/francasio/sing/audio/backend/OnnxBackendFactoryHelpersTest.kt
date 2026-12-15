package org.francasio.sing.audio.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnnxBackendFactoryHelpersTest {
    @Test
    fun qnnStubPreloadNameRespectsAllSkeletonsModeAndUnknownSoc() {
        assertEquals("libQnnHtpV75Stub.so", OnnxBackendFactory.qnnStubToPreload("V75", allSkeletonsMode = false))
        assertEquals("libQnnHtpV85Stub.so", OnnxBackendFactory.qnnStubToPreload(" V85 ", allSkeletonsMode = false))
        assertNull(OnnxBackendFactory.qnnStubToPreload("V75", allSkeletonsMode = true))
        assertNull(OnnxBackendFactory.qnnStubToPreload(null, allSkeletonsMode = false))
        assertNull(OnnxBackendFactory.qnnStubToPreload("  ", allSkeletonsMode = false))
    }

    @Test
    fun qnnAttemptMatrixTriesStrictAfterPreferredPartitionAndHonorsStrictOverride() {
        assertEquals(listOf(false), OnnxBackendFactory.qnnAttemptModes(forceStrictQnn = true, preferPartitionedFirst = false))
        assertEquals(listOf(false), OnnxBackendFactory.qnnAttemptModes(forceStrictQnn = true, preferPartitionedFirst = true))
        assertEquals(listOf(true, false), OnnxBackendFactory.qnnAttemptModes(forceStrictQnn = false, preferPartitionedFirst = true))
        assertEquals(listOf(false, true), OnnxBackendFactory.qnnAttemptModes(forceStrictQnn = false, preferPartitionedFirst = false))
    }

    @Test
    fun searchPathMergeDeduplicatesWithoutDroppingExistingOrder() {
        assertEquals("/a;/b;/c", OnnxBackendFactory.mergeSearchPaths(listOf("/a", "/b"), "/b;/c"))
        assertEquals("/a;/b", OnnxBackendFactory.mergeSearchPaths(listOf("/a", "/b", "/a"), null))
        assertEquals("/a;/b;/c", OnnxBackendFactory.mergeSearchPaths(listOf("/a", "/b"), ";/a;;/c;/b;"))
        assertEquals("", OnnxBackendFactory.mergeSearchPaths(emptyList(), ""))
    }

    @Test
    fun qnnPlacementMetadataDistinguishesFallbackFromStrict() {
        assertEquals("QNN (Hexagon HTP NPU)", OnnxBackendFactory.qnnProviderShortLabel(false, QnnPlacement.Kind.CPU_ONLY))
        assertEquals("ONNX Runtime CPU (QNN fallback)", OnnxBackendFactory.qnnProviderShortLabel(true, QnnPlacement.Kind.CPU_ONLY))
        assertEquals("QNN (HTP, CPU I/O conversion)", OnnxBackendFactory.qnnProviderShortLabel(true, QnnPlacement.Kind.CPU_IO))
        assertEquals("QNN HTP+CPU (mixed compute)", OnnxBackendFactory.qnnProviderShortLabel(true, QnnPlacement.Kind.MIXED))
        assertEquals("QNN (Hexagon HTP NPU)", OnnxBackendFactory.qnnProviderShortLabel(true, QnnPlacement.Kind.QNN_ONLY))
        assertEquals("QNN requested (placement unverified)", OnnxBackendFactory.qnnProviderShortLabel(true, null))
    }
}
