package dev.jellyfinvr

import org.junit.Assert.*
import dev.jellyfinvr.PanelMode.*
import dev.jellyfinvr.PanelAction.*
import org.junit.Test

class QuestInputTest {
    private val input = PanelShortcuts()

    private fun frame(
        mode: PanelMode = FLOATING, hidden: Boolean = true, toggle: Boolean = false,
        back: Boolean = false, pressed: Boolean = false, held: Boolean = pressed,
        click: Boolean = false, direction: PanelAction? = null, now: Long = 0,
    ) = input.handle(mode, hidden, toggle, back, pressed, held, click, direction, now)

    @Test fun quickPlayNeverRevealsOrClicksAndWinsOverSimultaneousTrigger() {
        for (hidden in listOf(true, false)) {
            assertEquals(PanelAction.TOGGLE_PLAY, frame(hidden = hidden, toggle = true, pressed = true))
            assertNull(frame(hidden = hidden))
        }
        assertEquals(SELECT, frame(LIBRARY, toggle = true))
    }

    @Test fun hiddenBarWaitsForReleaseThenConsumesTheOpeningClick() {
        assertNull(frame(pressed = true))
        assertNull(frame(held = true))
        assertEquals(PanelAction.REVEAL, frame())
        assertNull(frame())
        assertNull(frame(hidden = false, pressed = true))
        assertNull(frame())
    }

    @Test fun aHeldButtonBeforeAutoHideDoesNotReopenTheBar() {
        assertNull(frame(held = true))
        assertNull(frame())
        assertEquals(BACK, frame(back = true))
        assertEquals(BACK, frame(hidden = false, back = true))
    }

    @Test fun aPendingPressCannotSurviveLosingFocusOrReturningToTheLibrary() {
        frame(pressed = true)
        input.reset()
        assertNull(frame())
        frame(pressed = true)
        assertNull(frame(LIBRARY))
        assertNull(frame())
    }

    @Test fun stickPressOnlyCentresAndBackWorksEvenWithTheBarHidden() {
        for (mode in PanelMode.entries) {
            for (hidden in listOf(true, false)) {
                assertEquals(CENTRE, frame(mode, hidden, click = true))
                assertNull(frame(mode, hidden, now = 900))
                assertEquals(BACK, frame(mode, hidden, back = true))
                assertNull(frame(mode, hidden))
            }
        }
    }

    @Test fun clickingWhileSteeringKeepsTheLibraryMovingWithoutCentringOrSelecting() {
        assertEquals(RIGHT, frame(LIBRARY, direction = RIGHT, click = true))
        assertNull(frame(LIBRARY, direction = RIGHT, click = true, now = 300))
        assertEquals(RIGHT, frame(LIBRARY, direction = RIGHT, now = 340))
        assertNull(frame(LIBRARY, now = 350))
        assertEquals(CENTRE, frame(LIBRARY, click = true, now = 400))
    }

    @Test fun repeatAppliesOnlyToLibraryNavigation() {
        assertEquals(UP, frame(LIBRARY, direction = UP))
        assertNull(frame(LIBRARY, direction = UP, now = 339))
        assertEquals(UP, frame(LIBRARY, direction = UP, now = 340))
        assertEquals(UP, frame(LIBRARY, direction = UP, now = 450))
        assertEquals(RIGHT, frame(LIBRARY, direction = RIGHT, now = 455))
        assertNull(frame(CINEMA, direction = UP))
        assertEquals(0f, input.zoomDelta)
    }

    @Test fun zoomIsContinuousAtDifferentFrameRatesAndStopsOnRelease() {
        for (hz in listOf(72, 90, 120)) {
            frame()
            var total = 0f
            for (i in 1..hz) {
                frame(direction = UP, now = i * 1000L / hz)
                assertTrue(input.zoomDelta > 0f && input.zoomDelta < .007f)
                total += input.zoomDelta
            }
            assertEquals(.415f, total, .005f)
            frame(now = 1010)
            assertEquals(0f, input.zoomDelta)
            frame(direction = DOWN, now = 1020)
            assertTrue(input.zoomDelta < 0)
            assertNull(frame(click = true, direction = DOWN, now = 1030))
            assertTrue(input.zoomDelta < 0)
            frame(direction = DOWN, now = 1040)
            assertTrue(input.zoomDelta < 0)
            frame(now = 1050)
            frame(direction = UP, now = 4000)
            assertTrue(input.zoomDelta in 0f..0.004f)
        }
    }

    @Test fun gripHasOneOwnerAndReacquiresWithoutJumping() {
        val drag = GripDrag<Int>()
        assertFalse(drag.follows(1, false, true))
        assertTrue(drag.follows(1, true, true))
        assertNull(drag.sample(Aim(179f, 4f)))
        assertFalse(drag.follows(2, true, true))
        assertEquals(Aim(2f, -3f), drag.sample(Aim(-179f, 1f)))
        assertNull(drag.sample(null))
        assertNull(drag.sample(Aim()))
        drag.release()
        assertFalse(drag.active)
        assertTrue(drag.follows(2, true, true))
        assertNull(drag.sample(Aim(42f)))
    }

    @Test fun rayAccountsForTranslationAndRejectsUndefinedYaw() {
        val aim = Aim.fromPoint(1f, -1f, 1f)!!
        assertEquals(45f, aim.yaw, .001f)
        assertEquals(35.264f, aim.pitch, .001f)
        assertNull(Aim.fromPoint(0f, 1f, 0f))
        assertNull(Aim.fromPoint(Float.NaN, 1f, 1f))
    }
}
