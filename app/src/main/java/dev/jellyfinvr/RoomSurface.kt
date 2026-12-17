package dev.jellyfinvr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Baked surfaces use top-left texture coordinates. The local normal points into the room. */
internal enum class Skin(val resource: Int, val axis: Int, val bend: Boolean = false) {
    SEAT(R.drawable.room_seat, 2),
    BRASS(R.drawable.room_brass, 2),
    STARS(0, 2),
    GALAXY(R.drawable.room_galaxy, 2),
    EARTH(R.drawable.room_earth, 0),
    RINGS(R.drawable.room_saturn, 0),
    TAPESTRY(R.drawable.room_damask, 0),
    DRAPE(R.drawable.room_velvet, 2, true),
    VALANCE(R.drawable.room_velvet, 2),
    CEILING(R.drawable.room_coffer, 1),
    CARPET(R.drawable.room_carpet, 1),
    WOOD(R.drawable.room_wood, 0),
    FRIEZE(R.drawable.room_frieze, 2),
    BACK(R.drawable.room_frieze, 2),
}

/** A tessellated relief in the part's original local bounds. The stage scales it on refits. */
internal class RoomSurface(part: CinemaPart, skin: Skin) {
    private val sky = SkyLayer.entries.find { it.skin == skin }
    private val nx = sky?.columns ?: if (skin.bend) 36 else 1
    private val ny = sky?.rows ?: if (skin.bend) 12 else 1
    val vertices = (nx + 1) * (ny + 1)
    val points = FloatArray(vertices * 3)
    val normals = FloatArray(vertices * 3)
    val uv = FloatArray(vertices * 2)
    val colors = if (sky != null && skin != Skin.GALAXY) IntArray(vertices) else null
    val indices = IntArray(nx * ny * 12)

    init {
        val h = part.half
        val centre = part.centre
        val side = if (centre.x < 0) -1f else 1f
        val front = if (centre.z > 0) 1f else -1f
        val above = if (centre.y > 0) 1f else -1f
        for (row in 0..ny) for (col in 0..nx) {
            val i = row * (nx + 1) + col
            val u = col.toFloat() / nx
            val v = row.toFloat() / ny
            val x = 2 * u - 1
            val y = 1 - 2 * v
            // Pleats draw together at the tieback, then flare out at the floor.
            val fold = if (skin.bend) {
                val gather = sin(PI * v).toFloat()
                val phase = u + .08f * gather * sin(PI * u).toFloat()
                (.52 + .46 * cos(6 * PI * phase)).toFloat()
            } else 1f
            val p = sky?.point(u, v) ?: when (skin.axis) {
                0 -> P3(-side * h.x, y * h.y, -side * x * h.z)
                1 -> P3(x * h.x, -above * h.y, -above * y * h.z)
                else -> P3(front * x * h.x, y * h.y, -front * h.z * fold)
            }
            points[3*i] = p.x
            points[3*i+1] = p.y
            points[3*i+2] = p.z
            if (sky != null) {
                for (axis in 0..2) normals[3*i + axis] = -points[3*i + axis] / sky.radius
                if (colors != null) colors[i] = ((sky.opacity(u, v) * 255).toInt() shl 24) or 0xffffff
            } else {
                normals[3*i + skin.axis] = when (skin.axis) { 0 -> -side; 1 -> -above; else -> -front }
            }
            uv[2*i] = when (skin) {
                Skin.VALANCE -> u * 7
                Skin.WOOD, Skin.CARPET -> u * 2
                else -> u
            }
            uv[2*i+1] = v
            if (col < nx && row < ny) {
                val j = i + nx + 1
                // Reverse the winding for the opposite face too.
                intArrayOf(i, j, i+1, j, j+1, i+1, i, i+1, j, j, i+1, j+1)
                    .copyInto(indices, (row * nx + col) * 12)
            }
        }
    }
}
