package dev.jellyfinvr

import org.junit.Assert.*
import dev.jellyfinvr.PanelMode.*
import dev.jellyfinvr.PanelAction.*
import org.junit.Test

class QuestInputTest {
    private val input = PanelShortcuts()

    private fun frame(
        mode: PanelMode = FLOATING, hidden: Boolean = true, toggle: Boolean = false,
        reveal: Boolean = false, pressed: Boolean = false, held: Boolean = pressed,
        click: Boolean = false, direction: PanelAction? = null, now: Long = 0, stickHeld: Boolean = click,
    ) = input.handle(mode, hidden, toggle, reveal, pressed, held, click, direction, now, stickHeld)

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
        assertEquals(PanelAction.REVEAL, frame(reveal = true))
        assertEquals(CENTRE, frame(hidden = false, reveal = true))
    }

    @Test fun aPendingPressCannotSurviveLosingFocusOrReturningToTheLibrary() {
        frame(pressed = true)
        input.reset()
        assertNull(frame())
        frame(pressed = true)
        assertNull(frame(LIBRARY))
        assertNull(frame())
    }

    @Test fun sticksNavigateTheLibraryAndOnlyZoomFloatingPlayback() {
        for (direction in listOf(UP, DOWN, LEFT, RIGHT)) {
            assertEquals(direction, frame(LIBRARY, direction = direction))
            assertNull(frame(CINEMA, direction = direction))
        }
        assertEquals(ZOOM_IN, frame(direction = UP))
        assertEquals(ZOOM_OUT, frame(direction = DOWN))
        assertNull(frame(direction = RIGHT))
        assertNull(frame(click = true))
        assertNull(frame(LIBRARY, click = true))
        assertEquals(RIGHT, frame(LIBRARY, click = true, direction = RIGHT))
        assertNull(frame(LIBRARY, stickHeld = true, now = 900))
        assertEquals(CENTRE, frame(LIBRARY, reveal = true))
        assertEquals(CENTRE, frame(CINEMA, reveal = true, hidden = false))
    }

    @Test fun zoomContinuesWhenTheStickIsClickedWhileMoving() {
        assertEquals(ZOOM_IN, frame(direction = UP))
        assertNull(frame(direction = UP, now = 339))
        assertEquals(ZOOM_IN, frame(direction = UP, now = 340))
        assertNull(frame(direction = UP, now = 449))
        assertEquals(ZOOM_IN, frame(direction = UP, now = 450))
        assertNull(frame(click = true, direction = UP, now = 451))
        assertEquals(ZOOM_IN, frame(direction = UP, now = 999, stickHeld = true))
        assertNull(frame())
        assertEquals(ZOOM_IN, frame(direction = UP, now = 1000))
    }

    @Test fun zoomResetRequiresOneContinuousCentredHold() {
        assertNull(frame(click = true))
        assertNull(frame(now = 100))
        assertNull(frame(now = 601))
        assertNull(frame(click = true, now = 700))
        assertNull(frame(stickHeld = true, now = 1299))
        assertEquals(RESET_SIZE, frame(stickHeld = true, now = 1300))
        assertNull(frame(stickHeld = true, now = 2000))
        assertNull(frame(click = true, now = 2100))
        assertEquals(ZOOM_OUT, frame(direction = DOWN, now = 2200, stickHeld = true))
        assertNull(frame(now = 3000, stickHeld = true))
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
