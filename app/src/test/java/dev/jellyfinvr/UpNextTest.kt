package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpNextTest {
    private val intro = Segment(Segment.Kind.INTRO, 5_000, 90_000)
    private val credits = Segment(Segment.Kind.OUTRO, 3_300_000, 3_598_000)

    private fun episode(subtitle: String, name: String = "The Bells") =
        Title("b1b2c3d4e5f60718293a4b5c6d7e8f90", name, "Episode", "", null, 0, 0, false, false, subtitle)

    @Test fun offersASkipOnlyInsideASegment() {
        val segments = listOf(intro, credits)
        assertNull(UpNext.active(segments, 4_999))
        assertEquals(intro, UpNext.active(segments, 5_000))
        assertEquals(intro, UpNext.active(segments, 87_999))
        // Too close to the end to be worth a skip.
        assertNull(UpNext.active(segments, 88_000))
        assertNull(UpNext.active(segments, 1_000_000))
        assertEquals(credits, UpNext.active(segments, 3_400_000))
        assertNull(UpNext.active(emptyList(), 50_000))
    }

    @Test fun creditsAtTheEndLeadToTheNextEpisode() {
        assertTrue(UpNext.skipsToEnd(credits, 3_600_000))
        assertFalse(UpNext.skipsToEnd(credits, 3_700_000))
        assertFalse(UpNext.skipsToEnd(credits, 0))
        assertFalse(UpNext.skipsToEnd(intro, 90_000))
        assertEquals("Skip intro", UpNext.skipLabel(intro, 3_600_000, hasNext = true))
        assertEquals("Next episode", UpNext.skipLabel(credits, 3_600_000, hasNext = true))
        assertEquals("Skip credits", UpNext.skipLabel(credits, 3_600_000, hasNext = false))
        // A post-credits scene keeps the plain skip.
        assertEquals("Skip credits", UpNext.skipLabel(credits, 3_700_000, hasNext = true))
    }

    @Test fun countdownNamesTheEpisode() {
        assertEquals("Up next: S8:E4 · The Bells\nStarting in 10 s", UpNext.countdownLabel(episode("Kingdoms · S8:E4"), 10))
        assertEquals("Up next: E4 · The Bells\nStarting in 3 s", UpNext.countdownLabel(episode("E4"), 3))
        assertEquals("Up next: The Bells\nStarting in 1 s", UpNext.countdownLabel(episode("Specials"), 1))
        assertEquals("Up next: S1:E1\nStarting in 5 s", UpNext.countdownLabel(episode("S1:E1", name = ""), 5))
    }
}

class ChapterUiTest {
    private val chapters = listOf(Chapter("Opening", 0), Chapter("", 754_000), Chapter("Finale", 3_725_000))

    @Test fun currentIsTheLastChapterStarted() {
        assertEquals(0, ChapterUi.current(chapters, 0))
        assertEquals(0, ChapterUi.current(chapters, 753_999))
        assertEquals(1, ChapterUi.current(chapters, 754_000))
        assertEquals(2, ChapterUi.current(chapters, 9_000_000))
        assertEquals(-1, ChapterUi.current(listOf(Chapter("Late", 5_000)), 0))
    }

    @Test fun labelsShowTimeAndFallBackToANumber() {
        assertEquals("00:00   Opening", ChapterUi.label(chapters[0], 0))
        assertEquals("12:34   Chapter 2", ChapterUi.label(chapters[1], 1))
        assertEquals("1:02:05   Finale", ChapterUi.label(chapters[2], 2))
    }
}
