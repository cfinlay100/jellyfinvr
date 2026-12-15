package dev.jellyfinvr

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/** A point in the LOCAL reference space: x right, y up, z forward, origin at the viewer's eyes. */
internal data class P3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: P3) = P3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: P3) = P3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Float) = P3(x * k, y * k, z * k)
}

/** Linear RGB, as the procedural mesh material expects. */
internal data class Rgb(val r: Float, val g: Float, val b: Float)

/** One axis-aligned box of the room. */
internal data class CinemaPart(val name: String, val min: P3, val max: P3, val color: Rgb) {
    val centre get() = (min + max) * 0.5f
    val half get() = (max - min) * 0.5f
}

/** Interior surfaces of the room, in metres. */
internal data class RoomBounds(
    val halfWidth: Float,
    /** The viewer's own riser: their feet are here. */
    val platform: Float,
    /** The main floor in front of the riser, below the screen. */
    val floor: Float,
    val ceiling: Float,
    val front: Float,
    val back: Float,
)

/**
 * A small private cinema built from plain boxes and fitted around the current screen: the viewer sits
 * on a carpeted riser between two pairs of seats, a step drops to the main floor and a low stage, and
 * fabric wall panels carry dim sconces that wash light up and down the side walls.
 *
 * The room grows to clear the picture at any size, distance and recline, so nothing ever sits between
 * the viewer and the screen, the subtitles or the controller panel.
 */
internal object CinemaRoom {
    // The video quad is 3.2 x 1.8 m before scaling (QuestActivity's SCREEN_WIDTH and SCREEN_HEIGHT).
    const val SCREEN_HALF_WIDTH = 1.6f
    const val SCREEN_HALF_HEIGHT = 0.9f

    /** Seated eye height above the viewer's floor. LOCAL space has no floor, so this is assumed. */
    const val EYE_HEIGHT = 1.15f
    const val RISER_HEIGHT = 0.45f
    /** Front edge of the viewer's riser: just past the knees and below the controller panel. */
    const val RISER_EDGE = 0.8f
    const val MIN_HALF_WIDTH = 2.6f
    const val MIN_CEILING = 1.6f
    const val MIN_BACK = -1.8f
    const val SCREEN_GAP = 0.3f
    const val SIDE_MARGIN = 0.8f
    const val CEILING_GAP = 0.4f
    const val FLOOR_GAP = 0.4f
    const val WALL = 0.1f
    const val STAGE_HEIGHT = 0.25f
    const val STAGE_DEPTH = 0.9f

    private const val PANEL_WIDTH = 1.0f
    private const val PANEL_GAP = 0.06f
    private const val PANEL_DEPTH = 0.04f
    private const val SCONCE_HEIGHT = 1.85f
    private const val MAX_SCONCES_PER_WALL = 3
    /** Sconces stay this far behind the front wall, at the edge of vision while watching. */
    private const val SCONCE_FRONT_CLEARANCE = 1.3f
    private val SEAT_CENTRES = listOf(0.85f, 1.49f)
    private const val SEAT_HALF = 0.26f
    private const val ARM_OFFSET = 0.32f
    private const val ARM_HALF = 0.035f

    // Linear RGB. Dark, matte and slightly warm; tune on the headset.
    val WALL_COLOR = Rgb(0.007f, 0.006f, 0.006f)
    val MASKING = Rgb(0.002f, 0.002f, 0.002f)
    val PANEL = Rgb(0.013f, 0.010f, 0.010f)
    val CEILING_COLOR = Rgb(0.004f, 0.004f, 0.004f)
    val CARPET = Rgb(0.008f, 0.005f, 0.006f)
    val RISER_CARPET = Rgb(0.011f, 0.007f, 0.008f)
    val STAGE = Rgb(0.005f, 0.005f, 0.005f)
    val STEP_LIGHT = Rgb(0.28f, 0.14f, 0.05f)
    val SEAT = Rgb(0.018f, 0.0055f, 0.0065f)
    val SEAT_EDGE = Rgb(0.030f, 0.010f, 0.010f)
    val SEAT_BASE = Rgb(0.005f, 0.004f, 0.004f)
    val ARM = Rgb(0.009f, 0.007f, 0.006f)
    /** Light falling on the fabric around a sconce, widest and faintest first: (half width, half height, colour). */
    val WASH = listOf(
        Triple(0.22f, 1.0f, Rgb(0.019f, 0.013f, 0.010f)),
        Triple(0.15f, 0.7f, Rgb(0.030f, 0.019f, 0.012f)),
        Triple(0.08f, 0.4f, Rgb(0.055f, 0.033f, 0.018f)),
    )
    val FIXTURE = Rgb(0.012f, 0.009f, 0.006f)
    val LAMP = Rgb(1.0f, 0.62f, 0.30f)

    /** Corners of the video quad as QuestActivity places it while watching. */
    fun screenCorners(layout: ScreenLayout): List<P3> =
        quadCorners(-layout.elevation, layout.distance,
            SCREEN_HALF_WIDTH * layout.widthScale, SCREEN_HALF_HEIGHT * layout.heightScale)

    /** Corners of the controller panel for [collapsed], from [ScreenLayout.controlsPlacement]. */
    fun controlsCorners(layout: ScreenLayout, collapsed: Boolean): List<P3> {
        val p = layout.controlsPlacement(collapsed)
        return quadCorners(p.pitch, p.distance,
            0.5f * ScreenLayout.CONTROLS_WIDTH * p.scale, 0.5f * ScreenLayout.CONTROLS_HEIGHT * p.scale)
    }

    /** A quad at [distance] pitched down by [pitch] degrees about the eye, facing it. */
    private fun quadCorners(pitch: Float, distance: Float, halfWidth: Float, halfHeight: Float): List<P3> {
        val a = Math.toRadians(pitch.toDouble())
        val centre = P3(0f, (-distance * sin(a)).toFloat(), (distance * cos(a)).toFloat())
        val up = P3(0f, cos(a).toFloat(), sin(a).toFloat())
        return listOf(-1f, 1f).flatMap { sx -> listOf(-1f, 1f).map { sy ->
            centre + P3(sx * halfWidth, 0f, 0f) + up * (sy * halfHeight)
        } }
    }

    fun bounds(layout: ScreenLayout): RoomBounds {
        val screen = screenCorners(layout.clamped())
        val platform = -EYE_HEIGHT
        return RoomBounds(
            halfWidth = max(MIN_HALF_WIDTH, screen.maxOf { it.x } + SIDE_MARGIN),
            platform = platform,
            floor = min(platform - RISER_HEIGHT, screen.minOf { it.y } - FLOOR_GAP),
            ceiling = max(MIN_CEILING, screen.maxOf { it.y } + CEILING_GAP),
            front = max(layout.clamped().distance, screen.maxOf { it.z }) + SCREEN_GAP,
            back = min(MIN_BACK, screen.minOf { it.z } - SCREEN_GAP),
        )
    }

    fun parts(layout: ScreenLayout): List<CinemaPart> {
        val b = bounds(layout)
        val out = ArrayList<CinemaPart>(96)
        fun box(name: String, x0: Float, x1: Float, y0: Float, y1: Float, z0: Float, z1: Float, c: Rgb) {
            out += CinemaPart(name, P3(min(x0, x1), min(y0, y1), min(z0, z1)), P3(max(x0, x1), max(y0, y1), max(z0, z1)), c)
        }
        val w = b.halfWidth
        val outer = w + WALL

        // Shell.
        box("floor", -outer, outer, b.floor - WALL, b.floor, b.back - WALL, b.front + WALL, CARPET)
        box("ceiling", -outer, outer, b.ceiling, b.ceiling + WALL, b.back - WALL, b.front + WALL, CEILING_COLOR)
        box("front wall", -w, w, b.floor, b.ceiling, b.front, b.front + WALL, MASKING)
        box("back wall", -w, w, b.floor, b.ceiling, b.back - WALL, b.back, WALL_COLOR)
        for (side in SIDES) box("wall $side", side * w, side * outer, b.floor, b.ceiling, b.back, b.front, WALL_COLOR)

        // The viewer's riser, its lit nosing, and a low stage under the screen.
        box("riser", -w, w, b.floor, b.platform, b.back, RISER_EDGE, RISER_CARPET)
        box("step light", -(w - 0.3f), w - 0.3f, b.platform - 0.035f, b.platform - 0.02f,
            RISER_EDGE, RISER_EDGE + 0.008f, STEP_LIGHT)
        box("stage", -w, w, b.floor, b.floor + STAGE_HEIGHT, b.front - STAGE_DEPTH, b.front, STAGE)

        // Fabric panels on both side walls; the darker wall shows through the joints.
        val z0 = b.back + 0.2f
        val z1 = b.front - 0.2f
        val count = max(1, ((z1 - z0 + PANEL_GAP) / (PANEL_WIDTH + PANEL_GAP)).roundToInt())
        val width = (z1 - z0 - (count - 1) * PANEL_GAP) / count
        val panelBottom = b.platform + 0.1f
        val panelTop = b.ceiling - 0.3f
        val panelCentres = (0 until count).map { z0 + it * (width + PANEL_GAP) + width / 2 }
        for (side in SIDES) for ((i, zc) in panelCentres.withIndex()) {
            box("panel $side.$i", side * w, side * (w - PANEL_DEPTH), panelBottom, panelTop, zc - width / 2, zc + width / 2, PANEL)
        }

        // Sconces on panel faces, away from the screen, washing light up and down the fabric.
        val lampY = min(b.platform + SCONCE_HEIGHT, panelTop - 0.3f)
        val sconceZ = panelCentres.filter { it < b.front - SCONCE_FRONT_CLEARANCE }.takeLast(MAX_SCONCES_PER_WALL)
        val face = w - PANEL_DEPTH
        for (side in SIDES) for ((i, zc) in sconceZ.withIndex()) {
            val tag = "$side.$i"
            // Stepped layers fake the falloff of light grazing up and down the fabric, clipped to the panel.
            for ((layer, wash) in WASH.withIndex()) {
                val (halfWidth, halfHeight, color) = wash
                val proud = 0.004f * (layer + 1)
                box("wash $tag.$layer", side * face, side * (face - proud), max(panelBottom, lampY - halfHeight),
                    min(panelTop, lampY + halfHeight), zc - halfWidth, zc + halfWidth, color)
            }
            box("sconce $tag", side * face, side * (face - 0.07f), lampY - 0.14f, lampY + 0.14f, zc - 0.05f, zc + 0.05f, FIXTURE)
            for (end in SIDES) {
                val edge = lampY + end * 0.14f
                box("lamp $tag.$end", side * (face - 0.01f), side * (face - 0.06f), edge, edge + end * 0.015f,
                    zc - 0.04f, zc + 0.04f, LAMP)
            }
        }

        // Two seats either side of the viewer, who has the wide seat in the middle of the row.
        val seat = b.platform
        val seats = SEAT_CENTRES.filter { it + ARM_OFFSET + ARM_HALF < w - 0.2f }
        for (side in SIDES) for (centre in seats) {
            val cx = side * centre
            val tag = "$side.$centre"
            box("seat base $tag", cx - SEAT_HALF + 0.04f, cx + SEAT_HALF - 0.04f, seat, seat + 0.25f, -0.2f, 0.2f, SEAT_BASE)
            box("seat cushion $tag", cx - SEAT_HALF, cx + SEAT_HALF, seat + 0.25f, seat + 0.47f, -0.28f, 0.28f, SEAT)
            box("seat back $tag", cx - SEAT_HALF, cx + SEAT_HALF, seat + 0.3f, seat + 1.0f, -0.45f, -0.28f, SEAT)
            box("seat top $tag", cx - SEAT_HALF, cx + SEAT_HALF, seat + 1.0f, seat + 1.03f, -0.45f, -0.28f, SEAT_EDGE)
        }
        // Neighbouring seats share an armrest; the viewer's own seat has none to clash with their hands.
        val arms = seats.flatMap { listOf(it - ARM_OFFSET, it + ARM_OFFSET) }.distinctBy { (it * 100).roundToInt() }
        for (side in SIDES) for (ax in arms) {
            box("arm $side.$ax", side * ax - ARM_HALF, side * ax + ARM_HALF, seat, seat + 0.64f, -0.42f, 0.30f, ARM)
        }
        return out
    }

    private val SIDES = listOf(-1f, 1f)
}
