package dev.jellyfinvr

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Video frame rates, and the headset refresh rate that shows them most evenly. */
object FrameRates {
    /** Film, PAL and NTSC rates; the NTSC ones are exact (24000/1001 and so on). */
    private val STANDARD = floatArrayOf(
        24000f / 1001, 24f, 25f, 30000f / 1001, 30f, 48000f / 1001, 48f, 50f,
        60000f / 1001, 60f, 100f, 120000f / 1001, 120f,
    )

    /**
     * Snaps [fps] to the standard rate it matches within 0.04% (half the gap between 23.976 and
     * 24), so container rounding never turns one into the other. Other plausible rates are
     * kept as measured; nonsense (unknown, zero, above 480) is null.
     */
    fun normalize(fps: Float?): Float? {
        if (fps == null || !fps.isFinite() || fps < 1f || fps > 480f) return null
        val nearest = STANDARD.minBy { abs(it - fps) / it }
        return if (abs(nearest - fps) / nearest <= 0.0004f) nearest else fps
    }

    /** Whether [fps] is exactly one of the standard rates [normalize] snaps to. */
    fun isStandard(fps: Float): Boolean = STANDARD.any { it == fps }

    /**
     * Whether every frame at [fps] stays on screen for the same whole number of refreshes at
     * [refreshHz]. 0.5% slack accepts 23.976 at 72 Hz, which repeats one refresh about every
     * 14 s because Quest has no 71.928 Hz mode.
     */
    fun isEven(fps: Float, refreshHz: Float): Boolean {
        if (!fps.isFinite() || fps <= 0 || !refreshHz.isFinite() || refreshHz <= 0) return false
        val cadence = refreshHz / fps
        val whole = cadence.roundToInt()
        return whole >= 1 && abs(cadence - whole) / whole <= 0.005f
    }

    /**
     * The refresh rate from [available] that shows [fps] best, or null if [fps] is unknown or
     * nothing is available (keep the current rate then).
     *
     * Rates under [minimumHz] are skipped while any rate at or above it exists, because the
     * whole scene, not just the video, runs at this rate and low rates flicker in a headset.
     * Among the rest: [current] if it already shows the video evenly (no mode switch), else
     * the lowest even rate (less power and heat), else the highest rate, whose shorter
     * refreshes make uneven frame lengths least visible.
     *
     * Quest 3 offers 72, 80, 90 and 120 Hz: 23.976/24 → 72, 30 → 90, 60 → 120, and 25/50
     * have no even rate, so they get 120.
     */
    fun bestRefreshRate(fps: Float?, available: Collection<Float>, current: Float? = null, minimumHz: Float = 72f): Float? {
        val rate = normalize(fps) ?: return null
        val rates = available.filter { it.isFinite() && it > 0 }.distinct()
        val comfortable = rates.filter { it >= minimumHz - 0.5f }.ifEmpty { rates }
        if (comfortable.isEmpty()) return null
        val even = comfortable.filter { isEven(rate, it) }
        current?.let { now -> even.firstOrNull { abs(it - now) < 0.5f }?.let { return it } }
        return even.minOrNull() ?: comfortable.max()
    }
}

/**
 * Measures a video's frame rate from the presentation times of frames as they are shown,
 * for sources whose container doesn't say. Not thread-safe: feed it from one thread.
 *
 * Millisecond container timestamps (Matroska) make single intervals useless, so it averages
 * a block of [window] intervals. Dropped frames leave gaps of whole frames and are counted
 * as such; a seek or anything over [maxGapUs] starts a new block.
 */
class FrameRateEstimator(private val window: Int = 120, private val maxGapUs: Long = 250_000) {
    private var last = Long.MIN_VALUE
    private val gaps = LongArray(window)
    private var count = 0

    fun reset() {
        last = Long.MIN_VALUE
        count = 0
    }

    /** Adds one shown frame; returns a normalized rate each time a block completes. */
    fun add(presentationUs: Long): Float? {
        val previous = last
        last = presentationUs
        if (previous == Long.MIN_VALUE) return null
        val gap = presentationUs - previous
        // Under 2 ms is a duplicate timestamp, not a 500 fps video; ignore the frame.
        if (gap in 0 until 2_000) {
            last = previous
            return null
        }
        if (gap < 0 || gap > maxGapUs) {
            count = 0
            return null
        }
        gaps[count++] = gap
        if (count < window) return null
        count = 0
        val sorted = gaps.sorted()
        val median = sorted[window / 2]
        // The shortest ordinary interval is one frame; longer ones are whole frames missing.
        val frame = sorted.first { it * 10 >= median * 6 }.toDouble()
        val frames = gaps.sumOf { maxOf(1, (it / frame).roundToInt()) }
        val period = gaps.sum().toDouble() / frames
        return FrameRates.normalize((1_000_000.0 / period).toFloat())
    }
}

/**
 * How evenly frames are released to the screen. Intervals are compared with the content's
 * frame period at the current speed: on an even refresh cadence they barely deviate, on an
 * uneven one (24 fps at 90 Hz) they alternate and the RMS deviation shows it. Intervals more
 * than 1.5 periods long count as hitches; beyond [pauseFactor] periods they are pauses or
 * seeks and are left out. Thread-safe.
 */
class FramePacing(private val pauseFactor: Double = 4.0) {
    data class Snapshot(val intervals: Long, val rmsDeviationMs: Double?, val longIntervals: Long)

    private var last = Long.MIN_VALUE
    private var intervals = 0L
    private var squares = 0.0
    private var long = 0L

    @Synchronized fun reset() {
        last = Long.MIN_VALUE
        intervals = 0
        squares = 0.0
        long = 0
    }

    /** Starts a new chain without losing totals, e.g. after a seek. */
    @Synchronized fun restart() { last = Long.MIN_VALUE }

    /** One frame released at [releaseNs]; [periodNs] is the expected interval, if known. */
    @Synchronized fun add(releaseNs: Long, periodNs: Double?) {
        val previous = last
        last = releaseNs
        if (previous == Long.MIN_VALUE || periodNs == null || !periodNs.isFinite() || periodNs <= 0) return
        val interval = (releaseNs - previous).toDouble()
        if (interval <= 0 || interval > periodNs * pauseFactor) return
        intervals++
        val deviation = (interval - periodNs) / 1_000_000.0
        squares += deviation * deviation
        if (interval > periodNs * 1.5) long++
    }

    @Synchronized fun snapshot() = Snapshot(intervals,
        if (intervals > 0) sqrt(squares / intervals) else null, long)
}
