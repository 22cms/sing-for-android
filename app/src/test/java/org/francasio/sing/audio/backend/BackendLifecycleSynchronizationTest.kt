package org.francasio.sing.audio.backend

import java.lang.reflect.Modifier
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendLifecycleSynchronizationTest {
    private fun assertSynchronized(className: String, vararg methodNames: String) {
        val cls = Class.forName(className, false, javaClass.classLoader)
        for (name in methodNames) {
            val method = cls.declaredMethods.firstOrNull { it.name == name && !it.isSynthetic }
            assertNotNull("$className.$name is missing", method)
            assertTrue("$className.$name must be synchronized", Modifier.isSynchronized(method!!.modifiers))
        }
    }

    @Test
    fun onnxRunResetAndCloseAreSynchronized() {
        assertSynchronized(
            "org.francasio.sing.audio.backend.OnnxInferenceBackend",
            "run", "runBandscnet", "runTimeDomain", "resetStates", "close"
        )
    }

    @Test
    fun mnnRunResetAndCloseAreSynchronized() {
        assertSynchronized(
            "org.francasio.sing.audio.backend.MnnInferenceBackend",
            "run", "runBandscnet", "runTimeDomain", "resetStates", "close"
        )
    }

    @Test
    fun nativeRunResetAndCloseAreSynchronized() {
        assertSynchronized(
            "org.francasio.sing.audio.backend.NativeInferenceBackend",
            "runTimeDomain", "resetStates", "close"
        )
    }
}
