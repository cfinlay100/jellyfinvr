package dev.jellyfinvr

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaRoomTest {
    private val aspects = listOf(0.5625f, 4f / 3f, 16f / 9f, 2.39f)
    private val sizes = generateSequence(ScreenLayout.MIN_SIZE) { it + 0.15f }
        .takeWhile { it <= ScreenLayout.MAX_SIZE + 0.001f }.toList() + ScreenLayout.MAX_SIZE
    private val distances = generateSequence(ScreenLayout.MIN_DISTANCE) { it + 0.5f }
        .takeWhile { it <= ScreenLayout.MAX_DISTANCE + 0.001f }.toList()
    private val elevations = listOf(0f, 15f, 30f, 45f, 60f, 75f, 90f)

    private fun layouts(): Sequence<ScreenLayout> = sequence {
        for (aspect in aspects) for (size in sizes) for (distance in distances) for (elevation in elevations)
            yield(ScreenLayout(aspect, size, distance, elevation).clamped())
        for (slot in PresetSlot.values()) for (aspect in aspects) yield(slot.default.applyTo(ScreenLayout(aspect = aspect)))
    }

    /** Points on a quad: corners, edge midpoints and an interior grid. */
    private fun samples(corners: List<P3>, steps: Int = 6): List<P3> {
        val (a, b, c, d) = corners // (-x,-y), (-x,+y), (+x,-y), (+x,+y)
        val out = ArrayList<P3>()
        for (i in 0..steps) for (j in 0..steps) {
            val u = i.toFloat() / steps
            val v = j.toFloat() / steps
            val left = a + (b - a) * v
            val right = c + (d - c) * v
            out += left + (right - left) * u
        }
        return out
    }

    /** Slab test for the segment p→q against an axis-aligned box. */
    private fun hits(p: P3, q: P3, part: CinemaPart): Boolean {
        var t0 = 0f
        var t1 = 1f
        val start = floatArrayOf(p.x, p.y, p.z)
        val delta = floatArrayOf(q.x - p.x, q.y - p.y, q.z - p.z)
        val lo = floatArrayOf(part.min.x, part.min.y, part.min.z)
        val hi = floatArrayOf(part.max.x, part.max.y, part.max.z)
        for (k in 0..2) {
            if (abs(delta[k]) < 1e-7f) {
                if (start[k] < lo[k] || start[k] > hi[k]) return false
            } else {
                var a = (lo[k] - start[k]) / delta[k]
                var b = (hi[k] - start[k]) / delta[k]
                if (a > b) a = b.also { b = a }
                t0 = maxOf(t0, a)
                t1 = minOf(t1, b)
                if (t0 > t1) return false
            }
        }
        return true
    }

    private fun length(v: P3) = sqrt(v.x * v.x + v.y * v.y + v.z * v.z)

    /** The head moves a little while seated; check from a few eye positions. */
    private val eyes = listOf(P3(0f, 0f, 0f), P3(-0.1f, 0f, 0f), P3(0.1f, 0f, 0f), P3(0f, 0.05f, 0.05f), P3(0f, -0.05f, -0.05f))

    /** Nothing of the room on any sight line to [target], nor within [beyond] metres behind it. */
    private fun assertClear(what: String, layout: ScreenLayout, target: List<P3>, parts: List<CinemaPart>, beyond: Float) {
        for (eye in eyes) for (point in samples(target)) {
            val ray = point - eye
            val end = point + ray * (beyond / length(ray))
            val blocker = parts.firstOrNull { hits(eye, end, it) }
            assertTrue("${blocker?.name} blocks the $what at $point from $eye for $layout", blocker == null)
        }
    }

    @Test fun nothingObstructsThePictureOrSubtitlesInAnyLayoutOrRecline() {
        for (layout in layouts()) {
            val parts = CinemaRoom.parts(layout)
            // Subtitles share the screen's angular footprint, nearer to the viewer, so this covers them too.
            assertClear("screen", layout, CinemaRoom.screenCorners(layout), parts, beyond = 0.1f)
        }
    }

    @Test fun nothingObstructsTheControllerPanelExpandedOrCollapsed() {
        for (layout in layouts()) for (collapsed in listOf(false, true)) {
            val parts = CinemaRoom.parts(layout)
            assertClear("controls", layout, CinemaRoom.controlsCorners(layout, collapsed), parts, beyond = 0.05f)
        }
    }

    @Test fun roomEnclosesTheScreenWithHeadroom() {
        for (layout in layouts()) {
            val b = CinemaRoom.bounds(layout)
            for (corner in CinemaRoom.screenCorners(layout)) {
                assertTrue("side $corner $b", abs(corner.x) <= b.halfWidth - CinemaRoom.SIDE_MARGIN + 1e-4f)
                assertTrue("floor $corner $b", corner.y >= b.floor + CinemaRoom.FLOOR_GAP - 1e-4f)
                assertTrue("stage $corner $b", corner.y >= b.floor + CinemaRoom.STAGE_HEIGHT + 0.1f)
                assertTrue("ceiling $corner $b", corner.y <= b.ceiling - CinemaRoom.CEILING_GAP + 1e-4f)
                assertTrue("front $corner $b", corner.z <= b.front - CinemaRoom.SCREEN_GAP + 1e-4f)
                assertTrue("back $corner $b", corner.z >= b.back + CinemaRoom.SCREEN_GAP - 1e-4f)
            }
        }
    }

    @Test fun defaultRoomHasPlausibleCinemaProportions() {
        val b = CinemaRoom.bounds(ScreenLayout())
        assertEquals(-CinemaRoom.EYE_HEIGHT, b.platform, 0f)
        val height = b.ceiling - b.floor
        val width = 2 * b.halfWidth
        val depth = b.front - b.back
        assertTrue("height $height", height in 2.6f..3.6f)
        assertTrue("width $width", width in 4.5f..6.5f)
        assertTrue("depth $depth", depth in 4.0f..6.5f)
        // The screen's bottom edge sits clearly above the main floor, as on a real front wall.
        val bottom = CinemaRoom.screenCorners(ScreenLayout()).minOf { it.y }
        assertTrue(bottom - b.floor in 0.5f..1.2f)
    }

    @Test fun nothingCrowdsTheViewersHead() {
        for (layout in layouts()) for (part in CinemaRoom.parts(layout)) {
            val nearest = P3(
                0f.coerceIn(part.min.x, part.max.x), 0f.coerceIn(part.min.y, part.max.y), 0f.coerceIn(part.min.z, part.max.z))
            assertTrue("${part.name} is ${length(nearest)} m from the eyes", length(nearest) >= 0.5f)
        }
    }

    @Test fun viewersOwnSeatHasNoArmrestsWhereTheirHandsAre() {
        val handZone = CinemaPart("hands", P3(-0.45f, -0.9f, -0.3f), P3(0.45f, -0.2f, 0.7f), Rgb(0f, 0f, 0f))
        for (part in CinemaRoom.parts(ScreenLayout())) {
            val overlaps = part.min.x < handZone.max.x && part.max.x > handZone.min.x &&
                part.min.y < handZone.max.y && part.max.y > handZone.min.y &&
                part.min.z < handZone.max.z && part.max.z > handZone.min.z
            assertTrue("${part.name} overlaps the hands", !overlaps)
        }
    }

    @Test fun partsAreWellFormedNamedAndBoundedForQuest() {
        for (layout in layouts()) {
            val parts = CinemaRoom.parts(layout)
            assertTrue("${parts.size} parts", parts.size in 20..120)
            assertEquals(parts.size, parts.map { it.name }.toSet().size)
            for (part in parts) {
                val values = listOf(part.min.x, part.min.y, part.min.z, part.max.x, part.max.y, part.max.z)
                assertTrue(part.name, values.all { it.isFinite() })
                assertTrue(part.name, part.max.x > part.min.x && part.max.y > part.min.y && part.max.z > part.min.z)
                with(part.color) { assertTrue(part.name, listOf(r, g, b).all { it in 0f..1f }) }
            }
        }
    }

    @Test fun matteRoomStaysDarkSoOnlyTheLampsGlow() {
        val glowing = setOf(CinemaRoom.LAMP, CinemaRoom.STEP_LIGHT) + CinemaRoom.WASH.map { it.third }
        val parts = CinemaRoom.parts(ScreenLayout())
        for (part in parts.filter { it.color !in glowing }) {
            assertTrue("${part.name} is too bright", maxOf(part.color.r, part.color.g, part.color.b) <= 0.06f)
        }
        // Side lighting: sconces on both walls, none in front of the screen plane.
        val lamps = parts.filter { it.color == CinemaRoom.LAMP }
        assertTrue(lamps.any { it.centre.x < 0 } && lamps.any { it.centre.x > 0 })
        assertTrue(lamps.all { it.centre.z < CinemaRoom.bounds(ScreenLayout()).front - 1f })
        // The front wall behind the screen is the darkest surface.
        val front = parts.single { it.name == "front wall" }.color
        assertTrue(parts.all { maxOf(it.color.r, it.color.g, it.color.b) >= front.r })
    }

    @Test fun roomIsStableWhileLayoutFitsAndGrowsWhenItDoesNot() {
        // Small changes inside the default room do not rebuild it.
        assertEquals(CinemaRoom.parts(ScreenLayout()), CinemaRoom.parts(ScreenLayout(size = 0.9f)))
        assertEquals(CinemaRoom.parts(ScreenLayout(aspect = 2.39f)), CinemaRoom.parts(ScreenLayout()))
        val bed = CinemaRoom.bounds(PresetSlot.BED.default.applyTo(ScreenLayout()))
        assertTrue(bed.ceiling > CinemaRoom.bounds(ScreenLayout()).ceiling)
    }

    @Test fun unsafeLayoutsAreClampedBeforeTheRoomIsFitted() {
        val wild = ScreenLayout(size = 99f, distance = Float.NaN, elevation = 400f)
        assertEquals(CinemaRoom.bounds(wild.clamped()), CinemaRoom.bounds(wild))
    }
}
