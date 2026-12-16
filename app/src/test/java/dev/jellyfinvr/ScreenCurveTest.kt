package dev.jellyfinvr

import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan
import org.junit.Assert.*
import org.junit.Test

class ScreenCurveTest {
    private val levels = listOf(15, 30, 45, 60)
    private val aspects = listOf(0.5625f, 4f / 3f, 16f / 9f, 2.39f)
    private val sizes = listOf(ScreenLayout.MIN_SIZE, 1f, ScreenLayout.MAX_SIZE)
    private val distances = listOf(ScreenLayout.MIN_DISTANCE, 3f, ScreenLayout.MAX_DISTANCE)

    @Test fun flatIsTheDefaultAndSavedValuesSnapToSteps() {
        assertEquals(ScreenCurve.FLAT, ScreenCurve.restore(ScreenCurve.FLAT))
        assertEquals(0, ScreenCurve.restore(-30))
        assertEquals(15, ScreenCurve.restore(20))
        assertEquals(30, ScreenCurve.restore(23))
        assertEquals(60, ScreenCurve.restore(999))
        assertNull(CurvedShape.of(ScreenCurve.FLAT, 16f / 9f, 3.2f, 1.8f))
    }

    @Test fun stepsWalkFromFlatToTheGentlestWrapAndStop() {
        val up = generateSequence(ScreenCurve.FLAT) { ScreenCurve.step(it, +1) }.take(6).toList()
        assertEquals(listOf(0, 15, 30, 45, 60, 60), up)
        assertEquals(0, ScreenCurve.step(0, -1))
        assertEquals(45, ScreenCurve.step(60, -1))
        assertEquals("flat", ScreenCurve.label(0))
        assertEquals("curve 30°", ScreenCurve.label(30))
    }

    @Test fun curvedPictureKeepsTheFlatPicturesWidthHeightAndCentre() {
        for (aspect in aspects) for (size in sizes) for (distance in distances) for (degrees in levels) {
            val layout = ScreenLayout(aspect = aspect, size = size, distance = distance)
            val shape = CurvedShape.of(degrees, aspect, 3.2f, 1.8f)!!
            // Arc length and height after the uniform scale match the flat panel's per-axis scale.
            assertEquals(3.2f * layout.widthScale, shape.width * size, 1e-4f)
            assertEquals(1.8f * layout.heightScale, shape.height * size, 1e-4f)
            assertEquals(Math.toRadians(degrees.toDouble()).toFloat(), shape.width / shape.radius, 1e-5f)
            // The cylinder's middle, radius ahead of the axis, lands where the flat picture's centre was.
            assertEquals(distance, shape.axisDistance(distance, size) + shape.radius * size, 1e-4f)
        }
    }

    @Test fun zoomingNeverChangesTheShapeSoNoPanelIsRebuilt() {
        for (aspect in aspects) for (degrees in levels) {
            val shapes = sizes.map { CurvedShape.of(degrees, ScreenLayout(aspect = aspect, size = it).aspect, 3.2f, 1.8f) }
            assertEquals(1, shapes.toSet().size)
        }
    }

    @Test fun curvedEdgesStayInsideTheFlatPicturesRoomAndBeyondTheControls() {
        for (aspect in aspects) for (size in sizes) for (distance in distances) for (degrees in levels) {
            val shape = CurvedShape.of(degrees, aspect, 3.2f, 1.8f)!!
            val r = shape.radius * size
            val axis = shape.axisDistance(distance, size)
            val half = shape.angle / 2
            val edgeX = r * sin(half)
            val edgeZ = axis + r * cos(half)
            // The room is fitted to the flat corners, so nothing it builds can cut into the curve.
            assertTrue(edgeX <= 1.6f * size + 1e-4f)
            assertTrue(edgeZ <= distance + 1e-4f)
            assertTrue("edges reach the controls at $size/$distance/$degrees", edgeZ > ScreenLayout.CONTROLS_DISTANCE + .5f)
        }
    }

    @Test fun captionsShareThePicturesCurveAndStayInFrontOfIt() {
        for (aspect in aspects) for (degrees in levels) for (offset in listOf(0f, .4f, 1.5f)) {
            val layout = ScreenLayout(aspect = aspect, distance = 3f, subtitleOffset = offset).clamped()
            val shape = CurvedShape.of(degrees, aspect, 3.2f, 1.8f)!!
            val screenScale = layout.size
            val captionScale = layout.size * layout.subtitleScale
            for (step in -10..10) {
                val a = shape.angle / 2 * step / 10
                val sx = shape.radius * screenScale * sin(a)
                val sz = shape.axisDistance(layout.distance, screenScale) + shape.radius * screenScale * cos(a)
                val cx = shape.radius * captionScale * sin(a)
                val cz = shape.axisDistance(layout.subtitleDistance, captionScale) + shape.radius * captionScale * cos(a)
                // Same direction from the eye, so a caption sits over the same part of the picture ...
                assertEquals(atan2(sx, sz), atan2(cx, cz), 1e-4f)
                // ... and nearer, so the picture never cuts through it.
                assertTrue(hypot(cx, cz) < hypot(sx, sz))
            }
        }
    }

    /** Degrees between the controls' top edge and the picture's bottom edge, at the worst azimuth. */
    private fun controlsClearance(layout: ScreenLayout, degrees: Int): Float {
        val placement = layout.controlsPlacement(collapsed = false)
        val pitch = Math.toRadians(placement.pitch.toDouble()).toFloat()
        val halfWidth = ScreenLayout.CONTROLS_WIDTH * placement.scale / 2
        val halfHeight = ScreenLayout.CONTROLS_HEIGHT * placement.scale / 2
        val shape = CurvedShape.of(degrees, layout.aspect, 3.2f, 1.8f)
        val pictureHalfHeight = 0.9f * layout.heightScale
        var worst = Float.MAX_VALUE
        for (i in -40..40) {
            val x = halfWidth * i / 40
            val y = -placement.distance * sin(pitch) + halfHeight * cos(pitch)
            val z = placement.distance * cos(pitch) + halfHeight * sin(pitch)
            val azimuth = atan2(x, z)
            val controlsDip = Math.toDegrees(atan2(-y, hypot(x, z)).toDouble())
            val reach = if (shape == null) {
                val sx = layout.distance * tan(azimuth)
                if (kotlin.math.abs(sx) > 1.6f * layout.widthScale) continue
                hypot(sx, layout.distance)
            } else {
                // Point on the arc seen at this azimuth, found by bisection along the arc.
                val r = shape.radius * layout.size
                val axis = shape.axisDistance(layout.distance, layout.size)
                fun seen(a: Float) = atan2(r * sin(a), axis + r * cos(a))
                var lo = -shape.angle / 2
                var hi = shape.angle / 2
                if (seen(lo) > azimuth || seen(hi) < azimuth) continue
                repeat(50) { val mid = (lo + hi) / 2; if (seen(mid) > azimuth) hi = mid else lo = mid }
                hypot(r * sin(lo), axis + r * cos(lo))
            }
            val pictureDip = Math.toDegrees(atan(pictureHalfHeight / reach).toDouble())
            worst = minOf(worst, (controlsDip - pictureDip).toFloat())
        }
        return worst
    }

    @Test fun flatControlsNeverCoverTheCurvedPicture() {
        for (aspect in aspects) for (size in sizes) for (distance in distances) {
            val layout = ScreenLayout(aspect = aspect, size = size, distance = distance)
            val flat = controlsClearance(layout, ScreenCurve.FLAT)
            assertTrue(flat > 2f)
            for (degrees in levels) {
                val clearance = controlsClearance(layout, degrees)
                assertTrue("controls touch the picture at $aspect/$size/$distance/$degrees: $clearance",
                    clearance > 1f)
            }
        }
    }
}
