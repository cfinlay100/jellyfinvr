package dev.jellyfinvr

import kotlin.math.atan
import kotlin.math.min

/** Fit the source inside the user's screen without cropping, then align captions in angular space. */
internal data class ScreenLayout(
    val aspect: Float = BASE_ASPECT,
    val size: Float = DEFAULT_SIZE,
    val distance: Float = DEFAULT_DISTANCE,
    /** Degrees the screen is tilted up from straight ahead; 90 is the ceiling. */
    val elevation: Float = 0f,
    val subtitleOffset: Float = DEFAULT_SUBTITLE_OFFSET,
) {
    val widthScale = size * min(1f, aspect / BASE_ASPECT)
    val heightScale = size * min(1f, BASE_ASPECT / aspect)
    // Never throws, even for an unsafe distance that clamped() has yet to repair.
    val subtitleDistance = (distance - subtitleOffset).coerceAtMost(distance - 0.02f).coerceAtLeast(min(1f, distance - 0.02f))
    val subtitleScale = subtitleDistance / distance

    /** Everything the user can adjust, forced into the safe ranges. Non-finite values fall back to defaults. */
    fun clamped(): ScreenLayout {
        val d = distance.finiteOr(DEFAULT_DISTANCE).coerceIn(MIN_DISTANCE, MAX_DISTANCE)
        return copy(
            aspect = if (aspect.isFinite() && aspect > 0.1f) aspect else BASE_ASPECT,
            size = size.finiteOr(DEFAULT_SIZE).coerceIn(MIN_SIZE, MAX_SIZE),
            distance = d,
            elevation = elevation.finiteOr(0f).coerceIn(0f, MAX_ELEVATION),
            subtitleOffset = subtitleOffset.finiteOr(DEFAULT_SUBTITLE_OFFSET).coerceIn(0f, d - 1f),
        )
    }

    /** Where the controller panel sits so it never covers the picture. */
    fun controlsPlacement(collapsed: Boolean): ControlsPlacement {
        val scale = if (collapsed) CONTROLS_COLLAPSED_SCALE else CONTROLS_SCALE
        val screenBottom = degrees(atan(0.9f * heightScale / distance))
        val panelTop = degrees(atan(0.5f * CONTROLS_HEIGHT * scale / CONTROLS_DISTANCE))
        // Pitch is measured downward from the screen's centre line, then lifted by the recline.
        val below = screenBottom + panelTop + CONTROLS_GAP
        return ControlsPlacement(pitch = below - elevation, distance = CONTROLS_DISTANCE, scale = scale)
    }

    companion object {
        const val BASE_ASPECT = 16f / 9f
        const val DEFAULT_SIZE = 1f
        const val DEFAULT_DISTANCE = 3f
        const val DEFAULT_SUBTITLE_OFFSET = 0.4f
        const val MIN_SIZE = 0.6f
        const val MAX_SIZE = 1.5f
        const val MIN_DISTANCE = 2.5f
        const val MAX_DISTANCE = 5f
        const val MAX_ELEVATION = 90f
        const val SIZE_STEP = 0.1f
        const val DISTANCE_STEP = 0.25f
        const val ELEVATION_STEP = 15f

        // The unscaled controller panel is 1.8 x 1.08 m (see QuestActivity's panel registration).
        const val CONTROLS_WIDTH = 1.8f
        const val CONTROLS_HEIGHT = 1.08f
        const val CONTROLS_SCALE = 0.5f
        const val CONTROLS_COLLAPSED_SCALE = 0.28f
        const val CONTROLS_DISTANCE = 1.15f
        private const val CONTROLS_GAP = 3f

        private fun Float.finiteOr(fallback: Float) = if (isFinite()) this else fallback
        private fun degrees(radians: Float) = Math.toDegrees(radians.toDouble()).toFloat()
    }
}

/** Pose of the controller panel: downward pitch in degrees, distance in metres, uniform scale. */
internal data class ControlsPlacement(val pitch: Float, val distance: Float, val scale: Float)
