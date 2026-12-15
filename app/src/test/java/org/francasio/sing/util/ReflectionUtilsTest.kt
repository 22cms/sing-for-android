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

    private class Overloads {
        fun pick(value: Int): String = "int:$value"
        fun pick(value: Long): String = "long:$value"
        fun widen(value: Long): Long = value
        fun onlyText(value: String): String = value
    }

    @Test
    fun `setStaticFloatField returns whether the field was updated`() {
        assertTrue(ReflectionUtils.setStaticFloatField(Holder::class.java, "value", 2.5f))
        assertEquals(2.5f, ReflectionUtils.getStaticFloatField(Holder::class.java, "value"), 0.0f)
        assertFalse(ReflectionUtils.setStaticFloatField(Holder::class.java, "missing", 1.0f))
    }

    @Test
    fun `callMethod prefers exact overload and supports primitive widening`() {
        val target = Overloads()
        assertEquals("int:7", ReflectionUtils.callMethod(target, "pick", 7))
        assertEquals("long:7", ReflectionUtils.callMethod(target, "pick", 7L))
        assertEquals(7L, ReflectionUtils.callMethod(target, "widen", 7))
    }

    @Test(expected = NoSuchMethodException::class)
    fun `callMethod does not invoke an incompatible method by parameter count alone`() {
        ReflectionUtils.callMethod(Overloads(), "onlyText", 7)
    }
}
