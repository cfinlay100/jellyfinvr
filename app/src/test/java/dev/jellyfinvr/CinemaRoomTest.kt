package dev.jellyfinvr

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaRoomTest {
    private companion object {
        const val MAX_PARTS = 192
        val PROSCENIUM = listOf("curtain", "tieback", "valance", "swag", "band", "pilaster", "plinth", "flute", "capital",
            "abacus", "torch", "crown", "ray", "surround")
    }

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
        val (min, max) = part.reach
        val lo = floatArrayOf(min.x, min.y, min.z)
        val hi = floatArrayOf(max.x, max.y, max.z)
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

    @Test fun orbitClearsPictureAndControlsAndDimsWithoutMovingParts() {
        val dark = OrbitRoom.parts(0)
        val bright = OrbitRoom.parts(100)
        assertEquals(setOf(Skin.EARTH, Skin.RINGS, Skin.GALAXY, Skin.STARS), bright.map { it.skin }.toSet())
        assertEquals(4, bright.size)
        assertTrue(bright.zip(dark).all { (a, b) -> a.sameShape(b) && a.gain > b.gain })
        // Whole-sky bounds include the viewer. Use the actual triangles instead of the enclosing box.
        val maxReach = layouts().maxOf { layout ->
            val corners = CinemaRoom.screenCorners(layout) + CinemaRoom.controlsCorners(layout, false) +
                CinemaRoom.controlsCorners(layout, true)
            corners.maxOf { it.length }
        } + .3f
        fun clear(points: FloatArray, indices: IntArray) {
            fun point(i: Int) = P3(points[i*3], points[i*3+1], points[i*3+2])
            for (i in indices.indices step 3) {
                val a = point(indices[i])
                val b = point(indices[i+1])
                val c = point(indices[i+2])
                // Every point of the triangle is within one longest edge of a.
                assertTrue(a.length - maxOf((b-a).length, (c-a).length) > maxReach)
            }
        }
        for (part in bright) {
            if (part.skin == Skin.STARS) {
                val field = StarField()
                clear(field.points, field.indices)
                assertTrue(field.points.contentEquals(StarField().points))
            } else {
                val mesh = RoomSurface(part, part.skin!!)
                clear(mesh.points, mesh.indices)
                assertTrue(mesh.uv.all { it in 0f..1f })
            }
        }
    }

    @Test fun galaxyClosesAtTheSeamAndPlanetMarginsDisappear() {
        for (i in 0..64) {
            val t = i / 64f
            assertTrue((SkyLayer.SKY.point(0f, t) - SkyLayer.SKY.point(1f, t)).length < .001f)
            for (layer in listOf(SkyLayer.EARTH, SkyLayer.SATURN)) {
                assertEquals(1f, layer.opacity(.5f,.5f))
                for ((u,v) in listOf(0f to t, 1f to t, t to 0f, t to 1f))
                    assertEquals(0f, layer.opacity(u,v))
            }
        }
    }

    @Test fun reliefSurfacesStayInsideTheTestedArchitecture() {
        for (part in CinemaRoom.parts(ScreenLayout())) {
            val skin = part.skin ?: continue
            val mesh = RoomSurface(part, skin)
            val h = part.half
            assertTrue(mesh.indices.all { it in 0 until mesh.vertices })
            assertTrue(mesh.points.withIndex().all { (i, n) ->
                abs(n) <= when (i%3) { 0 -> h.x; 1 -> h.y; else -> h.z } + .0001f
            })
            if (skin == Skin.DRAPE) assertTrue(mesh.points.toList().chunked(3).map { it[2] }.distinct().size > 10)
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
        // A palace: taller and wider than a home cinema, but still an intimate private house.
        assertTrue("height $height", height in 4.5f..6f)
        assertTrue("width $width", width in 6.5f..8f)
        assertTrue("depth $depth", depth in 5f..7f)
        // The screen's bottom edge sits clearly above the main floor, as on a real front wall.
        val bottom = CinemaRoom.screenCorners(ScreenLayout()).minOf { it.y }
        assertTrue(bottom - b.floor in 0.5f..1.2f)
        // The loge looks down over the stalls.
        assertEquals(CinemaRoom.RISER_HEIGHT, b.platform - b.floor, 1e-4f)
    }

    @Test fun nothingCrowdsTheViewersHead() {
        for (layout in layouts()) for (part in CinemaRoom.parts(layout)) {
            val (min, max) = part.reach
            val nearest = P3(0f.coerceIn(min.x, max.x), 0f.coerceIn(min.y, max.y), 0f.coerceIn(min.z, max.z))
            assertTrue("${part.name} is ${length(nearest)} m from the eyes", length(nearest) >= 0.5f)
        }
    }

    @Test fun viewersOwnSeatHasNoArmrestsWhereTheirHandsAre() {
        val handZone = CinemaPart("hands", P3(-0.45f, -0.9f, -0.3f), P3(0.45f, -0.2f, 0.7f), Rgb(0f, 0f, 0f))
        for (part in CinemaRoom.parts(ScreenLayout())) {
            val (min, max) = part.reach
            val overlaps = min.x < handZone.max.x && max.x > handZone.min.x &&
                min.y < handZone.max.y && max.y > handZone.min.y &&
                min.z < handZone.max.z && max.z > handZone.min.z
            assertTrue("${part.name} overlaps the hands", !overlaps)
        }
    }

    @Test fun partsAreWellFormedNamedAndBoundedForQuest() {
        for (layout in layouts()) {
            val parts = CinemaRoom.parts(layout)
            // Every part is one draw call on the headset.
            assertTrue("${parts.size} parts for $layout", parts.size in 100..MAX_PARTS)
            assertEquals(parts.size, parts.map { it.name }.toSet().size)
            for (part in parts) {
                val values = listOf(part.min.x, part.min.y, part.min.z, part.max.x, part.max.y, part.max.z)
                assertTrue(part.name, values.all { it.isFinite() })
                assertTrue(part.name, part.max.x > part.min.x && part.max.y > part.min.y && part.max.z > part.min.z)
                with(part.color) { assertTrue(part.name, listOf(r, g, b).all { it in 0f..1f }) }
                assertTrue(part.name, part.roll.isFinite())
            }
        }
    }

    private fun glowing(layout: ScreenLayout = ScreenLayout()) =
        CinemaRoom.pieces(layout).filter { it.finish is Glow }.map { it.name }.toSet()

    private fun part(parts: List<CinemaPart>, name: String) = parts.single { it.name == name }

    @Test fun houseLightsOutLeaveOnlyTheLampsGlowing() {
        val parts = CinemaRoom.parts(ScreenLayout(), brightness = 0)
        val lamps = glowing()
        for (part in parts.filter { it.name !in lamps }) {
            assertTrue("${part.name} is too bright", part.color.brightest <= 0.03f)
        }
        // Step and aisle lights stay on so the viewer can find their way in the dark.
        val safety = CinemaRoom.pieces(ScreenLayout()).filter { (it.finish as? Glow)?.circuit == Circuit.SAFETY }
        assertTrue(safety.isNotEmpty())
        for (piece in safety) assertEquals(CinemaRoom.STEP_LIGHT, part(parts, piece.name).color)
    }

    @Test fun defaultHouseLightsAreWarmAndRich() {
        val parts = CinemaRoom.parts(ScreenLayout())
        val curtain = part(parts, "curtain left.0").color
        val gold = part(parts, "band 0 top").color
        val sconce = part(parts, "sconce left.0.2").color
        // Visible red velvet, gold that reads as gold, and fully lit amber lamps.
        assertTrue("$curtain", curtain.r >= 0.12f && curtain.r > 6 * curtain.g && curtain.r > 6 * curtain.b)
        assertTrue("$gold", gold.r >= 0.3f && gold.r > gold.g && gold.g > 1.8f * gold.b)
        assertTrue("$sconce", sconce.r >= 0.6f && sconce.r > sconce.g && sconce.g > sconce.b)
        // The warm pools are in the fabric artwork, with no rectangular glow overlays.
        assertEquals(Skin.TAPESTRY, part(parts, "panel left.1").skin)
        assertTrue(parts.none { it.name.startsWith("glow ") })
    }

    @Test fun everySurfaceBrightensWithTheHouseLightsWithoutMoving() {
        val levels = (0..100 step 5).map { CinemaRoom.parts(ScreenLayout(), it) }
        for ((dim, bright) in levels.zipWithNext()) {
            assertEquals(dim.size, bright.size)
            for ((a, b) in dim.zip(bright)) {
                assertTrue(a.name, a.sameShape(b))
                assertTrue("${a.name} ${a.color} -> ${b.color}", b.color.r >= a.color.r && b.color.g >= a.color.g && b.color.b >= a.color.b)
            }
        }
        val dark = levels.first()
        val full = levels.last()
        assertTrue(part(full, "curtain right.0").color.r > 8 * part(dark, "curtain right.0").color.r)
    }

    @Test fun houseLightLevelIsClampedTo0To100() {
        assertEquals(CinemaRoom.parts(ScreenLayout(), 0), CinemaRoom.parts(ScreenLayout(), -40))
        assertEquals(CinemaRoom.parts(ScreenLayout(), 100), CinemaRoom.parts(ScreenLayout(), 250))
        assertEquals(CinemaRoom.parts(ScreenLayout(), CinemaRoom.DEFAULT_BRIGHTNESS), CinemaRoom.parts(ScreenLayout()))
        assertEquals(65, CinemaRoom.DEFAULT_BRIGHTNESS)
    }

    @Test fun maskingAroundThePictureIsTheDarkestSurfaceAtAnyLevel() {
        for (brightness in listOf(0, 35, 65, 100)) {
            val parts = CinemaRoom.parts(ScreenLayout(), brightness)
            val masking = part(parts, "front wall").color.brightest
            assertTrue(parts.all { it.color.brightest >= masking })
            assertTrue("masking $masking at $brightness", masking <= 0.015f)
        }
    }

    @Test fun lampsSitOnBothSideWallsAndClearOfTheScreenPlane() {
        for (layout in layouts()) {
            val b = CinemaRoom.bounds(layout)
            val parts = CinemaRoom.parts(layout)
            val sconces = parts.filter { it.name.startsWith("sconce ") && !it.name.startsWith("sconce plate") }
            assertTrue(sconces.any { it.centre.x < 0 } && sconces.any { it.centre.x > 0 })
            assertTrue(sconces.all { it.centre.z < b.front - 0.9f })
            assertTrue(sconces.all { kotlin.math.abs(it.centre.x) > b.halfWidth - CinemaRoom.SIDE_RELIEF })
        }
    }

    @Test fun ornamentStaysInsideTheShellAndProsceniumHugsTheFrontWall() {
        for (layout in layouts()) {
            val b = CinemaRoom.bounds(layout)
            for (part in CinemaRoom.parts(layout)) {
                val (min, max) = part.reach
                val name = part.name
                // Everything stays inside the shell.
                assertTrue(name, min.x >= -b.halfWidth - CinemaRoom.WALL - 1e-4f && max.x <= b.halfWidth + CinemaRoom.WALL + 1e-4f)
                assertTrue(name, min.y >= b.floor - CinemaRoom.WALL - 1e-4f && max.y <= b.ceiling + CinemaRoom.WALL + 1e-4f)
                assertTrue(name, min.z >= b.back - CinemaRoom.WALL - 1e-4f && max.z <= b.front + CinemaRoom.WALL + 1e-4f)
            }
            // The proscenium hugs the front wall, so it stays behind the picture at any recline.
            val ornament = CinemaRoom.parts(layout).filter { p -> PROSCENIUM.any { p.name.startsWith(it) } }
            assertTrue(ornament.size >= 40)
            for (part in ornament) assertTrue(part.name, part.reach.first.z >= b.front - CinemaRoom.FRONT_RELIEF - 1e-4f)
        }
    }

    @Test fun curtainsFrameTheOpeningWithoutEnteringIt() {
        for (layout in layouts()) {
            val b = CinemaRoom.bounds(layout)
            val parts = CinemaRoom.parts(layout)
            val curtains = parts.filter { it.name.startsWith("curtain ") || it.name.startsWith("valance") || it.name.startsWith("swag") }
            assertTrue(curtains.count { it.name.startsWith("curtain ") } >= 6)
            for (part in curtains) {
                val inside = kotlin.math.abs(part.centre.x) < b.openingHalfWidth && part.min.y < b.openingTop - 1e-4f
                assertTrue("${part.name} hangs in the opening", !inside)
            }
            // The upright picture always fits inside the opening.
            val upright = CinemaRoom.screenCorners(layout.copy(elevation = 0f))
            val scale = b.front / layout.distance
            assertTrue(upright.all { kotlin.math.abs(it.x * scale) < b.openingHalfWidth && it.y * scale < b.openingTop })
        }
    }

    @Test fun palaceHasItsSignatureDetails() {
        val names = CinemaRoom.parts(ScreenLayout()).map { it.name }
        for (prefix in listOf("ray ", "crown ", "torch ", "flute ", "tieback ", "star ", "medallion ", "cove ", "footlights",
            "booth port ", "stalls back ", "aisle light ", "parapet rail", "seat cushion "))
            assertTrue("missing $prefix", names.any { it.startsWith(prefix) })
        // Sunburst rays fan out symmetrically.
        val rays = CinemaRoom.parts(ScreenLayout()).filter { it.name.startsWith("ray ") }
        assertEquals(rays.map { it.roll }.sorted(), rays.map { 0f - it.roll }.sorted())
        assertTrue(rays.any { it.roll != 0f })
    }

    @Test fun defaultLayoutStaysWithinTheQuestBudget() {
        assertTrue(CinemaRoom.parts(ScreenLayout()).size <= 175)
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
