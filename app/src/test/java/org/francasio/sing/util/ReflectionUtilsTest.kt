package org.francasio.sing.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReflectionUtilsTest {

    private class Holder {
        companion object {
            @JvmField var value = 1.0f
        }
    }

    @Test
    fun `setStaticFloatField returns whether the field was updated`() {
        assertTrue(ReflectionUtils.setStaticFloatField(Holder::class.java, "value", 2.5f))
        assertEquals(2.5f, ReflectionUtils.getStaticFloatField(Holder::class.java, "value"), 0.0f)
        assertFalse(ReflectionUtils.setStaticFloatField(Holder::class.java, "missing", 1.0f))
    }
}
