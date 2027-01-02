package pl.malcerz.acestep.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadServiceTest {
    @Test
    fun contentRangeStart() {
        assertEquals(123L, parseContentRangeStart("bytes 123-456/789"))
        assertEquals(0L, parseContentRangeStart("bytes 0-99/100"))
        assertNull(parseContentRangeStart(null))
        assertNull(parseContentRangeStart("bytes */789"))
        assertNull(parseContentRangeStart("nonsens"))
    }
}
