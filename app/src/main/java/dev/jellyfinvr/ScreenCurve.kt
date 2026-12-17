package dev.jellyfinvr

import kotlin.math.min

/**
 * How far the picture wraps around the viewer, as the angle its width spans on a cylinder. Zero is
 * the flat screen. The angle stays the same when the screen is zoomed or moved, so changing the
 * size never rebuilds a panel; only a new curve or a new picture shape does.
 */
internal object ScreenCurve {
    const val PREF = "screenCurve"
    const val FLAT = 0
    const val STEP = 15
    /** At the default size and distance a 60° wrap puts the viewer at the cylinder's axis. */
    const val MAX = 60

    fun restore(saved: Int): Int = snap(saved)

    fun step(current: Int, delta: Int): Int = snap(current + delta * STEP)

    fun label(degrees: Int): String = if (degrees == FLAT) "flat" else "curve $degrees°"

    private fun snap(degrees: Int): Int =
        ((degrees.coerceIn(FLAT, MAX) + STEP / 2) / STEP * STEP).coerceAtMost(MAX)
}

/**
 * A cylinder panel at unit size: [width] is the arc length and [height] the straight height, both in
 * metres, curved through [degrees]. The SDK centres a cylinder panel on its axis and only honours a
 * uniform scale for it, so the picture's shape lives here and its size in [place].
 */
internal data class CurvedShape(val width: Float, val height: Float, val degrees: Int) {
    val angle: Float get() = Math.toRadians(degrees.toDouble()).toFloat()
    val radius: Float get() = width / angle

    /**
     * Where the entity goes along the line of sight so the middle of the picture stays [distance]
     * away once the whole panel is scaled by [scale].
     */
    fun axisDistance(distance: Float, scale: Float): Float = distance - radius * scale

    companion object {
        /**
         * The cylinder matching a flat panel of [baseWidth] x [baseHeight] that is fitted to [aspect]
         * the way [ScreenLayout] fits the picture, or null for a flat screen.
         */
        fun of(degrees: Int, aspect: Float, baseWidth: Float, baseHeight: Float): CurvedShape? {
            if (degrees <= ScreenCurve.FLAT) return null
            val a = if (aspect.isFinite() && aspect > .1f) aspect else ScreenLayout.BASE_ASPECT
            return CurvedShape(
                width = baseWidth * min(1f, a / ScreenLayout.BASE_ASPECT),
                height = baseHeight * min(1f, ScreenLayout.BASE_ASPECT / a),
                degrees = degrees,
            )
        }
    }
}
