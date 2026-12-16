package dev.jellyfinvr

import dev.jellyfinvr.PanelMode.*
import org.junit.Assert.*
import org.junit.Test

class PanelMotionTest {
    private val motion = PanelMotion()
    private val base = ScreenLayout(size = .8f)

    @Test fun controlsStayBelowMaxZoomThroughoutZoomAndReset() {
        for (distance in listOf(2.5f, 3f, 5f)) for (aspect in listOf(.7f, 1.78f, 2.39f)) {
            val layout = base.copy(distance = distance, aspect = aspect, elevation = 45f)
            val max = layout.copy(size = ScreenLayout.MAX_SIZE)
            val gap = max.controlsPlacement(false).pitch + layout.elevation
            for (direction in listOf(1, -1)) {
                repeat(30) {
                    motion.zoomBy(layout, direction * .05f)
                    val current = motion.layout(layout, FLOATING)
                    assertEquals(gap, motion.controls(current, FLOATING).pitch, .001f)
                }
                assertEquals(if (direction > 0) 1.5f else .6f, motion.layout(layout, FLOATING).size)
            }
            motion.resetZoom()
            assertEquals(1f, motion.layout(layout, FLOATING).size)
            assertEquals(layout, motion.layout(layout, CINEMA))
            motion.clearZoom()
            assertEquals(layout, motion.layout(layout, FLOATING))
        }
    }

    @Test fun oneControlsDragSetsAnOffsetForAllLaterPictureMoves() {
        val original = motion.controls(base, FLOATING)
        motion.move(base, FLOATING, true, Aim(12f, -10f))
        val offset = motion.controls(base, FLOATING)
        assertEquals(Aim(12f, original.pitch - 10f), offset)
        assertEquals(Aim(), motion.picture(base, FLOATING))
        motion.move(base, FLOATING, false, Aim(70f, -35f))
        motion.zoomBy(base, .05f)
        assertEquals(Aim(70f, -35f), motion.picture(base, FLOATING))
        assertEquals(offset, motion.controls(motion.layout(base, FLOATING), FLOATING))
        motion.centre(FLOATING)
        assertEquals(.85f, motion.layout(base, FLOATING).size, .001f)
        assertEquals(offset, motion.controls(base, FLOATING))
        motion.resetControls(FLOATING)
        assertEquals(original, motion.controls(base, FLOATING))
    }

    @Test fun libraryAndTheatreDoNotInheritFloatingMovement() {
        motion.move(base, FLOATING, false, Aim(45f, -55f))
        motion.move(base, LIBRARY, false, Aim(25f, 5f))
        motion.move(base, CINEMA, false, Aim(50f, 40f))
        assertEquals(Aim(), motion.picture(base, CINEMA))
        assertEquals(base.controlsPlacement(false).pitch, motion.controls(base, CINEMA).pitch)
        assertEquals(Aim(25f, 5f), motion.library)
        motion.centre(LIBRARY)
        assertEquals(Aim(), motion.library)
        assertEquals(Aim(45f, -55f), motion.picture(base, FLOATING))
    }

    @Test fun cinemaBarMovesOnItsOwnAndHasItsOwnOffset() {
        val before = motion.controls(base, CINEMA)
        val floating = motion.controls(base, FLOATING)
        motion.move(base, CINEMA, true, Aim(15f, -7f))
        assertEquals(Aim(), motion.picture(base, CINEMA))
        assertEquals(Aim(15f, before.pitch - 7f), motion.controls(base, CINEMA))
        assertEquals(floating, motion.controls(base, FLOATING))
        motion.resetControls(CINEMA)
        assertEquals(before, motion.controls(base, CINEMA))
    }

    @Test fun gripTargetsTheVisibleBarNotTransparentSpaceBelowIt() {
        assertTrue(hitsDeck(0f, .2f, 0f, 0f, 0f, 1f, .33f))
        assertTrue(hitsDeck(.2f, -.1f, .15f, -.2f, .3f, 1f, .33f))
        assertFalse(hitsDeck(0f, -.2f, 0f, 0f, 0f, 1f, .33f))
        assertTrue(hitsDeck(0f, -.2f, 0f, 0f, 0f, 1f, 1f))
        assertFalse(hitsDeck(.6f, .2f, 0f, 0f, 0f, 1f, 1f))
        assertFalse(hitsDeck(0f, .2f, 0f, 0f, 0f, -1f, 1f))
    }
}
