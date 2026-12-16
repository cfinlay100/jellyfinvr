package dev.jellyfinvr

import kotlin.math.atan2
import kotlin.math.hypot

/** Angles around the LOCAL origin. Positive pitch is down in the spatial scene. */
internal data class Aim(val yaw: Float = 0f, val pitch: Float = 0f) {
    fun moved(delta: Aim, low: Float, high: Float) =
        Aim(wrap(yaw + delta.yaw), (pitch + delta.pitch).coerceIn(low, high))

    operator fun minus(other: Aim) = Aim(wrap(yaw - other.yaw), pitch - other.pitch)

    companion object {
        private fun wrap(value: Float) = (value + 540f) % 360f - 180f

        fun fromPoint(x: Float, y: Float, z: Float): Aim? {
            val horizontal = hypot(x, z)
            if (!horizontal.isFinite() || !y.isFinite() || horizontal < .001f) return null
            val degrees = 180f / kotlin.math.PI.toFloat()
            return Aim(atan2(x, z) * degrees, -atan2(y, horizontal) * degrees)
        }
    }
}

internal enum class PanelMode { LIBRARY, FLOATING, CINEMA }

/** The controls are a child of the screen's orientation, never a second world-space anchor. */
internal class PanelMotion {
    var library = Aim()
        private set
    private var floating = Aim()
    private var relativeControls: Aim? = null
    private var zoom: Float? = null

    fun layout(base: ScreenLayout, mode: PanelMode): ScreenLayout =
        if (mode == PanelMode.FLOATING) base.copy(size = zoom ?: base.size) else base

    fun zoom(base: ScreenLayout, direction: Int) {
        val previous = zoom ?: base.size
        zoom = if (direction == 0) ScreenLayout.DEFAULT_SIZE else
            (previous + direction * .05f).coerceIn(ScreenLayout.MIN_SIZE, ScreenLayout.MAX_SIZE)
    }

    fun clearZoom() { zoom = null }

    fun picture(base: ScreenLayout, mode: PanelMode): Aim {
        val offset = if (mode == PanelMode.FLOATING) floating else Aim()
        return Aim(offset.yaw, (offset.pitch - base.elevation).coerceIn(-90f, 50f))
    }

    fun controls(base: ScreenLayout, mode: PanelMode): Aim {
        if (mode == PanelMode.FLOATING) relativeControls?.let { return it }
        val envelope = if (mode == PanelMode.FLOATING) base.copy(size = ScreenLayout.MAX_SIZE) else base
        return Aim(pitch = envelope.controlsPlacement(false).pitch + envelope.elevation)
    }

    fun move(base: ScreenLayout, mode: PanelMode, controlsOnly: Boolean, delta: Aim) {
        when {
            mode == PanelMode.LIBRARY -> library = library.moved(delta, -89f, 70f)
            mode == PanelMode.CINEMA -> return
            controlsOnly -> relativeControls = controls(base, mode).moved(delta, -60f, 65f)
            else -> floating = floating.moved(delta, base.elevation - 90f, base.elevation + 50f)
        }
    }

    fun resetControls() { relativeControls = null }

    fun centre(mode: PanelMode) {
        if (mode == PanelMode.LIBRARY) library = Aim()
        if (mode == PanelMode.FLOATING) floating = Aim()
    }
}
