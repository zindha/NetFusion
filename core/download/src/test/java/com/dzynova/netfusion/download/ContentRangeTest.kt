package com.dzynova.netfusion.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ContentRangeTest {

    @Test
    fun `parses a complete range`() {
        val parsed = ContentRange.parse("bytes 0-0/123456")
        assertEquals(0L, parsed?.start)
        assertEquals(0L, parsed?.endInclusive)
        assertEquals(123456L, parsed?.total)
    }

    @Test
    fun `parses an unknown total`() {
        val parsed = ContentRange.parse("bytes 100-199/*")
        assertEquals(100L, parsed?.start)
        assertEquals(199L, parsed?.endInclusive)
        assertNull(parsed?.total)
    }

    @Test
    fun `rejects malformed headers`() {
        assertNull(ContentRange.parse(null))
        assertNull(ContentRange.parse("chunks 0-1/2"))
        assertNull(ContentRange.parse("bytes a-b/c"))
    }

    @Test
    fun `tolerates extra whitespace and casing`() {
        val parsed = ContentRange.parse("BYTES   5-9 / 10")
        assertEquals(5L, parsed?.start)
        assertEquals(10L, parsed?.total)
    }
}
