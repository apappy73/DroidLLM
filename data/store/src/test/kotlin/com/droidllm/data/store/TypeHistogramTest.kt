package com.droidllm.data.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TypeHistogramTest {

    @Test
    fun `round-trips a histogram`() {
        val histogram = mapOf(2 to 120L, 12 to 34L)
        assertEquals(histogram, TypeHistogram.decode(TypeHistogram.encode(histogram)))
    }

    @Test
    fun `encodes keys in ascending order`() {
        assertEquals("{\"2\":1,\"12\":2}", TypeHistogram.encode(mapOf(12 to 2L, 2 to 1L)))
    }

    @Test
    fun `decodes null and blank to an empty map`() {
        assertTrue(TypeHistogram.decode(null).isEmpty())
        assertTrue(TypeHistogram.decode("  ").isEmpty())
        assertTrue(TypeHistogram.decode("{}").isEmpty())
    }

    @Test
    fun `decodes malformed input to an empty map instead of throwing`() {
        assertTrue(TypeHistogram.decode("{oops}").isEmpty())
        assertTrue(TypeHistogram.decode("{\"2\":}").isEmpty())
    }
}
