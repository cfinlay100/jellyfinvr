package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Test

class SkipIntervalsTest {
    @Test fun choicesCycleAndUnknownValuesFallBack() {
        assertEquals(listOf(10, 15, 30, 60, 5, 10), generateSequence(5) { SkipIntervals.next(it) }.drop(1).take(6).toList())
        assertEquals(5, SkipIntervals.next(7_000))
        assertEquals(10, SkipIntervals.valid(7))
        assertEquals(30, SkipIntervals.valid(30))
    }
}
