package dev.jellyfinvr

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** A point in the LOCAL reference space: x right, y up, z forward, origin at the viewer's eyes. */
internal data class P3(val x: Float, val y: Float, val z: Float) {
    operator fun plus(o: P3) = P3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: P3) = P3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Float) = P3(x * k, y * k, z * k)
    fun dot(o: P3) = x * o.x + y * o.y + z * o.z
    val length get() = sqrt(dot(this))
}

/** Linear RGB, as the procedural mesh material expects. */
internal data class Rgb(val r: Float, val g: Float, val b: Float) {
    operator fun times(k: Float) = Rgb(r * k, g * k, b * k)
    fun clamped() = Rgb(r.coerceIn(0f, 1f), g.coerceIn(0f, 1f), b.coerceIn(0f, 1f))
    val brightest get() = max(r, max(g, b))
}

/**
 * One box of the room, coloured for the current house lights. [min] and [max] bound the box before
 * it is turned by [roll] degrees about the z axis through its centre; only flat wall ornament rolls.
 */
internal data class CinemaPart(val name: String, val min: P3, val max: P3, val color: Rgb, val roll: Float = 0f,
    val skin: Skin? = null, val gain: Float = 1f, val radius: Float = 0f) {
    val centre get() = (min + max) * 0.5f
    val half get() = (max - min) * 0.5f

    /** Axis-aligned bounds of the box as placed, after [roll]. */
    val reach: Pair<P3, P3>
        get() {
            val h = half
            val a = Math.toRadians(roll.toDouble())
            val c = abs(cos(a)).toFloat()
            val s = abs(sin(a)).toFloat()
            val e = P3(c * h.x + s * h.y, s * h.x + c * h.y, h.z)
            return (centre - e) to (centre + e)
        }

    /** Same box, place and turn: only the colour may differ, so the part can be repainted in place. */
    fun sameShape(o: CinemaPart) = name == o.name && min == o.min && max == o.max && roll == o.roll && skin == o.skin && radius == o.radius
}

/** How a box gets its colour, since the headset draws every part unlit. */
internal sealed interface Finish

/** A surface lit by the house lights; [boost] adds light from a lamp right beside it, such as a sconce's glow. */
internal data class Matte(val albedo: Rgb, val boost: Float = 0f) : Finish

/** Something that glows by itself, on one of the room's [Circuit]s. */
internal data class Glow(val color: Rgb, val circuit: Circuit) : Finish

internal enum class Circuit {
    /** Sconces, footlights, coves: dimmed with the house lights but never quite out. */
    HOUSE,
    /** The painted stars overhead, which hold a faint twinkle in the dark. */
    STARS,
    /** Step and aisle lights stay on whatever the house level, as in a real auditorium. */
    SAFETY,
    /** The projection booth ports behind the viewer. */
    BOOTH,
}

/** A box of the room before the house lights colour it. */
internal data class Piece(val name: String, val min: P3, val max: P3, val finish: Finish, val roll: Float = 0f)

/** Interior surfaces of the room, in metres. */
internal data class RoomBounds(
    val halfWidth: Float,
    /** The viewer's own loge: their feet are here. */
    val platform: Float,
    /** The stalls floor in front of and below the loge. */
    val floor: Float,
    val ceiling: Float,
    val front: Float,
    val back: Float,
    /** Half width of the clear opening framed by the curtains, centred on the viewer. */
    val openingHalfWidth: Float,
    /** Top of the clear opening, under the valance. */
    val openingTop: Float,
)

/**
 * A 1920s picture palace fitted around the current screen. Relief and upholstery stay inside the layout bounds.
 *
 * The viewer sits in the front row of a loge between plush velvet seats, looking over a low brass
 * parapet to a row of stalls and the stage. Red velvet curtains are drawn back inside a stepped gold
 * proscenium with fluted pilasters, lit torchères and a sunburst crown. Fabric bays with amber stepped
 * sconces line the walls, and a midnight-blue ceiling with painted stars sits inside a glowing cove.
 *
 * Every box is unlit on the headset, so light is baked into its colour: [parts] takes the house light
 * level and shades each surface from the room's lamps. The room grows to clear the picture at any
 * size, distance and recline, so nothing ever sits between the viewer and the screen, the subtitles or
 * the controller panel; ornament keeps within fixed depths of the walls and ceiling to stay behind it.
 */
internal object CinemaRoom {
    // The video quad is 3.2 x 1.8 m before scaling (QuestActivity's SCREEN_WIDTH and SCREEN_HEIGHT).
    const val SCREEN_HALF_WIDTH = 1.6f
    const val SCREEN_HALF_HEIGHT = 0.9f

    /** Seated eye height above the viewer's floor. LOCAL space has no floor, so this is assumed. */
    const val EYE_HEIGHT = 1.15f
    /** The loge's drop to the stalls. */
    const val RISER_HEIGHT = 0.9f
    /** Front edge of the viewer's loge: just past the knees and below the controller panel. */
    const val RISER_EDGE = 0.8f
    const val MIN_HALF_WIDTH = 3.4f
    const val MIN_CEILING = 2.6f
    const val MIN_BACK = -2.4f
    const val SCREEN_GAP = 0.3f
    const val SIDE_MARGIN = 0.8f
    const val CEILING_GAP = 0.4f
    const val FLOOR_GAP = 0.4f
    const val WALL = 0.1f
    const val STAGE_HEIGHT = 0.25f
    const val STAGE_DEPTH = 0.9f

    /**
     * Nothing on the front wall stands further out than this. The wall is [SCREEN_GAP] beyond the
     * picture, so ornament this shallow stays behind it at every tilt.
     */
    const val FRONT_RELIEF = 0.18f
    /** Ceiling ornament hangs no lower than this; the ceiling clears the picture by [CEILING_GAP]. */
    const val CEILING_RELIEF = 0.24f
    /** Side wall ornament stands out no further than this; the walls clear the picture by [SIDE_MARGIN]. */
    const val SIDE_RELIEF = 0.3f

    /** House lights, 0 (dark, for the film) to 100 (full). The default is warm and welcoming. */
    const val DEFAULT_BRIGHTNESS = 65
    const val MIN_BRIGHTNESS = 0
    const val MAX_BRIGHTNESS = 100

    // Proscenium, outwards and upwards from the clear opening.
    const val MIN_OPENING_HALF_WIDTH = 2.0f
    const val MIN_OPENING_TOP = 1.2f
    private const val OPENING_MARGIN = 0.15f
    private const val CURTAIN_SPAN = 0.45f
    private const val FOLDS = 4
    private const val VALANCE_DROP = 0.4f
    private const val BAND = 0.1f
    private const val BANDS = 3
    private const val PILASTER = 0.4f
    /** From the opening to the side wall: curtains, frame bands, pilaster and a strip of wall. */
    private const val PROSCENIUM_REACH = CURTAIN_SPAN + BANDS * BAND + PILASTER + 0.35f
    private const val RAYS = 7
    private const val RAY_INNER = 0.45f
    private const val RAY_OUTER = 0.95f
    private const val FRIEZE = 0.3f
    /** From the top of the opening to the ceiling: valance, bands, sunburst and frieze. */
    private const val CROWN_REACH = VALANCE_DROP + BANDS * BAND + 0.05f + RAY_OUTER + FRIEZE + 0.05f

    // Walls and ceiling.
    private const val BAY = 1.8f
    private const val MAX_BAYS = 4
    /** Sconces stay this far behind the front wall, towards the edge of vision while watching. */
    private const val SCONCE_FRONT_CLEARANCE = 1.0f
    private const val MAX_SCONCES_PER_WALL = 2
    private const val SOFFIT = 0.6f

    // Seats.
    private val LOGE_SEATS = listOf(0.85f, 1.49f)
    private const val SEAT_HALF = 0.26f
    private const val ARM_OFFSET = 0.32f
    private const val ARM_HALF = 0.035f
    private const val STALLS_PITCH = 0.9f
    private const val STALLS_DEPTH = 0.62f
    private const val STALLS_BACK = 0.95f
    private const val MAX_STALL_ROWS = 2
    private const val AISLE = 1.4f
    private const val AISLE_HALF = 0.42f
    private val PARAPET_HEIGHTS = listOf(0.14f, 0.1f, 0.06f, 0.03f)

    // Materials, in linear RGB as they look under full house lights.
    val VELVET = Rgb(0.50f, 0.032f, 0.038f)
    val VELVET_FOLD = Rgb(0.24f, 0.014f, 0.018f)
    val DAMASK = Rgb(0.34f, 0.045f, 0.05f)
    val PLASTER = Rgb(0.20f, 0.07f, 0.05f)
    val GOLD = Rgb(0.90f, 0.60f, 0.22f)
    val BRONZE = Rgb(0.42f, 0.24f, 0.09f)
    val BRASS = Rgb(0.80f, 0.56f, 0.26f)
    val WOOD = Rgb(0.11f, 0.045f, 0.025f)
    val CARPET = Rgb(0.26f, 0.025f, 0.032f)
    val RUNNER = Rgb(0.36f, 0.10f, 0.04f)
    val SEAT = Rgb(0.46f, 0.03f, 0.035f)
    val SEAT_ROLL = Rgb(0.58f, 0.05f, 0.05f)
    val MIDNIGHT = Rgb(0.03f, 0.05f, 0.12f)
    /** Black velvet around the picture: the darkest surface at any house level. */
    val MASKING = Rgb(0.012f, 0.011f, 0.011f)

    // Lamps.
    // Lamps run hot so they clip to a glowing amber at the default level.
    val AMBER = Rgb(1.2f, 0.62f, 0.2f)
    val FOOTLIGHT = Rgb(1.2f, 0.8f, 0.45f)
    val COVE = Rgb(1.2f, 0.6f, 0.22f)
    val STAR = Rgb(1.0f, 0.92f, 0.75f)
    val BOOTH_PORT = Rgb(0.9f, 0.72f, 0.45f)
    val STEP_LIGHT = Rgb(0.30f, 0.15f, 0.055f)

    /** Screen spill: what the surfaces still show with the house lights out. */
    private const val SPILL = 0.03f
    /** Even fill from the house lights, before any lamp's own pool of light. */
    private const val AMBIENT = 0.3f
    /** Colour of the house lights' fill and of the lamps' own pools: incandescent, so warm and warmer. */
    private val FILL_TINT = Rgb(1.0f, 0.9f, 0.78f)
    private val LAMP_TINT = Rgb(1.0f, 0.66f, 0.36f)

    fun level(brightness: Int) = brightness.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS) / 100f

    /** How bright a lamp on [circuit] glows at house level [t] (0..1). */
    fun circuitLevel(circuit: Circuit, t: Float): Float = when (circuit) {
        Circuit.HOUSE -> 0.06f + 0.94f * sqrt(t)
        Circuit.STARS -> 0.45f + 0.55f * t
        Circuit.SAFETY -> 1f
        Circuit.BOOTH -> 0.45f + 0.25f * t
    }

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
        val l = layout.clamped()
        val screen = screenCorners(l)
        val platform = -EYE_HEIGHT
        val front = max(l.distance, screen.maxOf { it.z }) + SCREEN_GAP
        // The opening frames the picture as it stands upright, so a reclined screen keeps the same stage.
        val upright = front / l.distance
        val openingHalfWidth = max(MIN_OPENING_HALF_WIDTH, SCREEN_HALF_WIDTH * l.widthScale * upright + OPENING_MARGIN)
        val openingTop = max(MIN_OPENING_TOP, SCREEN_HALF_HEIGHT * l.heightScale * upright + OPENING_MARGIN)
        return RoomBounds(
            halfWidth = maxOf(MIN_HALF_WIDTH, screen.maxOf { it.x } + SIDE_MARGIN, openingHalfWidth + PROSCENIUM_REACH),
            platform = platform,
            floor = min(platform - RISER_HEIGHT, screen.minOf { it.y } - FLOOR_GAP),
            ceiling = maxOf(MIN_CEILING, screen.maxOf { it.y } + CEILING_GAP, openingTop + CROWN_REACH),
            front = front,
            back = min(MIN_BACK, screen.minOf { it.z } - SCREEN_GAP),
            openingHalfWidth = openingHalfWidth,
            openingTop = openingTop,
        )
    }

    /** The room fitted to [layout], coloured for house lights at [brightness] (0..100). */
    fun parts(layout: ScreenLayout, brightness: Int = DEFAULT_BRIGHTNESS): List<CinemaPart> {
        val design = design(layout)
        val t = level(brightness)
        return design.pieces.map { piece ->
            val color = when (val f = piece.finish) {
                is Glow -> f.color * circuitLevel(f.circuit, t)
                is Matte -> {
                    val centre = (piece.min + piece.max) * 0.5f
                    val pools = f.boost + design.lights.sumOf { it.at(centre).toDouble() }.toFloat()
                    fun lit(albedo: Float, fill: Float, lamp: Float) = albedo * (SPILL + t * (AMBIENT * fill + pools * lamp))
                    Rgb(lit(f.albedo.r, FILL_TINT.r, LAMP_TINT.r), lit(f.albedo.g, FILL_TINT.g, LAMP_TINT.g),
                        lit(f.albedo.b, FILL_TINT.b, LAMP_TINT.b))
                }
            }
            val name = piece.name
            val skin = when {
                name.startsWith("panel ") && !name.startsWith("panel frame") -> Skin.TAPESTRY
                name.startsWith("curtain ") || name.startsWith("portiere ") -> Skin.DRAPE
                name == "valance" || name.startsWith("swag ") -> Skin.VALANCE
                name == "ceiling" -> Skin.CEILING
                name == "floor" || name == "loge" -> Skin.CARPET
                name == "surround top" || name == "band 1 top" -> Skin.FRIEZE
                name.startsWith("surround ") -> Skin.DRAPE
                name == "back panel" -> Skin.BACK
                name.startsWith("wainscot ") -> Skin.WOOD
                name.startsWith("pilaster ") || name.startsWith("band 0 ") && !name.endsWith("top") -> Skin.BRASS
                name.startsWith("seat back ") || name.startsWith("stalls back ") -> Skin.SEAT
                else -> null
            }
            val radius = when {
                skin == Skin.SEAT || name.startsWith("seat cushion") -> .075f
                name.startsWith("seat top") || name.startsWith("arm ") -> .025f
                name.startsWith("sconce ") || name.startsWith("torch ") -> .035f
                name.startsWith("star ") || name.startsWith("band ") || name.startsWith("parapet rail") -> .014f
                name.startsWith("medallion") -> .08f
                else -> 0f
            }
            val gain = when (skin) {
                Skin.CEILING -> .04f + .62f * t
                Skin.FRIEZE, Skin.BACK -> .035f + .55f * t
                Skin.CARPET, Skin.WOOD -> .06f + .82f * t
                Skin.SEAT -> .06f + .8f * t
                null -> 1f
                else -> .07f + .93f * t
            }
            CinemaPart(name, piece.min, piece.max, color.clamped(), piece.roll, skin, gain, radius)
        }
    }

    /** The room's boxes and what they are made of, before the house lights colour them. */
    fun pieces(layout: ScreenLayout): List<Piece> = design(layout).pieces

    /** A lamp's pool of light along the segment [a]–[b], fading over [reach] metres. */
    private class Light(val a: P3, val b: P3, val strength: Float, val reach: Float) {
        fun at(p: P3): Float {
            val ab = b - a
            val len2 = ab.dot(ab)
            val k = if (len2 < 1e-6f) 0f else ((p - a).dot(ab) / len2).coerceIn(0f, 1f)
            val d = (p - (a + ab * k)).length / reach
            return strength / (1f + d * d)
        }
    }

    private class Design(val pieces: List<Piece>, val lights: List<Light>)

    private fun design(layout: ScreenLayout): Design {
        val l = layout.clamped()
        val b = bounds(l)
        val out = ArrayList<Piece>(192)
        val lights = ArrayList<Light>(16)

        val w = b.halfWidth
        val outer = w + WALL
        val f = b.front
        val c = b.ceiling
        val back = b.back
        val floor = b.floor

        fun box(name: String, x0: Float, x1: Float, y0: Float, y1: Float, z0: Float, z1: Float, finish: Finish, roll: Float = 0f) {
            out += Piece(name, P3(min(x0, x1), min(y0, y1), min(z0, z1)), P3(max(x0, x1), max(y0, y1), max(z0, z1)), finish, roll)
        }
        /** On the front wall, standing [depth] towards the viewer. */
        fun onFront(name: String, x0: Float, x1: Float, y0: Float, y1: Float, depth: Float, finish: Finish) =
            box(name, x0, x1, y0, y1, f - min(depth, FRONT_RELIEF), f, finish)
        /** On side wall [side] (-1 left, 1 right), standing [depth] into the room. */
        fun onSide(side: Float, name: String, z0: Float, z1: Float, y0: Float, y1: Float, depth: Float, finish: Finish) =
            box(name, side * w, side * (w - min(depth, SIDE_RELIEF)), y0, y1, z0, z1, finish)
        fun onBack(name: String, x0: Float, x1: Float, y0: Float, y1: Float, depth: Float, finish: Finish) =
            box(name, x0, x1, y0, y1, back, back + depth, finish)
        fun overhead(name: String, x0: Float, x1: Float, z0: Float, z1: Float, drop: Float, finish: Finish) =
            box(name, x0, x1, c - min(drop, CEILING_RELIEF), c, z0, z1, finish)
        fun light(a: P3, b2: P3 = a, strength: Float, reach: Float) {
            lights += Light(a, b2, strength, reach)
        }

        // Shell. The front wall is black masking, seen only inside the curtains.
        box("floor", -outer, outer, floor - WALL, floor, back - WALL, f + WALL, Matte(CARPET))
        box("ceiling", -outer, outer, c, c + WALL, back - WALL, f + WALL, Matte(MIDNIGHT))
        box("front wall", -w, w, floor, c, f, f + WALL, Matte(MASKING))
        box("back wall", -w, w, floor, c, back - WALL, back, Matte(PLASTER))
        for (side in SIDES) box("wall ${tag(side)}", side * w, side * outer, floor, c, back, f, Matte(PLASTER))

        // --- Proscenium ---
        val stageTop = floor + STAGE_HEIGHT
        val w0 = b.openingHalfWidth
        val t0 = b.openingTop
        val xi = w0 + CURTAIN_SPAN // inside edge of the gold frame
        val yi = t0 + VALANCE_DROP
        val xo = xi + BANDS * BAND // pilasters start here
        val yb = yi + BANDS * BAND // top of the frame

        // House curtains, drawn back in heavy folds and caught with a gold tie-back.
        val foldWidth = CURTAIN_SPAN / FOLDS
        for (side in SIDES) {
            for (i in 0 until FOLDS) {
                val lit = i % 2 == 0
                onFront("curtain ${tag(side)}.$i", side * (w0 + i * foldWidth), side * (w0 + (i + 1) * foldWidth),
                    stageTop, yi, 0.09f, Matte(if (lit) VELVET else VELVET_FOLD))
            }
            val tie = stageTop + 0.36f * (t0 - stageTop)
            onFront("tieback ${tag(side)}", side * (w0 - 0.02f), side * xi, tie, tie + 0.06f, 0.1f, Matte(GOLD))
        }
        // Valance with a scalloped hem: a centre swag and one at each end, over a gold fringe.
        onFront("valance", -xi, xi, t0 + 0.1f, yi, 0.11f, Matte(VELVET))
        onFront("valance fringe", -xi, xi, t0 + 0.07f, t0 + 0.11f, 0.105f, Matte(GOLD))
        onFront("swag centre", -0.6f, 0.6f, t0, t0 + 0.1f, 0.11f, Matte(VELVET))
        for (side in SIDES) onFront("swag ${tag(side)}", side * (xi - 0.9f), side * xi, t0, t0 + 0.1f, 0.11f, Matte(VELVET))

        // Three stepped frame bands, the outermost standing proudest.
        for (k in 0 until BANDS) {
            val depth = 0.12f + 0.025f * k
            val finish = Matte(if (k == 1) BRONZE else GOLD)
            for (side in SIDES) onFront("band $k ${tag(side)}", side * (xi + k * BAND), side * (xi + (k + 1) * BAND),
                stageTop, yi + (k + 1) * BAND, depth, finish)
            onFront("band $k top", -(xi + (k + 1) * BAND), xi + (k + 1) * BAND, yi + k * BAND, yi + (k + 1) * BAND, depth, finish)
        }

        // Fluted pilasters with stepped capitals, each crowned by a glowing torchère.
        for (side in SIDES) {
            val x0 = xo
            val x1 = xo + PILASTER
            val mid = (x0 + x1) / 2
            val capital = yb
            onFront("pilaster ${tag(side)}", side * x0, side * x1, stageTop, capital, 0.1f, Matte(BRONZE))
            onFront("plinth ${tag(side)}", side * (x0 - 0.03f), side * (x1 + 0.03f), stageTop, stageTop + 0.35f, 0.14f, Matte(BRONZE))
            onFront("flute ${tag(side)}", side * (mid - 0.04f), side * (mid + 0.04f), stageTop + 0.35f, capital, 0.12f, Matte(GOLD))
            onFront("capital ${tag(side)}", side * (x0 - 0.02f), side * (x1 + 0.02f), capital, capital + 0.1f, 0.14f, Matte(GOLD))
            onFront("abacus ${tag(side)}", side * (x0 - 0.05f), side * (x1 + 0.05f), capital + 0.1f, capital + 0.18f, 0.16f, Matte(BRONZE))
            onFront("torch ${tag(side)}", side * (mid - 0.1f), side * (mid + 0.1f), capital + 0.18f, capital + 0.32f, 0.15f, Glow(AMBER, Circuit.HOUSE))
            light(P3(side * mid, capital + 0.3f, f - 0.3f), strength = 0.7f, reach = 0.9f)
        }

        // Stepped crown over the frame, with a sunburst fanning out behind it.
        val crown = listOf(Triple(1.1f, 0.14f, BRONZE), Triple(0.7f, 0.16f, GOLD), Triple(0.35f, 0.18f, GOLD))
        for ((j, tier) in crown.withIndex()) {
            val (half, depth, color) = tier
            onFront("crown $j", -half, half, yb + j * 0.12f, yb + (j + 1) * 0.12f, depth, Matte(color))
        }
        onFront("crown jewel", -0.08f, 0.08f, yb + 0.36f, yb + 0.44f, 0.18f, Glow(AMBER, Circuit.HOUSE))
        val sun = P3(0f, yb + 0.05f, 0f)
        for (i in 0 until RAYS) {
            val angle = -67.5f + i * (135f / (RAYS - 1)) // clockwise from straight up
            val a = Math.toRadians(angle.toDouble())
            val r = (RAY_INNER + RAY_OUTER) / 2
            val cx = (sun.x + r * sin(a)).toFloat()
            val cy = (sun.y + r * cos(a)).toFloat()
            val half = (RAY_OUTER - RAY_INNER) / 2
            val ray = if (abs(i - RAYS / 2) % 2 == 0) GOLD else BRASS
            box("ray $i", cx - 0.035f, cx + 0.035f, cy - half, cy + half, f - 0.03f, f, Matte(ray), roll = 0f - angle)
        }
        // A light under the crown keeps the gold warm.
        light(P3(0f, yb + 0.6f, f - 0.6f), strength = 0.5f, reach = 1.0f)

        // Damask wall around the proscenium.
        for (side in SIDES) onFront("surround ${tag(side)}", side * (xo + PILASTER), side * w, floor, c, 0.01f, Matte(DAMASK))
        onFront("surround top", -(xo + PILASTER), xo + PILASTER, yb, c, 0.01f, Matte(DAMASK))

        // Stage with a gold nosing and footlights washing up the curtains.
        val stageFront = f - STAGE_DEPTH
        box("stage", -w, w, floor, stageTop, stageFront, f, Matte(WOOD))
        box("stage nosing", -w, w, stageTop - 0.06f, stageTop, stageFront - 0.02f, stageFront + 0.03f, Matte(GOLD))
        box("footlights", -xi, xi, stageTop, stageTop + 0.03f, stageFront + 0.06f, stageFront + 0.12f, Glow(FOOTLIGHT, Circuit.HOUSE))
        light(P3(-xi, stageTop + 0.05f, stageFront + 0.1f), P3(xi, stageTop + 0.05f, stageFront + 0.1f), strength = 0.9f, reach = 0.8f)

        // --- Walls ---
        val dado = b.platform + 0.25f
        val frieze = c - FRIEZE
        for (side in SIDES) {
            onSide(side, "wainscot ${tag(side)}", back, f, floor, dado, 0.03f, Matte(WOOD))
            onSide(side, "dado ${tag(side)}", back, f, dado - 0.02f, dado + 0.03f, 0.05f, Matte(BRASS))
            onSide(side, "frieze ${tag(side)}", back, f, frieze, c, 0.06f, Matte(GOLD))
        }
        onFront("frieze front", -w, w, frieze, c, 0.06f, Matte(GOLD))
        onBack("frieze back", -w, w, frieze, c, 0.06f, Matte(GOLD))

        // Bays of framed damask between slim pilasters along each side wall.
        val z0 = back + 0.1f
        val z1 = f - 0.1f
        val bays = ((z1 - z0) / BAY).roundToInt().coerceIn(2, MAX_BAYS)
        val bay = (z1 - z0) / bays
        val panelBottom = dado + 0.25f
        val panelTop = frieze - 0.25f
        val bayCentres = (0 until bays).map { z0 + (it + 0.5f) * bay }
        val lampY = panelBottom + .24f * (panelTop - panelBottom)
        val sconces = bayCentres.filter { it < f - SCONCE_FRONT_CLEARANCE }.takeLast(MAX_SCONCES_PER_WALL)
        for (side in SIDES) {
            for (i in 1 until bays) {
                val z = z0 + i * bay
                onSide(side, "wall pilaster ${tag(side)}.$i", z - 0.11f, z + 0.11f, dado + 0.03f, frieze, 0.08f, Matte(BRONZE))
            }
            for ((i, zc) in bayCentres.withIndex()) {
                val half = bay / 2 - 0.22f
                onSide(side, "panel frame ${tag(side)}.$i", zc - half - 0.05f, zc + half + 0.05f, panelBottom - 0.05f, panelTop + 0.05f, 0.025f, Matte(GOLD))
                onSide(side, "panel ${tag(side)}.$i", zc - half, zc + half, panelBottom, panelTop, 0.035f, Matte(DAMASK))
            }
            // Stepped amber uplighters, each throwing a fan of light up the damask.
            for ((i, zc) in sconces.withIndex()) {
                val id = "${tag(side)}.$i"
                val face = 0.035f
                // Light falloff is baked into the tapestry behind each fixture.
                onSide(side, "sconce plate $id", zc - 0.09f, zc + 0.09f, lampY - 0.4f, lampY + 0.12f, face + 0.03f, Matte(BRASS))
                for (tier in 0..2) {
                    val half = 0.05f + 0.045f * tier
                    val y = lampY - 0.27f + tier * 0.09f
                    onSide(side, "sconce $id.$tier", zc - half, zc + half, y, y + 0.09f, face + 0.08f + 0.04f * tier,
                        Glow(AMBER * (0.7f + 0.15f * tier), Circuit.HOUSE))
                }
                light(P3(side * (w - 0.25f), lampY, zc), strength = 0.8f, reach = 0.8f)
            }
        }

        // Back wall: a framed panel, a curtained doorway under a stepped lintel, and the projection booth's ports.
        onBack("back frame", -(w - 0.65f), w - 0.65f, b.platform + 0.35f, frieze - 0.3f, 0.025f, Matte(GOLD))
        onBack("back panel", -(w - 0.7f), w - 0.7f, b.platform + 0.4f, frieze - 0.35f, 0.035f, Matte(DAMASK))
        val door = b.platform + 2.2f
        for (side in SIDES) onBack("portiere ${tag(side)}", 0f, side * 0.55f, b.platform, door, if (side < 0) 0.09f else 0.06f,
            Matte(VELVET))
        onBack("lintel", -0.75f, 0.75f, door, door + 0.16f, 0.1f, Matte(GOLD))
        for (side in SIDES) onBack("booth port ${tag(side)}", side * 0.3f, side * 0.6f, frieze - 0.75f, frieze - 0.55f, 0.06f,
            Glow(BOOTH_PORT, Circuit.BOOTH))

        // --- Ceiling ---
        // A stepped soffit holds a glowing cove around a midnight sky with a gold medallion and painted stars.
        val fx = w - SOFFIT
        val fz0 = back + SOFFIT
        val fz1 = f - SOFFIT
        overhead("soffit front", -w, w, fz1, f, 0.16f, Matte(BRONZE))
        overhead("soffit back", -w, w, back, fz0, 0.16f, Matte(BRONZE))
        for (side in SIDES) overhead("soffit ${tag(side)}", side * w, side * fx, fz0, fz1, 0.16f, Matte(BRONZE))
        val coveY = c - 0.03f
        overhead("cove front", -fx, fx, fz1 - 0.02f, fz1, 0.12f, Glow(COVE, Circuit.HOUSE))
        overhead("cove back", -fx, fx, fz0, fz0 + 0.02f, 0.12f, Glow(COVE, Circuit.HOUSE))
        for (side in SIDES) overhead("cove ${tag(side)}", side * fx, side * (fx - 0.02f), fz0 + 0.02f, fz1 - 0.02f, 0.12f, Glow(COVE, Circuit.HOUSE))
        light(P3(-fx, coveY, fz1), P3(fx, coveY, fz1), strength = 0.5f, reach = 0.7f)
        light(P3(-fx, coveY, fz0), P3(fx, coveY, fz0), strength = 0.5f, reach = 0.7f)
        for (side in SIDES) light(P3(side * fx, coveY, fz0), P3(side * fx, coveY, fz1), strength = 0.5f, reach = 0.7f)

        val mz = (fz0 + fz1) / 2
        val medallion = listOf(Triple(0.32f, 0.06f, GOLD), Triple(0.24f, 0.12f, BRONZE))
        for ((j, tier) in medallion.withIndex()) {
            val (half, drop, color) = tier
            overhead("medallion $j", -half, half, mz - half, mz + half, drop, Matte(color))
        }
        overhead("medallion lamp", -0.15f, 0.15f, mz - 0.15f, mz + 0.15f, 0.18f, Glow(AMBER, Circuit.HOUSE))
        light(P3(0f, c - 0.25f, mz), strength = 0.6f, reach = 1.1f)
        for ((i, star) in STARS.withIndex()) {
            val (u, v, k) = star
            val sx = u * (fx - 0.3f)
            val sz = mz + v * ((fz1 - fz0) / 2 - 0.3f)
            overhead("star $i", sx - 0.014f, sx + 0.014f, sz - 0.014f, sz + 0.014f, 0.02f, Glow(STAR * k, Circuit.STARS))
        }

        // --- Loge ---
        box("loge", -w, w, floor, b.platform, back, RISER_EDGE, Matte(CARPET))
        // A low brass-capped parapet, kept under the controller panel's sight lines however low it sits.
        val sightlines = sightlines(l)
        fun clear(lo: P3, hi: P3) = sightlines.none { (p, q) -> segmentHits(p, q, lo, hi) }
        val parapet = PARAPET_HEIGHTS.firstOrNull {
            clear(P3(-w, b.platform, RISER_EDGE - 0.12f), P3(w, b.platform + it + 0.03f + 0.02f, RISER_EDGE + 0.02f))
        }
        if (parapet != null) {
            box("parapet", -w, w, b.platform, b.platform + parapet, RISER_EDGE - 0.1f, RISER_EDGE, Matte(BRONZE))
            box("parapet rail", -w, w, b.platform + parapet, b.platform + parapet + 0.03f, RISER_EDGE - 0.12f, RISER_EDGE + 0.02f, Matte(BRASS))
        }
        box("step light", -(w - 0.3f), w - 0.3f, b.platform, b.platform + 0.012f, RISER_EDGE - 0.17f, RISER_EDGE - 0.13f,
            Glow(STEP_LIGHT, Circuit.SAFETY))

        // Plush seats either side of the viewer, who has the wide seat in the middle of the row.
        val seat = b.platform
        val seats = LOGE_SEATS.filter { it + ARM_OFFSET + ARM_HALF < w - 0.2f }
        for (side in SIDES) for (centre in seats) {
            val cx = side * centre
            val id = "${tag(side)}.${LOGE_SEATS.indexOf(centre)}"
            box("seat base $id", cx - SEAT_HALF + 0.04f, cx + SEAT_HALF - 0.04f, seat, seat + 0.25f, -0.2f, 0.2f, Matte(WOOD))
            box("seat cushion $id", cx - SEAT_HALF, cx + SEAT_HALF, seat + 0.25f, seat + 0.47f, -0.28f, 0.28f, Matte(SEAT))
            box("seat back $id", cx - SEAT_HALF, cx + SEAT_HALF, seat + 0.3f, seat + 1.0f, -0.45f, -0.28f, Matte(SEAT))
            box("seat top $id", cx - SEAT_HALF, cx + SEAT_HALF, seat + 1.0f, seat + 1.05f, -0.46f, -0.27f, Matte(SEAT_ROLL))
        }
        // Neighbouring seats share an armrest; the viewer's own seat has none to clash with their hands.
        val arms = seats.flatMap { listOf(it - ARM_OFFSET, it + ARM_OFFSET) }.distinctBy { (it * 100).roundToInt() }
        for (side in SIDES) for (ax in arms) {
            box("arm ${tag(side)}.$ax", side * ax - ARM_HALF, side * ax + ARM_HALF, seat, seat + 0.64f, -0.42f, 0.30f, Matte(WOOD))
        }

        // --- Stalls ---
        for (side in SIDES) box("runner ${tag(side)}", side * (AISLE - AISLE_HALF), side * (AISLE + AISLE_HALF),
            floor, floor + 0.005f, RISER_EDGE, stageFront, Matte(RUNNER))
        val sections = listOf(-(AISLE - AISLE_HALF) to (AISLE - AISLE_HALF)) +
            SIDES.map { s -> s * (AISLE + AISLE_HALF) to s * min(w - 0.35f, AISLE + AISLE_HALF + 1.3f) }
        var rows = 0
        var zr = RISER_EDGE + 0.55f
        while (rows < MAX_STALL_ROWS && zr + STALLS_DEPTH <= stageFront - 0.25f) {
            val top = floor + STALLS_BACK
            val row = P3(-w, floor, zr - 0.05f) to P3(w, top + 0.05f, zr + STALLS_DEPTH + 0.05f)
            if (clear(row.first, row.second)) {
                for ((si, section) in sections.withIndex()) {
                    val x0 = min(section.first, section.second)
                    val x1 = max(section.first, section.second)
                    val count = ((x1 - x0) / 0.6f).toInt()
                    if (count < 1) continue
                    val pitch = (x1 - x0) / count
                    box("stalls bench $rows.$si", x0, x1, floor + 0.3f, floor + 0.48f, zr + 0.12f, zr + STALLS_DEPTH, Matte(SEAT))
                    for (n in 0 until count) {
                        val sx = x0 + (n + 0.5f) * pitch
                        box("stalls back $rows.$si.$n", sx - pitch / 2 + 0.03f, sx + pitch / 2 - 0.03f, floor + 0.25f, top,
                            zr, zr + 0.14f, Matte(SEAT_ROLL))
                    }
                }
                for (side in SIDES) {
                    val x = side * (AISLE - AISLE_HALF)
                    box("aisle light $rows.${tag(side)}", x, x + side * 0.03f, floor + 0.12f, floor + 0.2f, zr + 0.3f, zr + 0.4f,
                        Glow(STEP_LIGHT, Circuit.SAFETY))
                }
                rows++
            }
            zr += STALLS_PITCH
        }
        return Design(out, lights)
    }

    /** Every sight line the room must leave clear: to the picture and the controller panel, from a moving head. */
    private fun sightlines(layout: ScreenLayout): List<Pair<P3, P3>> {
        val targets = screenCorners(layout) + controlsCorners(layout, false) + controlsCorners(layout, true)
        return HEAD.flatMap { eye -> targets.map { p ->
            val ray = p - eye
            eye to p + ray * (0.15f / ray.length)
        } }
    }

    /** Slab test for the segment [p]–[q] against the box [lo]–[hi]. */
    private fun segmentHits(p: P3, q: P3, lo: P3, hi: P3): Boolean {
        var t0 = 0f
        var t1 = 1f
        val start = floatArrayOf(p.x, p.y, p.z)
        val delta = floatArrayOf(q.x - p.x, q.y - p.y, q.z - p.z)
        val min = floatArrayOf(lo.x, lo.y, lo.z)
        val max = floatArrayOf(hi.x, hi.y, hi.z)
        for (k in 0..2) {
            if (abs(delta[k]) < 1e-7f) {
                if (start[k] < min[k] || start[k] > max[k]) return false
            } else {
                var a = (min[k] - start[k]) / delta[k]
                var b = (max[k] - start[k]) / delta[k]
                if (a > b) a = b.also { b = a }
                t0 = max(t0, a)
                t1 = min(t1, b)
                if (t0 > t1) return false
            }
        }
        return true
    }

    private val SIDES = listOf(-1f, 1f)
    private fun tag(side: Float) = if (side < 0) "left" else "right"
    /** Where a seated viewer's eyes wander. */
    private val HEAD = listOf(P3(0f, 0f, 0f), P3(-0.12f, 0f, 0f), P3(0.12f, 0f, 0f), P3(0f, 0.06f, 0.06f), P3(0f, -0.06f, -0.06f))
    /** Painted stars: across and along the sky (-1..1) and brightness. */
    private val STARS = listOf(
        Triple(-0.78f, -0.62f, 1.0f), Triple(-0.35f, 0.82f, 0.7f), Triple(0.55f, -0.78f, 0.85f),
        Triple(0.82f, 0.45f, 1.0f), Triple(-0.86f, 0.28f, 0.6f), Triple(0.28f, 0.88f, 0.9f),
        Triple(0.62f, 0.05f, 0.65f), Triple(-0.52f, -0.18f, 0.8f),
    )
}
