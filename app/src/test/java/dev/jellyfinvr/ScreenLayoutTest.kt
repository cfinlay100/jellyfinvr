package dev.jellyfinvr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.*
import org.junit.Test

class ScreenLayoutTest {
    private val aspects = listOf(0.5625f, 4f / 3f, 16f / 9f, 2.39f)
    private val sizes = generateSequence(ScreenLayout.MIN_SIZE) { it + ScreenLayout.SIZE_STEP }
        .takeWhile { it <= ScreenLayout.MAX_SIZE + 0.001f }.toList()
    private val distances = generateSequence(ScreenLayout.MIN_DISTANCE) { it + ScreenLayout.DISTANCE_STEP }
        .takeWhile { it <= ScreenLayout.MAX_DISTANCE + 0.001f }.toList()
    private val elevations = listOf(0f, 15f, 45f, 75f, 90f)

    @Test fun fitsWideAndNarrowSourcesWithoutCropping() {
        for (ratio in listOf(0.5625f, 4f/3f, 16f/9f, 2.39f)) {
            val layout = ScreenLayout(aspect = ratio, size = 1.35f)
            assertEquals(ratio, 3.2f * layout.widthScale / (1.8f * layout.heightScale), 0.001f)
            assertEquals(layout.size, maxOf(layout.widthScale, layout.heightScale), 0.001f)
        }
    }

    @Test fun depthDoesNotChangeCaptionAngle() {
        for (offset in listOf(0f, .5f, 4f)) {
            val layout = ScreenLayout(distance = 2.5f, subtitleOffset = offset)
            assertTrue(layout.subtitleDistance >= 1f && layout.subtitleDistance < layout.distance)
            assertEquals(1f / layout.distance, layout.subtitleScale / layout.subtitleDistance, 0.001f)
        }
    }

    /** Angle below the horizon (degrees) of a point in the vertical plane: y up, z forward. */
    private fun below(y: Double, z: Double) = Math.toDegrees(atan2(-y, z))

    /** Independent of the production formula: place both panels in 3D and compare actual edge angles. */
    private fun clearance(layout: ScreenLayout, collapsed: Boolean): Double {
        val pitch = Math.toRadians((-layout.elevation).toDouble())
        val centreY = -layout.distance * sin(pitch)
        val centreZ = layout.distance * cos(pitch)
        // The panel's local "up" after pitching down by `pitch`.
        val upY = cos(pitch)
        val upZ = sin(pitch)
        val halfScreen = 0.9 * layout.heightScale
        val screenBottom = below(centreY - halfScreen * upY, centreZ - halfScreen * upZ)

        val placement = layout.controlsPlacement(collapsed)
        val cp = Math.toRadians(placement.pitch.toDouble())
        val cy = -placement.distance * sin(cp)
        val cz = placement.distance * cos(cp)
        val halfControls = 0.5 * ScreenLayout.CONTROLS_HEIGHT * placement.scale
        val controlsTop = below(cy + halfControls * cos(cp), cz + halfControls * sin(cp))
        return controlsTop - screenBottom
    }

    @Test fun controlsNeverCoverTheMovieAtAnySize() {
        for (aspect in aspects) for (size in sizes) for (distance in distances) for (elevation in elevations)
            for (collapsed in listOf(false, true)) {
                val layout = ScreenLayout(aspect, size, distance, elevation)
                assertTrue(
                    "overlap at $layout collapsed=$collapsed: ${clearance(layout, collapsed)}",
                    clearance(layout, collapsed) >= 2.9,
                )
            }
    }

    @Test fun collapsedControlsSitHigherThanExpandedAndStayOnScreenBottom() {
        val layout = ScreenLayout(size = 1f)
        val expanded = layout.controlsPlacement(false)
        val collapsed = layout.controlsPlacement(true)
        assertTrue(collapsed.pitch < expanded.pitch)
        assertTrue(collapsed.scale < expanded.scale)
    }

    @Test fun controlsStayWithinComfortableViewingAndInFrontOfTheUser() {
        for (aspect in aspects) for (size in sizes) for (distance in distances) for (elevation in elevations) {
            val placement = ScreenLayout(aspect, size, distance, elevation).controlsPlacement(false)
            val bottom = placement.pitch + Math.toDegrees(
                atan2(0.5 * ScreenLayout.CONTROLS_HEIGHT * placement.scale, placement.distance.toDouble()))
            assertTrue("too low: $bottom", bottom < 75.0)
            assertTrue("behind the user: ${placement.pitch}", placement.pitch > -90f)
        }
    }

    @Test fun allAllowedSizesAndDistancesFitTheHeadsetFieldOfView() {
        for (size in sizes) for (distance in distances) {
            val width = Math.toDegrees(2 * atan2(1.6 * size, distance.toDouble()))
            assertTrue("$size @ $distance is $width° wide", width <= 100.0)
        }
    }

    @Test fun clampKeepsEverythingInSafeBounds() {
        val wild = ScreenLayout(aspect = 0f, size = 99f, distance = -4f, elevation = 400f, subtitleOffset = 80f).clamped()
        assertEquals(ScreenLayout.BASE_ASPECT, wild.aspect, 0f)
        assertEquals(ScreenLayout.MAX_SIZE, wild.size, 0f)
        assertEquals(ScreenLayout.MIN_DISTANCE, wild.distance, 0f)
        assertEquals(ScreenLayout.MAX_ELEVATION, wild.elevation, 0f)
        assertEquals(wild.distance - 1f, wild.subtitleOffset, 0f)

        val broken = ScreenLayout(size = Float.NaN, distance = Float.POSITIVE_INFINITY, elevation = Float.NaN,
            subtitleOffset = Float.NaN).clamped()
        assertEquals(ScreenLayout(), broken)
        val negative = ScreenLayout(size = -1f, elevation = -30f, subtitleOffset = -2f).clamped()
        assertEquals(ScreenLayout.MIN_SIZE, negative.size, 0f)
        assertEquals(0f, negative.elevation, 0f)
        assertEquals(0f, negative.subtitleOffset, 0f)
    }

    @Test fun clampedLayoutsAreIdempotentAndKeepCaptionsInFrontOfTheScreen() {
        for (size in sizes) for (distance in distances) for (offset in listOf(0f, .4f, 2f, 4f)) {
            val layout = ScreenLayout(size = size, distance = distance, subtitleOffset = offset).clamped()
            assertEquals(layout, layout.clamped())
            assertTrue(layout.subtitleDistance >= 1f && layout.subtitleDistance < layout.distance)
        }
    }
}
