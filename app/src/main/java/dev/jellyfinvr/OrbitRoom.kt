package dev.jellyfinvr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Open sky in tracking space. A screen refit must never move the horizon or the stars. */
internal object OrbitRoom {
    fun parts(brightness: Int): List<CinemaPart> {
        val level = CinemaRoom.level(brightness)
        val extentStars = P3(StarField.RADIUS, StarField.RADIUS, StarField.RADIUS)
        val stars = CinemaPart("orbit stars", extentStars * -1f, extentStars, Rgb(1f,1f,1f),
            skin = Skin.STARS, gain = .32f + .68f * level)
        return SkyLayer.entries.map { layer ->
            val extent = P3(layer.radius, layer.radius, layer.radius)
            val light = layer.dark + (layer.bright - layer.dark) * level
            CinemaPart("orbit ${layer.name}", extent * -1f, extent, Rgb(light, light, light),
                skin = layer.skin, gain = light)
        } + stars
    }
}

/** Planet patches use angular distance from their centre, avoiding stretching at the poles. */
internal enum class SkyLayer(
    val skin: Skin, val radius: Float, val dark: Float, val bright: Float,
    yaw: Double, pitch: Double, private val span: Double, val columns: Int, val rows: Int,
) {
    SKY(Skin.GALAXY, 48f, .27f, 1f, 0.0, 0.0, 360.0, 128, 64),
    EARTH(Skin.EARTH, 26f, .09f, .96f, -19.0, -71.0, 134.0, 72, 72),
    SATURN(Skin.RINGS, 36f, .12f, .98f, 69.0, 13.0, 58.0, 48, 48);

    private val az = Math.toRadians(yaw)
    private val el = Math.toRadians(pitch)
    private val forward = direction(az, el)
    private val right = direction(az + PI/2, 0.0)
    private val up = direction(az, el + PI/2)

    private fun direction(yaw: Double, pitch: Double) = P3(
        (sin(yaw) * cos(pitch)).toFloat(), sin(pitch).toFloat(), (cos(yaw) * cos(pitch)).toFloat())

    fun point(u: Float, v: Float): P3 {
        if (skin == Skin.GALAXY) return direction((u - .5) * 2 * PI, (.5 - v) * PI) * radius
        val x = u - .5
        val y = .5 - v
        val r = sqrt(x*x + y*y)
        if (r == 0.0) return forward * radius
        val angle = Math.toRadians(span) * r
        val tangent = right * (x/r).toFloat() + up * (y/r).toFloat()
        return (forward * cos(angle).toFloat() + tangent * sin(angle).toFloat()) * radius
    }

    fun opacity(u: Float, v: Float): Float {
        if (skin == Skin.GALAXY) return 1f
        val x = u - .5f
        val y = .5f - v
        // Keep the opaque night side. Fade only the surrounding black margin into the star field.
        val d = if (skin == Skin.EARTH) sqrt(x*x + y*y) else {
            val a = .922f*x + .388f*y
            val b = -.388f*x + .922f*y
            sqrt(a*a + 3.6f*b*b)
        }
        val edge = if (skin == Skin.EARTH) .466f else .49f
        return ((edge - d) / .085f).coerceIn(0f, 1f)
    }
}

/** Fine stars stay sharp between the broad dust lanes of the panorama. One mesh, no per-frame work. */
internal class StarField {
    val points = FloatArray(COUNT * 5 * 3)
    val colors = IntArray(COUNT * 5) { 0xff000000.toInt() }
    val indices = IntArray(COUNT * 24)

    init {
        val random = kotlin.random.Random(81731)
        for (i in 0 until COUNT) {
            val a = 2 * PI * random.nextDouble()
            val y = random.nextDouble(-1.0, 1.0)
            val r = sqrt(1 - y*y)
            val direction = P3((r*sin(a)).toFloat(), y.toFloat(), (r*cos(a)).toFloat())
            val right = P3(cos(a).toFloat(), 0f, -sin(a).toFloat())
            val up = P3((-y*sin(a)).toFloat(), r.toFloat(), (-y*cos(a)).toFloat())
            val centre = direction * RADIUS
            val magnitude = random.nextFloat().let { it*it*it }
            val width = .037f + .071f * magnitude
            val intensity = ((.22f + .78f * magnitude) * if (direction.z > .72f) 145 else 250).toInt()
            val warm = random.nextBoolean()
            val red = if (warm) intensity else intensity * 3/4
            val blue = if (warm) intensity * 3/4 else intensity
            val base = i * 5
            colors[base] = (255 shl 24) or (red shl 16) or ((intensity * 9/10) shl 8) or blue
            fun put(index: Int, p: P3) {
                val offset = (base + index) * 3
                points[offset] = p.x
                points[offset + 1] = p.y
                points[offset + 2] = p.z
            }
            put(0, centre)
            put(1, centre + right*width)
            put(2, centre + up*width)
            put(3, centre - right*width)
            put(4, centre - up*width)
            for (j in 0..3) {
                val b = base + 1 + j
                val c = base + 1 + (j+1)%4
                intArrayOf(base,b,c,base,c,b).copyInto(indices, i*24 + j*6)
            }
        }
    }

    companion object {
        const val COUNT = 2400
        const val RADIUS = 42f
    }
}
