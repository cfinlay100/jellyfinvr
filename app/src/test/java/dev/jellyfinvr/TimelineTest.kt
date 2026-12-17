package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineTest {
    @Test fun handlesFilmAndShortClipDurations() {
        assertEquals("00:00", formatTime(0))
        assertEquals("00:30", formatTime(30_900))
        assertEquals("59:59", formatTime(3_599_999))
        assertEquals("1:00:00", formatTime(3_600_000))
        assertEquals("2:15:07", formatTime(8_107_000))
    }
}
