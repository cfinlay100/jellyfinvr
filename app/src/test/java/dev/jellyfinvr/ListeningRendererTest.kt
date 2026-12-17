package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class ListeningRendererTest {
    private val rate = 48000

    /** A tone in [active] channels of a [channels]-channel buffer, [seconds] long. */
    private fun tone(channels: Int, active: Map<Int, Float>, seconds: Double = 0.5, hz: Double = 1000.0): FloatArray {
        val frames = (rate * seconds).toInt()
        val out = FloatArray(frames * channels)
        for (f in 0 until frames) {
            val v = sin(2 * PI * hz * f / rate).toFloat()
            active.forEach { (ch, amp) -> out[f * channels + ch] = v * amp }
        }
        return out
    }

    private fun render(
        channels: Int, input: FloatArray, settings: ListeningSettings, yaw: Float = 0f,
        renderer: ListeningRenderer = ListeningRenderer(rate, channels),
    ): FloatArray {
        val frames = input.size / channels
        val out = FloatArray(frames * 2)
        renderer.jumpYaw(if (settings.usesHeadYaw) yaw else 0f)
        // Odd chunk sizes, as the sink delivers, to cover block boundaries.
        var at = 0
        while (at < frames) {
            val n = minOf(777, frames - at)
            val inChunk = input.copyOfRange(at * channels, (at + n) * channels)
            val outChunk = FloatArray(n * 2)
            renderer.render(inChunk, n, outChunk, settings, yaw)
            outChunk.copyInto(out, at * 2)
            at += n
        }
        return out
    }

    /** RMS of one output side over the second half, after the filters and smoothing settle. */
    private fun rms(stereo: FloatArray, side: Int): Double {
        val frames = stereo.size / 2
        var sum = 0.0
        var n = 0
        for (f in frames / 2 until frames) { val v = stereo[f * 2 + side]; sum += v * v; n++ }
        return sqrt(sum / n)
    }

    private fun db(a: Double, b: Double) = 20 * log10(a / b)

    private val headphones = ListeningSettings(mode = ListeningMode.HEADPHONES)
    private val speakers = ListeningSettings(mode = ListeningMode.SPEAKERS)

    @Test fun headphonesPutAFrontLeftChannelInTheLeftEar() {
        val out = render(6, tone(6, mapOf(0 to 0.5f)), headphones)
        assertTrue("left ${rms(out, 0)} right ${rms(out, 1)}", db(rms(out, 0), rms(out, 1)) > 3)
    }

    @Test fun headphonesDelayTheFarEar() {
        // An impulse on the right surround (110°) reaches the right ear first.
        val frames = 4800
        val input = FloatArray(frames * 6)
        input[100 * 6 + 5] = 1f
        val out = render(6, input, headphones.copy(tracking = HeadTracking.OFF))
        fun peak(side: Int) = (0 until frames).maxBy { abs(out[it * 2 + side]) }
        val lag = peak(0) - peak(1)
        assertTrue("lag $lag samples", lag in 20..36)
    }

    @Test fun centreDialogueStaysOnTheScreenWhenTheHeadTurns() {
        val centre = tone(6, mapOf(2 to 0.5f))
        val ahead = render(6, centre, headphones)
        // The room's two outputs are decorrelated, so a steady tone is not perfectly balanced.
        assertEquals(0.0, db(rms(ahead, 0), rms(ahead, 1)), 0.5)
        // Head turned right: the screen, and the voice, are now to the left.
        val turned = render(6, centre, headphones, yaw = 60f)
        assertTrue(db(rms(turned, 0), rms(turned, 1)) > 3)
        val untracked = render(6, centre, headphones.copy(tracking = HeadTracking.OFF), yaw = 60f)
        assertEquals(0.0, db(rms(untracked, 0), rms(untracked, 1)), 0.5)
    }

    @Test fun dialogueOnlyTrackingLeavesTheOtherChannelsWithTheHead() {
        val dialogueOnly = headphones.copy(tracking = HeadTracking.DIALOGUE)
        val left = tone(6, mapOf(0 to 0.5f))
        val still = render(6, left, dialogueOnly)
        val turned = render(6, left, dialogueOnly, yaw = 60f)
        assertEquals(rms(still, 0), rms(turned, 0), 1e-4)
        val voice = render(6, tone(6, mapOf(2 to 0.5f)), dialogueOnly, yaw = 60f)
        assertTrue(db(rms(voice, 0), rms(voice, 1)) > 3)
    }

    @Test fun speakersPanTheScreenWhenTheHeadTurns() {
        val centre = tone(8, mapOf(2 to 0.5f))
        val turned = render(8, centre, speakers, yaw = -60f)
        assertTrue(db(rms(turned, 1), rms(turned, 0)) > 6)
    }

    @Test fun stereoDialogueBoostRaisesTheCentreNotTheSides() {
        val settings = ListeningSettings(dialogueBoostDb = 6)
        val centre = render(2, tone(2, mapOf(0 to 0.2f, 1 to 0.2f)), settings)
        assertEquals(6.0, db(rms(centre, 0), 0.2 / sqrt(2.0)), 0.2)
        val sides = render(2, tone(2, mapOf(0 to 0.2f, 1 to -0.2f)), settings)
        assertEquals(0.0, db(rms(sides, 0), 0.2 / sqrt(2.0)), 0.2)
    }

    @Test fun multichannelDialogueBoostRaisesOnlyTheCentreChannel() {
        val plain = ListeningSettings(night = false, dialogueBoostDb = 0, mode = ListeningMode.SPEAKERS, tracking = HeadTracking.OFF)
        val boosted = plain.copy(dialogueBoostDb = 9)
        val centre = tone(6, mapOf(2 to 0.1f))
        assertEquals(9.0, db(rms(render(6, centre, boosted), 0), rms(render(6, centre, plain), 0)), 0.2)
        val left = tone(6, mapOf(0 to 0.1f))
        assertEquals(0.0, db(rms(render(6, left, boosted), 0), rms(render(6, left, plain), 0)), 0.05)
    }

    @Test fun originalDownmixFollowsItuGains() {
        // The renderer runs whenever the processor hands it audio; Original mode is the plain downmix.
        val settings = ListeningSettings()
        val front = render(6, tone(6, mapOf(0 to 0.1f)), settings)
        val surround = render(6, tone(6, mapOf(4 to 0.1f)), settings)
        assertEquals(-3.0, db(rms(surround, 0), rms(front, 0)), 0.2)
        assertTrue(rms(front, 1) < 1e-6)
    }

    @Test fun nightNarrowsTheGapBetweenQuietAndLoud() {
        val night = ListeningSettings(night = true)
        val quiet = rms(render(2, tone(2, mapOf(0 to 0.01f, 1 to 0.01f)), night), 0)
        val loud = rms(render(2, tone(2, mapOf(0 to 0.5f, 1 to 0.5f)), night), 0)
        val inputGap = db(0.5, 0.01)
        val outputGap = db(loud, quiet)
        assertTrue("gap $outputGap of $inputGap", outputGap < inputGap - 10)
        assertTrue("quiet lifted", quiet > 0.01 / sqrt(2.0))
    }

    @Test fun nothingClipsWithEveryChannelAtFullScale() {
        val all = (0 until 8).associateWith { 1f }
        for (mode in ListeningMode.entries) {
            val out = render(8, tone(8, all), ListeningSettings(mode = mode, dialogueBoostDb = 9))
            assertTrue(mode.name, out.all { abs(it) <= ListeningRenderer.CEILING + 1e-6f })
        }
    }

    @Test fun yawIsSmoothedNotJumped() {
        val renderer = ListeningRenderer(rate, 6)
        val centre = tone(6, mapOf(2 to 0.5f), seconds = 0.004)
        val out = FloatArray(centre.size / 6 * 2)
        renderer.render(centre, centre.size / 6, out, headphones, 90f)
        // 4 ms in, with 40 ms smoothing, the voice has barely moved off centre.
        val l = out.filterIndexed { i, _ -> i % 2 == 0 }.maxOf { abs(it) }
        val r = out.filterIndexed { i, _ -> i % 2 == 1 }.maxOf { abs(it) }
        assertTrue(abs(db(l.toDouble(), r.toDouble())) < 3)
    }

    @Test fun layoutsCoverStereoTo71Only() {
        assertEquals(null, ListeningLayout.of(1))
        assertEquals(null, ListeningLayout.of(10))
        (2..8).forEach { assertEquals(it, ListeningLayout.of(it)!!.size) }
        assertEquals(ListeningLayout.Role.LFE, ListeningLayout.of(8)!![3].role)
    }

    @Test fun wrapKeepsDegreesInHalfTurns() {
        assertEquals(-170f, ListeningRenderer.wrap(190f), 1e-4f)
        assertEquals(170f, ListeningRenderer.wrap(-190f), 1e-4f)
        assertEquals(0f, ListeningRenderer.wrap(720f), 1e-4f)
    }
}
