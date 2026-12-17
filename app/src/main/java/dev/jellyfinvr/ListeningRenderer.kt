package dev.jellyfinvr

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where each decoded channel sits, in Android's PCM channel order (the order MediaCodec and
 * Media3 hand over interleaved samples). Azimuth is in degrees, positive to the right of the
 * screen, 0 straight ahead.
 */
internal object ListeningLayout {
    const val MAX_CHANNELS = 8

    enum class Role { FRONT, CENTRE, LFE, SURROUND }

    class Speaker(val azimuth: Float, val role: Role)

    private fun f(az: Float) = Speaker(az, Role.FRONT)
    private fun s(az: Float) = Speaker(az, Role.SURROUND)
    private val C = Speaker(0f, Role.CENTRE)
    private val LFE = Speaker(0f, Role.LFE)

    /**
     * Null for layouts the renderer does not handle (mono and more than eight channels). Stereo
     * is split into its centre (L+R) and sides (L−R) so dialogue can be boosted and kept on the
     * screen; see [ListeningRenderer].
     */
    fun of(channels: Int): List<Speaker>? = when (channels) {
        2 -> listOf(f(-30f), f(30f))
        3 -> listOf(f(-30f), f(30f), C)
        4 -> listOf(f(-30f), f(30f), s(-110f), s(110f))
        5 -> listOf(f(-30f), f(30f), C, s(-110f), s(110f))
        6 -> listOf(f(-30f), f(30f), C, LFE, s(-110f), s(110f))
        7 -> listOf(f(-30f), f(30f), C, LFE, s(-110f), s(110f), s(180f))
        8 -> listOf(f(-30f), f(30f), C, LFE, s(-150f), s(150f), s(-90f), s(90f))
        else -> null
    }
}

/**
 * Renders interleaved float PCM of [channels] channels to interleaved stereo. One instance per
 * configured format; not thread-safe (it runs on the audio thread). Settings and yaw are read
 * per call, so they change without reconfiguring.
 *
 * - [ListeningMode.HEADPHONES]: every channel is a virtual speaker. Each ear gets the spherical
 *   head model of Brown & Duda (1998): an interaural delay (Woodworth) and a first-order head
 *   shadow filter, plus a gentle high cut for sources behind the listener and a short diffuse
 *   room so the image sits outside the head. It is a structural model, not a measured HRTF.
 * - [ListeningMode.SPEAKERS]: every channel is panned between the two speakers by its direction
 *   around the head; no delay or shadow filters, which would colour open-air speakers.
 * - [ListeningMode.ORIGINAL] with boost or night on: a fixed ITU-style stereo downmix.
 *
 * Dialogue boost raises the centre channel (stereo: the centre of the mix). Night mode is a
 * feed-forward compressor; a peak limiter keeps every mode from clipping.
 */
internal class ListeningRenderer(private val sampleRate: Int, val channels: Int) {
    private val layout = requireNotNull(ListeningLayout.of(channels)) { "No layout for $channels channels" }

    /** Virtual sources: for stereo, centre + two sides; otherwise one per channel. */
    private val stereo = channels == 2
    private val sources: List<Source> = if (stereo) listOf(
        Source(0f, ListeningLayout.Role.CENTRE, 1f),
        Source(-30f, ListeningLayout.Role.FRONT, 1f),
        Source(30f, ListeningLayout.Role.FRONT, 1f),
    ) else layout.map { speaker ->
        Source(speaker.azimuth, speaker.role, when (speaker.role) {
            ListeningLayout.Role.FRONT -> 1f
            ListeningLayout.Role.CENTRE -> MINUS_3DB
            ListeningLayout.Role.SURROUND -> MINUS_3DB
            ListeningLayout.Role.LFE -> 0.5f
        })
    }

    /** Multichannel sums can exceed full scale; the limiter catches what this headroom does not. */
    private val master = if (stereo) 1f else MINUS_3DB

    private val delayLength: Int
    private val headShadowK = 2.0 * sampleRate / (2.0 * SPEED_OF_SOUND / HEAD_RADIUS)
    private val rearPole = exp(-2.0 * PI * REAR_CUT_HZ / sampleRate).toFloat()
    private val room = Room(sampleRate)
    private val compressor = Compressor(sampleRate)
    private val limiter = Limiter(sampleRate)

    private var yaw = 0f
    private val yawCoefficient = (1.0 - exp(-BLOCK.toDouble() / (YAW_SMOOTHING_S * sampleRate))).toFloat()
    private val scratch = FloatArray(sources.size)

    init {
        val maxDelay = HEAD_RADIUS / SPEED_OF_SOUND * (1 + PI / 2) * sampleRate
        var size = 16
        while (size < maxDelay + 4) size *= 2
        delayLength = size
        sources.forEach { it.history = FloatArray(delayLength) }
    }

    private class Source(val azimuth: Float, val role: ListeningLayout.Role, val gain: Float) {
        lateinit var history: FloatArray
        var write = 0
        /** Depth of the behind-the-head high cut, 0..[REAR_DEPTH]. */
        var rear = 0f
        /** Low-pass state for the rear cut in the panned modes. */
        var rearLow = 0f
        val left = Ear()
        val right = Ear()
    }

    private class Ear {
        /** Interaural delay in samples, ramped toward [targetDelay] by [step] per sample. */
        var delay = Float.NaN
        var targetDelay = 0f
        var step = 0f
        /** Head shadow filter coefficients and state. */
        var b0 = 1f; var b1 = 0f; var a1 = 0f
        var x1 = 0f; var y1 = 0f
        /** Low-pass state for the rear cut. */
        var rearLow = 0f
        /** Gain into this side in the panned modes. */
        var panGain = 0f
    }

    fun reset() {
        sources.forEach { src ->
            src.history.fill(0f); src.write = 0; src.rear = 0f; src.rearLow = 0f
            for (ear in arrayOf(src.left, src.right)) {
                ear.delay = Float.NaN; ear.step = 0f; ear.x1 = 0f; ear.y1 = 0f; ear.rearLow = 0f
            }
        }
        room.reset(); compressor.reset(); limiter.reset()
        yaw = 0f
    }

    /** Snap the smoothed yaw straight to [degrees], as after a seek or a new source. */
    fun jumpYaw(degrees: Float) { yaw = wrap(degrees) }

    /**
     * [input] holds [frames] × [channels] samples; [output] receives [frames] × 2. [targetYaw] is
     * the head's yaw from the screen in degrees, positive when turned right.
     */
    fun render(input: FloatArray, frames: Int, output: FloatArray, settings: ListeningSettings, targetYaw: Float) {
        val s = settings.safe()
        val boost = 10f.pow(s.dialogueBoostDb / 20f)
        var frame = 0
        while (frame < frames) {
            val count = min(BLOCK, frames - frame)
            // Eases back to straight ahead when tracking is turned off, rather than jumping.
            val goal = if (s.usesHeadYaw && targetYaw.isFinite()) targetYaw else 0f
            yaw = wrap(yaw + wrap(goal - yaw) * yawCoefficient)
            prepare(s, yaw, count)
            for (i in 0 until count) {
                val at = (frame + i) * channels
                gather(input, at, boost)
                var l = 0f
                var r = 0f
                when (s.mode) {
                    ListeningMode.HEADPHONES -> {
                        var roomIn = 0f
                        for (k in sources.indices) {
                            val src = sources[k]
                            val x = scratch[k]
                            if (src.role == ListeningLayout.Role.LFE) { l += x; r += x; continue }
                            src.history[src.write] = x
                            l += earSample(src, src.left, i, count)
                            r += earSample(src, src.right, i, count)
                            src.write = (src.write + 1) and (delayLength - 1)
                            roomIn += x
                        }
                        l += room.process(roomIn) * ROOM_MIX
                        r += room.right * ROOM_MIX
                    }
                    ListeningMode.SPEAKERS, ListeningMode.ORIGINAL -> {
                        for (k in sources.indices) {
                            val src = sources[k]
                            var x = scratch[k]
                            if (src.rear > 0f) {
                                src.rearLow = x + rearPole * (src.rearLow - x)
                                x -= src.rear * (x - src.rearLow)
                            }
                            l += x * src.left.panGain
                            r += x * src.right.panGain
                        }
                    }
                }
                l *= master
                r *= master
                if (s.night) {
                    val g = compressor.gain(max(abs(l), abs(r)))
                    l *= g; r *= g
                }
                val g = limiter.gain(max(abs(l), abs(r)))
                output[(frame + i) * 2] = l * g
                output[(frame + i) * 2 + 1] = r * g
            }
            frame += count
        }
    }

    /** Source signals for one frame, with dialogue boost applied, into [scratch]. */
    private fun gather(input: FloatArray, at: Int, boost: Float) {
        if (stereo) {
            val left = input[at]
            val right = input[at + 1]
            val mid = (left + right) * 0.5f
            val side = (left - right) * 0.5f
            scratch[0] = mid * boost
            scratch[1] = side
            scratch[2] = -side
        } else {
            for (k in sources.indices) {
                val src = sources[k]
                val gain = if (src.role == ListeningLayout.Role.CENTRE) src.gain * boost else src.gain
                scratch[k] = input[at + k] * gain
            }
        }
    }

    /** Per-block parameters: each source's direction relative to the head. */
    private fun prepare(s: ListeningSettings, headYaw: Float, count: Int) {
        for (src in sources) {
            val tracked = when {
                s.mode == ListeningMode.ORIGINAL -> false
                s.tracking == HeadTracking.SCREEN -> true
                s.tracking == HeadTracking.DIALOGUE -> src.role == ListeningLayout.Role.CENTRE
                else -> false
            }
            val relative = wrap(src.azimuth - if (tracked) headYaw else 0f)
            val rad = relative * PI / 180.0
            when (s.mode) {
                ListeningMode.HEADPHONES -> {
                    src.rear = (REAR_DEPTH * max(0.0, -cos(rad))).toFloat()
                    shadow(src.left, angleTo(rad, -PI / 2), count)
                    shadow(src.right, angleTo(rad, PI / 2), count)
                }
                ListeningMode.SPEAKERS -> {
                    src.rear = (REAR_DEPTH * max(0.0, -cos(rad))).toFloat()
                    pan(src, (sin(rad) * SPEAKER_SPREAD).coerceIn(-1.0, 1.0), if (abs(relative) > 90f) REAR_GAIN else 1f)
                }
                ListeningMode.ORIGINAL -> {
                    src.rear = 0f
                    // Fixed downmix: left sources to the left, right to the right, centre to both.
                    val (gl, gr) = when {
                        src.role == ListeningLayout.Role.LFE || relative == 0f -> 1f to 1f
                        relative < 0f -> 1f to 0f
                        else -> 0f to 1f
                    }
                    src.left.panGain = gl; src.right.panGain = gr
                }
            }
            if (src.role == ListeningLayout.Role.LFE) { src.rear = 0f; src.left.panGain = 1f; src.right.panGain = 1f }
        }
    }

    /** Centre-preserving pan: 0 sends full level to both sides, ±1 to one side only. */
    private fun pan(src: Source, position: Double, gain: Float) {
        val angle = (position + 1) * PI / 4
        src.left.panGain = (min(1.0, cos(angle) * SQRT2) * gain).toFloat()
        src.right.panGain = (min(1.0, sin(angle) * SQRT2) * gain).toFloat()
    }

    /** Brown–Duda head shadow and interaural delay for a source [theta] radians from the ear's axis. */
    private fun shadow(ear: Ear, theta: Double, count: Int) {
        val alpha = (1 + ALPHA_MIN / 2) + (1 - ALPHA_MIN / 2) * cos(theta / THETA_MIN * PI)
        val k = headShadowK
        val norm = 1 + k
        ear.b0 = ((1 + alpha * k) / norm).toFloat()
        ear.b1 = ((1 - alpha * k) / norm).toFloat()
        ear.a1 = ((1 - k) / norm).toFloat()
        val seconds = HEAD_RADIUS / SPEED_OF_SOUND *
            if (theta < PI / 2) 1 - cos(theta) else 1 + theta - PI / 2
        ear.targetDelay = (seconds * sampleRate).toFloat()
        if (ear.delay.isNaN()) ear.delay = ear.targetDelay
        ear.step = (ear.targetDelay - ear.delay) / count
    }

    private fun earSample(src: Source, ear: Ear, i: Int, count: Int): Float {
        val delay = ear.delay + ear.step
        ear.delay = if (i == count - 1) ear.targetDelay else delay
        val position = src.write - delay
        val whole = kotlin.math.floor(position).toInt()
        val frac = position - whole
        val a = src.history[whole and (delayLength - 1)]
        val b = src.history[(whole + 1) and (delayLength - 1)]
        var x = a + (b - a) * frac
        if (src.rear > 0f) {
            // Pinna shadow for sources behind: blend toward a low-passed copy (state per ear).
            ear.rearLow = x + rearPole * (ear.rearLow - x)
            x -= src.rear * (x - ear.rearLow)
        }
        val y = ear.b0 * x + ear.b1 * ear.x1 - ear.a1 * ear.y1
        ear.x1 = x
        ear.y1 = y
        return y
    }

    /** Short diffuse tail: four-line feedback delay network with damping, decorrelated outputs. */
    private class Room(sampleRate: Int) {
        private val lengths = intArrayOf(1399, 1693, 1997, 2417).map { max(1, it * sampleRate / 48000) }
        private val lines = lengths.map { FloatArray(it) }
        private val positions = IntArray(4)
        private val damp = FloatArray(4)
        private val outs = FloatArray(4)
        private val dampPole = exp(-2.0 * PI * 4500.0 / sampleRate).toFloat()
        private val feedback = lengths.map { 10.0.pow(-3.0 * it / (ROOM_RT60_S * sampleRate)).toFloat() }
        var right = 0f
            private set

        fun reset() {
            lines.forEach { it.fill(0f) }; positions.fill(0); damp.fill(0f); right = 0f
        }

        fun process(input: Float): Float {
            val y0 = lines[0][positions[0]]; val y1 = lines[1][positions[1]]
            val y2 = lines[2][positions[2]]; val y3 = lines[3][positions[3]]
            val sum = (y0 + y1 + y2 + y3) * 0.5f
            outs[0] = y0 - sum; outs[1] = y1 - sum; outs[2] = y2 - sum; outs[3] = y3 - sum // Householder
            for (n in 0 until 4) {
                damp[n] = outs[n] + dampPole * (damp[n] - outs[n])
                lines[n][positions[n]] = input * 0.25f + damp[n] * feedback[n]
                positions[n] = (positions[n] + 1) % lines[n].size
            }
            right = (y0 + y1 - y2 - y3) * 0.5f
            return (y0 - y1 + y2 - y3) * 0.5f
        }
    }

    /** Night listening: 3:1 above −30 dBFS with 6 dB make-up, smoothed in dB. */
    private class Compressor(sampleRate: Int) {
        private val attack = exp(-1.0 / (0.005 * sampleRate)).toFloat()
        private val release = exp(-1.0 / (0.25 * sampleRate)).toFloat()
        private var reductionDb = 0f

        fun reset() { reductionDb = 0f }

        fun gain(peak: Float): Float {
            val level = if (peak > 1e-6f) (20 * ln(peak.toDouble()) / LN10).toFloat() else -120f
            val over = level - NIGHT_THRESHOLD_DB
            val wanted = if (over > 0f) over * (1 - 1 / NIGHT_RATIO) else 0f
            val coefficient = if (wanted > reductionDb) attack else release
            reductionDb = wanted + coefficient * (reductionDb - wanted)
            return 10f.pow((NIGHT_MAKEUP_DB - reductionDb) / 20f)
        }
    }

    /** Never lets a sample past [CEILING]: instant attack, 80 ms release. */
    private class Limiter(sampleRate: Int) {
        private val release = exp(-1.0 / (0.08 * sampleRate)).toFloat()
        private var current = 1f

        fun reset() { current = 1f }

        fun gain(peak: Float): Float {
            current = 1f - release * (1f - current)
            if (peak * current > CEILING) current = CEILING / peak
            return current
        }
    }

    companion object {
        const val BLOCK = 32
        private const val MINUS_3DB = 0.70710677f
        private const val SQRT2 = 1.4142135623730951
        private const val HEAD_RADIUS = 0.0875
        private const val SPEED_OF_SOUND = 343.0
        private const val ALPHA_MIN = 0.1
        private const val THETA_MIN = 150.0 / 180.0 * PI
        private const val REAR_CUT_HZ = 5000.0
        private const val REAR_DEPTH = 0.35
        private const val REAR_GAIN = 0.85f
        private const val SPEAKER_SPREAD = 1.5
        private const val ROOM_MIX = 0.12f
        private const val ROOM_RT60_S = 0.35
        private const val YAW_SMOOTHING_S = 0.04
        private const val NIGHT_THRESHOLD_DB = -30f
        private const val NIGHT_RATIO = 3f
        private const val NIGHT_MAKEUP_DB = 6f
        const val CEILING = 0.98f
        private val LN10 = ln(10.0)

        /** Degrees into −180..180. */
        fun wrap(degrees: Float): Float {
            var d = degrees % 360f
            if (d > 180f) d -= 360f
            if (d < -180f) d += 360f
            return d
        }

        /** Angle in 0..π between a source at [source] and an ear axis at [ear], both radians. */
        private fun angleTo(source: Double, ear: Double): Double {
            var d = abs(source - ear) % (2 * PI)
            if (d > PI) d = 2 * PI - d
            return d
        }
    }
}
