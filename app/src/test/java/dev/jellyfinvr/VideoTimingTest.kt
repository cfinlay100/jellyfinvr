package dev.jellyfinvr

import org.junit.Assert.*
import org.junit.Test

class VideoTimingTest {
    private val quest3 = listOf(72f, 80f, 90f, 120f)

    @Test fun normalizeSnapsContainerRoundingWithoutConfusingNtscAndFilmRates() {
        assertEquals(24000f / 1001, FrameRates.normalize(23.976f))
        assertEquals(24000f / 1001, FrameRates.normalize(1e9f / 41_708_333f))
        assertEquals(24f, FrameRates.normalize(24.004f))
        assertEquals(30000f / 1001, FrameRates.normalize(29.97f))
        assertEquals(60000f / 1001, FrameRates.normalize(59.94f))
        assertEquals(25f, FrameRates.normalize(25f))
        // Halfway between 23.976 and 24 is reported as measured, not guessed.
        assertEquals(23.988f, FrameRates.normalize(23.988f)!!, 0.0001f)
        assertEquals(12.5f, FrameRates.normalize(12.5f))
        for (bad in listOf(null, 0f, -1f, 0.5f, 1000f, Float.NaN, Float.POSITIVE_INFINITY)) assertNull(FrameRates.normalize(bad))
        assertTrue(FrameRates.isStandard(FrameRates.normalize(23.976f)!!))
        assertFalse(FrameRates.isStandard(12.5f))
    }

    @Test fun evenCadenceAcceptsNtscDriftButNotFractionalCadence() {
        assertTrue(FrameRates.isEven(24000f / 1001, 72f))
        assertTrue(FrameRates.isEven(24f, 120f))
        assertTrue(FrameRates.isEven(30000f / 1001, 90f))
        assertTrue(FrameRates.isEven(60f, 120f))
        assertFalse(FrameRates.isEven(24f, 90f))
        assertFalse(FrameRates.isEven(25f, 72f))
        assertFalse(FrameRates.isEven(60f, 30f))
        assertFalse(FrameRates.isEven(Float.NaN, 72f))
        assertFalse(FrameRates.isEven(24f, 0f))
    }

    @Test fun questRefreshChoicesForCommonRates() {
        assertEquals(72f, FrameRates.bestRefreshRate(23.976f, quest3))
        assertEquals(72f, FrameRates.bestRefreshRate(24f, quest3))
        assertEquals(120f, FrameRates.bestRefreshRate(25f, quest3))
        assertEquals(90f, FrameRates.bestRefreshRate(29.97f, quest3))
        assertEquals(90f, FrameRates.bestRefreshRate(30f, quest3))
        assertEquals(120f, FrameRates.bestRefreshRate(50f, quest3))
        assertEquals(120f, FrameRates.bestRefreshRate(59.94f, quest3))
        assertEquals(120f, FrameRates.bestRefreshRate(60f, quest3))
    }

    @Test fun keepsAnEvenCurrentRateAndOtherwiseSwitches() {
        assertEquals(120f, FrameRates.bestRefreshRate(24f, quest3, current = 120f))
        assertEquals(72f, FrameRates.bestRefreshRate(24f, quest3, current = 90f))
        assertEquals(120f, FrameRates.bestRefreshRate(30f, quest3, current = 120.00001f))
        assertEquals(120f, FrameRates.bestRefreshRate(25f, quest3, current = 72f))
    }

    @Test fun lowRatesAreSkippedWhileComfortableOnesExist() {
        assertEquals(72f, FrameRates.bestRefreshRate(30f, listOf(60f, 72f)))
        assertEquals(120f, FrameRates.bestRefreshRate(60f, listOf(60f, 72f, 120f)))
        assertEquals(60f, FrameRates.bestRefreshRate(30f, listOf(60f)))
        assertEquals(60f, FrameRates.bestRefreshRate(30f, listOf(60f, 72f), minimumHz = 50f))
    }

    @Test fun unknownRateOrNoModesKeepsCurrent() {
        assertNull(FrameRates.bestRefreshRate(null, quest3))
        assertNull(FrameRates.bestRefreshRate(Float.NaN, quest3))
        assertNull(FrameRates.bestRefreshRate(24f, emptyList()))
        assertNull(FrameRates.bestRefreshRate(24f, listOf(Float.NaN, 0f)))
        assertEquals(72.00001f, FrameRates.bestRefreshRate(24f, listOf(72.00001f, 89.99f)))
    }

    /** Feeds [frames] timestamps with millisecond rounding, like Matroska, skipping [drop]ped frames. */
    private fun estimate(fps: Double, frames: Int, startUs: Long = 0, drop: (Int) -> Boolean = { false }): List<Float> {
        val estimator = FrameRateEstimator()
        val results = mutableListOf<Float>()
        for (i in 0 until frames) {
            if (drop(i)) continue
            val ms = Math.round(i * 1000.0 / fps)
            estimator.add(startUs + ms * 1000)?.let { results += it }
        }
        return results
    }

    @Test fun estimatorRecoversExactRatesFromMillisecondTimestamps() {
        assertEquals(listOf(24000f / 1001, 24000f / 1001), estimate(24000.0 / 1001, 242))
        assertEquals(listOf(24f), estimate(24.0, 121))
        assertEquals(listOf(25f), estimate(25.0, 121))
        assertEquals(listOf(30000f / 1001), estimate(30000.0 / 1001, 121))
        assertEquals(listOf(60000f / 1001), estimate(60000.0 / 1001, 121))
        assertEquals(listOf(60f), estimate(60.0, 121))
        assertTrue(estimate(24.0, 120).isEmpty())
    }

    @Test fun twoShortBlocksAgreeOnFilmAndTvRatesWithMatroskaRounding() {
        for (fps in listOf(24000.0 / 1001, 24.0, 25.0, 30.0, 60.0)) {
            val estimator = FrameRateEstimator(window = 60)
            val measured = (0..120).mapNotNull { estimator.add(Math.round(it * 1000.0 / fps) * 1000) }
            assertEquals(listOf(fps.toFloat(), fps.toFloat()), measured)
        }
    }

    @Test fun estimatorCountsDroppedFramesAsGapsAndRestartsAfterSeeks() {
        assertEquals(listOf(24000f / 1001), estimate(24000.0 / 1001, 170) { it % 7 == 3 }.take(1))
        val estimator = FrameRateEstimator(window = 4)
        listOf(0L, 40_000, 80_000, 120_000).forEach { assertNull(estimator.add(it)) }
        // A seek forward discards the partial block.
        assertNull(estimator.add(10_000_000))
        listOf(10_040_000L, 10_080_000, 10_120_000).forEach { assertNull(estimator.add(it)) }
        assertEquals(25f, estimator.add(10_160_000))
        // Backward jumps and duplicate timestamps don't count either.
        assertNull(estimator.add(0))
        assertNull(estimator.add(0))
        estimator.reset()
        assertNull(estimator.add(500))
    }

    @Test fun pacingIsFlatOnEvenCadenceAndShowsJudderOnUnevenCadence() {
        val period = 1e9 / 24
        fun run(refresh: Double, frames: Int = 96): FramePacing.Snapshot {
            val pacing = FramePacing()
            val vsync = 1e9 / refresh
            for (i in 0 until frames) {
                // Each frame is released on the first refresh at or after its due time.
                val due = i * period
                pacing.add((Math.ceil(due / vsync - 1e-9) * vsync).toLong(), period)
            }
            return pacing.snapshot()
        }
        val even = run(72.0)
        assertEquals(95, even.intervals)
        assertTrue(even.rmsDeviationMs!! < 0.01)
        assertEquals(0, even.longIntervals)
        val uneven = run(90.0)
        assertTrue(uneven.rmsDeviationMs!! in 4.0..6.0)
        assertEquals(0, uneven.longIntervals)
    }

    @Test fun pacingCountsHitchesButNotPausesAndRestartsChains() {
        val pacing = FramePacing()
        val period = 40_000_000.0
        pacing.add(0, period)
        pacing.add(40_000_000, period)
        pacing.add(120_000_000, period)
        pacing.add(2_000_000_000, period)
        pacing.add(2_040_000_000, period)
        pacing.restart()
        pacing.add(9_000_000_000, period)
        pacing.add(9_000_000_000 + 40_000_000, null)
        val snapshot = pacing.snapshot()
        assertEquals(3, snapshot.intervals)
        assertEquals(1, snapshot.longIntervals)
        pacing.reset()
        assertEquals(FramePacing.Snapshot(0, null, 0), pacing.snapshot())
    }
}
